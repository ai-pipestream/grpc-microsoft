package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DownloadContentRequest;
import ai.pipestream.microsoft.v1.DownloadContentResponse;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.server.GrpcTransport;
import ai.pipestream.server.TestAuthority;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MicrosoftServerTest {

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
    void bindsAndServesHealth() throws Exception {
        serve(TestTransport.PLAINTEXT);

        assertThat(server.getPort()).isPositive();
        assertThat(HealthGrpc.newBlockingStub(channel)
                .check(HealthCheckRequest.getDefaultInstance())
                .getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
    }

    @Test
    void messagesOverGrpcsDefaultLimitPassBothWays() throws Exception {
        serve(TestTransport.PLAINTEXT);

        assertThat(MicrosoftServiceGrpc.newBlockingStub(channel).downloadContent(request(FIVE_MIB)))
                .toIterable().singleElement()
                .satisfies(chunk -> assertThat(chunk.getChunk().size()).isEqualTo(FIVE_MIB));
    }

    @Test
    void aRequestOverTheConfiguredLimitIsRefused() throws Exception {
        serve(GrpcTransport.from(Map.of(GrpcTransport.ENV_SECURITY, "plaintext",
                "GRPC_MAX_MESSAGE_BYTES", "1048576")));

        assertThatThrownBy(() -> MicrosoftServiceGrpc.newBlockingStub(channel).downloadContent(request(FIVE_MIB))
                .hasNext()).satisfies(failure -> assertThat(Status.fromThrowable(failure).getCode())
                        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
    }

    @Test
    void underTlsACallWithoutAnAcceptedTokenIsRefusedBeforeItsHandler(@TempDir Path directory) throws Exception {
        TestAuthority authority = TestAuthority.in(directory);
        TestAuthority.Identity identity = authority.issue("connector");
        Map<String, String> trust = Map.of(GrpcTransport.ENV_TLS_TRUST_FILE, authority.certificate().toString());
        Map<String, String> process = new HashMap<>(trust);
        process.put(GrpcTransport.ENV_TLS_CERT_FILE, identity.certificate().toString());
        process.put(GrpcTransport.ENV_TLS_KEY_FILE, identity.key().toString());
        process.put(GrpcTransport.ENV_AUTH_TOKENS, "core-token");
        process.put(GrpcTransport.ENV_CALL_TOKEN, "core-token");
        serve(GrpcTransport.from(process));

        assertThat(MicrosoftServiceGrpc.newBlockingStub(channel).downloadContent(request(3))).toIterable().hasSize(1);

        ManagedChannel stranger = GrpcTransport.from(trust).channel("localhost:" + server.getPort()).build();
        try {
            assertThatThrownBy(() -> MicrosoftServiceGrpc.newBlockingStub(stranger).downloadContent(request(3))
                    .hasNext()).isInstanceOfSatisfying(StatusRuntimeException.class,
                            refused -> assertThat(GrpcTransport.callerRefused(refused)).isTrue());
            assertThat(HealthGrpc.newBlockingStub(stranger).check(HealthCheckRequest.getDefaultInstance())
                    .getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
        } finally {
            stranger.shutdownNow();
        }
    }

    @Test
    void withoutASecuritySettingItDoesNotStart() {
        assertThatThrownBy(() -> serve(GrpcTransport.from(Map.of())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(GrpcTransport.ENV_TLS_CERT_FILE);
    }

    /** Serves a DownloadContent that answers with as many bytes as the request's format has. */
    private void serve(GrpcTransport transport) throws Exception {
        server = MicrosoftServer.start(transport, 0, new MicrosoftServiceGrpc.MicrosoftServiceImplBase() {
            @Override
            public void downloadContent(DownloadContentRequest request,
                    StreamObserver<DownloadContentResponse> observer) {
                observer.onNext(DownloadContentResponse.newBuilder().setChunk(request.getFormatBytes()).build());
                observer.onCompleted();
            }
        });
        channel = transport.channel("127.0.0.1:" + server.getPort()).build();
    }

    private static DownloadContentRequest request(int bytes) {
        return DownloadContentRequest.newBuilder().setFormat("x".repeat(bytes)).build();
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
    }

    @Test
    void aNumericSettingIsReadTrimmedAndFallsBackOnlyWhenUnsetOrBlank() {
        assertThat(MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, null, 9096)).isEqualTo(9096);
        assertThat(MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, "  ", 9096)).isEqualTo(9096);
        assertThat(MicrosoftServer.intSetting(MicrosoftServer.ENV_GRPC_PORT, " 7002 ", 9096)).isEqualTo(7002);
    }
}
