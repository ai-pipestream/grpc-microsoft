package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.ChangeSource;
import ai.pipestream.microsoft.v1.DeltaPreferences;
import ai.pipestream.microsoft.v1.DeltaResync;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.ListSiteChangesRequest;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteChangeObject;
import ai.pipestream.microsoft.v1.SiteChangeScope;
import ai.pipestream.microsoft.v1.SiteChangeType;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SiteSecurable;
import ai.pipestream.microsoft.v1.SyncCursor;
import ai.pipestream.microsoft.v1.SyncResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.Timestamp;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One bounded, delta-driven sync pass over OneDrive / SharePoint. Every drive in
 * scope is swept with {@code /drives/{id}/root/delta}: a full enumeration when
 * the incoming {@link SyncCursor} has no link for it, otherwise only the changes
 * since that link, deletes included (the {@code deleted} facet becomes a
 * {@code CHANGE_OPERATION_DELETE}). With {@link Options#includeLists()} the
 * non-library lists of the sites in scope are swept the same way through
 * {@code /lists/{id}/items/delta}. Graph's {@code 410 Gone} restarts that
 * drive's or list's enumeration from scratch and its snapshot reports
 * {@code CHANGE_SOURCE_CRAWL}. Each sweep ends with one {@link MicrosoftSnapshot}
 * carrying its new delta link and whether it was a full enumeration;
 * {@link Result#cursor()} gathers every link for the next pass.
 */
public final class MicrosoftCrawler {

    /** Default cap for inlined file bytes: 0, meaning none but what one message can hold. */
    public static final long DEFAULT_ATTACHMENT_MAX_BYTES = 0L;

    /** Count key for the drive root item a delta enumeration returns. */
    static final String COUNT_ROOT = "root";

    private static final System.Logger LOG = System.getLogger(MicrosoftCrawler.class.getName());

    /**
     * What one pass covers and fetches.
     *
     * @param driveIds drives to sweep in addition to the drives of {@code siteIds}
     * @param siteIds sites whose drives (and, with {@code includeLists}, lists) are swept
     * @param folderPath non-root path: only items under it are emitted
     * @param includeContent inline file bytes up to {@code maxInlineBytes}
     * @param maxInlineBytes largest binary to inline; 0 = what one message can hold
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
     * @param since the previous pass's cursor; empty = full enumeration
     */
    public record Options(List<String> driveIds, List<String> siteIds, String folderPath,
            boolean includeContent, long maxInlineBytes, boolean listColumns, boolean permissions,
            boolean retentionLabel, boolean publication, boolean includeLists,
            boolean listItemDriveItem, boolean listItemPermissions, DeltaPreferences preferences,
            boolean includeSystem, boolean security, SyncCursor since) {

        /** Copies the lists and defaults nulls. */
        public Options {
            driveIds = driveIds == null ? List.of() : List.copyOf(driveIds);
            siteIds = siteIds == null ? List.of() : List.copyOf(siteIds);
            folderPath = folderPath == null ? "" : folderPath;
            preferences = preferences == null ? DeltaPreferences.getDefaultInstance() : preferences;
            since = since == null ? SyncCursor.getDefaultInstance() : since;
        }

        /**
         * These options for a pass that resumes from {@code since}.
         *
         * @param since the previous pass's cursor; empty = full enumeration
         * @return a copy with {@code since} replaced
         */
        public Options withSince(SyncCursor since) {
            return new Options(driveIds, siteIds, folderPath, includeContent, maxInlineBytes,
                    listColumns, permissions, retentionLabel, publication, includeLists,
                    listItemDriveItem, listItemPermissions, preferences, includeSystem, security, since);
        }

        /**
         * The first-revision defaults: list columns on, nothing else, no content.
         *
         * @param config the connection's scope (drive allowlist, folder path)
         * @param includeContent whether to inline bytes
         * @param maxInlineBytes inline byte limit; 0 = none
         * @return the options
         */
        public static Options defaults(MicrosoftConnectorConfig config, boolean includeContent,
                long maxInlineBytes) {
            return new Options(List.of(), List.of(), config.folderPath(), includeContent,
                    maxInlineBytes, true, false, false, false, false, false, false,
                    DeltaPreferences.getDefaultInstance(), false, false,
                    SyncCursor.getDefaultInstance());
        }
    }

    /**
     * What a pass produced.
     *
     * @param runId the pass's run id (the cursor of its full-sweep changes)
     * @param fullSweep true when every sweep in the pass was a full enumeration
     * @param complete true when the pass enumerated everything the connection
     *        covers: every sweep was a full enumeration, at least one drive or
     *        list was swept, and the options named no narrower scope (drives,
     *        sites or folder) than the connection's own. Only then may a sink
     *        treat what the pass did not emit as gone
     * @param enumerated the kinds of entity a complete pass enumerated in
     *        full, and so the only kinds for which a sink may treat what the
     *        pass did not emit as gone; empty when the pass was not complete.
     *        Sites, drives and drive items are always among them. Lists and
     *        list items are only when the pass swept the lists of a site;
     *        site groups and admins only when it read the security of a
     *        site; ACLs only when it read security and left out no list that
     *        could hold one
     * @param scopes when the pass was not complete, the drives and lists it
     *        nevertheless enumerated in full on their own: a drive or list
     *        with no delta link yet, or one whose link Graph rejected with
     *        {@code 410 Gone} and that was read again from scratch. Inside
     *        each a sink may treat what the pass did not emit as gone. A
     *        drive swept under a folder other than the connection's own is
     *        not among them. Empty when the pass was complete, because
     *        {@code enumerated} then covers every one of them
     * @param cursor every delta link for the next pass (links of drives and lists
     *        outside this pass's scope are carried over unchanged)
     */
    public record Result(String runId, boolean fullSweep, boolean complete,
            Set<MicrosoftEntity.EntityCase> enumerated, Set<SweepScope> scopes,
            SyncCursor cursor) {

        /**
         * Copies the sets.
         *
         * @param runId the pass's run id
         * @param fullSweep whether every sweep was a full enumeration
         * @param complete whether the pass covered the whole connection in full
         * @param enumerated the kinds enumerated in full
         * @param scopes the drives and lists enumerated in full on their own
         * @param cursor the delta links for the next pass
         */
        public Result {
            enumerated = Collections.unmodifiableSet(enumerated.isEmpty()
                    ? EnumSet.noneOf(MicrosoftEntity.EntityCase.class)
                    : EnumSet.copyOf(enumerated));
            scopes = Collections.unmodifiableSet(new java.util.LinkedHashSet<>(scopes));
        }
    }

    /**
     * More moved items than this in one list are read again with a full
     * sweep of the list instead of one by one.
     */
    static final int MOVED_READ_LIMIT = 200;

    /**
     * What a site's change log says happened to role assignments since the
     * last pass.
     *
     * @param items list id to the ids of its items that got or lost their own
     *        role assignments
     * @param dropped list id to the ids of its items that lost their own
     * @param lists ids of the lists that got or lost their own
     * @param droppedLists ids of the lists that lost their own
     * @param everything whether the log could not be read from the last
     *        pass's token, so any item may have moved
     */
    record Rescoped(Map<String, Set<String>> items, Map<String, Set<String>> dropped,
            Set<String> lists, Set<String> droppedLists, boolean everything) {

        /** Nothing moved. */
        static final Rescoped NONE = new Rescoped(Map.of(), Map.of(), Set.of(), Set.of(), false);

        /** Ids of the list's items that got or lost their own role assignments. */
        Set<String> items(String listId) {
            return items.getOrDefault(key(listId), Set.of());
        }

        /** Ids of the list's items that lost their own role assignments. */
        Set<String> dropped(String listId) {
            return dropped.getOrDefault(key(listId), Set.of());
        }

        /** Whether every item of the list may point at other role assignments. */
        boolean wholeList(String listId) {
            return everything || lists.contains(key(listId));
        }

        /** Whether the list lost its own role assignments. */
        boolean droppedList(String listId) {
            return droppedLists.contains(key(listId));
        }

        static String key(String listId) {
            return listId.toLowerCase(Locale.ROOT);
        }
    }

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
    private final MicrosoftMapper mapper;
    private final MicrosoftChangeSink sink;
    private final Options options;
    private final DriveItemExpander expander;
    private final MicrosoftValidator validator = MicrosoftValidator.create();
    private final SiteWebs webs;
    private final Map<String, SiteSecurityReader> security = new HashMap<>();
    private final Map<String, SharePointRest.Web> sites = new HashMap<>();
    /** Site id to what its change log says of this pass. */
    private final Map<String, Rescoped> rescoped = new HashMap<>();
    /** Whether a delta link Graph no longer accepts fails the pass instead of starting its scope again. */
    private boolean failOnExpiredLink;
    /** Drives and lists of the current pass whose delta link Graph no longer accepted. */
    private final Set<SweepScope> resynced = new HashSet<>();

    /** Drive and list sweeps of the current pass; the pass runs them one after another. */
    private int sweeps;
    /** Drives and lists the current pass enumerated in full, in sweep order. */
    private final Set<SweepScope> crawled = new java.util.LinkedHashSet<>();

    /**
     * Creates a crawler with the first-revision defaults, without inlining bytes.
     *
     * @param config crawl scope and credentials
     * @param files the authorized files API
     * @param sink where changes and snapshots go
     */
    public MicrosoftCrawler(MicrosoftConnectorConfig config, GraphFiles files,
            MicrosoftChangeSink sink) {
        this(config, files, sink, Options.defaults(config, false, 0));
    }

    /**
     * Creates a crawler with the first-revision defaults. When
     * {@code includeContent} is set, file bytes up to {@code attachmentMaxBytes}
     * (0 = no limit) are inlined on each drive item.
     *
     * @param config crawl scope and credentials
     * @param files the authorized files API
     * @param sink where changes and snapshots go
     * @param attachmentMaxBytes inline file byte limit; 0 = none, never negative
     * @param includeContent whether to fetch file content
     */
    public MicrosoftCrawler(MicrosoftConnectorConfig config, GraphFiles files,
            MicrosoftChangeSink sink, long attachmentMaxBytes, boolean includeContent) {
        this(config, files, sink, Options.defaults(config, includeContent, attachmentMaxBytes));
        if (attachmentMaxBytes < 0) {
            throw new IllegalArgumentException("attachmentMaxBytes must not be negative");
        }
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
        this.webs = webs;
        this.config = Objects.requireNonNull(config, "config");
        this.files = Objects.requireNonNull(files, "files");
        this.pager = new GraphPager(files.client());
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
     * Runs the pass. The request budget the connection's clients used while
     * it ran is logged when it ends.
     *
     * @return the run id, whether it was a full sweep, and the next cursor
     * @throws IOException if a Graph call fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public Result crawl() throws IOException, InterruptedException {
        String runId = UUID.randomUUID().toString();
        GraphClient.Usage usage = files.client().measure();
        try {
            return pass(runId);
        } finally {
            usage.close();
            LOG.log(System.Logger.Level.INFO, "sync pass {0}: {1} requests, at most {2} in "
                    + "flight, {3} answered 429 or 503, {4} ms waited for the request budget",
                    runId, String.valueOf(usage.requests()),
                    String.valueOf(usage.peakInFlight()), String.valueOf(usage.throttled()),
                    String.valueOf(usage.waited().toMillis()));
        }
    }

    /** The pass {@link #crawl} measures. */
    private Result pass(String runId) throws IOException, InterruptedException {
        SyncCursor.Builder cursor = options.since().toBuilder();
        boolean incrementalPass = options.since().getDriveDeltaLinksCount() > 0
                || options.since().getListDeltaLinksCount() > 0;
        ChangeSource passSource = incrementalPass ? ChangeSource.CHANGE_SOURCE_DELTA
                : ChangeSource.CHANGE_SOURCE_CRAWL;
        boolean fullSweep = true;
        sweeps = 0;
        crawled.clear();
        rescoped.clear();
        resynced.clear();

        List<Site> sites = new ArrayList<>();
        for (String siteId : scopeSites()) {
            Site site = mapper.toSite(pager.get(List.of(
                    "/sites/" + GraphPaths.site(siteId) + "?$select=" + GraphPaths.SITE_SELECT,
                    "/sites/" + GraphPaths.site(siteId)), Map.of()));
            sites.add(site);
            emit(entity(site.getId()).setSite(site).build(), ChangeOperation.CHANGE_OPERATION_UPSERT,
                    passSource, runId);
            if (options.security()) {
                SiteSecurityReader reader = securityOf(site.getId());
                for (SiteGroupMembers group : reader.groups()) {
                    emit(entity(MicrosoftEntityIds.siteGroup(site.getId(), group.getGroup().getId()))
                            .setSiteGroup(group).build(), ChangeOperation.CHANGE_OPERATION_UPSERT,
                            passSource, runId);
                }
                emit(entity(MicrosoftEntityIds.siteAdmins(site.getId())).setSiteAdmins(reader.admins()).build(),
                        ChangeOperation.CHANGE_OPERATION_UPSERT, passSource, runId);
                emitAcl(reader.site(), passSource, runId);
            }
        }
        for (Drive drive : scopeDrives(sites)) {
            fullSweep &= sweepDrive(drive, runId, passSource, cursor);
        }
        if (options.includeLists()) {
            for (Site site : sites) {
                fullSweep &= sweepLists(site, runId, passSource, cursor);
            }
        }
        boolean complete = fullSweep && sweeps > 0 && coversConnectionScope();
        return new Result(runId, fullSweep, complete,
                complete ? enumeratedKinds(!sites.isEmpty(), options.includeLists(),
                        options.security()) : Set.of(),
                complete ? Set.of() : crawled,
                cursor.build());
    }

    /**
     * The kinds of entity a complete pass reads in full. Lists and security
     * are read per site and only on request, so a pass without a site in
     * scope, or without the flag, says nothing about them. ACLs hang off
     * sites, libraries and lists alike: with a site in scope they were all
     * read only when its lists were swept too.
     *
     * @param sitesInScope whether the pass read at least one site
     * @param includeLists whether the pass swept the lists of its sites
     * @param security whether the pass read SharePoint security
     * @return the kinds; sites, drives and drive items always
     */
    static Set<MicrosoftEntity.EntityCase> enumeratedKinds(boolean sitesInScope,
            boolean includeLists, boolean security) {
        Set<MicrosoftEntity.EntityCase> kinds = EnumSet.of(MicrosoftEntity.EntityCase.SITE,
                MicrosoftEntity.EntityCase.DRIVE, MicrosoftEntity.EntityCase.DRIVE_ITEM);
        boolean lists = includeLists && sitesInScope;
        if (lists) {
            kinds.add(MicrosoftEntity.EntityCase.LIST);
            kinds.add(MicrosoftEntity.EntityCase.LIST_ITEM);
        }
        if (security) {
            if (sitesInScope) {
                kinds.add(MicrosoftEntity.EntityCase.SITE_GROUP);
                kinds.add(MicrosoftEntity.EntityCase.SITE_ADMINS);
            }
            if (lists || !sitesInScope) {
                kinds.add(MicrosoftEntity.EntityCase.SITE_ACL);
            }
        }
        return kinds;
    }

    /**
     * Whether this pass sweeps everything the connection's configuration
     * covers. Options that name the same drives, or the same site, as the
     * configuration do; any other explicit drive or site list, or another
     * folder, is a narrower pass that says nothing about the rest.
     */
    private boolean coversConnectionScope() {
        if (!coversConnectionFolder()) {
            return false;
        }
        if (options.driveIds().isEmpty() && options.siteIds().isEmpty()) {
            return true;
        }
        if (config.hasDriveAllowlist()) {
            return options.siteIds().isEmpty()
                    && Set.copyOf(options.driveIds()).equals(Set.copyOf(config.driveIds()));
        }
        return !config.siteId().isBlank() && options.driveIds().isEmpty()
                && Set.copyOf(options.siteIds()).equals(Set.of(config.siteId()));
    }

    /**
     * Whether a drive sweep of this pass reads everything the connection
     * covers in that drive: the pass's folder is the connection's own.
     */
    private boolean coversConnectionFolder() {
        return GraphPaths.encodePath(options.folderPath())
                .equals(GraphPaths.encodePath(config.folderPath()));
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

    private List<Drive> scopeDrives(List<Site> sites) throws IOException, InterruptedException {
        Map<String, Drive> drives = new LinkedHashMap<>();
        List<String> explicit = options.driveIds().isEmpty() && options.siteIds().isEmpty()
                ? config.driveIds() : options.driveIds();
        for (String driveId : explicit) {
            Drive drive = mapper.toDrive(pager.get(List.of(
                    GraphPaths.drive(driveId) + "?$select=" + GraphPaths.DRIVE_SELECT,
                    GraphPaths.drive(driveId)), Map.of()));
            drives.putIfAbsent(drive.getId(), drive);
        }
        for (Site site : sites) {
            String base = "/sites/" + GraphPaths.site(site.getId()) + "/drives";
            pager.forEach(List.of(base + "?$select=" + GraphPaths.DRIVE_SELECT, base), Map.of(), node -> {
                Drive drive = mapper.toDrive(node, site.getId());
                boolean allowed = !config.hasDriveAllowlist() || config.driveIds().contains(drive.getId());
                if (allowed && (options.includeSystem() || !drive.getIsSystem())) {
                    drives.putIfAbsent(drive.getId(), drive);
                }
                return true;
            });
        }
        if (drives.isEmpty() && explicit.isEmpty() && sites.isEmpty()) {
            Drive me = mapper.toDrive(files.meDrive());
            drives.put(me.getId(), me);
        }
        return new ArrayList<>(drives.values());
    }

    /** Returns whether the sweep was a full enumeration. */
    private boolean sweepDrive(Drive found, String runId, ChangeSource passSource,
            SyncCursor.Builder cursor) throws IOException, InterruptedException {
        sweeps++;
        Instant started = Instant.now();
        Map<String, Long> counts = new TreeMap<>();
        boolean secured = options.security() && !found.getSiteId().isEmpty()
                && !found.getListId().isEmpty();
        Rescoped moves = secured ? rescopedOf(found.getSiteId(), cursor) : Rescoped.NONE;
        SiteSecurityReader.ListSecurity acls = secured ? securityOf(found.getSiteId())
                .list(found.getListId(), moves.items(found.getListId())) : null;
        if (acls != null) {
            for (SiteAcl acl : acls.acls()) {
                emitAcl(acl, passSource, runId);
            }
            counts.merge("site_acl", (long) acls.acls().size(), Long::sum);
            dropAcls(found.getSiteId(), found.getListId(), acls, moves, passSource, runId);
        }
        Drive drive = acls == null ? found : found.toBuilder().setAclOwnerId(acls.listOwner()).build();
        emit(entity(drive.getId()).setDrive(drive).build(), ChangeOperation.CHANGE_OPERATION_UPSERT,
                passSource, runId);
        counts.merge("drive", 1L, Long::sum);
        String link = acls != null && sweepAgain(acls, moves, found.getListId()) ? ""
                : cursor.getDriveDeltaLinksOrDefault(drive.getId(), "");
        Set<String> moved = new LinkedHashSet<>(acls == null ? Set.of() : acls.moved());
        ChangeSource[] source = {link.isEmpty() ? ChangeSource.CHANGE_SOURCE_CRAWL
                : ChangeSource.CHANGE_SOURCE_DELTA};
        String changeCursor = link.isEmpty() ? runId : link;
        String[] readUnder = {changeCursor};
        FolderScope scope = FolderScope.of(pager, drive.getId(), options.folderPath());
        String base = GraphPaths.drive(drive.getId()) + "/root/delta";
        GraphPager.DeltaOutcome outcome = pager.delta(
                List.of(base + "?$select=" + GraphPaths.driveItemSelect(options.publication()), base),
                link, DeltaHeaders.prefer(options.preferences()), new GraphPager.DeltaVisitor() {
                    @Override
                    public void resync(DeltaResync resync) throws ExpiredDeltaLinkException {
                        if (failOnExpiredLink) {
                            throw new ExpiredDeltaLinkException(SweepScope.drive(drive.getId()));
                        }
                        resynced.add(SweepScope.drive(drive.getId()));
                        source[0] = ChangeSource.CHANGE_SOURCE_CRAWL;
                        readUnder[0] = runId;
                    }

                    @Override
                    public void item(JsonNode node) throws IOException, InterruptedException {
                        DriveItem item = mapper.toDriveItem(node, drive.getId());
                        if (item.getId().isEmpty()) {
                            return;
                        }
                        moved.remove(item.getSharepointIds().getListItemId());
                        if (item.hasDeleted()) {
                            if (scope.containsDeleted(item)) {
                                emit(entity(item.getId()).setDriveItem(item).build(),
                                        ChangeOperation.CHANGE_OPERATION_DELETE, source[0], readUnder[0]);
                                counts.merge("deleted", 1L, Long::sum);
                            }
                            return;
                        }
                        if (scope.contains(item)) {
                            upsert(item, acls, source[0], readUnder[0], counts);
                        }
                    }
                });
        if (source[0] == ChangeSource.CHANGE_SOURCE_DELTA) {
            String select = GraphPaths.driveItemSelect(options.publication());
            for (String listItemId : moved) {
                String path = GraphPaths.listItem(drive.getSiteId(), drive.getListId(), listItemId)
                        + "/driveItem";
                JsonNode node = existing(List.of(path + "?$select=" + select, path));
                if (node != null) {
                    DriveItem item = mapper.toDriveItem(node, drive.getId());
                    if (!item.getId().isEmpty() && !item.hasDeleted() && scope.contains(item)) {
                        upsert(item, acls, source[0], readUnder[0], counts);
                    }
                }
            }
        }
        cursor.putDriveDeltaLinks(drive.getId(), outcome.deltaLink());
        snapshot(MicrosoftSnapshot.newBuilder()
                .setSnapshotId(runId + "-" + drive.getId())
                .setDriveId(drive.getId())
                .setSiteId(drive.getSiteId())
                .putAllEntityCounts(counts)
                .setCursor(outcome.deltaLink())
                .setStartedAt(timestamp(started))
                .setCompletedAt(timestamp(Instant.now()))
                .setSource(source[0])
                .build());
        boolean full = source[0] == ChangeSource.CHANGE_SOURCE_CRAWL;
        if (full && coversConnectionFolder()) {
            crawled.add(SweepScope.drive(drive.getId()));
        }
        return full;
    }

    /** Emits a drive item with everything the pass adds to it. */
    private void upsert(DriveItem found, SiteSecurityReader.ListSecurity acls, ChangeSource source,
            String readUnder, Map<String, Long> counts) throws IOException, InterruptedException {
        DriveItem item = expander.expand(found);
        if (acls != null) {
            item = item.toBuilder().setAclOwnerId(item.getIsRoot() ? acls.listOwner()
                    : acls.owner(item.getSharepointIds().getListItemId())).build();
        }
        MicrosoftChange change = change(entity(item.getId()).setDriveItem(item).build(),
                ChangeOperation.CHANGE_OPERATION_UPSERT, source, readUnder);
        if (options.includeContent()) {
            change = withContent(change);
        }
        emit(change);
        counts.merge(item.getIsRoot() ? COUNT_ROOT : item.hasFolder() ? "folder" : "file",
                1L, Long::sum);
    }

    /**
     * A drive item's change with the item's content state, and its bytes when
     * they are within the inline limit and fit in the {@code SyncResponse}
     * that carries the change.
     */
    private MicrosoftChange withContent(MicrosoftChange change)
            throws IOException, InterruptedException {
        long room = DriveItemExpander.inlineRoom(
                SyncResponse.newBuilder().setChange(change).build().getSerializedSize(), 3);
        DriveItem item = DriveItemExpander.withContent(files, change.getEntity().getDriveItem(),
                options.maxInlineBytes(), room);
        return change.toBuilder()
                .setEntity(change.getEntity().toBuilder().setDriveItem(item))
                .build();
    }

    /** GET one object; null when it is gone. */
    private JsonNode existing(List<String> candidates) throws IOException, InterruptedException {
        try {
            return pager.get(candidates, Map.of());
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
    }

    /** Returns whether every list sweep of the site was a full enumeration. */
    private boolean sweepLists(Site site, String runId, ChangeSource passSource,
            SyncCursor.Builder cursor) throws IOException, InterruptedException {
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
        boolean full = true;
        for (SharePointList list : lists) {
            full &= sweepList(site.getId(), list, runId, passSource, cursor);
        }
        return full;
    }

    private boolean sweepList(String siteId, SharePointList found, String runId,
            ChangeSource passSource, SyncCursor.Builder cursor) throws IOException, InterruptedException {
        sweeps++;
        Instant started = Instant.now();
        Map<String, Long> counts = new TreeMap<>();
        Rescoped moves = options.security() ? rescopedOf(siteId, cursor) : Rescoped.NONE;
        SiteSecurityReader.ListSecurity acls = options.security()
                ? securityOf(siteId).list(found.getId(), moves.items(found.getId())) : null;
        if (acls != null) {
            for (SiteAcl acl : acls.acls()) {
                emitAcl(acl, passSource, runId);
            }
            counts.merge("site_acl", (long) acls.acls().size(), Long::sum);
            dropAcls(siteId, found.getId(), acls, moves, passSource, runId);
        }
        SharePointList list = acls == null ? found
                : found.toBuilder().setAclOwnerId(acls.listOwner()).build();
        emit(entity(list.getId()).setList(list).build(), ChangeOperation.CHANGE_OPERATION_UPSERT,
                passSource, runId);
        counts.merge("list", 1L, Long::sum);
        String key = SyncCursors.listKey(siteId, list.getId());
        String link = acls != null && sweepAgain(acls, moves, list.getId()) ? ""
                : cursor.getListDeltaLinksOrDefault(key, "");
        Set<String> moved = new LinkedHashSet<>(acls == null ? Set.of() : acls.moved());
        ChangeSource[] source = {link.isEmpty() ? ChangeSource.CHANGE_SOURCE_CRAWL
                : ChangeSource.CHANGE_SOURCE_DELTA};
        String[] readUnder = {link.isEmpty() ? runId : link};
        ListItemReader reader = new ListItemReader(pager, mapper, siteId, list.getId(),
                options.listItemDriveItem(), options.listItemPermissions());
        GraphPager.DeltaOutcome outcome = pager.delta(reader.deltaCandidates(), link, Map.of(),
                new GraphPager.DeltaVisitor() {
                    @Override
                    public void resync(DeltaResync resync) throws ExpiredDeltaLinkException {
                        if (failOnExpiredLink) {
                            throw new ExpiredDeltaLinkException(SweepScope.list(siteId, list.getId()));
                        }
                        resynced.add(SweepScope.list(siteId, list.getId()));
                        source[0] = ChangeSource.CHANGE_SOURCE_CRAWL;
                        readUnder[0] = runId;
                    }

                    @Override
                    public void item(JsonNode node) throws IOException, InterruptedException {
                        ListItem item = reader.read(node);
                        if (item.getId().isEmpty()) {
                            return;
                        }
                        moved.remove(item.getId());
                        upsert(item, acls, source[0], readUnder[0], counts);
                    }
                });
        if (source[0] == ChangeSource.CHANGE_SOURCE_DELTA) {
            for (String itemId : moved) {
                JsonNode node = existing(reader.itemCandidates(itemId));
                if (node != null) {
                    ListItem item = reader.read(node);
                    if (!item.getId().isEmpty()) {
                        upsert(item, acls, source[0], readUnder[0], counts);
                    }
                }
            }
        }
        cursor.putListDeltaLinks(key, outcome.deltaLink());
        snapshot(MicrosoftSnapshot.newBuilder()
                .setSnapshotId(runId + "-" + list.getId())
                .setSiteId(siteId)
                .setListId(list.getId())
                .putAllEntityCounts(counts)
                .setCursor(outcome.deltaLink())
                .setStartedAt(timestamp(started))
                .setCompletedAt(timestamp(Instant.now()))
                .setSource(source[0])
                .build());
        boolean full = source[0] == ChangeSource.CHANGE_SOURCE_CRAWL;
        if (full) {
            crawled.add(SweepScope.list(siteId, list.getId()));
        }
        return full;
    }

    /** Emits a list item, or its deletion, with the role assignments that apply to it. */
    private void upsert(ListItem found, SiteSecurityReader.ListSecurity acls, ChangeSource source,
            String readUnder, Map<String, Long> counts) {
        boolean deleted = found.hasDeleted();
        ListItem item = acls != null && !deleted
                ? found.toBuilder().setAclOwnerId(acls.owner(found.getId())).build() : found;
        emit(entity(MicrosoftEntityIds.listItem(item)).setListItem(item).build(),
                deleted ? ChangeOperation.CHANGE_OPERATION_DELETE : ChangeOperation.CHANGE_OPERATION_UPSERT,
                source, readUnder);
        counts.merge(deleted ? "deleted" : "list_item", 1L, Long::sum);
    }

    /**
     * What the site's change log says happened to role assignments since the
     * last pass. Read once per pass, before the security of the site's lists,
     * and leaves the token for the next pass in {@code cursor}.
     */
    private Rescoped rescopedOf(String siteId, SyncCursor.Builder cursor)
            throws IOException, InterruptedException {
        Rescoped known = rescoped.get(siteId);
        if (known != null) {
            return known;
        }
        SharePointRest.Web web = webOf(siteId);
        ListSiteChangesRequest end = ListSiteChangesRequest.newBuilder().setSiteId(siteId)
                .setScope(SiteChangeScope.SITE_CHANGE_SCOPE_WEB).setChangeToken(SiteChanges.LATEST).build();
        String since = options.since().getSecurityChangeTokensOrDefault(siteId, "");
        Map<String, Set<String>> items = new HashMap<>();
        Map<String, Set<String>> dropped = new HashMap<>();
        Set<String> lists = new LinkedHashSet<>();
        Set<String> droppedLists = new LinkedHashSet<>();
        boolean everything = false;
        String token;
        try {
            if (since.isEmpty()) {
                token = SiteChanges.read(web, end, change -> { });
            } else {
                String read = null;
                try {
                    read = SiteChanges.read(web, end.toBuilder().setChangeToken(since)
                            .addObjects(SiteChangeObject.SITE_CHANGE_OBJECT_ITEM)
                            .addObjects(SiteChangeObject.SITE_CHANGE_OBJECT_LIST)
                            .addTypes(SiteChangeType.SITE_CHANGE_TYPE_SCOPE_ADD)
                            .addTypes(SiteChangeType.SITE_CHANGE_TYPE_SCOPE_DELETE).build(), change -> {
                                boolean gone = change.getType() == SiteChangeType.SITE_CHANGE_TYPE_SCOPE_DELETE;
                                String list = Rescoped.key(change.getListId());
                                if (change.getObject() == SiteChangeObject.SITE_CHANGE_OBJECT_LIST) {
                                    lists.add(list);
                                    if (gone) {
                                        droppedLists.add(list);
                                    }
                                } else if (!change.getItemId().isEmpty()) {
                                    items.computeIfAbsent(list, k -> new LinkedHashSet<>())
                                            .add(change.getItemId());
                                    if (gone) {
                                        dropped.computeIfAbsent(list, k -> new LinkedHashSet<>())
                                                .add(change.getItemId());
                                    }
                                }
                            });
                } catch (IllegalArgumentException e) {
                    // The token is not one SharePoint can read.
                } catch (GraphClient.GraphApiException e) {
                    if (!refusesToken(e)) {
                        throw e;
                    }
                }
                if (read == null) {
                    items.clear();
                    dropped.clear();
                    lists.clear();
                    droppedLists.clear();
                    everything = true;
                    read = SiteChanges.read(web, end, change -> { });
                }
                token = read;
            }
        } catch (GraphClient.GraphApiException e) {
            if (e.status() != 401 && e.status() != 403) {
                throw e;
            }
            // The log is not readable with this grant: the pass goes on without it.
            items.clear();
            dropped.clear();
            lists.clear();
            droppedLists.clear();
            everything = false;
            token = "";
        }
        if (token.isEmpty()) {
            cursor.removeSecurityChangeTokens(siteId);
        } else {
            cursor.putSecurityChangeTokens(siteId, token);
        }
        Rescoped read = new Rescoped(items, dropped, lists, droppedLists, everything);
        rescoped.put(siteId, read);
        return read;
    }

    /**
     * Whether a failed read of the change log is put down to the token: any
     * HTTP answer that is not about the caller or the load. The end of the
     * log is read next, and that fails too when the site itself is down.
     */
    private static boolean refusesToken(GraphClient.GraphApiException e) {
        return e.status() >= 400 && e.status() != 401 && e.status() != 403 && e.status() != 429
                && e.status() != 503;
    }

    /** Whether a list's delta link is set aside so every item is read again. */
    private static boolean sweepAgain(SiteSecurityReader.ListSecurity acls, Rescoped moves, String listId) {
        return moves.wholeList(listId) || acls.moved().size() > MOVED_READ_LIMIT;
    }

    /** Emits the deletion of role assignments the change log says are gone. */
    private void dropAcls(String siteId, String listId, SiteSecurityReader.ListSecurity acls,
            Rescoped moves, ChangeSource source, String cursor) {
        if (!acls.available()) {
            return;
        }
        List<SiteSecurable> gone = new ArrayList<>();
        for (String itemId : moves.dropped(listId)) {
            gone.add(SiteSecurable.newBuilder().setListItem(ListItemRef.newBuilder()
                    .setSiteId(siteId).setListId(listId).setItemId(itemId)).build());
        }
        if (moves.droppedList(listId)) {
            gone.add(SiteSecurable.newBuilder().setList(ListRef.newBuilder()
                    .setSiteId(siteId).setListId(listId)).build());
        }
        for (SiteSecurable securable : gone) {
            String id = MicrosoftEntityIds.siteAcl(securable);
            if (acls.acls().stream().noneMatch(acl -> acl.getSecurable().equals(securable))) {
                emit(entity(id).setSiteAcl(SiteAcl.newBuilder().setSecurable(securable)).build(),
                        ChangeOperation.CHANGE_OPERATION_DELETE, source, cursor);
            }
        }
    }

    private void emit(MicrosoftEntity entity, ChangeOperation operation, ChangeSource source,
            String cursor) {
        emit(change(entity, operation, source, cursor));
    }

    private static MicrosoftChange change(MicrosoftEntity entity, ChangeOperation operation,
            ChangeSource source, String cursor) {
        return MicrosoftChange.newBuilder()
                .setChangeId(UUID.randomUUID().toString())
                .setOperation(operation)
                .setEntity(entity)
                .setCursor(cursor)
                .setSource(source)
                .setOccurredAt(timestamp(Instant.now()))
                .build();
    }

    private void emit(MicrosoftChange change) {
        validator.requireValid(change);
        sink.emit(change);
    }

    private SiteSecurityReader securityOf(String siteId) throws IOException, InterruptedException {
        SiteSecurityReader reader = security.get(siteId);
        if (reader == null) {
            reader = new SiteSecurityReader(webOf(siteId), siteId);
            security.put(siteId, reader);
        }
        return reader;
    }

    private SharePointRest.Web webOf(String siteId) throws IOException, InterruptedException {
        SharePointRest.Web web = sites.get(siteId);
        if (web == null) {
            web = webs.web(siteId);
            sites.put(siteId, web);
        }
        return web;
    }

    private void emitAcl(SiteAcl acl, ChangeSource source, String cursor) {
        emit(entity(MicrosoftEntityIds.siteAcl(acl.getSecurable())).setSiteAcl(acl).build(),
                ChangeOperation.CHANGE_OPERATION_UPSERT, source, cursor);
    }

    private void snapshot(MicrosoftSnapshot snapshot) {
        validator.requireValid(snapshot);
        sink.snapshot(snapshot);
    }

    private static MicrosoftEntity.Builder entity(String entityId) {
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

    /**
     * Restricts a whole-drive delta feed to one folder subtree. Delta records carry
     * no parent path, so membership is decided by walking parent ids (each unknown
     * ancestor costs one {@code GET ?$select=id,parentReference}, cached).
     */
    static final class FolderScope {
        private final GraphPager pager;
        private final String driveId;
        private final String folderId;
        private final Map<String, Boolean> inside = new HashMap<>();

        private FolderScope(GraphPager pager, String driveId, String folderId) {
            this.pager = pager;
            this.driveId = driveId;
            this.folderId = folderId;
            if (folderId != null) {
                inside.put(folderId, Boolean.TRUE);
            }
        }

        static FolderScope of(GraphPager pager, String driveId, String folderPath)
                throws IOException, InterruptedException {
            if (GraphPaths.encodePath(folderPath).isEmpty()) {
                return new FolderScope(pager, driveId, null);
            }
            JsonNode folder = pager.get(List.of(GraphPaths.itemByPath(driveId, folderPath)
                    + "?$select=id"), Map.of());
            return new FolderScope(pager, driveId, folder.path("id").asText());
        }

        boolean contains(DriveItem item) throws IOException, InterruptedException {
            if (folderId == null) {
                return true;
            }
            if (item.getId().equals(folderId)) {
                return false;
            }
            boolean in = ancestorInside(item.getParentId());
            if (item.hasFolder()) {
                inside.put(item.getId(), in);
            }
            return in;
        }

        boolean containsDeleted(DriveItem item) throws IOException, InterruptedException {
            if (folderId == null) {
                return true;
            }
            if (item.getParentId().isEmpty()) {
                return true;
            }
            try {
                return ancestorInside(item.getParentId());
            } catch (GraphClient.GraphApiException e) {
                if (e.status() == 404) {
                    return true;
                }
                throw e;
            }
        }

        private boolean ancestorInside(String parentId) throws IOException, InterruptedException {
            List<String> chain = new ArrayList<>();
            String current = parentId;
            Boolean verdict = null;
            while (current != null && !current.isEmpty()) {
                Boolean known = inside.get(current);
                if (known != null) {
                    verdict = known;
                    break;
                }
                chain.add(current);
                JsonNode node = pager.get(List.of(GraphPaths.item(driveId, current)
                        + "?$select=id,parentReference"), Map.of());
                current = node.path("parentReference").path("id").asText("");
            }
            boolean result = verdict != null && verdict;
            for (String id : chain) {
                inside.put(id, result);
            }
            return result;
        }
    }
}
