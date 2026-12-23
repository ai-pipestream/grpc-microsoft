package ai.pipestream.microsoft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * A watch run of the core over the recorded security passes that sweeps every
 * scope in full once per interval. {@code MicrosoftLiveWatchIT} does the same
 * on the real site.
 */
class MicrosoftFullSweepTest {

    @Test
    void theRoleAssignmentsOfADeletedFileGoWithTheNextFullSweep() throws Exception {
        RecordedGraph graph = new RecordedGraph("security-pass", "security-pass-resumed");
        JsonNode file = graph.driveItem("shared.txt");
        JsonNode ids = file.path("sharepointIds");
        try (CorePasses core = CorePasses.over(graph)) {
            new FullSweepWatch(core, Duration.ofMillis(100), Duration.ofSeconds(4), (step, result) -> { }).run(
                    new FullSweepWatch.SharedFile("drive_item:" + graph.driveId() + "/" + file.path("id").asText(),
                            ids.path("listId").asText(), ids.path("listItemId").asText()),
                    () -> {
                        graph.settle();
                        graph.delete(file);
                        graph.edit("/items?$select=Id,HasUniqueRoleAssignments", body -> ((ArrayNode) body
                                .path("value")).removeIf(item -> item.path("Id").asText()
                                        .equals(ids.path("listItemId").asText())));
                    });
        }
    }
}
