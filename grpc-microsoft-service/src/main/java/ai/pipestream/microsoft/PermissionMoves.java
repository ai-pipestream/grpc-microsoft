package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.ListSiteChangesRequest;
import ai.pipestream.microsoft.v1.SiteChange;
import ai.pipestream.microsoft.v1.SiteChangeObject;
import ai.pipestream.microsoft.v1.SiteChangeScope;
import ai.pipestream.microsoft.v1.SiteChangeType;
import ai.pipestream.microsoft.v1.SiteSecurable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What a site's change log says since a change token was given out of the
 * role assignments that apply to its items: which items and lists got or lost
 * their own, and which items moved to another folder.
 */
final class PermissionMoves {

    /** List id to the ids of its items that got or lost their own role assignments, or moved. */
    private final Map<String, Set<String>> items = new HashMap<>();
    /** List id to the ids of its items that lost their own. */
    private final Map<String, Set<String>> dropped = new HashMap<>();
    /** Ids of the lists that got or lost their own. */
    private final Set<String> lists = new LinkedHashSet<>();
    /** Ids of the lists that lost their own. */
    private final Set<String> droppedLists = new LinkedHashSet<>();
    /** Whether there is no token the log can be read from, so any item may have moved. */
    private boolean everything;
    private String token = "";

    private PermissionMoves() {
    }

    /**
     * Reads the change log of a site.
     *
     * @param web the site's SharePoint REST API
     * @param siteId the site
     * @param since the token to read from; without one, or with one SharePoint does not take, any item
     *        may have moved
     * @return what moved; nothing, and no token, when the grant does not cover the log
     * @throws IOException when the log cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     */
    static PermissionMoves read(SharePointRest.Web web, String siteId, String since)
            throws IOException, InterruptedException {
        ListSiteChangesRequest end = ListSiteChangesRequest.newBuilder().setSiteId(siteId)
                .setScope(SiteChangeScope.SITE_CHANGE_SCOPE_WEB).setChangeToken(SiteChanges.LATEST).build();
        try {
            PermissionMoves moves = new PermissionMoves();
            if (since.isEmpty() || !moves.readFrom(web, end, since)) {
                moves = new PermissionMoves();
                moves.everything = true;
                moves.token = SiteChanges.read(web, end, change -> { });
            }
            return moves;
        } catch (GraphClient.GraphApiException e) {
            if (e.status() != 401 && e.status() != 403) {
                throw e;
            }
            // The log is not readable with this grant: the pass goes on without it.
            return new PermissionMoves();
        }
    }

    /** Reads the log from a token; false when SharePoint does not take the token. */
    private boolean readFrom(SharePointRest.Web web, ListSiteChangesRequest end, String since)
            throws IOException, InterruptedException {
        try {
            token = SiteChanges.read(web, end.toBuilder().setChangeToken(since)
                    .addObjects(SiteChangeObject.SITE_CHANGE_OBJECT_ITEM)
                    .addObjects(SiteChangeObject.SITE_CHANGE_OBJECT_LIST)
                    .addTypes(SiteChangeType.SITE_CHANGE_TYPE_SCOPE_ADD)
                    .addTypes(SiteChangeType.SITE_CHANGE_TYPE_SCOPE_DELETE)
                    .addTypes(SiteChangeType.SITE_CHANGE_TYPE_RENAME)
                    .addTypes(SiteChangeType.SITE_CHANGE_TYPE_MOVE_INTO).build(), this::add);
            return true;
        } catch (IllegalArgumentException e) {
            // The token is not one SharePoint can read.
            return false;
        } catch (GraphClient.GraphApiException e) {
            if (!refusesToken(e.status())) {
                throw e;
            }
            return false;
        }
    }

    private void add(SiteChange change) {
        boolean gone = change.getType() == SiteChangeType.SITE_CHANGE_TYPE_SCOPE_DELETE;
        String list = key(change.getListId());
        if (change.getObject() == SiteChangeObject.SITE_CHANGE_OBJECT_LIST) {
            if (gone || change.getType() == SiteChangeType.SITE_CHANGE_TYPE_SCOPE_ADD) {
                lists.add(list);
            }
            if (gone) {
                droppedLists.add(list);
            }
        } else if (!change.getItemId().isEmpty()) {
            items.computeIfAbsent(list, k -> new LinkedHashSet<>()).add(change.getItemId());
            if (gone) {
                dropped.computeIfAbsent(list, k -> new LinkedHashSet<>()).add(change.getItemId());
            }
        }
    }

    /**
     * Whether a failed read of the log is put down to the token: an answer
     * that is not about the caller, the load or a gateway. SharePoint refuses
     * a token it cannot parse with a 500.
     */
    private static boolean refusesToken(int status) {
        return status == 500 || status >= 400 && status < 500 && status != 401 && status != 403 && status != 429;
    }

    /** The token the next pass reads the log from; empty when the log is not readable. */
    String token() {
        return token;
    }

    /** Ids of the list's items that got or lost their own role assignments, or moved. */
    Set<String> items(String listId) {
        return items.getOrDefault(key(listId), Set.of());
    }

    /** Whether every item of the list may point at other role assignments. */
    boolean wholeList(String listId) {
        return everything || lists.contains(key(listId));
    }

    /**
     * The list and those of its items that lost their own role assignments and did not get new ones.
     *
     * @param siteId the site
     * @param listId the list
     * @param acls the list's security as it is now
     * @return what no longer has role assignments; empty when the security could not be read
     */
    List<SiteSecurable> gone(String siteId, String listId, ListSecurity acls) {
        List<SiteSecurable> gone = new ArrayList<>();
        if (!acls.available()) {
            return gone;
        }
        for (String itemId : dropped.getOrDefault(key(listId), Set.of())) {
            gone.add(SiteSecurable.newBuilder().setListItem(ListItemRef.newBuilder()
                    .setSiteId(siteId).setListId(listId).setItemId(itemId)).build());
        }
        if (droppedLists.contains(key(listId))) {
            gone.add(SiteSecurable.newBuilder().setList(ListRef.newBuilder()
                    .setSiteId(siteId).setListId(listId)).build());
        }
        gone.removeIf(securable -> acls.acls().stream().anyMatch(acl -> acl.getSecurable().equals(securable)));
        return gone;
    }

    private static String key(String listId) {
        return listId.toLowerCase(Locale.ROOT);
    }
}
