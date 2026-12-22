package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DeltaResync;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One sweep of a kind of Entra objects: what Graph's delta names since the
 * last sweep, then the objects that sweep could not read. An object is
 * deleted only when the delta marks it {@code @removed}: Entra answers 404
 * for an object for some time after it was created. One the delta names and
 * Graph does not serve yet is read again after a wait, as often and after as
 * long as the connection's {@link MicrosoftLimits} say. One that still cannot
 * be read is reported, and the next sweep reads it again.
 */
final class DirectorySweep {

    /** The most objects whose outcomes are held at a time. */
    private static final int BATCH = 200;

    /** A kind of Entra objects, as Graph lists and serves them. */
    interface Objects {
        /** The collection the delta runs over: {@code users} or {@code groups}. */
        String collection();

        /** The properties a fresh delta enumeration asks for. */
        String select();

        /**
         * Graph no longer accepts the delta link; everything is enumerated again.
         *
         * @throws io.grpc.StatusRuntimeException when the pass must not do that
         */
        void expired();

        /**
         * The delta marks an object as removed.
         *
         * @param id its Graph id
         * @param full whether the sweep enumerates everything
         */
        void removed(String id, boolean full);

        /**
         * The delta names an object that exists.
         *
         * @param id its Graph id
         * @param record what the delta says of it
         * @param full whether the sweep enumerates everything
         * @return true when the record is all there is to read
         * @throws UnmappedRecordException when the record cannot be made an entity
         */
        boolean named(String id, JsonNode record, boolean full);

        /**
         * Reads an object. Called by several threads at once.
         *
         * @param id its Graph id
         * @param records what the delta said of it, in order; empty for an object an earlier
         *        sweep could not read
         * @param full whether the sweep enumerates everything
         * @return sends what was read, on the thread that runs the sweep
         * @throws NotServedYetException when Graph does not serve yet what the delta names
         * @throws IOException if Graph fails
         * @throws InterruptedException if the calling thread is interrupted
         */
        Runnable read(String id, List<JsonNode> records, boolean full) throws IOException, InterruptedException;

        /**
         * An object could not be read.
         *
         * @param id its Graph id
         * @param cause why
         */
        void unread(String id, Exception cause);
    }

    /** An answer of Graph that does not hold yet what its delta names. */
    static final class NotServedYetException extends IOException {
        /** Serialization identifier. */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        NotServedYetException(String message) {
            super(message);
        }
    }

    /**
     * How a sweep ended.
     *
     * @param full whether it enumerated everything
     * @param resynced whether that was because Graph no longer accepted its delta link
     * @param next where the next sweep resumes
     */
    record Outcome(boolean full, boolean resynced, ItemSweep.Position next) {
    }

    private final GraphClient graph;
    private final Objects objects;

    private boolean full;
    /** The objects still to read, with what the delta said of them. */
    private final Map<String, List<JsonNode>> pending = new LinkedHashMap<>();
    /** The objects a full enumeration has read or given up. */
    private final Set<String> settled = new LinkedHashSet<>();
    /** The objects this sweep could not read. */
    private final Set<String> unread = new LinkedHashSet<>();

    /**
     * Prepares a sweep.
     *
     * @param graph the connection's Graph client
     * @param objects the kind of objects
     */
    DirectorySweep(GraphClient graph, Objects objects) {
        this.graph = graph;
        this.objects = objects;
    }

    /**
     * Runs the sweep. A full enumeration reads the objects of each page of
     * the delta before it asks for the next one.
     *
     * @param since where it resumes
     * @return how it ended
     * @throws IOException when the delta cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    Outcome run(ItemSweep.Position since) throws IOException, InterruptedException {
        full = since.link().isEmpty();
        since.unread().forEach(id -> pending.put(id, new ArrayList<>()));
        GraphPager.DeltaOutcome delta = new GraphPager(graph).delta(
                List.of("/" + objects.collection() + "/delta?$select=" + objects.select()), since.link(), Map.of(),
                new GraphPager.DeltaVisitor() {
                    @Override
                    public void resync(DeltaResync resync) {
                        objects.expired();
                        full = true;
                        pending.clear();
                        unread.clear();
                    }

                    @Override
                    public void item(JsonNode record) {
                        String id = record.path("id").asText("");
                        if (!id.isEmpty()) {
                            take(id, record);
                        }
                    }

                    @Override
                    public void page(List<JsonNode> records) throws IOException, InterruptedException {
                        records.forEach(this::item);
                        if (full) {
                            readPending();
                        }
                    }
                });
        readPending();
        if (unread.size() > ItemSweep.UNREAD_LIMIT) {
            return new Outcome(full, delta.resynced(), full ? ItemSweep.Position.START : since);
        }
        return new Outcome(full, delta.resynced(), new ItemSweep.Position(delta.deltaLink(), List.copyOf(unread)));
    }

    private void take(String id, JsonNode record) {
        if (record.has("@removed")) {
            pending.remove(id);
            unread.remove(id);
            objects.removed(id, full);
            return;
        }
        try {
            if (!objects.named(id, record, full) && !settled.contains(id)) {
                pending.computeIfAbsent(id, key -> new ArrayList<>()).add(record);
            }
        } catch (UnmappedRecordException e) {
            giveUp(id, e);
        }
    }

    /** Reads every pending object; the ones Graph does not serve yet again and again until the retries end. */
    private void readPending() throws IOException, InterruptedException {
        List<String> left = List.copyOf(pending.keySet());
        int retries = graph.limits().readRetries();
        for (int round = 0; !left.isEmpty(); round++) {
            List<String> late = new ArrayList<>();
            for (int from = 0; from < left.size(); from += BATCH) {
                for (PageReads.Outcome<String, Runnable> outcome
                        : PageReads.all(left.subList(from, Math.min(from + BATCH, left.size())),
                                graph.limits().maxInFlight(), id -> objects.read(id, pending.get(id), full))) {
                    Exception cause = outcome.failure() == null ? send(outcome.value()) : outcome.failure();
                    if (cause == null) {
                        unread.remove(outcome.element());
                    } else if (round < retries && notServedYet(cause)) {
                        late.add(outcome.element());
                    } else {
                        giveUp(outcome.element(), cause);
                    }
                }
            }
            left = late;
            if (!left.isEmpty()) {
                graph.awaitRetry(round);
            }
        }
        if (full) {
            settled.addAll(pending.keySet());
        }
        pending.clear();
    }

    /** Sends what was read; returns why it cannot be made an entity, or null. */
    private static Exception send(Runnable read) {
        try {
            read.run();
            return null;
        } catch (UnmappedRecordException e) {
            return e;
        }
    }

    private void giveUp(String id, Exception cause) {
        unread.add(id);
        objects.unread(id, cause);
    }

    private static boolean notServedYet(Exception cause) {
        return cause instanceof NotServedYetException
                || cause instanceof GraphClient.GraphApiException graph && graph.status() == 404;
    }
}
