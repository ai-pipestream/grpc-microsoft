package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteSecurable;
import java.io.IOException;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Which role assignments apply to a list and to each of its items, and what they are. */
final class ListSecurity {

    /** Finds the role assignments that apply to a list item. */
    @FunctionalInterface
    interface Lookup {
        /**
         * Asks SharePoint for one item.
         *
         * @param listItemId the item
         * @return the entity id of its own role assignments or the nearest folder's; null when the list's apply
         * @throws IOException when SharePoint cannot be read
         * @throws InterruptedException when the calling thread is interrupted
         */
        String owner(String listItemId) throws IOException, InterruptedException;
    }

    /**
     * The items a list got after its items were listed.
     *
     * @param listed the numbers of the items that were listed
     * @param lookup asks for one that was not
     */
    record Later(BitSet listed, Lookup lookup) {

        private boolean has(String listItemId) {
            return !listed.get(Integer.parseInt(listItemId));
        }
    }

    private final String listOwner;
    private final Map<String, String> itemOwners;
    private final List<SiteAcl> acls;
    private final Set<String> moved;
    private final Later later;

    /**
     * Holds what was read of a list.
     *
     * @param listOwner entity id of the role assignments that apply to the list
     * @param itemOwners list item id to the entity id of the role assignments
     *        that apply to it, for the listed items where that is not {@code listOwner}
     * @param acls the role assignments of the list and its items that have their own
     * @param moved ids of the list items other role assignments may apply to
     *        than before: the items asked about that still exist, and everything below them
     * @param later the items that were not listed; null when the list could not be read
     */
    ListSecurity(String listOwner, Map<String, String> itemOwners, Collection<SiteAcl> acls,
            Set<String> moved, Later later) {
        this.listOwner = listOwner;
        this.itemOwners = Map.copyOf(itemOwners);
        this.acls = List.copyOf(acls);
        this.moved = Collections.unmodifiableSet(moved);
        this.later = later;
    }

    /** The security of a list SharePoint refuses to give: everything in it points at one unavailable record. */
    static ListSecurity refused(SiteSecurable list) {
        return new ListSecurity(MicrosoftEntityIds.siteAcl(list), Map.of(),
                List.of(SiteAcl.newBuilder().setSecurable(list)
                        .setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE).build()), Set.of(), null);
    }

    /** Entity id of the role assignments that apply to the list. */
    String listOwner() {
        return listOwner;
    }

    /** List item id to the role assignments that apply to it, where those are not the list's. */
    Map<String, String> itemOwners() {
        return itemOwners;
    }

    /** The role assignments of the list and its items that have their own. */
    List<SiteAcl> acls() {
        return acls;
    }

    /** Ids of the list items other role assignments may apply to than at the last pass. */
    Set<String> moved() {
        return moved;
    }

    /** Whether SharePoint gave the list's items and which of them have role assignments of their own. */
    boolean available() {
        return later != null;
    }

    /**
     * The role assignments that apply to a list item.
     *
     * @param listItemId the item
     * @return their entity id; empty when the item has no id to tell them by
     * @throws IOException when SharePoint cannot be asked about an item made after the items were listed
     * @throws InterruptedException when the calling thread is interrupted
     */
    String owner(String listItemId) throws IOException, InterruptedException {
        if (later == null) {
            return listOwner;
        }
        if (listItemId.isEmpty()) {
            return "";
        }
        String owner = later.has(listItemId) ? later.lookup().owner(listItemId) : itemOwners.get(listItemId);
        return owner == null ? listOwner : owner;
    }

    /** The owner of the nearest folder at or above {@code folder} that has one; null when none has. */
    static String nearest(Map<String, String> ownerByPath, String folder) {
        String path = folder;
        while (!path.isEmpty()) {
            String owner = ownerByPath.get(path);
            if (owner != null) {
                return owner;
            }
            int slash = path.lastIndexOf('/');
            path = slash <= 0 ? "" : path.substring(0, slash);
        }
        return null;
    }
}
