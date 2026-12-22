package ai.pipestream.microsoft;

import ai.pipestream.integration.host.HostSettings;
import ai.pipestream.integration.host.IntegrationHost;
import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Connection;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.CreateConnectionRequest;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.FetchEntityRequest;
import ai.pipestream.integration.v1.GetCheckpointRequest;
import ai.pipestream.integration.v1.GetRunRequest;
import ai.pipestream.integration.v1.InvokeEntityActionRequest;
import ai.pipestream.integration.v1.LedgerServiceGrpc;
import ai.pipestream.integration.v1.ListAssetsRequest;
import ai.pipestream.integration.v1.ListAssetsResponse;
import ai.pipestream.integration.v1.RegisterConnectorRequest;
import ai.pipestream.integration.v1.Run;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.WatchRunRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Extract passes of this connector run by the core: the connector on one
 * port, the core process with its catalog, ledger and runs in memory on
 * another, and one saved connection.
 */
final class CorePasses implements AutoCloseable {

    /** A finished run and the entities it reported errors for. */
    record Finished(Run run, List<EntityError> errors) {
    }

    private static final String CONNECTION = "conn-1";

    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
    private final MicrosoftConnectorGrpcService connector;
    private final Server server;
    private final IntegrationHost core;
    private final ManagedChannel channel;

    private CorePasses(MicrosoftConnectorGrpcService connector, ConnectionContext connection,
            GrpcTransport transport) throws Exception {
        this.connector = connector;
        this.server = transport.server(0).executor(calls).addService(connector).build().start();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        this.core = IntegrationHost.start(new HostSettings(0, "", "", "", "", Base64.getEncoder().encodeToString(key),
                transport));
        this.channel = transport.channel("localhost:" + core.port()).build();
        CatalogServiceGrpc.CatalogServiceBlockingStub catalog = CatalogServiceGrpc.newBlockingStub(channel);
        catalog.registerConnector(RegisterConnectorRequest.newBuilder()
                .setEndpoint("localhost:" + server.getPort()).build());
        catalog.createConnection(CreateConnectionRequest.newBuilder().setConnection(Connection.newBuilder()
                .setConnectionId(CONNECTION).setConnectorId("microsoft").setDisplayName("Test tenant")
                .setSettings(connection.getSettings()).setSecrets(connection.getSecrets())).build());
    }

    /**
     * Starts the connector and the core and saves the connection.
     *
     * @param connector the connector; closed with this
     * @param connection the settings and secrets of the connection
     */
    static CorePasses start(MicrosoftConnectorGrpcService connector, ConnectionContext connection) throws Exception {
        return start(connector, connection, TestTransport.PLAINTEXT);
    }

    /**
     * Starts the connector and a core of a given transport and saves the connection.
     *
     * @param connector the connector; closed with this
     * @param connection the settings and secrets of the connection
     * @param transport the core's transport, whose limit the connector is told
     */
    static CorePasses start(MicrosoftConnectorGrpcService connector, ConnectionContext connection,
            GrpcTransport transport) throws Exception {
        return new CorePasses(connector, connection, transport);
    }

    /** Runs one Extract to its end; {@code request} needs no connection. */
    Finished extract(StartExtractRequest request) {
        EntityServiceGrpc.EntityServiceBlockingStub entities = EntityServiceGrpc.newBlockingStub(channel);
        String id = entities.startExtract(request.toBuilder().setConnectionId(CONNECTION).build()).getRun().getRunId();
        List<EntityError> errors = new ArrayList<>();
        entities.watchRun(WatchRunRequest.newBuilder().setRunId(id).build()).forEachRemaining(frame -> {
            if (frame.getEventCase() == WatchRunResponse.EventCase.CONNECTOR && frame.getConnector().hasEntityError()) {
                errors.add(frame.getConnector().getEntityError());
            }
        });
        return new Finished(entities.getRun(GetRunRequest.newBuilder().setRunId(id).build()).getRun(), errors);
    }

    /**
     * Runs a custom action that names no entity.
     *
     * @param action its id
     * @param request its request
     * @return the receipt of each entity it wrote
     */
    List<WriteReceipt> invoke(String action, Message request) {
        List<WriteReceipt> receipts = new ArrayList<>();
        EntityServiceGrpc.newBlockingStub(channel).invokeEntityAction(InvokeEntityActionRequest.newBuilder()
                .setConnectionId(CONNECTION).setCustomActionId(action).setRequest(Any.pack(request)).build())
                .forEachRemaining(frame -> {
                    if (frame.hasReceipt()) {
                        receipts.add(frame.getReceipt());
                    }
                });
        return receipts;
    }

    /** One entity as the connector reads it now. */
    Entity fetch(EntityRef ref) {
        return EntityServiceGrpc.newBlockingStub(channel).fetchEntity(FetchEntityRequest.newBuilder().setRef(ref)
                .build()).next().getFrame().getEntity();
    }

    /** The cursors of the connection's checkpoint. */
    List<ScopeCursor> cursors() {
        return LedgerServiceGrpc.newBlockingStub(channel).getCheckpoint(GetCheckpointRequest.newBuilder()
                .setConnectionId(CONNECTION).build()).getCheckpoint().getCursorsList();
    }

    /** The rows of the ledger, by kind and native id. */
    Map<String, Asset> assets() {
        LedgerServiceGrpc.LedgerServiceBlockingStub ledger = LedgerServiceGrpc.newBlockingStub(channel);
        Map<String, Asset> assets = new LinkedHashMap<>();
        ListAssetsRequest.Builder request = ListAssetsRequest.newBuilder().setConnectionId(CONNECTION);
        ListAssetsResponse page;
        do {
            page = ledger.listAssets(request.build());
            page.getAssetsList().forEach(asset -> assets.put(asset.getRef().getKind() + ":"
                    + asset.getRef().getNativeId(), asset));
            request.setPageToken(page.getNextPageToken());
        } while (!page.getNextPageToken().isEmpty());
        return assets;
    }

    @Override
    public void close() {
        channel.shutdownNow();
        core.close();
        server.shutdownNow();
        connector.close();
        calls.shutdownNow();
    }
}
