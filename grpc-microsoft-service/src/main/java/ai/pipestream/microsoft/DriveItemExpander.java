package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ContentState;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.PermissionTarget;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Applies a request's {@link DriveItemInclude} to drive items: the backing list
 * item ({@code /listItem?$expand=fields}: id, content type, typed columns), the
 * item's permissions ({@code /permissions}, all pages) and its retention label
 * ({@code /retentionLabel}); the publication facet is a {@code $select} on the
 * item read itself. Personal-OneDrive files have no list item, items without
 * a label answer 404, and an item deleted after it was listed answers 404 on
 * every expansion; each leaves the field empty instead of failing.
 */
final class DriveItemExpander {

    /** The largest serialised message protobuf can hold, which bounds one reply. */
    private static final long MAX_MESSAGE_BYTES = Integer.MAX_VALUE;

    /**
     * Resolved expansion flags.
     *
     * @param listColumns fetch the list item and its columns
     * @param permissions fetch the permissions
     * @param retentionLabel fetch the retention label
     * @param publication select the publication facet
     */
    record Flags(boolean listColumns, boolean permissions, boolean retentionLabel,
            boolean publication) {

        /**
         * The flags of a request.
         *
         * @param present whether the request set its {@code include} message
         * @param include the request's {@code include}
         * @param defaultListColumns what an unset {@code include} means for list
         *        columns (the rpc's first-revision behaviour)
         * @return the flags
         */
        static Flags of(boolean present, DriveItemInclude include, boolean defaultListColumns) {
            if (!present) {
                return new Flags(defaultListColumns, false, false, false);
            }
            return new Flags(include.getListColumns(), include.getPermissions(),
                    include.getRetentionLabel(), include.getPublication());
        }
    }

    private final GraphFiles files;
    private final GraphPager pager;
    private final MicrosoftMapper mapper;
    private final Flags flags;

    DriveItemExpander(GraphFiles files, MicrosoftMapper mapper, Flags flags) {
        this.files = Objects.requireNonNull(files, "files");
        this.pager = new GraphPager(files.client());
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.flags = Objects.requireNonNull(flags, "flags");
    }

    /** The {@code $select} for item reads under these flags. */
    String select() {
        return GraphPaths.driveItemSelect(flags.publication());
    }

    /** Candidate URLs for reading one item route: full select first, then Graph's default. */
    List<String> candidates(String route) {
        return List.of(route + "?$select=" + select(), route);
    }

    /** Adds the requested expansions to a (non-deleted) item. */
    DriveItem expand(DriveItem item) throws IOException, InterruptedException {
        if (item.hasDeleted()) {
            return item;
        }
        String driveId = item.getDriveId();
        String itemId = item.getId();
        if (flags.listColumns() && !item.getIsRoot()) {
            item = mapper.withListItem(item, orNull(() -> files.listItemFields(driveId, itemId)));
        }
        if (flags.permissions()) {
            PermissionTarget target = PermissionTarget.newBuilder()
                    .setDriveItem(DriveItemRef.newBuilder().setDriveId(driveId).setItemId(item.getId()))
                    .build();
            DriveItem.Builder b = item.toBuilder().clearPermissions();
            try {
                pager.forEach(List.of(GraphPaths.item(driveId, item.getId()) + "/permissions"),
                        Map.of(), node -> {
                            b.addPermissions(mapper.toPermission(node, target));
                            return true;
                        });
            } catch (GraphClient.GraphApiException e) {
                // Gone since it was listed (a delta races deletes): no permissions, not a failure.
                if (e.status() != 404) {
                    throw e;
                }
                b.clearPermissions();
            }
            item = b.build();
        }
        if (flags.retentionLabel() && !item.getFolder()) {
            String id = item.getId();
            JsonNode label = orNull(() -> files.client().get(
                    GraphPaths.item(driveId, id) + "/retentionLabel", Map.of()));
            if (label != null) {
                item = item.toBuilder().setRetentionLabel(mapper.toRetentionLabel(label)).build();
            }
        }
        return item;
    }

    /**
     * The most content bytes a drive item can carry in one protobuf message.
     *
     * @param enclosingBytes the serialised size, before the content is added,
     *        of the outermost message that holds the item
     * @param depth how many messages deep the item is nested in that message;
     *        1 when the item is one of its fields
     * @return the bytes that still fit; not positive when nothing does
     */
    static long inlineRoom(long enclosingBytes, int depth) {
        int length = CodedOutputStream.computeUInt32SizeNoTag(Integer.MAX_VALUE);
        return MAX_MESSAGE_BYTES - enclosingBytes
                - CodedOutputStream.computeTagSize(DriveItem.CONTENT_FIELD_NUMBER) - length
                - CodedOutputStream.computeEnumSize(DriveItem.CONTENT_STATE_FIELD_NUMBER,
                        ContentState.CONTENT_STATE_INLINED_VALUE)
                - (long) depth * length;
    }

    /**
     * The inline byte limit of one item: the tighter of the configured limit
     * and what one message can hold.
     *
     * @param max the configured limit; 0 = none
     * @param room the content bytes one message can hold ({@link #inlineRoom})
     * @return the limit
     */
    static long inlineLimit(long max, long room) {
        return max > 0 ? Math.min(max, room) : room;
    }

    /**
     * An item with its bytes inlined, or with the reason they are not: every
     * item of a read that asked for content says in
     * {@link DriveItem#getContentState()} what became of them. Nothing is
     * downloaded for a folder, a package, a file Graph flagged as malware,
     * an empty file, or a file listed as larger than the inline limit, and
     * no body byte is read of a download that declares a larger length.
     *
     * @param files the files API
     * @param item the item, as listed
     * @param max the configured inline byte limit; 0 = none
     * @param room the content bytes one message can hold ({@link #inlineRoom})
     * @return the item with its content state, and its content when inlined
     * @throws IOException if the download fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    static DriveItem withContent(GraphFiles files, DriveItem item, long max, long room)
            throws IOException, InterruptedException {
        DriveItem.Builder out = item.toBuilder();
        if (item.getFolder() || item.hasPackage()) {
            return out.setContentState(ContentState.CONTENT_STATE_OMITTED_NOT_A_FILE).build();
        }
        if (item.hasMalware()) {
            return out.setContentState(ContentState.CONTENT_STATE_OMITTED_MALWARE).build();
        }
        if (item.getSize() <= 0) {
            return out.setContentState(ContentState.CONTENT_STATE_EMPTY).build();
        }
        long limit = inlineLimit(max, room);
        if (item.getSize() > limit) {
            return out.setContentState(ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT).build();
        }
        // The listed size can be stale: the download itself is held to the limit too.
        Inlined inlined = inline(files, item.getDriveId(), item.getId(), limit);
        if (inlined.content() == null) {
            return out.setContentState(ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT).build();
        }
        return out.setContent(inlined.content())
                .setContentState(ContentState.CONTENT_STATE_INLINED).build();
    }

    /**
     * The outcome of an inline download.
     *
     * @param content the body; {@code null} when it is larger than the limit
     * @param declaredLength the download's {@code Content-Length}; -1 when absent
     */
    record Inlined(ByteString content, long declaredLength) {
    }

    /**
     * Downloads at most {@code limit} bytes of an item's content.
     *
     * @param files the files API
     * @param driveId the drive
     * @param itemId the item
     * @param limit the most bytes to inline
     * @return the body, or no body when it is larger than {@code limit}
     * @throws IOException if the download fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    static Inlined inline(GraphFiles files, String driveId, String itemId, long limit)
            throws IOException, InterruptedException {
        try (GraphClient.Content content = files.client().openContent(
                GraphPaths.item(driveId, itemId) + "/content", "")) {
            return inline(content, limit);
        }
    }

    /**
     * Reads at most {@code limit} bytes of an open download. A declared
     * {@code Content-Length} above the limit is refused without reading the
     * body; otherwise the read stops one byte past the limit.
     *
     * @param content the open download; the caller closes it
     * @param limit the most bytes to inline
     * @return the body, or no body when it is larger than {@code limit}
     * @throws IOException if reading fails
     */
    static Inlined inline(GraphClient.Content content, long limit) throws IOException {
        long declared = content.contentLength();
        if (declared > limit) {
            return new Inlined(null, declared);
        }
        ByteString bytes = ByteString.readFrom(new Capped(content.body(), limit + 1));
        return new Inlined(bytes.size() > limit ? null : bytes, declared);
    }

    /** The first bytes of a stream, up to a fixed count, after which it reports its end. */
    private static final class Capped extends InputStream {

        private final InputStream in;
        private long left;

        Capped(InputStream in, long count) {
            this.in = in;
            this.left = count;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) {
                return -1;
            }
            int value = in.read();
            if (value >= 0) {
                left--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (left <= 0) {
                return -1;
            }
            int read = in.read(buffer, offset, (int) Math.min(length, left));
            if (read > 0) {
                left -= read;
            }
            return read;
        }
    }

    @FunctionalInterface
    private interface GraphCall {
        JsonNode call() throws IOException, InterruptedException;
    }

    private static JsonNode orNull(GraphCall call) throws IOException, InterruptedException {
        try {
            return call.call();
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
    }
}
