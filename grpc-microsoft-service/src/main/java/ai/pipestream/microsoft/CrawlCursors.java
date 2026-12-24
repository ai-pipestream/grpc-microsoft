package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.CrawlCursorOrBuilder;
import ai.pipestream.microsoft.v1.ItemReaders;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.SweepProgress;
import ai.pipestream.microsoft.v1.UnreadItems;
import com.google.protobuf.InvalidProtocolBufferException;

import java.util.Base64;
import java.util.List;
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
        if (cursor.getSecurityChangeTokensMap().keySet().stream().anyMatch(scope ->
                !cursor.containsDriveDeltaLinks(scope) && !cursor.containsListDeltaLinks(scope))) {
            throw new IllegalArgumentException("the cursor holds a change token of a drive or list it holds no link of");
        }
        if (cursor.getRefusedSecurityList().stream().anyMatch(scope ->
                !cursor.containsDriveDeltaLinks(scope) && !cursor.containsListDeltaLinks(scope))) {
            throw new IllegalArgumentException("the cursor names a refused drive or list it holds no link of");
        }
        if (cursor.getItemReadersMap().keySet().stream().anyMatch(scope ->
                !cursor.containsDriveDeltaLinks(scope) && !cursor.containsListDeltaLinks(scope))) {
            throw new IllegalArgumentException("the cursor holds the readers of a drive or list it holds no link of");
        }
        for (Map.Entry<String, SweepProgress> entry : cursor.getSweepsMap().entrySet()) {
            requireRoute(graphBaseUrl, entry.getKey(), entry.getValue().getNextLink());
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
        if (!cursor.getGroupMembersDeltaLink().isEmpty()) {
            GraphLinks.requireDeltaLink(graphBaseUrl, cursor.getGroupMembersDeltaLink(), "groups");
        }
        if (cursor.getUsersDeltaLink().isEmpty() && cursor.getUnreadUsersCount() > 0
                || cursor.getGroupsDeltaLink().isEmpty() && cursor.getUnreadGroupsCount() > 0
                || cursor.getGroupMembersDeltaLink().isEmpty() && cursor.getUnreadGroupMembersCount() > 0) {
            throw new IllegalArgumentException("the cursor names users or groups of a kind it holds no link of");
        }
        return cursor;
    }

    /**
     * Requires a link to be on the delta route of a drive or list.
     *
     * @param graphBaseUrl the configured Graph root
     * @param id the {@link SweepScope#id()}
     * @param link the link
     * @throws IllegalArgumentException when it is off-host or on another route
     */
    static void requireRoute(String graphBaseUrl, String id, String link) {
        int slash = id.lastIndexOf('/');
        if (slash < 0) {
            GraphLinks.requireDeltaLink(graphBaseUrl, link, "drives", id, "root");
        } else {
            GraphLinks.requireDeltaLink(graphBaseUrl, link, "sites", id.substring(0, slash), "lists",
                    id.substring(slash + 1), "items");
        }
    }

    /**
     * Where a sweep of a drive or list resumes.
     *
     * @param cursor the cursor of the last pass
     * @param scope the drive or list
     * @return its link, unread items, change token and whether its security was refused; the start when
     *         the cursor holds no link of it
     */
    static ItemSweep.Position position(CrawlCursorOrBuilder cursor, SweepScope scope) {
        boolean drive = scope.kind() == MicrosoftEntity.EntityCase.DRIVE_ITEM;
        String link = drive ? cursor.getDriveDeltaLinksOrDefault(scope.id(), "")
                : cursor.getListDeltaLinksOrDefault(scope.id(), "");
        UnreadItems unread = drive
                ? cursor.getUnreadDriveItemsOrDefault(scope.id(), UnreadItems.getDefaultInstance())
                : cursor.getUnreadListItemsOrDefault(scope.id(), UnreadItems.getDefaultInstance());
        return link.isEmpty() ? ItemSweep.Position.START : new ItemSweep.Position(link, unread.getItemIdsList(),
                cursor.getSecurityChangeTokensOrDefault(scope.id(), ""),
                cursor.getRefusedSecurityList().contains(scope.id()));
    }

    /**
     * Who could read the items of a drive or list at its last sweep.
     *
     * @param cursor the cursor of the last pass
     * @param scope the drive or list
     * @return their digests; null when the last pass did not follow access
     */
    static ItemReaders readers(CrawlCursorOrBuilder cursor, SweepScope scope) {
        return cursor.getItemReadersMap().get(scope.id());
    }

    /**
     * Replaces where the next sweep of a drive or list resumes, and with whom it compares its readers.
     *
     * @param cursor the cursor to change
     * @param scope the drive or list
     * @param position where it resumes
     * @param readers who can read its items; null when the pass did not follow access
     */
    static void resume(CrawlCursor.Builder cursor, SweepScope scope, ItemSweep.Position position,
            ItemReaders readers) {
        resume(cursor, scope, position);
        if (readers != null && !position.link().isEmpty()) {
            cursor.putItemReaders(scope.id(), readers);
        }
    }

    /**
     * Replaces where the next sweep of a drive or list resumes, and takes out a sweep of it that goes on.
     *
     * @param cursor the cursor to change
     * @param scope the drive or list
     * @param position where it resumes
     */
    static void resume(CrawlCursor.Builder cursor, SweepScope scope, ItemSweep.Position position) {
        UnreadItems unread = UnreadItems.newBuilder().addAllItemIds(position.unread()).build();
        cursor.removeSecurityChangeTokens(scope.id()).removeItemReaders(scope.id()).removeSweeps(scope.id());
        if (!position.changeToken().isEmpty()) {
            cursor.putSecurityChangeTokens(scope.id(), position.changeToken());
        }
        List<String> refused = cursor.getRefusedSecurityList().stream().filter(id -> !id.equals(scope.id())).toList();
        cursor.clearRefusedSecurity().addAllRefusedSecurity(refused);
        if (position.refused()) {
            cursor.addRefusedSecurity(scope.id());
        }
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
     * Where a sweep of a directory kind resumes.
     *
     * @param cursor the cursor of the last pass
     * @param kind one of {@link DirectoryPass#KINDS}
     * @return its link and unread objects; the start when the cursor holds no link of it
     */
    static ItemSweep.Position position(CrawlCursorOrBuilder cursor, String kind) {
        return switch (kind) {
            case DirectoryPass.USER -> new ItemSweep.Position(cursor.getUsersDeltaLink(),
                    cursor.getUnreadUsersList());
            case DirectoryPass.GROUP -> new ItemSweep.Position(cursor.getGroupsDeltaLink(),
                    cursor.getUnreadGroupsList());
            default -> new ItemSweep.Position(cursor.getGroupMembersDeltaLink(),
                    cursor.getUnreadGroupMembersList());
        };
    }

    /**
     * Replaces where the next sweep of a directory kind resumes.
     *
     * @param cursor the cursor to change
     * @param kind one of {@link DirectoryPass#KINDS}
     * @param position where it resumes
     */
    static void resume(CrawlCursor.Builder cursor, String kind, ItemSweep.Position position) {
        switch (kind) {
            case DirectoryPass.USER -> cursor.setUsersDeltaLink(position.link()).clearUnreadUsers()
                    .addAllUnreadUsers(position.unread());
            case DirectoryPass.GROUP -> cursor.setGroupsDeltaLink(position.link()).clearUnreadGroups()
                    .addAllUnreadGroups(position.unread());
            default -> cursor.setGroupMembersDeltaLink(position.link()).clearUnreadGroupMembers()
                    .addAllUnreadGroupMembers(position.unread());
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
