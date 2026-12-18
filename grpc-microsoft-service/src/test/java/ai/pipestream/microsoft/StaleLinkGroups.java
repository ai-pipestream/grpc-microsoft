package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ListSiteGroupMembersRequest;
import ai.pipestream.microsoft.v1.ListSiteGroupsRequest;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.SiteGroup;
import ai.pipestream.microsoft.v1.SitePrincipalType;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Finds the groups of sharing links that nothing on a site uses any more. */
final class StaleLinkGroups {

    private StaleLinkGroups() {
    }

    /**
     * The group of one sharing link.
     *
     * @param group the group
     * @param members how many members it has
     * @param granted whether a role assignment set of the site names it
     */
    record Finding(SiteGroup group, int members, boolean granted) {

        /** Whether the group has no member and holds nothing on the site. */
        boolean stale() {
            return members == 0 && !granted;
        }
    }

    /**
     * Reads the site's link groups, their members and every role assignment set a
     * full pass with security emits.
     *
     * @param service the service, for the pass
     * @param stub the service's stub
     * @param siteId the site
     * @return one finding for each link group, by group id
     */
    static List<Finding> find(MicrosoftGrpcService service, MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub,
            String siteId) {
        List<SiteGroup> groups = new ArrayList<>();
        stub.listSiteGroups(ListSiteGroupsRequest.newBuilder().setSiteId(siteId).build())
                .forEachRemaining(response -> groups.add(response.getGroup()));
        Map<Integer, Integer> members = new TreeMap<>();
        for (SiteGroup group : groups) {
            if (group.hasSharingLink()) {
                int[] count = {0};
                stub.listSiteGroupMembers(ListSiteGroupMembersRequest.newBuilder().setSiteId(siteId)
                        .setGroupId(group.getId()).build()).forEachRemaining(response -> count[0]++);
                members.put(group.getId(), count[0]);
            }
        }
        List<MicrosoftEntity> entities = CrawlPasses.run(service, CrawlPasses.request().sites(siteId).lists()
                .include(DriveItemInclude.getDefaultInstance()).security()).changes().stream()
                .map(MicrosoftChange::getEntity).toList();
        return classify(groups, members, granted(entities));
    }

    /**
     * Ids of the SharePoint groups the role assignment sets among these entities name.
     *
     * @param entities what a pass with security emitted
     * @return the group ids
     */
    static Set<Integer> granted(List<MicrosoftEntity> entities) {
        Set<Integer> ids = new HashSet<>();
        for (MicrosoftEntity entity : entities) {
            if (entity.hasSiteAcl()) {
                for (SiteRoleAssignment assignment : entity.getSiteAcl().getAssignmentsList()) {
                    if (assignment.getMember().getPrincipalType()
                            == SitePrincipalType.SITE_PRINCIPAL_TYPE_SHAREPOINT_GROUP) {
                        ids.add(assignment.getMember().getId());
                    }
                }
            }
        }
        return ids;
    }

    /**
     * One finding for each link group among the site's groups.
     *
     * @param groups the site's groups
     * @param members member count of each link group, by group id
     * @param granted ids of the groups a role assignment set names
     * @return the findings, by group id
     */
    static List<Finding> classify(List<SiteGroup> groups, Map<Integer, Integer> members,
            Set<Integer> granted) {
        List<Finding> findings = new ArrayList<>();
        for (SiteGroup group : groups) {
            if (group.hasSharingLink()) {
                Integer count = members.get(group.getId());
                if (count == null) {
                    throw new IllegalArgumentException("no member count for group " + group.getId());
                }
                findings.add(new Finding(group, count, granted.contains(group.getId())));
            }
        }
        findings.sort(Comparator.comparingInt(finding -> finding.group().getId()));
        return findings;
    }
}
