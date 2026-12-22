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
    private static final String COVERAGE_LIST = "00000000-0000-4000-8000-000000000113";
    private static final String WRITE_LIST = "00000000-0000-4000-8000-000000000025";
    private static final String LIBRARY = "00000000-0000-4000-8000-000000000008";

    private RecordedGraph graph;

    @BeforeEach
    void record() throws IOException {
        graph = new RecordedGraph("security-pass", "security-pass-resumed");
    }

    private static ExtractRequest.Builder secured() {
        return ExtractRequest.newBuilder().setIncludeSecurity(true)
                .setConnection(ConnectionContext.newBuilder().setConnectionId("conn-1"));
    }

    private static ExtractRequest after(RecordedGraph.Pass pass) {
        return secured().addAllSince(pass.completed().getCursorsList()).build();
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    /** The cursors of a pass by scope. */
    private CrawlCursor cursor(RecordedGraph.Pass pass, EntityRef scope) {
        Map<EntityRef, String> cursors = new HashMap<>();
        for (ScopeCursor cursor : pass.completed().getCursorsList()) {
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
        assertThat(first.changed("drive_item")).hasSize(10);
        assertThat(first.markers()).containsKeys("site/" + graph.siteId(), "drive/" + graph.driveId(),
                "list/" + list(COVERAGE_LIST), "list/" + list(WRITE_LIST));
        assertThat(first.markers().get("site/" + graph.siteId()).getEnumeratedKindsList())
                .contains("site_acl", "site_group", "site_admins", "drive", "list");

        RecordedGraph.Pass second = graph.extract(after(first), PLAIN);

        assertThat(second.failure()).isNull();
        assertThat(second.errors()).isEmpty();
        assertThat(second.completed().getFull()).isFalse();
    }

    @Test
    void anItemThatCannotBeReadIsReportedAndReadAgainByTheNextPass() throws Exception {
        String unread = graph.driveId() + "/item-0010";
        graph.fault("/items/item-0010/listItem", RecordedGraph.FORBIDDEN, ALWAYS);

        RecordedGraph.Pass first = graph.extract(secured().build(), WITH_LISTS);

        assertThat(first.failure()).isNull();
        assertThat(first.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef()).isEqualTo(ref("drive_item", unread));
            assertThat(code(error)).isEqualTo(Status.Code.PERMISSION_DENIED);
        });
        assertThat(first.completed().getErrors()).isEqualTo(1);
        assertThat(first.changed("drive_item")).hasSize(9).doesNotContain(unread);
        // The marker still lists the kind in full: the core leaves the reported item alone.
        assertThat(first.markers().get("drive/" + graph.driveId()).getEnumeratedKindsList())
                .containsExactly("drive_item");
        CrawlCursor drive = cursor(first, ref("drive", graph.driveId()));
        assertThat(drive.getDriveDeltaLinksMap()).containsOnlyKeys(graph.driveId());
        assertThat(drive.getUnreadDriveItemsOrThrow(graph.driveId()).getItemIdsList()).containsExactly("item-0010");

        // It still cannot be read: reported again, and kept.
        serveItem("item-0010");
        RecordedGraph.Pass second = graph.extract(after(first), WITH_LISTS);
        assertThat(second.errors()).extracting(EntityError::getRef).containsExactly(ref("drive_item", unread));
        assertThat(cursor(second, ref("drive", graph.driveId())).getUnreadDriveItemsMap()).hasSize(1);

        graph.clearFaults();
        graph = new RecordedGraph("security-pass", "security-pass-resumed");
        serveItem("item-0010");
        RecordedGraph.Pass third = graph.extract(after(first), WITH_LISTS);
        assertThat(third.errors()).isEmpty();
        assertThat(third.changed("drive_item")).contains(unread);
        assertThat(cursor(third, ref("drive", graph.driveId())).getUnreadDriveItemsMap()).isEmpty();
    }

    /** Answers the item's own route with the item as the first delta returned it. */
    private void serveItem(String itemId) throws IOException {
        graph.serveFromDelta("security-pass/020", graph.driveId(), itemId);
    }

    @Test
    void anItemThatIsGoneByTheNextPassIsNotReportedAgain() throws Exception {
        graph.fault("/items/item-0010/listItem", RecordedGraph.FORBIDDEN, ALWAYS);
        RecordedGraph.Pass first = graph.extract(secured().build(), WITH_LISTS);
        assertThat(first.errors()).hasSize(1);

        RecordedGraph.Pass second = graph.extract(after(first), WITH_LISTS);

        assertThat(second.errors()).isEmpty();
        assertThat(second.changed("drive_item")).doesNotContain(graph.driveId() + "/item-0010");
        assertThat(cursor(second, ref("drive", graph.driveId())).getUnreadDriveItemsMap()).isEmpty();
    }

    @Test
    void aListThatCannotBeReadIsReportedAndTheRestOfTheSiteCompletes() throws Exception {
        graph.fault("/lists/" + COVERAGE_LIST + "/items/delta", RecordedGraph.NOT_FOUND, ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef()).isEqualTo(ref("list", list(COVERAGE_LIST)));
            assertThat(code(error)).isEqualTo(Status.Code.NOT_FOUND);
        });
        assertThat(pass.completed().getFull()).isFalse();
        assertThat(pass.changed("list_item")).containsExactly(list(WRITE_LIST) + "/1");
        assertThat(pass.markers()).containsKeys("drive/" + graph.driveId(), "list/" + list(WRITE_LIST))
                .doesNotContainKey("list/" + list(COVERAGE_LIST));
        // The ACLs of the list's items may be missing, so the site's are not listed in full.
        assertThat(pass.markers().get("site/" + graph.siteId()).getEnumeratedKindsList())
                .contains("list", "drive").doesNotContain("site_acl");
        assertThat(pass.completed().getCursorsList()).extracting(ScopeCursor::getScope)
                .contains(ref("drive", graph.driveId()), ref("list", list(WRITE_LIST)))
                .doesNotContain(ref("list", list(COVERAGE_LIST)));
        // The next pass reads the change log from before this one.
        assertThat(cursor(pass, ref("site", graph.siteId())).getSecurityChangeTokensMap()).isEmpty();
    }

    @Test
    void anItemWhosePermissionsMovedAndCannotBeReadHoldsItsDriveBack() throws Exception {
        RecordedGraph.Pass first = graph.extract(secured().build(), PLAIN);
        CrawlCursor site = cursor(first, ref("site", graph.siteId()));
        assertThat(site.getSecurityChangeTokensMap()).containsOnlyKeys(graph.siteId());
        graph.fault("/items/447/driveItem", RecordedGraph.FORBIDDEN, ALWAYS);

        RecordedGraph.Pass second = graph.extract(after(first), PLAIN);

        assertThat(second.failure()).isNull();
        assertThat(second.errors()).singleElement().satisfies(error -> {
            assertThat(error.getRef()).isEqualTo(ref("drive", graph.driveId()));
            assertThat(error.getStatus().getMessage()).contains("447");
        });
        assertThat(second.markers()).doesNotContainKey("drive/" + graph.driveId())
                .containsKey("list/" + list(WRITE_LIST));
        assertThat(second.completed().getCursorsList()).extracting(ScopeCursor::getScope)
                .doesNotContain(ref("drive", graph.driveId()));
        assertThat(cursor(second, ref("site", graph.siteId()))).isEqualTo(site);
    }

    @Test
    void aLibraryWhosePermissionsSharePointFailsToGiveIsNotSwept() throws Exception {
        graph.fault("lists(guid'" + LIBRARY + "')?$select=HasUniqueRoleAssignments", RecordedGraph.SERVER_ERROR,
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
        assertThat(pass.changed("drive_item")).hasSize(10);
        assertThat(graph.requests()).filteredOn(url -> url.contains("/root/delta")).hasSize(3);
    }

    @Test
    void aPassThatCannotReachGraphEndsAfterTheScopesItCompleted() throws Exception {
        graph.fault("/lists/" + WRITE_LIST + "/items/delta", new ConnectException("connection refused"), ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isInstanceOf(ConnectException.class);
        assertThat(ConnectorErrors.of(pass.failure())).isInstanceOfSatisfying(StatusRuntimeException.class,
                e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(pass.errors()).isEmpty();
        assertThat(pass.markers()).containsKeys("drive/" + graph.driveId(), "list/" + list(COVERAGE_LIST))
                .doesNotContainKeys("list/" + list(WRITE_LIST), "site/" + graph.siteId());
        assertThat(pass.events()).noneMatch(event -> event.hasPassCompleted());
    }

    @Test
    void aSiteThatCannotBeReadIsReported() throws Exception {
        graph.fault("/_api/web/sitegroups", RecordedGraph.FORBIDDEN, 1);

        RecordedGraph.Pass pass = graph.extract(secured().build(), PLAIN);

        assertThat(pass.failure()).isNull();
        assertThat(pass.errors()).extracting(EntityError::getRef).containsExactly(ref("site", graph.siteId()));
        assertThat(pass.markers()).containsOnlyKeys("/");
        assertThat(pass.completed().getCursorsList()).isEmpty();
        assertThat(pass.completed().getFull()).isFalse();
    }

    @Test
    void anErrorOfAKindThePassDoesNotAskForIsNotSent() throws Exception {
        graph.fault("/items/item-0010/listItem", RecordedGraph.FORBIDDEN, ALWAYS);

        RecordedGraph.Pass pass = graph.extract(secured().addAllKinds(List.of("site", "drive")).build(), WITH_LISTS);

        assertThat(pass.errors()).isEmpty();
        assertThat(pass.completed().getErrors()).isZero();
    }
}
