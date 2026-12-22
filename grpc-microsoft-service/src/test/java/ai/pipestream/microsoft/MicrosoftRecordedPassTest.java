package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ExtractOptions;
import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.net.ConnectException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What an Extract pass does with an answer it cannot use, over the recorded security passes. */
class MicrosoftRecordedPassTest {

    private static final int ALWAYS = Integer.MAX_VALUE;
    private static final ExtractOptions WITH_LISTS = ExtractOptions.newBuilder().setIncludeLists(true).build();
    /** Reads no list columns, as the recorded passes did. */
    private static final ExtractOptions PLAIN = WITH_LISTS.toBuilder()
            .setItemInclude(DriveItemInclude.getDefaultInstance()).build();

    private RecordedGraph graph;
    /** The list and the file that stay on the site, and the list of the recorded run. */
    private String coverageList;
    private String sampleFile;
    private String writeList;
    /** How many items the drive holds. */
    private int driveItems;

    @BeforeEach
    void record() throws IOException {
        graph = recorded();
        coverageList = graph.listId(MicrosoftLiveFixtureIT.LIST_NAME);
        writeList = graph.listId(WriteScenarios.NAME_PREFIX);
        driveItems = (int) graph.driveItems().stream().map(item -> item.path("id").asText()).distinct().count();
        sampleFile = graph.driveItem(MicrosoftLiveFixtureIT.FILE_NAME).path("id").asText();
    }

    private static RecordedGraph recorded() throws IOException {
        return new RecordedGraph("security-pass", "security-pass-resumed");
    }

    private static ExtractRequest.Builder secured() {
        return ExtractRequest.newBuilder().setIncludeSecurity(true)
                .setConnection(ConnectionContext.newBuilder().setConnectionId("conn-1"));
    }

    private static ExtractRequest after(RecordedGraph.Pass pass) {
        return secured().addAllSince(pass.cursors()).build();
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    /** The cursors of a pass by scope. */
    private CrawlCursor cursor(RecordedGraph.Pass pass, EntityRef scope) {
        Map<EntityRef, String> cursors = new HashMap<>();
        for (ScopeCursor cursor : pass.cursors()) {
            cursors.put(cursor.getScope(), cursor.getCursor());
        }
        return CrawlCursors.decode(cursors.getOrDefault(scope, ""), "https://graph.microsoft.com/v1.0");
    }

    private static Status.Code code(EntityError error) {
        return Status.fromCodeValue(error.getStatus().getCode()).getCode();
    }

    private String list(String listId) {
        return MicrosoftEntities.listId(graph.siteId(), listId);
    }

    @Test
    void theRecordedPassesReadEverything() throws Exception {
        RecordedGraph.Pass first = graph.extract(secured().build(), PLAIN);

        assertThat(first.failure()).isNull();
        assertThat(first.errors()).isEmpty();
        assertThat(first.completed().getErrors()).isZero();
        assertThat(first.completed().getFull()).isTrue();
        assertThat(first.changed("drive_item")).hasSize(driveItems);
        assertThat(first.markers()).containsKeys("site/" + graph.siteId(), "drive/" + graph.driveId(),
                "list/" + list(coverageList), "list/" + list(writeList));
        assertThat(first.markers().get("site/" + graph.siteId()).getEnumeratedKindsList())
                .contains("site_acl", "site_group", "site_admins", "drive", "list");

        RecordedGraph.Pass second = graph.extract(after(first), PLAIN);

        assertThat(second.failure()).isNull();
        assertThat(second.errors()).isEmpty();
        assertThat(second.completed().getFull()).isFalse();
    }

    @Test
    void anItemThatCannotBeReadIsReportedAndReadAgainByTheNextPass() throws Exception {
        String unread = graph.driveId() + "/" + sampleFile;
        graph.fault("/items/" + sampleFile + "/listItem", RecordedGraph.FORBIDDEN, ALWAYS);

        RecordedGraph.Pass first = graph.extract(secured().build(), WITH_LISTS);

        assertThat(first.failure()).isNull();
        assertThat(first.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef()).isEqualTo(ref("drive_item", unread));
            assertThat(code(error)).isEqualTo(Status.Code.PERMISSION_DENIED);
        });
        assertThat(first.completed().getErrors()).isEqualTo(1);
        assertThat(first.changed("drive_item")).hasSize(driveItems - 1).doesNotContain(unread);
        // The marker still lists the kind in full: the core leaves the reported item alone.
        assertThat(first.markers().get("drive/" + graph.driveId()).getEnumeratedKindsList())
                .containsExactly("drive_item");
        CrawlCursor drive = cursor(first, ref("drive", graph.driveId()));
        assertThat(drive.getDriveDeltaLinksMap()).containsOnlyKeys(graph.driveId());
        assertThat(drive.getUnreadDriveItemsOrThrow(graph.driveId()).getItemIdsList()).containsExactly(sampleFile);

        // It still cannot be read: reported again, and kept.
        graph.serveItem(graph.driveItem(MicrosoftLiveFixtureIT.FILE_NAME));
        RecordedGraph.Pass second = graph.extract(after(first), WITH_LISTS);
        assertThat(second.errors()).extracting(EntityError::getRef).containsExactly(ref("drive_item", unread));
        assertThat(cursor(second, ref("drive", graph.driveId())).getUnreadDriveItemsMap()).hasSize(1);

        graph = recorded();
        graph.serveItem(graph.driveItem(MicrosoftLiveFixtureIT.FILE_NAME));
        RecordedGraph.Pass third = graph.extract(after(first), WITH_LISTS);
        assertThat(third.errors()).isEmpty();
        assertThat(third.changed("drive_item")).contains(unread);
        assertThat(cursor(third, ref("drive", graph.driveId())).getUnreadDriveItemsMap()).isEmpty();
    }

    @Test
    void anItemThatIsGoneByTheNextPassIsNotReportedAgain() throws Exception {
        graph.fault("/items/" + sampleFile + "/listItem", RecordedGraph.FORBIDDEN, ALWAYS);
        RecordedGraph.Pass first = graph.extract(secured().build(), WITH_LISTS);
        assertThat(first.errors()).hasSize(1);

        RecordedGraph.Pass second = graph.extract(after(first), WITH_LISTS);

        assertThat(second.errors()).isEmpty();
        assertThat(second.changed("drive_item")).doesNotContain(graph.driveId() + "/" + sampleFile);
        assertThat(cursor(second, ref("drive", graph.driveId())).getUnreadDriveItemsMap()).isEmpty();
    }

    @Test
    void aListThatCannotBeReadIsReportedAndTheRestOfTheSiteCompletes() throws Exception {
        graph.fault("/lists/" + coverageList + "/items/delta", RecordedGraph.NOT_FOUND, ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef()).isEqualTo(ref("list", list(coverageList)));
            assertThat(code(error)).isEqualTo(Status.Code.NOT_FOUND);
        });
        assertThat(pass.completed().getFull()).isFalse();
        assertThat(pass.changed("list_item")).containsExactly(list(writeList) + "/1");
        assertThat(pass.markers()).containsKeys("drive/" + graph.driveId(), "list/" + list(writeList))
                .doesNotContainKey("list/" + list(coverageList));
        // The ACLs of the list's items may be missing, so the site's are not listed in full.
        assertThat(pass.markers().get("site/" + graph.siteId()).getEnumeratedKindsList())
                .contains("list", "drive").doesNotContain("site_acl");
        // The site has no cursor: each drive and list resumes from its own place in the site's change log.
        assertThat(pass.cursors()).extracting(ScopeCursor::getScope)
                .contains(ref("drive", graph.driveId()), ref("list", list(writeList)))
                .doesNotContain(ref("list", list(coverageList)), ref("site", graph.siteId()));
        assertThat(cursor(pass, ref("drive", graph.driveId())).getSecurityChangeTokensMap())
                .containsOnlyKeys(graph.driveId());
        assertThat(cursor(pass, ref("list", list(writeList))).getSecurityChangeTokensMap())
                .containsOnlyKeys(list(writeList));
    }

    @Test
    void anItemWhosePermissionsMovedAndCannotBeReadHoldsItsDriveBack() throws Exception {
        RecordedGraph.Pass first = graph.extract(secured().build(), PLAIN);
        JsonNode shared = graph.driveItem("shared.txt");
        String listItemId = shared.path("sharepointIds").path("listItemId").asText();
        graph.leaveOut(shared.path("id").asText());
        graph.fault("/items/" + listItemId + "/driveItem", RecordedGraph.FORBIDDEN, ALWAYS);

        RecordedGraph.Pass second = graph.extract(after(first), PLAIN);

        assertThat(second.failure()).isNull();
        assertThat(second.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef()).isEqualTo(ref("drive", graph.driveId()));
            assertThat(error.getStatus().getMessage()).contains(listItemId);
        });
        assertThat(second.markers()).doesNotContainKey("drive/" + graph.driveId())
                .containsKey("list/" + list(writeList));
        // The drive's stored cursor stays, and with it the place in the change log that names the item.
        assertThat(second.cursors()).extracting(ScopeCursor::getScope)
                .contains(ref("list", list(writeList))).doesNotContain(ref("drive", graph.driveId()));
    }

    @Test
    void aLibraryWhosePermissionsSharePointFailsToGiveIsNotSwept() throws Exception {
        graph.fault("lists(guid'" + graph.listId("Documents") + "')?$select=HasUniqueRoleAssignments", RecordedGraph.SERVER_ERROR,
                ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).extracting(EntityError::getRef).containsExactly(ref("drive", graph.driveId()));
        assertThat(pass.changed("drive_item")).isEmpty();
        assertThat(pass.markers()).doesNotContainKey("drive/" + graph.driveId());
    }

    @Test
    void aFailedConnectionIsTriedAgain() throws Exception {
        graph.fault("/drives/" + graph.driveId() + "/root/delta", new IOException("connection reset"), 2);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).isEmpty();
        assertThat(pass.changed("drive_item")).hasSize(driveItems);
        assertThat(graph.requests()).filteredOn(url -> url.contains("/root/delta")).hasSize(3);
    }

    @Test
    void aPassThatCannotReachGraphEndsAfterTheScopesItCompleted() throws Exception {
        graph.fault("/lists/" + writeList + "/items/delta", new ConnectException("connection refused"), ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isInstanceOf(ConnectException.class);
        assertThat(ConnectorErrors.of(pass.failure())).isInstanceOfSatisfying(StatusRuntimeException.class,
                e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(pass.errors()).isEmpty();
        assertThat(pass.markers()).containsKeys("drive/" + graph.driveId(), "list/" + list(coverageList))
                .doesNotContainKeys("list/" + list(writeList), "site/" + graph.siteId());
        assertThat(pass.events()).noneMatch(event -> event.hasPassCompleted());
        assertThat(pass.cursors()).extracting(ScopeCursor::getScope)
                .contains(ref("drive", graph.driveId()), ref("list", list(coverageList)))
                .doesNotContain(ref("list", list(writeList)));

        graph = recorded();
        RecordedGraph.Pass next = graph.extract(after(pass), PLAIN);

        assertThat(next.failure()).isNull();
        assertThat(next.errors()).isEmpty();
        assertThat(next.markers().get("drive/" + graph.driveId()).getEnumeratedKindsList()).isEmpty();
        assertThat(next.markers().get("list/" + list(coverageList)).getEnumeratedKindsList()).isEmpty();
        assertThat(next.markers().get("list/" + list(writeList)).getEnumeratedKindsList())
                .containsExactly("list_item");
        assertThat(graph.requests()).filteredOn(url -> url.contains("/root/delta"))
                .isNotEmpty().allMatch(url -> url.contains("token="));
        // The log is read from where the drive left it, so a permission that moved since then is found.
        assertThat(graph.requests()).anyMatch(url -> url.endsWith("/getchanges"));
    }

    @Test
    void aSiteThatCannotBeReadIsReported() throws Exception {
        graph.fault("/_api/web/sitegroups", RecordedGraph.FORBIDDEN, 1);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).extracting(EntityError::getRef).containsExactly(ref("site", graph.siteId()));
        assertThat(pass.markers()).containsOnlyKeys("/");
        assertThat(pass.cursors()).isEmpty();
        assertThat(pass.completed().getFull()).isFalse();
    }

    @Test
    void anErrorOfAKindThePassDoesNotAskForIsNotSent() throws Exception {
        graph.fault("/items/" + sampleFile + "/listItem", RecordedGraph.FORBIDDEN, ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().addAllKinds(List.of("site", "drive")).build(), WITH_LISTS);

        assertThat(pass.errors()).isEmpty();
        assertThat(pass.completed().getErrors()).isZero();
    }
}
