package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.MicrosoftEntity;

import java.util.Objects;

/**
 * A part of a connection that one sweep reads on its own: the items of one
 * drive, or the items of one list.
 *
 * @param kind the kind of entity the scope holds:
 *        {@link MicrosoftEntity.EntityCase#DRIVE_ITEM} for a drive,
 *        {@link MicrosoftEntity.EntityCase#LIST_ITEM} for a list
 * @param id the drive id, or {@code site_id/list_id} for a list
 */
public record SweepScope(MicrosoftEntity.EntityCase kind, String id) {

    /**
     * Checks the scope.
     *
     * @param kind drive items or list items
     * @param id the drive id or list key
     */
    public SweepScope {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        if (kind != MicrosoftEntity.EntityCase.DRIVE_ITEM
                && kind != MicrosoftEntity.EntityCase.LIST_ITEM) {
            throw new IllegalArgumentException("a sweep reads drive items or list items, not " + kind);
        }
        if (id.isBlank()) {
            throw new IllegalArgumentException("a sweep scope needs an id");
        }
    }

    /**
     * The items of one drive.
     *
     * @param driveId the drive id
     * @return the scope
     */
    public static SweepScope drive(String driveId) {
        return new SweepScope(MicrosoftEntity.EntityCase.DRIVE_ITEM, driveId);
    }

    /**
     * The items of one list.
     *
     * @param siteId the site id
     * @param listId the list id
     * @return the scope
     */
    public static SweepScope list(String siteId, String listId) {
        return new SweepScope(MicrosoftEntity.EntityCase.LIST_ITEM,
                CrawlCursors.listKey(siteId, listId));
    }
}
