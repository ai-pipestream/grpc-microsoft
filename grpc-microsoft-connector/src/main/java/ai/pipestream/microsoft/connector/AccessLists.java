package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityAccess;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.EntraGroupOwner;
import ai.pipestream.microsoft.v1.EntraGroupOwners;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SitePrincipal;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import ai.pipestream.microsoft.v1.SiteSecurable;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import microsoft.graph.connectors.contracts.grpc.AccessControlEntry;
import microsoft.graph.connectors.contracts.grpc.AccessControlEntry.AclAccessType;
import microsoft.graph.connectors.contracts.grpc.AccessControlList;
import microsoft.graph.connectors.contracts.grpc.Principal;

/**
 * The access lists of the items of one run, made from the SharePoint
 * permissions the run reads: role assignments, SharePoint groups with their
 * members and site collection administrators. A run sends those of a site or
 * library before the items they apply to.
 *
 * <p>An item grants read to each Entra user and group that holds a
 * permission level with ViewListItems and OpenItems, to the members of each
 * SharePoint group that does, and to the site collection administrators. A
 * claim for the owners of an Entra group grants to each owner. Users and
 * groups go by their Entra object id, which the agent takes as it is; it
 * looks a sign-in name up in the directory, for which it needs
 * Directory.Read.All. What names
 * nobody in Entra grants nothing: Limited Access, the group of an
 * organization or anyone link, and claims such as Everyone.
 *
 * <p>Every item gets a list. One that grants nobody, or whose role
 * assignments were not read in full, denies everyone.
 */
final class AccessLists {

    /** The kind of a set of role assignments. */
    static final String SITE_ACL = "site_acl";
    /** The kind of a SharePoint group with its members. */
    static final String SITE_GROUP = "site_group";
    /** The kind of a site's collection administrators. */
    static final String SITE_ADMINS = "site_admins";
    /** The kinds a run has to send for the access lists of its items. */
    static final List<String> KINDS = List.of(SITE_ACL, SITE_GROUP, SITE_ADMINS);

    /** SharePoint's ViewListItems and OpenItems in the low half of a permission mask. */
    private static final int READ = 0x1 | 0x20;
    /** The scope of a sharing link for named people, in Graph's words. */
    private static final String NAMED_PEOPLE = "users";
    private static final String EVERYONE = "EVERYONE";

    /** The records of the run by their native ids; one that was deleted is not complete. */
    private final Map<String, SiteAcl> acls = new HashMap<>();
    private final Map<String, SiteGroupMembers> groups = new HashMap<>();
    private final Map<String, SiteAdmins> admins = new HashMap<>();
    /** The list made for a set of role assignments, by its native id. */
    private final Map<String, ItemAccess> made = new HashMap<>();

    /**
     * An item's access list.
     *
     * @param list the list; never without an entry
     * @param unknown what was not read and therefore grants nothing; empty when everything was
     */
    record ItemAccess(AccessControlList list, List<String> unknown) {

        /** Copies what was not read. */
        ItemAccess {
            unknown = List.copyOf(unknown);
        }

        /**
         * A list that denies everyone.
         *
         * @param unknown what was not read, so that nobody can be granted
         */
        static ItemAccess denied(String unknown) {
            return new ItemAccess(DENY_EVERYONE, List.of(unknown));
        }

        /** Whether the list denies everyone. */
        boolean deniesEveryone() {
            return list.equals(DENY_EVERYONE);
        }
    }

    /** The one entry of an item nobody may find. */
    private static final AccessControlList DENY_EVERYONE = AccessControlList.newBuilder()
            .addEntries(AccessControlEntry.newBuilder().setAccessType(AclAccessType.Deny)
                    .setPrincipal(Principal.newBuilder().setType(Principal.PrincipalType.Everyone).setValue(EVERYONE)
                            .setIdentitySource(Principal.IdentitySource.AzureActiveDirectory)
                            .setIdentityType(Principal.IdentityType.AadId)))
            .build();

    /**
     * Takes a permission record of the run.
     *
     * @param change a change of the run's frames; one of another kind is left alone
     * @throws IllegalArgumentException when its payload is not of its kind
     */
    void take(Change change) {
        EntityRef ref = change.getEntity().getRef();
        boolean deleted = change.getOperation() == ChangeOperation.CHANGE_OPERATION_DELETE;
        String id = ref.getNativeId();
        switch (ref.getKind()) {
            case SITE_ACL -> {
                acls.put(id, deleted ? SiteAcl.getDefaultInstance() : payload(change, SiteAcl.class));
                made.remove(id);
            }
            case SITE_GROUP -> {
                groups.put(id, deleted ? SiteGroupMembers.getDefaultInstance()
                        : payload(change, SiteGroupMembers.class));
                made.clear();
            }
            case SITE_ADMINS -> {
                admins.put(id, deleted ? SiteAdmins.getDefaultInstance() : payload(change, SiteAdmins.class));
                made.clear();
            }
            default -> {
            }
        }
    }

    private static <T extends Message> T payload(Change change, Class<T> type) {
        try {
            return change.getEntity().getPayload().unpack(type);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("change " + change.getChangeId() + " of "
                    + change.getEntity().getRef().getNativeId() + " carries a payload that is not a "
                    + type.getSimpleName(), e);
        }
    }

    /**
     * The access list of an item.
     *
     * @param item the item, as the run sent it
     * @return its list
     */
    ItemAccess of(Entity item) {
        EntityAccess access = item.getAccess();
        if (access.getCompleteness() != AclCompleteness.ACL_COMPLETENESS_COMPLETE) {
            return ItemAccess.denied("which role assignments apply to it");
        }
        if (access.getControlsCount() != 1 || !access.getControls(0).getKind().equals(SITE_ACL)) {
            return ItemAccess.denied("the one set of role assignments that applies to it");
        }
        String id = access.getControls(0).getNativeId();
        SiteAcl acl = acls.getOrDefault(id, SiteAcl.getDefaultInstance());
        if (acl.getCompleteness() != AclCompleteness.ACL_COMPLETENESS_COMPLETE) {
            return ItemAccess.denied("the role assignments " + id);
        }
        return made.computeIfAbsent(id, key -> new Readers(siteId(acl.getSecurable())).of(acl));
    }

    private static String siteId(SiteSecurable securable) {
        return switch (securable.getSecurableCase()) {
            case LIST -> securable.getList().getSiteId();
            case LIST_ITEM -> securable.getListItem().getSiteId();
            case SITE_ID, SECURABLE_NOT_SET -> securable.getSiteId();
        };
    }

    /** Whether a permission level of the assignment lets its holder list and open items. */
    private static boolean reads(SiteRoleAssignment assignment) {
        return assignment.getRolesList().stream().anyMatch(role -> (role.getBasePermissionsLow() & READ) == READ);
    }

    /** Gathers who may read under one set of role assignments. */
    private final class Readers {
        private final String siteId;
        /** The principals by their type and value, without regard to case. */
        private final Map<String, Principal> principals = new LinkedHashMap<>();
        private final List<String> unknown = new ArrayList<>();

        Readers(String siteId) {
            this.siteId = siteId;
        }

        ItemAccess of(SiteAcl acl) {
            acl.getAssignmentsList().stream().filter(AccessLists::reads).map(SiteRoleAssignment::getMember)
                    .forEach(this::holder);
            SiteAdmins site = admins.getOrDefault(SITE_ADMINS + "/" + siteId, SiteAdmins.getDefaultInstance());
            if (site.getCompleteness() == AclCompleteness.ACL_COMPLETENESS_COMPLETE) {
                site.getAdminsList().forEach(this::person);
            } else {
                unknown.add("the administrators of site " + siteId);
            }
            if (principals.isEmpty()) {
                return new ItemAccess(DENY_EVERYONE, unknown);
            }
            AccessControlList.Builder list = AccessControlList.newBuilder();
            principals.values().forEach(principal -> list.addEntries(AccessControlEntry.newBuilder()
                    .setAccessType(AclAccessType.Grant).setPrincipal(principal)));
            return new ItemAccess(list.build(), unknown);
        }

        /** The holder of a role: a SharePoint group stands for its members. */
        private void holder(SitePrincipal member) {
            switch (member.getPrincipalType()) {
                case SITE_PRINCIPAL_TYPE_SHAREPOINT_GROUP -> {
                    if (member.hasSharingLink() && !member.getSharingLink().getScope().equals(NAMED_PEOPLE)) {
                        return;
                    }
                    SiteGroupMembers group = groups.getOrDefault(SITE_GROUP + "/" + siteId + "/" + member.getId(),
                            SiteGroupMembers.getDefaultInstance());
                    if (group.getCompleteness() == AclCompleteness.ACL_COMPLETENESS_COMPLETE) {
                        group.getMembersList().forEach(this::person);
                    } else {
                        unknown.add("the members of group " + member.getId() + " of site " + siteId);
                    }
                }
                default -> person(member);
            }
        }

        /** A user or directory group; a SharePoint group cannot be a member of anything. */
        private void person(SitePrincipal member) {
            switch (member.getPrincipalType()) {
                case SITE_PRINCIPAL_TYPE_USER -> {
                    if (member.getDirectoryObjectId().isBlank() && !member.getUserPrincipalName().isBlank()) {
                        unknown.add("the Entra id of user " + member.getId() + " of site " + siteId);
                    }
                    user(member.getDirectoryObjectId());
                }
                case SITE_PRINCIPAL_TYPE_SECURITY_GROUP -> {
                    if (member.getDirectoryGroupOwners()) {
                        owners(member);
                    } else {
                        add(Principal.PrincipalType.Group, member.getDirectoryObjectId());
                    }
                }
                default -> {
                }
            }
        }

        private void owners(SitePrincipal claim) {
            EntraGroupOwners owners = claim.getGroupOwners();
            if (owners.getCompleteness() == AclCompleteness.ACL_COMPLETENESS_COMPLETE) {
                owners.getOwnersList().stream().filter(owner -> !owner.getUserPrincipalName().isBlank())
                        .map(EntraGroupOwner::getId).forEach(this::user);
            } else {
                unknown.add("the owners of Entra group " + claim.getDirectoryObjectId());
            }
        }

        private void user(String objectId) {
            add(Principal.PrincipalType.User, objectId);
        }

        private void add(Principal.PrincipalType type, String value) {
            if (value.isBlank()) {
                return;
            }
            principals.putIfAbsent(type + " " + value.toLowerCase(Locale.ROOT), Principal.newBuilder().setType(type)
                    .setValue(value).setIdentitySource(Principal.IdentitySource.AzureActiveDirectory)
                    .setIdentityType(Principal.IdentityType.AadId).build());
        }
    }
}
