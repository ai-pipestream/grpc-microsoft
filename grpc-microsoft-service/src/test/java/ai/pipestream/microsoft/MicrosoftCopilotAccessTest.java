package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.StreamSupport;
import microsoft.graph.connectors.contracts.grpc.ContentItem;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Crawls through the Copilot adapter, the core and the connector over the
 * recorded security passes: every item carries who may read it, and a change
 * of who may brings it back. {@code MicrosoftCopilotAccessIT} does the same
 * on the real site.
 */
class MicrosoftCopilotAccessTest {

    private static final int VISITORS = 4;
    private static final String VISITORS_ROUTE = "/_api/web/sitegroups/getbyid(" + VISITORS + ")/users";
    private static final String GROUP = "22222222-2222-2222-2222-222222222222";

    private RecordedGraph graph;
    private CorePasses core;
    private CopilotAgent agent;
    /** The one file that has role assignments of its own, and the route they are read from. */
    private String shared;
    private String sharedAssignments;
    private String admin;

    @BeforeEach
    void start() throws Exception {
        graph = new RecordedGraph("security-pass", "security-pass-resumed");
        JsonNode file = graph.driveItem("shared.txt");
        shared = graph.driveId() + "/" + file.path("id").asText();
        sharedAssignments = "/items(" + file.path("sharepointIds").path("listItemId").asText() + ")/roleassignments";
        graph.edit("/_api/web/siteusers?", body ->
                admin = body.path("value").path(0).path("AadObjectId").path("NameId").asText());
        core = CorePasses.over(graph);
        agent = new CopilotAgent(TestTransport.PLAINTEXT, core.target(), CorePasses.CONNECTION);
    }

    @AfterEach
    void stop() {
        agent.close();
        core.close();
    }

    private static Map<String, List<String>> readers(List<IncrementalCrawlStreamBit> bits) {
        Map<String, List<String>> readers = new TreeMap<>();
        bits.stream().filter(bit -> bit.getCrawlItem().hasContentItem()).forEach(bit -> readers.put(
                bit.getCrawlItem().getItemId(), CopilotAgent.readers(bit.getCrawlItem().getContentItem())));
        return readers;
    }

    private CrawlCheckpoint full() {
        List<CrawlStreamBit> bits = agent.crawl(CopilotAgent.SECRET, CorePasses.CONNECTION);
        assertThat(bits.getLast().getStatus().getResult()).as("%s", bits.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        return CopilotAgent.stored(bits);
    }

    private List<IncrementalCrawlStreamBit> since(CrawlCheckpoint checkpoint) {
        List<IncrementalCrawlStreamBit> bits = agent.crawlSince(checkpoint, CorePasses.CONNECTION);
        assertThat(bits.getLast().getStatus().getResult()).as("%s", bits.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        return bits;
    }

    /** A checkpoint after which nothing changes any more unless a test changes it. */
    private CrawlCheckpoint settled() {
        CrawlCheckpoint full = full();
        CrawlCheckpoint checkpoint = CopilotAgent.stored(since(full), full);
        graph.settle();
        graph.serveItem(graph.driveItem("shared.txt"));
        List<IncrementalCrawlStreamBit> quiet = since(checkpoint);
        assertThat(quiet).hasSize(1);
        return CopilotAgent.stored(quiet, checkpoint);
    }

    private static Consumer<ObjectNode> addGroup(String objectId) {
        return body -> ((ArrayNode) body.path("value")).addObject().put("Id", 77).put("PrincipalType", 4)
                .put("LoginName", "c:0o.c|federateddirectoryclaimprovider|" + objectId).put("Title", "Team");
    }

    @Test
    void everyItemOfAFullCrawlCarriesItsReaders() {
        graph.edit(VISITORS_ROUTE, addGroup(GROUP));

        List<CrawlStreamBit> bits = agent.crawl(CopilotAgent.SECRET, CorePasses.CONNECTION);

        assertThat(bits.getLast().getStatus().getResult()).as("%s", bits.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        assertThat(bits.getLast().getStatus().getStatusMessage()).doesNotContain("readers");
        assertThat(admin).isNotBlank();
        List<ContentItem> items = bits.stream().filter(CrawlStreamBit::hasCrawlItem)
                .map(bit -> bit.getCrawlItem().getContentItem()).toList();
        assertThat(items).hasSizeGreaterThan(1).allSatisfy(item -> assertThat(CopilotAgent.readers(item))
                .contains("Grant User " + admin, "Grant Group " + GROUP));
    }

    @Test
    void aGrantAndItsRemovalReachTheNextCrawls() {
        CrawlCheckpoint checkpoint = settled();
        graph.edit(sharedAssignments, body -> {
            ObjectNode granted = StreamSupport.stream(body.path("value").spliterator(), false)
                    .filter(node -> node.path("PrincipalId").asInt() == VISITORS).findFirst().orElseThrow()
                    .deepCopy();
            granted.put("PrincipalId", 77);
            ((ObjectNode) granted.path("Member")).put("Id", 77).put("PrincipalType", 4)
                    .put("LoginName", "c:0o.c|federateddirectoryclaimprovider|" + GROUP);
            ((ArrayNode) body.path("value")).add(granted);
        });

        List<IncrementalCrawlStreamBit> granted = since(checkpoint);

        assertThat(readers(granted)).containsOnlyKeys(shared);
        assertThat(readers(granted).get(shared)).contains("Grant User " + admin, "Grant Group " + GROUP);

        graph.edit(sharedAssignments, body -> ((ArrayNode) body.path("value"))
                .removeIf(node -> node.path("PrincipalId").asInt() == 77));

        CrawlCheckpoint afterGrant = CopilotAgent.stored(granted, checkpoint);
        List<IncrementalCrawlStreamBit> removed = since(afterGrant);

        assertThat(readers(removed)).containsOnlyKeys(shared);
        assertThat(readers(removed).get(shared)).contains("Grant User " + admin)
                .doesNotContain("Grant Group " + GROUP);
        assertThat(since(CopilotAgent.stored(removed, afterGrant))).as("nothing changed since").hasSize(1);
    }

    @Test
    void aNewMemberOfAGroupBringsBackEveryItemItMayRead() {
        CrawlCheckpoint checkpoint = settled();
        graph.edit(VISITORS_ROUTE, addGroup(GROUP));

        List<IncrementalCrawlStreamBit> joined = since(checkpoint);

        assertThat(readers(joined)).containsKey(shared).hasSizeGreaterThan(1);
        assertThat(readers(joined).values()).allSatisfy(readers ->
                assertThat(readers).contains("Grant Group " + GROUP));
    }

    @Test
    void roleAssignmentsTheSiteRefusesDenyEveryoneUntilTheyCanBeRead() throws Exception {
        CrawlCheckpoint checkpoint = settled();
        graph.fault(sharedAssignments, RecordedGraph.FORBIDDEN, 1);

        List<IncrementalCrawlStreamBit> refused = since(checkpoint);

        assertThat(readers(refused)).containsOnlyKeys(shared);
        assertThat(readers(refused).get(shared)).containsExactly("Deny Everyone EVERYONE");
        assertThat(refused.getFirst().getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(refused.getFirst().getStatus().getStatusMessage()).contains("readers of " + shared);

        List<IncrementalCrawlStreamBit> read = since(CopilotAgent.stored(refused, checkpoint));

        assertThat(readers(read)).containsOnlyKeys(shared);
        assertThat(readers(read).get(shared)).contains("Grant User " + admin);
        assertThat(read.getFirst().getStatus().getStatusMessage()).doesNotContain("readers");
    }
}
