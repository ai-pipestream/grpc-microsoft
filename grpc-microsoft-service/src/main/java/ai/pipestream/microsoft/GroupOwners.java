package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.microsoft.v1.EntraGroupOwner;
import ai.pipestream.microsoft.v1.EntraGroupOwners;
import ai.pipestream.microsoft.v1.SitePrincipal;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Names the owners of the Entra groups whose owners a SharePoint claim stands
 * for. Reads each group once.
 */
final class GroupOwners {

    private static final int NOT_FOUND = 404;

    private final GraphPager pager;
    private final Map<String, EntraGroupOwners> read = new HashMap<>();

    /**
     * Creates the reader of one pass or call.
     *
     * @param pager lists the owners
     */
    GroupOwners(GraphPager pager) {
        this.pager = pager;
    }

    /**
     * Adds the owners to a principal that stands for them.
     *
     * @param principal a principal of a site
     * @return the principal; unchanged when it stands for no group's owners
     * @throws IOException when Graph cannot be reached
     * @throws InterruptedException when the calling thread is interrupted
     */
    SitePrincipal name(SitePrincipal principal) throws IOException, InterruptedException {
        return principal.getDirectoryGroupOwners()
                ? principal.toBuilder().setGroupOwners(of(principal.getDirectoryObjectId())).build() : principal;
    }

    private EntraGroupOwners of(String groupId) throws IOException, InterruptedException {
        EntraGroupOwners known = read.get(groupId);
        if (known == null) {
            known = list(groupId);
            read.put(groupId, known);
        }
        return known;
    }

    private EntraGroupOwners list(String groupId) throws IOException, InterruptedException {
        EntraGroupOwners.Builder owners = EntraGroupOwners.newBuilder()
                .setCompleteness(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        String route = DirectoryWriter.group(groupId) + "/owners";
        try {
            pager.forEach(List.of(route + "?$select=id,userPrincipalName", route), Map.of(), node -> {
                owners.addOwners(EntraGroupOwner.newBuilder().setId(node.path("id").asString(""))
                        .setUserPrincipalName(node.path("userPrincipalName").asString("")));
                return true;
            });
        } catch (GraphClient.GraphApiException e) {
            owners.clearOwners();
            if (e.status() != NOT_FOUND) {
                owners.setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);
            }
        }
        return owners.build();
    }
}
