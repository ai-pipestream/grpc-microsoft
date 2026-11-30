package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.GetSiteRoleInheritanceRequest;
import ai.pipestream.microsoft.v1.GetSiteRoleInheritanceResponse;
import ai.pipestream.microsoft.v1.ListSiteChangesRequest;
import ai.pipestream.microsoft.v1.ListSiteChangesResponse;
import ai.pipestream.microsoft.v1.ListSiteGroupMembersRequest;
import ai.pipestream.microsoft.v1.ListSiteGroupMembersResponse;
import ai.pipestream.microsoft.v1.ListSiteGroupsRequest;
import ai.pipestream.microsoft.v1.ListSiteGroupsResponse;
import ai.pipestream.microsoft.v1.ListSiteRoleAssignmentsRequest;
import ai.pipestream.microsoft.v1.ListSiteRoleAssignmentsResponse;
import ai.pipestream.microsoft.v1.SiteChange;
import ai.pipestream.microsoft.v1.SiteSecurable;
import ai.pipestream.microsoft.v1.ColumnDefinition;
import ai.pipestream.microsoft.v1.DeltaDriveItemsRequest;
import ai.pipestream.microsoft.v1.DeltaDriveItemsResponse;
import ai.pipestream.microsoft.v1.DeltaGroupsRequest;
import ai.pipestream.microsoft.v1.DeltaGroupsResponse;
import ai.pipestream.microsoft.v1.DeltaListItemsRequest;
import ai.pipestream.microsoft.v1.DeltaListItemsResponse;
import ai.pipestream.microsoft.v1.DeltaResync;
import ai.pipestream.microsoft.v1.DeltaSitesRequest;
import ai.pipestream.microsoft.v1.DeltaSitesResponse;
import ai.pipestream.microsoft.v1.DeltaUsersRequest;
import ai.pipestream.microsoft.v1.DeltaUsersResponse;
import ai.pipestream.microsoft.v1.GroupChange;
import ai.pipestream.microsoft.v1.DownloadContentRequest;
import ai.pipestream.microsoft.v1.DownloadContentResponse;
import ai.pipestream.microsoft.v1.DownloadItemRequest;
import ai.pipestream.microsoft.v1.DownloadItemResponse;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.GetDriveRequest;
import ai.pipestream.microsoft.v1.GetDriveResponse;
import ai.pipestream.microsoft.v1.GetItemRequest;
import ai.pipestream.microsoft.v1.GetItemResponse;
import ai.pipestream.microsoft.v1.GetListItemRequest;
import ai.pipestream.microsoft.v1.GetListItemResponse;
import ai.pipestream.microsoft.v1.GetListRequest;
import ai.pipestream.microsoft.v1.GetListResponse;
import ai.pipestream.microsoft.v1.GetMeRequest;
import ai.pipestream.microsoft.v1.GetMeResponse;
import ai.pipestream.microsoft.v1.GetSiteRequest;
import ai.pipestream.microsoft.v1.GetSiteResponse;
import ai.pipestream.microsoft.v1.ItemReference;
import ai.pipestream.microsoft.v1.ListAllSitesRequest;
import ai.pipestream.microsoft.v1.ListAllSitesResponse;
import ai.pipestream.microsoft.v1.ListChildrenRequest;
import ai.pipestream.microsoft.v1.ListChildrenResponse;
import ai.pipestream.microsoft.v1.ListColumnsRequest;
import ai.pipestream.microsoft.v1.ListColumnsResponse;
import ai.pipestream.microsoft.v1.ListDrivesRequest;
import ai.pipestream.microsoft.v1.ListDrivesResponse;
import ai.pipestream.microsoft.v1.ListItemInclude;
import ai.pipestream.microsoft.v1.ListItemVersionsRequest;
import ai.pipestream.microsoft.v1.ListItemVersionsResponse;
import ai.pipestream.microsoft.v1.ListListItemsRequest;
import ai.pipestream.microsoft.v1.ListListItemsResponse;
import ai.pipestream.microsoft.v1.ListListsRequest;
import ai.pipestream.microsoft.v1.ListListsResponse;
import ai.pipestream.microsoft.v1.ListPermissionsRequest;
import ai.pipestream.microsoft.v1.ListPermissionsResponse;
import ai.pipestream.microsoft.v1.ListSitesRequest;
import ai.pipestream.microsoft.v1.ListSitesResponse;
import ai.pipestream.microsoft.v1.ListGroupTransitiveMembersRequest;
import ai.pipestream.microsoft.v1.ListGroupTransitiveMembersResponse;
import ai.pipestream.microsoft.v1.ListGroupsRequest;
import ai.pipestream.microsoft.v1.ListGroupsResponse;
import ai.pipestream.microsoft.v1.ListSubsitesRequest;
import ai.pipestream.microsoft.v1.ListUserTransitiveMemberOfRequest;
import ai.pipestream.microsoft.v1.ListUserTransitiveMemberOfResponse;
import ai.pipestream.microsoft.v1.ListUsersRequest;
import ai.pipestream.microsoft.v1.ListUsersResponse;
import ai.pipestream.microsoft.v1.ListSubsitesResponse;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.PermissionTarget;
import ai.pipestream.microsoft.v1.ProbeConnectionRequest;
import ai.pipestream.microsoft.v1.ProbeConnectionResponse;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.microsoft.v1.SyncCursor;
import ai.pipestream.microsoft.v1.SyncRequest;
import ai.pipestream.microsoft.v1.SyncResponse;
import ai.pipestream.microsoft.v1.ColumnOutcome;
import ai.pipestream.microsoft.v1.ColumnScope;
import ai.pipestream.microsoft.v1.ColumnSpec;
import ai.pipestream.microsoft.v1.CopyDriveItemRequest;
import ai.pipestream.microsoft.v1.CopyDriveItemResponse;
import ai.pipestream.microsoft.v1.CopyProgress;
import ai.pipestream.microsoft.v1.CreateFolderRequest;
import ai.pipestream.microsoft.v1.CreateFolderResponse;
import ai.pipestream.microsoft.v1.CreateListItemRequest;
import ai.pipestream.microsoft.v1.CreateListItemResponse;
import ai.pipestream.microsoft.v1.DeleteDriveItemRequest;
import ai.pipestream.microsoft.v1.DeleteDriveItemResponse;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceRequest;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceResponse;
import ai.pipestream.microsoft.v1.DeleteListItemRequest;
import ai.pipestream.microsoft.v1.DeleteListItemResponse;
import ai.pipestream.microsoft.v1.EnsureColumnsRequest;
import ai.pipestream.microsoft.v1.EnsureColumnsResponse;
import ai.pipestream.microsoft.v1.EnsureListRequest;
import ai.pipestream.microsoft.v1.EnsureListResponse;
import ai.pipestream.microsoft.v1.EnsureState;
import ai.pipestream.microsoft.v1.ListTemplate;
import ai.pipestream.microsoft.v1.MutateRequest;
import ai.pipestream.microsoft.v1.MutateResponse;
import ai.pipestream.microsoft.v1.RestoreDriveItemVersionRequest;
import ai.pipestream.microsoft.v1.RestoreDriveItemVersionResponse;
import ai.pipestream.microsoft.v1.UpdateDriveItemRequest;
import ai.pipestream.microsoft.v1.UpdateDriveItemResponse;
import ai.pipestream.microsoft.v1.UpdateListItemFieldsRequest;
import ai.pipestream.microsoft.v1.UpdateListItemFieldsResponse;
import ai.pipestream.microsoft.v1.UploadItemRequest;
import ai.pipestream.microsoft.v1.UploadItemResponse;
import ai.pipestream.microsoft.v1.UserChange;
import ai.pipestream.sync.v1.ConnectionServiceGrpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * {@code MicrosoftService} over Microsoft Graph v1.0: every rpc of the contract,
 * one Graph route each (named on the rpc), with REST paging hidden behind
 * streams, delta links surfaced as typed terminal events, and binaries streamed
 * in chunks, plus the write rpcs. Every outgoing entity is checked by
 * {@link MicrosoftValidator}.
 * Requests that name a {@code connection_id} run against that catalog
 * connection ({@link MicrosoftSessions}); every client-supplied delta link or
 * resume cursor is validated against the configured Graph host and the route it
 * claims before the server's token is sent to it.
 */
public final class MicrosoftGrpcService
        implements MicrosoftServiceGrpc.AsyncService, io.grpc.BindableService, AutoCloseable {

    /**
     * The service definition, with every server-streaming rpc behind
     * {@link FlowControlInterceptor} (isReady-aware sends that stop on
     * cancellation), and every rpc reporting the reads Graph answered from
     * its default properties in its trailing metadata
     * ({@link ProjectionReport}).
     *
     * @return the bound service
     */
    @Override
    public io.grpc.ServerServiceDefinition bindService() {
        return io.grpc.ServerInterceptors.intercept(MicrosoftServiceGrpc.bindService(this),
                new FlowControlInterceptor(), ProjectionReport.interceptor());
    }


    /**
     * Default inline byte cap: 0, meaning none but what one reply can hold. Set a
     * positive value to enforce one.
     */
    public static final long DEFAULT_ATTACHMENT_MAX_BYTES = 0L;

    /**
     * Server default for {@code DownloadContentRequest.chunk_bytes = 0}: 1 MiB per
     * streamed message, well under gRPC's default 4 MiB message limit. Override per
     * process with {@link MicrosoftServer#ENV_DOWNLOAD_CHUNK_BYTES}.
     */
    public static final int DEFAULT_DOWNLOAD_CHUNK_BYTES = 1024 * 1024;

    /** The largest message a gRPC client accepts unless its channel is configured otherwise. */
    private static final int GRPC_DEFAULT_MAX_MESSAGE_BYTES = 4 * 1024 * 1024;

    /**
     * Server default for the largest {@code DownloadContent} chunk: the most bytes
     * whose message fits in the 4 MiB a gRPC client accepts by default. A request's
     * larger {@code chunk_bytes} is lowered to the maximum. Override per process
     * with {@link MicrosoftServer#ENV_DOWNLOAD_MAX_CHUNK_BYTES}.
     */
    public static final int DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES = GRPC_DEFAULT_MAX_MESSAGE_BYTES
            - com.google.protobuf.CodedOutputStream.computeTagSize(
                    DownloadContentResponse.CHUNK_FIELD_NUMBER)
            - com.google.protobuf.CodedOutputStream.computeUInt32SizeNoTag(
                    GRPC_DEFAULT_MAX_MESSAGE_BYTES);

    /**
     * Default for the most bytes one {@code UploadItem} call that declares no
     * {@code size} may spool: 0, meaning no limit. Override per process with
     * {@link MicrosoftServer#ENV_UPLOAD_MAX_SPOOL_BYTES}.
     */
    public static final long DEFAULT_UPLOAD_MAX_SPOOL_BYTES = 0L;

    /**
     * Default for the most {@code UploadItem} calls in progress at a time: 16.
     * Override per process with {@link MicrosoftServer#ENV_MAX_CONCURRENT_UPLOADS}.
     */
    public static final int DEFAULT_MAX_CONCURRENT_UPLOADS = 16;

    /** Time between progress checks of {@code CopyDriveItem} when the request names none. */
    public static final Duration DEFAULT_COPY_POLL_INTERVAL = Duration.ofSeconds(1);

    /** Site ids returned by {@code ProbeConnection} when its limit is 0. */
    public static final int DEFAULT_PROBE_SITES = 5;

    private static final MicrosoftValidator VALIDATOR = MicrosoftValidator.create();

    private final MicrosoftSessions sessions;
    private final MicrosoftMapper mapper;
    private final long attachmentMaxBytes;
    private final MicrosoftChangeSink downstream;
    private final int downloadChunkBytes;
    private final int downloadMaxChunkBytes;
    private final WritePlans plans;
    private volatile long mutateLingerMillis = MutateHandler.DEFAULT_LINGER_MILLIS;
    private volatile long uploadMaxSpoolBytes = DEFAULT_UPLOAD_MAX_SPOOL_BYTES;
    private volatile UploadSpool uploadSpool = new UploadSpool();
    /** One permit per {@code UploadItem} call in progress; {@code null} = no limit. */
    private volatile java.util.concurrent.Semaphore uploadSlots =
            new java.util.concurrent.Semaphore(DEFAULT_MAX_CONCURRENT_UPLOADS);
    private volatile int maxConcurrentUploads = DEFAULT_MAX_CONCURRENT_UPLOADS;
    private volatile SharePointRest sharePoint = new SharePointRest(SharePointRest::certificateTokens);

    /**
     * Creates a service with no downstream {@link MicrosoftChangeSink}.
     *
     * @param config connector config
     * @param files the authorized files API
     * @param attachmentMaxBytes server-wide inline byte limit used when a request
     *        leaves its own limit at 0; 0 = no limit
     */
    public MicrosoftGrpcService(MicrosoftConnectorConfig config, GraphFiles files,
            long attachmentMaxBytes) {
        this(config, files, attachmentMaxBytes, null);
    }

    /**
     * Creates a service. When {@code downstream} is non-null, {@code Sync} also
     * fans out to that sink.
     *
     * @param config connector config
     * @param files the authorized files API
     * @param attachmentMaxBytes server-wide inline byte limit; 0 = no limit
     * @param downstream optional extra sink for {@code Sync} emissions;
     *        {@code null} for none
     */
    public MicrosoftGrpcService(MicrosoftConnectorConfig config, GraphFiles files,
            long attachmentMaxBytes, MicrosoftChangeSink downstream) {
        this(config, files, attachmentMaxBytes, downstream, null, DEFAULT_DOWNLOAD_CHUNK_BYTES);
    }

    /**
     * Creates a service that can also resolve catalog connections, with
     * {@link #DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES} as the largest
     * {@code DownloadContent} chunk.
     *
     * @param config default (environment) connector config
     * @param files the default connection's authorized files API
     * @param attachmentMaxBytes server-wide inline byte limit; 0 = no limit
     * @param downstream optional extra sink for {@code Sync}; {@code null} for none
     * @param connections {@code ConnectionService} stub for {@code connection_id}
     *        lookups; {@code null} when no catalog is configured
     * @param downloadChunkBytes default chunk size for {@code DownloadContent};
     *        must be positive and at most the maximum
     */
    public MicrosoftGrpcService(MicrosoftConnectorConfig config, GraphFiles files,
            long attachmentMaxBytes, MicrosoftChangeSink downstream,
            ConnectionServiceGrpc.ConnectionServiceBlockingStub connections, int downloadChunkBytes) {
        this(config, files, attachmentMaxBytes, downstream, connections, downloadChunkBytes,
                DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES);
    }

    /**
     * Creates a service that can also resolve catalog connections.
     *
     * @param config default (environment) connector config
     * @param files the default connection's authorized files API
     * @param attachmentMaxBytes server-wide inline byte limit; 0 = no limit
     * @param downstream optional extra sink for {@code Sync}; {@code null} for none
     * @param connections {@code ConnectionService} stub for {@code connection_id}
     *        lookups; {@code null} when no catalog is configured
     * @param downloadChunkBytes default chunk size for {@code DownloadContent};
     *        must be positive and at most {@code downloadMaxChunkBytes}
     * @param downloadMaxChunkBytes largest chunk {@code DownloadContent} sends; a
     *        request's larger {@code chunk_bytes} is lowered to it; must be positive
     */
    public MicrosoftGrpcService(MicrosoftConnectorConfig config, GraphFiles files,
            long attachmentMaxBytes, MicrosoftChangeSink downstream,
            ConnectionServiceGrpc.ConnectionServiceBlockingStub connections, int downloadChunkBytes,
            int downloadMaxChunkBytes) {
        this(config, files, attachmentMaxBytes, downstream, connections, downloadChunkBytes,
                downloadMaxChunkBytes, null);
    }

    /**
     * Creates a service whose catalog and inline connections send through a given
     * HTTP client.
     *
     * @param config default (environment) connector config
     * @param files the default connection's authorized files API
     * @param attachmentMaxBytes server-wide inline byte limit; 0 = no limit
     * @param downstream optional extra sink for {@code Sync}; {@code null} for none
     * @param connections {@code ConnectionService} stub for {@code connection_id}
     *        lookups; {@code null} when no catalog is configured
     * @param downloadChunkBytes default chunk size for {@code DownloadContent};
     *        must be positive and at most {@code downloadMaxChunkBytes}
     * @param downloadMaxChunkBytes largest chunk {@code DownloadContent} sends; a
     *        request's larger {@code chunk_bytes} is lowered to it; must be positive
     * @param http the HTTP client of catalog and inline connections, which
     *        {@link #close()} shuts down; {@code null} makes one on first use
     */
    MicrosoftGrpcService(MicrosoftConnectorConfig config, GraphFiles files,
            long attachmentMaxBytes, MicrosoftChangeSink downstream,
            ConnectionServiceGrpc.ConnectionServiceBlockingStub connections, int downloadChunkBytes,
            int downloadMaxChunkBytes, java.net.http.HttpClient http) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(files, "files");
        if (attachmentMaxBytes < 0) {
            throw new IllegalArgumentException("attachmentMaxBytes must not be negative");
        }
        if (downloadChunkBytes <= 0) {
            throw new IllegalArgumentException("downloadChunkBytes must be positive");
        }
        if (downloadMaxChunkBytes <= 0) {
            throw new IllegalArgumentException("downloadMaxChunkBytes must be positive");
        }
        if (downloadChunkBytes > downloadMaxChunkBytes) {
            throw new IllegalArgumentException("downloadChunkBytes " + downloadChunkBytes
                    + " is above downloadMaxChunkBytes " + downloadMaxChunkBytes);
        }
        this.sessions = new MicrosoftSessions(config, files, connections, http);
        this.mapper = new MicrosoftMapper();
        this.attachmentMaxBytes = attachmentMaxBytes;
        this.downstream = downstream;
        this.downloadChunkBytes = downloadChunkBytes;
        this.downloadMaxChunkBytes = downloadMaxChunkBytes;
        this.plans = new WritePlans(mapper, () -> sharePoint);
    }

    /** Shuts down the HTTP client of the catalog and inline connections. */
    @Override
    public void close() {
        sessions.close();
    }

    /**
     * Sets how long a {@code Mutate} batch waits for more ops before it is sent.
     *
     * @param millis the wait in milliseconds
     */
    void mutateLingerMillis(long millis) {
        this.mutateLingerMillis = millis;
    }

    /**
     * Sets the most bytes one {@code UploadItem} call that declares no
     * {@code size} may spool before it is refused with RESOURCE_EXHAUSTED.
     * Uploads that declare their size are not spooled.
     *
     * @param bytes the limit in bytes; 0 = no limit
     * @throws IllegalArgumentException if {@code bytes} is negative
     */
    public void uploadMaxSpoolBytes(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("uploadMaxSpoolBytes must not be negative");
        }
        this.uploadMaxSpoolBytes = bytes;
    }

    /**
     * Sets the most {@code UploadItem} calls in progress at a time; a call
     * over it is refused with RESOURCE_EXHAUSTED at its header. Calls already
     * in progress keep their slots under the old limit.
     *
     * @param uploads the limit; 0 = no limit
     * @throws IllegalArgumentException if {@code uploads} is negative
     */
    public void maxConcurrentUploads(int uploads) {
        if (uploads < 0) {
            throw new IllegalArgumentException("maxConcurrentUploads must not be negative");
        }
        this.uploadSlots = uploads == 0 ? null : new java.util.concurrent.Semaphore(uploads);
        this.maxConcurrentUploads = uploads;
    }

    /**
     * The {@code UploadItem} calls holding a slot now.
     *
     * @return the calls in progress; 0 when there is no limit
     */
    int uploadsInProgress() {
        java.util.concurrent.Semaphore slots = uploadSlots;
        return slots == null ? 0 : maxConcurrentUploads - slots.availablePermits();
    }

    /**
     * Sets where {@code UploadItem} keeps content of undeclared size until
     * the end frame.
     *
     * @param spool the spool files
     */
    void uploadSpool(UploadSpool spool) {
        this.uploadSpool = Objects.requireNonNull(spool, "spool");
    }

    // ------------------------------------------------------------ identity

    @Override
    public void getMe(GetMeRequest request, StreamObserver<GetMeResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            requireDelegated(session, "/me");
            JsonNode me = session.pager().get(List.of("/me?$select=" + GraphPaths.USER_SELECT, "/me"),
                    Map.of());
            return GetMeResponse.newBuilder().setUser(valid(mapper.toUser(me))).build();
        });
    }

    @Override
    public void probeConnection(ProbeConnectionRequest request,
            StreamObserver<ProbeConnectionResponse> observer) {
        unary(observer, () -> {
            boolean credential = !request.getClientSecret().isBlank()
                    || !request.getClientCertificatePem().isBlank();
            boolean inline = !request.getTenantId().isBlank() || !request.getClientId().isBlank()
                    || credential;
            MicrosoftSessions.Session session;
            if (inline) {
                if (request.getTenantId().isBlank() || request.getClientId().isBlank() || !credential) {
                    throw new IllegalArgumentException("an inline probe needs tenant_id, client_id and"
                            + " client_secret or client_certificate_pem");
                }
                session = sessions.inline(request.getTenantId(), request.getClientId(),
                        request.getClientSecret(), request.getClientCertificatePem());
            } else {
                session = sessions.resolve(request.getConnectionId());
            }
            int limit = request.getLimit() <= 0 ? DEFAULT_PROBE_SITES : request.getLimit();
            ProbeConnectionResponse.Builder response = ProbeConnectionResponse.newBuilder()
                    .setConnectionId(inline ? "" : session.connectionId());
            try {
                AuthMode mode = session.authMode();
                String route = mode == AuthMode.AUTH_MODE_APPLICATION
                        ? "/sites/getAllSites?$select=id" : "/sites?search=*&$select=id";
                List<String> ids = new ArrayList<>();
                session.pager().forEach(List.of(route), Map.of(), node -> {
                    ids.add(node.path("id").asText(""));
                    return ids.size() < limit;
                });
                response.setOk(true).setAuthMode(session.authMode()).addAllSiteIds(ids);
                sessions.recordProbe(session.connectionId(), true, null);
            } catch (IOException | RuntimeException e) {
                String message = scrub(String.valueOf(e.getMessage()), request.getClientSecret());
                response.setOk(false).setAuthMode(safeMode(session)).setErrorMessage(message);
                if (!inline) {
                    sessions.recordProbe(session.connectionId(), false, message);
                }
            }
            return response.build();
        });
    }

    // ------------------------------------------------------------ directory

    @Override
    public void listUsers(ListUsersRequest request, StreamObserver<ListUsersResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            session.pager().forEach(List.of("/users?$select=" + GraphPaths.USER_SELECT, "/users"),
                    Map.of(), node -> {
                        observer.onNext(ListUsersResponse.newBuilder()
                                .setUser(valid(mapper.toUser(node))).build());
                        return true;
                    });
        });
    }

    @Override
    public void listGroups(ListGroupsRequest request, StreamObserver<ListGroupsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            session.pager().forEach(List.of("/groups?$select=" + GraphPaths.GROUP_SELECT, "/groups"),
                    Map.of(), node -> {
                        observer.onNext(ListGroupsResponse.newBuilder()
                                .setGroup(valid(mapper.toGroup(node))).build());
                        return true;
                    });
        });
    }

    @Override
    public void listGroupTransitiveMembers(ListGroupTransitiveMembersRequest request,
            StreamObserver<ListGroupTransitiveMembersResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = "/groups/" + GraphPaths.segment(request.getGroupId(), "group_id")
                    + "/transitiveMembers";
            session.pager().forEach(List.of(route), Map.of(), node -> {
                observer.onNext(ListGroupTransitiveMembersResponse.newBuilder()
                        .setMember(valid(mapper.toMember(node))).build());
                return true;
            });
        });
    }

    @Override
    public void listGroupOwners(ai.pipestream.microsoft.v1.ListGroupOwnersRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.ListGroupOwnersResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = "/groups/" + GraphPaths.segment(request.getGroupId(), "group_id") + "/owners";
            session.pager().forEach(List.of(route), Map.of(), node -> {
                observer.onNext(ai.pipestream.microsoft.v1.ListGroupOwnersResponse.newBuilder()
                        .setOwner(valid(mapper.toMember(node))).build());
                return true;
            });
        });
    }

    @Override
    public void listUserTransitiveMemberOf(ListUserTransitiveMemberOfRequest request,
            StreamObserver<ListUserTransitiveMemberOfResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = "/users/" + GraphPaths.segment(request.getUserId(), "user_id")
                    + "/transitiveMemberOf";
            session.pager().forEach(List.of(route), Map.of(), node -> {
                observer.onNext(ListUserTransitiveMemberOfResponse.newBuilder()
                        .setMember(valid(mapper.toMember(node))).build());
                return true;
            });
        });
    }

    // ------------------------------------------------------------ sites

    @Override
    public void listSites(ListSitesRequest request, StreamObserver<ListSitesResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String query = request.getQuery().isBlank() ? "*" : request.getQuery();
            String base = "/sites?search=" + GraphPaths.query(query);
            List<Site> sites = new ArrayList<>();
            int cap = request.getLimit();
            session.pager().forEach(List.of(base + "&$select=" + GraphPaths.SITE_SELECT, base),
                    Map.of(), node -> {
                        sites.add(valid(mapper.toSite(node)));
                        return cap <= 0 || sites.size() < cap;
                    });
            return ListSitesResponse.newBuilder().addAllSites(sites).build();
        });
    }

    @Override
    public void listAllSites(ListAllSitesRequest request,
            StreamObserver<ListAllSitesResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            requireApplication(session, "/sites/getAllSites");
            String base = "/sites/getAllSites";
            session.pager().forEach(List.of(base + "?$select=" + GraphPaths.SITE_SELECT, base),
                    Map.of(), node -> {
                        Site site = valid(mapper.toSite(node));
                        if (request.getIncludePersonalSites() || !site.getIsPersonalSite()) {
                            observer.onNext(ListAllSitesResponse.newBuilder().setSite(site).build());
                        }
                        return true;
                    });
        });
    }

    @Override
    public void getSite(GetSiteRequest request, StreamObserver<GetSiteResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = "/sites/" + GraphPaths.site(request.getSiteId());
            Site site = valid(mapper.toSite(session.pager().get(
                    List.of(route + "?$select=" + GraphPaths.SITE_SELECT, route), Map.of())));
            return GetSiteResponse.newBuilder().setSite(site).build();
        });
    }

    @Override
    public void listSubsites(ListSubsitesRequest request,
            StreamObserver<ListSubsitesResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = "/sites/" + GraphPaths.site(request.getSiteId()) + "/sites";
            session.pager().forEach(List.of(route + "?$select=" + GraphPaths.SITE_SELECT, route),
                    Map.of(), node -> {
                        Site site = mapper.toSite(node);
                        if (!site.hasParentReference()) {
                            site = site.toBuilder().setParentReference(ItemReference.newBuilder()
                                    .setSiteId(request.getSiteId())).build();
                        }
                        observer.onNext(ListSubsitesResponse.newBuilder().setSite(valid(site)).build());
                        return true;
                    });
        });
    }

    @Override
    public void deltaSites(DeltaSitesRequest request, StreamObserver<DeltaSitesResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            requireApplication(session, "/sites/delta");
            String base = "/sites/delta";
            DeltaStart start = deltaStart(session, request.getDeltaLink(),
                    List.of(base + "?$select=" + GraphPaths.SITE_SELECT, base), base, "sites");
            GraphPager.DeltaOutcome outcome = session.pager().delta(start.fresh(), start.link(),
                    Map.of(), new GraphPager.DeltaVisitor() {
                        @Override
                        public void resync(DeltaResync resync) {
                            observer.onNext(DeltaSitesResponse.newBuilder().setResync(resync).build());
                        }

                        @Override
                        public void item(JsonNode node) {
                            observer.onNext(DeltaSitesResponse.newBuilder()
                                    .setSite(valid(mapper.toSite(node))).build());
                        }
                    });
            observer.onNext(DeltaSitesResponse.newBuilder().setDeltaLink(outcome.deltaLink()).build());
        });
    }

    @Override
    public void deltaGroups(DeltaGroupsRequest request, StreamObserver<DeltaGroupsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            GraphPager.DeltaOutcome outcome = groupsDelta(session, request.getDeltaLink(),
                    request.getIncludeMembers(),
                    resync -> observer.onNext(DeltaGroupsResponse.newBuilder().setResync(resync).build()),
                    change -> observer.onNext(DeltaGroupsResponse.newBuilder().setChange(change).build()));
            observer.onNext(DeltaGroupsResponse.newBuilder().setDeltaLink(outcome.deltaLink()).build());
        });
    }

    @Override
    public void deltaUsers(DeltaUsersRequest request, StreamObserver<DeltaUsersResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            GraphPager.DeltaOutcome outcome = usersDelta(session, request.getDeltaLink(),
                    resync -> observer.onNext(DeltaUsersResponse.newBuilder().setResync(resync).build()),
                    change -> observer.onNext(DeltaUsersResponse.newBuilder().setChange(change).build()));
            observer.onNext(DeltaUsersResponse.newBuilder().setDeltaLink(outcome.deltaLink()).build());
        });
    }

    @Override
    public void getGroup(ai.pipestream.microsoft.v1.GetGroupRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.GetGroupResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = DirectoryWriter.group(request.getGroupId());
            return ai.pipestream.microsoft.v1.GetGroupResponse.newBuilder()
                    .setGroup(valid(mapper.toGroup(session.pager().get(
                            List.of(route + "?$select=" + GraphPaths.GROUP_SELECT, route), Map.of()))))
                    .build();
        });
    }

    @Override
    public void createGroup(ai.pipestream.microsoft.v1.CreateGroupRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.CreateGroupResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return ai.pipestream.microsoft.v1.CreateGroupResponse.newBuilder()
                    .setGroup(valid(mapper.toGroup(
                            DirectoryWriter.createGroup(session.graph(), request.getGroup()))))
                    .build();
        });
    }

    @Override
    public void updateGroup(ai.pipestream.microsoft.v1.UpdateGroupRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.UpdateGroupResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DirectoryWriter.updateGroup(session.graph(), request);
            return ai.pipestream.microsoft.v1.UpdateGroupResponse.getDefaultInstance();
        });
    }

    @Override
    public void deleteGroup(ai.pipestream.microsoft.v1.DeleteGroupRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.DeleteGroupResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DirectoryWriter.deleteGroup(session.graph(), request.getGroupId());
            return ai.pipestream.microsoft.v1.DeleteGroupResponse.getDefaultInstance();
        });
    }

    @Override
    public void addGroupMember(ai.pipestream.microsoft.v1.AddGroupMemberRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.AddGroupMemberResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DirectoryWriter.addMember(session.graph(), request.getGroupId(), request.getMemberId());
            return ai.pipestream.microsoft.v1.AddGroupMemberResponse.getDefaultInstance();
        });
    }

    @Override
    public void removeGroupMember(ai.pipestream.microsoft.v1.RemoveGroupMemberRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.RemoveGroupMemberResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DirectoryWriter.removeMember(session.graph(), request.getGroupId(), request.getMemberId());
            return ai.pipestream.microsoft.v1.RemoveGroupMemberResponse.getDefaultInstance();
        });
    }

    /**
     * Reads {@code /groups/delta}.
     *
     * @param session the connection
     * @param deltaLink where to resume; empty = every group, {@code latest} = only the link
     * @param includeMembers whether member changes are read too
     * @param resync told when Graph rejected the link and everything follows
     * @param change receives each group change
     * @return the terminal delta link and whether Graph rejected the starting one
     * @throws IOException if Graph fails
     * @throws InterruptedException if interrupted
     */
    GraphPager.DeltaOutcome groupsDelta(MicrosoftSessions.Session session, String deltaLink,
            boolean includeMembers, Consumer<DeltaResync> resync, Consumer<GroupChange> change)
            throws IOException, InterruptedException {
        return directoryDelta(session, "groups", GraphPaths.GROUP_SELECT
                + (includeMembers ? ",members" : ""), deltaLink, resync,
                node -> change.accept(valid(mapper.toGroupChange(node))));
    }

    /**
     * Reads {@code /users/delta}.
     *
     * @param session the connection
     * @param deltaLink where to resume; empty = every user, {@code latest} = only the link
     * @param resync told when Graph rejected the link and everything follows
     * @param change receives each user change
     * @return the terminal delta link and whether Graph rejected the starting one
     * @throws IOException if Graph fails
     * @throws InterruptedException if interrupted
     */
    GraphPager.DeltaOutcome usersDelta(MicrosoftSessions.Session session, String deltaLink,
            Consumer<DeltaResync> resync, Consumer<UserChange> change)
            throws IOException, InterruptedException {
        return directoryDelta(session, "users", GraphPaths.USER_SELECT, deltaLink, resync,
                node -> change.accept(valid(mapper.toUserChange(node))));
    }

    private static GraphPager.DeltaOutcome directoryDelta(MicrosoftSessions.Session session,
            String collection, String select, String deltaLink, Consumer<DeltaResync> resync,
            Consumer<JsonNode> item) throws IOException, InterruptedException {
        String base = "/" + collection + "/delta";
        String link = deltaLink.trim();
        List<String> fresh = List.of(base + "?$select=" + select);
        if (link.equalsIgnoreCase("latest")) {
            // Directory deltas spell the "from now" token differently from drives and sites.
            fresh = List.of(base + "?$deltatoken=latest");
            link = "";
        } else if (!link.isEmpty()) {
            GraphLinks.requireDeltaLink(session.graph().baseUrl(), link, collection);
        }
        return session.pager().delta(fresh, link, Map.of(), new GraphPager.DeltaVisitor() {
            @Override
            public void resync(DeltaResync notice) {
                resync.accept(notice);
            }

            @Override
            public void item(JsonNode node) {
                item.accept(node);
            }
        });
    }

    // ------------------------------------------------------------ drives

    @Override
    public void listDrives(ListDrivesRequest request, StreamObserver<ListDrivesResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route;
            String siteId = "";
            if (!request.getSiteId().isBlank()) {
                route = "/sites/" + GraphPaths.site(request.getSiteId()) + "/drives";
                siteId = request.getSiteId();
            } else if (!request.getUserId().isBlank()) {
                route = "/users/" + GraphPaths.segment(request.getUserId(), "user_id") + "/drives";
            } else if (!request.getGroupId().isBlank()) {
                route = "/groups/" + GraphPaths.segment(request.getGroupId(), "group_id") + "/drives";
            } else {
                requireDelegated(session, "/me/drives");
                route = "/me/drives";
            }
            String owner = siteId;
            List<Drive> drives = new ArrayList<>();
            session.pager().forEach(List.of(route + "?$select=" + GraphPaths.DRIVE_SELECT, route),
                    Map.of(), node -> {
                        drives.add(valid(mapper.toDrive(node, owner)));
                        return true;
                    });
            return ListDrivesResponse.newBuilder().addAllDrives(drives).build();
        });
    }

    @Override
    public void getDrive(GetDriveRequest request, StreamObserver<GetDriveResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = GraphPaths.drive(request.getDriveId());
            Drive drive = valid(mapper.toDrive(session.pager().get(
                    List.of(route + "?$select=" + GraphPaths.DRIVE_SELECT, route), Map.of())));
            return GetDriveResponse.newBuilder().setDrive(drive).build();
        });
    }

    @Override
    public void listChildren(ListChildrenRequest request,
            StreamObserver<ListChildrenResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DriveItemExpander expander = expander(session, request.hasInclude(), request.getInclude(),
                    false);
            String route = request.getFolderId().isBlank()
                    ? childrenByPath(request.getDriveId(), request.getFolderPath())
                    : GraphPaths.item(request.getDriveId(), request.getFolderId()) + "/children";
            session.pager().forEach(expander.candidates(route), Map.of(), node -> {
                DriveItem item = expander.expand(mapper.toDriveItem(node, request.getDriveId()));
                observer.onNext(ListChildrenResponse.newBuilder().setItem(valid(item)).build());
                return true;
            });
        });
    }

    @Override
    public void getItem(GetItemRequest request, StreamObserver<GetItemResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DriveItemExpander expander = expander(session, request.hasInclude(), request.getInclude(),
                    true);
            String route = request.getItemId().isBlank()
                    ? GraphPaths.itemByPath(request.getDriveId(), request.getPath())
                    : GraphPaths.item(request.getDriveId(), request.getItemId());
            DriveItem item = readItem(session, expander, route, request.getDriveId());
            return GetItemResponse.newBuilder().setItem(valid(item)).build();
        });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void downloadItem(DownloadItemRequest request,
            StreamObserver<DownloadItemResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DriveItemExpander expander = expander(session, request.hasInclude(), request.getInclude(),
                    true);
            DriveItem item = readItem(session, expander,
                    GraphPaths.item(request.getDriveId(), request.getItemId()), request.getDriveId());
            if (request.getIncludeContent()) {
                item = withContent(session, item, inlineLimit(request.getMaxInlineBytes()));
            }
            return DownloadItemResponse.newBuilder().setItem(valid(item)).build();
        });
    }

    @Override
    public void downloadContent(DownloadContentRequest request,
            StreamObserver<DownloadContentResponse> observer) {
        stream(observer, () -> {
            if (request.getOffset() < 0 || request.getLength() < 0 || request.getChunkBytes() < 0) {
                throw new IllegalArgumentException("offset, length and chunk_bytes must not be negative");
            }
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            DriveItemExpander expander = expander(session, request.hasInclude(), request.getInclude(),
                    true);
            String itemRoute = GraphPaths.item(request.getDriveId(), request.getItemId());
            DriveItem item = readItem(session, expander, itemRoute, request.getDriveId());
            if (item.getFolder() || item.hasPackage()) {
                throw Status.FAILED_PRECONDITION
                        .withDescription("item " + item.getId() + " is a folder; no binary")
                        .asRuntimeException();
            }
            FlowControl flow = FlowControl.of(observer);
            flow.awaitReady();
            observer.onNext(DownloadContentResponse.newBuilder().setItem(valid(item)).build());
            String route = request.getVersionId().isBlank() ? itemRoute + "/content"
                    : itemRoute + "/versions/" + GraphPaths.segment(request.getVersionId(), "version_id")
                            + "/content";
            if (!request.getFormat().isBlank()) {
                route += "?format=" + GraphPaths.query(request.getFormat());
            }
            long offset = request.getOffset();
            long length = request.getLength();
            String range = offset == 0 && length == 0 ? ""
                    : "bytes=" + offset + "-" + (length > 0 ? Long.toString(offset + length - 1) : "");
            int chunk = request.getChunkBytes() == 0 ? downloadChunkBytes
                    : Math.min(request.getChunkBytes(), downloadMaxChunkBytes);
            try (GraphClient.Content content = session.graph().openContent(route, range)) {
                InputStream in = content.body();
                if (content.status() != 206 && offset > 0) {
                    // Graph ignored the range: apply it here, with HTTP 416's rule
                    // (an offset at or past the end is not satisfiable).
                    try {
                        in.skipNBytes(offset);
                    } catch (java.io.EOFException e) {
                        throw outOfRange(item, offset);
                    }
                    int probe = in.read();
                    if (probe < 0) {
                        throw outOfRange(item, offset);
                    }
                    in = new java.io.SequenceInputStream(
                            new java.io.ByteArrayInputStream(new byte[] {(byte) probe}), in);
                }
                long remaining = length > 0 ? length : Long.MAX_VALUE;
                while (remaining > 0) {
                    byte[] buffer = in.readNBytes((int) Math.min(chunk, remaining));
                    if (buffer.length == 0) {
                        break;
                    }
                    remaining -= buffer.length;
                    flow.awaitReady();
                    observer.onNext(DownloadContentResponse.newBuilder()
                            .setChunk(ByteString.copyFrom(buffer)).build());
                }
            }
        });
    }

    private static StatusRuntimeException outOfRange(DriveItem item, long offset) {
        return Status.OUT_OF_RANGE
                .withDescription("offset " + offset + " is at or past the end of item " + item.getId())
                .asRuntimeException();
    }

    @Override
    public void deltaDriveItems(DeltaDriveItemsRequest request,
            StreamObserver<DeltaDriveItemsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String driveId = request.getDriveId();
            String drive = GraphPaths.drive(driveId);
            String folder = request.getItemId();
            String routeBase;
            String[] routeSegments;
            if (folder.isBlank() || folder.equalsIgnoreCase("root")) {
                routeBase = drive + "/root/delta";
                routeSegments = new String[] {"drives", driveId, "root"};
            } else {
                JsonNode driveNode = session.graph().get(drive + "?$select=id,driveType", Map.of());
                if (!"personal".equals(driveNode.path("driveType").asText(""))) {
                    throw new IllegalArgumentException("folder-scoped delta (item_id) is supported on "
                            + "OneDrive personal only; OneDrive for Business and SharePoint support "
                            + "delta on the drive root");
                }
                routeBase = GraphPaths.item(driveId, folder) + "/delta";
                routeSegments = new String[] {"drives", driveId, "items", folder};
            }
            DriveItemExpander expander = expander(session, request.hasInclude(), request.getInclude(),
                    false);
            Map<String, String> headers = DeltaHeaders.prefer(request.getPreferences());
            DeltaStart start = deltaStart(session, request.getDeltaLink(),
                    expander.candidates(routeBase), routeBase, routeSegments);
            GraphPager.DeltaOutcome outcome = session.pager().delta(start.fresh(), start.link(), headers,
                    new GraphPager.DeltaVisitor() {
                        @Override
                        public void resync(DeltaResync resync) {
                            observer.onNext(DeltaDriveItemsResponse.newBuilder().setResync(resync).build());
                        }

                        @Override
                        public void item(JsonNode node) throws IOException, InterruptedException {
                            DriveItem item = expander.expand(mapper.toDriveItem(node, driveId));
                            observer.onNext(DeltaDriveItemsResponse.newBuilder()
                                    .setItem(valid(item)).build());
                        }
                    });
            observer.onNext(DeltaDriveItemsResponse.newBuilder()
                    .setDeltaLink(outcome.deltaLink()).build());
        });
    }

    @Override
    public void listItemVersions(ListItemVersionsRequest request,
            StreamObserver<ListItemVersionsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = GraphPaths.item(request.getDriveId(), request.getItemId()) + "/versions";
            session.pager().forEach(List.of(route), Map.of(), node -> {
                observer.onNext(ListItemVersionsResponse.newBuilder()
                        .setVersion(valid(mapper.toVersion(node, request.getDriveId(),
                                request.getItemId())))
                        .build());
                return true;
            });
        });
    }

    // ------------------------------------------------------------ lists

    @Override
    public void listLists(ListListsRequest request, StreamObserver<ListListsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String route = "/sites/" + GraphPaths.site(request.getSiteId()) + "/lists";
            session.pager().forEach(List.of(route + "?$select=" + GraphPaths.LIST_SELECT, route),
                    Map.of(), node -> {
                        SharePointList list = mapper.toList(node, request.getSiteId());
                        if (request.getIncludeHidden()
                                || (!list.getIsSystem() && !list.getList().getHidden())) {
                            observer.onNext(ListListsResponse.newBuilder().setList(valid(list)).build());
                        }
                        return true;
                    });
        });
    }

    @Override
    public void getList(GetListRequest request, StreamObserver<GetListResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SharePointList list;
            if (!request.getListId().isBlank()) {
                String route = GraphPaths.list(request.getSiteId(), request.getListId());
                list = mapper.toList(session.pager().get(
                        List.of(route + "?$select=" + GraphPaths.LIST_SELECT, route), Map.of()),
                        request.getSiteId());
            } else if (!request.getDriveId().isBlank()) {
                String route = GraphPaths.drive(request.getDriveId()) + "/list";
                list = mapper.toList(session.pager().get(
                        List.of(route + "?$select=" + GraphPaths.LIST_SELECT, route), Map.of()),
                        request.getSiteId()).toBuilder().setDriveId(request.getDriveId()).build();
            } else {
                throw new IllegalArgumentException("site_id with list_id, or drive_id, is required");
            }
            return GetListResponse.newBuilder().setList(valid(list)).build();
        });
    }

    @Override
    public void listListItems(ListListItemsRequest request,
            StreamObserver<ListListItemsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            ListItemReader reader = reader(session, request.getSiteId(), request.getListId(),
                    request.getInclude());
            Map<String, String> headers = request.getFilter().isBlank() ? Map.of()
                    : Map.of("Prefer", GraphPaths.HONOR_NON_INDEXED);
            session.pager().forEach(reader.listCandidates(request.getFilter()), headers, node -> {
                observer.onNext(ListListItemsResponse.newBuilder()
                        .setItem(valid(reader.read(node))).build());
                return true;
            });
        });
    }

    @Override
    public void getListItem(GetListItemRequest request, StreamObserver<GetListItemResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            ListItemReader reader = reader(session, request.getSiteId(), request.getListId(),
                    request.getInclude());
            JsonNode node = session.pager().get(reader.itemCandidates(request.getItemId()), Map.of());
            return GetListItemResponse.newBuilder().setItem(valid(reader.read(node))).build();
        });
    }

    @Override
    public void deltaListItems(DeltaListItemsRequest request,
            StreamObserver<DeltaListItemsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String siteId = canonicalSiteId(session, request.getSiteId(), request.getDeltaLink());
            ListItemReader reader = reader(session, siteId, request.getListId(), request.getInclude());
            String base = GraphPaths.list(siteId, request.getListId()) + "/items/delta";
            DeltaStart start = deltaStart(session, request.getDeltaLink(), reader.deltaCandidates(), base,
                    "sites", siteId, "lists", request.getListId(), "items");
            GraphPager.DeltaOutcome outcome = session.pager().delta(start.fresh(), start.link(), Map.of(),
                    new GraphPager.DeltaVisitor() {
                        @Override
                        public void resync(DeltaResync resync) {
                            observer.onNext(DeltaListItemsResponse.newBuilder().setResync(resync).build());
                        }

                        @Override
                        public void item(JsonNode node) throws IOException, InterruptedException {
                            observer.onNext(DeltaListItemsResponse.newBuilder()
                                    .setItem(valid(reader.read(node))).build());
                        }
                    });
            observer.onNext(DeltaListItemsResponse.newBuilder().setDeltaLink(outcome.deltaLink()).build());
        });
    }

    @Override
    public void listColumns(ListColumnsRequest request, StreamObserver<ListColumnsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String site = "/sites/" + GraphPaths.site(request.getSiteId());
            String route;
            String listId = "";
            String contentTypeId = "";
            if (!request.getListId().isBlank() && !request.getContentTypeId().isBlank()) {
                route = GraphPaths.list(request.getSiteId(), request.getListId()) + "/contentTypes/"
                        + GraphPaths.segment(request.getContentTypeId(), "content_type_id") + "/columns";
                listId = request.getListId();
                contentTypeId = request.getContentTypeId();
            } else if (!request.getListId().isBlank()) {
                route = GraphPaths.list(request.getSiteId(), request.getListId()) + "/columns";
                listId = request.getListId();
            } else if (!request.getContentTypeId().isBlank()) {
                route = site + "/contentTypes/"
                        + GraphPaths.segment(request.getContentTypeId(), "content_type_id") + "/columns";
                contentTypeId = request.getContentTypeId();
            } else {
                route = site + "/columns";
            }
            String list = listId;
            String contentType = contentTypeId;
            session.pager().forEach(List.of(route), Map.of(), node -> {
                ColumnDefinition column = mapper.toColumn(node, request.getSiteId(), list, contentType);
                observer.onNext(ListColumnsResponse.newBuilder().setColumn(valid(column)).build());
                return true;
            });
        });
    }

    // ------------------------------------------------------------ permissions

    @Override
    public void listPermissions(ListPermissionsRequest request,
            StreamObserver<ListPermissionsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            PermissionTarget target = request.getTarget();
            String route = PermissionWriter.permissions(target);
            session.pager().forEach(List.of(route), Map.of(), node -> {
                observer.onNext(ListPermissionsResponse.newBuilder()
                        .setPermission(valid(mapper.toPermission(node, target))).build());
                return true;
            });
        });
    }

    @Override
    public void getPermission(ai.pipestream.microsoft.v1.GetPermissionRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.GetPermissionResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            JsonNode node = session.graph().get(
                    PermissionWriter.permission(request.getTarget(), request.getPermissionId()));
            return ai.pipestream.microsoft.v1.GetPermissionResponse.newBuilder()
                    .setPermission(valid(mapper.toPermission(node, request.getTarget()))).build();
        });
    }

    @Override
    public void createSharingLink(ai.pipestream.microsoft.v1.CreateSharingLinkRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.CreateSharingLinkResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            GraphClient.Reply reply = PermissionWriter.createLink(session.graph(), request);
            return ai.pipestream.microsoft.v1.CreateSharingLinkResponse.newBuilder()
                    .setPermission(valid(mapper.toPermission(reply.body(), request.getTarget())))
                    .setCreated(reply.status() == 201)
                    .build();
        });
    }

    @Override
    public void inviteRecipients(ai.pipestream.microsoft.v1.InviteRecipientsRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.InviteRecipientsResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            PermissionTarget target = PermissionWriter.target(request.getItem());
            ai.pipestream.microsoft.v1.InviteRecipientsResponse.Builder response =
                    ai.pipestream.microsoft.v1.InviteRecipientsResponse.newBuilder();
            for (JsonNode node : PermissionWriter.invite(session.graph(), request).path("value")) {
                response.addPermissions(valid(mapper.toPermission(node, target)));
            }
            return response.build();
        });
    }

    @Override
    public void updatePermission(ai.pipestream.microsoft.v1.UpdatePermissionRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.UpdatePermissionResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return ai.pipestream.microsoft.v1.UpdatePermissionResponse.newBuilder()
                    .setPermission(valid(mapper.toPermission(
                            PermissionWriter.update(session.graph(), request), request.getTarget())))
                    .build();
        });
    }

    @Override
    public void deletePermission(ai.pipestream.microsoft.v1.DeletePermissionRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.DeletePermissionResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            PermissionWriter.delete(session.graph(), request.getTarget(), request.getPermissionId());
            return ai.pipestream.microsoft.v1.DeletePermissionResponse.getDefaultInstance();
        });
    }

    @Override
    public void grantLinkAccess(ai.pipestream.microsoft.v1.GrantLinkAccessRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.GrantLinkAccessResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            PermissionTarget target = PermissionWriter.target(request.getItem());
            ai.pipestream.microsoft.v1.GrantLinkAccessResponse.Builder response =
                    ai.pipestream.microsoft.v1.GrantLinkAccessResponse.newBuilder();
            for (JsonNode node : PermissionWriter.grant(session.graph(), request).path("value")) {
                response.addPermissions(valid(mapper.toPermission(node, target)));
            }
            return response.build();
        });
    }

    @Override
    public void revokeLinkAccess(ai.pipestream.microsoft.v1.RevokeLinkAccessRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.RevokeLinkAccessResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return ai.pipestream.microsoft.v1.RevokeLinkAccessResponse.newBuilder()
                    .setPermission(valid(mapper.toPermission(
                            PermissionWriter.revoke(session.graph(), request),
                            PermissionWriter.target(request.getItem()))))
                    .build();
        });
    }

    /** The connection resolver this service uses. */
    MicrosoftSessions sessions() {
        return sessions;
    }

    // ------------------------------------------------------------ site security

    /**
     * Replaces where SharePoint REST tokens come from. A session keeps the tokens
     * of a site it has already called.
     */
    void sharePointTokens(SharePointRest.Tokens tokens) {
        this.sharePoint = new SharePointRest(tokens);
    }

    private static String termStore(String siteId) {
        return "/sites/" + GraphPaths.site(siteId) + "/termStore";
    }

    @Override
    public void getTermStore(ai.pipestream.microsoft.v1.GetTermStoreRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.GetTermStoreResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return ai.pipestream.microsoft.v1.GetTermStoreResponse.newBuilder()
                    .setStore(TermStoreMapper.toStore(session.graph().get(termStore(request.getSiteId()))))
                    .build();
        });
    }

    @Override
    public void listTermGroups(ai.pipestream.microsoft.v1.ListTermGroupsRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.ListTermGroupsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            session.pager().forEach(List.of(termStore(request.getSiteId()) + "/groups"), Map.of(), node -> {
                observer.onNext(ai.pipestream.microsoft.v1.ListTermGroupsResponse.newBuilder()
                        .setGroup(TermStoreMapper.toGroup(node)).build());
                return true;
            });
        });
    }

    @Override
    public void listTermSets(ai.pipestream.microsoft.v1.ListTermSetsRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.ListTermSetsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String path = termStore(request.getSiteId()) + "/groups/"
                    + GraphPaths.segment(request.getGroupId(), "group_id") + "/sets";
            session.pager().forEach(List.of(path), Map.of(), node -> {
                observer.onNext(ai.pipestream.microsoft.v1.ListTermSetsResponse.newBuilder()
                        .setSet(TermStoreMapper.toSet(node, request.getGroupId())).build());
                return true;
            });
        });
    }

    @Override
    public void listTerms(ai.pipestream.microsoft.v1.ListTermsRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.ListTermsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String set = termStore(request.getSiteId()) + "/sets/"
                    + GraphPaths.segment(request.getSetId(), "set_id");
            String path = request.getParentTermId().isBlank() ? set + "/children"
                    : set + "/terms/" + GraphPaths.segment(request.getParentTermId(), "parent_term_id")
                            + "/children";
            session.pager().forEach(List.of(path), Map.of(), node -> {
                observer.onNext(ai.pipestream.microsoft.v1.ListTermsResponse.newBuilder()
                        .setTerm(TermStoreMapper.toTerm(node, request.getSetId(),
                                request.getParentTermId())).build());
                return true;
            });
        });
    }

    @Override
    public void listSiteGroups(ListSiteGroupsRequest request,
            StreamObserver<ListSiteGroupsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            sharePoint.web(session, request.getSiteId()).forEach("/web/sitegroups", node -> {
                observer.onNext(ListSiteGroupsResponse.newBuilder()
                        .setGroup(SiteSecurityMapper.toGroup(node)).build());
                return true;
            });
        });
    }

    @Override
    public void listSiteGroupMembers(ListSiteGroupMembersRequest request,
            StreamObserver<ListSiteGroupMembersResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            if (request.getGroupId() <= 0) {
                throw new IllegalArgumentException("group_id is required");
            }
            sharePoint.web(session, request.getSiteId()).forEach(
                    "/web/sitegroups/getbyid(" + request.getGroupId() + ")/users", node -> {
                        observer.onNext(ListSiteGroupMembersResponse.newBuilder()
                                .setMember(SiteSecurityMapper.toPrincipal(node)).build());
                        return true;
                    });
        });
    }

    @Override
    public void listSiteRoleAssignments(ListSiteRoleAssignmentsRequest request,
            StreamObserver<ListSiteRoleAssignmentsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurable securable = request.getSecurable();
            sharePoint.web(session, SharePointRest.siteId(securable)).forEach(
                    SharePointRest.path(securable) + "/roleassignments?$expand=Member,RoleDefinitionBindings",
                    node -> {
                        observer.onNext(ListSiteRoleAssignmentsResponse.newBuilder()
                                .setAssignment(SiteSecurityMapper.toRoleAssignment(node)).build());
                        return true;
                    });
        });
    }

    @Override
    public void getSiteRoleInheritance(GetSiteRoleInheritanceRequest request,
            StreamObserver<GetSiteRoleInheritanceResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurable securable = request.getSecurable();
            JsonNode node = sharePoint.web(session, SharePointRest.siteId(securable))
                    .get(SharePointRest.path(securable) + "?$select=HasUniqueRoleAssignments");
            return GetSiteRoleInheritanceResponse.newBuilder()
                    .setHasUniqueRoleAssignments(node.path("HasUniqueRoleAssignments").asBoolean(false))
                    .build();
        });
    }

    @Override
    public void listSiteChanges(ListSiteChangesRequest request,
            StreamObserver<ListSiteChangesResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String token = siteChanges(session, request, change -> observer.onNext(
                    ListSiteChangesResponse.newBuilder().setChange(change).build()));
            observer.onNext(ListSiteChangesResponse.newBuilder().setChangeToken(token).build());
        });
    }

    /**
     * Reads a change log of a site.
     *
     * @param session the connection
     * @param request names the site, the scope, the token and the filter
     * @param out receives each change, oldest first
     * @return the change token to resume from
     */
    String siteChanges(MicrosoftSessions.Session session, ListSiteChangesRequest request,
            Consumer<SiteChange> out) throws IOException, InterruptedException {
        SiteChanges.scopePath(request);
        return SiteChanges.read(sharePoint.web(session, request.getSiteId()), request, out);
    }

    @Override
    public void setSiteRoleInheritance(SetSiteRoleInheritanceRequest request,
            StreamObserver<SetSiteRoleInheritanceResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurable securable = request.getSecurable();
            if (securable.getSecurableCase() == SiteSecurable.SecurableCase.SITE_ID) {
                throw new IllegalArgumentException("a site's role inheritance cannot be changed here");
            }
            SharePointRest.Web web = sharePoint.web(session, SharePointRest.siteId(securable));
            String path = SharePointRest.path(securable);
            web.post(path + (request.getInherit() ? "/resetroleinheritance"
                    : "/breakroleinheritance(copyRoleAssignments=" + request.getCopyRoleAssignments()
                            + ",clearSubscopes=" + request.getClearSubscopes() + ")"),
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
            return SetSiteRoleInheritanceResponse.newBuilder()
                    .setHasUniqueRoleAssignments(web.get(path + "?$select=HasUniqueRoleAssignments")
                            .path("HasUniqueRoleAssignments").asBoolean(false))
                    .build();
        });
    }

    @Override
    public void createSiteGroup(ai.pipestream.microsoft.v1.CreateSiteGroupRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.CreateSiteGroupResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return ai.pipestream.microsoft.v1.CreateSiteGroupResponse.newBuilder()
                    .setGroup(SiteSecurityWriter.createGroup(sharePoint.web(session, request.getSiteId()),
                            request.getTitle(), request.getDescription()))
                    .build();
        });
    }

    @Override
    public void deleteSiteGroup(ai.pipestream.microsoft.v1.DeleteSiteGroupRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.DeleteSiteGroupResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurityWriter.deleteGroup(sharePoint.web(session, request.getSiteId()), request.getGroupId());
            return ai.pipestream.microsoft.v1.DeleteSiteGroupResponse.getDefaultInstance();
        });
    }

    @Override
    public void addSiteGroupMember(ai.pipestream.microsoft.v1.AddSiteGroupMemberRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.AddSiteGroupMemberResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return ai.pipestream.microsoft.v1.AddSiteGroupMemberResponse.newBuilder()
                    .setMember(SiteSecurityWriter.addMember(sharePoint.web(session, request.getSiteId()), request))
                    .build();
        });
    }

    @Override
    public void removeSiteGroupMember(ai.pipestream.microsoft.v1.RemoveSiteGroupMemberRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.RemoveSiteGroupMemberResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurityWriter.removeMember(sharePoint.web(session, request.getSiteId()),
                    request.getGroupId(), request.getMemberId());
            return ai.pipestream.microsoft.v1.RemoveSiteGroupMemberResponse.getDefaultInstance();
        });
    }

    @Override
    public void listSiteRoleDefinitions(ai.pipestream.microsoft.v1.ListSiteRoleDefinitionsRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.ListSiteRoleDefinitionsResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            sharePoint.web(session, request.getSiteId()).forEach("/web/roledefinitions", node -> {
                observer.onNext(ai.pipestream.microsoft.v1.ListSiteRoleDefinitionsResponse.newBuilder()
                        .setRole(SiteSecurityMapper.toRoleDefinition(node)).build());
                return true;
            });
        });
    }

    @Override
    public void addSiteRoleAssignment(ai.pipestream.microsoft.v1.AddSiteRoleAssignmentRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.AddSiteRoleAssignmentResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurable securable = request.getSecurable();
            SiteSecurityWriter.roleAssignment(sharePoint.web(session, SharePointRest.siteId(securable)),
                    securable, request.getPrincipalId(), request.getRoleDefinitionId(), true);
            return ai.pipestream.microsoft.v1.AddSiteRoleAssignmentResponse.getDefaultInstance();
        });
    }

    @Override
    public void removeSiteRoleAssignment(ai.pipestream.microsoft.v1.RemoveSiteRoleAssignmentRequest request,
            StreamObserver<ai.pipestream.microsoft.v1.RemoveSiteRoleAssignmentResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SiteSecurable securable = request.getSecurable();
            SiteSecurityWriter.roleAssignment(sharePoint.web(session, SharePointRest.siteId(securable)),
                    securable, request.getPrincipalId(), request.getRoleDefinitionId(), false);
            return ai.pipestream.microsoft.v1.RemoveSiteRoleAssignmentResponse.getDefaultInstance();
        });
    }

    // ------------------------------------------------------------ sync

    @Override
    public void sync(SyncRequest request, StreamObserver<SyncResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            SyncCursor since = SyncCursors.decode(request.getSinceCursor(), session.graph().baseUrl());
            DriveItemExpander.Flags flags = DriveItemExpander.Flags.of(request.hasInclude(),
                    request.getInclude(), true);
            ListItemInclude listInclude = request.getListItemInclude();
            MicrosoftCrawler.Options options = new MicrosoftCrawler.Options(
                    request.getDriveIdsList(), request.getSiteIdsList(),
                    request.getFolderPath().isBlank() ? session.config().folderPath()
                            : request.getFolderPath(),
                    request.getIncludeContent(), inlineLimit(request.getMaxInlineBytes()),
                    flags.listColumns(), flags.permissions(), flags.retentionLabel(), flags.publication(),
                    request.getIncludeLists(), listInclude.getDriveItem(), listInclude.getPermissions(),
                    request.getDeltaPreferences(), request.getIncludeSystem(),
                    request.getIncludeSecurity(), since);
            DeltaHeaders.prefer(options.preferences());
            Object lock = new Object();
            MicrosoftChangeSink observerSink = new MicrosoftChangeSink() {
                @Override
                public void emit(MicrosoftChange change) {
                    synchronized (lock) {
                        observer.onNext(SyncResponse.newBuilder().setChange(change).build());
                    }
                }

                @Override
                public void snapshot(MicrosoftSnapshot snapshot) {
                    synchronized (lock) {
                        observer.onNext(SyncResponse.newBuilder().setSnapshot(snapshot).build());
                    }
                }
            };
            MicrosoftChangeSink sink = downstream == null ? observerSink
                    : new CompositeMicrosoftChangeSink(List.of(observerSink,
                            downstream.forConnection(session.connectionId())));
            MicrosoftCrawler.Result result = new MicrosoftCrawler(session.config(), session.files(), sink,
                    options, siteId -> sharePoint.web(session, siteId)).crawl();
            sink.completeRun(result.runId(), result.enumerated(), result.scopes());
            synchronized (lock) {
                observer.onNext(SyncResponse.newBuilder()
                        .setResumeCursor(SyncCursors.encode(result.cursor())).build());
            }
        });
    }

    // ------------------------------------------------------------ helpers

    private DriveItemExpander expander(MicrosoftSessions.Session session, boolean present,
            ai.pipestream.microsoft.v1.DriveItemInclude include, boolean defaultListColumns) {
        return new DriveItemExpander(session.files(), mapper,
                DriveItemExpander.Flags.of(present, include, defaultListColumns));
    }

    // ------------------------------------------------------------ writes

    @Override
    public StreamObserver<UploadItemRequest> uploadItem(
            StreamObserver<UploadItemResponse> observer) {
        return new UploadHandler(sessions, mapper, plans, observer, uploadSpool, uploadMaxSpoolBytes,
                uploadSlots, maxConcurrentUploads);
    }

    @Override
    public void createFolder(CreateFolderRequest request,
            StreamObserver<CreateFolderResponse> observer) {
        unary(observer, () -> plans.createFolder(request)
                .run(sessions.resolve(request.getConnectionId()).graph()));
    }

    @Override
    public void updateDriveItem(UpdateDriveItemRequest request,
            StreamObserver<UpdateDriveItemResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return plans.updateDriveItem(session, request).run(session.graph());
        });
    }

    @Override
    public void deleteDriveItem(DeleteDriveItemRequest request,
            StreamObserver<DeleteDriveItemResponse> observer) {
        unary(observer, () -> plans.deleteDriveItem(request)
                .run(sessions.resolve(request.getConnectionId()).graph()));
    }

    @Override
    public void restoreDriveItemVersion(RestoreDriveItemVersionRequest request,
            StreamObserver<RestoreDriveItemVersionResponse> observer) {
        unary(observer, () -> plans.restoreDriveItemVersion(request)
                .run(sessions.resolve(request.getConnectionId()).graph()));
    }

    @Override
    public void copyDriveItem(CopyDriveItemRequest request,
            StreamObserver<CopyDriveItemResponse> observer) {
        stream(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String sourceDrive = request.getItem().getDriveId();
            String targetDrive = request.getDestinationDriveId().isBlank() ? sourceDrive
                    : request.getDestinationDriveId();
            ObjectNode body = GraphClient.object();
            if (!request.getDestinationDriveId().isBlank()
                    || !request.getDestinationParentId().isBlank()) {
                ObjectNode parent = body.putObject("parentReference").put("driveId", targetDrive);
                if (!request.getDestinationParentId().isBlank()) {
                    parent.put("id", request.getDestinationParentId());
                }
            }
            if (!request.getName().isBlank()) {
                body.put("name", request.getName());
            }
            String route = GraphPaths.item(sourceDrive, request.getItem().getItemId()) + "/copy";
            String conflict = WritePlans.conflict(request.getConflictBehavior());
            if (!conflict.isEmpty()) {
                route += "?@microsoft.graph.conflictBehavior=" + conflict;
            }
            Duration interval = request.hasPollInterval()
                    ? Duration.ofSeconds(request.getPollInterval().getSeconds(),
                            request.getPollInterval().getNanos())
                    : DEFAULT_COPY_POLL_INTERVAL;
            if (interval.isNegative()) {
                throw new IllegalArgumentException("poll_interval must not be negative");
            }
            String monitor = session.graph()
                    .execute(new GraphClient.Call("POST", route, Map.of(), body)).location();
            if (monitor.isBlank()) {
                throw new IOException("Graph accepted the copy without a monitor URL");
            }
            JsonNode copied = awaitCopy(session, monitor, targetDrive, interval, observer);
            observer.onNext(CopyDriveItemResponse.newBuilder()
                    .setItem(valid(mapper.toDriveItem(copied, targetDrive))).build());
        });
    }

    /** Polls a copy monitor URL, streaming progress, and returns the new item's JSON. */
    private static JsonNode awaitCopy(MicrosoftSessions.Session session, String monitor,
            String targetDrive, Duration interval, StreamObserver<CopyDriveItemResponse> observer)
            throws IOException, InterruptedException {
        while (true) {
            GraphClient.Reply reply = session.graph().getUnauthenticated(monitor);
            JsonNode operation = reply.body();
            String status = operation.path("status").asText("");
            if (status.equalsIgnoreCase("failed")) {
                throw new GraphClient.GraphApiException(GraphClient.GraphApiException.NO_HTTP_STATUS,
                        operation.path("error").path("code").asText("operationFailed"),
                        operation.path("error").path("message").asText("the copy failed"),
                        operation.toString());
            }
            String resourceId = operation.path("resourceId").asText("");
            if (!resourceId.isBlank() && !status.equalsIgnoreCase("inProgress")
                    && !status.equalsIgnoreCase("notStarted")) {
                return session.graph().get(GraphPaths.item(targetDrive, resourceId), Map.of());
            }
            if (!operation.path("id").asText("").isBlank() && status.isEmpty()) {
                return operation;
            }
            if (reply.status() == 303 && !reply.location().isBlank()) {
                return session.graph().get(reply.location(), Map.of());
            }
            observer.onNext(CopyDriveItemResponse.newBuilder()
                    .setProgress(CopyProgress.newBuilder().setPercentageComplete(
                            operation.path("percentageComplete").asDouble(0)))
                    .build());
            Thread.sleep(interval);
        }
    }

    @Override
    public void createListItem(CreateListItemRequest request,
            StreamObserver<CreateListItemResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return plans.createListItem(session, request).run(session.graph());
        });
    }

    @Override
    public void updateListItemFields(UpdateListItemFieldsRequest request,
            StreamObserver<UpdateListItemFieldsResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            return plans.updateListItemFields(session, request).run(session.graph());
        });
    }

    @Override
    public void deleteListItem(DeleteListItemRequest request,
            StreamObserver<DeleteListItemResponse> observer) {
        unary(observer, () -> plans.deleteListItem(request)
                .run(sessions.resolve(request.getConnectionId()).graph()));
    }

    @Override
    public void ensureColumns(EnsureColumnsRequest request,
            StreamObserver<EnsureColumnsResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            ColumnScope scope = request.getScope();
            String siteId;
            String listId;
            String route;
            switch (scope.getScopeCase()) {
                case SITE_ID -> {
                    siteId = scope.getSiteId();
                    listId = "";
                    route = "/sites/" + GraphPaths.site(siteId) + "/columns";
                }
                case LIST -> {
                    siteId = scope.getList().getSiteId();
                    listId = scope.getList().getListId();
                    route = GraphPaths.list(siteId, listId) + "/columns";
                }
                default -> throw new IllegalArgumentException("scope is required");
            }
            Map<String, ObjectNode> bodies = new LinkedHashMap<>();
            for (ColumnSpec spec : request.getColumnsList()) {
                if (bodies.put(spec.getName(), ColumnSpecs.toGraph(spec, siteId)) != null) {
                    throw new IllegalArgumentException(
                            "column " + spec.getName() + " is named twice");
                }
            }
            Map<String, JsonNode> existing = new LinkedHashMap<>();
            session.pager().forEach(List.of(route), Map.of(), node -> {
                existing.put(node.path("name").asText(""), node);
                return true;
            });
            EnsureColumnsResponse.Builder response = EnsureColumnsResponse.newBuilder();
            for (ColumnSpec spec : request.getColumnsList()) {
                ColumnOutcome.Builder outcome = ColumnOutcome.newBuilder().setName(spec.getName());
                JsonNode found = existing.get(spec.getName());
                if (found != null) {
                    ColumnDefinition actual = valid(mapper.toColumn(found, siteId, listId, ""));
                    List<String> drift = ColumnSpecs.drift(spec, actual);
                    outcome.setActual(actual).addAllDrift(drift).setState(drift.isEmpty()
                            ? EnsureState.ENSURE_STATE_EXISTS : EnsureState.ENSURE_STATE_DRIFT);
                } else if (request.getDryRun()) {
                    outcome.setState(EnsureState.ENSURE_STATE_WOULD_CREATE);
                } else {
                    try {
                        JsonNode created = ColumnSpecs.needsSharePoint(spec)
                                ? createThroughSharePoint(session, siteId, listId, route, spec)
                                : session.graph().post(route, bodies.get(spec.getName()));
                        outcome.setActual(valid(mapper.toColumn(created, siteId, listId, "")))
                                .setState(EnsureState.ENSURE_STATE_CREATED);
                    } catch (GraphClient.GraphApiException e) {
                        outcome.setState(EnsureState.ENSURE_STATE_FAILED)
                                .setError(GraphErrors.toWriteError(e));
                    }
                }
                response.addColumns(outcome);
            }
            return response.build();
        });
    }

    /** Creates a column with SharePoint's own API and reads it back from Graph. */
    private JsonNode createThroughSharePoint(MicrosoftSessions.Session session, String siteId,
            String listId, String route, ColumnSpec spec) throws IOException, InterruptedException {
        SharePointRest.Web web = sharePoint.web(session, siteId);
        String create = SharePointRest.fields(listId) + "/CreateFieldAsXml";
        String termStoreId = spec.getTermStoreId();
        String noteColumnId = "";
        if (ColumnSpecs.isTerm(spec)) {
            if (termStoreId.isBlank()) {
                termStoreId = web.get(SharePointRest.KEYWORDS_TERM_STORE).path("SspId").asText("");
            }
            if (termStoreId.isBlank()) {
                throw Status.FAILED_PRECONDITION.withDescription("the site names no term store for "
                        + "column " + spec.getName() + "; set term_store_id").asRuntimeException();
            }
            noteColumnId = web.post(create, ColumnSpecs.toSharePointTermNote(spec))
                    .path("Id").asText("");
        }
        web.post(create, ColumnSpecs.toSharePoint(spec, termStoreId, noteColumnId));
        JsonNode[] created = new JsonNode[1];
        session.pager().forEach(List.of(route), Map.of(), node -> {
            if (node.path("name").asText("").equals(spec.getName())) {
                created[0] = node;
            }
            return created[0] == null;
        });
        if (created[0] == null) {
            throw Status.INTERNAL.withDescription("SharePoint created column " + spec.getName()
                    + " but Graph does not list it").asRuntimeException();
        }
        return created[0];
    }

    @Override
    public void ensureList(EnsureListRequest request, StreamObserver<EnsureListResponse> observer) {
        unary(observer, () -> {
            MicrosoftSessions.Session session = sessions.resolve(request.getConnectionId());
            String siteId = request.getSiteId();
            String lists = "/sites/" + GraphPaths.site(siteId) + "/lists";
            String template = request.getTemplate() == ListTemplate.LIST_TEMPLATE_DOCUMENT_LIBRARY
                    ? "documentLibrary" : "genericList";
            ObjectNode body = GraphClient.object();
            body.put("displayName", request.getDisplayName());
            if (!request.getDescription().isEmpty()) {
                body.put("description", request.getDescription());
            }
            body.putObject("list").put("template", template);
            if (request.getColumnsCount() > 0) {
                ArrayNode columns = body.putArray("columns");
                for (ColumnSpec spec : request.getColumnsList()) {
                    columns.add(ColumnSpecs.toGraph(spec, siteId));
                }
            }
            JsonNode found = null;
            try {
                found = session.graph().get(
                        lists + "/" + GraphPaths.segment(request.getDisplayName(), "display_name"),
                        Map.of());
            } catch (GraphClient.GraphApiException e) {
                if (e.status() != 404) {
                    throw e;
                }
            }
            EnsureListResponse.Builder response = EnsureListResponse.newBuilder();
            if (found != null) {
                SharePointList list = valid(mapper.toList(found, siteId));
                boolean same = list.getList().getTemplate().isEmpty()
                        || list.getList().getTemplate().equalsIgnoreCase(template);
                return response.setList(list).setState(same ? EnsureState.ENSURE_STATE_EXISTS
                        : EnsureState.ENSURE_STATE_DRIFT).build();
            }
            if (request.getDryRun()) {
                return response.setState(EnsureState.ENSURE_STATE_WOULD_CREATE).build();
            }
            return response.setList(valid(mapper.toList(session.graph().post(lists, body), siteId)))
                    .setState(EnsureState.ENSURE_STATE_CREATED).build();
        });
    }

    @Override
    public StreamObserver<MutateRequest> mutate(StreamObserver<MutateResponse> observer) {
        return new MutateHandler(sessions, plans, observer, mutateLingerMillis);
    }

    private ListItemReader reader(MicrosoftSessions.Session session, String siteId, String listId,
            ListItemInclude include) {
        GraphPaths.list(siteId, listId);
        return new ListItemReader(session.pager(), mapper, siteId, listId, include.getDriveItem(),
                include.getPermissions());
    }

    private DriveItem readItem(MicrosoftSessions.Session session, DriveItemExpander expander,
            String route, String driveId) throws IOException, InterruptedException {
        DriveItem item = mapper.toDriveItem(session.pager().get(expander.candidates(route), Map.of()),
                driveId);
        return expander.expand(item);
    }

    private static String childrenByPath(String driveId, String folderPath) {
        String encoded = GraphPaths.encodePath(folderPath);
        return encoded.isEmpty() ? GraphPaths.drive(driveId) + "/root/children"
                : GraphPaths.drive(driveId) + "/root:" + encoded + ":/children";
    }

    /** The tighter of the request's inline limit and the server-wide one; 0 = no limit. */
    private long inlineLimit(long requested) {
        if (requested < 0) {
            throw new IllegalArgumentException("max_inline_bytes must not be negative");
        }
        if (requested == 0) {
            return attachmentMaxBytes;
        }
        return attachmentMaxBytes > 0 ? Math.min(requested, attachmentMaxBytes) : requested;
    }

    /**
     * Inlines the item's binary. Fails with FAILED_PRECONDITION when it is
     * above the inline limit, which is the tighter of {@code max} (0 = none)
     * and what one reply can hold: on the item's listed size, then on the
     * download's declared length before a body byte is read, then on the
     * bytes read.
     */
    private DriveItem withContent(MicrosoftSessions.Session session, DriveItem item, long max)
            throws IOException, InterruptedException {
        if (item.getFolder() || item.hasPackage()) {
            throw Status.FAILED_PRECONDITION
                    .withDescription("item " + item.getId() + " is a folder; no binary")
                    .asRuntimeException();
        }
        long room = DriveItemExpander.inlineRoom(
                DownloadItemResponse.newBuilder().setItem(item).build().getSerializedSize(), 1);
        long limit = DriveItemExpander.inlineLimit(max, room);
        String bound = limit < room ? "the " + limit + " byte inline limit"
                : "the " + limit + " bytes one reply can hold";
        if (item.getSize() > limit) {
            throw Status.FAILED_PRECONDITION
                    .withDescription("item " + item.getId() + " is " + item.getSize()
                            + " bytes, above " + bound + "; use DownloadContent")
                    .asRuntimeException();
        }
        DriveItemExpander.Inlined inlined = DriveItemExpander.inline(session.files(),
                item.getDriveId(), item.getId(), limit);
        if (inlined.content() == null) {
            String size = inlined.declaredLength() > limit
                    ? "downloads as " + inlined.declaredLength() + " bytes, above " + bound
                    : "downloaded to more than " + bound;
            throw Status.FAILED_PRECONDITION
                    .withDescription("item " + item.getId() + " " + size + "; use DownloadContent")
                    .asRuntimeException();
        }
        return item.toBuilder().setContent(inlined.content())
                .setContentState(ai.pipestream.microsoft.v1.ContentState.CONTENT_STATE_INLINED)
                .build();
    }

    /**
     * Where a delta stream starts.
     *
     * @param fresh candidate URLs when no link is resumed
     * @param link validated client link, or empty
     */
    private record DeltaStart(List<String> fresh, String link) {
    }

    private static DeltaStart deltaStart(MicrosoftSessions.Session session, String deltaLink,
            List<String> fresh, String routeBase, String... routeSegments) {
        if (deltaLink == null || deltaLink.isBlank()) {
            return new DeltaStart(fresh, "");
        }
        if (deltaLink.trim().equalsIgnoreCase("latest")) {
            return new DeltaStart(List.of(routeBase + "?token=latest"), "");
        }
        GraphLinks.requireDeltaLink(session.graph().baseUrl(), deltaLink, routeSegments);
        return new DeltaStart(fresh, deltaLink);
    }

    /**
     * The composite site id for a {@code hostname:/path} site id when a delta link
     * has to be matched against it (Graph's links name the composite id).
     */
    private static String canonicalSiteId(MicrosoftSessions.Session session, String siteId,
            String deltaLink) throws IOException, InterruptedException {
        if (siteId == null || !siteId.contains(":/") || deltaLink == null || deltaLink.isBlank()
                || deltaLink.trim().equalsIgnoreCase("latest")) {
            return siteId;
        }
        return session.graph().get("/sites/" + GraphPaths.site(siteId) + "?$select=id", Map.of())
                .path("id").asText(siteId);
    }

    private static void requireDelegated(MicrosoftSessions.Session session, String route) {
        if (session.authMode() == AuthMode.AUTH_MODE_APPLICATION) {
            throw Status.FAILED_PRECONDITION
                    .withDescription(route + " needs a delegated (signed-in user) token; this "
                            + "connection holds an application token")
                    .asRuntimeException();
        }
    }

    private static void requireApplication(MicrosoftSessions.Session session, String route) {
        if (session.authMode() == AuthMode.AUTH_MODE_DELEGATED) {
            throw Status.FAILED_PRECONDITION
                    .withDescription(route + " needs an application (client-credentials) token; "
                            + "this connection holds a delegated token")
                    .asRuntimeException();
        }
    }

    private static AuthMode safeMode(MicrosoftSessions.Session session) {
        try {
            return session.authMode();
        } catch (RuntimeException e) {
            return AuthMode.AUTH_MODE_UNSPECIFIED;
        }
    }

    /** Removes {@code secret} from {@code message} (defence in depth: Entra never echoes it). */
    static String scrub(String message, String secret) {
        if (secret == null || secret.isEmpty() || message == null) {
            return message;
        }
        return message.replace(secret, "***");
    }

    private static <T extends Message> T valid(T message) {
        VALIDATOR.requireValid(message);
        return message;
    }

    @FunctionalInterface
    private interface UnaryBody<T> {
        T run() throws Exception;
    }

    @FunctionalInterface
    private interface StreamBody {
        void run() throws Exception;
    }

    private static <T> void unary(StreamObserver<T> observer, UnaryBody<T> body) {
        T response;
        try {
            response = body.run();
        } catch (Throwable t) {
            fail(observer, t);
            return;
        }
        observer.onNext(response);
        observer.onCompleted();
    }

    private static void stream(StreamObserver<?> observer, StreamBody body) {
        try {
            body.run();
        } catch (Throwable t) {
            fail(observer, t);
            return;
        }
        observer.onCompleted();
    }

    private static void fail(StreamObserver<?> observer, Throwable t) {
        observer.onError(GraphErrors.toException(t));
    }

    /**
     * The download loop's cancellation check. Readiness itself is enforced
     * for every stream by {@link FlowControlInterceptor} (each send parks the
     * handler's virtual thread until the transport is ready, so a slow
     * client never makes the server buffer a whole file); this stops the
     * read loop as soon as the client has gone.
     */
    private static final class FlowControl {
        private final io.grpc.Context context = io.grpc.Context.current();

        static FlowControl of(StreamObserver<?> observer) {
            return new FlowControl();
        }

        void awaitReady() {
            if (context.isCancelled()) {
                throw Status.CANCELLED.withDescription("client cancelled the download")
                        .asRuntimeException();
            }
        }
    }
}
