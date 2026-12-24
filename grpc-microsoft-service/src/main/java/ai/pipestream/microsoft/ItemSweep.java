package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeSource;
import ai.pipestream.microsoft.v1.DeltaResync;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One sweep of the items of a drive or a list: what Graph's delta returns
 * from where the last sweep stopped, then the items that sweep could not
 * read, then the items whose permissions moved. The items of a delta page are
 * read at the same time and given to the output in the order of the page. An
 * item that cannot be read is reported to the output, and the sweep goes on.
 */
final class ItemSweep {

    /**
     * A sweep that could not read more items than this resumes from where it
     * started, instead of handing every one of them to the next sweep.
     */
    static final int UNREAD_LIMIT = 200;

    /** The items of one drive or list, as Graph serves them. */
    interface Items {
        /** The drive or list. */
        SweepScope scope();

        /** Candidate URLs for a fresh delta enumeration. */
        List<String> delta();

        /** Headers of every delta request. */
        Map<String, String> headers();

        /** Candidate URLs of one item by its Graph id. */
        List<String> item(String itemId);

        /** Candidate URLs of one item by its SharePoint list item id. */
        List<String> listItem(String listItemId);

        /**
         * Reads everything an item's entity holds. Called by several threads at once.
         *
         * @param record the item as the delta or its own route returns it
         * @return the item
         * @throws IOException if Graph fails
         * @throws InterruptedException if the calling thread is interrupted
         */
        Found read(JsonNode record) throws IOException, InterruptedException;

        /** A record of the item that holds its ids alone. */
        MicrosoftEntity named(String itemId);
    }

    /**
     * One item as it was read.
     *
     * @param listItemId its SharePoint list item id; empty when it has none
     * @param entity the record to emit; null for an item the pass does not cover
     * @param deleted whether the delta reports it deleted
     * @param count what it counts as
     */
    record Found(String listItemId, MicrosoftEntity entity, boolean deleted, String count) {

        /** An item the pass does not cover. */
        static Found outside(String listItemId) {
            return new Found(listItemId, null, false, "");
        }
    }

    /** Takes what a sweep finds. */
    interface Output {
        /**
         * One item.
         *
         * @param found the item, with its record
         * @param source whether the sweep is a full enumeration
         * @param cursor the change cursor it was read under
         * @throws UnmappedRecordException when the record cannot be made an entity
         */
        void item(Found found, ChangeSource source, String cursor);

        /** One item that could not be read. */
        void unread(MicrosoftEntity named, Exception cause);
    }

    /** Takes where a full enumeration goes on after each page but the last. */
    @FunctionalInterface
    interface Progress {
        /**
         * Everything before a page was handed to the output.
         *
         * @param nextLink the link of the page
         * @param unread Graph ids of the items the enumeration could not read so far
         * @param resynced whether it runs because Graph no longer accepted the sweep's delta link
         */
        void at(String nextLink, List<String> unread, boolean resynced);
    }

    /**
     * Where a sweep of items, or of a kind of directory objects, resumes.
     *
     * @param link the delta link; empty to enumerate everything
     * @param unread Graph ids of what the last sweep could not read
     * @param changeToken the token of the site's change log the security of what the link covers was
     *        read at; empty when it was not read or the log is not readable
     * @param refused whether SharePoint refused that security
     */
    record Position(String link, List<String> unread, String changeToken, boolean refused) {

        /** Enumerates everything. */
        static final Position START = new Position("", List.of());

        /** Copies the ids. */
        Position {
            unread = List.copyOf(unread);
        }

        /** A position whose security was not read. */
        Position(String link, List<String> unread) {
            this(link, unread, "", false);
        }

        /** This position with the change token its security was read at, or was refused at. */
        Position at(String token, boolean refused) {
            return new Position(link, unread, token, refused);
        }
    }

    /**
     * How a sweep ended.
     *
     * @param full whether it enumerated everything
     * @param resynced whether that was because Graph no longer accepted its delta link
     * @param deltaLink the delta link Graph's answer ended on
     * @param next where the next sweep resumes
     * @param settled false when {@code next} is where this sweep started
     */
    record Outcome(boolean full, boolean resynced, String deltaLink, Position next, boolean settled) {
    }

    private final GraphPager pager;
    private final int atOnce;
    private final Items items;
    private final Output output;
    private final Progress progress;
    private final String runId;
    private final boolean failOnExpiredLink;

    private boolean full;
    /** Whether Graph no longer accepted the delta link the sweep started from. */
    private boolean resynced;
    private String readUnder;
    /** Items an earlier sweep could not read and this one has not seen yet. */
    private final Set<String> pending = new LinkedHashSet<>();
    /** Items this sweep could not read. */
    private final Set<String> unread = new LinkedHashSet<>();
    /** List item ids whose permissions moved and that this sweep has not read yet. */
    private final Set<String> moved = new LinkedHashSet<>();

    /**
     * Prepares a sweep.
     *
     * @param pager reads the delta and single items
     * @param atOnce the most requests the connection has in flight
     * @param items the drive or list
     * @param output takes what the sweep finds, on the calling thread
     * @param progress takes where a full enumeration goes on, on the calling thread; it is told
     *        nothing more once more than {@link #UNREAD_LIMIT} items could not be read
     * @param runId the change cursor of a full enumeration
     * @param failOnExpiredLink whether a delta link Graph no longer accepts fails the sweep
     *        instead of starting it again in full
     */
    ItemSweep(GraphPager pager, int atOnce, Items items, Output output, Progress progress, String runId,
            boolean failOnExpiredLink) {
        this.pager = pager;
        this.atOnce = atOnce;
        this.items = items;
        this.output = output;
        this.progress = progress;
        this.runId = runId;
        this.failOnExpiredLink = failOnExpiredLink;
    }

    /**
     * Runs the sweep.
     *
     * @param since where it resumes
     * @param rescoped list item ids whose permissions moved since then
     * @return how it ended
     * @throws IOException when the delta, or an item whose permissions moved, cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     * @throws MicrosoftCrawler.ExpiredDeltaLinkException when Graph no longer accepts the link and
     *         the sweep does not start again
     */
    Outcome run(Position since, Collection<String> rescoped) throws IOException, InterruptedException {
        full = since.link().isEmpty();
        readUnder = full ? runId : since.link();
        pending.addAll(full ? List.of() : since.unread());
        moved.addAll(rescoped);
        String deltaLink = pager.delta(items.delta(), since.link(), items.headers(), new Pages() {
            @Override
            public void resync(DeltaResync resync) throws MicrosoftCrawler.ExpiredDeltaLinkException {
                if (failOnExpiredLink) {
                    throw new MicrosoftCrawler.ExpiredDeltaLinkException(items.scope());
                }
                full = true;
                resynced = true;
                readUnder = runId;
                pending.clear();
                unread.clear();
            }
        }).deltaLink();
        if (!full) {
            readPending();
            readMoved();
        }
        return ended(deltaLink, since);
    }

    /**
     * Goes on with a full enumeration that an earlier sweep began. When
     * Graph no longer accepts the link, everything is enumerated again.
     *
     * @param nextLink the link of the first page that was not read
     * @param before Graph ids of the items the enumeration could not read before
     * @param startedOver called before everything is enumerated again
     * @return how it ended, never as resynced
     * @throws IOException when the delta cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    Outcome goOn(String nextLink, List<String> before, Runnable startedOver)
            throws IOException, InterruptedException {
        full = true;
        readUnder = runId;
        unread.addAll(before);
        boolean[] accepted = new boolean[1];
        Pages pages = new Pages() {
            @Override
            public void resync(DeltaResync resync) {
                startedOver.run();
                unread.clear();
            }

            @Override
            public void page(List<JsonNode> records) throws IOException, InterruptedException {
                accepted[0] = true;
                super.page(records);
            }
        };
        String deltaLink;
        try {
            deltaLink = pager.delta(items.delta(), nextLink, items.headers(), pages).deltaLink();
        } catch (GraphClient.GraphApiException e) {
            if (accepted[0] || e.status() != 400 && e.status() != 404) {
                throw e;
            }
            startedOver.run();
            unread.clear();
            deltaLink = pager.delta(items.delta(), "", items.headers(), pages).deltaLink();
        }
        return ended(deltaLink, Position.START);
    }

    private Outcome ended(String deltaLink, Position since) {
        if (unread.size() > UNREAD_LIMIT) {
            return new Outcome(full, resynced, deltaLink, full ? Position.START : since, false);
        }
        return new Outcome(full, resynced, deltaLink, new Position(deltaLink, List.copyOf(unread)), true);
    }

    /** Reads the items of each page and hands them to the output. */
    private abstract class Pages implements GraphPager.DeltaVisitor {

        @Override
        public void item(JsonNode record) throws IOException, InterruptedException {
            page(List.of(record));
        }

        @Override
        public void page(List<JsonNode> records) throws IOException, InterruptedException {
            deliver(PageReads.all(records.stream().filter(record -> !id(record).isEmpty()).toList(),
                    atOnce, items::read));
        }

        @Override
        public void more(String nextLink) {
            if (full && unread.size() <= UNREAD_LIMIT) {
                progress.at(nextLink, List.copyOf(unread), resynced);
            }
        }
    }

    private static String id(JsonNode record) {
        return record.path("id").asText("");
    }

    private void deliver(List<PageReads.Outcome<JsonNode, Found>> page) {
        for (PageReads.Outcome<JsonNode, Found> outcome : page) {
            deliver(id(outcome.element()), outcome.value(), outcome.failure());
        }
    }

    /** Hands one item, or why it could not be read, to the output. */
    private void deliver(String itemId, Found found, Exception failure) {
        pending.remove(itemId);
        Exception cause = failure;
        if (cause == null) {
            moved.remove(found.listItemId());
            try {
                if (found.entity() != null) {
                    output.item(found, full ? ChangeSource.CHANGE_SOURCE_CRAWL : ChangeSource.CHANGE_SOURCE_DELTA,
                            readUnder);
                }
                unread.remove(itemId);
                return;
            } catch (UnmappedRecordException e) {
                cause = e;
            }
        }
        unread.add(itemId);
        output.unread(items.named(itemId), cause);
    }

    /** Reads the items again that the last sweep could not read; one that is gone is left to the delta. */
    private void readPending() throws IOException, InterruptedException {
        for (PageReads.Outcome<String, Found> outcome
                : PageReads.all(List.copyOf(pending), atOnce, itemId -> existing(items.item(itemId)))) {
            if (outcome.value() != null || outcome.failure() != null) {
                deliver(outcome.element(), outcome.value(), outcome.failure());
            }
        }
    }

    /**
     * Reads the items again whose permissions moved. One that cannot be read
     * fails the sweep: its entity would keep pointing at permissions that no
     * longer apply to it.
     */
    private void readMoved() throws IOException, InterruptedException {
        for (PageReads.Outcome<String, Found> outcome
                : PageReads.all(List.copyOf(moved), atOnce, listItemId -> existing(items.listItem(listItemId)))) {
            if (outcome.failure() != null) {
                throw new IOException("list item " + outcome.element()
                        + ", whose permissions changed, cannot be read: " + outcome.failure().getMessage(),
                        outcome.failure());
            }
            Found found = outcome.value();
            if (found != null && found.entity() != null) {
                output.item(found, ChangeSource.CHANGE_SOURCE_DELTA, readUnder);
            }
        }
    }

    /** One item by its own route; null when it is gone. */
    private Found existing(List<String> candidates) throws IOException, InterruptedException {
        JsonNode record;
        try {
            record = pager.get(candidates, Map.of());
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
        return items.read(record);
    }
}
