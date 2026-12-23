package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.EntraGroupOwners;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SitePrincipal;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Passes that follow access, over the recorded security passes: once Graph
 * and the site's change log report no change, only a change of who can read
 * brings an item back.
 */
class MicrosoftFollowedAccessTest {

    private static final String VISITORS = "/_api/web/sitegroups/getbyid(4)/users";
    private static final String ADMINS = "/_api/web/siteusers?";

    private RecordedGraph graph;
    /** The one file that has role assignments of its own. */
    private String shared;
    private String sharedAssignments;
    /** The cursors of the last pass. */
    private List<ScopeCursor> cursors;

    @BeforeEach
    void settle() throws Exception {
        graph = new RecordedGraph("security-pass", "security-pass-resumed");
        JsonNode file = graph.driveItem("shared.txt");
        shared = graph.driveId() + "/" + file.path("id").asText();
        sharedAssignments = "/items(" + file.path("sharepointIds").path("listItemId").asText() + ")/roleassignments";
        cursors = List.of();
        RecordedGraph.Pass first = follow();
        assertThat(first.completed().getFull()).isTrue();
        follow();
        graph.settle();
        graph.serveItem(file);
        assertThat(follow().changed("drive_item")).isEmpty();
    }

    private static ExtractOptions options(boolean follow) {
        return ExtractOptions.newBuilder().setFollowAccess(follow)
                .setItemInclude(DriveItemInclude.getDefaultInstance()).build();
    }

    private RecordedGraph.Pass follow() throws InterruptedException {
        return pass(true);
    }

    /** A pass from the cursors of the last one, which must read everything. */
    private RecordedGraph.Pass pass(boolean follow) throws InterruptedException {
        RecordedGraph.Pass pass = graph.extract(ExtractRequest.newBuilder().setIncludeSecurity(true)
                .setConnection(ConnectionContext.newBuilder().setConnectionId("conn-1"))
                .addAllSince(cursors).build(), options(follow));
        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).isEmpty();
        cursors = pass.cursors();
        return pass;
    }

    private CrawlCursor driveCursor() {
        return cursors.stream().filter(cursor -> cursor.getScope().getKind().equals("drive"))
                .map(cursor -> CrawlCursors.decode(cursor.getCursor(), "https://graph.microsoft.com/v1.0"))
                .findFirst().orElseThrow();
    }

    private static ArrayNode values(ObjectNode body) {
        return (ArrayNode) body.path("value");
    }

    /** Adds a user to what an answer lists, copied from another answer's user. */
    private static void addUser(ObjectNode body, String name) {
        values(body).addObject().put("Id", 77).put("LoginName", "i:0#.f|membership|" + name).put("Title", name)
                .put("PrincipalType", 1).put("UserPrincipalName", name);
    }

    private static ObjectNode assignment(ObjectNode body, int principalId) {
        return StreamSupport.stream(values(body).spliterator(), false)
                .filter(node -> node.path("PrincipalId").asInt() == principalId)
                .map(ObjectNode.class::cast).findFirst().orElseThrow();
    }

    @Test
    void aGrantOnOneFileBringsThatFileBackOnce() throws Exception {
        graph.edit(sharedAssignments, body -> {
            ObjectNode granted = assignment(body, 4).deepCopy().put("PrincipalId", 77);
            ((ObjectNode) granted.path("Member")).put("Id", 77).put("PrincipalType", 1)
                    .put("LoginName", "i:0#.f|membership|new@example.invalid");
            values(body).add(granted);
        });

        assertThat(follow().changed("drive_item")).containsExactly(shared);
        assertThat(follow().changed("drive_item")).isEmpty();
    }

    @Test
    void limitedAccessToTheLibraryBringsNothingBack() throws Exception {
        graph.edit("/_api/web/lists(guid'" + graph.driveItem("shared.txt").path("sharepointIds").path("listId").asText()
                + "')/roleassignments", body -> {
                    ObjectNode limited = assignment(body, 6).deepCopy().put("PrincipalId", 77);
                    assertThat(limited.path("RoleDefinitionBindings").path(0).path("Name").asText())
                            .isEqualTo("Limited Access");
                    ((ObjectNode) limited.path("Member")).put("Id", 77)
                            .put("LoginName", "i:0#.f|membership|new@example.invalid");
                    values(body).add(limited);
                });

        assertThat(follow().changed("drive_item")).isEmpty();
    }

    @Test
    void aRemovedGrantBringsTheFileBack() throws Exception {
        graph.edit(sharedAssignments, body -> values(body).removeIf(node -> node.path("PrincipalId").asInt() == 4));

        assertThat(follow().changed("drive_item")).containsExactly(shared);
    }

    @Test
    void aNewMemberOfAGroupTheLibraryNamesBringsEveryItemBack() throws Exception {
        graph.edit(VISITORS, body -> addUser(body, "new@example.invalid"));

        RecordedGraph.Pass pass = follow();

        assertThat(pass.markers().get("drive/" + graph.driveId()).getEnumeratedKindsList())
                .as("the library was swept in full").containsExactly("drive_item");
        assertThat(pass.changed("drive_item")).contains(shared).hasSizeGreaterThan(1);
        assertThat(follow().changed("drive_item")).isEmpty();
    }

    @Test
    void aFileDeletedMeanwhileIsReportedWhenEveryItemComesBack() throws Exception {
        graph.edit(VISITORS, body -> addUser(body, "new@example.invalid"));
        JsonNode gone = graph.driveItem("copy.txt");
        graph.delete(gone);

        RecordedGraph.Pass pass = follow();

        assertThat(pass.changes()).filteredOn(change ->
                        change.getOperation() == ChangeOperation.CHANGE_OPERATION_DELETE)
                .extracting(change -> change.getEntity().getRef().getNativeId())
                .containsExactly(graph.driveId() + "/" + gone.path("id").asText());
        assertThat(pass.changed("drive_item")).contains(shared);
    }

    @Test
    void anotherAdministratorBringsEveryItemBack() throws Exception {
        graph.edit(ADMINS, body -> addUser(body, "admin@example.invalid"));

        assertThat(follow().changed("drive_item")).contains(shared).hasSizeGreaterThan(1);
    }

    @Test
    void roleAssignmentsThatCannotBeReadBringTheFileBackAndAgainOnceTheyCan() throws Exception {
        graph.fault(sharedAssignments, RecordedGraph.FORBIDDEN, 1);

        RecordedGraph.Pass refused = follow();
        assertThat(refused.changed("drive_item")).containsExactly(shared);
        assertThat(acl(refused).getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);

        RecordedGraph.Pass read = follow();
        assertThat(read.changed("drive_item")).containsExactly(shared);
        assertThat(acl(read).getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
    }

    @Test
    void aFileThatLosesItsOwnRoleAssignmentsIsFoundWithoutTheChangeLogToo() throws Exception {
        graph.fault("/getchanges", RecordedGraph.FORBIDDEN, Integer.MAX_VALUE);
        graph.edit("/items?$select=Id,HasUniqueRoleAssignments", body -> values(body).forEach(
                node -> ((ObjectNode) node).put("HasUniqueRoleAssignments", false)));

        assertThat(follow().changed("drive_item")).contains(shared).hasSizeGreaterThan(1);
    }

    @Test
    void theOwnersOfAGroupAreNamedAndFollowed() throws Exception {
        String group = "00000000-0000-4000-8000-000000000057";
        graph.serve("/groups/" + group + "/owners?$select=id,userPrincipalName", "list-group-owners",
                "/groups/" + group + "/owners");
        graph.edit(sharedAssignments, body -> {
            ObjectNode owners = assignment(body, 4).deepCopy().put("PrincipalId", 78);
            ((ObjectNode) owners.path("Member")).put("Id", 78).put("PrincipalType", 4)
                    .put("LoginName", "c:0o.c|federateddirectoryclaimprovider|" + group + "_o");
            values(body).add(owners);
        });

        RecordedGraph.Pass named = follow();

        assertThat(named.changed("drive_item")).containsExactly(shared);
        assertThat(owners(named).getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        assertThat(owners(named).getOwnersList()).singleElement()
                .satisfies(owner -> assertThat(owner.getUserPrincipalName()).isEqualTo("email-1@example.invalid"));

        graph.edit("/groups/" + group + "/owners", body -> values(body).removeAll());
        RecordedGraph.Pass gone = follow();
        assertThat(gone.changed("drive_item")).containsExactly(shared);
        assertThat(owners(gone).getOwnersList()).isEmpty();

        graph.fault("/groups/" + group + "/owners", RecordedGraph.FORBIDDEN, Integer.MAX_VALUE);
        RecordedGraph.Pass refused = follow();
        assertThat(refused.changed("drive_item")).containsExactly(shared);
        assertThat(owners(refused).getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE);
        assertThat(acl(refused).getCompleteness()).as("the role assignments themselves were read")
                .isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
    }

    @Test
    void aPassThatDoesNotFollowAccessLeavesNoReadersAndTheNextThatDoesSweepsInFull() throws Exception {
        assertThat(driveCursor().getItemReadersMap()).containsOnlyKeys(graph.driveId());
        graph.edit(sharedAssignments, body -> values(body).removeIf(node -> node.path("PrincipalId").asInt() == 4));

        assertThat(pass(false).changed("drive_item")).isEmpty();
        assertThat(driveCursor().getItemReadersMap()).isEmpty();

        assertThat(follow().changed("drive_item")).contains(shared).hasSizeGreaterThan(1);
        assertThat(driveCursor().getItemReadersMap()).containsOnlyKeys(graph.driveId());
    }

    /** The role assignments of the shared file a pass sent. */
    private SiteAcl acl(RecordedGraph.Pass pass) {
        return pass.changes().stream().filter(change -> change.getEntity().getRef().getKind().equals("site_acl"))
                .map(change -> {
                    try {
                        return change.getEntity().getPayload().unpack(SiteAcl.class);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                })
                .filter(acl -> acl.getSecurable().hasListItem()).findFirst().orElseThrow();
    }

    private EntraGroupOwners owners(RecordedGraph.Pass pass) {
        return acl(pass).getAssignmentsList().stream().map(SiteRoleAssignment::getMember)
                .filter(SitePrincipal::getDirectoryGroupOwners).map(SitePrincipal::getGroupOwners)
                .findFirst().orElseThrow();
    }
}
