package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.ChangeSource;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExpiredCursorPolicy;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.ScopeProgress;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.ListItemInclude;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.SweepProgress;
import ai.pipestream.server.SweepCursors;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.io.IOException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.pipestream.microsoft.ConnectorErrors.invalid;

/**
 * One Extract pass of the connector platform: runs the crawler over the sites
 * a request covers, each drive and list from its cursor when the request
 * holds one and in full otherwise, and turns what the crawler emits into the
 * platform's changes, scope markers and the pass marker. After each page of a
 * drive or list it sweeps in full it sends where the sweep goes on, and a
 * request that holds that goes on with the sweep. Entra users, groups
 * and group members are read ({@link DirectoryPass}) only when the request's
 * kinds name them, from the connection-wide cursor.
 */
final class MicrosoftExtract {

    /** The kinds a pass emits. */
    static final Set<String> EXTRACTED = Set.of(MicrosoftKinds.SITE, MicrosoftKinds.DRIVE, "drive_item",
            MicrosoftKinds.LIST, "list_item", "site_group", "site_acl", "site_admins", DirectoryPass.USER,
            DirectoryPass.GROUP, DirectoryPass.GROUP_MEMBER);

    private static final System.Logger LOG = System.getLogger(MicrosoftExtract.class.getName());

    private final MicrosoftSessions.Session session;
    private final MicrosoftCrawler.SiteWebs webs;
    private final MicrosoftFetch fetch;
    private final InstantSource clock;

    /**
     * Creates the pass runner of one connection.
     *
     * @param session the connection's Graph session
     * @param webs the SharePoint REST API of a site, for passes that read security
     * @param fetch reads a changed Entra user or group again
     * @param clock the time source of observed times and markers
     */
    MicrosoftExtract(MicrosoftSessions.Session session, MicrosoftCrawler.SiteWebs webs, MicrosoftFetch fetch,
            InstantSource clock) {
        this.session = session;
        this.webs = webs;
        this.fetch = fetch;
        this.clock = clock;
    }

    /**
     * Whether a pass reads sites: unless its kinds name directory kinds alone.
     *
     * @param request the pass
     * @return false when every kind it names is a directory kind
     */
    static boolean readsSites(ExtractRequest request) {
        return request.getKindsCount() == 0 || !DirectoryPass.KINDS.containsAll(request.getKindsList());
    }

    /**
     * Checks what a pass can be refused for before it reads the tenant: its
     * kinds, its scopes, its cursors and its expired-cursor policy.
     *
     * @param request the pass
     * @param namedSites the connection's {@code site_ids}; empty = every site
     * @param certificate whether the connection signs in with a certificate
     * @return the drive and list links, security tokens and sweeps that go on of {@code since}, merged
     * @throws StatusRuntimeException INVALID_ARGUMENT for a request the connector
     *         cannot run; FAILED_PRECONDITION for security without a certificate
     */
    CrawlCursor check(ExtractRequest request, List<String> namedSites, boolean certificate) {
        String connectionId = request.getConnection().getConnectionId();
        for (String kind : request.getKindsList()) {
            if (!EXTRACTED.contains(kind)) {
                throw invalid("kind " + kind + " is not a kind Extract emits");
            }
        }
        if (request.getOnExpiredCursor() == ExpiredCursorPolicy.UNRECOGNIZED) {
            throw invalid("on_expired_cursor is a value this connector does not know");
        }
        for (EntityRef scope : request.getScopeList()) {
            String siteId = nativeId(scope, connectionId, Set.of(MicrosoftKinds.SITE), "scope");
            if (!namedSites.isEmpty() && !namedSites.contains(siteId)) {
                throw invalid("scope names site " + siteId + ", which the connection's site_ids leave out");
            }
        }
        if (request.getIncludeSecurity() && !certificate) {
            throw Status.FAILED_PRECONDITION.withDescription("include_security reads SharePoint, which refuses "
                    + "app-only tokens issued for a client secret: the connection needs client_certificate_pem")
                    .asRuntimeException();
        }
        CrawlCursor.Builder since = CrawlCursor.newBuilder();
        List<ScopeCursor> entries;
        try {
            entries = SweepCursors.own(request.getSinceList());
        } catch (IllegalArgumentException e) {
            throw invalid("since: " + e.getMessage());
        }
        for (ScopeCursor cursor : entries) {
            if (!cursor.hasScope()) {
                if (!cursor.getSweepCursor().isEmpty()) {
                    throw invalid("since holds a sweep_cursor for no drive or list");
                }
                mergeDirectory(since, cursor.getCursor());
                continue;
            }
            String id = nativeId(cursor.getScope(), connectionId,
                    Set.of(MicrosoftKinds.DRIVE, MicrosoftKinds.LIST), "since.scope");
            if (!cursor.getCursor().isEmpty()) {
                merge(since, cursor.getScope().getKind(), id, cursor.getCursor());
            }
            if (!cursor.getSweepCursor().isEmpty()) {
                mergeSweep(since, id, cursor.getSweepCursor());
            }
        }
        return since.build();
    }

    /**
     * Runs one pass and sends its events in order, the pass marker last. A
     * site, drive, list or item that cannot be read is sent as an
     * {@code EntityError}, and the pass goes on.
     *
     * @param request the pass, checked by {@link #check}
     * @param options the request's options, or the default instance
     * @param since the merged cursors {@link #check} returned
     * @param sites the ids of the sites the pass covers
     * @param out takes each event; called by one thread at a time
     * @param cancelled whether the caller went away
     * @throws IOException when Graph or SharePoint cannot be read at all
     * @throws InterruptedException when the calling thread is interrupted
     */
    void run(ExtractRequest request, ExtractOptions options, CrawlCursor since, List<String> sites,
            Consumer<ExtractEvent> out, BooleanSupplier cancelled) throws IOException, InterruptedException {
        Instant started = clock.instant();
        String connectionId = request.getConnection().getConnectionId();
        boolean wholeDrives = options.getFolderPath().isBlank() || options.getFolderPath().equals("/");
        ByteString selection = selection(request, options);
        CrawlCursor.Builder resumed = since.toBuilder();
        since.getSweepsMap().forEach((id, sweep) -> {
            if (!sweep.getSelection().equals(selection)) {
                resumed.removeSweeps(id);
            }
        });
        PassSink sink = new PassSink(connectionId, Set.copyOf(request.getKindsList()), request.getIncludeSecurity(),
                partialKinds(request.getMetadataOnly(), options), wholeDrives, options.getIncludeLists(), selection,
                resumed.getSweepsMap(), out, cancelled);
        PassCompleted.Builder pass = PassCompleted.newBuilder().setStartedAt(timestamp(started));
        MicrosoftCrawler.Result result = null;
        if (!sites.isEmpty()) {
            MicrosoftCrawler crawler = new MicrosoftCrawler(session.config(), session.files(), sink,
                    crawlerOptions(request, options, resumed.build(), sites), request.getIncludeSecurity() ? webs : null);
            if (request.getOnExpiredCursor() != ExpiredCursorPolicy.EXPIRED_CURSOR_POLICY_RESWEEP) {
                crawler.failOnExpiredLink();
            }
            sink.crawler = crawler;
            try {
                result = crawler.crawl();
            } catch (MicrosoftCrawler.ExpiredDeltaLinkException e) {
                throw expired(connectionId, e.scope());
            }
        }
        Set<String> directory = new HashSet<>(request.getKindsList());
        directory.retainAll(DirectoryPass.KINDS);
        DirectoryPass.Result read = directory.isEmpty() ? null
                : new DirectoryPass(session, fetch, clock, connectionId,
                        request.getOnExpiredCursor() == ExpiredCursorPolicy.EXPIRED_CURSOR_POLICY_RESWEEP, sink)
                        .run(directory, since);
        sink.completeConnection(request.getScopeCount() == 0, read, started);
        out.accept(ExtractEvent.newBuilder().setPassCompleted(pass
                .addAllCursors(sink.startingOver())
                .putAllEntityCounts(sink.totals())
                .setErrors(sink.errors())
                .setFull((result == null || result.fullSweep()) && (read == null || read.full()))
                .setCompletedAt(timestamp(clock.instant()))).build());
    }

    /**
     * The kinds whose envelopes a pass marks partial: every kind with
     * {@code metadata_only}, else the kinds whose payload its options change
     * from what a pass without options and Fetch read.
     */
    private static Set<String> partialKinds(boolean metadataOnly, ExtractOptions options) {
        if (metadataOnly) {
            return EXTRACTED;
        }
        Set<String> partial = new HashSet<>();
        if (!DriveItemExpander.Flags.of(options.hasItemInclude(), options.getItemInclude(), true)
                .equals(DriveItemExpander.Flags.CANONICAL)) {
            partial.add("drive_item");
        }
        if (!options.getListItemInclude().equals(ListItemInclude.getDefaultInstance())) {
            partial.add("list_item");
        }
        return Set.copyOf(partial);
    }

    /** Digest of what a pass reads of a drive or list, whatever it reads it from. */
    private ByteString selection(ExtractRequest request, ExtractOptions options) {
        return Digests.sha256(ExtractRequest.newBuilder()
                .addAllKinds(request.getKindsList().stream().distinct().sorted().toList())
                .setMetadataOnly(request.getMetadataOnly()).setIncludeSecurity(request.getIncludeSecurity())
                .setOptions(Any.pack(options.toBuilder().setFolderPath(folder(options)).build())).build());
    }

    /** The folder a pass reads: its own, or the connection's. */
    private String folder(ExtractOptions options) {
        return options.getFolderPath().isBlank() ? session.config().folderPath() : options.getFolderPath();
    }

    /** What the crawler covers and reads for a pass. */
    private MicrosoftCrawler.Options crawlerOptions(ExtractRequest request, ExtractOptions options, CrawlCursor since,
            List<String> sites) {
        DriveItemExpander.Flags flags = DriveItemExpander.Flags.of(options.hasItemInclude(),
                options.getItemInclude(), true);
        return new MicrosoftCrawler.Options(List.of(), sites, folder(options), flags.listColumns(),
                flags.permissions(), flags.retentionLabel(), flags.publication(), options.getIncludeLists(),
                options.getListItemInclude().getDriveItem(), options.getListItemInclude().getPermissions(),
                options.getDeltaPreferences(), options.getIncludeSystem(), request.getIncludeSecurity(),
                options.getFollowAccess(), since);
    }

    /** Adds the cursor of one drive or list to the merged cursor; it must hold that scope's entries alone. */
    private void merge(CrawlCursor.Builder since, String kind, String nativeId, String encoded) {
        CrawlCursor cursor;
        try {
            cursor = CrawlCursors.decode(encoded, session.config().graphBaseUrl());
        } catch (IllegalArgumentException e) {
            throw invalid("since holds a cursor this connector did not return: " + e.getMessage());
        }
        CrawlCursor.Builder others = cursor.toBuilder();
        boolean drive = kind.equals(MicrosoftKinds.DRIVE);
        CrawlCursors.resume(others, drive ? SweepScope.drive(nativeId)
                : new SweepScope(MicrosoftEntity.EntityCase.LIST_ITEM, nativeId), ItemSweep.Position.START);
        boolean named = drive ? cursor.containsDriveDeltaLinks(nativeId) : cursor.containsListDeltaLinks(nativeId);
        if (!named || !others.build().equals(CrawlCursor.getDefaultInstance())) {
            throw invalid("since holds a cursor of " + kind + " " + nativeId + " that names another scope");
        }
        since.mergeFrom(cursor);
    }

    /** Adds where the sweep of one drive or list goes on; the cursor must hold that alone. */
    private void mergeSweep(CrawlCursor.Builder since, String nativeId, String encoded) {
        CrawlCursor cursor;
        try {
            cursor = CrawlCursors.decode(encoded, session.config().graphBaseUrl());
        } catch (IllegalArgumentException e) {
            throw invalid("since holds a sweep_cursor this connector did not send: " + e.getMessage());
        }
        if (!cursor.containsSweeps(nativeId)
                || !cursor.toBuilder().removeSweeps(nativeId).build().equals(CrawlCursor.getDefaultInstance())) {
            throw invalid("since holds a sweep_cursor of another scope than " + nativeId);
        }
        since.putAllSweeps(cursor.getSweepsMap());
    }

    /** Adds the connection-wide cursor to the merged cursor; it must hold the directory's alone. */
    private void mergeDirectory(CrawlCursor.Builder since, String encoded) {
        if (encoded.isEmpty()) {
            return;
        }
        CrawlCursor cursor;
        try {
            cursor = CrawlCursors.decode(encoded, session.config().graphBaseUrl());
        } catch (IllegalArgumentException e) {
            throw invalid("since holds a cursor this connector did not return: " + e.getMessage());
        }
        if (!cursor.toBuilder().clearUsersDeltaLink().clearGroupsDeltaLink().clearUnreadUsers().clearUnreadGroups()
                .clearGroupMembersDeltaLink().clearUnreadGroupMembers().build().equals(CrawlCursor.getDefaultInstance())) {
            throw invalid("since holds a connection-wide cursor that names a drive, list or site");
        }
        since.mergeFrom(cursor);
    }

    /** The native id a ref names; the ref must be one of these kinds of this connection. */
    private static String nativeId(EntityRef ref, String connectionId, Set<String> kinds, String field) {
        if (!kinds.contains(ref.getKind()) || ref.getNativeId().isBlank()
                || !ref.getConnectorId().equals(MicrosoftKinds.CONNECTOR_ID)
                || !ref.getConnectionId().equals(connectionId)) {
            throw invalid(field + " must name a " + String.join(" or ", kinds.stream().sorted().toList())
                    + " of this connection (connector " + MicrosoftKinds.CONNECTOR_ID + ")");
        }
        return ref.getNativeId();
    }

    /** FAILED_PRECONDITION / CURSOR_EXPIRED for a drive or list whose delta link Graph no longer accepts. */
    private static StatusRuntimeException expired(String connectionId, SweepScope scope) {
        boolean drive = scope.kind() == MicrosoftEntity.EntityCase.DRIVE_ITEM;
        String kind = drive ? MicrosoftKinds.DRIVE : MicrosoftKinds.LIST;
        String nativeId = scope.id();
        return ConnectorErrors.status(Status.Code.FAILED_PRECONDITION, ConnectorErrors.CURSOR_EXPIRED,
                "Graph no longer accepts the cursor of " + kind + " " + nativeId
                        + "; run the pass with EXPIRED_CURSOR_POLICY_RESWEEP or without its cursor",
                Map.of("scope", MicrosoftKinds.CONNECTOR_ID + ":" + connectionId + ":" + kind + ":" + nativeId));
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.newBuilder().setSeconds(instant.getEpochSecond()).setNanos(instant.getNano()).build();
    }

    /** Takes what the crawler emits and sends the platform's events. */
    private final class PassSink implements MicrosoftChangeSink, DirectoryPass.Output {

        private final Object lock = new Object();
        private final String connectionId;
        private final Set<String> kinds;
        private final boolean security;
        /** The kinds whose envelopes are not the canonical ones. */
        private final Set<String> partialKinds;
        private final boolean wholeDrives;
        private final boolean lists;
        private final ByteString selection;
        /** The sweeps that may go on, by drive id or list key. */
        private final Map<String, SweepProgress> sweeps;
        private final Consumer<ExtractEvent> out;
        private final BooleanSupplier cancelled;
        /** Entities sent, by scope ("kind/native id", "" for none) and kind. */
        private final Map<String, Map<String, Long>> counts = new HashMap<>();
        private final Map<String, Long> totals = new TreeMap<>();
        /** The site each drive and list of the pass belongs to. */
        private final Map<String, String> siteOf = new HashMap<>();
        /** Sites whose security could not be read in full. */
        private final Set<String> securityGaps = new HashSet<>();
        /** The empty cursors of the scopes the next pass starts over, which a marker cannot carry. */
        private final List<ScopeCursor> startingOver = new ArrayList<>();
        /** The entity errors sent. */
        private int errors;
        /** The crawler of the pass, for the scopes it swept again. */
        private MicrosoftCrawler crawler;

        PassSink(String connectionId, Set<String> kinds, boolean security, Set<String> partialKinds,
                boolean wholeDrives, boolean lists, ByteString selection, Map<String, SweepProgress> sweeps,
                Consumer<ExtractEvent> out, BooleanSupplier cancelled) {
            this.connectionId = connectionId;
            this.kinds = kinds;
            this.security = security;
            this.partialKinds = partialKinds;
            this.wholeDrives = wholeDrives;
            this.lists = lists;
            this.selection = selection;
            this.sweeps = sweeps;
            this.out = out;
            this.cancelled = cancelled;
        }

        @Override
        public void emit(MicrosoftChange change) {
            checkCaller();
            MicrosoftEntity record = change.getEntity();
            String kind = MicrosoftEntities.kind(record);
            boolean delete = change.getOperation() == ai.pipestream.microsoft.v1.ChangeOperation.CHANGE_OPERATION_DELETE;
            Instant observed = clock.instant();
            Entity entity;
            try {
                entity = delete ? MicrosoftEntities.deleted(connectionId, record, observed)
                        : MicrosoftEntities.toEntity(connectionId, record, observed, security,
                                partialKinds.contains(kind));
            } catch (RuntimeException e) {
                throw new UnmappedRecordException(e);
            }
            String scope = entity.hasScope() ? entity.getScope().getKind() + "/" + entity.getScope().getNativeId() : "";
            synchronized (lock) {
                note(record, entity);
                if (!kinds.isEmpty() && !kinds.contains(kind)) {
                    return;
                }
                if (!delete) {
                    counts.computeIfAbsent(scope, id -> new TreeMap<>()).merge(kind, 1L, Long::sum);
                    totals.merge(kind, 1L, Long::sum);
                }
                out.accept(ExtractEvent.newBuilder().setChange(Change.newBuilder()
                        .setChangeId(change.getChangeId())
                        .setOperation(delete ? ChangeOperation.CHANGE_OPERATION_DELETE
                                : ChangeOperation.CHANGE_OPERATION_UPSERT)
                        .setEntity(entity)
                        .setCursor(change.getCursor())
                        .setSource(change.getSource() == ai.pipestream.microsoft.v1.ChangeSource.CHANGE_SOURCE_DELTA
                                ? ChangeSource.CHANGE_SOURCE_INCREMENTAL : ChangeSource.CHANGE_SOURCE_CRAWL)
                        .setOccurredAt(timestamp(observed))).build());
            }
        }

        private void checkCaller() {
            if (cancelled.getAsBoolean()) {
                throw Status.CANCELLED.withDescription("the caller cancelled").asRuntimeException();
            }
        }

        /**
         * Sends what could not be read: a site, drive or list always, since
         * what it holds is missing from the pass, and so a group in a pass that
         * asks for group members; anything else when the pass asks for its kind.
         */
        @Override
        public void failed(MicrosoftEntity record, Exception cause) {
            checkCaller();
            String kind = MicrosoftEntities.kind(record);
            if (!kinds.isEmpty() && !kinds.contains(kind) && !MicrosoftKinds.DISCOVERED.contains(kind)
                    && !(kind.equals(DirectoryPass.GROUP) && kinds.contains(DirectoryPass.GROUP_MEMBER))) {
                return;
            }
            EntityError error = EntityError.newBuilder()
                    .setRef(MicrosoftEntities.ref(connectionId, kind, MicrosoftEntities.nativeId(record)))
                    .setStatus(StatusProto.fromThrowable(ConnectorErrors.of(cause)))
                    .build();
            synchronized (lock) {
                errors++;
                out.accept(ExtractEvent.newBuilder().setEntityError(error).build());
            }
        }

        /** Records the site of a drive or list, and a site whose security an entity could not read. */
        private void note(MicrosoftEntity record, Entity entity) {
            switch (record.getEntityCase()) {
                case DRIVE -> siteOf.put(MicrosoftKinds.DRIVE + "/" + record.getDrive().getId(),
                        record.getDrive().getSiteId());
                case LIST -> siteOf.put(MicrosoftKinds.LIST + "/" + MicrosoftEntities.nativeId(record),
                        record.getList().getSiteId());
                default -> {
                }
            }
            if (entity.hasAccess() && entity.getAccess().getCompleteness()
                    == AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE) {
                securityGaps.add(site(entity));
            }
        }

        /** The site an entity lives in; empty for a site's own change. */
        private String site(Entity entity) {
            if (!entity.hasScope()) {
                return entity.getRef().getNativeId();
            }
            EntityRef scope = entity.getScope();
            return scope.getKind().equals(MicrosoftKinds.SITE) ? scope.getNativeId()
                    : siteOf.getOrDefault(scope.getKind() + "/" + scope.getNativeId(), "");
        }

        /** The entities of a drive or list sent since its sweep began, on whichever pass, by kind. */
        private Map<String, Long> sent(String kind, SweepScope sweep) {
            Map<String, Long> sent = new TreeMap<>(counts.getOrDefault(kind + "/" + sweep.id(), Map.of()));
            if (crawler != null && crawler.goesOn(sweep)) {
                sweeps.get(sweep.id()).getEntityCountsMap().forEach((of, count) -> sent.merge(of, count, Long::sum));
            }
            return sent;
        }

        /** A page of a drive or list being swept in full was sent: where the sweep goes on. */
        @Override
        public void progress(SweepScope sweep, SweepProgress progress) {
            String kind = sweep.kind() == MicrosoftEntity.EntityCase.DRIVE_ITEM ? MicrosoftKinds.DRIVE
                    : MicrosoftKinds.LIST;
            try {
                CrawlCursors.requireRoute(session.config().graphBaseUrl(), sweep.id(), progress.getNextLink());
            } catch (IllegalArgumentException e) {
                LOG.log(System.Logger.Level.WARNING, "the sweep of {0} {1} cannot go on from its next page: {2}", kind,
                        sweep.id(), e.getMessage());
                return;
            }
            synchronized (lock) {
                String cursor = CrawlCursors.encode(CrawlCursor.newBuilder().putSweeps(sweep.id(),
                        progress.toBuilder().clearEntityCounts().putAllEntityCounts(sent(kind, sweep))
                                .setSelection(selection).build()).build());
                out.accept(ExtractEvent.newBuilder().setScopeProgress(ScopeProgress.newBuilder()
                        .setScope(MicrosoftEntities.ref(connectionId, kind, sweep.id())).setCursor(cursor)).build());
            }
        }

        /** One drive or list sweep ended: its marker, with its cursor. */
        @Override
        public void snapshot(MicrosoftSnapshot snapshot, CrawlCursor resume) {
            boolean drive = !snapshot.getDriveId().isEmpty();
            String kind = drive ? MicrosoftKinds.DRIVE : MicrosoftKinds.LIST;
            SweepScope sweep = drive ? SweepScope.drive(snapshot.getDriveId())
                    : SweepScope.list(snapshot.getSiteId(), snapshot.getListId());
            String nativeId = sweep.id();
            boolean full = snapshot.getSource() == ai.pipestream.microsoft.v1.ChangeSource.CHANGE_SOURCE_CRAWL;
            EntityRef scope = MicrosoftEntities.ref(connectionId, kind, nativeId);
            List<String> listed = new ArrayList<>();
            if (full && (!drive || wholeDrives)) {
                listed.add(drive ? "drive_item" : "list_item");
            }
            if (!kinds.isEmpty()) {
                listed.retainAll(kinds);
            }
            synchronized (lock) {
                completed(ScopeCompleted.newBuilder()
                        .setScope(scope)
                        .setSnapshotId(snapshot.getSnapshotId())
                        .putAllEntityCounts(sent(kind, sweep))
                        .setStartedAt(snapshot.getStartedAt())
                        .setCompletedAt(snapshot.getCompletedAt())
                        .addAllEnumeratedKinds(listed)
                        .setReswept(crawler != null && crawler.resynced(sweep)), resume);
            }
        }

        /**
         * Sends the marker of a scope with the cursor the next pass resumes it from. An empty cursor,
         * with which the next pass starts the scope over, is kept for the end of the pass.
         */
        private void completed(ScopeCompleted.Builder marker, CrawlCursor resume) {
            String cursor = CrawlCursors.encode(resume);
            if (cursor.isEmpty()) {
                startingOver.add((marker.hasScope() ? ScopeCursor.newBuilder().setScope(marker.getScope())
                        : ScopeCursor.newBuilder()).build());
            }
            out.accept(ExtractEvent.newBuilder().setScopeCompleted(marker.setCursor(cursor)).build());
        }

        /**
         * The marker of one site: its drives and, with lists, its lists are
         * listed in full on every pass; its groups and admins when security was
         * read; its ACLs when security was read, its lists were swept and every
         * drive and list of it was swept in full. It has no cursor, since every
         * pass reads all of that again.
         */
        @Override
        public void site(String siteId, boolean full, Timestamp startedAt) {
            EntityRef scope = MicrosoftEntities.ref(connectionId, MicrosoftKinds.SITE, siteId);
            synchronized (lock) {
                List<String> listed = new ArrayList<>(List.of(MicrosoftKinds.DRIVE));
                if (lists) {
                    listed.add(MicrosoftKinds.LIST);
                }
                if (security && !securityGaps.contains(siteId)) {
                    listed.add("site_group");
                    listed.add("site_admins");
                    if (lists && full) {
                        listed.add("site_acl");
                    }
                }
                if (!kinds.isEmpty()) {
                    listed.retainAll(kinds);
                }
                out.accept(ExtractEvent.newBuilder().setScopeCompleted(ScopeCompleted.newBuilder()
                        .setScope(scope)
                        .setSnapshotId(UUID.randomUUID().toString())
                        .putAllEntityCounts(counts.getOrDefault(MicrosoftKinds.SITE + "/" + siteId, Map.of()))
                        .setStartedAt(startedAt)
                        .setCompletedAt(timestamp(clock.instant()))
                        .addAllEnumeratedKinds(listed)).build());
            }
        }

        /** The marker of one Entra group: its members are listed in full whenever they are read. */
        @Override
        public void members(String groupId, boolean reswept, Timestamp startedAt) {
            synchronized (lock) {
                Map<String, Long> sent = counts.remove(DirectoryPass.GROUP + "/" + groupId);
                out.accept(ExtractEvent.newBuilder().setScopeCompleted(ScopeCompleted.newBuilder()
                        .setScope(MicrosoftEntities.ref(connectionId, DirectoryPass.GROUP, groupId))
                        .setSnapshotId(UUID.randomUUID().toString())
                        .putAllEntityCounts(sent == null ? Map.of() : sent)
                        .setStartedAt(startedAt)
                        .setCompletedAt(timestamp(clock.instant()))
                        .addEnumeratedKinds(DirectoryPass.GROUP_MEMBER)
                        .setReswept(reswept)).build());
            }
        }

        /**
         * The marker of what belongs to no site or group: the sites, listed in
         * full when the pass named none, and the users and groups when they were
         * enumerated in full. Its cursor is the directory's; it has none when
         * the pass read no directory kind.
         */
        void completeConnection(boolean everySite, DirectoryPass.Result directory, Instant started) {
            synchronized (lock) {
                ScopeCompleted.Builder marker = ScopeCompleted.newBuilder()
                        .setSnapshotId(UUID.randomUUID().toString())
                        .putAllEntityCounts(counts.getOrDefault("", Map.of()))
                        .setStartedAt(timestamp(started))
                        .setCompletedAt(timestamp(clock.instant()));
                if (everySite && (kinds.isEmpty() || kinds.contains(MicrosoftKinds.SITE))) {
                    marker.addEnumeratedKinds(MicrosoftKinds.SITE);
                }
                if (directory != null) {
                    completed(marker.addAllEnumeratedKinds(directory.listed()).setReswept(directory.reswept()),
                            directory.cursor());
                } else {
                    out.accept(ExtractEvent.newBuilder().setScopeCompleted(marker).build());
                }
            }
        }

        /** The scopes the next pass starts over, each with an empty cursor. */
        List<ScopeCursor> startingOver() {
            synchronized (lock) {
                return List.copyOf(startingOver);
            }
        }

        int errors() {
            synchronized (lock) {
                return errors;
            }
        }

        Map<String, Long> totals() {
            synchronized (lock) {
                return new TreeMap<>(totals);
            }
        }
    }
}
