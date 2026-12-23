package ai.pipestream.microsoft;

import ai.pipestream.integration.host.HostSettings;
import ai.pipestream.integration.host.IntegrationHost;
import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Connection;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.CreateConnectionRequest;
import ai.pipestream.integration.v1.RegisterConnectorRequest;
import ai.pipestream.server.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Extract passes of this connector run by the core: the connector on one
 * port, the core process with its catalog, ledger and runs in memory on
 * another, and one saved connection.
 */
final class CorePasses extends CoreClient implements AutoCloseable {

    /** The id of the saved connection. */
    static final String CONNECTION = "conn-1";

    private final ExecutorService calls;
    private final MicrosoftConnectorGrpcService connector;
    private final Server server;
    private final IntegrationHost core;
    private final ManagedChannel channel;

    private CorePasses(ExecutorService calls, MicrosoftConnectorGrpcService connector, Server server,
            IntegrationHost core, ManagedChannel channel) {
        super(channel, CONNECTION);
        this.calls = calls;
        this.connector = connector;
        this.server = server;
        this.core = core;
        this.channel = channel;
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
        ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
        Server server = transport.server(0).executor(calls).addService(connector).build().start();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        IntegrationHost core = IntegrationHost.start(new HostSettings(0, "",
                HostSettings.DEFAULT_LEDGER_BATCH_SIZE, "", "", "",
                Base64.getEncoder().encodeToString(key), transport));
        ManagedChannel channel = transport.channel("localhost:" + core.port()).build();
        CatalogServiceGrpc.CatalogServiceBlockingStub catalog = CatalogServiceGrpc.newBlockingStub(channel);
        catalog.registerConnector(RegisterConnectorRequest.newBuilder()
                .setEndpoint("localhost:" + server.getPort()).build());
        catalog.createConnection(CreateConnectionRequest.newBuilder().setConnection(Connection.newBuilder()
                .setConnectionId(CONNECTION).setConnectorId("microsoft").setDisplayName("Test tenant")
                .setSettings(connection.getSettings()).setSecrets(connection.getSecrets())).build());
        return new CorePasses(calls, connector, server, core, channel);
    }

    /** The core's {@code host:port}. */
    String target() {
        return "localhost:" + core.port();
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
