package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ListConnectorsRequest;
import ai.pipestream.server.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import java.util.Iterator;
import java.util.Map;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorInfoServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetBasicConnectorInfoRequest;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorServerTest {

    private static final GrpcTransport TRANSPORT = GrpcTransport.from(Map.of());
    /** More than gRPC accepts when no limit is set. */
    private static final int FIVE_MIB = 5 * 1024 * 1024;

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
        server = ConnectorServer.start(TRANSPORT, 0);
        channel = TRANSPORT.channel("127.0.0.1:" + server.getPort()).build();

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
            server = ConnectorServer.start(TRANSPORT, 0);
            channel = TRANSPORT.channel("127.0.0.1:" + server.getPort()).build();
            String marker = "m".repeat(FIVE_MIB);

            Iterator<CrawlStreamBit> bits = ConnectorCrawlerServiceGrpc.newBlockingStub(channel)
                    .getCrawlStream(GetCrawlStreamRequest.newBuilder()
                            .setCustomConfiguration(CustomConfiguration.newBuilder()
                                    .setConfiguration(core.config(false)))
                            .setCrawlProgressMarker(CrawlCheckpoint.newBuilder().setCustomMarkerData(marker))
                            .build());

            CrawlStreamBit item = bits.next();
            assertThat(item.getCrawlItem().getItemId()).isEqualTo("drive-1/file-1");
            assertThat(item.getCrawlProgressMarker().getCustomMarkerData()).isEqualTo(marker);
            assertThat(bits.next().getStatus().getResult()).isEqualTo(OperationResult.Success);
        } finally {
            core.close();
        }
    }

    @Test
    void aConnectionWithoutPlaintextNeedsACoreThatServesTls() throws Exception {
        FakeIntegrationCore core = new FakeIntegrationCore();
        channel = IntegrationClients.channel(TRANSPORT, ConnectorCustomConfig.parse(
                core.config(false).replace("\"plaintext\":true", "\"plaintext\":false"), ""));
        try {
            assertThatThrownBy(() -> IntegrationClients.catalog(channel)
                    .listConnectors(ListConnectorsRequest.getDefaultInstance()))
                    .satisfies(failure -> assertThat(Status.fromThrowable(failure).getCode())
                            .isEqualTo(Status.Code.UNAVAILABLE));
        } finally {
            core.close();
        }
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
