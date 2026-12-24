package ai.pipestream.microsoft;

import ai.pipestream.integration.host.HostSettings;
import ai.pipestream.integration.host.IntegrationHost;
import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Connection;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.CreateConnectionRequest;
import ai.pipestream.integration.v1.RegisterConnectorRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.InstantSource;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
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

    private static final HttpHeaders NO_HEADERS = HttpHeaders.of(Map.of(), (name, value) -> true);
    private static final byte[] TOKEN = "{\"access_token\":\"tok\",\"expires_in\":3600}"
            .getBytes(StandardCharsets.UTF_8);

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
        return start(connector, connection, Map.of(GrpcTransport.ENV_SECURITY, "plaintext"));
    }

    /**
     * Starts the connector and a core of a given transport and saves the connection.
     *
     * @param connector the connector; closed with this
     * @param connection the settings and secrets of the connection
     * @param transport the environment variables of the core's transport, whose limit the connector is told
     */
    static CorePasses start(MicrosoftConnectorGrpcService connector, ConnectionContext connection,
            Map<String, String> transport) throws Exception {
        GrpcTransport channels = GrpcTransport.from(transport);
        ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
        Server server = channels.server(0).executor(calls).addService(connector).build().start();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        Map<String, String> env = new HashMap<>(transport);
        env.put(HostSettings.ENV_GRPC_PORT, "0");
        env.put(HostSettings.ENV_SECRET_KEY, Base64.getEncoder().encodeToString(key));
        IntegrationHost core = IntegrationHost.start(HostSettings.from(env));
        ManagedChannel channel = channels.channel("localhost:" + core.port()).build();
        CatalogServiceGrpc.CatalogServiceBlockingStub catalog = CatalogServiceGrpc.newBlockingStub(channel);
        catalog.registerConnector(RegisterConnectorRequest.newBuilder()
                .setEndpoint("localhost:" + server.getPort()).build());
        catalog.createConnection(CreateConnectionRequest.newBuilder().setConnection(Connection.newBuilder()
                .setConnectionId(CONNECTION).setConnectorId("microsoft").setDisplayName("Test tenant")
                .setSettings(connection.getSettings()).setSecrets(connection.getSecrets())).build());
        return new CorePasses(calls, connector, server, core, channel);
    }

    /**
     * Starts the connector and the core over recorded answers, and saves a
     * connection of the recorded site that signs in with a certificate.
     *
     * @param graph what Graph and SharePoint answer
     */
    static CorePasses over(RecordedGraph graph) throws Exception {
        String certificate;
        try (InputStream in = CorePasses.class.getResourceAsStream("/certs/test-only-pkcs8.pem")) {
            certificate = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
        return start(new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS, TestTransport.PLAINTEXT,
                        new CountingHttpClient(MicrosoftSessions.newHttpClient()) {
                            @Override
                            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                                    throws IOException {
                                return request.uri().getPath().endsWith("/oauth2/v2.0/token")
                                        ? Recordings.respond(request, 200, NO_HEADERS, TOKEN, handler)
                                        : graph.send(request, handler);
                            }
                        }, InstantSource.system()),
                ConnectionContext.newBuilder().setSettings(Any.pack(ConnectorSettings.newBuilder()
                                .setTenantId("tenant-1").setClientId("client-1").addSiteIds(graph.siteId()).build()))
                        .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientCertificatePem(certificate)
                                .build())).build());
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
