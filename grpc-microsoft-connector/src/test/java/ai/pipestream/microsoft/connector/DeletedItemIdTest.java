package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.server.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.util.Map;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlItem;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A delete names the item by the id its upsert was indexed under. An item
 * is indexed as {@code <drive id>/<item id>}; a delete sent under any other
 * id matches nothing, is acknowledged, and leaves the document in the
 * index.
 */
class DeletedItemIdTest {

    private FakeIntegrationCore core;
    private Server connectorServer;
    private ManagedChannel connectorChannel;
    private ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceBlockingStub crawler;

    @BeforeEach
    void startStack() throws Exception {
        core = new FakeIntegrationCore();
        String name = InProcessServerBuilder.generateName();
        connectorServer = InProcessServerBuilder.forName(name)
                .directExecutor()
                .addService(new ConnectorCrawlerServiceImpl(GrpcTransport.from(Map.of())))
                .build()
                .start();
        connectorChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        crawler = ConnectorCrawlerServiceGrpc.newBlockingStub(connectorChannel);
    }

    @AfterEach
    void stopStack() throws InterruptedException {
        if (connectorChannel != null) {
            connectorChannel.shutdownNow();
        }
        if (connectorServer != null) {
            connectorServer.shutdownNow();
            connectorServer.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (core != null) {
            core.close();
        }
    }

    @Test
    void aDeleteNamesTheItemItsUpsertIndexed() {
        // First pass: the file is indexed.
        core.changes.add(FakeIntegrationCore.upsertFile("file-1", "notes.txt"));
        List<CrawlStreamBit> full = new ArrayList<>();
        crawler.getCrawlStream(GetCrawlStreamRequest.newBuilder()
                .setCustomConfiguration(config())
                .build()).forEachRemaining(full::add);
        String indexedAs = full.get(0).getCrawlItem().getItemId();

        // Next pass: the file was deleted, as the connector names a drive
        // item: <drive id>/<item id>.
        core.changes.clear();
        core.changes.add(FakeIntegrationCore.deleted("file-1", "drive-1"));
        List<IncrementalCrawlStreamBit> incremental = incrementalCrawl();

        IncrementalCrawlItem item = incremental.get(0).getCrawlItem();
        assertThat(item.getItemType()).isEqualTo(IncrementalCrawlItem.ItemType.DeletedItem);
        assertThat(item.getItemId())
                .as("the id a delete is sent under, for an item indexed as %s", indexedAs)
                .isEqualTo(indexedAs);
    }

    @Test
    void aDeleteThatCannotBeNamedFailsTheCrawlInsteadOfBeingAcknowledged() {
        core.changes.add(Change.newBuilder()
                .setChangeId("d-gone")
                .setOperation(ChangeOperation.CHANGE_OPERATION_DELETE)
                .setEntity(Entity.newBuilder().setRef(FakeIntegrationCore.driveItem("")))
                .build());

        List<IncrementalCrawlStreamBit> bits = incrementalCrawl();

        IncrementalCrawlStreamBit last = bits.get(bits.size() - 1);
        assertThat(last.getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
        assertThat(last.getStatus().getStatusMessage()).contains("d-gone");
        assertThat(last.getCrawlProgressMarker().getCustomMarkerData())
                .as("no new cursor is handed out past the delete").isEmpty();
        assertThat(bits).noneMatch(bit -> bit.getCrawlItem().getItemType()
                == IncrementalCrawlItem.ItemType.DeletedItem);
    }

    @Test
    void aFullCrawlStillCarriesNoDeletes() {
        core.changes.add(FakeIntegrationCore.deleted("file-1", "drive-1"));
        List<CrawlStreamBit> full = new ArrayList<>();

        crawler.getCrawlStream(GetCrawlStreamRequest.newBuilder()
                .setCustomConfiguration(config())
                .build()).forEachRemaining(full::add);

        assertThat(full).singleElement()
                .satisfies(bit -> assertThat(bit.hasCrawlItem()).isFalse());
    }

    private List<IncrementalCrawlStreamBit> incrementalCrawl() {
        List<IncrementalCrawlStreamBit> bits = new ArrayList<>();
        crawler.getIncrementalCrawlStream(GetIncrementalCrawlStreamRequest.newBuilder()
                .setCustomConfiguration(config())
                .build()).forEachRemaining(bits::add);
        return bits;
    }

    private CustomConfiguration config() {
        return CustomConfiguration.newBuilder().setConfiguration(core.config(false)).build();
    }
}
