package ai.pipestream.microsoft;

import ai.pipestream.integration.host.HostSettings;
import ai.pipestream.integration.host.IntegrationHost;
import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Connection;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.CreateConnectionRequest;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.GetRunRequest;
import ai.pipestream.integration.v1.LedgerServiceGrpc;
import ai.pipestream.integration.v1.ListAssetsRequest;
import ai.pipestream.integration.v1.ListAssetsResponse;
import ai.pipestream.integration.v1.RegisterConnectorRequest;
import ai.pipestream.integration.v1.Run;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.WatchRunRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import ai.pipestream.server.GrpcTransport;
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
        return start(connector, connection, GrpcTransport.from(Map.of()));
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
