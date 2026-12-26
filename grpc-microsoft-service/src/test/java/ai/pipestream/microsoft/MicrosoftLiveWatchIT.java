package ai.pipestream.microsoft;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceRequest;
import ai.pipestream.microsoft.v1.SiteSecurable;
import tools.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A watch run of the test site through the deployed core and connector that
 * sweeps every scope in full once per interval, around a new file with role
 * assignments of its own that is deleted with its folder. Runs in
 * {@code liveStackTest} with {@code MICROSOFT_LIVE_WRITE=1} and a
 * certificate; skips otherwise. {@link MicrosoftFullSweepTest} does the same
 * on recorded answers.
 */
class MicrosoftLiveWatchIT {

    private static final String CONNECTION = "live-watch";
    private static final Duration POLL = Duration.ofSeconds(10);
    /** Long enough for Graph to report the delete, and for passes that find nothing. */
    private static final Duration INTERVAL = Duration.ofMinutes(2);

    private final String name = "pipestream-live-watch-" + System.currentTimeMillis();
    private LiveStack stack;
    private GraphClient graph;
    /** The Graph path of the folder this test made; null when there is none. */
    private String folder;

    @BeforeEach
    void connect() {
        assumeTrue("1".equals(System.getenv(MicrosoftLiveWriteIT.ENV_LIVE_WRITE)),
                MicrosoftLiveWriteIT.ENV_LIVE_WRITE + " is not 1; skipping");
        stack = LiveStack.connect(CONNECTION);
        assumeTrue(stack.security(), "no MICROSOFT_CLIENT_CERT_PEM; skipping");
        graph = LiveLeftovers.client();
    }

    @AfterEach
    void stop() throws Exception {
        if (stack != null) {
            stack.close();
        }
        if (graph != null) {
            try (GraphClient cleaner = graph) {
                if (folder != null) {
                    cleaner.delete(folder);
                }
            }
        }
    }

    @Test
    void theRoleAssignmentsOfADeletedFileGoWithTheNextFullSweep() throws Exception {
        String siteId = System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID).trim();
        String driveId = graph.get("/sites/" + GraphPaths.site(siteId) + "/drive?$select=id").path("id").asString();
        JsonNode file = new GraphFiles(graph).upload(driveId, "/" + name, "watched.txt",
                ("watched by " + name).getBytes(StandardCharsets.UTF_8), "text/plain");
        folder = "/drives/" + driveId + "/items/" + file.path("parentReference").path("id").asString();
        JsonNode ids = graph.get("/drives/" + driveId + "/items/" + file.path("id").asString()
                + "?$select=sharepointIds").path("sharepointIds");
        String listId = ids.path("listId").asString();
        String listItemId = ids.path("listItemId").asString();
        stack.core().invoke("set_site_role_inheritance", SetSiteRoleInheritanceRequest.newBuilder()
                .setSecurable(SiteSecurable.newBuilder().setListItem(ListItemRef.newBuilder().setSiteId(siteId)
                        .setListId(listId).setItemId(listItemId))).build());

        new FullSweepWatch(stack.core(), POLL, INTERVAL, MicrosoftLiveWatchIT::report).run(
                new FullSweepWatch.SharedFile("drive_item:" + driveId + "/" + file.path("id").asString(), listId,
                        listItemId),
                () -> {
                    graph.delete(folder);
                    folder = null;
                });
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftLiveWatchIT] " + step + " -> " + result);
    }
}
