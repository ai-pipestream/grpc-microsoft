package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityAccess;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.EntraGroupOwner;
import ai.pipestream.microsoft.v1.EntraGroupOwners;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroup;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SitePrincipal;
import ai.pipestream.microsoft.v1.SitePrincipalType;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import ai.pipestream.microsoft.v1.SiteRoleDefinition;
import ai.pipestream.microsoft.v1.SiteSecurable;
import ai.pipestream.microsoft.v1.SiteSharingLinkGroup;
import com.google.protobuf.Any;
import com.google.protobuf.Message;

import java.util.List;

/** The permission records of one site and its library, as the connector sends them before the library's items. */
final class SitePermissions {

    static final String SITE = "contoso.sharepoint.com,site-1,web-1";
    /** The native id of the library's own role assignments. */
    static final String LIBRARY_ACL = "site_acl/list/" + SITE + "/library-1";
    /** The user {@link #readable()} lets read. */
    static final String READER = "reader@contoso.com";

    static final AclCompleteness COMPLETE = AclCompleteness.ACL_COMPLETENESS_COMPLETE;
    static final AclCompleteness UNAVAILABLE = AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE;

    /** SharePoint's Read level: ViewListItems, OpenItems and the page permissions. */
    static final SiteRoleDefinition READ = role("Read", 138_612_833);
    /** SharePoint's Edit level. */
    static final SiteRoleDefinition EDIT = role("Edit", 1_011_030_767);
    /** SharePoint's Limited Access level: neither ViewListItems nor OpenItems. */
    static final SiteRoleDefinition LIMITED = role("Limited Access", 134_287_360);

    private SitePermissions() {
    }

    /** A site without administrators whose library {@link #READER} may read. */
    static List<Change> readable() {
        return List.of(admins(COMPLETE), acl(COMPLETE, grant(user(1, READER), READ)));
    }

    /** The access of an item that takes the library's role assignments. */
    static EntityAccess ofLibrary() {
        return EntityAccess.newBuilder().addControls(ref(AccessLists.SITE_ACL, LIBRARY_ACL))
                .setCompleteness(COMPLETE).build();
    }

    /** The Entra id of the user with this principal name; none without a name. */
    static String entraId(String principalName) {
        return principalName.isEmpty() ? "" : "id of " + principalName;
    }

    static SitePrincipal user(int id, String principalName) {
        return SitePrincipal.newBuilder().setId(id).setPrincipalType(SitePrincipalType.SITE_PRINCIPAL_TYPE_USER)
                .setLoginName("i:0#.f|membership|" + principalName).setUserPrincipalName(principalName)
                .setDirectoryObjectId(entraId(principalName)).build();
    }

    static SitePrincipal entraGroup(int id, String objectId) {
        return SitePrincipal.newBuilder().setId(id)
                .setPrincipalType(SitePrincipalType.SITE_PRINCIPAL_TYPE_SECURITY_GROUP)
                .setLoginName("c:0o.c|federateddirectoryclaimprovider|" + objectId).setDirectoryObjectId(objectId)
                .build();
    }

    /** The claim for the owners of an Entra group. */
    static SitePrincipal entraGroupOwners(int id, String objectId, AclCompleteness completeness, String... owners) {
        EntraGroupOwners.Builder read = EntraGroupOwners.newBuilder().setCompleteness(completeness);
        for (String owner : owners) {
            read.addOwners(EntraGroupOwner.newBuilder().setId("id of " + owner).setUserPrincipalName(owner));
        }
        return entraGroup(id, objectId).toBuilder()
                .setLoginName("c:0o.c|federateddirectoryclaimprovider|" + objectId + "_o")
                .setDirectoryGroupOwners(true).setGroupOwners(read).build();
    }

    /** SharePoint's claim for everyone, guests included. */
    static SitePrincipal everyone(int id) {
        return SitePrincipal.newBuilder().setId(id)
                .setPrincipalType(SitePrincipalType.SITE_PRINCIPAL_TYPE_SECURITY_GROUP)
                .setLoginName("c:0(.s|true").setTitle("Everyone").build();
    }

    static SitePrincipal siteGroup(int id) {
        return SitePrincipal.newBuilder().setId(id)
                .setPrincipalType(SitePrincipalType.SITE_PRINCIPAL_TYPE_SHAREPOINT_GROUP)
                .setLoginName("Group " + id).build();
    }

    /** The group of a sharing link. */
    static SitePrincipal linkGroup(int id, String kind, String scope) {
        return siteGroup(id).toBuilder().setSharingLink(SiteSharingLinkGroup.newBuilder().setKind(kind)
                .setScope(scope)).build();
    }

    static SiteRoleAssignment grant(SitePrincipal member, SiteRoleDefinition... roles) {
        return SiteRoleAssignment.newBuilder().setPrincipalId(member.getId()).setMember(member)
                .addAllRoles(List.of(roles)).build();
    }

    /** The role assignments of the library. */
    static Change acl(AclCompleteness completeness, SiteRoleAssignment... assignments) {
        return upsert(AccessLists.SITE_ACL, LIBRARY_ACL, SiteAcl.newBuilder()
                .setSecurable(SiteSecurable.newBuilder()
                        .setList(ListRef.newBuilder().setSiteId(SITE).setListId("library-1")))
                .addAllAssignments(List.of(assignments)).setCompleteness(completeness).build());
    }

    static Change group(int id, AclCompleteness completeness, SitePrincipal... members) {
        return upsert(AccessLists.SITE_GROUP, "site_group/" + SITE + "/" + id, SiteGroupMembers.newBuilder()
                .setSiteId(SITE).setGroup(SiteGroup.newBuilder().setId(id)).addAllMembers(List.of(members))
                .setCompleteness(completeness).build());
    }

    static Change admins(AclCompleteness completeness, SitePrincipal... admins) {
        return upsert(AccessLists.SITE_ADMINS, "site_admins/" + SITE, SiteAdmins.newBuilder().setSiteId(SITE)
                .addAllAdmins(List.of(admins)).setCompleteness(completeness).build());
    }

    /** The delete of a permission record. */
    static Change deleted(Change change) {
        return change.toBuilder().setOperation(ChangeOperation.CHANGE_OPERATION_DELETE)
                .setEntity(change.getEntity().toBuilder().clearPayload()).build();
    }

    private static Change upsert(String kind, String nativeId, Message payload) {
        return Change.newBuilder().setChangeId("c-" + nativeId)
                .setOperation(ChangeOperation.CHANGE_OPERATION_UPSERT)
                .setEntity(Entity.newBuilder().setRef(ref(kind, nativeId)).setPayload(Any.pack(payload)))
                .build();
    }

    private static EntityRef ref(String kind, String nativeId) {
        return EntityRef.newBuilder().setConnectorId("microsoft").setConnectionId(FakeIntegrationCore.CONNECTION)
                .setKind(kind).setNativeId(nativeId).build();
    }

    private static SiteRoleDefinition role(String name, int permissionsLow) {
        return SiteRoleDefinition.newBuilder().setName(name).setBasePermissionsLow(permissionsLow).build();
    }
}
