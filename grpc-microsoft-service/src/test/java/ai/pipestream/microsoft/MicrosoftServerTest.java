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
    void theUploadLimitIsAWholeNumberAndRefusedByNameOtherwise() {
        assertThat(MicrosoftServer.maxConcurrentUploads(null)).isEqualTo(16);
        assertThat(MicrosoftServer.maxConcurrentUploads(" ")).isEqualTo(16);
        assertThat(MicrosoftServer.maxConcurrentUploads("0")).isZero();
        assertThat(MicrosoftServer.maxConcurrentUploads(" 64 ")).isEqualTo(64);
        for (String value : new String[] {"many", "1.5", "-1", "99999999999"}) {
            assertThatThrownBy(() -> MicrosoftServer.maxConcurrentUploads(value))
                    .as("MICROSOFT_MAX_CONCURRENT_UPLOADS=%s", value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("MICROSOFT_MAX_CONCURRENT_UPLOADS");
        }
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

    @Test
    void aNumericSettingThatIsNotANumberIsRefusedByName() {
        assertThatThrownBy(() -> MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, "90o6", 9096))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MICROSOFT_GRPC_PORT")
                .hasMessageContaining("90o6");
        assertThatThrownBy(() -> MicrosoftServer.intSetting(
                MicrosoftServer.ENV_DOWNLOAD_MAX_CHUNK_BYTES, "4294967296", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MICROSOFT_DOWNLOAD_MAX_CHUNK_BYTES")
                .hasMessageContaining("4294967296");
        assertThatThrownBy(() -> MicrosoftServer.longSetting(
                MicrosoftServer.ENV_ATTACHMENT_MAX_BYTES, "25MiB", 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MICROSOFT_ATTACHMENT_MAX_BYTES")
                .hasMessageContaining("25MiB");
    }

    @Test
    void aNumericSettingIsReadTrimmedAndFallsBackOnlyWhenUnsetOrBlank() {
        assertThat(MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, null, 9096)).isEqualTo(9096);
        assertThat(MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, "  ", 9096)).isEqualTo(9096);
        assertThat(MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, " 7002 ", 9096)).isEqualTo(7002);
        assertThat(MicrosoftServer.longSetting(MicrosoftServer.ENV_ATTACHMENT_MAX_BYTES, null, 0L)).isZero();
        assertThat(MicrosoftServer.longSetting(MicrosoftServer.ENV_ATTACHMENT_MAX_BYTES, " 8589934592 ", 0L))
                .isEqualTo(8L << 30);
    }
}
