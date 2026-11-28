package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteGroup;
import ai.pipestream.microsoft.v1.SitePrincipal;
import ai.pipestream.microsoft.v1.SitePrincipalType;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import ai.pipestream.microsoft.v1.SiteSharingLinkGroup;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StaleLinkGroupsTest {

    private static SiteGroup link(int id) {
        return SiteGroup.newBuilder().setId(id).setTitle("SharingLinks.i-" + id + ".OrganizationView.s-" + id)
                .setSharingLink(SiteSharingLinkGroup.newBuilder().setItemUniqueId("i-" + id)
                        .setKind("OrganizationView").setShareId("s-" + id).setScope("organization"))
                .build();
    }

    private static MicrosoftEntity acl(SitePrincipalType type, int... memberIds) {
        SiteAcl.Builder acl = SiteAcl.newBuilder();
        for (int id : memberIds) {
            acl.addAssignments(SiteRoleAssignment.newBuilder()
                    .setMember(SitePrincipal.newBuilder().setId(id).setPrincipalType(type)));
        }
        return MicrosoftEntity.newBuilder().setSiteAcl(acl).build();
    }

    @Test
    void aLinkGroupIsStaleOnlyWithNoMemberAndNoRoleAssignment() {
        SiteGroup owners = SiteGroup.newBuilder().setId(3).setTitle("Owners").build();
        Set<Integer> granted = StaleLinkGroups.granted(List.of(
                acl(SitePrincipalType.SITE_PRINCIPAL_TYPE_SHAREPOINT_GROUP, 3, 12),
                acl(SitePrincipalType.SITE_PRINCIPAL_TYPE_USER, 10, 11),
                MicrosoftEntity.getDefaultInstance()));
        assertThat(granted).as("a user with the id of a group is not that group").containsExactlyInAnyOrder(3, 12);

        List<StaleLinkGroups.Finding> findings = StaleLinkGroups.classify(
                List.of(link(13), owners, link(12), link(11), link(10)),
                Map.of(10, 0, 11, 1, 12, 0, 13, 2), granted);

        assertThat(findings).extracting(finding -> finding.group().getId()).containsExactly(10, 11, 12, 13);
        assertThat(findings).filteredOn(StaleLinkGroups.Finding::stale)
                .extracting(finding -> finding.group().getId())
                .as("11 has a member, 12 holds a level, 13 has both").containsExactly(10);
    }

    @Test
    void aLinkGroupWithoutAMemberCountIsRefused() {
        assertThatThrownBy(() -> StaleLinkGroups.classify(List.of(link(10)), Map.of(), Set.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("10");
    }
}
