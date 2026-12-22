package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.microsoft.v1.AddGroupMemberRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.RemoveGroupMemberRequest;
import ai.pipestream.server.GrpcTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Extract passes against the real tenant, recorded by the real core: passes
 * over the test site around a new folder with files, and directory passes
 * around a new Entra group. It deletes the folder and the group. Runs in
 * {@code liveWriteTest} with {@code MICROSOFT_LIVE_WRITE=1} and
 * {@code MICROSOFT_SITE_ID}; skips otherwise.
 */
class MicrosoftLivePassIT {

    /** How long a change may take to show in Graph's delta. */
    private static final Duration SHOWS_WITHIN = Duration.ofMinutes(10);
    private static final Duration BETWEEN_PASSES = Duration.ofSeconds(2);
    private static final List<String> DIRECTORY = List.of("user", "group", "group_member");

    private String siteId;
    private String name;
    private CountingHttpClient http;
    private GraphClient graph;
    private CorePasses core;
    /** The route of the folder the test made; null when it is gone. */
    private String folder;
    /** The Entra group the test made; null before. */
    private String groupId;
    /** Whether the test still has to delete its group. */
    private boolean groupLeft;
    /** The passes that reported the group as not served yet. */
    private int late;

    @BeforeEach
    void start() throws Exception {
        assumeTrue("1".equals(System.getenv(MicrosoftLiveWriteIT.ENV_LIVE_WRITE)),
                MicrosoftLiveWriteIT.ENV_LIVE_WRITE + " is not 1; skipping");
        siteId = System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID);
        assumeTrue(siteId != null && !siteId.isBlank(), "no MICROSOFT_SITE_ID; skipping");
        siteId = siteId.trim();
        name = WriteScenarios.NAME_PREFIX + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(ZoneOffset.UTC).format(Instant.now()) + "-"
                + HexFormat.of().toHexDigits(new SecureRandom().nextInt());
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        graph = LiveLeftovers.client();
        http = new CountingHttpClient(MicrosoftSessions.newHttpClient());
        core = CorePasses.start(new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                        GrpcTransport.from(Map.of()), http, InstantSource.system()),
                ConnectionContext.newBuilder().setSettings(Any.pack(ConnectorSettings.newBuilder()
                                .setTenantId(config.tenantId()).setClientId(config.clientId()).addSiteIds(siteId)
                                .build()))
                        .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret(config.clientSecret())
                                .build())).build());
    }

    @AfterEach
    void stop() throws Exception {
        if (core != null) {
            core.close();
        }
        if (graph == null) {
            return;
        }
        try (GraphClient cleaner = graph) {
            if (folder != null) {
                cleaner.delete(folder);
            }
            if (groupLeft) {
                LiveLeftovers.group(cleaner, groupId);
            }
            LiveLeftovers.groups(cleaner, WriteScenarios.NAME_PREFIX)
                    .forEach(left -> report("a group an earlier run left behind", left + " deleted"));
        }
    }

    @Test
    void passesOverTheSiteAreRecordedWithoutAConflictAndFollowWhatChanges() throws Exception {
        String driveId = graph.get("/sites/" + GraphPaths.site(siteId) + "/drive?$select=id").path("id").asText();
        GraphFiles files = new GraphFiles(graph);
        JsonNode kept = upload(files, driveId, "kept.txt");
        String folderId = kept.path("parentReference").path("id").asText();
        folder = "/drives/" + driveId + "/items/" + folderId;
        String keptKey = "drive_item:" + driveId + "/" + kept.path("id").asText();
        pass(site(false));
        Map<String, Asset> first = core.assets();
        assertThat(first).containsKeys("site:" + siteId, "drive:" + driveId, keptKey);
        report("a full pass", first.size() + " rows, no error");

        JsonNode added = upload(files, driveId, "added.txt");
        String addedKey = "drive_item:" + driveId + "/" + added.path("id").asText();
        pass(site(false));
        Map<String, Asset> second = core.assets();
        assertThat(second).containsKey(addedKey);
        assertThat(second.get(keptKey).getRevisionId()).isEqualTo(first.get(keptKey).getRevisionId());
        long same = first.entrySet().stream().filter(row -> {
            Asset now = second.get(row.getKey());
            boolean unchanged = now.getRevisionId().equals(row.getValue().getRevisionId());
            if (unchanged) {
                assertThat(now.getFingerprint()).as(row.getKey()).isEqualTo(row.getValue().getFingerprint());
            }
            return unchanged;
        }).count();
        report("a second full pass, one file added", same + " of " + first.size()
                + " rows at the same revision and fingerprint, no error");

        graph.patch("/drives/" + driveId + "/items/" + added.path("id").asText(),
                Recordings.JSON.createObjectNode().put("name", "renamed.txt"));
        int renamed = passUntil(site(true), addedKey, row -> row.getTitle().equals("renamed.txt"));
        String folderKey = "drive_item:" + driveId + "/" + folderId;
        for (String key : List.of(addedKey, folderKey)) {
            Asset row = core.assets().get(key);
            assertThat(core.fetch(row.getRef()).getRevisionId()).as("Fetch and delta of " + key)
                    .isEqualTo(row.getRevisionId());
        }
        report("a rename, from the cursors", "recorded by pass " + renamed
                + "; Fetch reads the file and its folder at the recorded revisions");

        graph.delete(folder);
        folder = null;
        int deleted = passUntil(site(true), addedKey, Asset::hasDeletedAt);
        assertThat(core.assets().get(keptKey).hasDeletedAt()).isTrue();
        assertThat(core.assets().get(folderKey).hasDeletedAt()).isTrue();
        report("the folder deleted, from the cursors", "the folder and its files recorded as deleted by pass "
                + deleted);
    }

    @Test
    void aNewGroupAndItsMemberAreFollowedByPassesThatRunAtOnce() throws Exception {
        StartExtractRequest full = StartExtractRequest.newBuilder().addAllKinds(DIRECTORY).setReconcile(true).build();
        StartExtractRequest changes = StartExtractRequest.newBuilder().addAllKinds(DIRECTORY).setResume(true).build();
        pass(full);
        String userId = core.assets().values().stream().filter(row -> row.getRef().getKind().equals("user"))
                .filter(row -> !row.hasDeletedAt()).findFirst().orElseThrow().getRef().getNativeId();
        report("a full directory pass", kinds(core.assets()) + ", no error");
        groupId = graph.post("/groups", Recordings.JSON.createObjectNode().put("displayName", name)
                .put("mailNickname", name).put("description", name + LiveLeftovers.NOTE)
                .put("mailEnabled", false).put("securityEnabled", true)).path("id").asText();
        groupLeft = true;
        String groupKey = "group:" + groupId;
        int seen = passUntil(changes, groupKey, row -> row.getTitle().equals(name));
        report("passes right after the group was created", "recorded by pass " + seen + ", never as deleted; "
                + late + " pass(es) reported it as not served yet, " + notFound(groupId) + " read(s) answered 404");

        String memberId = MicrosoftEntityIds.groupMember(groupId, userId);
        String memberKey = "group_member:" + memberId;
        WriteReceipt receipt = onceKnown("add_group_member", AddGroupMemberRequest.newBuilder()
                .setGroupId(groupId).setMemberId(userId).build());
        assertThat(receipt.getEntity().getNativeId()).isEqualTo(memberId);
        assertThat(receipt.getWarningsList()).as("the member was read back").isEmpty();
        int joined = passUntil(changes, memberKey, row -> !row.getFingerprint().isEmpty());
        assertThat(core.assets().get(memberKey).getScope().getNativeId()).isEqualTo(groupId);
        report("a member added", "recorded by pass " + joined);

        onceKnown("remove_group_member", RemoveGroupMemberRequest.newBuilder()
                .setGroupId(groupId).setMemberId(userId).build());
        int left = passUntil(changes, memberKey, Asset::hasDeletedAt);
        assertThat(core.assets().get(groupKey).hasDeletedAt()).isFalse();
        report("the member removed", "recorded as deleted by pass " + left + "; the group stays");

        LiveLeftovers.group(graph, groupId);
        groupLeft = false;
        int gone = passUntil(changes, groupKey, Asset::hasDeletedAt);
        report("the group deleted", "recorded as deleted by pass " + gone);
    }

    private JsonNode upload(GraphFiles files, String driveId, String file) throws IOException, InterruptedException {
        return files.upload(driveId, "/" + name, file, (file + " of " + name).getBytes(StandardCharsets.UTF_8),
                "text/plain");
    }

    private static StartExtractRequest site(boolean resume) {
        return StartExtractRequest.newBuilder().setResume(resume)
                .setOptions(Any.pack(ExtractOptions.newBuilder().setIncludeLists(true).build())).build();
    }

    /**
     * Runs a pass that must complete. The only error it may report is that
     * Entra does not serve the group of the test yet.
     */
    private void pass(StartExtractRequest request) {
        CorePasses.Finished pass = core.extract(request);
        assertThat(pass.run().getState()).as("%s", pass.run().getError()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(pass.errors()).allSatisfy(error -> {
            assertThat(error.getRef().getKind()).as("%s", error).isEqualTo("group");
            assertThat(error.getRef().getNativeId()).as("%s", error).isEqualTo(groupId);
            assertThat(Status.fromCodeValue(error.getStatus().getCode()).getCode()).as("%s", error)
                    .isIn(Status.Code.NOT_FOUND, Status.Code.UNAVAILABLE);
        });
        assertThat(pass.run().getErrors()).isEqualTo(pass.errors().size());
        late += pass.errors().isEmpty() ? 0 : 1;
    }

    /**
     * Runs passes until a row is as expected. A row that was not expected to
     * be deleted must not be deleted by any of them.
     *
     * @return how many it took
     */
    private int passUntil(StartExtractRequest request, String key, Predicate<Asset> expected)
            throws InterruptedException {
        Instant end = Instant.now().plus(SHOWS_WITHIN);
        for (int passes = 1;; passes++) {
            pass(request);
            Asset row = core.assets().get(key);
            if (row != null && expected.test(row)) {
                return passes;
            }
            assertThat(row == null || !row.hasDeletedAt()).as("%s was recorded as deleted", key).isTrue();
            assertThat(Instant.now()).as("%s does not show after %s passes", key, passes).isBefore(end);
            Thread.sleep(BETWEEN_PASSES);
        }
    }

    /** Runs a group write again while Entra answers that the group or its member is not there. */
    private WriteReceipt onceKnown(String action, Message request) throws InterruptedException {
        Instant end = Instant.now().plus(SHOWS_WITHIN);
        while (true) {
            try {
                return core.invoke(action, request).getFirst();
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.NOT_FOUND || Instant.now().isAfter(end)) {
                    throw e;
                }
                Thread.sleep(BETWEEN_PASSES);
            }
        }
    }

    private int notFound(String groupId) {
        return (int) http.notFound().stream().filter(path -> path.contains("/groups/" + groupId)).count();
    }

    private static Map<String, Long> kinds(Map<String, Asset> rows) {
        return rows.values().stream().collect(Collectors.groupingBy(
                row -> row.getRef().getKind(), TreeMap::new, Collectors.counting()));
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftLivePassIT] " + step + " -> " + result);
    }
}
