package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroup;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import ai.pipestream.microsoft.v1.SiteSecurable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the SharePoint security of one site for a crawl pass: its groups with
 * their members, the role assignments of the site and of every list and list
 * item that has its own, and which of those applies to each list item.
 */
final class SiteSecurityReader {

    private static final String ASSIGNMENTS = "/roleassignments?$expand=Member,RoleDefinitionBindings";
    private static final String ITEMS =
            "/items?$select=Id,HasUniqueRoleAssignments,FileRef,FileDirRef&$top=1000";

    /**
     * The security of one list.
     *
     * @param listOwner entity id of the role assignments that apply to the list
     * @param itemOwners list item id to the entity id of the role assignments
     *        that apply to it, for the items where that is not {@code listOwner}
     * @param acls the role assignments of the list and its items that have their own
     * @param moved ids of the list items whose role assignments may apply
     *        differently than before: the items asked about that still exist,
     *        and everything below them
     */
    record ListSecurity(String listOwner, Map<String, String> itemOwners, List<SiteAcl> acls,
            Set<String> moved) {

        /** Entity id of the role assignments that apply to a list item. */
        String owner(String listItemId) {
            return itemOwners.getOrDefault(listItemId, listOwner);
        }

        /** Whether the list's security could be read. */
        boolean available() {
            return acls.stream().noneMatch(acl -> acl.getSecurable().hasList()
                    && acl.getCompleteness() == AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);
        }
    }

    private final SharePointRest.Web web;
    private final String siteId;
    private final GroupOwners owners;

    /**
     * Creates the reader of one site.
     *
     * @param web the site's SharePoint REST API
     * @param siteId the site
     * @param owners names who a claim for a group's owners stands for
     */
    SiteSecurityReader(SharePointRest.Web web, String siteId, GroupOwners owners) {
        this.web = web;
        this.siteId = siteId;
        this.owners = owners;
    }

    /** Every SharePoint group of the site with its members. */
    List<SiteGroupMembers> groups() throws IOException, InterruptedException {
        List<SiteGroup> groups = new ArrayList<>();
        web.forEach("/web/sitegroups", node -> groups.add(SiteSecurityMapper.toGroup(node)));
        List<SiteGroupMembers> out = new ArrayList<>();
        for (SiteGroup group : groups) {
            out.add(members(group));
        }
        return out;
    }

    /**
     * One SharePoint group of the site with its members.
     *
     * @param groupId the group's id within the site collection
     * @return the group; its members UNAVAILABLE when they cannot be read
     * @throws IOException when the group cannot be read (404 when it does not exist)
     * @throws InterruptedException when the calling thread is interrupted
     */
    SiteGroupMembers group(int groupId) throws IOException, InterruptedException {
        return members(SiteSecurityMapper.toGroup(web.get("/web/sitegroups/getbyid(" + groupId + ")")));
    }

    private SiteGroupMembers members(SiteGroup group) throws IOException, InterruptedException {
        SiteGroupMembers.Builder members = SiteGroupMembers.newBuilder().setSiteId(siteId).setGroup(group);
        try {
            web.forEach("/web/sitegroups/getbyid(" + group.getId() + ")/users", node -> {
                members.addMembers(owners.name(SiteSecurityMapper.toPrincipal(node)));
                return true;
            });
            members.setCompleteness(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        } catch (GraphClient.GraphApiException e) {
            members.clearMembers().setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);
        }
        return members.build();
    }

    /** The site collection administrators of the site. */
    SiteAdmins admins() throws IOException, InterruptedException {
        SiteAdmins.Builder admins = SiteAdmins.newBuilder().setSiteId(siteId);
        try {
            web.forEach("/web/siteusers?$filter=IsSiteAdmin%20eq%20true", node -> {
                admins.addAdmins(owners.name(SiteSecurityMapper.toPrincipal(node)));
                return true;
            });
            admins.setCompleteness(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        } catch (GraphClient.GraphApiException e) {
            admins.clearAdmins().setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);
        }
        return admins.build();
    }

    /** The role assignments of the site itself. */
    SiteAcl site() throws IOException, InterruptedException {
        return acl(SiteSecurable.newBuilder().setSiteId(siteId).build());
    }

    /** The security of one list and its items. */
    ListSecurity list(String listId) throws IOException, InterruptedException {
        return list(listId, Set.of());
    }

    /**
     * The security of one list and its items.
     *
     * @param listId the list
     * @param rescoped ids of the list items that started or stopped having
     *        their own role assignments since the last pass
     * @return the list's security, with the items the change reaches; UNAVAILABLE when
     *         SharePoint refuses the read
     * @throws IOException when SharePoint fails
     * @throws InterruptedException when the calling thread is interrupted
     */
    ListSecurity list(String listId, Set<String> rescoped) throws IOException, InterruptedException {
        return list(listId, rescoped, true);
    }

    /**
     * Which role assignments apply to a list and to each of its items, read
     * from the list's item listing without reading any role assignments.
     *
     * @param listId the list
     * @return the owners; {@code acls} is empty
     * @throws IOException when the list or its items cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     */
    ListSecurity owners(String listId) throws IOException, InterruptedException {
        return list(listId, Set.of(), false);
    }

    /**
     * Whether a list or list item has role assignments of its own.
     *
     * @param securable the list or list item
     * @return true when it does not inherit them
     * @throws IOException when it cannot be read (404 when it does not exist)
     * @throws InterruptedException when the calling thread is interrupted
     */
    boolean unique(SiteSecurable securable) throws IOException, InterruptedException {
        return web.get(SharePointRest.path(securable) + "?$select=HasUniqueRoleAssignments")
                .path("HasUniqueRoleAssignments").asBoolean(false);
    }

    private ListSecurity list(String listId, Set<String> rescoped, boolean readAcls)
            throws IOException, InterruptedException {
        SiteSecurable list = SiteSecurable.newBuilder()
                .setList(ListRef.newBuilder().setSiteId(siteId).setListId(listId)).build();
        String listPath = SharePointRest.path(list);
        List<SiteAcl> acls = new ArrayList<>();
        String listOwner;
        Map<String, String> itemOwners = new HashMap<>();
        Set<String> moved = new LinkedHashSet<>();
        try {
            if (unique(list)) {
                if (readAcls) {
                    acls.add(acl(list));
                }
                listOwner = MicrosoftEntityIds.siteAcl(list);
            } else {
                listOwner = MicrosoftEntityIds.siteAcl(SiteSecurable.newBuilder().setSiteId(siteId).build());
            }
            Map<String, String> folderOf = new HashMap<>();
            Map<String, String> ownerByPath = new HashMap<>();
            List<String> rescopedPaths = new ArrayList<>();
            web.forEach(listPath + ITEMS, node -> {
                String id = node.path("Id").asText("");
                folderOf.put(id, node.path("FileDirRef").asText(""));
                if (rescoped.contains(id)) {
                    moved.add(id);
                    rescopedPaths.add(node.path("FileRef").asText(""));
                }
                if (node.path("HasUniqueRoleAssignments").asBoolean(false)) {
                    SiteSecurable item = SiteSecurable.newBuilder().setListItem(ListItemRef.newBuilder()
                            .setSiteId(siteId).setListId(listId).setItemId(id)).build();
                    if (readAcls) {
                        acls.add(acl(item));
                    }
                    String owner = MicrosoftEntityIds.siteAcl(item);
                    itemOwners.put(id, owner);
                    ownerByPath.put(node.path("FileRef").asText(""), owner);
                }
                return true;
            });
            if (!ownerByPath.isEmpty()) {
                folderOf.forEach((id, folder) -> {
                    if (!itemOwners.containsKey(id)) {
                        String owner = nearest(ownerByPath, folder);
                        if (owner != null) {
                            itemOwners.put(id, owner);
                        }
                    }
                });
            }
            if (!rescopedPaths.isEmpty()) {
                folderOf.forEach((id, folder) -> {
                    if (rescopedPaths.stream().anyMatch(path -> below(folder, path))) {
                        moved.add(id);
                    }
                });
            }
        } catch (GraphClient.GraphApiException e) {
            if (!readAcls || e.status() == 429 || e.status() >= 500) {
                throw e;
            }
            // Nothing of the list can be trusted: everything in it points at one unavailable record.
            acls.clear();
            itemOwners.clear();
            moved.clear();
            acls.add(SiteAcl.newBuilder().setSecurable(list)
                    .setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE).build());
            listOwner = MicrosoftEntityIds.siteAcl(list);
        }
        return new ListSecurity(listOwner, Map.copyOf(itemOwners), List.copyOf(acls),
                Collections.unmodifiableSet(moved));
    }

    /** Whether {@code folder} is {@code path} or a folder below it. */
    private static boolean below(String folder, String path) {
        return !path.isEmpty() && folder.startsWith(path)
                && (folder.length() == path.length() || folder.charAt(path.length()) == '/');
    }

    /** The owner of the nearest folder at or above {@code folder} that has one. */
    private static String nearest(Map<String, String> ownerByPath, String folder) {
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

    /**
     * The role assignments of a site, list or list item.
     *
     * @param securable what to read
     * @return its assignments; UNAVAILABLE when they cannot be read
     * @throws IOException when SharePoint cannot be reached
     * @throws InterruptedException when the calling thread is interrupted
     */
    SiteAcl acl(SiteSecurable securable) throws IOException, InterruptedException {
        SiteAcl.Builder acl = SiteAcl.newBuilder().setSecurable(securable);
        try {
            web.forEach(SharePointRest.path(securable) + ASSIGNMENTS, node -> {
                SiteRoleAssignment assignment = SiteSecurityMapper.toRoleAssignment(node);
                acl.addAssignments(assignment.hasMember()
                        ? assignment.toBuilder().setMember(owners.name(assignment.getMember())).build() : assignment);
                return true;
            });
            acl.setCompleteness(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        } catch (GraphClient.GraphApiException e) {
            acl.clearAssignments().setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);
        }
        return acl.build();
    }
}
