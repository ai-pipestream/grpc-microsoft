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
import com.google.protobuf.Any;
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
        core = CorePasses.start(new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS),
                ConnectionContext.newBuilder().setSettings(Any.pack(ConnectorSettings.newBuilder()
                                .setTenantId("tenant-1").setClientId("client-1").setGraphBaseUrl(graph.baseUrl())
                                .setAuthority(graph.baseUrl()).addSiteIds("site-a").build()))
                        .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret("s3cret").build())).build());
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
}
