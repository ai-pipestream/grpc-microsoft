package ai.pipestream.microsoft.connector;

import com.google.protobuf.MessageLite;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;

/**
 * Sends the bits of a crawl that carry an item and keeps one of them back, the
 * smallest so far, until the crawl has its new checkpoint. The agent stores the
 * checkpoint of the last bit with an item and leaves out that of a bit without
 * one.
 *
 * @param <B> the bit of a full or an incremental crawl
 */
final class ItemBits<B extends MessageLite> {

    private final String stored;
    private final BiFunction<B, CrawlCheckpoint, B> mark;
    private final Consumer<B> send;
    private B kept;
    private String keptId;
    private int sent;

    /**
     * Creates the sender of one crawl.
     *
     * @param stored the marker the crawl was asked with, which every bit but the last repeats
     * @param mark puts a checkpoint on a bit
     * @param send sends a bit
     */
    ItemBits(String stored, BiFunction<B, CrawlCheckpoint, B> mark, Consumer<B> send) {
        this.stored = stored;
        this.mark = mark;
        this.send = send;
    }

    /**
     * Takes the next bit. Two bits of the same item are sent in the order they come in.
     *
     * @param itemId the item it carries
     * @param bit the bit, without a checkpoint
     */
    void add(String itemId, B bit) {
        if (kept != null && !itemId.equals(keptId) && bit.getSerializedSize() > kept.getSerializedSize()) {
            send(bit, stored);
            return;
        }
        flush();
        kept = bit;
        keptId = itemId;
    }

    /** Sends the bit kept back, if any, with the marker the crawl was asked with. */
    void flush() {
        if (kept != null) {
            send(kept, stored);
            kept = null;
        }
    }

    /**
     * Sends the bit kept back, if any, with the crawl's new marker.
     *
     * @param marker the new marker
     * @return false when both do not fit in one message, and the bit repeats the old marker
     */
    boolean finish(String marker) {
        if (kept == null) {
            return true;
        }
        boolean fits = kept.getSerializedSize() + marker.length() + ConnectorCrawlerServiceImpl.CHECKPOINT_BYTES
                <= ConnectorCrawlerServiceImpl.MESSAGE_BYTES;
        if (!fits) {
            flush();
            return false;
        }
        send(kept, marker);
        kept = null;
        return true;
    }

    private void send(B bit, String marker) {
        send.accept(mark.apply(bit, ConnectorCrawlerServiceImpl.checkpoint(++sent, marker)));
    }
}
