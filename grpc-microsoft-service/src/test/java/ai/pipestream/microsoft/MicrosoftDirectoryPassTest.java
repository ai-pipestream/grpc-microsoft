package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.ChangeSource;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExpiredCursorPolicy;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.DirectoryMember;
import ai.pipestream.microsoft.v1.GraphGroup;
import ai.pipestream.microsoft.v1.GraphGroupMember;
import ai.pipestream.microsoft.v1.GraphUser;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The Entra users, groups and group members of an Extract pass, against a fake Graph and Entra. */
class MicrosoftDirectoryPassTest {

    private static final int RETRIES = 2;
    private static final ChangeOperation UPSERT = ChangeOperation.CHANGE_OPERATION_UPSERT;
    private static final ChangeOperation DELETE = ChangeOperation.CHANGE_OPERATION_DELETE;
    private static final FakeGraphServer.Stub NOT_FOUND =
            FakeGraphServer.error(404, "Request_ResourceNotFound", Map.of());
    /** The first request of each delta. */
    private static final String USERS = "/users/delta?$select=" + GraphPaths.USER_SELECT;
    private static final String GROUPS = "/groups/delta?$select=" + GraphPaths.GROUP_SELECT;
    private static final String MEMBERS = "/groups/delta?$select=members";

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private Server server;
    private ManagedChannel channel;
    private ConnectionContext connection;

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        graph.stub("/tenant-1/oauth2/v2.0/token", "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        service = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS.withReadRetries(RETRIES, Duration.ZERO),
                GrpcTransport.from(Map.of()), MicrosoftSessions.newHttpClient(), InstantSource.fixed(Instant.parse("2026-12-22T12:00:00Z")));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        connection = ConnectionContext.newBuilder().setConnectionId("conn-1")
                .setSettings(Any.pack(ConnectorSettings.newBuilder().setTenantId("tenant-1").setClientId("client-1")
                        .setGraphBaseUrl(graph.baseUrl()).setAuthority(graph.baseUrl()).addSiteIds("site-a").build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret("s3cret").build())).build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        service.close();
        graph.close();
    }

    /**
     * The events of one pass.
     *
     * @param events what was sent, in order
     * @param graph the root its cursors point at
     */
    private record Pass(List<ExtractEvent> events, String graph) {

        List<Change> changes() {
            return events.stream().filter(ExtractEvent::hasChange).map(ExtractEvent::getChange).toList();
        }

        Entity entity(String kind, String nativeId) {
            return changes().stream().map(Change::getEntity).filter(entity -> entity.getRef().equals(ref(kind, nativeId)))
                    .findFirst().orElseThrow();
        }

        List<EntityRef> unread() {
            return events.stream().filter(ExtractEvent::hasEntityError).map(ExtractEvent::getEntityError)
                    .map(EntityError::getRef).toList();
        }

        /** The marker of a group; of the connection for an empty id. */
        List<ScopeCompleted> markers(String groupId) {
            return events.stream().filter(ExtractEvent::hasScopeCompleted).map(ExtractEvent::getScopeCompleted)
                    .filter(marker -> marker.getScope().getNativeId().equals(groupId)).toList();
        }

        ScopeCompleted connection() {
            return markers("").getFirst();
        }

        PassCompleted completed() {
            return events.getLast().getPassCompleted();
        }

        CrawlCursor cursor() {
            assertThat(completed().getCursorsList()).hasSize(1);
            assertThat(completed().getCursors(0).hasScope()).isFalse();
            return CrawlCursors.decode(completed().getCursors(0).getCursor(), graph);
        }
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    private Pass extract(CrawlCursor since, String... kinds) {
        ExtractRequest.Builder request = ExtractRequest.newBuilder().setConnection(connection)
                .addAllKinds(List.of(kinds));
        if (!since.equals(CrawlCursor.getDefaultInstance())) {
            request.addSince(ScopeCursor.newBuilder().setCursor(CrawlCursors.encode(since)));
        }
        return extract(request.build());
    }

    private Pass extract(ExtractRequest request) {
        List<ExtractEvent> events = new ArrayList<>();
        ConnectorServiceGrpc.newBlockingStub(channel).extract(request)
                .forEachRemaining(response -> events.add(response.getEvent()));
        return new Pass(events, graph.baseUrl());
    }

    private CrawlCursor usersAt(String token) {
        return CrawlCursor.newBuilder().setUsersDeltaLink(link("users", token)).build();
    }

    private CrawlCursor groupsAt(String token) {
        return CrawlCursor.newBuilder().setGroupsDeltaLink(link("groups", token)).build();
    }

    private CrawlCursor membersAt(String token) {
        return CrawlCursor.newBuilder().setGroupMembersDeltaLink(link("groups", token)).build();
    }

    private String link(String collection, String token) {
        return graph.baseUrl() + "/" + collection + "/delta?$deltatoken=" + token;
    }

    /** Answers the request of a delta: its first one, or the one of a link's token. */
    private void delta(String request, String collection, String nextToken, String... records) {
        graph.stub(request, MicrosoftFixtures.deltaJson(link(collection, nextToken), records));
    }

    private static String since(String collection, String token) {
        return "/" + collection + "/delta?$deltatoken=" + token;
    }

    private static String user(String id, String name) {
        return "{\"id\":\"" + id + "\",\"displayName\":\"" + name + "\",\"userPrincipalName\":\"" + id
                + "@example.invalid\"}";
    }

    private static String group(String id, String name) {
        return "{\"id\":\"" + id + "\",\"displayName\":\"" + name + "\"}";
    }

    /** What the members delta says of a group. */
    private static String changes(String groupId, String... members) {
        return "{\"id\":\"" + groupId + "\",\"members@delta\":[" + String.join(",", members) + "]}";
    }

    private static String added(String type, String id) {
        return "{\"@odata.type\":\"#microsoft.graph." + type + "\",\"id\":\"" + id + "\"}";
    }

    private static String removed(String id) {
        return "{\"@odata.type\":\"#microsoft.graph.user\",\"id\":\"" + id + "\",\"@removed\":{\"reason\":\"deleted\"}}";
    }

    private static String gone(String id) {
        return "{\"id\":\"" + id + "\",\"@removed\":{\"reason\":\"changed\"}}";
    }

    private static FakeGraphServer.Stub list(String... members) {
        return FakeGraphServer.Stub.json("{\"value\":[" + String.join(",", members) + "]}");
    }

    private static String member(String groupId, String memberId) {
        return "group_member/" + groupId + "/" + memberId;
    }

    @Test
    void aFullPassSendsUsersGroupsAndEachGroupsMembersAndNoSite() throws Exception {
        delta(USERS, "users", "u1", user("user-1", "Ada"), user("user-2", "Grace"));
        delta(GROUPS, "groups", "g1", group("group-1", "Team"), group("group-2", "Empty"));
        delta(MEMBERS, "groups", "m1", changes("group-1", added("user", "user-1")), changes("group-2"),
                changes("group-1", added("group", "group-2")));
        graph.stub("/groups/group-1/members", list("{\"@odata.type\":\"#microsoft.graph.user\",\"id\":\"user-1\","
                + "\"displayName\":\"Ada\"}", added("group", "group-2"), added("device", "device-1")));
        graph.stub("/groups/group-2/members", list());

        Pass pass = extract(CrawlCursor.getDefaultInstance(), "user", "group", "group_member");

        assertThat(graph.requestsTo("/sites/site-a")).isEmpty();
        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef(), Change::getOperation)
                .containsExactly(tuple(ref("user", "user-1"), UPSERT), tuple(ref("user", "user-2"), UPSERT),
                        tuple(ref("group", "group-1"), UPSERT), tuple(ref("group", "group-2"), UPSERT),
                        tuple(ref("group_member", member("group-1", "user-1")), UPSERT),
                        tuple(ref("group_member", member("group-1", "group-2")), UPSERT),
                        tuple(ref("group_member", member("group-1", "device-1")), UPSERT));
        assertThat(pass.changes()).extracting(Change::getSource).containsOnly(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(pass.entity("user", "user-1").getPayload().unpack(GraphUser.class).getDisplayName())
                .isEqualTo("Ada");
        assertThat(pass.entity("group", "group-1").getPayload().unpack(GraphGroup.class).getDisplayName())
                .isEqualTo("Team");
        Entity ada = pass.entity("group_member", member("group-1", "user-1"));
        assertThat(ada.getPayload().unpack(GraphGroupMember.class)).isEqualTo(GraphGroupMember.newBuilder()
                .setGroupId("group-1").setMember(DirectoryMember.newBuilder().setUser(GraphUser.newBuilder()
                        .setId("user-1").setDisplayName("Ada"))).build());
        assertThat(ada.getScope()).isEqualTo(ref("group", "group-1"));
        assertThat(ada.getParentsList()).containsExactly(ref("group", "group-1"));
        assertThat(graph.requestsTo("/groups/group-1")).isEmpty();
        assertThat(graph.requestsTo("/groups/group-1/members")).hasSize(1);
    }

    @Test
    void aFullPassMarksWhatItListedInFull() {
        delta(USERS, "users", "u1", user("user-1", "Ada"), user("user-2", "Grace"));
        delta(GROUPS, "groups", "g1", group("group-1", "Team"));
        delta(MEMBERS, "groups", "m1", changes("group-1", added("user", "user-1")));
        graph.stub("/groups/group-1/members", list(added("user", "user-1")));

        Pass pass = extract(CrawlCursor.getDefaultInstance(), "user", "group", "group_member");

        assertThat(pass.connection().getEnumeratedKindsList()).containsExactly("user", "group");
        assertThat(pass.connection().getEntityCountsMap()).containsOnly(Map.entry("group", 1L), Map.entry("user", 2L));
        assertThat(pass.connection().getReswept()).isFalse();
        ScopeCompleted team = pass.markers("group-1").getFirst();
        assertThat(team.getScope()).isEqualTo(ref("group", "group-1"));
        assertThat(team.getEnumeratedKindsList()).containsExactly("group_member");
        assertThat(team.getEntityCountsMap()).containsExactly(Map.entry("group_member", 1L));
        assertThat(team.getReswept()).isFalse();
        assertThat(pass.completed().getFull()).isTrue();
        assertThat(pass.completed().getErrors()).isZero();
        assertThat(pass.cursor()).isEqualTo(CrawlCursor.newBuilder().setUsersDeltaLink(link("users", "u1"))
                .setGroupsDeltaLink(link("groups", "g1")).setGroupMembersDeltaLink(link("groups", "m1")).build());
    }

    @Test
    void aChangedUserIsReadAgainAndOnlyARemovedOneIsDeleted() {
        delta(since("users", "u1"), "users", "u2", "{\"id\":\"user-1\",\"displayName\":\"Ada L\"}", gone("user-2"),
                "{\"id\":\"user-3\",\"displayName\":\"New\"}");
        graph.stub("/users/user-1", user("user-1", "Ada Lovelace"));
        graph.stub("/users/user-3", NOT_FOUND);

        Pass pass = extract(usersAt("u1").toBuilder().setGroupsDeltaLink(link("groups", "g1")).build(), "user");

        assertThat(graph.requestsTo("/groups/delta")).isEmpty();
        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef().getNativeId(),
                Change::getOperation, Change::getSource).containsExactlyInAnyOrder(
                        tuple("user-1", UPSERT, ChangeSource.CHANGE_SOURCE_INCREMENTAL),
                        tuple("user-2", DELETE, ChangeSource.CHANGE_SOURCE_INCREMENTAL));
        assertThat(pass.entity("user", "user-1").getTitle()).isEqualTo("Ada Lovelace");
        assertThat(graph.requestsTo("/users/user-3")).hasSize(1 + RETRIES);
        assertThat(pass.unread()).containsExactly(ref("user", "user-3"));
        assertThat(pass.connection().getEnumeratedKindsList()).isEmpty();
        assertThat(pass.cursor()).isEqualTo(usersAt("u2").toBuilder().addUnreadUsers("user-3")
                .setGroupsDeltaLink(link("groups", "g1")).build());
    }

    @Test
    void theNextPassReadsWhatTheLastOneCouldNotUntilItIsReadOrRemoved() {
        delta(since("users", "u1"), "users", "u2", "{\"id\":\"user-3\"}", "{\"id\":\"user-4\"}");
        delta(since("users", "u2"), "users", "u3");
        delta(since("users", "u3"), "users", "u4", gone("user-4"));

        Pass first = extract(usersAt("u1"), "user");
        assertThat(first.changes()).isEmpty();
        assertThat(first.cursor()).isEqualTo(usersAt("u2").toBuilder().addUnreadUsers("user-3")
                .addUnreadUsers("user-4").build());

        graph.stub("/users/user-3", user("user-3", "New"));
        Pass second = extract(first.cursor(), "user");
        assertThat(second.changes()).extracting(change -> change.getEntity().getRef().getNativeId(),
                Change::getOperation).containsExactly(tuple("user-3", UPSERT));
        assertThat(second.unread()).containsExactly(ref("user", "user-4"));
        assertThat(second.cursor()).isEqualTo(usersAt("u3").toBuilder().addUnreadUsers("user-4").build());

        Pass third = extract(second.cursor(), "user");
        assertThat(third.changes()).extracting(change -> change.getEntity().getRef().getNativeId(),
                Change::getOperation).containsExactly(tuple("user-4", DELETE));
        assertThat(third.unread()).isEmpty();
        assertThat(third.cursor()).isEqualTo(usersAt("u4"));
    }

    @Test
    void aGroupEntraDoesNotServeYetIsReadAgainUntilItDoes() {
        delta(since("groups", "g1"), "groups", "g2", group("group-1", "New"));
        delta(since("groups", "m1"), "groups", "m2", changes("group-1", added("user", "user-1")));
        graph.stubOnce("/groups/group-1", NOT_FOUND);
        graph.stubOnce("/groups/group-1", NOT_FOUND);
        graph.stub("/groups/group-1", group("group-1", "New"));
        graph.stubOnce("/groups/group-1/members", NOT_FOUND);
        graph.stubOnce("/groups/group-1/members", list());
        graph.stub("/groups/group-1/members", list(added("user", "user-1")));

        Pass pass = extract(groupsAt("g1").toBuilder().mergeFrom(membersAt("m1")).build(), "group", "group_member");

        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef(), Change::getOperation)
                .containsExactly(tuple(ref("group", "group-1"), UPSERT),
                        tuple(ref("group_member", member("group-1", "user-1")), UPSERT));
        assertThat(pass.unread()).isEmpty();
        assertThat(pass.markers("group-1")).hasSize(1);
        assertThat(pass.cursor()).isEqualTo(groupsAt("g2").toBuilder().mergeFrom(membersAt("m2")).build());
    }

    @Test
    void aNewMemberTheListLeavesOutIsWaitedForAndTheOthersAreSentOnce() {
        delta(since("groups", "m1"), "groups", "m2", changes("group-1", added("user", "user-2")));
        graph.stubOnce("/groups/group-1/members", list(added("user", "user-1")));
        graph.stub("/groups/group-1/members", list(added("user", "user-1"), added("user", "user-2")));

        Pass pass = extract(membersAt("m1"), "group_member");

        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef().getNativeId())
                .containsExactly(member("group-1", "user-1"), member("group-1", "user-2"));
        assertThat(pass.markers("group-1").getFirst().getEntityCountsMap())
                .containsExactly(Map.entry("group_member", 2L));
        assertThat(pass.cursor()).isEqualTo(membersAt("m2"));
    }

    @Test
    void aGroupWhoseNewMemberNeverShowsIsAnErrorWithoutAMarkerAndReadAgainByTheNextPass() {
        delta(since("groups", "m1"), "groups", "m2", changes("group-1", added("user", "user-2")));
        delta(since("groups", "m2"), "groups", "m3");
        graph.stub("/groups/group-1/members", list(added("user", "user-1")));

        Pass pass = extract(membersAt("m1"), "group_member");

        assertThat(graph.requestsTo("/groups/group-1/members")).hasSize(1 + RETRIES);
        assertThat(pass.unread()).containsExactly(ref("group", "group-1"));
        assertThat(pass.events().stream().filter(ExtractEvent::hasEntityError).findFirst().orElseThrow()
                .getEntityError().getStatus()).satisfies(status -> {
                    assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE.value());
                    assertThat(status.getMessage()).startsWith("Graph's list of the members of group group-1");
                });
        assertThat(pass.markers("group-1")).isEmpty();
        assertThat(pass.cursor()).isEqualTo(membersAt("m2").toBuilder().addUnreadGroupMembers("group-1").build());

        Pass next = extract(pass.cursor(), "group_member");

        assertThat(next.unread()).isEmpty();
        assertThat(next.markers("group-1")).hasSize(1);
        assertThat(next.cursor()).isEqualTo(membersAt("m3"));
    }

    @Test
    void aRemovedMemberIsDeletedEvenWhenTheListStillHoldsIt() {
        delta(since("groups", "m1"), "groups", "m2", changes("group-1", added("user", "user-1"), removed("user-2")),
                changes("group-1", removed("user-1"), removed("user-3")), changes("group-1", added("user", "user-3")));
        graph.stub("/groups/group-1/members", list(added("user", "user-1"), added("user", "user-3"),
                added("user", "user-4")));

        Pass pass = extract(membersAt("m1"), "group_member");

        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef().getNativeId(),
                Change::getOperation).containsExactly(
                        tuple(member("group-1", "user-2"), DELETE), tuple(member("group-1", "user-1"), DELETE),
                        tuple(member("group-1", "user-3"), DELETE), tuple(member("group-1", "user-3"), UPSERT),
                        tuple(member("group-1", "user-4"), UPSERT));
        assertThat(pass.entity("group_member", member("group-1", "user-2")).getScope())
                .isEqualTo(ref("group", "group-1"));
        assertThat(pass.markers("group-1").getFirst().getEnumeratedKindsList()).containsExactly("group_member");
    }

    @Test
    void aMemberGraphsListIsKnownToLeaveOutIsNotWaitedFor() {
        delta(since("groups", "m1"), "groups", "m2", changes("group-1", added("servicePrincipal", "app-1")));
        graph.stub("/groups/group-1/members", list());

        Pass pass = extract(membersAt("m1"), "group_member");

        assertThat(graph.requestsTo("/groups/group-1/members")).hasSize(1);
        assertThat(pass.unread()).isEmpty();
    }

    @Test
    void aGroupWhoseMembersCannotBeListedIsAnErrorAndTheOthersAreRead() {
        delta(since("groups", "m1"), "groups", "m2", changes("group-1", added("user", "user-1")), changes("group-2"));
        graph.stub("/groups/group-1/members", FakeGraphServer.error(403, "Authorization_RequestDenied", Map.of()));
        graph.stub("/groups/group-2/members", list(added("user", "user-1")));

        Pass pass = extract(membersAt("m1"), "group_member");

        assertThat(graph.requestsTo("/groups/group-1/members")).hasSize(1);
        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef().getNativeId())
                .containsExactly(member("group-2", "user-1"));
        assertThat(pass.unread()).containsExactly(ref("group", "group-1"));
        assertThat(pass.markers("group-1")).isEmpty();
        assertThat(pass.markers("group-2")).hasSize(1);
        assertThat(pass.completed().getErrors()).isEqualTo(1);
        assertThat(pass.cursor().getUnreadGroupMembersList()).containsExactly("group-1");
    }

    @Test
    void theMembersOfARemovedGroupAreListedAsNone() {
        delta(since("groups", "g1"), "groups", "g2", gone("group-1"));
        delta(since("groups", "m1"), "groups", "m2", gone("group-1"));

        Pass pass = extract(groupsAt("g1").toBuilder().mergeFrom(membersAt("m1")).addUnreadGroups("group-1")
                .addUnreadGroupMembers("group-1").build(), "group", "group_member");

        assertThat(graph.requestsTo("/groups/group-1")).isEmpty();
        assertThat(graph.requestsTo("/groups/group-1/members")).isEmpty();
        assertThat(pass.changes()).extracting(change -> change.getEntity().getRef(), Change::getOperation)
                .containsExactly(tuple(ref("group", "group-1"), DELETE));
        assertThat(pass.markers("group-1").getFirst().getEnumeratedKindsList()).containsExactly("group_member");
        assertThat(pass.cursor()).isEqualTo(groupsAt("g2").toBuilder().mergeFrom(membersAt("m2")).build());
    }

    @Test
    void theMembersOfALargeGroupAreSentPageByPage() {
        delta(MEMBERS, "groups", "m1", changes("group-1", added("user", "user-0")));
        String second = graph.baseUrl() + "/groups/group-1/members?$skiptoken=page-2";
        graph.stub("/groups/group-1/members?$top=999", MicrosoftFixtures.pageJson(second,
                IntStream.range(0, 999).mapToObj(i -> added("user", "user-" + i)).toArray(String[]::new)));
        graph.stub("/groups/group-1/members?$skiptoken=page-2", list(added("user", "user-999")));

        Pass pass = extract(CrawlCursor.getDefaultInstance(), "group_member");

        assertThat(pass.changes()).hasSize(1000);
        assertThat(pass.changes()).allSatisfy(change ->
                assertThat(change.getEntity().getPayload().unpack(GraphGroupMember.class).getGroupId())
                        .isEqualTo("group-1"));
        assertThat(pass.markers("group-1").getFirst().getEntityCountsMap())
                .containsExactly(Map.entry("group_member", 1000L));
    }

    @Test
    void morePrincipalsThanACursorNamesKeepTheLinkWhereItWas() {
        String[] changed = IntStream.rangeClosed(0, ItemSweep.UNREAD_LIMIT)
                .mapToObj(i -> "{\"id\":\"user-" + i + "\"}").toArray(String[]::new);
        delta(since("users", "u1"), "users", "u2", changed);

        Pass pass = extract(usersAt("u1").toBuilder().addUnreadUsers("user-x").build(), "user");

        assertThat(pass.unread()).hasSize(changed.length + 1);
        assertThat(pass.cursor()).isEqualTo(usersAt("u1").toBuilder().addUnreadUsers("user-x").build());
    }

    @Test
    void anExpiredCursorFailsThePassUnlessItAsksForAResweep() throws Exception {
        FakeGraphServer.Stub expired = FakeGraphServer.error(410, "syncStateNotFound", Map.of());
        graph.stub(since("groups", "stale-g"), expired);
        graph.stub(since("groups", "stale-m"), expired);
        delta(GROUPS, "groups", "g2", group("group-1", "Team"));
        delta(MEMBERS, "groups", "m2", changes("group-1"));
        graph.stub("/groups/group-1/members", list());
        CrawlCursor stale = groupsAt("stale-g").toBuilder().mergeFrom(membersAt("stale-m"))
                .addUnreadGroupMembers("group-9").build();
        ExtractRequest request = ExtractRequest.newBuilder().setConnection(connection).addKinds("group_member")
                .addSince(ScopeCursor.newBuilder().setCursor(CrawlCursors.encode(stale))).build();

        StatusRuntimeException failed = assertThrows(StatusRuntimeException.class, () -> extract(request));
        assertThat(failed.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        ErrorInfo info = StatusProto.fromThrowable(failed).getDetails(0).unpack(ErrorInfo.class);
        assertThat(info.getReason()).isEqualTo("CURSOR_EXPIRED");
        assertThat(info.getMetadataMap()).containsEntry("scope", "microsoft:conn-1");

        Pass pass = extract(request.toBuilder().addKinds("group")
                .setOnExpiredCursor(ExpiredCursorPolicy.EXPIRED_CURSOR_POLICY_RESWEEP).build());

        assertThat(pass.changes()).extracting(Change::getSource).containsExactly(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(pass.connection().getEnumeratedKindsList()).containsExactly("group");
        assertThat(pass.connection().getReswept()).isTrue();
        assertThat(pass.markers("group-1").getFirst().getReswept()).isTrue();
        assertThat(pass.cursor()).isEqualTo(groupsAt("g2").toBuilder().mergeFrom(membersAt("m2")).build());
    }
}
