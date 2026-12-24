package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorDescriptor;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DescribeRequest;
import ai.pipestream.integration.v1.DescribeResponse;
import ai.pipestream.integration.v1.DiscoverRequest;
import ai.pipestream.integration.v1.DiscoverResponse;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.ExtractResponse;
import ai.pipestream.integration.v1.FetchCompleted;
import ai.pipestream.integration.v1.FetchFrame;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.integration.v1.FetchResponse;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.integration.v1.ProbeRequest;
import ai.pipestream.integration.v1.ProbeResponse;
import ai.pipestream.integration.v1.WatchChangesRequest;
import ai.pipestream.integration.v1.WatchChangesResponse;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.integration.v1.WriteRequest;
import ai.pipestream.integration.v1.WriteResponse;
import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DiscoverOptions;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.server.EntitySizeGuard;
import ai.pipestream.server.FlowControlInterceptor;
import ai.pipestream.server.GrpcTransport;
import ai.pipestream.server.WatchStream;
import ai.pipestream.server.WriteDedupe;
import ai.pipestream.server.WriteRefused;
import ai.pipestream.server.WriteStream;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.BindableService;
import io.grpc.MethodDescriptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.pipestream.microsoft.ConnectorErrors.invalid;
import static ai.pipestream.microsoft.ConnectorErrors.unpack;

/**
 * The connector platform's {@code ConnectorService} for Microsoft 365.
 * Every call signs in as the Entra application a {@code ConnectionContext}
 * names, with the settings and secrets it carries.
 */
public final class MicrosoftConnectorGrpcService
        implements ConnectorServiceGrpc.AsyncService, BindableService, AutoCloseable {

    private static final int DEFAULT_EVIDENCE = 5;
    /** Bytes per content chunk of a Fetch stream, so that a caller with a small message limit can read it. */
    private static final int CONTENT_CHUNK_BYTES = 64 * 1024;
    private static final MicrosoftValidator VALIDATOR = MicrosoftValidator.create();
    /** The most writes one {@code Write} call runs at a time. */
    private static final int WRITE_CONCURRENCY = 8;
    /** The kinds Fetch reads from SharePoint REST, which needs a certificate. */
    private static final Set<String> SHAREPOINT_KINDS = Set.of("site_acl", "site_group", "site_admins");

    private final ConnectorDescriptor descriptor;
    private final MicrosoftLimits limits;
    private final GrpcTransport transport;
    private final HttpClient http;
    private final InstantSource clock;
    private final MicrosoftMapper mapper = new MicrosoftMapper();
    private final Map<String, Tenant> tenants = new ConcurrentHashMap<>();
    private final SharePointRest sharePoint = new SharePointRest(SharePointRest::certificateTokens);
    private final WritePlans plans = new WritePlans(mapper, () -> sharePoint);
    private final WriteDedupe<WriteReceipt> dedupe = new WriteDedupe<>(WriteDedupe.DEFAULT_CAPACITY,
            receipt -> receipt.toBuilder().setReplayed(true).build());
    private final UploadSpool spool = new UploadSpool();
    private final WriteDedupe<List<InvokeActionResponse>> actionDedupe = new WriteDedupe<>(
            WriteDedupe.DEFAULT_CAPACITY, MicrosoftConnectorGrpcService::replayed);
    private volatile long uploadMaxSpoolBytes = MicrosoftGrpcService.DEFAULT_UPLOAD_MAX_SPOOL_BYTES;
    private volatile Notifications notifications = new Notifications(new NotificationBus(), "");

    /** The change notifications of the process connection's subscriptions, and that connection's tenant. */
    private record Notifications(NotificationBus bus, String processTenant) {
    }

    /** One tenant as a connection signs in to it, kept while its settings and credentials stay the same. */
    private record Tenant(byte[] fingerprint, ConnectorSettings settings, MicrosoftSessions.Session session,
            ServerServiceDefinition vendor) {
    }

    /**
     * Creates the service.
     *
     * @param limits the request budget of each connection's Graph client
     * @param transport the process's transport, whose message limit bounds an entity
     */
    public MicrosoftConnectorGrpcService(MicrosoftLimits limits, GrpcTransport transport) {
        this(limits, transport, MicrosoftSessions.newHttpClient(), InstantSource.system());
    }

    /**
     * Creates the service on a given HTTP client and clock.
     *
     * @param limits the request budget of each connection's Graph client
     * @param transport the process's transport, whose message limit bounds an entity
     * @param http the HTTP client every Entra and Graph call sends through; {@link #close()} shuts it down
     * @param clock the time source of {@code Entity.observed_at}
     */
    MicrosoftConnectorGrpcService(MicrosoftLimits limits, GrpcTransport transport, HttpClient http,
            InstantSource clock) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.http = Objects.requireNonNull(http, "http");
        this.clock = Objects.requireNonNull(clock, "clock");
        String version = MicrosoftConnectorGrpcService.class.getPackage().getImplementationVersion();
        this.descriptor = MicrosoftKinds.descriptor(version == null ? "" : version);
    }

    /**
     * The service definition, with a change too large for the caller sent as
     * an entity error ({@link EntitySizeGuard}), every server-streaming rpc
     * behind {@link FlowControlInterceptor}, and every rpc reporting the reads
     * Graph answered from its default properties in its trailing metadata
     * ({@link ProjectionReport}).
     *
     * @return the bound service
     */
    @Override
    public ServerServiceDefinition bindService() {
        return ServerInterceptors.intercept(ConnectorServiceGrpc.bindService(this), new EntitySizeGuard(transport),
                new FlowControlInterceptor(), ProjectionReport.interceptor());
    }

    /**
     * Sets the most bytes a write whose content declares no size may keep in a spool file.
     *
     * @param bytes the limit; 0 = none
     */
    public void uploadMaxSpoolBytes(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("the spool limit must not be negative");
        }
        this.uploadMaxSpoolBytes = bytes;
    }

    /**
     * Starts the next pass of each watch at once when a change notification
     * arrives for the tenant the watch reads: one the notification names, or
     * the process connection's tenant, whose subscriptions the notifications
     * come from.
     *
     * @param bus the notifications the receiver accepts
     * @param processTenant the tenant of the process connection, as its settings name it
     */
    void notifications(NotificationBus bus, String processTenant) {
        this.notifications = new Notifications(Objects.requireNonNull(bus, "bus"),
                Objects.requireNonNull(processTenant, "processTenant"));
    }

    /** Ends the requests in flight and releases the HTTP client. */
    @Override
    public void close() {
        http.shutdownNow();
    }

    @Override
    public void describe(DescribeRequest request, StreamObserver<DescribeResponse> observer) {
        observer.onNext(DescribeResponse.newBuilder().setConnector(descriptor).build());
        observer.onCompleted();
    }

    @Override
    public void probe(ProbeRequest request, StreamObserver<ProbeResponse> observer) {
        try {
            if (request.getLimit() < 0) {
                throw invalid("limit must not be negative");
            }
            Tenant tenant = tenant(request.getConnection());
            int cap = request.getLimit() > 0 ? request.getLimit() : DEFAULT_EVIDENCE;
            ProbeResponse.Builder response = ProbeResponse.newBuilder();
            try {
                List<EntityRef> evidence = new ArrayList<>();
                sites(tenant, DiscoverOptions.getDefaultInstance(), site -> {
                    evidence.add(ref(request.getConnection(), MicrosoftKinds.SITE, site.getId()));
                    return evidence.size() < cap;
                });
                response.setOk(true).setIdentity(tenant.settings().getClientId()).addAllEvidence(evidence);
            } catch (IOException | RuntimeException e) {
                response.clear().setOk(false).setErrorMessage(scrub(String.valueOf(e.getMessage()),
                        request.getConnection()));
            }
            observer.onNext(response.build());
            observer.onCompleted();
        } catch (Throwable t) {
            observer.onError(ConnectorErrors.of(t));
        }
    }

    @Override
    public void discover(DiscoverRequest request, StreamObserver<DiscoverResponse> observer) {
        try {
            if (request.getLimit() < 0) {
                throw invalid("limit must not be negative");
            }
            DiscoverOptions options = request.hasOptions()
                    ? unpack(request.getOptions(), DiscoverOptions.class, "options")
                    : DiscoverOptions.getDefaultInstance();
            Set<String> kinds = kinds(request);
            Tenant tenant = tenant(request.getConnection());
            ConnectionContext connection = request.getConnection();
            int cap = request.getLimit();
            int[] sent = {0};
            Predicate<Entity> send = entity -> {
                observer.onNext(DiscoverResponse.newBuilder().setEntity(entity).build());
                sent[0]++;
                return cap <= 0 || sent[0] < cap;
            };
            if (!request.hasParent()) {
                sites(tenant, options, site -> send.test(MicrosoftEntities.site(connection, site, clock.instant())));
            } else {
                String siteId = request.getParent().getNativeId();
                boolean more = !kinds.contains(MicrosoftKinds.DRIVE) || drives(tenant, siteId, options,
                        drive -> send.test(MicrosoftEntities.drive(connection, drive, clock.instant())));
                if (more && GraphPaths.encodePath(options.getFolderPath()).isEmpty()
                        && kinds.contains(MicrosoftKinds.LIST)) {
                    lists(tenant, siteId, options, list -> send.test(
                            MicrosoftEntities.list(connection, list, clock.instant())));
                }
            }
            observer.onCompleted();
        } catch (Throwable t) {
            observer.onError(ConnectorErrors.of(t));
        }
    }

    @Override
    public void extract(ExtractRequest request, StreamObserver<ExtractResponse> observer) {
        try {
            BooleanSupplier cancelled = observer instanceof ServerCallStreamObserver<ExtractResponse> call
                    ? call::isCancelled : () -> false;
            pass(request, event -> observer.onNext(ExtractResponse.newBuilder().setEvent(event).build()), cancelled);
            observer.onCompleted();
        } catch (Throwable t) {
            observer.onError(ConnectorErrors.of(t));
        }
    }

    @Override
    public StreamObserver<WatchChangesRequest> watchChanges(StreamObserver<WatchChangesResponse> observer) {
        return new WatchStream(observer, open -> {
            ExtractRequest pass = MicrosoftWatch.passRequest(open).toBuilder().addAllSince(open.getSinceList())
                    .build();
            Tenant tenant = tenant(open.getConnection());
            options(pass);
            extraction(tenant).check(pass, tenant.settings().getSiteIdsList(), certificate(tenant));
            String watched = tenant.settings().getTenantId();
            Notifications current = notifications;
            return new MicrosoftWatch(open, this::pass, current.bus().listen(),
                    notification -> MicrosoftChangeGrpcService.startsPass(notification)
                            && (watched.equalsIgnoreCase(notification.getTenantId())
                                    || watched.equalsIgnoreCase(current.processTenant())));
        }, ConnectorErrors::of, MicrosoftWatch.DEFAULT_POLL_INTERVAL, clock);
    }

    /** Runs one Extract pass and sends its events. */
    private void pass(ExtractRequest request, Consumer<ExtractEvent> send, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        ExtractOptions options = options(request);
        Tenant tenant = tenant(request.getConnection());
        MicrosoftExtract extract = extraction(tenant);
        CrawlCursor since = extract.check(request, tenant.settings().getSiteIdsList(), certificate(tenant));
        extract.run(request, options, since,
                MicrosoftExtract.readsSites(request) ? extractedSites(tenant, request) : List.of(), send, cancelled);
    }

    private MicrosoftExtract extraction(Tenant tenant) {
        MicrosoftSessions.Session session = tenant.session();
        return new MicrosoftExtract(session, siteId -> sharePoint.web(session, siteId), fetcher(tenant), clock);
    }

    /** The Fetch reader of a connection. */
    private MicrosoftFetch fetcher(Tenant tenant) {
        return new MicrosoftFetch(tenant.session(), tenant.settings(),
                siteId -> sharePoint.web(tenant.session(), siteId), clock);
    }

    private static boolean certificate(Tenant tenant) {
        return tenant.session().config().authConfig().certificate() != null;
    }

    private static ExtractOptions options(ExtractRequest request) {
        ExtractOptions options = request.hasOptions() ? unpack(request.getOptions(), ExtractOptions.class, "options")
                : ExtractOptions.getDefaultInstance();
        if (options.getFollowAccess() && !request.getIncludeSecurity()) {
            throw invalid("options.follow_access needs include_security");
        }
        return options;
    }

    @Override
    public void fetch(FetchRequest request, StreamObserver<FetchResponse> observer) {
        try {
            if (request.getMaxBytes() < 0) {
                throw invalid("max_bytes must not be negative");
            }
            if (request.hasOptions()) {
                throw invalid("Fetch of this connector takes no options");
            }
            Tenant tenant = tenant(request.getConnection());
            if ((request.getIncludeSecurity() || SHAREPOINT_KINDS.contains(request.getRef().getKind()))
                    && !certificate(tenant)) {
                throw Status.FAILED_PRECONDITION.withDescription("access control is read from SharePoint, which "
                        + "refuses app-only tokens issued for a client secret: the connection needs "
                        + "client_certificate_pem").asRuntimeException();
            }
            Entity entity = fetcher(tenant).read(request);
            observer.onNext(FetchResponse.newBuilder().setFrame(FetchFrame.newBuilder().setEntity(entity)).build());
            FetchCompleted completed = request.getIncludeContent() && entity.getContent().hasReference()
                    ? content(tenant.session(), entity, request.getMaxBytes(), observer)
                    : FetchCompleted.getDefaultInstance();
            observer.onNext(FetchResponse.newBuilder().setFrame(FetchFrame.newBuilder().setCompleted(completed))
                    .build());
            observer.onCompleted();
        } catch (Throwable t) {
            observer.onError(ConnectorErrors.of(t));
        }
    }

    @Override
    public StreamObserver<WriteRequest> write(StreamObserver<WriteResponse> observer) {
        return new WriteStream(observer, connection -> {
            Tenant tenant = tenant(connection);
            MicrosoftSessions.Session session = tenant.session();
            return new MicrosoftWrite(connection.getConnectionId(), session,
                    fetcher(tenant), plans,
                    new ContentUpload(session.files(), spool, uploadMaxSpoolBytes), clock);
        }, MicrosoftWrite::status, dedupe, WRITE_CONCURRENCY);
    }

    @Override
    public void invokeAction(InvokeActionRequest request, StreamObserver<InvokeActionResponse> observer) {
        try {
            MethodDescriptor<?, ?> method = MicrosoftActions.method(request.getCustomActionId());
            if (method == null) {
                throw ConnectorErrors.status(Status.Code.UNIMPLEMENTED, ConnectorErrors.ACTION_UNSUPPORTED,
                        request.getCustomActionId().isEmpty() ? "custom_action_id is required"
                                : "the connector declares no custom action " + request.getCustomActionId(),
                        Map.of());
            }
            if (request.hasTarget()) {
                throw invalid("target must be unset: the action's request names what it reads or writes");
            }
            Tenant tenant = tenant(request.getConnection());
            Message asked = MicrosoftActions.request(method, request.getRequest());
            if (!MicrosoftActions.mutating(method)) {
                MicrosoftActions.invoke(tenant.vendor(), method, asked, observer);
                return;
            }
            String connectionId = request.getConnection().getConnectionId();
            String key = request.getIdempotencyKey();
            List<InvokeActionResponse> frames = key.isEmpty() ? change(tenant, connectionId, method, asked, key)
                    : actionDedupe.run(connectionId, key, request.getCustomActionId() + " "
                            + HexFormat.of().formatHex(sha256().digest(asked.toByteArray())),
                            () -> change(tenant, connectionId, method, asked, key));
            frames.forEach(observer::onNext);
            observer.onCompleted();
        } catch (Throwable t) {
            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            observer.onError(t instanceof WriteRefused refused
                    ? StatusProto.toStatusRuntimeException(refused.status())
                    : ConnectorErrors.of(t));
        }
    }

    /**
     * Runs an action that changes Microsoft 365, once the connection covers
     * the sites and drives its request names: its result, then the receipt
     * of each entity it wrote.
     */
    private List<InvokeActionResponse> change(Tenant tenant, String connectionId, MethodDescriptor<?, ?> method,
            Message asked, String key) throws IOException, InterruptedException {
        MicrosoftFetch fetch = fetcher(tenant);
        for (MicrosoftActions.Covered covered : MicrosoftActions.covered(method, asked)) {
            if (covered.driveId().isEmpty()) {
                fetch.allowSite(covered.siteId());
            } else {
                fetch.requireDrive(covered.driveId());
            }
        }
        MicrosoftActions.Outcome outcome = MicrosoftActions.change(tenant.vendor(), method, asked);
        MicrosoftWrite write = new MicrosoftWrite(connectionId, tenant.session(), fetch, plans,
                new ContentUpload(tenant.session().files(), spool, uploadMaxSpoolBytes), clock);
        List<InvokeActionResponse> frames = new ArrayList<>();
        frames.addAll(outcome.results());
        String rpc = method.getBareMethodName();
        for (MicrosoftActions.Written written : outcome.written()) {
            frames.add(InvokeActionResponse.newBuilder().setReceipt(write.receiptOf(
                    MicrosoftEntities.ref(connectionId, written.kind(), written.nativeId()), written.deleted(), key,
                    rpc + (written.deleted() ? " deleted " : " wrote ") + written.kind() + " "
                            + written.nativeId())).build());
        }
        return List.copyOf(frames);
    }

    /** Action frames as a replay answers them: each receipt marked as replayed. */
    private static List<InvokeActionResponse> replayed(List<InvokeActionResponse> frames) {
        List<InvokeActionResponse> replayed = new ArrayList<>();
        for (InvokeActionResponse frame : frames) {
            replayed.add(frame.hasReceipt() ? frame.toBuilder()
                    .setReceipt(frame.getReceipt().toBuilder().setReplayed(true)).build() : frame);
        }
        return replayed;
    }

    /**
     * Streams the bytes of a drive item as content chunks.
     *
     * @param max the caller's ceiling; 0 = none
     * @return the terminal frame's counts
     */
    private static FetchCompleted content(MicrosoftSessions.Session session, Entity entity, long max,
            StreamObserver<FetchResponse> observer) throws IOException, InterruptedException {
        String what = entity.getRef().getKind() + " " + entity.getRef().getNativeId();
        if (max > 0 && entity.getContent().getSizeBytes() > max) {
            throw ConnectorErrors.contentTooLarge(what + " is " + entity.getContent().getSizeBytes()
                    + " bytes, above the requested max_bytes " + max);
        }
        MessageDigest digest = sha256();
        long sent = 0;
        try (GraphClient.Content content = session.graph().openContent(entity.getContent().getReference()
                + "/content", "")) {
            if (max > 0 && content.contentLength() > max) {
                throw ConnectorErrors.contentTooLarge("the download of " + what + " is " + content.contentLength()
                        + " bytes, above the requested max_bytes " + max);
            }
            InputStream in = content.body();
            for (byte[] chunk = in.readNBytes(CONTENT_CHUNK_BYTES); chunk.length > 0;
                    chunk = in.readNBytes(CONTENT_CHUNK_BYTES)) {
                sent += chunk.length;
                if (max > 0 && sent > max) {
                    throw ConnectorErrors.contentTooLarge(what + " exceeded the requested max_bytes " + max);
                }
                digest.update(chunk);
                observer.onNext(FetchResponse.newBuilder().setFrame(FetchFrame.newBuilder()
                        .setContentChunk(ByteString.copyFrom(chunk))).build());
            }
        }
        return FetchCompleted.newBuilder().setContentBytes(sent)
                .setSha256(HexFormat.of().formatHex(digest.digest())).build();
    }

    /** The sites a pass covers: those its scope names, or the connection's, or every site but personal ones. */
    private List<String> extractedSites(Tenant tenant, ExtractRequest request)
            throws IOException, InterruptedException {
        if (request.getScopeCount() > 0) {
            return request.getScopeList().stream().map(EntityRef::getNativeId).distinct().toList();
        }
        if (tenant.settings().getSiteIdsCount() > 0) {
            return List.copyOf(new LinkedHashSet<>(tenant.settings().getSiteIdsList()));
        }
        List<String> ids = new ArrayList<>();
        sites(tenant, DiscoverOptions.getDefaultInstance(), site -> ids.add(site.getId()));
        return ids;
    }

    /** The kinds a Discover returns: sites at the top level, drives and lists under a site. */
    private static Set<String> kinds(DiscoverRequest request) {
        Set<String> allowed = request.hasParent() ? Set.of(MicrosoftKinds.DRIVE, MicrosoftKinds.LIST)
                : Set.of(MicrosoftKinds.SITE);
        if (request.hasParent()) {
            EntityRef parent = request.getParent();
            if (!parent.getKind().equals(MicrosoftKinds.SITE)) {
                throw invalid("only a site has containers to discover, not " + parent.getKind());
            }
            if (parent.getNativeId().isBlank()) {
                throw invalid("parent.native_id is required");
            }
        }
        Set<String> kinds = new HashSet<>();
        for (String kind : request.getKindsList()) {
            if (!allowed.contains(kind)) {
                throw invalid("Discover " + (request.hasParent() ? "under a site" : "at the top level")
                        + " returns " + String.join(" and ", allowed.stream().sorted().toList()) + ", not " + kind);
            }
            kinds.add(kind);
        }
        return kinds.isEmpty() ? allowed : kinds;
    }

    /**
     * Reads the sites of a connection: those it names, the result of a keyword
     * search, or every site the application sees.
     *
     * @return false when {@code visitor} stopped the read
     */
    private boolean sites(Tenant tenant, DiscoverOptions options, Predicate<Site> visitor)
            throws IOException, InterruptedException {
        GraphPager pager = tenant.session().pager();
        List<String> named = tenant.settings().getSiteIdsList();
        if (!options.getSearch().isBlank()) {
            String base = "/sites?search=" + GraphPaths.query(options.getSearch());
            return forEach(pager, base, "&", GraphPaths.SITE_SELECT, node -> {
                Site site = valid(mapper.toSite(node));
                return named.isEmpty() || named.contains(site.getId()) ? visitor.test(site) : true;
            });
        }
        if (!named.isEmpty()) {
            for (String id : named) {
                String route = "/sites/" + GraphPaths.site(id);
                Site site = valid(mapper.toSite(pager.get(
                        List.of(route + "?$select=" + GraphPaths.SITE_SELECT, route), Map.of())));
                if (!visitor.test(site)) {
                    return false;
                }
            }
            return true;
        }
        return forEach(pager, "/sites/getAllSites", "?", GraphPaths.SITE_SELECT, node -> {
            Site site = valid(mapper.toSite(node));
            return !options.getIncludePersonalSites() && site.getIsPersonalSite() || visitor.test(site);
        });
    }

    /** Reads the drives of a site the connection covers. */
    private boolean drives(Tenant tenant, String siteId, DiscoverOptions options, Predicate<Drive> visitor)
            throws IOException, InterruptedException {
        List<String> allowed = tenant.settings().getDriveIdsList();
        GraphPager pager = tenant.session().pager();
        String base = "/sites/" + GraphPaths.site(siteId) + "/drives";
        List<Drive> found = new ArrayList<>();
        forEach(pager, base, "?", GraphPaths.DRIVE_SELECT, node -> {
            Drive drive = valid(mapper.toDrive(node, siteId));
            boolean covered = allowed.isEmpty() || allowed.contains(drive.getId());
            if (covered && (options.getIncludeSystem() || !drive.getIsSystem())) {
                found.add(drive);
            }
            return true;
        });
        for (Drive drive : found) {
            if (holds(pager, drive, options.getFolderPath()) && !visitor.test(drive)) {
                return false;
            }
        }
        return true;
    }

    /** Whether a drive holds a folder at a path; every drive does at a blank one. */
    private static boolean holds(GraphPager pager, Drive drive, String folderPath)
            throws IOException, InterruptedException {
        try {
            FolderScope.of(pager, drive.getId(), folderPath);
            return true;
        } catch (FolderScope.MissingFolderException e) {
            return false;
        }
    }

    /** Reads the lists of a site. */
    private boolean lists(Tenant tenant, String siteId, DiscoverOptions options, Predicate<SharePointList> visitor)
            throws IOException, InterruptedException {
        String base = "/sites/" + GraphPaths.site(siteId) + "/lists";
        return forEach(tenant.session().pager(), base, "?", GraphPaths.LIST_SELECT, node -> {
            SharePointList list = valid(mapper.toList(node, siteId));
            return !options.getIncludeSystem() && list.getIsSystem() || visitor.test(list);
        });
    }

    /**
     * Walks every page of a listing, with the projection first and Graph's
     * default one when Graph refuses it.
     *
     * @return false when {@code visitor} stopped the walk
     */
    private static boolean forEach(GraphPager pager, String base, String separator, String select,
            Predicate<JsonNode> visitor)
            throws IOException, InterruptedException {
        boolean[] stopped = {false};
        pager.forEach(List.of(base + separator + "$select=" + select, base), Map.of(), node -> {
            if (!visitor.test(node)) {
                stopped[0] = true;
                return false;
            }
            return true;
        });
        return !stopped[0];
    }

    private static <T extends Message> T valid(T message) {
        VALIDATOR.requireValid(message);
        return message;
    }

    /** The tenant a connection context names, checked, with a Graph session of its own. */
    private Tenant tenant(ConnectionContext connection) {
        if (!connection.hasSettings()) {
            throw invalid("connection.settings is required");
        }
        if (!connection.hasSecrets()) {
            throw invalid("connection.secrets is required");
        }
        ConnectorSettings settings = unpack(connection.getSettings(), ConnectorSettings.class,
                "connection.settings");
        ConnectorSecrets secrets = unpack(connection.getSecrets(), ConnectorSecrets.class, "connection.secrets");
        if (settings.getTenantId().isBlank() || settings.getClientId().isBlank()) {
            throw invalid("connection.settings needs tenant_id and client_id");
        }
        boolean secret = !secrets.getClientSecret().isBlank();
        boolean certificate = !secrets.getClientCertificatePem().isBlank();
        if (secret == certificate) {
            throw invalid("connection.secrets needs exactly one of client_secret and client_certificate_pem");
        }
        for (String url : List.of(settings.getGraphBaseUrl(), settings.getAuthority())) {
            if (!url.isBlank() && !url.startsWith("https://") && !url.startsWith("http://")) {
                throw invalid("connection.settings graph_base_url and authority must be http or https URLs");
            }
        }
        byte[] fingerprint = fingerprint(settings, secrets);
        String key = connection.getConnectionId();
        return tenants.compute(key, (id, cached) -> cached != null
                && MessageDigest.isEqual(cached.fingerprint(), fingerprint)
                ? cached : tenant(fingerprint, settings, session(id, settings, secrets)));
    }

    /** A tenant with the {@code MicrosoftService} its custom actions run on, signed in as the connection. */
    private Tenant tenant(byte[] fingerprint, ConnectorSettings settings, MicrosoftSessions.Session session) {
        MicrosoftGrpcService vendor = new MicrosoftGrpcService(session.config(), session.files(),
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_CHUNK_BYTES, MicrosoftGrpcService.DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES,
                http);
        return new Tenant(fingerprint, settings, session, vendor.bindService());
    }

    private MicrosoftSessions.Session session(String connectionId, ConnectorSettings settings,
            ConnectorSecrets secrets) {
        MicrosoftConnectorConfig config;
        try {
            config = MicrosoftConnectorConfig.builder()
                    .tenantId(settings.getTenantId())
                    .clientId(settings.getClientId())
                    .clientSecret(secrets.getClientSecret())
                    .clientCertificatePem(secrets.getClientCertificatePem())
                    .driveIds(settings.getDriveIdsList())
                    .graphBaseUrl(settings.getGraphBaseUrl())
                    .authority(settings.getAuthority())
                    .build();
        } catch (IllegalArgumentException e) {
            throw invalid("connection.secrets client_certificate_pem: " + e.getMessage());
        }
        GraphAuth auth = new GraphAuth(config.authConfig(), http);
        GraphClient client = new GraphClient(config.graphBaseUrl(), MicrosoftSessions.tokenSupplier(auth),
                AuthMode.AUTH_MODE_APPLICATION, http::send, limits);
        return new MicrosoftSessions.Session(connectionId, config, new GraphFiles(client), () -> auth);
    }

    /** SHA-256 over the settings and secrets of a connection. */
    private static byte[] fingerprint(ConnectorSettings settings, ConnectorSecrets secrets) {
        MessageDigest digest = sha256();
        for (byte[] part : List.of(settings.toByteArray(), secrets.toByteArray())) {
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(part.length).array());
            digest.update(part);
        }
        return digest.digest();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A message with the connection's secrets taken out. */
    private static String scrub(String message, ConnectionContext connection) {
        String scrubbed = message;
        if (connection.getSecrets().is(ConnectorSecrets.class)) {
            try {
                ConnectorSecrets secrets = connection.getSecrets().unpack(ConnectorSecrets.class);
                for (String secret : List.of(secrets.getClientSecret(), secrets.getClientCertificatePem())) {
                    if (!secret.isBlank()) {
                        scrubbed = scrubbed.replace(secret, "[redacted]");
                    }
                }
            } catch (InvalidProtocolBufferException e) {
                return "the probe failed";
            }
        }
        return scrubbed;
    }

    private static EntityRef ref(ConnectionContext connection, String kind, String nativeId) {
        return MicrosoftEntities.ref(connection.getConnectionId(), kind, nativeId);
    }
}
