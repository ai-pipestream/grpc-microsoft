package ai.pipestream.microsoft.output;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.integration.sinks.SinkServer;
import ai.pipestream.integration.sinks.v1.FilesystemSinkSettings;
import ai.pipestream.integration.sinks.v1.OkfSinkSettings;
import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.DeliverRequest;
import ai.pipestream.integration.v1.DeliverResponse;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.SinkServiceGrpc;
import ai.pipestream.okf.OkfPluginWriter;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.Duration;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The OKF sink process loads this connector's rule files and writes its bundle. */
class MicrosoftOkfSinkTest {

    @TempDir
    Path root;

    @Test
    void aDeliveredSiteLandsInTheConnectionsBundle() throws Exception {
        Site site = Site.newBuilder().setId("site-1").setName("pipestream").setDisplayName("Welcome to Pipestream")
                .setWebUrl("https://example.invalid/sites/WelcomeToPipestream").build();
        DeliverRequest delivery = DeliverRequest.newBuilder().setDeliveryId("d1").setBindingId("okf")
                .setRunId("run-1").setSettings(Any.pack(OkfSinkSettings.newBuilder()
                        .setFilesystem(FilesystemSinkSettings.newBuilder().setDirectory(root.resolve("bundles").toString()))
                        .setQuiet(Duration.getDefaultInstance()).build()))
                .setChange(Change.newBuilder().setChangeId("c1").setOperation(ChangeOperation.CHANGE_OPERATION_UPSERT)
                        .setRowVersion(1).setEntity(Entity.newBuilder().setRef(EntityRef.newBuilder()
                                .setConnectorId("microsoft").setConnectionId("conn-1").setKind("site")
                                .setNativeId("site-1")).setPayload(Any.pack(site))))
                .build();

        Path plugins = Files.createDirectories(root.resolve("plugins"));
        OkfPluginWriter.write(Path.of("src/main/okf/microsoft.okf.txtpb"), MicrosoftEntity.getDescriptor().getFile(),
                plugins);
        try (SinkServer server = SinkServer.start(Map.of(GrpcTransport.ENV_SECURITY, "plaintext",
                SinkServer.ENV_SINK_ID, "okf",
                SinkServer.ENV_GRPC_PORT, "0", SinkServer.ENV_PLUGIN_DIR, plugins.toString(),
                SinkServer.ENV_STATE_JDBC_URL, "jdbc:sqlite:" + root.resolve("okf.db"),
                SinkServer.ENV_SECRET_KEY, Base64.getEncoder().encodeToString(new byte[32])))) {
            ManagedChannel channel = GrpcTransport.from(Map.of(GrpcTransport.ENV_SECURITY, "plaintext"))
                    .channel("localhost:" + server.port()).build();
            try {
                CompletableFuture<DeliverResponse> answer = new CompletableFuture<>();
                StreamObserver<DeliverRequest> stream = SinkServiceGrpc.newStub(channel).deliver(
                        new StreamObserver<>() {
                            @Override
                            public void onNext(DeliverResponse response) {
                                answer.complete(response);
                            }

                            @Override
                            public void onError(Throwable failure) {
                                answer.completeExceptionally(failure);
                            }

                            @Override
                            public void onCompleted() {
                            }
                        });
                stream.onNext(delivery);
                stream.onCompleted();
                assertThat(answer.get(10, TimeUnit.SECONDS).getAck().getReceipt()).isEqualTo("microsoft/conn-1");

                Path bundle = root.resolve("bundles/microsoft/conn-1");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(bundle.resolve("bundle.warc.gz")) && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                try (Stream<Path> files = Files.walk(bundle.resolve("okf"))) {
                    assertThat(files.filter(file -> file.toString().endsWith(".md")).map(file -> {
                        try {
                            return Files.readString(file, StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })).anyMatch(text -> text.contains("Welcome to Pipestream"));
                }
                assertThat(bundle.resolve("bundle.zip")).isNotEmptyFile();
            } finally {
                channel.shutdownNow();
            }
        }
    }
}
