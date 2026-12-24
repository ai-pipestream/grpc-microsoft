package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.ChangeSource;
import ai.pipestream.microsoft.v1.DeltaPreferences;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.ItemReaders;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SiteSecurable;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.SweepProgress;
import com.google.protobuf.Timestamp;
import io.grpc.StatusRuntimeException;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One bounded, delta-driven pass over OneDrive / SharePoint. Every drive in
 * scope is swept with {@code /drives/{id}/root/delta}: a full enumeration when
 * the incoming {@link CrawlCursor} has no link for it, otherwise only the changes
 * since that link, deletes included (the {@code deleted} facet becomes a
 * {@code CHANGE_OPERATION_DELETE}). With {@link Options#includeLists()} the
 * non-library lists of the sites in scope are swept the same way through
 * {@code /lists/{id}/items/delta}. Graph's {@code 410 Gone} restarts that
 * drive's or list's enumeration from scratch and its snapshot reports
 * {@code CHANGE_SOURCE_CRAWL}. Each sweep ends with one {@link MicrosoftSnapshot}
 * carrying its new delta link and whether it was a full enumeration;
 * {@link Result#cursor()} gathers every link for the next pass.
 *
 * <p>The sites are read one after the other, each with its drives and lists.
 * What cannot be read is reported to the sink ({@link MicrosoftChangeSink#failed})
 * and left out: an item is read again by the next pass, and a site, drive or
 * list keeps the place it resumed from. After each page of a full enumeration
 * the sink is told where the sweep goes on ({@link MicrosoftChangeSink#progress});
 * a pass whose cursor holds that ({@code CrawlCursor.sweeps}) goes on from it.
 */
public final class MicrosoftCrawler {

    private static final System.Logger LOG = System.getLogger(MicrosoftCrawler.class.getName());

    /**
     * What one pass covers and fetches.
     *
     * @param driveIds drives to sweep in addition to the drives of {@code siteIds}
     * @param siteIds sites whose drives (and, with {@code includeLists}, lists) are swept
     * @param folderPath non-root path: only items under it are emitted
     * @param listColumns fetch each drive item's list-item columns
     * @param permissions fetch each item's permissions
     * @param retentionLabel fetch each drive item's retention label
     * @param publication select the publication facet
     * @param includeLists sweep non-library lists of the sites in scope
     * @param listItemDriveItem expand each list item's drive item view
     * @param listItemPermissions fetch each list item's permissions
     * @param preferences Graph {@code Prefer} preferences for drive sweeps
     * @param includeSystem also sweep system drives and hidden / system lists
     * @param security read the SharePoint security of the sites in scope
     * @param followAccess also emit the items whose readers may have changed since the cursor
     * @param since the previous pass's cursor; empty = full enumeration
     */
    public record Options(List<String> driveIds, List<String> siteIds, String folderPath,
            boolean listColumns, boolean permissions,
            boolean retentionLabel, boolean publication, boolean includeLists,
            boolean listItemDriveItem, boolean listItemPermissions, DeltaPreferences preferences,
            boolean includeSystem, boolean security, boolean followAccess, CrawlCursor since) {

        /** Copies the lists and defaults nulls. */
        public Options {
            driveIds = driveIds == null ? List.of() : List.copyOf(driveIds);
            siteIds = siteIds == null ? List.of() : List.copyOf(siteIds);
            folderPath = folderPath == null ? "" : folderPath;
            preferences = preferences == null ? DeltaPreferences.getDefaultInstance() : preferences;
            since = since == null ? CrawlCursor.getDefaultInstance() : since;
        }

        /**
         * These options for a pass that resumes from {@code since}.
         *
         * @param since the previous pass's cursor; empty = full enumeration
         * @return a copy with {@code since} replaced
         */
        public Options withSince(CrawlCursor since) {
            return new Options(driveIds, siteIds, folderPath, listColumns, permissions,
                    retentionLabel, publication, includeLists,
                    listItemDriveItem, listItemPermissions, preferences, includeSystem, security,
                    followAccess, since);
        }

        /**
         * The first-revision defaults: list columns on, nothing else.
         *
         * @param config the connection's scope (drive allowlist, folder path)
         * @return the options
         */
        public static Options defaults(MicrosoftConnectorConfig config) {
            return new Options(List.of(), List.of(), config.folderPath(), true, false, false, false, false, false, false,
                    DeltaPreferences.getDefaultInstance(), false, false, false,
                    CrawlCursor.getDefaultInstance());
        }
    }

    /**
     * What a pass produced.
     *
     * @param fullSweep true when every sweep in the pass was a full enumeration
     * @param cursor every delta link for the next pass (links of drives and lists
     *        outside this pass's scope are carried over unchanged)
     */
    public record Result(boolean fullSweep, CrawlCursor cursor) {
    }

    /**
     * More moved items than this in one list are read again with a full
     * sweep of the list instead of one by one.
     */
    static final int MOVED_READ_LIMIT = 200;

    /** Gives the crawler the SharePoint REST API of a site. */
    @FunctionalInterface
    interface SiteWebs {
        /**
         * The REST API of a site.
         *
         * @param siteId Graph site id
         * @return the site's REST API
         * @throws IOException if the site cannot be resolved
         * @throws InterruptedException if the calling thread is interrupted while waiting
         */
        SharePointRest.Web web(String siteId) throws IOException, InterruptedException;
    }

    private final MicrosoftConnectorConfig config;
    private final GraphFiles files;
    private final GraphPager pager;
    private final GroupOwners owners;
    private final MicrosoftMapper mapper;
    private final MicrosoftChangeSink sink;
    private final Options options;
    private final DriveItemExpander expander;
    private final MicrosoftValidator validator = MicrosoftValidator.create();
    private final SiteWebs webs;
    /** Site id to its SharePoint security. */
    private final Map<String, SiteSecurity> security = new HashMap<>();
    /** Whether a delta link Graph no longer accepts fails the pass instead of starting its scope again. */
    private boolean failOnExpiredLink;
    /** Drives and lists of the current pass whose delta link Graph no longer accepted. */
    private final Set<SweepScope> resynced = new HashSet<>();
    /** The drives of the pass without the folder it is restricted to, and what says so. */
    private final Map<MicrosoftEntity, Exception> withoutFolder = new LinkedHashMap<>();
    /** Whether a drive of the pass has the folder it is restricted to, or the pass has none. */
    private boolean folderFound;
    /** Drives and lists whose sweep in the current pass goes on with one an earlier pass began. */
    private final Set<SweepScope> goingOn = new HashSet<>();
    private String runId = "";
    /** Where the next pass resumes, as far as the current one got. */
    private CrawlCursor.Builder cursor = CrawlCursor.newBuilder();

    /**
     * Creates a crawler with the first-revision defaults.
     *
     * @param config crawl scope and credentials
     * @param files the authorized files API
     * @param sink where changes and snapshots go
     */
    public MicrosoftCrawler(MicrosoftConnectorConfig config, GraphFiles files,
            MicrosoftChangeSink sink) {
        this(config, files, sink, Options.defaults(config));
    }

    /**
     * Creates a crawler with explicit options.
     *
     * @param config connection scope (drive allowlist, site) used when the options
     *        name no drives or sites
     * @param files the authorized files API
     * @param sink where changes and snapshots go
     * @param options what the pass covers and fetches
     */
    public MicrosoftCrawler(MicrosoftConnectorConfig config, GraphFiles files,
            MicrosoftChangeSink sink, Options options) {
        this(config, files, sink, options, null);
    }

    MicrosoftCrawler(MicrosoftConnectorConfig config, GraphFiles files, MicrosoftChangeSink sink,
            Options options, SiteWebs webs) {
        if (options.security() && webs == null) {
            throw new IllegalArgumentException("a security sync needs the SharePoint REST API");
        }
        if (options.followAccess() && !options.security()) {
            throw new IllegalArgumentException("a pass that follows access has to read security");
        }
        this.webs = webs;
        this.config = Objects.requireNonNull(config, "config");
        this.files = Objects.requireNonNull(files, "files");
        this.pager = new GraphPager(files.client());
        this.owners = new GroupOwners(pager);
        this.mapper = new MicrosoftMapper();
        this.sink = Objects.requireNonNull(sink, "sink");
        this.options = Objects.requireNonNull(options, "options");
        this.expander = new DriveItemExpander(files, mapper, new DriveItemExpander.Flags(
                options.listColumns(), options.permissions(), options.retentionLabel(),
                options.publication()));
    }

    /**
     * Makes a delta link Graph no longer accepts ({@code 410 Gone}) fail the
     * pass with {@link ExpiredDeltaLinkException} before anything of its
     * drive or list is emitted, instead of sweeping that scope in full again.
     *
     * @return this crawler
     */
    MicrosoftCrawler failOnExpiredLink() {
        this.failOnExpiredLink = true;
        return this;
    }

    /**
     * Whether Graph no longer accepted the delta link of a drive or list in
     * the current pass, so the scope was swept in full again.
     *
     * @param scope the drive or list
     * @return true when its link was rejected
     */
    boolean resynced(SweepScope scope) {
        return resynced.contains(scope);
    }

    /**
     * Whether the sweep of a drive or list in the current pass goes on with
     * one that an earlier pass began.
     *
     * @param scope the drive or list
     * @return false for one that began, or started over, in this pass
     */
    boolean goesOn(SweepScope scope) {
        return goingOn.contains(scope);
    }

    /** A delta link of the pass's cursor that Graph no longer accepts. */
    static final class ExpiredDeltaLinkException extends IOException {

        private static final long serialVersionUID = 1L;

        /** The drive or list whose link expired. */
        private final transient SweepScope scope;

        ExpiredDeltaLinkException(SweepScope scope) {
            super("Graph no longer accepts the delta link of " + scope.kind() + " scope " + scope.id());
            this.scope = scope;
        }

        /** @return the drive or list whose link expired */
        SweepScope scope() {
            return scope;
        }
    }

    /**
     * Runs the pass. A site, drive or list that cannot be read, and an item
     * that cannot, is reported to the sink, and the pass goes on with the
     * next one. A drive without the folder the pass is restricted to is
     * reported only when no drive of the pass has it. The request budget the connection's clients used while it ran
     * is logged when it ends.
     *
     * @return whether it was a full sweep, and the next cursor
     * @throws IOException if a Graph call fails for a reason every other call meets too
     *         ({@link ReadFailures#endsPass})
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public Result crawl() throws IOException, InterruptedException {
        runId = UUID.randomUUID().toString();
        cursor = options.since().toBuilder();
        security.clear();
        resynced.clear();
        withoutFolder.clear();
        folderFound = false;
        goingOn.clear();
        GraphClient.Usage usage = files.client().measure();
        try {
            return new Result(pass(), cursor.build());
        } finally {
            usage.close();
            LOG.log(System.Logger.Level.INFO, "crawl pass {0}: {1} requests, at most {2} in "
                    + "flight, {3} answered 429 or 503, {4} ms waited for the request budget",
                    runId, String.valueOf(usage.requests()),
                    String.valueOf(usage.peakInFlight()), String.valueOf(usage.throttled()),
                    String.valueOf(usage.waited().toMillis()));
        }
    }

    /** The reads of one drive or list. */
    @FunctionalInterface
    private interface Read {
        /** Returns whether everything it holds was enumerated. */
        boolean run() throws IOException, InterruptedException;
    }

    /** The pass {@link #crawl} measures; returns whether every sweep was a full enumeration. */
    private boolean pass() throws IOException, InterruptedException {
        boolean full = true;
        Set<String> swept = new HashSet<>();
        List<String> sites = scopeSites();
        for (String siteId : sites) {
            full &= crawlSite(siteId, swept);
        }
        List<String> explicit = options.driveIds().isEmpty() && options.siteIds().isEmpty()
                ? config.driveIds() : options.driveIds();
        for (String driveId : explicit) {
            if (swept.add(driveId)) {
                full &= attempt(drive(Drive.newBuilder().setId(driveId).build()), () -> sweepDrive(
                        mapper.toDrive(pager.get(List.of(
                                GraphPaths.drive(driveId) + "?$select=" + GraphPaths.DRIVE_SELECT,
                                GraphPaths.drive(driveId)), Map.of()))));
            }
        }
        if (sites.isEmpty() && explicit.isEmpty()) {
            full &= sweepDrive(mapper.toDrive(files.meDrive()));
        }
        if (!folderFound) {
            withoutFolder.forEach(this::failed);
        }
        return full;
    }

    /**
     * Runs the reads of one drive or list; one that cannot be read is reported to the sink, and the
     * next pass starts it from where this one did.
     */
    private boolean attempt(MicrosoftEntity container, Read read) throws IOException, InterruptedException {
        try {
            return read.run();
        } catch (FolderScope.MissingFolderException e) {
            withoutFolder.put(container, e);
            return false;
        } catch (IOException | RuntimeException e) {
            if (ReadFailures.endsPass(e)) {
                throw e;
            }
            failed(container, e);
            return false;
        }
    }

    private void failed(MicrosoftEntity record, Exception cause) {
        LOG.log(System.Logger.Level.WARNING, "crawl pass {0}: {1} {2} could not be read: {3}", runId,
                MicrosoftEntities.kind(record), MicrosoftEntities.nativeId(record), cause.getMessage());
        sink.failed(record, cause);
    }

    private List<String> scopeSites() {
        if (!options.siteIds().isEmpty()) {
            return options.siteIds();
        }
        if (options.driveIds().isEmpty() && !config.hasDriveAllowlist() && !config.siteId().isBlank()) {
            return List.of(config.siteId());
        }
        return List.of();
    }

    /** Reads one site, its drives and its lists; returns whether all of it was enumerated in full. */
    private boolean crawlSite(String siteId, Set<String> swept) throws IOException, InterruptedException {
        Instant started = Instant.now();
        Site[] site = {Site.newBuilder().setId(siteId).build()};
        try {
            site[0] = mapper.toSite(pager.get(List.of(
                    "/sites/" + GraphPaths.site(siteId) + "?$select=" + GraphPaths.SITE_SELECT,
                    "/sites/" + GraphPaths.site(siteId)), Map.of()));
            return crawlSite(site[0], swept, started);
        } catch (IOException | RuntimeException e) {
            if (ReadFailures.endsPass(e)) {
                throw e;
            }
            failed(entity(site[0].getId()).setSite(site[0]).build(), e);
            return false;
        } finally {
            security.remove(site[0].getId());
        }
    }

    private boolean crawlSite(Site site, Set<String> swept, Instant started)
            throws IOException, InterruptedException {
        upsert(entity(site.getId()).setSite(site).build());
        if (options.security()) {
            SiteSecurity read = securityOf(site.getId());
            for (SiteGroupMembers group : read.groups()) {
                upsert(entity(MicrosoftEntityIds.siteGroup(site.getId(), group.getGroup().getId()))
                        .setSiteGroup(group).build());
            }
            upsert(entity(MicrosoftEntityIds.siteAdmins(site.getId())).setSiteAdmins(read.admins()).build());
            upsert(acl(read.site()));
        }
        boolean full = true;
        for (Drive drive : drives(site)) {
            if (swept.add(drive.getId())) {
                full &= attempt(drive(drive), () -> sweepDrive(drive));
            }
        }
        if (options.includeLists()) {
            for (SharePointList list : lists(site)) {
                full &= attempt(entity(list.getId()).setList(list).build(), () -> sweepList(site.getId(), list));
            }
        }
        sink.site(site.getId(), full, timestamp(started));
        return full;
    }

    private List<Drive> drives(Site site) throws IOException, InterruptedException {
        List<Drive> drives = new ArrayList<>();
        String base = "/sites/" + GraphPaths.site(site.getId()) + "/drives";
        pager.forEach(List.of(base + "?$select=" + GraphPaths.DRIVE_SELECT, base), Map.of(), node -> {
            Drive drive = mapper.toDrive(node, site.getId());
            boolean allowed = !config.hasDriveAllowlist() || config.driveIds().contains(drive.getId());
            if (allowed && (options.includeSystem() || !drive.getIsSystem())) {
                drives.add(drive);
            }
            return true;
        });
        return drives;
    }

    private List<SharePointList> lists(Site site) throws IOException, InterruptedException {
        List<SharePointList> lists = new ArrayList<>();
        String base = "/sites/" + GraphPaths.site(site.getId()) + "/lists";
        pager.forEach(List.of(base + "?$select=" + GraphPaths.LIST_SELECT, base), Map.of(), node -> {
            SharePointList list = mapper.toList(node, site.getId());
            boolean library = "documentLibrary".equals(list.getList().getTemplate());
            boolean hidden = list.getIsSystem() || list.getList().getHidden();
            if (!library && (options.includeSystem() || !hidden)) {
                lists.add(list);
            }
            return true;
        });
        return lists;
    }

    private boolean sweepDrive(Drive found) throws IOException, InterruptedException {
        MicrosoftSnapshot.Builder snapshot = MicrosoftSnapshot.newBuilder()
                .setSnapshotId(runId + "-" + found.getId())
                .setDriveId(found.getId())
                .setSiteId(found.getSiteId())
                .setStartedAt(timestamp(Instant.now()));
        ListSecurity acls = found.getSiteId().isEmpty() || found.getListId().isEmpty() ? null
                : secure(found.getSiteId(), found.getListId(), SweepScope.drive(found.getId()), snapshot);
        Drive drive = acls == null ? found : found.toBuilder().setAclOwnerId(acls.listOwner()).build();
        upsert(drive(drive));
        count(snapshot, "drive", 1);
        FolderScope folder = FolderScope.of(pager, drive.getId(), options.folderPath());
        folderFound = true;
        return sweep(new DriveItems(mapper, expander, folder, drive, acls, options.preferences(),
                options.publication()), acls, drive.getSiteId(), drive.getListId(), snapshot);
    }

    private boolean sweepList(String siteId, SharePointList found) throws IOException, InterruptedException {
        MicrosoftSnapshot.Builder snapshot = MicrosoftSnapshot.newBuilder()
                .setSnapshotId(runId + "-" + found.getId())
                .setSiteId(siteId)
                .setListId(found.getId())
                .setStartedAt(timestamp(Instant.now()));
        ListSecurity acls = secure(siteId, found.getId(),
                SweepScope.list(siteId, found.getId()), snapshot);
        SharePointList list = acls == null ? found
                : found.toBuilder().setAclOwnerId(acls.listOwner()).build();
        upsert(entity(list.getId()).setList(list).build());
        count(snapshot, "list", 1);
        ListItemReader reader = new ListItemReader(pager, mapper, siteId, list.getId(),
                options.listItemDriveItem(), options.listItemPermissions());
        return sweep(new ListItems(reader, siteId, list.getId(), acls), acls, siteId, list.getId(), snapshot);
    }

    /**
     * Emits the role assignments of a library or list and of its items that
     * have their own, and the deletion of those the change log says are gone.
     *
     * @return its security; null when the pass reads none
     */
    private ListSecurity secure(String siteId, String listId, SweepScope scope,
            MicrosoftSnapshot.Builder snapshot) throws IOException, InterruptedException {
        if (!options.security()) {
            return null;
        }
        PermissionMoves moves = securityOf(siteId).moves(scope);
        ListSecurity acls = securityOf(siteId).reader().list(listId, moves.items(listId));
        for (SiteAcl acl : acls.acls()) {
            upsert(acl(acl));
        }
        count(snapshot, "site_acl", acls.acls().size());
        for (SiteSecurable gone : moves.gone(siteId, listId, acls)) {
            emit(acl(SiteAcl.newBuilder().setSecurable(gone).build()), ChangeOperation.CHANGE_OPERATION_DELETE,
                    ChangeSource.CHANGE_SOURCE_DELTA, runId);
        }
        return acls;
    }

    /** Sweeps the items of a drive or list and sends its marker. */
    private boolean sweep(ItemSweep.Items items, ListSecurity acls, String siteId, String listId,
            MicrosoftSnapshot.Builder snapshot) throws IOException, InterruptedException {
        PermissionMoves moves = acls == null ? null : securityOf(siteId).moves(items.scope());
        FollowedAccess followed = acls == null || !options.followAccess() ? null : new FollowedAccess(
                securityOf(siteId).readers(), acls, CrawlCursors.readers(cursor, items.scope()));
        SweepProgress goesOn = cursor.getSweepsMap().get(items.scope().id());
        Set<String> moved = acls == null ? new LinkedHashSet<>() : new LinkedHashSet<>(acls.moved());
        ItemSweep.Position from = CrawlCursors.position(cursor, items.scope());
        boolean refused = acls != null && !acls.available();
        boolean again = moves != null && (moves.wholeList(listId) || from.refused() != refused);
        if (followed != null) {
            moved.addAll(followed.items());
            again |= followed.wholeList(!moves.token().isEmpty());
        }
        again |= moved.size() > MOVED_READ_LIMIT;
        ItemSweep.Output output = new ItemSweep.Output() {
            @Override
            public void item(ItemSweep.Found found, ChangeSource source, String readUnder) {
                emit(found.entity(), found.deleted() ? ChangeOperation.CHANGE_OPERATION_DELETE
                        : ChangeOperation.CHANGE_OPERATION_UPSERT, source, readUnder);
                count(snapshot, found.count(), 1);
            }

            @Override
            public void unread(MicrosoftEntity named, Exception cause) {
                failed(named, cause);
            }
        };
        if (goesOn != null && goesOn.getSecurityRefused() != refused) {
            goesOn = null;
        }
        if (goesOn == null && again && !from.link().isEmpty()) {
            // A full enumeration names no deleted item: those of the time since the link are read first.
            ItemSweep.Position changes = new ItemSweep.Position(from.link(), List.of());
            if (itemSweep(new DeletedItems(items), output, (nextLink, unread, resync) -> { })
                    .run(changes, List.of()).resynced()) {
                resynced.add(items.scope());
            }
            from = ItemSweep.Position.START;
        }
        SweepProgress.Builder fresh = SweepProgress.newBuilder().setStartedAt(snapshot.getStartedAt())
                .setSecurityChangeToken(moves == null ? "" : moves.token()).setSecurityRefused(refused)
                .setResynced(resynced.contains(items.scope()));
        if (followed != null) {
            fresh.setItemReaders(followed.next(true));
        }
        AtomicReference<SweepProgress> began = new AtomicReference<>(goesOn != null ? goesOn : fresh.build());
        ItemSweep itemSweep = itemSweep(items, output, (nextLink, unread, resync) -> sink.progress(items.scope(),
                began.get().toBuilder().setNextLink(nextLink).clearUnreadItems().addAllUnreadItems(unread)
                        .setResynced(began.get().getResynced() || resync).build()));
        ItemSweep.Outcome outcome;
        if (goesOn == null) {
            outcome = itemSweep.run(from, again ? List.of() : moved);
        } else {
            snapshot.setStartedAt(goesOn.getStartedAt());
            goingOn.add(items.scope());
            outcome = itemSweep.goOn(goesOn.getNextLink(), goesOn.getUnreadItemsList(), () -> {
                began.set(fresh.setStartedAt(timestamp(Instant.now())).build());
                snapshot.setStartedAt(fresh.getStartedAt());
                goingOn.remove(items.scope());
            });
        }
        if (outcome.resynced() || began.get().getResynced()) {
            resynced.add(items.scope());
        }
        ItemSweep.Position next = outcome.settled()
                ? outcome.next().at(began.get().getSecurityChangeToken(), refused) : outcome.next();
        ItemReaders readers = followed == null ? null
                : outcome.settled() ? began.get().getItemReaders() : followed.next(false);
        CrawlCursors.resume(cursor, items.scope(), next, readers);
        MicrosoftSnapshot marker = snapshot
                .setCursor(outcome.deltaLink())
                .setCompletedAt(timestamp(Instant.now()))
                .setSource(outcome.full() ? ChangeSource.CHANGE_SOURCE_CRAWL : ChangeSource.CHANGE_SOURCE_DELTA)
                .build();
        validator.requireValid(marker);
        CrawlCursor.Builder resume = CrawlCursor.newBuilder();
        CrawlCursors.resume(resume, items.scope(), next, readers);
        sink.snapshot(marker, resume.build());
        return outcome.full();
    }

    private ItemSweep itemSweep(ItemSweep.Items items, ItemSweep.Output output, ItemSweep.Progress progress) {
        return new ItemSweep(pager, files.client().limits().maxInFlight(), items, output, progress, runId,
                failOnExpiredLink);
    }

    private static void count(MicrosoftSnapshot.Builder snapshot, String key, long more) {
        snapshot.putEntityCounts(key, snapshot.getEntityCountsOrDefault(key, 0L) + more);
    }

    /** Emits a record that every pass lists: a site, its security, a drive or a list. */
    private void upsert(MicrosoftEntity record) {
        emit(record, ChangeOperation.CHANGE_OPERATION_UPSERT, ChangeSource.CHANGE_SOURCE_CRAWL, runId);
    }

    private void emit(MicrosoftEntity record, ChangeOperation operation, ChangeSource source, String readUnder) {
        MicrosoftChange change = MicrosoftChange.newBuilder()
                .setChangeId(UUID.randomUUID().toString())
                .setOperation(operation)
                .setEntity(record)
                .setCursor(readUnder)
                .setSource(source)
                .setOccurredAt(timestamp(Instant.now()))
                .build();
        try {
            validator.requireValid(change);
        } catch (StatusRuntimeException e) {
            throw new UnmappedRecordException(e);
        }
        sink.emit(change);
    }

    /** The SharePoint security of one site of the pass. */
    private final class SiteSecurity {
        private final String siteId;
        private final SharePointRest.Web web;
        private final SiteSecurityReader reader;
        /** Change token to what moved since then. */
        private final Map<String, PermissionMoves> moves = new HashMap<>();
        private List<SiteGroupMembers> groups;
        private SiteAdmins admins;
        private SiteAcl site;
        private FollowedAccess.SiteReaders readers;

        SiteSecurity(String siteId, SharePointRest.Web web) {
            this.siteId = siteId;
            this.web = web;
            this.reader = new SiteSecurityReader(web, siteId, owners);
        }

        SiteSecurityReader reader() {
            return reader;
        }

        /** The site's SharePoint groups with their members, read once in a pass. */
        List<SiteGroupMembers> groups() throws IOException, InterruptedException {
            if (groups == null) {
                groups = reader.groups();
            }
            return groups;
        }

        /** The site collection administrators, read once in a pass. */
        SiteAdmins admins() throws IOException, InterruptedException {
            if (admins == null) {
                admins = reader.admins();
            }
            return admins;
        }

        /** The site's own role assignments, read once in a pass. */
        SiteAcl site() throws IOException, InterruptedException {
            if (site == null) {
                site = reader.site();
            }
            return site;
        }

        /** What the role assignments of the site refer to. */
        FollowedAccess.SiteReaders readers() throws IOException, InterruptedException {
            if (readers == null) {
                readers = new FollowedAccess.SiteReaders(groups(), admins(), site());
            }
            return readers;
        }

        /**
         * What moved since the last sweep of a drive or list. The change log is read once for each
         * token the site's drives and lists resume from, before the first of them is swept.
         */
        PermissionMoves moves(SweepScope scope) throws IOException, InterruptedException {
            String token = CrawlCursors.position(options.since(), scope).changeToken();
            PermissionMoves known = moves.get(token);
            if (known == null) {
                known = PermissionMoves.read(web, siteId, token);
                moves.put(token, known);
            }
            return known;
        }
    }

    private SiteSecurity securityOf(String siteId) throws IOException, InterruptedException {
        SiteSecurity known = security.get(siteId);
        if (known == null) {
            known = new SiteSecurity(siteId, webs.web(siteId));
            security.put(siteId, known);
        }
        return known;
    }

    private static MicrosoftEntity acl(SiteAcl acl) {
        return entity(MicrosoftEntityIds.siteAcl(acl.getSecurable())).setSiteAcl(acl).build();
    }

    private static MicrosoftEntity drive(Drive drive) {
        return entity(drive.getId()).setDrive(drive).build();
    }

    /**
     * A record without its payload.
     *
     * @param entityId its id
     * @return the record, read now
     */
    static MicrosoftEntity.Builder entity(String entityId) {
        return MicrosoftEntity.newBuilder()
                .setEntityId(entityId)
                .setIngestedAt(timestamp(Instant.now()));
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond())
                .setNanos(instant.getNano())
                .build();
    }
}
