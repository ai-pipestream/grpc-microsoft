package ai.pipestream.microsoft.connector;

import static ai.pipestream.microsoft.connector.SitePermissions.COMPLETE;
import static ai.pipestream.microsoft.connector.SitePermissions.EDIT;
import static ai.pipestream.microsoft.connector.SitePermissions.LIMITED;
import static ai.pipestream.microsoft.connector.SitePermissions.READ;
import static ai.pipestream.microsoft.connector.SitePermissions.UNAVAILABLE;
import static ai.pipestream.microsoft.connector.SitePermissions.acl;
import static ai.pipestream.microsoft.connector.SitePermissions.admins;
import static ai.pipestream.microsoft.connector.SitePermissions.deleted;
import static ai.pipestream.microsoft.connector.SitePermissions.entraGroup;
import static ai.pipestream.microsoft.connector.SitePermissions.entraGroupOwners;
import static ai.pipestream.microsoft.connector.SitePermissions.everyone;
import static ai.pipestream.microsoft.connector.SitePermissions.grant;
import static ai.pipestream.microsoft.connector.SitePermissions.group;
import static ai.pipestream.microsoft.connector.SitePermissions.linkGroup;
import static ai.pipestream.microsoft.connector.SitePermissions.siteGroup;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityAccess;
import ai.pipestream.microsoft.v1.Drive;
import com.google.protobuf.Any;
import java.util.List;
import microsoft.graph.connectors.contracts.grpc.AccessControlEntry;
import microsoft.graph.connectors.contracts.grpc.Principal;
import org.junit.jupiter.api.Test;

/** Who may read an item of the library, from the permission records of its site. */
class AccessListsTest {

    private static final String ENGINEERING = "11111111-1111-1111-1111-111111111111";
    private static final String NOBODY = "Deny Everyone AadId EVERYONE";
    private static final Entity ITEM = Entity.newBuilder().setAccess(SitePermissions.ofLibrary()).build();

    private static AccessLists.ItemAccess read(Change... records) {
        AccessLists lists = new AccessLists();
        List.of(records).forEach(lists::take);
        return lists.of(ITEM);
    }

    /** The entries of a list, short. */
    private static List<String> entries(AccessLists.ItemAccess access) {
        return access.list().getEntriesList().stream().map(AccessListsTest::text).toList();
    }

    private static String text(AccessControlEntry entry) {
        Principal principal = entry.getPrincipal();
        assertThat(principal.getIdentitySource()).isEqualTo(Principal.IdentitySource.AzureActiveDirectory);
        return entry.getAccessType() + " " + principal.getType() + " " + principal.getIdentityType() + " "
                + principal.getValue();
    }

    private static String granted(String name) {
        return "Grant User AadId " + SitePermissions.entraId(name);
    }

    @Test
    void usersAndEntraGroupsThatMayReadAreGranted() {
        AccessLists.ItemAccess access = read(admins(COMPLETE), acl(COMPLETE,
                grant(SitePermissions.user(1, "ada@contoso.com"), READ),
                grant(entraGroup(2, ENGINEERING), LIMITED, EDIT)));

        assertThat(entries(access)).containsExactly(granted("ada@contoso.com"), "Grant Group AadId " + ENGINEERING);
        assertThat(access.unknown()).isEmpty();
    }

    @Test
    void aUserWithoutAnEntraIdGrantsNothingAndIsNamed() {
        AccessLists.ItemAccess access = read(admins(COMPLETE), acl(COMPLETE,
                grant(SitePermissions.user(1, "ada@contoso.com"), READ),
                grant(SitePermissions.user(2, "gone@contoso.com").toBuilder().clearDirectoryObjectId().build(),
                        READ)));

        assertThat(entries(access)).containsExactly(granted("ada@contoso.com"));
        assertThat(access.unknown()).containsExactly("the Entra id of user 2 of site " + SitePermissions.SITE);
    }

    @Test
    void aSharePointGroupStandsForItsMembers() {
        AccessLists.ItemAccess access = read(
                group(5, COMPLETE, SitePermissions.user(1, "ada@contoso.com"), entraGroup(2, ENGINEERING)),
                group(6, COMPLETE, SitePermissions.user(3, "other@contoso.com")),
                admins(COMPLETE), acl(COMPLETE, grant(siteGroup(5), READ)));

        assertThat(entries(access)).containsExactly(granted("ada@contoso.com"), "Grant Group AadId " + ENGINEERING);
        assertThat(access.unknown()).isEmpty();
    }

    @Test
    void administratorsMayReadWhateverTheRoleAssignmentsSay() {
        AccessLists.ItemAccess access = read(
                admins(COMPLETE, SitePermissions.user(9, "admin@contoso.com"), entraGroup(2, ENGINEERING)),
                acl(COMPLETE));

        assertThat(entries(access)).containsExactly(granted("admin@contoso.com"), "Grant Group AadId " + ENGINEERING);
    }

    @Test
    void theOwnersClaimGrantsTheOwnersNotTheGroup() {
        AccessLists.ItemAccess access = read(admins(COMPLETE), acl(COMPLETE,
                grant(entraGroupOwners(2, ENGINEERING, COMPLETE, "owner@contoso.com", ""), READ)));

        assertThat(entries(access)).as("an owner without a user principal name is an application")
                .containsExactly(granted("owner@contoso.com"));
        assertThat(access.unknown()).isEmpty();
    }

    @Test
    void ownersThatWereNotReadGrantNothingAndAreNamed() {
        AccessLists.ItemAccess access = read(admins(COMPLETE), acl(COMPLETE,
                grant(SitePermissions.user(1, "ada@contoso.com"), READ),
                grant(entraGroupOwners(2, ENGINEERING, UNAVAILABLE), READ)));

        assertThat(entries(access)).containsExactly(granted("ada@contoso.com"));
        assertThat(access.unknown()).containsExactly("the owners of Entra group " + ENGINEERING);
    }

    @Test
    void someoneNamedTwiceIsGrantedOnce() {
        AccessLists.ItemAccess access = read(group(5, COMPLETE, SitePermissions.user(1, "Ada@Contoso.com")),
                admins(COMPLETE, SitePermissions.user(1, "ada@contoso.com")), acl(COMPLETE,
                        grant(siteGroup(5), READ), grant(SitePermissions.user(1, "ada@contoso.com"), READ)));

        assertThat(entries(access)).containsExactly(granted("Ada@Contoso.com"));
    }

    @Test
    void ofTheSharingLinksOnlyThoseForNamedPeopleGrant() {
        AccessLists.ItemAccess access = read(
                group(20, COMPLETE, SitePermissions.user(1, "invited@contoso.com")),
                group(21, COMPLETE, SitePermissions.user(2, "colleague@contoso.com")),
                group(22, COMPLETE, SitePermissions.user(3, "visitor@contoso.com")),
                group(23, COMPLETE, SitePermissions.user(4, "unknown@contoso.com")),
                admins(COMPLETE), acl(COMPLETE,
                        grant(linkGroup(20, "Flexible", "users"), READ),
                        grant(linkGroup(21, "OrganizationView", "organization"), READ),
                        grant(linkGroup(22, "AnonymousView", "anonymous"), READ),
                        grant(linkGroup(23, "New", ""), READ)));

        assertThat(entries(access)).containsExactly(granted("invited@contoso.com"));
        assertThat(access.unknown()).isEmpty();
    }

    @Test
    void whatNamesNobodyInEntraGrantsNothing() {
        AccessLists.ItemAccess access = read(admins(COMPLETE), acl(COMPLETE,
                grant(everyone(2), READ),
                grant(SitePermissions.user(3, ""), READ),
                grant(SitePermissions.user(4, "limited@contoso.com"), LIMITED),
                grant(SitePermissions.user(5, "none@contoso.com"))));

        assertThat(entries(access)).containsExactly(NOBODY);
        assertThat(access.unknown()).isEmpty();
    }

    @Test
    void aGroupWhoseMembersWereNotReadGrantsNothingAndIsNamed() {
        Change permissions = acl(COMPLETE, grant(SitePermissions.user(1, "ada@contoso.com"), READ),
                grant(siteGroup(5), READ));

        for (AccessLists.ItemAccess access : List.of(read(admins(COMPLETE), permissions),
                read(group(5, UNAVAILABLE, SitePermissions.user(2, "maybe@contoso.com")), admins(COMPLETE),
                        permissions))) {
            assertThat(entries(access)).containsExactly(granted("ada@contoso.com"));
            assertThat(access.unknown())
                    .containsExactly("the members of group 5 of site " + SitePermissions.SITE);
        }
    }

    @Test
    void administratorsThatWereNotReadAreNamed() {
        AccessLists.ItemAccess access = read(
                admins(UNAVAILABLE), acl(COMPLETE, grant(SitePermissions.user(1, "ada@contoso.com"), READ)));

        assertThat(entries(access)).containsExactly(granted("ada@contoso.com"));
        assertThat(access.unknown()).containsExactly("the administrators of site " + SitePermissions.SITE);
    }

    @Test
    void roleAssignmentsThatWereNotReadInFullDenyEveryone() {
        Change admin = admins(COMPLETE, SitePermissions.user(9, "admin@contoso.com"));
        Change ada = acl(UNAVAILABLE, grant(SitePermissions.user(1, "ada@contoso.com"), READ));

        for (AccessLists.ItemAccess access : List.of(read(admin), read(admin, ada),
                read(admin, acl(COMPLETE, grant(SitePermissions.user(1, "ada@contoso.com"), READ)), deleted(ada)))) {
            assertThat(entries(access)).containsExactly(NOBODY);
            assertThat(access.unknown()).containsExactly("the role assignments " + SitePermissions.LIBRARY_ACL);
        }
    }

    @Test
    void anItemWhosePermissionsAreNotKnownDeniesEveryone() {
        AccessLists lists = new AccessLists();
        SitePermissions.readable().forEach(lists::take);
        EntityAccess library = SitePermissions.ofLibrary();

        for (EntityAccess access : List.of(EntityAccess.getDefaultInstance(),
                EntityAccess.newBuilder().setCompleteness(COMPLETE).build(),
                library.toBuilder().setCompleteness(UNAVAILABLE).build(),
                library.toBuilder().addControls(library.getControls(0)).build())) {
            AccessLists.ItemAccess read = lists.of(Entity.newBuilder().setAccess(access).build());
            assertThat(entries(read)).containsExactly(NOBODY);
            assertThat(read.unknown()).hasSize(1);
        }
    }

    @Test
    void aLaterRecordReplacesAnEarlierOne() {
        AccessLists lists = new AccessLists();
        lists.take(group(5, COMPLETE, SitePermissions.user(1, "ada@contoso.com")));
        lists.take(admins(COMPLETE));
        lists.take(acl(COMPLETE, grant(siteGroup(5), READ)));
        assertThat(entries(lists.of(ITEM))).containsExactly(granted("ada@contoso.com"));

        lists.take(group(5, COMPLETE, SitePermissions.user(2, "bob@contoso.com")));
        assertThat(entries(lists.of(ITEM))).containsExactly(granted("bob@contoso.com"));

        lists.take(acl(COMPLETE));
        assertThat(entries(lists.of(ITEM))).containsExactly(NOBODY);
    }

    @Test
    void aRecordThatIsNotOfItsKindIsRefused() {
        Change acl = acl(COMPLETE);
        Change wrong = acl.toBuilder().setEntity(acl.getEntity().toBuilder()
                .setPayload(Any.pack(Drive.getDefaultInstance()))).build();

        assertThatThrownBy(() -> new AccessLists().take(wrong)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SiteAcl").hasMessageContaining(SitePermissions.LIBRARY_ACL);
    }
}
