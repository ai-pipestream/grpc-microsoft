package ai.pipestream.microsoft;

import ai.pipestream.microsoft.MicrosoftActions.Covered;
import ai.pipestream.microsoft.MicrosoftActions.Table;
import ai.pipestream.microsoft.MicrosoftActions.Written;
import ai.pipestream.microsoft.v1.AddGroupMemberRequest;
import ai.pipestream.microsoft.v1.AddGroupMemberResponse;
import ai.pipestream.microsoft.v1.AddSiteGroupMemberRequest;
import ai.pipestream.microsoft.v1.AddSiteGroupMemberResponse;
import ai.pipestream.microsoft.v1.AddSiteRoleAssignmentRequest;
import ai.pipestream.microsoft.v1.AddSiteRoleAssignmentResponse;
import ai.pipestream.microsoft.v1.CreateGroupRequest;
import ai.pipestream.microsoft.v1.CreateGroupResponse;
import ai.pipestream.microsoft.v1.CreateSharingLinkRequest;
import ai.pipestream.microsoft.v1.CreateSharingLinkResponse;
import ai.pipestream.microsoft.v1.CreateSiteGroupRequest;
import ai.pipestream.microsoft.v1.CreateSiteGroupResponse;
import ai.pipestream.microsoft.v1.DeleteGroupRequest;
import ai.pipestream.microsoft.v1.DeleteGroupResponse;
import ai.pipestream.microsoft.v1.DeletePermissionRequest;
import ai.pipestream.microsoft.v1.DeletePermissionResponse;
import ai.pipestream.microsoft.v1.DeleteSiteGroupRequest;
import ai.pipestream.microsoft.v1.DeleteSiteGroupResponse;
import ai.pipestream.microsoft.v1.GrantLinkAccessRequest;
import ai.pipestream.microsoft.v1.GrantLinkAccessResponse;
import ai.pipestream.microsoft.v1.InviteRecipientsRequest;
import ai.pipestream.microsoft.v1.InviteRecipientsResponse;
import ai.pipestream.microsoft.v1.Permission;
import ai.pipestream.microsoft.v1.PermissionTarget;
import ai.pipestream.microsoft.v1.RemoveGroupMemberRequest;
import ai.pipestream.microsoft.v1.RemoveGroupMemberResponse;
import ai.pipestream.microsoft.v1.RemoveSiteGroupMemberRequest;
import ai.pipestream.microsoft.v1.RemoveSiteGroupMemberResponse;
import ai.pipestream.microsoft.v1.RemoveSiteRoleAssignmentRequest;
import ai.pipestream.microsoft.v1.RemoveSiteRoleAssignmentResponse;
import ai.pipestream.microsoft.v1.RevokeLinkAccessRequest;
import ai.pipestream.microsoft.v1.RevokeLinkAccessResponse;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceRequest;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceResponse;
import ai.pipestream.microsoft.v1.SiteSecurable;
import ai.pipestream.microsoft.v1.UpdateGroupRequest;
import ai.pipestream.microsoft.v1.UpdateGroupResponse;
import ai.pipestream.microsoft.v1.UpdatePermissionRequest;
import ai.pipestream.microsoft.v1.UpdatePermissionResponse;

import java.util.List;
import java.util.Map;

/**
 * The write table rows of the rpcs that change access control: sharing links
 * and permissions of items (receipts name each {@code permission}), role
 * inheritance and role assignments ({@code site_acl}), site groups with their
 * members ({@code site_group}), and Entra groups ({@code group}) and their
 * members ({@code group_member}), which are tenant-wide: no site or drive to
 * check.
 */
final class MicrosoftAccessActions {

    private MicrosoftAccessActions() {
    }

    /**
     * Adds the rows of the access-control rpcs.
     *
     * @param writes the write table
     */
    static void register(Map<String, Table> writes) {
        permissions(writes);
        links(writes);
        roles(writes);
        groups(writes);
        directory(writes);
    }

    private static void permissions(Map<String, Table> writes) {
        MicrosoftActions.table(writes, "CreateSharingLink", CreateSharingLinkRequest.class,
                CreateSharingLinkResponse.class, request -> List.of(covered(request.getTarget())),
                (request, response) -> List.of(permission(response.getPermission())));
        MicrosoftActions.table(writes, "UpdatePermission", UpdatePermissionRequest.class,
                UpdatePermissionResponse.class, request -> List.of(covered(request.getTarget())),
                (request, response) -> List.of(permission(response.getPermission())));
        MicrosoftActions.table(writes, "DeletePermission", DeletePermissionRequest.class,
                DeletePermissionResponse.class, request -> List.of(covered(request.getTarget())),
                (request, response) -> List.of(new Written("permission", MicrosoftEntityIds.target(
                        request.getTarget()) + "/" + request.getPermissionId(), true)));
    }

    private static void links(Map<String, Table> writes) {
        MicrosoftActions.table(writes, "InviteRecipients", InviteRecipientsRequest.class,
                InviteRecipientsResponse.class, request -> List.of(Covered.drive(request.getItem().getDriveId())),
                (request, response) -> permissions(response.getPermissionsList()));
        MicrosoftActions.table(writes, "GrantLinkAccess", GrantLinkAccessRequest.class,
                GrantLinkAccessResponse.class, request -> List.of(Covered.drive(request.getItem().getDriveId())),
                (request, response) -> permissions(response.getPermissionsList()));
        MicrosoftActions.table(writes, "RevokeLinkAccess", RevokeLinkAccessRequest.class,
                RevokeLinkAccessResponse.class, request -> List.of(Covered.drive(request.getItem().getDriveId())),
                (request, response) -> List.of(permission(response.getPermission())));
    }

    private static void roles(Map<String, Table> writes) {
        MicrosoftActions.table(writes, "SetSiteRoleInheritance", SetSiteRoleInheritanceRequest.class,
                SetSiteRoleInheritanceResponse.class, request -> List.of(covered(request.getSecurable())),
                (request, response) -> List.of(acl(request.getSecurable(),
                        !request.getSecurable().hasSiteId() && !response.getHasUniqueRoleAssignments())));
        MicrosoftActions.table(writes, "AddSiteRoleAssignment", AddSiteRoleAssignmentRequest.class,
                AddSiteRoleAssignmentResponse.class, request -> List.of(covered(request.getSecurable())),
                (request, response) -> List.of(acl(request.getSecurable(), false)));
        MicrosoftActions.table(writes, "RemoveSiteRoleAssignment", RemoveSiteRoleAssignmentRequest.class,
                RemoveSiteRoleAssignmentResponse.class, request -> List.of(covered(request.getSecurable())),
                (request, response) -> List.of(acl(request.getSecurable(), false)));
    }

    private static void groups(Map<String, Table> writes) {
        MicrosoftActions.table(writes, "CreateSiteGroup", CreateSiteGroupRequest.class,
                CreateSiteGroupResponse.class, request -> List.of(Covered.site(request.getSiteId())),
                (request, response) -> List.of(group(request.getSiteId(), response.getGroup().getId(), false)));
        MicrosoftActions.table(writes, "DeleteSiteGroup", DeleteSiteGroupRequest.class,
                DeleteSiteGroupResponse.class, request -> List.of(Covered.site(request.getSiteId())),
                (request, response) -> List.of(group(request.getSiteId(), request.getGroupId(), true)));
        MicrosoftActions.table(writes, "AddSiteGroupMember", AddSiteGroupMemberRequest.class,
                AddSiteGroupMemberResponse.class, request -> List.of(Covered.site(request.getSiteId())),
                (request, response) -> List.of(group(request.getSiteId(), request.getGroupId(), false)));
        MicrosoftActions.table(writes, "RemoveSiteGroupMember", RemoveSiteGroupMemberRequest.class,
                RemoveSiteGroupMemberResponse.class, request -> List.of(Covered.site(request.getSiteId())),
                (request, response) -> List.of(group(request.getSiteId(), request.getGroupId(), false)));
    }

    private static void directory(Map<String, Table> writes) {
        MicrosoftActions.table(writes, "CreateGroup", CreateGroupRequest.class, CreateGroupResponse.class,
                request -> List.of(), (request, response) -> List.of(entraGroup(response.getGroup().getId(), false)));
        MicrosoftActions.table(writes, "UpdateGroup", UpdateGroupRequest.class, UpdateGroupResponse.class,
                request -> List.of(), (request, response) -> List.of(entraGroup(request.getGroupId(), false)));
        MicrosoftActions.table(writes, "DeleteGroup", DeleteGroupRequest.class, DeleteGroupResponse.class,
                request -> List.of(), (request, response) -> List.of(entraGroup(request.getGroupId(), true)));
        MicrosoftActions.table(writes, "AddGroupMember", AddGroupMemberRequest.class, AddGroupMemberResponse.class,
                request -> List.of(), (request, response) -> List.of(groupMember(request.getGroupId(), request.getMemberId(), false)));
        MicrosoftActions.table(writes, "RemoveGroupMember", RemoveGroupMemberRequest.class,
                RemoveGroupMemberResponse.class, request -> List.of(),
                (request, response) -> List.of(groupMember(request.getGroupId(), request.getMemberId(), true)));
    }

    private static Covered covered(PermissionTarget target) {
        return switch (target.getTargetCase()) {
            case DRIVE_ITEM -> Covered.drive(target.getDriveItem().getDriveId());
            case LIST_ITEM -> Covered.site(target.getListItem().getSiteId());
            case LIST -> Covered.site(target.getList().getSiteId());
            case SITE_ID -> Covered.site(target.getSiteId());
            case TARGET_NOT_SET -> throw new IllegalArgumentException("target is required");
        };
    }

    private static Covered covered(SiteSecurable securable) {
        return Covered.site(SharePointRest.siteId(securable));
    }

    private static Written permission(Permission permission) {
        return new Written("permission", MicrosoftEntityIds.permission(permission), false);
    }

    private static List<Written> permissions(List<Permission> permissions) {
        return permissions.stream().map(MicrosoftAccessActions::permission).toList();
    }

    private static Written acl(SiteSecurable securable, boolean deleted) {
        return new Written("site_acl", MicrosoftEntityIds.siteAcl(securable), deleted);
    }

    private static Written entraGroup(String groupId, boolean deleted) {
        return new Written(DirectoryPass.GROUP, groupId, deleted);
    }

    private static Written groupMember(String groupId, String memberId, boolean deleted) {
        return new Written(DirectoryPass.GROUP_MEMBER, MicrosoftEntityIds.groupMember(groupId, memberId), deleted);
    }

    private static Written group(String siteId, int groupId, boolean deleted) {
        return new Written("site_group", MicrosoftEntityIds.siteGroup(siteId, groupId), deleted);
    }
}
