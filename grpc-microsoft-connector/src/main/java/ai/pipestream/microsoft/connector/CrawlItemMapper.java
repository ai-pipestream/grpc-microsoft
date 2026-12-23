package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.Identity;
import ai.pipestream.microsoft.v1.IdentitySet;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import microsoft.graph.connectors.contracts.grpc.ContentItem;
import microsoft.graph.connectors.contracts.grpc.CrawlItem;
import microsoft.graph.connectors.contracts.grpc.DeletedItem;
import microsoft.graph.connectors.contracts.grpc.GenericType;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlItem;
import microsoft.graph.connectors.contracts.grpc.ScdPrincipal;
import microsoft.graph.connectors.contracts.grpc.SourcePropertyValueMap;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The connector platform's drive item changes onto GCA crawl items.
 * Folders and files are both {@code ContentItem}s so one run finishes the
 * crawl without relying on GCA to re-enter for LinkItems.
 *
 * <p>A file's bytes become the item's content only when they are text the
 * connector can decode and send (see {@link FileContent}). When a crawl
 * asked for content and a file's content is not on its item, the mapping
 * says why in {@link Mapped#omittedContent()}.
 *
 * <p>Every item carries an access list, {@link AccessLists}. When the list
 * does not fit on the item together with the content, the content is left
 * out; when it does not fit alone, the item denies everyone.
 */
public final class CrawlItemMapper {

    /** The platform kind of a drive item. */
    static final String DRIVE_ITEM = "drive_item";

    /**
     * Largest file content sent on an item, in bytes of UTF-8. Stays under
     * GCA's 4 MiB crawl-item ceiling; a larger file's bytes are not read.
     */
    static final int CONTENT_CAP_BYTES = 3 * 1024 * 1024;

    /** Room for the tags and lengths of an item's own fields. */
    private static final int ITEM_OVERHEAD_BYTES = 64;

    private CrawlItemMapper() {
    }

    /**
     * What a crawl puts on its items.
     *
     * @param content whether the crawl asked for file bytes
     * @param itemBytes the most bytes of one item
     */
    record Asked(boolean content, int itemBytes) {
    }

    /**
     * A mapped crawl item, and what of the drive item is not on it.
     *
     * @param item the GCA item
     * @param omittedContent present when the crawl asked for content and
     *        this file's content is not on the item
     * @param unknownReaders the permissions that were not read and grant
     *        nothing; empty when the access list is whole
     * @param <T> {@link CrawlItem} or {@link IncrementalCrawlItem}
     */
    public record Mapped<T>(T item, Optional<OmittedContent> omittedContent, List<String> unknownReaders) {

        /** Copies the permissions that were not read. */
        public Mapped {
            unknownReaders = List.copyOf(unknownReaders);
        }

        private <R> Mapped<R> as(Function<T, R> wrap) {
            return new Mapped<>(wrap.apply(item), omittedContent, unknownReaders);
        }
    }

    /**
     * The drive item a change carries.
     *
     * @param change a change of a run's frames
     * @return the drive item, or empty when the change is of another kind, a
     *         delete, or carries no payload
     * @throws IllegalArgumentException when a drive item change's payload is
     *         not a {@link DriveItem}
     */
    public static Optional<DriveItem> driveItem(Change change) {
        Entity entity = change.getEntity();
        if (change.getOperation() == ChangeOperation.CHANGE_OPERATION_DELETE
                || !entity.getRef().getKind().equals(DRIVE_ITEM) || !entity.hasPayload()) {
            return Optional.empty();
        }
        try {
            return Optional.of(entity.getPayload().unpack(DriveItem.class));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("change " + change.getChangeId() + " of "
                    + entity.getRef().getNativeId() + " carries a payload that is not a drive item", e);
        }
    }

    /**
     * Maps a drive item delete to an incremental deleted item.
     *
     * @param change a change of a run's frames
     * @return the deleted item, or empty when the change is not a delete of
     *         a drive item
     * @throws IllegalArgumentException when the delete names no drive item:
     *         sending any other id would be acknowledged and remove nothing
     */
    public static Optional<IncrementalCrawlItem> deletedItem(Change change) {
        EntityRef ref = change.getEntity().getRef();
        if (change.getOperation() != ChangeOperation.CHANGE_OPERATION_DELETE || !ref.getKind().equals(DRIVE_ITEM)) {
            return Optional.empty();
        }
        if (ref.getNativeId().isEmpty()) {
            throw new IllegalArgumentException("delete " + change.getChangeId() + " names no drive item; "
                    + "the item it removes cannot be named");
        }
        return Optional.of(IncrementalCrawlItem.newBuilder()
                .setItemType(IncrementalCrawlItem.ItemType.DeletedItem)
                .setItemId(ref.getNativeId())
                .setDeletedItem(DeletedItem.getDefaultInstance())
                .build());
    }

    /**
     * Maps a drive item to an incremental content item.
     *
     * @param item the drive item
     * @param read the file's bytes, when they were read
     * @param asked what the crawl puts on its items
     * @param access who may read the item
     * @return the incremental item and what is not on it
     */
    static Mapped<IncrementalCrawlItem> toIncrementalCrawlItem(DriveItem item, Optional<ByteString> read,
            Asked asked, AccessLists.ItemAccess access) {
        return contentItem(item, FileContent.of(item, read, asked.content()), access, asked.itemBytes())
                .as(content -> IncrementalCrawlItem.newBuilder()
                        .setItemType(IncrementalCrawlItem.ItemType.ContentItem)
                        .setItemId(itemId(item))
                        .setContentItem(content)
                        .build());
    }

    /**
     * Maps a {@link DriveItem} to a GCA {@link CrawlItem} content item.
     *
     * @param item the drive item
     * @param read the file's bytes, when they were read
     * @param asked what the crawl puts on its items
     * @param access who may read the item
     * @return the crawl item and what is not on it
     */
    static Mapped<CrawlItem> toCrawlItem(DriveItem item, Optional<ByteString> read,
            Asked asked, AccessLists.ItemAccess access) {
        return contentItem(item, FileContent.of(item, read, asked.content()), access, asked.itemBytes())
                .as(content -> CrawlItem.newBuilder()
                        .setItemType(CrawlItem.ItemType.ContentItem)
                        .setItemId(itemId(item))
                        .setContentItem(content)
                        .build());
    }

    /**
     * The id an item is indexed under, as the connector platform names a drive
     * item: {@code <drive id>/<item id>}.
     *
     * @param item the drive item
     * @return the id
     */
    static String itemId(DriveItem item) {
        if (item.getDriveId().isEmpty()) {
            return item.getId();
        }
        return item.getDriveId() + "/" + item.getId();
    }

    private static Mapped<ContentItem> contentItem(DriveItem item, FileContent.Outcome content,
            AccessLists.ItemAccess access, int itemBytes) {
        ContentItem.Builder builder = ContentItem.newBuilder().setPropertyValues(properties(item));
        int room = itemBytes - ITEM_OVERHEAD_BYTES - itemId(item).length() - builder.build().getSerializedSize();
        String over = "with " + access.list().getEntriesCount() + " readers the item is over the " + itemBytes
                + " bytes it may take";
        AccessLists.ItemAccess sent = access.list().getSerializedSize() <= room ? access
                : AccessLists.ItemAccess.denied("all of them: " + over);
        builder.setAccessList(sent.list());
        if (content.content().isEmpty()) {
            return new Mapped<>(builder.build(), content.omitted(), sent.unknown());
        }
        if (content.content().get().getSerializedSize() > room - sent.list().getSerializedSize()) {
            return new Mapped<>(builder.build(), Optional.of(new OmittedContent(OmittedContent.Reason.TOO_LARGE,
                    over)), sent.unknown());
        }
        return new Mapped<>(builder.setContent(content.content().get()).build(), content.omitted(), sent.unknown());
    }

    private static SourcePropertyValueMap properties(DriveItem item) {
        SourcePropertyValueMap.Builder values = SourcePropertyValueMap.newBuilder();
        putString(values, DataSourceSchemas.TITLE, item.getName());
        putString(values, DataSourceSchemas.FILE_NAME, item.getName());
        putString(values, DataSourceSchemas.FILE_EXTENSION, extension(item.getName()));
        putString(values, DataSourceSchemas.WEB_URL, item.getWebUrl());
        if (item.hasCreatedAt()) {
            values.putValues(DataSourceSchemas.CREATED,
                    GenericType.newBuilder().setDateTimeValue(item.getCreatedAt()).build());
        }
        if (item.hasLastModifiedAt()) {
            values.putValues(DataSourceSchemas.LAST_MODIFIED,
                    GenericType.newBuilder().setDateTimeValue(item.getLastModifiedAt()).build());
        }
        principal(item.getCreatedBy()).ifPresent(p -> values.putValues(DataSourceSchemas.CREATED_BY,
                GenericType.newBuilder().setPrincipalValue(p).build()));
        principal(item.getLastModifiedBy()).ifPresent(p ->
                values.putValues(DataSourceSchemas.LAST_MODIFIED_BY,
                        GenericType.newBuilder().setPrincipalValue(p).build()));
        putString(values, DataSourceSchemas.MIME_TYPE, item.getFile().getMimeType());
        values.putValues(DataSourceSchemas.SIZE,
                GenericType.newBuilder().setIntValue(item.getSize()).build());
        putString(values, DataSourceSchemas.PARENT_ID, item.getParentId());
        putString(values, DataSourceSchemas.DRIVE_ID, item.getDriveId());
        values.putValues(DataSourceSchemas.FOLDER,
                GenericType.newBuilder().setBoolValue(item.hasFolder()).build());
        putString(values, DataSourceSchemas.ITEM_TYPE, item.hasFolder() ? "folder" : "file");
        return values.build();
    }

    private static Optional<ScdPrincipal> principal(IdentitySet set) {
        Identity identity = set.getUser();
        if (identity.getId().isEmpty() && identity.getDisplayName().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ScdPrincipal.newBuilder()
                .setExternalId(identity.getId())
                .setExternalName(identity.getDisplayName())
                .setEntraDisplayName(identity.getDisplayName())
                .setEntraId(identity.getId())
                .build());
    }

    private static void putString(SourcePropertyValueMap.Builder values, String name, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        values.putValues(name, GenericType.newBuilder().setStringValue(value).build());
    }

    private static String extension(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1);
    }
}
