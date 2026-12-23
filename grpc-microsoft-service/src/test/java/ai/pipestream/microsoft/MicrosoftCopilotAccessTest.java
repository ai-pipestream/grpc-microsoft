package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.Any;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.InstantSource;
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

    private static final HttpHeaders NO_HEADERS = HttpHeaders.of(Map.of(), (name, value) -> true);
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
                admin = body.path("value").path(0).path("UserPrincipalName").asText());
        String certificate;
        try (InputStream in = getClass().getResourceAsStream("/certs/test-only-pkcs8.pem")) {
            certificate = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
        core = CorePasses.start(new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS, TestTransport.PLAINTEXT,
                        new CountingHttpClient(MicrosoftSessions.newHttpClient()) {
                            @Override
                            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                                    throws IOException {
                                return request.uri().getPath().endsWith("/oauth2/v2.0/token")
                                        ? Recordings.respond(request, 200, NO_HEADERS,
                                                "{\"access_token\":\"tok\",\"expires_in\":3600}"
                                                        .getBytes(StandardCharsets.UTF_8), handler)
                                        : graph.send(request, handler);
                            }
                        }, InstantSource.system()),
                ConnectionContext.newBuilder().setSettings(Any.pack(ConnectorSettings.newBuilder()
                                .setTenantId("tenant-1").setClientId("client-1").addSiteIds(graph.siteId()).build()))
                        .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientCertificatePem(certificate)
                                .build())).build());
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
        return bits.getLast().getCrawlProgressMarker();
    }

    private List<IncrementalCrawlStreamBit> since(CrawlCheckpoint checkpoint) {
        List<IncrementalCrawlStreamBit> bits = agent.crawlSince(checkpoint, CorePasses.CONNECTION);
        assertThat(bits.getLast().getStatus().getResult()).as("%s", bits.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        return bits;
    }

    /** A checkpoint after which nothing changes any more unless a test changes it. */
    private CrawlCheckpoint settled() {
        CrawlCheckpoint checkpoint = since(full()).getLast().getCrawlProgressMarker();
        graph.settle();
        graph.serveItem(graph.driveItem("shared.txt"));
        List<IncrementalCrawlStreamBit> quiet = since(checkpoint);
        assertThat(quiet).hasSize(1);
        return quiet.getLast().getCrawlProgressMarker();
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

        List<IncrementalCrawlStreamBit> removed = since(granted.getLast().getCrawlProgressMarker());

        assertThat(readers(removed)).containsOnlyKeys(shared);
        assertThat(readers(removed).get(shared)).contains("Grant User " + admin)
                .doesNotContain("Grant Group " + GROUP);
        assertThat(since(removed.getLast().getCrawlProgressMarker())).as("nothing changed since").hasSize(1);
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

        List<IncrementalCrawlStreamBit> read = since(refused.getLast().getCrawlProgressMarker());

        assertThat(readers(read)).containsOnlyKeys(shared);
        assertThat(readers(read).get(shared)).contains("Grant User " + admin);
        assertThat(read.getFirst().getStatus().getStatusMessage()).doesNotContain("readers");
    }
}
