package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.GraphGroupMember;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.Permission;
import ai.pipestream.microsoft.v1.PermissionTarget;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteSecurable;
import io.grpc.Status;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import opennlp.tools.util.StringUtil;

import static ai.pipestream.microsoft.ConnectorErrors.invalid;

/**
 * Reads the access control of a connection for Fetch: a permission, the role
 * assignments of a site, list or list item, a site group with its members,
 * the site collection administrators, a direct member of an Entra group, and
 * which role assignments apply to a drive, list or item.
 */
final class MicrosoftAccessFetch {

    /** The kinds this reader reads. */
    static final List<String> KINDS = List.of("permission", "site_acl", "site_group", "site_admins",
            DirectoryPass.GROUP_MEMBER);

    private static final String ACL_FORMS =
            "site_acl/site/{site}, site_acl/list/{site}/{list} or site_acl/list_item/{site}/{list}/{item}";

    private final MicrosoftSessions.Session session;
    private final MicrosoftFetch scope;
    private final MicrosoftCrawler.SiteWebs webs;
    private final MicrosoftMapper mapper = new MicrosoftMapper();
    private final Map<String, SiteSecurityReader> readers = new HashMap<>();
    private final GroupOwners owners;

    /**
     * Creates the reader of one connection.
     *
     * @param session the connection's Graph session
     * @param scope the reader whose site and drive checks bound what this one reads
     * @param webs the SharePoint REST API of a site
     */
    MicrosoftAccessFetch(MicrosoftSessions.Session session, MicrosoftFetch scope, MicrosoftCrawler.SiteWebs webs) {
        this.session = session;
        this.scope = scope;
        this.webs = webs;
        this.owners = new GroupOwners(session.pager());
    }

    /**
     * Reads the record of an access-control kind by its native id.
     *
     * @param kind one of {@link #KINDS}
     * @param nativeId the entity's native id
     * @return the record
     * @throws IOException when Graph or SharePoint cannot be read (404 when the entity is gone)
     * @throws InterruptedException when the calling thread is interrupted
     */
    MicrosoftEntity record(String kind, String nativeId) throws IOException, InterruptedException {
        MicrosoftEntity.Builder record = MicrosoftEntity.newBuilder().setEntityId(nativeId);
        switch (kind) {
            case "permission" -> record.setPermission(permission(nativeId));
            case "site_acl" -> record.setSiteAcl(siteAcl(securable(nativeId)));
            case "site_group" -> {
                String[] parts = split(nativeId, "site_group", 3, "site_group/{site}/{group}");
                record.setSiteGroup(reader(parts[1]).group(number(parts[2], nativeId)));
            }
            case DirectoryPass.GROUP_MEMBER -> {
                String[] parts = split(nativeId, DirectoryPass.GROUP_MEMBER, 3, "group_member/{group}/{member}");
                record.setGroupMember(groupMember(parts[1], parts[2]));
            }
            default -> {
                String[] parts = split(nativeId, "site_admins", 2, "site_admins/{site}");
                record.setSiteAdmins(reader(parts[1]).admins());
            }
        }
        return record.build();
    }

    /**
     * The entity id of the role assignments that apply to a list, as a pass names them.
     *
     * @param siteId the list's site
     * @param listId the list
     * @return the list's own, or the site's when it inherits
     * @throws IOException when SharePoint cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     */
    String listOwner(String siteId, String listId) throws IOException, InterruptedException {
        SiteSecurable list = SiteSecurable.newBuilder()
                .setList(ListRef.newBuilder().setSiteId(siteId).setListId(listId)).build();
        return MicrosoftEntityIds.siteAcl(reader(siteId).unique(list) ? list
                : SiteSecurable.newBuilder().setSiteId(siteId).build());
    }

    /**
     * The entity id of the role assignments that apply to a list item, as a
     * pass names them. Reads the item listing of the list.
     *
     * @param siteId the item's site
     * @param listId the item's list
     * @param itemId the item's number
     * @return the item's own, the nearest folder's above it, the list's or the site's
     * @throws IOException when SharePoint cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     */
    String itemOwner(String siteId, String listId, String itemId) throws IOException, InterruptedException {
        return reader(siteId).owners(listId).owner(itemId);
    }

    /** A direct member of an Entra group, found in the list of the group's members; NOT_FOUND when it is in none. */
    private GraphGroupMember groupMember(String groupId, String memberId) throws IOException, InterruptedException {
        GraphGroupMember.Builder found = GraphGroupMember.newBuilder().setGroupId(groupId);
        session.pager().forEach(GroupMembers.members(groupId), Map.of(), node -> {
            if (node.path("id").asString("").equals(memberId)) {
                found.setMember(mapper.toMember(node));
            }
            return !found.hasMember();
        });
        if (!found.hasMember()) {
            throw Status.NOT_FOUND.withDescription("group " + groupId + " has no direct member " + memberId)
                    .asRuntimeException();
        }
        return found.build();
    }

    private Permission permission(String nativeId) throws IOException, InterruptedException {
        String[] parts = StringUtil.split(nativeId, '/', -1);
        int targetParts = switch (parts[0]) {
            case "drive_item", "list" -> 3;
            case "list_item" -> 4;
            default -> 0;
        };
        if (targetParts == 0 || parts.length <= targetParts
                || Arrays.stream(parts).anyMatch(String::isBlank)) {
            throw invalid("ref.native_id of a permission is drive_item/{drive}/{item}/{permission}, "
                    + "list_item/{site}/{list}/{item}/{permission} or list/{site}/{list}/{permission}");
        }
        PermissionTarget.Builder target = PermissionTarget.newBuilder();
        switch (parts[0]) {
            case "drive_item" -> {
                scope.requireDrive(parts[1]);
                target.setDriveItem(DriveItemRef.newBuilder().setDriveId(parts[1]).setItemId(parts[2]));
            }
            case "list_item" -> {
                scope.allowSite(parts[1]);
                target.setListItem(ListItemRef.newBuilder().setSiteId(parts[1]).setListId(parts[2])
                        .setItemId(parts[3]));
            }
            default -> {
                scope.allowSite(parts[1]);
                target.setList(ListRef.newBuilder().setSiteId(parts[1]).setListId(parts[2]));
            }
        }
        String permissionId = String.join("/", Arrays.asList(parts).subList(targetParts, parts.length));
        PermissionTarget built = target.build();
        return mapper.toPermission(session.graph().get(PermissionWriter.permission(built, permissionId)), built);
    }

    /** The role assignments of a securable that has its own; NOT_FOUND when it inherits them. */
    private SiteAcl siteAcl(SiteSecurable securable)
            throws IOException, InterruptedException {
        SiteSecurityReader reader = reader(SharePointRest.siteId(securable));
        if (!securable.hasSiteId() && !reader.unique(securable)) {
            throw Status.NOT_FOUND.withDescription(MicrosoftEntityIds.siteAcl(securable)
                    + ": it inherits its role assignments and has none of its own").asRuntimeException();
        }
        return reader.acl(securable);
    }

    private static SiteSecurable securable(String nativeId) {
        String[] parts = StringUtil.split(nativeId, '/', -1);
        SiteSecurable.Builder securable = SiteSecurable.newBuilder();
        String kind = parts.length > 1 ? parts[1] : "";
        switch (kind) {
            case "site" -> securable.setSiteId(split(nativeId, "site_acl", 3, ACL_FORMS)[2]);
            case "list" -> {
                String[] ids = split(nativeId, "site_acl", 4, ACL_FORMS);
                securable.setList(ListRef.newBuilder().setSiteId(ids[2]).setListId(ids[3]));
            }
            case "list_item" -> {
                String[] ids = split(nativeId, "site_acl", 5, ACL_FORMS);
                securable.setListItem(ListItemRef.newBuilder().setSiteId(ids[2]).setListId(ids[3])
                        .setItemId(ids[4]));
            }
            default -> throw invalid("ref.native_id of a site_acl is " + ACL_FORMS);
        }
        return securable.build();
    }

    private static String[] split(String nativeId, String prefix, int count, String form) {
        String[] parts = StringUtil.split(nativeId, '/', -1);
        if (parts.length != count || !parts[0].equals(prefix) || Arrays.stream(parts).anyMatch(String::isBlank)) {
            throw invalid("ref.native_id of a " + prefix + " is " + form);
        }
        return parts;
    }

    private static int number(String value, String nativeId) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid("ref.native_id " + nativeId + " must end in the group's number");
        }
    }

    private SiteSecurityReader reader(String siteId) throws IOException, InterruptedException {
        scope.allowSite(siteId);
        SiteSecurityReader reader = readers.get(siteId);
        if (reader == null) {
            reader = new SiteSecurityReader(webs.web(siteId), siteId, owners);
            readers.put(siteId, reader);
        }
        return reader;
    }
}
