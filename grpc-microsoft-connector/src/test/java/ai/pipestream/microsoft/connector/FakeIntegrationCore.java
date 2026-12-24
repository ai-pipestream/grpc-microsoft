package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.ConnectorDescriptor;
import ai.pipestream.integration.v1.ConnectorRegistration;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.ExtractCompleted;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.GetRunRequest;
import ai.pipestream.integration.v1.GetRunResponse;
import ai.pipestream.integration.v1.ListConnectorsRequest;
import ai.pipestream.integration.v1.ListConnectorsResponse;
import ai.pipestream.integration.v1.ProbeConnectionRequest;
import ai.pipestream.integration.v1.ProbeConnectionResponse;
import ai.pipestream.integration.v1.ProbeResponse;
import ai.pipestream.integration.v1.ReadContentRequest;
import ai.pipestream.integration.v1.ReadContentResponse;
import ai.pipestream.integration.v1.Run;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.StartExtractResponse;
import ai.pipestream.integration.v1.WatchRunRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import ai.pipestream.microsoft.v1.Deleted;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.FileFacet;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import microsoft.graph.connectors.contracts.grpc.AuthenticationData;
import microsoft.graph.connectors.contracts.grpc.BasicCredential;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * The connector platform's core as the adapter sees it: the catalog lists
 * connectors, a connection probes, and an Extract run streams {@link #changes}
 * and a marker with each of {@link #cursors}. Listens on a loopback port, because the
 * adapter dials a {@code host:port}.
 */
final class FakeIntegrationCore {

    /** The connection every change belongs to. */
    static final String CONNECTION = "sharepoint-main";
    /** The secret an adapter with {@link #settings()} takes. */
    static final String SECRET = "agent-secret";
    /** The credentials the agent sends such an adapter. */
    static final AuthenticationData CREDENTIALS = basic(SECRET);

    /** The permission records every run streams before {@link #changes}. */
    final List<Change> permissions = new ArrayList<>(SitePermissions.readable());
    /** Changes every Extract run streams, in order. */
    final List<Change> changes = new ArrayList<>();
    /** The cursors on the scope markers of every run that completes. */
    final List<ScopeCursor> cursors = new ArrayList<>(List.of(cursor("cursor-1")));
    /** The transport of the tests' servers and channels: no TLS and no caller check. */
    static final GrpcTransport PLAINTEXT = GrpcTransport.from(Map.of(GrpcTransport.ENV_SECURITY, "plaintext"));

    /** State every run ends in. */
    RunState endState = RunState.RUN_STATE_COMPLETED;
    /** How many entities every run could not read. */
    int errors;
    /** Why a run that did not complete failed. */
    String runError = "";
    /** Whether a run sends its terminal frame. */
    boolean completes = true;
    /** Refuses StartExtract when set. */
    Status startError;
    /** Bytes ReadContent returns, by native id; an id without bytes answers NOT_FOUND. */
    final Map<String, ByteString> contents = new ConcurrentHashMap<>();
    /** Connector ids the catalog lists. */
    final List<String> connectors = new ArrayList<>(List.of(ConnectionManagementServiceImpl.MICROSOFT));
    /** What ProbeConnection answers. */
    ProbeResponse probe = ProbeResponse.newBuilder().setOk(true).setIdentity("bot@contoso.com").build();

    final List<ListConnectorsRequest> listRequests = new CopyOnWriteArrayList<>();
    final List<StartExtractRequest> startRequests = new CopyOnWriteArrayList<>();
    final List<ProbeConnectionRequest> probeRequests = new CopyOnWriteArrayList<>();
    final List<ReadContentRequest> readRequests = new CopyOnWriteArrayList<>();

    private final Server server;

    /**
     * Starts the core on a free port.
     *
     * @throws IOException when the port cannot be bound
     */
    FakeIntegrationCore() throws IOException {
        this(PLAINTEXT);
    }

    /**
     * Starts the core on a free port of a transport.
     *
     * @throws IOException when the port cannot be bound
     */
    FakeIntegrationCore(GrpcTransport transport) throws IOException {
        server = transport.server(0)
                .addService(new Entities())
                .addService(new Catalog())
                .build()
                .start();
    }

    /** The core's {@code host:port}. */
    String target() {
        return "127.0.0.1:" + server.getPort();
    }

    /** The settings of an adapter that calls this core, for {@link #CONNECTION} and {@link #SECRET}. */
    AdapterSettings settings() {
        return AdapterSettings.from(Map.of(AdapterSettings.ENV_TARGET, target(),
                AdapterSettings.ENV_CONNECTION_IDS, CONNECTION, AdapterSettings.ENV_AGENT_SECRETS, SECRET));
    }

    /** Credentials as the agent sends them for Basic authentication. */
    static AuthenticationData basic(String secret) {
        return AuthenticationData.newBuilder().setAuthType(AuthenticationData.AuthenticationType.Basic)
                .setDatasourceUrl("https://contoso.sharepoint.com")
                .setBasicCredential(BasicCredential.newBuilder().setUsername("copilot").setSecret(secret)).build();
    }

    /** Every request the core has had. */
    int calls() {
        return listRequests.size() + probeRequests.size() + startRequests.size() + readRequests.size();
    }

    /**
     * Custom configuration JSON for {@link #CONNECTION}.
     *
     * @param includeContent whether the crawl reads file bytes
     * @return the JSON
     */
    static String config(boolean includeContent) {
        return "{\"connectionId\":\"" + CONNECTION
                + "\",\"includeContent\":" + includeContent + "}";
    }

    /**
     * Stops the core.
     *
     * @throws InterruptedException when interrupted while it stops
     */
    void close() throws InterruptedException {
        server.shutdownNow();
        server.awaitTermination(5, TimeUnit.SECONDS);
    }

    static ScopeCursor cursor(String cursor) {
        return ScopeCursor.newBuilder()
                .setScope(EntityRef.newBuilder().setConnectorId("microsoft").setConnectionId(CONNECTION)
                        .setKind("drive").setNativeId("drive-1"))
                .setCursor(cursor)
                .build();
    }

    /** A text file of 12 bytes. */
    static Change upsertFile(String id, String name) {
        return upsert(DriveItem.newBuilder()
                .setId(id)
                .setName(name)
                .setDriveId("drive-1")
                .setWebUrl("https://contoso.sharepoint.com/" + name)
                .setFile(FileFacet.newBuilder().setMimeType("text/plain"))
                .setSize(12)
                .setCreatedAt(Timestamp.newBuilder().setSeconds(1_700_000_000))
                .setLastModifiedAt(Timestamp.newBuilder().setSeconds(1_700_000_100))
                .build());
    }

    /** An upsert of {@code item} in the library of {@link SitePermissions}, as the core streams a connector's change. */
    static Change upsert(DriveItem item) {
        return Change.newBuilder()
                .setChangeId("c-" + item.getId())
                .setOperation(ChangeOperation.CHANGE_OPERATION_UPSERT)
                .setEntity(Entity.newBuilder()
                        .setRef(driveItem(item.getDriveId().isEmpty() ? item.getId()
                                : item.getDriveId() + "/" + item.getId()))
                        .setRevisionId("r-" + item.getId())
                        .setAccess(SitePermissions.ofLibrary())
                        .setPayload(Any.pack(item)))
                .build();
    }

    /** A delete of a drive item, as the Microsoft connector emits it for a delta tombstone. */
    static Change deleted(String id, String driveId) {
        return Change.newBuilder()
                .setChangeId("d-" + id)
                .setOperation(ChangeOperation.CHANGE_OPERATION_DELETE)
                .setEntity(Entity.newBuilder()
                        .setRef(driveItem(driveId + "/" + id))
                        .setRevisionId("r-d-" + id)
                        .setPayload(Any.pack(DriveItem.newBuilder().setId(id).setDriveId(driveId)
                                .setDeleted(Deleted.newBuilder().setState("deleted")).build())))
                .build();
    }

    static EntityRef driveItem(String nativeId) {
        return EntityRef.newBuilder()
                .setConnectorId("microsoft")
                .setConnectionId(CONNECTION)
                .setKind(CrawlItemMapper.DRIVE_ITEM)
                .setNativeId(nativeId)
                .build();
    }

    private final class Entities extends EntityServiceGrpc.EntityServiceImplBase {

        @Override
        public void startExtract(StartExtractRequest request, StreamObserver<StartExtractResponse> observer) {
            startRequests.add(request);
            if (startError != null) {
                observer.onError(startError.asRuntimeException());
                return;
            }
            observer.onNext(StartExtractResponse.newBuilder()
                    .setRun(Run.newBuilder().setRunId("run-" + startRequests.size())
                            .setConnectionId(request.getConnectionId()).setState(RunState.RUN_STATE_RUNNING))
                    .build());
            observer.onCompleted();
        }

        @Override
        public void watchRun(WatchRunRequest request, StreamObserver<WatchRunResponse> observer) {
            long sequence = 0;
            List<Change> streamed = new ArrayList<>(permissions);
            streamed.addAll(changes);
            for (Change change : streamed) {
                observer.onNext(WatchRunResponse.newBuilder().setSequence(++sequence)
                        .setConnector(ExtractEvent.newBuilder().setChange(change)).build());
            }
            for (ScopeCursor cursor : endState == RunState.RUN_STATE_COMPLETED ? cursors : List.<ScopeCursor>of()) {
                observer.onNext(WatchRunResponse.newBuilder().setSequence(++sequence)
                        .setConnector(ExtractEvent.newBuilder().setScopeCompleted(ScopeCompleted.newBuilder()
                                .setScope(cursor.getScope()).setCursor(cursor.getCursor()))).build());
            }
            if (completes) {
                observer.onNext(WatchRunResponse.newBuilder().setSequence(++sequence)
                        .setCompleted(ExtractCompleted.newBuilder().setRunId(request.getRunId())
                                .setErrors(errors)
                                .setState(endState))
                        .build());
            }
            observer.onCompleted();
        }

        @Override
        public void getRun(GetRunRequest request, StreamObserver<GetRunResponse> observer) {
            observer.onNext(GetRunResponse.newBuilder().setRun(Run.newBuilder().setRunId(request.getRunId())
                    .setState(endState).setError(com.google.rpc.Status.newBuilder().setMessage(runError))).build());
            observer.onCompleted();
        }

        @Override
        public void readContent(ReadContentRequest request, StreamObserver<ReadContentResponse> observer) {
            readRequests.add(request);
            ByteString bytes = contents.get(request.getRevision().getRef().getNativeId());
            if (bytes == null) {
                observer.onError(Status.NOT_FOUND.withDescription("no content").asRuntimeException());
                return;
            }
            int half = bytes.size() / 2;
            observer.onNext(ReadContentResponse.newBuilder().setChunk(bytes.substring(0, half)).build());
            observer.onNext(ReadContentResponse.newBuilder().setChunk(bytes.substring(half)).build());
            observer.onCompleted();
        }

        @Override
        public void probeConnection(ProbeConnectionRequest request,
                StreamObserver<ProbeConnectionResponse> observer) {
            probeRequests.add(request);
            observer.onNext(ProbeConnectionResponse.newBuilder().setResult(probe).build());
            observer.onCompleted();
        }
    }

    private final class Catalog extends CatalogServiceGrpc.CatalogServiceImplBase {

        @Override
        public void listConnectors(ListConnectorsRequest request, StreamObserver<ListConnectorsResponse> observer) {
            listRequests.add(request);
            ListConnectorsResponse.Builder response = ListConnectorsResponse.newBuilder();
            connectors.forEach(id -> response.addConnectors(ConnectorRegistration.newBuilder()
                    .setConnector(ConnectorDescriptor.newBuilder().setConnectorId(id))));
            observer.onNext(response.build());
            observer.onCompleted();
        }
    }
}
