package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Counts the files the scale runs left in the test site's document library ({@link ScaleFiles}) and deletes them for
 * good when asked to. Writes {@code build/live-scale-cleanup.md}.
 *
 * <p>Runs only when {@code MICROSOFT_LIVE_SCALE_CLEANUP} is {@code count} or {@code delete} and the test app's
 * credentials and {@code MICROSOFT_SITE_ID} are set. With {@code count} nothing is changed. Run with
 * {@code ./gradlew :grpc-microsoft-service:liveScaleCleanup}.</p>
 */
class MicrosoftLiveScaleCleanupIT {

    /** Environment switch: {@code count} reports, {@code delete} also deletes. */
    private static final String ENV_MODE = "MICROSOFT_LIVE_SCALE_CLEANUP";

    @Test
    void theScaleRunsFilesAreCountedAndDeletedWhenAsked() throws Exception {
        String mode = System.getenv(ENV_MODE);
        assumeTrue("count".equals(mode) || "delete".equals(mode), ENV_MODE + " is not count or delete; skipping");
        for (String name : new String[] {MicrosoftConnectorConfig.ENV_TENANT_ID,
                MicrosoftConnectorConfig.ENV_CLIENT_ID, MicrosoftConnectorConfig.ENV_CLIENT_SECRET,
                MicrosoftConnectorConfig.ENV_SITE_ID}) {
            String value = System.getenv(name);
            assumeTrue(value != null && !value.isBlank(), name + " is not set; skipping");
        }
        try (GraphClient graph = LiveLeftovers.client()) {
            GraphFiles files = new GraphFiles(graph);
            String driveId = graph.get("/sites/" + GraphPaths.site(MicrosoftConnectorConfig.fromEnvironment()
                    .siteId()) + "/drive?$select=id").path("id").asString();
            ScaleFiles seed = new ScaleFiles(files, driveId);
            ScaleFiles.Held held = seed.held();
            StringBuilder report = new StringBuilder("# Files of the scale runs on the test site\n\n- Mode: ")
                    .append(mode).append("\n- Before: ").append(held.files()).append(" files, ")
                    .append(held.bytes() / (1024 * 1024)).append(" MiB, in ").append(held.sections().size())
                    .append(" folders\n- In the seed's folder, but not the seed's: ").append(held.others().size())
                    .append('\n');
            try {
                if ("delete".equals(mode)) {
                    Set<String> before = topLevel(files, driveId);
                    seed.delete(held);
                    before.remove(ScaleFiles.ROOT);
                    Set<String> after = topLevel(files, driveId);
                    report.append("- After: ").append(seed.held().files()).append(" files\n- Other items at the root ")
                            .append("of the library: ").append(before.size()).append(" before, ")
                            .append(after.size()).append(" after\n");
                    assertThat(after).as("what is left at the root of the library").isEqualTo(before);
                }
            } finally {
                Path out = Path.of(System.getProperty("liveScaleCleanup.report", "build/live-scale-cleanup.md"));
                Files.createDirectories(out.toAbsolutePath().getParent());
                Files.writeString(out, report, StandardCharsets.UTF_8);
                System.out.println("[MicrosoftLiveScaleCleanupIT]\n" + report);
            }
        }
    }

    private static Set<String> topLevel(GraphFiles files, String driveId) throws IOException, InterruptedException {
        Set<String> names = new TreeSet<>();
        for (JsonNode item : files.childrenAll(driveId, "/")) {
            names.add(item.path("name").asString());
        }
        return names;
    }
}
