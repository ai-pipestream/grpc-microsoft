package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.server.GrpcTransport;
import ai.pipestream.server.TestAuthority;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import microsoft.graph.connectors.contracts.grpc.ConnectionManagementServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorInfoServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetBasicConnectorInfoRequest;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorServerTest {

    /** More than gRPC accepts when no limit is set. */
    private static final int FIVE_MIB = 5 * 1024 * 1024;
    /** Settings whose core is not called. */
    private static final AdapterSettings SETTINGS = AdapterSettings.from(Map.of(
            AdapterSettings.ENV_CONNECTION_IDS, "sharepoint-main", AdapterSettings.ENV_AGENT_SECRETS, "agent-secret"));

    private Server server;
    private ManagedChannel channel;

    @AfterEach
    void stop() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdownNow();
        }
    }

    @Test
    void bindsAndServesInfoAndHealth() throws Exception {
        server = ConnectorServer.start(FakeIntegrationCore.PLAINTEXT, SETTINGS, ConnectorServer.DEFAULT_GRPC_HOST, 0);
        channel = FakeIntegrationCore.PLAINTEXT.channel("127.0.0.1:" + server.getPort()).build();

        assertThat(HealthGrpc.newBlockingStub(channel)
                .check(HealthCheckRequest.getDefaultInstance())
                .getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
        assertThat(ConnectorInfoServiceGrpc.newBlockingStub(channel)
                .getBasicConnectorInfo(GetBasicConnectorInfoRequest.getDefaultInstance())
                .getConnectorId()).isEqualTo(ConnectorId.VALUE);
    }

    @Test
    void aCrawlPassesMessagesOverGrpcsDefaultLimitEachWay() throws Exception {
        FakeIntegrationCore core = new FakeIntegrationCore();
        try {
            Change change = FakeIntegrationCore.upsertFile("file-1", "notes.txt");
            core.changes.add(change.toBuilder().setEntity(change.getEntity().toBuilder()
                    .setFingerprint("x".repeat(FIVE_MIB))).build());
            core.changes.add(FakeIntegrationCore.upsertFile("file-2", "notes.txt"));
            server = ConnectorServer.start(FakeIntegrationCore.PLAINTEXT, core.settings(),
                    ConnectorServer.DEFAULT_GRPC_HOST, 0);
            channel = FakeIntegrationCore.PLAINTEXT.channel("127.0.0.1:" + server.getPort()).build();
            String marker = "m".repeat(FIVE_MIB);

            Iterator<CrawlStreamBit> bits = ConnectorCrawlerServiceGrpc.newBlockingStub(channel)
                    .getCrawlStream(GetCrawlStreamRequest.newBuilder()
                            .setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                            .setCustomConfiguration(CustomConfiguration.newBuilder()
                                    .setConfiguration(FakeIntegrationCore.config(false)))
                            .setCrawlProgressMarker(CrawlCheckpoint.newBuilder().setCustomMarkerData(marker))
                            .build());

            CrawlStreamBit item = bits.next();
            assertThat(item.getCrawlItem().getItemId()).isEqualTo("drive-1/file-1");
            assertThat(item.getCrawlProgressMarker().getCustomMarkerData()).isEqualTo(marker);
            assertThat(bits.next().getCrawlItem().getItemId()).isEqualTo("drive-1/file-2");
            assertThat(bits.next().getStatus().getResult()).isEqualTo(OperationResult.Success);
        } finally {
            core.close();
        }
    }

    @Test
    void itListensForTheAgentWithoutTlsOnTheLoopbackAddressAloneAndCallsTheCoreOverTlsWithItsToken(
            @TempDir Path directory) throws Exception {
        TestAuthority authority = TestAuthority.in(directory);
        TestAuthority.Identity identity = authority.issue("core");
        GrpcTransport coreSide = GrpcTransport.from(Map.of(
                GrpcTransport.ENV_TLS_CERT_FILE, identity.certificate().toString(),
                GrpcTransport.ENV_TLS_KEY_FILE, identity.key().toString(),
                GrpcTransport.ENV_AUTH_TOKENS, "adapter-token"));
        FakeIntegrationCore core = new FakeIntegrationCore(coreSide);
        try {
            server = ConnectorServer.start(GrpcTransport.from(Map.of(
                    GrpcTransport.ENV_TLS_TRUST_FILE, authority.certificate().toString(),
                    GrpcTransport.ENV_CALL_TOKEN, "adapter-token")), core.settings(),
                    ConnectorServer.DEFAULT_GRPC_HOST, 0);
            channel = FakeIntegrationCore.PLAINTEXT.channel("127.0.0.1:" + server.getPort()).build();

            ValidateAuthenticationResponse answer = ConnectionManagementServiceGrpc.newBlockingStub(channel)
                    .validateAuthentication(ValidateAuthenticationRequest.newBuilder()
                            .setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                            .build());

            assertThat(answer.getStatus().getResult()).isEqualTo(OperationResult.Success);
            assertThat(server.getListenSockets()).singleElement().isInstanceOfSatisfying(InetSocketAddress.class,
                    address -> assertThat(address.getAddress().isLoopbackAddress()).isTrue());
        } finally {
            core.close();
        }
    }

    @Test
    void aHostThatDoesNotResolveIsRefusedByName() {
        assertThatThrownBy(() -> ConnectorServer.start(FakeIntegrationCore.PLAINTEXT, SETTINGS,
                        "no-such-host.invalid", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CONNECTOR_GRPC_HOST").hasMessageContaining("no-such-host.invalid");
    }

    @Test
    void thePortIsTheDefaultOnlyWhenUnsetOrBlank() {
        assertThat(ConnectorServer.port(null)).isEqualTo(ConnectorServer.DEFAULT_GRPC_PORT);
        assertThat(ConnectorServer.port("  ")).isEqualTo(ConnectorServer.DEFAULT_GRPC_PORT);
        assertThat(ConnectorServer.port(" 7001 ")).isEqualTo(7001);
    }

    @Test
    void aPortThatIsNotANumberIsRefusedByName() {
        assertThatThrownBy(() -> ConnectorServer.port("70o1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CONNECTOR_GRPC_PORT")
                .hasMessageContaining("70o1");
    }
}
