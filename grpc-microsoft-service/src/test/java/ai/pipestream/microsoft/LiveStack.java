package ai.pipestream.microsoft;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Connection;
import ai.pipestream.integration.v1.CreateConnectionRequest;
import ai.pipestream.integration.v1.RegisterConnectorRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import io.grpc.ManagedChannel;
import java.nio.file.Path;
import java.util.Map;

/**
 * The deployed images {@code scripts/live-stack.sh} started, as a test talks
 * to them: the core under TLS with the operator's token, this connector
 * registered with it, and one new connection of the test site.
 */
final class LiveStack implements AutoCloseable {

    /** The directory of the stack: its certificates and its bundles. */
    private static final String ENV_STACK_DIR = "STACK_DIR";
    /** The token the core takes from the tests. */
    private static final String ENV_OPERATOR_TOKEN = "OPERATOR_TOKEN";
    /** The port the core is published at. */
    private static final String ENV_CORE_PORT = "CORE_PORT";

    private final Path directory;
    private final boolean security;
    private final GrpcTransport transport;
    private final String target;
    private final ManagedChannel channel;
    private final CoreClient core;

    private LiveStack(Path directory, boolean security, GrpcTransport transport, String target,
            ManagedChannel channel, CoreClient core) {
        this.directory = directory;
        this.security = security;
        this.transport = transport;
        this.target = target;
        this.channel = channel;
        this.core = core;
    }

    /**
     * Registers the connector and saves a connection of the test site; skips
     * the test without {@code STACK_DIR} or {@code MICROSOFT_SITE_ID}.
     *
     * @param connection the id of the new connection
     */
    static LiveStack connect(String connection) {
        Map<String, String> env = System.getenv();
        String directory = env.getOrDefault(ENV_STACK_DIR, "");
        assumeTrue(!directory.isBlank(), "no " + ENV_STACK_DIR + "; skipping");
        assumeTrue(!env.getOrDefault(MicrosoftConnectorConfig.ENV_SITE_ID, "").isBlank(),
                "no MICROSOFT_SITE_ID; skipping");
        String certificate = env.getOrDefault(MicrosoftConnectorConfig.ENV_CLIENT_CERT_PEM, "");
        GrpcTransport transport = GrpcTransport.from(Map.of(
                GrpcTransport.ENV_TLS_TRUST_FILE, Path.of(directory, "tls", "ca.pem").toString(),
                GrpcTransport.ENV_CALL_TOKEN, env.getOrDefault(ENV_OPERATOR_TOKEN, "")));
        String target = "localhost:" + env.getOrDefault(ENV_CORE_PORT, "9098");
        ManagedChannel channel = transport.channel(target).build();
        LiveStack stack = new LiveStack(Path.of(directory), !certificate.isBlank(), transport, target, channel,
                new CoreClient(channel, connection));
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        ConnectorSettings settings = ConnectorSettings.newBuilder().setTenantId(config.tenantId())
                .setClientId(config.clientId()).addSiteIds(config.siteId()).setGraphBaseUrl(config.graphBaseUrl())
                .setAuthority(env.getOrDefault(MicrosoftConnectorConfig.ENV_AUTHORITY, "")).build();
        ConnectorSecrets secrets = stack.security
                ? ConnectorSecrets.newBuilder().setClientCertificatePem(certificate).build()
                : ConnectorSecrets.newBuilder().setClientSecret(config.clientSecret()).build();
        stack.catalog().registerConnector(RegisterConnectorRequest.newBuilder().setEndpoint("connector:9096").build());
        stack.catalog().createConnection(CreateConnectionRequest.newBuilder().setConnection(Connection.newBuilder()
                .setConnectionId(connection).setConnectorId("microsoft").setDisplayName("Test site")
                .setSettings(Any.pack(settings)).setSecrets(Any.pack(secrets))).build());
        return stack;
    }

    /** The core, for the connection. */
    CoreClient core() {
        return core;
    }

    /** The core's catalog. */
    CatalogServiceGrpc.CatalogServiceBlockingStub catalog() {
        return CatalogServiceGrpc.newBlockingStub(channel);
    }

    /** Whether the connection has a certificate, so that a pass can read who may read. */
    boolean security() {
        return security;
    }

    /** The transport of the operator. */
    GrpcTransport transport() {
        return transport;
    }

    /** The core's {@code host:port}. */
    String target() {
        return target;
    }

    /** The directory of the OKF bundle of a connection. */
    Path bundle(String connection) {
        return directory.resolve("bundles").resolve("microsoft").resolve(connection);
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
