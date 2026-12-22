package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** The items of one list, with the expansions a pass asks for. */
final class ListItems implements ItemSweep.Items {

    private final ListItemReader reader;
    private final String siteId;
    private final String listId;
    private final SiteSecurityReader.ListSecurity acls;

    /**
     * Binds a list.
     *
     * @param reader reads the list's items
     * @param siteId the site
     * @param listId the list
     * @param acls the list's security; null when the pass reads none
     */
    ListItems(ListItemReader reader, String siteId, String listId, SiteSecurityReader.ListSecurity acls) {
        this.reader = reader;
        this.siteId = siteId;
        this.listId = listId;
        this.acls = acls;
    }

    @Override
    public SweepScope scope() {
        return SweepScope.list(siteId, listId);
    }

    @Override
    public List<String> delta() {
        return reader.deltaCandidates();
    }

    @Override
    public Map<String, String> headers() {
        return Map.of();
    }

    @Override
    public List<String> item(String itemId) {
        return reader.itemCandidates(itemId);
    }

    @Override
    public List<String> listItem(String listItemId) {
        return reader.itemCandidates(listItemId);
    }

    @Override
    public ItemSweep.Found read(JsonNode record) throws IOException, InterruptedException {
        ListItem found = reader.read(record);
        boolean deleted = found.hasDeleted();
        ListItem item = acls != null && !deleted
                ? found.toBuilder().setAclOwnerId(acls.owner(found.getId())).build() : found;
        return new ItemSweep.Found(item.getId(), entity(item), deleted, deleted ? "deleted" : "list_item");
    }

    @Override
    public MicrosoftEntity named(String itemId) {
        return entity(ListItem.newBuilder().setId(itemId).setSiteId(siteId).setListId(listId).build());
    }

    private static MicrosoftEntity entity(ListItem item) {
        return MicrosoftCrawler.entity(MicrosoftEntityIds.listItem(item)).setListItem(item).build();
    }
}
