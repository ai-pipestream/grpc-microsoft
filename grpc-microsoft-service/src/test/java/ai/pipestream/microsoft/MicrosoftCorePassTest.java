package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Extract passes over a fake Graph, recorded by the real core. */
class MicrosoftCorePassTest {

    private FakeGraphServer graph;
    private CorePasses core;
    private int reads;

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        graph.stub("/tenant-1/oauth2/v2.0/token", "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        graph.stub("/sites/site-a", MicrosoftFixtures.siteJson("site-a", "a"));
        graph.stub("/sites/site-a/drives", MicrosoftFixtures.drivesJson(MicrosoftFixtures.driveJson("drive-1",
                "Docs")));
        start(Map.of(GrpcTransport.ENV_SECURITY, "plaintext"));
    }

    /** Starts a core whose transport is given by its environment variables. */
    private void start(Map<String, String> transport) throws Exception {
        core = CorePasses.start(new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                TestTransport.PLAINTEXT),
                ConnectionContext.newBuilder().setSettings(Any.pack(ConnectorSettings.newBuilder()
                                .setTenantId("tenant-1").setClientId("client-1").setGraphBaseUrl(graph.baseUrl())
                                .setAuthority(graph.baseUrl()).addSiteIds("site-a").build()))
                        .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret("s3cret").build())).build(),
                transport);
    }

    @AfterEach
    void stop() {
        core.close();
        graph.close();
    }

    /** A drive whose file gets a new download URL on every read, and a folder of {@code folderSize} bytes. */
    private void stubDrive(int folderSize) {
        String folder = MicrosoftFixtures.folderJson("folder-1", "Reports", "drive-1")
                .replace("\"size\": 0", "\"size\": " + folderSize + ", \"eTag\": \"folder-etag\"");
        graph.respond("/drives/drive-1/root/delta", request -> FakeGraphServer.Stub.json(MicrosoftFixtures.deltaJson(
                graph.baseUrl() + "/drives/drive-1/root/delta?token=t" + ++reads,
                MicrosoftFixtures.rootJson("drive-1"), folder,
                MicrosoftFixtures.fileJsonWithHashes("file-1", "notes.txt", "drive-1")
                        .replace("/download/notes.txt", "/download/notes.txt?tempauth=" + reads))));
    }

    @Test
    void aSecondPassOverAnUnchangedDriveIsRecordedWithoutAConflict() {
        stubDrive(10);
        CorePasses.Finished first = core.extract(StartExtractRequest.getDefaultInstance());
        Map<String, Asset> before = core.assets();
        CorePasses.Finished second = core.extract(StartExtractRequest.getDefaultInstance());
        Map<String, Asset> after = core.assets();

        assertThat(first.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(first.errors()).isEmpty();
        assertThat(second.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(second.errors()).isEmpty();
        assertThat(before).containsKeys("site:site-a", "drive:drive-1", "drive_item:drive-1/root",
                "drive_item:drive-1/folder-1", "drive_item:drive-1/file-1");
        assertThat(after.keySet()).isEqualTo(before.keySet());
        after.forEach((key, asset) -> {
            assertThat(asset.getRevisionId()).as(key).isEqualTo(before.get(key).getRevisionId());
            assertThat(asset.getFingerprint()).as(key).isEqualTo(before.get(key).getFingerprint());
        });
    }

    @Test
    void aFolderWhoseSizeMovedUnderItsEtagIsRecordedAsANewRevision() {
        stubDrive(10);
        core.extract(StartExtractRequest.getDefaultInstance());
        Asset before = core.assets().get("drive_item:drive-1/folder-1");
        stubDrive(22);

        CorePasses.Finished second = core.extract(StartExtractRequest.getDefaultInstance());

        assertThat(second.errors()).isEmpty();
        Asset after = core.assets().get("drive_item:drive-1/folder-1");
        assertThat(after.getRevisionId()).isNotEqualTo(before.getRevisionId()).startsWith("folder-etag#");
        assertThat(after.getPreviousRevisionId()).isEqualTo(before.getRevisionId());
    }

    @Test
    void aPassWithPermissionsAfterAPlainOneIsPartialAndDoesNotConflict() {
        stubDrive(10);
        for (String item : new String[] {"root", "folder-1", "file-1"}) {
            graph.stub("/drives/drive-1/items/" + item + "/permissions",
                    "{\"value\":[{\"id\":\"p1\",\"roles\":[\"read\"]}]}");
        }
        core.extract(StartExtractRequest.getDefaultInstance());
        Asset before = core.assets().get("drive_item:drive-1/file-1");

        CorePasses.Finished second = core.extract(StartExtractRequest.newBuilder().setOptions(Any.pack(ExtractOptions
                .newBuilder().setItemInclude(DriveItemInclude.newBuilder().setListColumns(true).setPermissions(true))
                .build())).build());

        assertThat(graph.requestsTo("/drives/drive-1/items/file-1/permissions")).isNotEmpty();
        assertThat(second.errors()).isEmpty();
        Asset after = core.assets().get("drive_item:drive-1/file-1");
        assertThat(after.getRevisionId()).isEqualTo(before.getRevisionId());
        assertThat(after.getFingerprint()).isEqualTo(before.getFingerprint());
        assertThat(after.getPartial()).isFalse();
    }

    @Test
    void anItemThatCannotBeReadIsKeptByTheReconcileAndReadAgainOnResume() {
        String fields = "/drives/drive-1/items/file-1/listItem";
        stubDrive(10);
        core.extract(StartExtractRequest.getDefaultInstance());
        Asset before = core.assets().get("drive_item:drive-1/file-1");
        graph.stub(fields, FakeGraphServer.json(403,
                "{\"error\":{\"code\":\"accessDenied\",\"message\":\"Access denied\"}}", Map.of()));

        CorePasses.Finished denied = core.extract(StartExtractRequest.newBuilder().setReconcile(true).build());

        assertThat(denied.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(denied.errors()).extracting(error -> error.getRef().getNativeId())
                .containsExactly("drive-1/file-1");
        assertThat(core.assets().get("drive_item:drive-1/file-1")).satisfies(asset -> {
            assertThat(asset.hasDeletedAt()).isFalse();
            assertThat(asset.getRevisionId()).isEqualTo(before.getRevisionId());
        });

        graph.stub(fields, MicrosoftFixtures.listItemFieldsJson());
        graph.respond("/drives/drive-1/root/delta", request -> FakeGraphServer.Stub.json(
                MicrosoftFixtures.deltaJson(graph.baseUrl() + "/drives/drive-1/root/delta?token=end")));
        graph.stub("/drives/drive-1/items/file-1", MicrosoftFixtures.fileJson("file-1", "renamed.txt", "drive-1"));

        CorePasses.Finished resumed = core.extract(StartExtractRequest.newBuilder().setResume(true).build());

        assertThat(resumed.errors()).isEmpty();
        assertThat(core.assets().get("drive_item:drive-1/file-1").getTitle()).isEqualTo("renamed.txt");
    }

    @Test
    void aPassThatFailsLateIsResumedAfterTheDrivesItFinished() {
        String second = "/drives/drive-2/root/delta";
        graph.stub("/sites/site-a/drives", MicrosoftFixtures.drivesJson(
                MicrosoftFixtures.driveJson("drive-1", "Docs"), MicrosoftFixtures.driveJson("drive-2", "Plans")));
        stubDrive(10);
        graph.stub(second, FakeGraphServer.error(401, "InvalidAuthenticationToken", Map.of()));

        CorePasses.Finished failed = core.extract(StartExtractRequest.getDefaultInstance());

        assertThat(failed.run().getState()).isEqualTo(RunState.RUN_STATE_FAILED);
        assertThat(core.cursors()).extracting(cursor -> cursor.getScope().getNativeId()).containsExactly("drive-1");
        assertThat(core.assets()).containsKey("drive_item:drive-1/file-1");

        graph.stub(second, MicrosoftFixtures.deltaJson(graph.baseUrl() + second + "?token=p1",
                MicrosoftFixtures.fileJson("plan-1", "plan.txt", "drive-2")));
        int read = graph.requestsTo("/drives/drive-1/root/delta").size();

        CorePasses.Finished resumed = core.extract(StartExtractRequest.newBuilder().setResume(true).build());

        assertThat(resumed.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).hasSize(read + 1)
                .last().satisfies(request -> assertThat(request.query()).isEqualTo("token=t" + read));
        assertThat(core.assets()).containsKey("drive_item:drive-2/plan-1");
        assertThat(core.cursors()).extracting(cursor -> cursor.getScope().getNativeId())
                .containsExactlyInAnyOrder("drive-1", "drive-2");
    }

    @Test
    void aPassThatFailsInsideADriveGoesOnFromThePageItReached() {
        String delta = "/drives/drive-1/root/delta";
        String first = MicrosoftFixtures.fileJson("file-1", "one.txt", "drive-1");
        String second = MicrosoftFixtures.fileJson("file-2", "two.txt", "drive-1");
        graph.stub(delta, MicrosoftFixtures.deltaJson(graph.baseUrl() + delta + "?token=d1", first, second,
                MicrosoftFixtures.fileJson("file-3", "three.txt", "drive-1")));
        core.extract(StartExtractRequest.getDefaultInstance());
        graph.stub(delta, MicrosoftFixtures.pageJson(graph.baseUrl() + delta + "?token=p2", first));
        graph.stub(delta + "?token=p2", FakeGraphServer.error(401, "InvalidAuthenticationToken", Map.of()));

        CorePasses.Finished failed = core.extract(StartExtractRequest.getDefaultInstance());

        assertThat(failed.run().getState()).isEqualTo(RunState.RUN_STATE_FAILED);
        assertThat(core.cursors()).filteredOn(cursor -> cursor.getScope().getNativeId().equals("drive-1"))
                .singleElement().satisfies(cursor -> assertThat(cursor.getSweepCursor()).isNotEmpty());

        graph.stub(delta + "?token=p2", MicrosoftFixtures.deltaJson(graph.baseUrl() + delta + "?token=d2", second));
        int read = graph.requestsTo(delta).size();

        CorePasses.Finished resumed = core.extract(StartExtractRequest.newBuilder().setResume(true).setReconcile(true)
                .build());

        assertThat(resumed.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(graph.requestsTo(delta)).hasSize(read + 1).last()
                .satisfies(request -> assertThat(request.query()).isEqualTo("token=p2"));
        assertThat(core.assets().get("drive_item:drive-1/file-1").hasDeletedAt()).isFalse();
        assertThat(core.assets().get("drive_item:drive-1/file-2").hasDeletedAt()).isFalse();
        assertThat(core.assets().get("drive_item:drive-1/file-3").hasDeletedAt()).isTrue();
        assertThat(core.cursors()).filteredOn(cursor -> cursor.getScope().getNativeId().equals("drive-1"))
                .singleElement().satisfies(cursor -> {
                    assertThat(cursor.getSweepCursor()).isEmpty();
                    assertThat(cursor.getCursor()).isNotEmpty();
                });
    }

    /** The list columns of a file, with a note of {@code bytes} characters. */
    private static String columns(int bytes) {
        return "{\"fields\":{\"Notes\":\"" + "x".repeat(bytes) + "\"}}";
    }

    @Test
    void anItemOverGrpcsDefaultMessageLimitIsRecorded() {
        stubDrive(10);
        graph.stub("/drives/drive-1/items/file-1/listItem", columns(5 * 1024 * 1024));

        CorePasses.Finished pass = core.extract(StartExtractRequest.getDefaultInstance());

        assertThat(pass.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(pass.errors()).isEmpty();
        assertThat(core.assets()).containsKey("drive_item:drive-1/file-1");
    }

    @Test
    void anItemOverTheCoresLimitIsAnErrorAndThePassGoesOn() throws Exception {
        core.close();
        start(Map.of(GrpcTransport.ENV_SECURITY, "plaintext",
                "GRPC_MAX_MESSAGE_BYTES", "1048576"));
        stubDrive(10);
        graph.stub("/drives/drive-1/items/file-1/listItem", columns(2 * 1024 * 1024));

        CorePasses.Finished pass = core.extract(StartExtractRequest.getDefaultInstance());

        assertThat(pass.run().getState()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        assertThat(pass.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef().getNativeId()).isEqualTo("drive-1/file-1");
            assertThat(error.getStatus().getDetails(0).unpack(ErrorInfo.class).getReason())
                    .isEqualTo("ENTITY_TOO_LARGE");
        });
        assertThat(core.assets()).containsKey("drive_item:drive-1/folder-1")
                .doesNotContainKey("drive_item:drive-1/file-1");
    }
}
