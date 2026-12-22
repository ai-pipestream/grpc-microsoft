package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.CrawlCursorOrBuilder;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.UnreadItems;
import com.google.protobuf.InvalidProtocolBufferException;

import java.util.Base64;
import java.util.Map;

/**
 * The crawl cursor codec: URL-safe, unpadded base64 of the binary
 * {@link CrawlCursor}. Decoding validates every delta link inside it
 * against the configured Graph endpoint and the route it is keyed by, exactly as
 * the delta rpcs validate a client-supplied link.
 */
public final class CrawlCursors {

    private CrawlCursors() {
    }

    /**
     * Encodes a cursor.
     *
     * @param cursor the typed cursor
     * @return URL-safe unpadded base64
     */
    public static String encode(CrawlCursor cursor) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(cursor.toByteArray());
    }

    /**
     * Decodes and validates a cursor a crawl pass issued.
     *
     * @param encoded the client's cursor; blank yields the empty cursor
     * @param graphBaseUrl the configured Graph root every link must sit under
     * @return the typed cursor
     * @throws IllegalArgumentException when the cursor is not one this server
     *         issued, or any link in it is off-host or on the wrong route
     */
    public static CrawlCursor decode(String encoded, String graphBaseUrl) {
        if (encoded == null || encoded.isBlank()) {
            return CrawlCursor.getDefaultInstance();
        }
        CrawlCursor cursor;
        try {
            cursor = CrawlCursor.parseFrom(Base64.getUrlDecoder().decode(encoded.trim()));
        } catch (IllegalArgumentException | InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("the cursor is not one a crawl pass of this server issued");
        }
        for (Map.Entry<String, String> entry : cursor.getDriveDeltaLinksMap().entrySet()) {
            GraphLinks.requireDeltaLink(graphBaseUrl, entry.getValue(),
                    "drives", entry.getKey(), "root");
        }
        for (Map.Entry<String, String> entry : cursor.getListDeltaLinksMap().entrySet()) {
            String key = entry.getKey();
            int slash = key.lastIndexOf('/');
            if (slash <= 0 || slash == key.length() - 1) {
                throw new IllegalArgumentException("cursor list key " + key
                        + " is not site_id/list_id");
            }
            GraphLinks.requireDeltaLink(graphBaseUrl, entry.getValue(), "sites",
                    key.substring(0, slash), "lists", key.substring(slash + 1), "items");
        }
        if (!cursor.getDriveDeltaLinksMap().keySet().containsAll(cursor.getUnreadDriveItemsMap().keySet())
                || !cursor.getListDeltaLinksMap().keySet().containsAll(cursor.getUnreadListItemsMap().keySet())) {
            throw new IllegalArgumentException("the cursor names items of a drive or list it holds no link of");
        }
        if (!cursor.getSitesDeltaLink().isEmpty()) {
            GraphLinks.requireDeltaLink(graphBaseUrl, cursor.getSitesDeltaLink(), "sites");
        }
        if (!cursor.getUsersDeltaLink().isEmpty()) {
            GraphLinks.requireDeltaLink(graphBaseUrl, cursor.getUsersDeltaLink(), "users");
        }
        if (!cursor.getGroupsDeltaLink().isEmpty()) {
            GraphLinks.requireDeltaLink(graphBaseUrl, cursor.getGroupsDeltaLink(), "groups");
        }
        return cursor;
    }

    /**
     * Where a sweep of a drive or list resumes.
     *
     * @param cursor the cursor of the last pass
     * @param scope the drive or list
     * @return its link and unread items; the start when the cursor holds no link of it
     */
    static ItemSweep.Position position(CrawlCursorOrBuilder cursor, SweepScope scope) {
        boolean drive = scope.kind() == MicrosoftEntity.EntityCase.DRIVE_ITEM;
        String link = drive ? cursor.getDriveDeltaLinksOrDefault(scope.id(), "")
                : cursor.getListDeltaLinksOrDefault(scope.id(), "");
        UnreadItems unread = drive
                ? cursor.getUnreadDriveItemsOrDefault(scope.id(), UnreadItems.getDefaultInstance())
                : cursor.getUnreadListItemsOrDefault(scope.id(), UnreadItems.getDefaultInstance());
        return link.isEmpty() ? ItemSweep.Position.START : new ItemSweep.Position(link, unread.getItemIdsList());
    }

    /**
     * Replaces where the next sweep of a drive or list resumes.
     *
     * @param cursor the cursor to change
     * @param scope the drive or list
     * @param position where it resumes
     */
    static void resume(CrawlCursor.Builder cursor, SweepScope scope, ItemSweep.Position position) {
        UnreadItems unread = UnreadItems.newBuilder().addAllItemIds(position.unread()).build();
        if (scope.kind() == MicrosoftEntity.EntityCase.DRIVE_ITEM) {
            cursor.removeDriveDeltaLinks(scope.id()).removeUnreadDriveItems(scope.id());
            if (!position.link().isEmpty()) {
                cursor.putDriveDeltaLinks(scope.id(), position.link());
            }
            if (unread.getItemIdsCount() > 0) {
                cursor.putUnreadDriveItems(scope.id(), unread);
            }
        } else {
            cursor.removeListDeltaLinks(scope.id()).removeUnreadListItems(scope.id());
            if (!position.link().isEmpty()) {
                cursor.putListDeltaLinks(scope.id(), position.link());
            }
            if (unread.getItemIdsCount() > 0) {
                cursor.putUnreadListItems(scope.id(), unread);
            }
        }
    }

    /**
     * The {@link CrawlCursor#getListDeltaLinksMap()} key of a list.
     *
     * @param siteId the site id
     * @param listId the list id
     * @return {@code site_id/list_id}
     */
    public static String listKey(String siteId, String listId) {
        return siteId + "/" + listId;
    }
}
