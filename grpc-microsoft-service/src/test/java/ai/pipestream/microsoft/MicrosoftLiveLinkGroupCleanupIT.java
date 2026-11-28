package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.DeleteSiteGroupRequest;
import ai.pipestream.microsoft.v1.ListSiteGroupsRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Lists the sharing link groups of the test site that have no member and hold
 * no permission level, and deletes them when asked to. Writes
 * {@code build/live-link-groups.md}.
 *
 * <p>Runs only when {@code MICROSOFT_TENANT_ID}, {@code MICROSOFT_CLIENT_ID},
 * {@code MICROSOFT_CLIENT_SECRET}, {@code MICROSOFT_CLIENT_CERT_PEM} and
 * {@code MICROSOFT_SITE_ID} are set and {@code MICROSOFT_LIVE_LINK_GROUPS} is
 * {@code list} or {@code delete}. With {@code list} nothing is changed. Run with
 * {@code ./gradlew :grpc-microsoft-service:liveLinkGroupCleanup}.</p>
 */
class MicrosoftLiveLinkGroupCleanupIT {

    /** Environment switch: {@code list} reports, {@code delete} also deletes. */
    static final String ENV_MODE = "MICROSOFT_LIVE_LINK_GROUPS";

    private static final String TAG = "[MicrosoftLiveLinkGroupCleanupIT] ";

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    @Test
    void linkGroupsNothingUsesAreListedAndDeletedWhenAsked() throws Exception {
        String mode = System.getenv(ENV_MODE);
        assumeTrue("list".equals(mode) || "delete".equals(mode), ENV_MODE + " is not list or delete; skipping");
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_TENANT_ID))
                        && notBlank(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_ID))
                        && notBlank(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_SECRET))
                        && notBlank(System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID)),
                "no live Microsoft application credentials and site in the environment; skipping");
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        Path out = Path.of(System.getProperty("liveLinkGroups.report", "build/live-link-groups.md"));

        GraphAuth auth = new GraphAuth(config.authConfig());
        AtomicReference<GraphAuth.Token> token = new AtomicReference<>(auth.clientCredentials());
        GraphClient client = new GraphClient(GraphLinks.stripTrailingSlashes(config.graphBaseUrl()), () -> {
            GraphAuth.Token current = token.get();
            if (current.expired()) {
                try {
                    current = auth.clientCredentials();
                    token.set(current);
                } catch (IOException e) {
                    throw new IllegalStateException("token refresh failed", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("token refresh interrupted", e);
                }
            }
            return current.accessToken();
        }, AuthMode.AUTH_MODE_APPLICATION);
        String siteId = client.get("/sites/" + GraphPaths.site(config.siteId()) + "?$select=id")
                .path("id").asText("");
        assertThat(siteId).as("id of the test site").isNotBlank();

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        String name = InProcessServerBuilder.generateName();
        Server server = InProcessServerBuilder.forName(name).executor(executor)
                .addService(new MicrosoftGrpcService(config, new GraphFiles(client),
                        MicrosoftGrpcService.DEFAULT_ATTACHMENT_MAX_BYTES))
                .build().start();
        ManagedChannel channel = InProcessChannelBuilder.forName(name).build();
        try {
            MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub = MicrosoftServiceGrpc.newBlockingStub(channel);
            List<StaleLinkGroups.Finding> findings = StaleLinkGroups.find(stub, siteId);
            List<Integer> stale = findings.stream().filter(StaleLinkGroups.Finding::stale)
                    .map(finding -> finding.group().getId()).toList();
            List<Integer> deleted = new ArrayList<>();
            List<Integer> left = new ArrayList<>();
            if ("delete".equals(mode)) {
                for (int id : stale) {
                    stub.deleteSiteGroup(DeleteSiteGroupRequest.newBuilder().setSiteId(siteId).setGroupId(id)
                            .build());
                    deleted.add(id);
                }
                stub.listSiteGroups(ListSiteGroupsRequest.newBuilder().setSiteId(siteId).build())
                        .forEachRemaining(response -> {
                            if (stale.contains(response.getGroup().getId())) {
                                left.add(response.getGroup().getId());
                            }
                        });
            }
            String report = report(mode, findings, deleted, left);
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            Files.writeString(out, report, StandardCharsets.UTF_8);
            System.out.println(TAG + "\n" + report);
            assertThat(left).as("deleted groups ListSiteGroups still shows").isEmpty();
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
            server.awaitTermination(10, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
    }

    private static String report(String mode, List<StaleLinkGroups.Finding> findings, List<Integer> deleted,
            List<Integer> left) {
        StringBuilder text = new StringBuilder("# Sharing link groups of the test site\n\n");
        long stale = findings.stream().filter(StaleLinkGroups.Finding::stale).count();
        text.append("- Mode: ").append(mode).append('\n');
        text.append("- Link groups: ").append(findings.size()).append(", of them with no member and no ")
                .append("permission level: ").append(stale).append('\n');
        text.append("- Deleted: ").append(deleted.size());
        if (!left.isEmpty()) {
            text.append(", still listed: ").append(left);
        }
        text.append("\n\n| Group id | Kind | Scope | Members | Holds a level | Outcome |\n|---|---|---|---|---|---|\n");
        for (StaleLinkGroups.Finding finding : findings) {
            int id = finding.group().getId();
            String outcome = !finding.stale() ? "kept" : deleted.contains(id)
                    ? left.contains(id) ? "delete asked, still listed" : "deleted" : "would delete";
            text.append("| ").append(id).append(" | ").append(finding.group().getSharingLink().getKind())
                    .append(" | ").append(finding.group().getSharingLink().getScope()).append(" | ")
                    .append(finding.members()).append(" | ").append(finding.granted() ? "yes" : "no")
                    .append(" | ").append(outcome).append(" |\n");
        }
        return text.toString();
    }
}
