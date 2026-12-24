package ai.pipestream.microsoft.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlItem;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import org.junit.jupiter.api.Test;

/** Which bit of a crawl carries its new checkpoint. */
class ItemBitsTest {

    private final List<IncrementalCrawlStreamBit> sent = new ArrayList<>();
    private final ItemBits<IncrementalCrawlStreamBit> bits = new ItemBits<>("old",
            (bit, checkpoint) -> bit.toBuilder().setCrawlProgressMarker(checkpoint).build(), sent::add);

    private void add(String itemId, int bytes) {
        bits.add(itemId, IncrementalCrawlStreamBit.newBuilder()
                .setCrawlItem(IncrementalCrawlItem.newBuilder().setItemId(itemId))
                .setStatus(OperationStatus.newBuilder().setStatusMessage("s".repeat(bytes))).build());
    }

    /** What was sent: item, position and marker. */
    private List<String> sent() {
        return sent.stream().map(bit -> bit.getCrawlItem().getItemId() + " "
                + bit.getCrawlProgressMarker().getBatchSize() + " "
                + bit.getCrawlProgressMarker().getCustomMarkerData()).toList();
    }

    @Test
    void theSmallestItemIsSentLastWithTheNewMarker() {
        add("a", 20);
        add("b", 10);
        add("c", 30);

        assertThat(bits.finish("new")).isTrue();

        assertThat(sent()).containsExactly("a 1 old", "c 2 old", "b 3 new");
    }

    @Test
    void twoBitsOfOneItemStayInOrder() {
        add("a", 10);
        add("a", 30);
        add("b", 40);

        assertThat(bits.finish("new")).isTrue();

        assertThat(sent()).containsExactly("a 1 old", "b 2 old", "a 3 new");
        assertThat(sent.getLast().getStatus().getStatusMessage()).hasSize(30);
    }

    @Test
    void aCrawlThatFailsSendsTheItemKeptBackWithTheOldMarker() {
        add("a", 10);
        bits.flush();
        bits.flush();

        assertThat(sent()).containsExactly("a 1 old");
    }

    @Test
    void aCrawlWithoutItemsSendsNothing() {
        assertThat(bits.finish("new")).isTrue();
        assertThat(sent).isEmpty();
    }

    @Test
    void aMarkerThatDoesNotFitBesideTheItemIsLeftOut() {
        add("a", 2 * 1024 * 1024);
        assertThat(bits.finish("m".repeat(ConnectorCrawlerServiceImpl.MARKER_BYTES))).isFalse();
        assertThat(sent()).containsExactly("a 1 old");

        add("b", 1024 * 1024 - 200);
        assertThat(bits.finish("m".repeat(ConnectorCrawlerServiceImpl.MARKER_BYTES))).isTrue();
        assertThat(sent.getLast().getSerializedSize()).isLessThanOrEqualTo(ConnectorCrawlerServiceImpl.MESSAGE_BYTES);
    }
}
