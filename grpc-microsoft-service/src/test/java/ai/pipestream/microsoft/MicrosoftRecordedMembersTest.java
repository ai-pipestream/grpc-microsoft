package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.microsoft.v1.ExtractOptions;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Passes over the members of a group as Graph answered them, with one member
 * on each page of the list and the delta of that group alone.
 */
class MicrosoftRecordedMembersTest {

    private static final String PAGES = "group-members-pages";
    private static final String DELTA = "group-members-delta";
    private static final String REMOVED = "group-members-delta-removed";
    private static final String GROUPS = "/groups/";
    private static final String KIND = "group_member";
    /** Graph shows a change on one of the next rounds of a delta. */
    private static final int ROUNDS = 60;

    private RecordedGraph graph;
    private String groupId;
    private JsonNode firstPage;

    @BeforeEach
    void record() throws IOException {
        graph = new RecordedGraph(PAGES, DELTA, REMOVED);
        String list = graph.recorded(PAGES).getFirst();
        groupId = list.substring(list.indexOf(GROUPS) + GROUPS.length(), list.indexOf("/members"));
        graph.serve("/groups/delta?$select=members", DELTA,
                "/groups/delta?$select=members&$filter=id%20eq%20'" + groupId + "'");
        firstPage = graph.serve(GROUPS + groupId + "/members?$top=999", PAGES, GROUPS + groupId + "/members?$top=1");
    }

    private RecordedGraph.Pass pass(RecordedGraph.Pass after) throws InterruptedException {
        ExtractRequest.Builder request = ExtractRequest.newBuilder().addKinds(KIND)
                .setConnection(ConnectionContext.newBuilder().setConnectionId("conn-1"));
        if (after != null) {
            request.addAllSince(after.completed().getCursorsList());
        }
        RecordedGraph.Pass pass = graph.extract(request.build(), ExtractOptions.getDefaultInstance());
        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).isEmpty();
        return pass;
    }

    @Test
    void theMembersOnEveryPageAreSentAndCounted() throws Exception {
        assertThat(firstPage.path("value")).hasSize(1);
        assertThat(firstPage.path("@odata.nextLink").asText()).isNotEmpty();

        RecordedGraph.Pass pass = pass(null);

        assertThat(graph.requests()).filteredOn(url -> url.contains(GROUPS + groupId + "/members?"))
                .hasSizeGreaterThan(1);
        assertThat(pass.changes()).hasSize(2)
                .allSatisfy(change -> {
                    assertThat(change.getOperation()).isEqualTo(ChangeOperation.CHANGE_OPERATION_UPSERT);
                    assertThat(change.getEntity().getScope().getNativeId()).isEqualTo(groupId);
                });
        assertThat(pass.changed(KIND)).doesNotHaveDuplicates()
                .contains(member(firstPage.path("value").path(0).path("id").asText()));
        assertThat(pass.markers().get("group/" + groupId).getEntityCountsMap()).containsExactly(Map.entry(KIND, 2L));
    }

    @Test
    void aMemberTheDeltaMarksAsRemovedIsDeletedWhileTheListStillHoldsIt() throws Exception {
        RecordedGraph.Pass pass = pass(null);
        List<String> before = pass.changed(KIND);
        for (int round = 1; round <= ROUNDS && pass.changes().stream().noneMatch(this::deleted); round++) {
            pass = pass(pass);
        }

        assertThat(pass.changes()).filteredOn(this::deleted).singleElement()
                .satisfies(change -> assertThat(before).contains(change.getEntity().getRef().getNativeId()));
        assertThat(pass.changes()).filteredOn(change -> !deleted(change)).singleElement()
                .satisfies(change -> assertThat(before).contains(change.getEntity().getRef().getNativeId()));
        assertThat(pass.changed(KIND)).containsExactlyInAnyOrderElementsOf(before);
        assertThat(pass.markers().get("group/" + groupId).getEntityCountsMap()).containsExactly(Map.entry(KIND, 1L));
    }

    private boolean deleted(Change change) {
        return change.getOperation() == ChangeOperation.CHANGE_OPERATION_DELETE;
    }

    private String member(String memberId) {
        return MicrosoftEntityIds.groupMember(groupId, memberId);
    }
}
