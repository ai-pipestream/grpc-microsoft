package ai.pipestream.microsoft.connector;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.protobuf.TextFormat;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import microsoft.graph.connectors.contracts.grpc.ConnectionManagementServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The requests of Microsoft's Graph connector agent 4.0.8.0 against the adapter. The files in
 * {@code agent-requests} are requests the agent sent to this adapter while it created and crawled a connection
 * over four files, with the site, folder and credentials replaced and the checkpoint data left out.
 */
class AgentRequestsTest {

    private static final int FILES = 4;

    private FakeIntegrationCore core;
    private Server server;
    private ManagedChannel channel;
    private ConnectionManagementServiceGrpc.ConnectionManagementServiceBlockingStub management;
    private ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceBlockingStub crawler;

    @BeforeEach
    void start() throws IOException {
        core = new FakeIntegrationCore();
        IntStream.rangeClosed(1, FILES).forEach(file -> {
            core.changes.add(FakeIntegrationCore.upsertFile("file-" + file, "notes-" + file + ".txt"));
            core.contents.put("drive-1/file-" + file, ByteString.copyFromUtf8("text of " + file));
        });
        String name = InProcessServerBuilder.generateName();
        server = ConnectorServer.withServices(InProcessServerBuilder.forName(name).directExecutor(),
                FakeIntegrationCore.PLAINTEXT, core.settings()).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        management = ConnectionManagementServiceGrpc.newBlockingStub(channel);
        crawler = ConnectorCrawlerServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() throws InterruptedException {
        channel.shutdownNow();
        server.shutdownNow();
        server.awaitTermination(5, TimeUnit.SECONDS);
        core.close();
    }

    @Test
    void theCallsThatCreateAConnectionSucceed() throws IOException {
        assertThat(management.validateAuthentication(
                read("validate-authentication", ValidateAuthenticationRequest.newBuilder()).build())
                .getStatus().getResult()).isEqualTo(OperationResult.Success);
        var schema = management.getDataSourceSchema(
                read("get-data-source-schema", GetDataSourceSchemaRequest.newBuilder()).build());
        assertThat(schema.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(management.validateCustomConfiguration(
                read("validate-custom-configuration", ValidateCustomConfigurationRequest.newBuilder()).build())
                .getStatus().getResult()).isEqualTo(OperationResult.Success);

        assertThat(schema.getDataSourceSchema()).as("the agent sends the schema back with every crawl")
                .isEqualTo(fullCrawl().getSchema()).isEqualTo(incrementalCrawl().getSchema());
    }

    @Test
    void anIncrementalCrawlAfterAFullOneSendsOnlyWhatChanged() throws IOException {
        List<CrawlStreamBit> full = bits(crawler.getCrawlStream(fullCrawl().build()));

        assertThat(full).allMatch(bit -> bit.getStatus().getResult() == OperationResult.Success);
        assertThat(full).filteredOn(CrawlStreamBit::hasCrawlItem).hasSize(FILES).allSatisfy(bit ->
                assertThat(bit.getCrawlItem().getContentItem().getContent().getContentValue()).startsWith("text of "));

        // The agent stores the checkpoint of the last bit with an item and sends it back as it was.
        CrawlCheckpoint stored = full.stream().filter(CrawlStreamBit::hasCrawlItem).toList().getLast()
                .getCrawlProgressMarker();
        GetIncrementalCrawlStreamRequest.Builder next = incrementalCrawl();
        assertThat(stored.toBuilder().clearCustomMarkerData().build()).isEqualTo(next.getCrawlProgressMarker());
        next.setCrawlProgressMarker(stored);
        List<?> cursors = List.copyOf(core.cursors);
        core.changes.clear();

        List<IncrementalCrawlStreamBit> changed = bits(crawler.getIncrementalCrawlStream(next.build()));

        assertThat(core.startRequests.getFirst().getSinceList()).isEmpty();
        assertThat(core.startRequests.getLast().getSinceList()).isEqualTo(cursors);
        assertThat(changed).singleElement().satisfies(bit -> {
            assertThat(bit.hasCrawlItem()).isFalse();
            assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.Success);
            assertThat(bit.getStatus().getStatusMessage()).contains("emitted 0");
        });
    }

    private static GetCrawlStreamRequest.Builder fullCrawl() throws IOException {
        return read("get-crawl-stream", GetCrawlStreamRequest.newBuilder());
    }

    private static GetIncrementalCrawlStreamRequest.Builder incrementalCrawl() throws IOException {
        return read("get-incremental-crawl-stream", GetIncrementalCrawlStreamRequest.newBuilder());
    }

    private static <T> List<T> bits(Iterator<T> stream) {
        List<T> bits = new ArrayList<>();
        stream.forEachRemaining(bits::add);
        return bits;
    }

    private static <B extends Message.Builder> B read(String name, B request) throws IOException {
        try (InputStream in = AgentRequestsTest.class.getResourceAsStream("/agent-requests/" + name + ".txtpb")) {
            TextFormat.merge(new String(in.readAllBytes(), StandardCharsets.UTF_8), request);
        }
        return request;
    }
}
