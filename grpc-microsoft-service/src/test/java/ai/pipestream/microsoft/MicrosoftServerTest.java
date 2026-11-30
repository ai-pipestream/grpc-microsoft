package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MicrosoftServerTest {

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
    void bindsAndServesHealth() throws Exception {
        server = MicrosoftServer.startNetty(
                new MicrosoftServiceGrpc.MicrosoftServiceImplBase() {
                }, 0);
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                .usePlaintext()
                .build();
        assertThat(server.getPort()).isPositive();
        assertThat(HealthGrpc.newBlockingStub(channel)
                .check(HealthCheckRequest.getDefaultInstance())
                .getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
    }

    @Test
    void theUploadSpoolLimitIsUnlimitedWhenUnset() {
        assertThat(MicrosoftServer.uploadMaxSpoolBytes(null)).isZero();
        assertThat(MicrosoftServer.uploadMaxSpoolBytes("")).isZero();
        assertThat(MicrosoftServer.uploadMaxSpoolBytes("  ")).isZero();
        assertThat(MicrosoftServer.uploadMaxSpoolBytes("0")).isZero();
    }

    @Test
    void theUploadSpoolLimitIsAWholeNumberOfBytes() {
        assertThat(MicrosoftServer.uploadMaxSpoolBytes("1073741824")).isEqualTo(1L << 30);
        assertThat(MicrosoftServer.uploadMaxSpoolBytes(" 5368709120 ")).isEqualTo(5L << 30);
    }

    @Test
    void anUploadSpoolLimitThatIsNotASizeIsRefusedByName() {
        for (String value : new String[] {"1GB", "ten", "1.5", "0x10", "-1", "99999999999999999999"}) {
            assertThatThrownBy(() -> MicrosoftServer.uploadMaxSpoolBytes(value))
                    .as("MICROSOFT_UPLOAD_MAX_SPOOL_BYTES=%s", value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("MICROSOFT_UPLOAD_MAX_SPOOL_BYTES")
                    .hasMessageContaining(value);
        }
    }
}
