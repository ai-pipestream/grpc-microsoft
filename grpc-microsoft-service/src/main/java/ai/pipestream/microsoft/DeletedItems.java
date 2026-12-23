package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** The items of a drive or list that a delta reports deleted; every other one is outside the sweep. */
final class DeletedItems implements ItemSweep.Items {

    private final ItemSweep.Items items;

    /**
     * Narrows a sweep.
     *
     * @param items the drive or list
     */
    DeletedItems(ItemSweep.Items items) {
        this.items = items;
    }

    @Override
    public SweepScope scope() {
        return items.scope();
    }

    @Override
    public List<String> delta() {
        return items.delta();
    }

    @Override
    public Map<String, String> headers() {
        return items.headers();
    }

    @Override
    public List<String> item(String itemId) {
        return items.item(itemId);
    }

    @Override
    public List<String> listItem(String listItemId) {
        return items.listItem(listItemId);
    }

    @Override
    public ItemSweep.Found read(JsonNode record) throws IOException, InterruptedException {
        return record.has("deleted") || record.has("@removed") ? items.read(record) : ItemSweep.Found.outside("");
    }

    @Override
    public MicrosoftEntity named(String itemId) {
        return items.named(itemId);
    }
}
