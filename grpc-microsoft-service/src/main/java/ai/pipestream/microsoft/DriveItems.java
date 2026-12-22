package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DeltaPreferences;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** The items of one drive, with the expansions a pass asks for. */
final class DriveItems implements ItemSweep.Items {

    /** Count key for the drive root item a delta enumeration returns. */
    static final String COUNT_ROOT = "root";

    private final MicrosoftMapper mapper;
    private final DriveItemExpander expander;
    private final FolderScope folder;
    private final Drive drive;
    private final SiteSecurityReader.ListSecurity acls;
    private final Map<String, String> headers;
    private final String select;

    /**
     * Binds a drive.
     *
     * @param mapper maps Graph's items
     * @param expander adds the expansions
     * @param folder the part of the drive the pass covers
     * @param drive the drive
     * @param acls the security of the drive's library; null when the pass reads none
     * @param preferences what the delta reports besides content changes
     * @param publication whether to select the publication facet
     */
    DriveItems(MicrosoftMapper mapper, DriveItemExpander expander, FolderScope folder, Drive drive,
            SiteSecurityReader.ListSecurity acls, DeltaPreferences preferences, boolean publication) {
        this.mapper = mapper;
        this.expander = expander;
        this.folder = folder;
        this.drive = drive;
        this.acls = acls;
        this.headers = DeltaHeaders.prefer(preferences);
        this.select = "?$select=" + GraphPaths.driveItemSelect(publication);
    }

    @Override
    public SweepScope scope() {
        return SweepScope.drive(drive.getId());
    }

    @Override
    public List<String> delta() {
        return selected(GraphPaths.drive(drive.getId()) + "/root/delta");
    }

    @Override
    public Map<String, String> headers() {
        return headers;
    }

    @Override
    public List<String> item(String itemId) {
        return selected(GraphPaths.item(drive.getId(), itemId));
    }

    @Override
    public List<String> listItem(String listItemId) {
        return selected(GraphPaths.listItem(drive.getSiteId(), drive.getListId(), listItemId) + "/driveItem");
    }

    private List<String> selected(String path) {
        return List.of(path + select, path);
    }

    @Override
    public ItemSweep.Found read(JsonNode record) throws IOException, InterruptedException {
        DriveItem found = mapper.toDriveItem(record, drive.getId());
        String listItemId = found.getSharepointIds().getListItemId();
        if (found.hasDeleted()) {
            return folder.containsDeleted(found) ? new ItemSweep.Found(listItemId, entity(found), true, "deleted")
                    : ItemSweep.Found.outside(listItemId);
        }
        if (!folder.contains(found)) {
            return ItemSweep.Found.outside(listItemId);
        }
        DriveItem item = expander.expand(found);
        if (acls != null) {
            item = item.toBuilder().setAclOwnerId(item.getIsRoot() ? acls.listOwner()
                    : acls.owner(item.getSharepointIds().getListItemId())).build();
        }
        return new ItemSweep.Found(listItemId, entity(item), false,
                item.getIsRoot() ? COUNT_ROOT : item.hasFolder() ? "folder" : "file");
    }

    @Override
    public MicrosoftEntity named(String itemId) {
        return entity(DriveItem.newBuilder().setId(itemId).setDriveId(drive.getId()).build());
    }

    private static MicrosoftEntity entity(DriveItem item) {
        return MicrosoftCrawler.entity(item.getId()).setDriveItem(item).build();
    }
}
