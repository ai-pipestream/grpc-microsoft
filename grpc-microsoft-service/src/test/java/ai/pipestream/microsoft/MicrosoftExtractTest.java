package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.pipestream.integration.v1.Action;
import ai.pipestream.integration.v1.ActionSupport;
import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.ChangeSource;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DescribeRequest;
import ai.pipestream.integration.v1.EntityKind;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExpiredCursorPolicy;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DegradedProjection;
import ai.pipestream.microsoft.v1.DegradedProjections;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.SweepProgress;
import ai.pipestream.microsoft.v1.ListItemInclude;
import ai.pipestream.microsoft.v1.CrawlCursor;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Extract of the Microsoft ConnectorService against a fake Graph and Entra. */
class MicrosoftExtractTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";
    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private Server server;
    private ManagedChannel channel;
    private ConnectorServiceGrpc.ConnectorServiceBlockingStub stub;

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        graph.stub(TOKEN, "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        service = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                TestTransport.PLAINTEXT, MicrosoftSessions.newHttpClient(),
                InstantSource.fixed(NOW));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = ConnectorServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        service.close();
        graph.close();
    }

    private ConnectionContext connection(Function<ConnectorSettings.Builder, ConnectorSettings.Builder> settings) {
        ConnectorSettings.Builder base = ConnectorSettings.newBuilder().setTenantId("tenant-1")
                .setClientId("client-1").setGraphBaseUrl(graph.baseUrl()).setAuthority(graph.baseUrl());
        return ConnectionContext.newBuilder().setConnectionId("conn-1")
                .setSettings(Any.pack(settings.apply(base).build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret("s3cret").build())).build();
    }

    private ConnectionContext siteA() {
        return connection(settings -> settings.addSiteIds("site-a"));
    }

    private String link(String drive, String token) {
        return graph.baseUrl() + "/drives/" + drive + "/root/delta?token=" + token;
    }

    private void stubSiteA(String... drives) {
        graph.stub("/sites/site-a", MicrosoftFixtures.siteJson("site-a", "a"));
        List<String> json = new ArrayList<>();
        for (String drive : drives) {
            json.add(MicrosoftFixtures.driveJson(drive, "Docs-" + drive));
        }
        graph.stub("/sites/site-a/drives", MicrosoftFixtures.drivesJson(json.toArray(String[]::new)));
    }

    private List<ExtractEvent> extract(ExtractRequest request) {
        List<ExtractEvent> events = new ArrayList<>();
        stub.extract(request).forEachRemaining(response -> events.add(response.getEvent()));
        return events;
    }

    private static List<Change> changes(List<ExtractEvent> events) {
        return events.stream().filter(ExtractEvent::hasChange).map(ExtractEvent::getChange).toList();
    }

    private static List<ScopeCompleted> markers(List<ExtractEvent> events) {
        return events.stream().filter(ExtractEvent::hasScopeCompleted).map(ExtractEvent::getScopeCompleted).toList();
    }

    private static ScopeCompleted marker(List<ExtractEvent> events, String kind, String nativeId) {
        return markers(events).stream()
                .filter(m -> m.getScope().getKind().equals(kind) && m.getScope().getNativeId().equals(nativeId))
                .findFirst().orElseThrow();
    }

    private static ScopeCompleted connectionMarker(List<ExtractEvent> events) {
        return markers(events).stream().filter(m -> !m.hasScope()).findFirst().orElseThrow();
    }

    private static PassCompleted pass(List<ExtractEvent> events) {
        assertThat(events.getLast().hasPassCompleted()).isTrue();
        return events.getLast().getPassCompleted();
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    private ScopeCursor driveCursor(String drive, String token) {
        return ScopeCursor.newBuilder().setScope(ref("drive", drive)).setCursor(CrawlCursors.encode(
                CrawlCursor.newBuilder().putDriveDeltaLinks(drive, link(drive, token)).build())).build();
    }

    private static ErrorInfo errorInfo(StatusRuntimeException e) throws InvalidProtocolBufferException {
        for (Any detail : StatusProto.fromThrowable(e).getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                return detail.unpack(ErrorInfo.class);
            }
        }
        return ErrorInfo.getDefaultInstance();
    }

    @Test
    void describeDeclaresExtractOnEveryKindAPassEmits() {
        List<EntityKind> kinds = stub.describe(DescribeRequest.getDefaultInstance()).getConnector().getKindsList();

        for (EntityKind kind : kinds) {
            List<String> options = kind.getActionsList().stream()
                    .filter(action -> action.getAction() == Action.ACTION_EXTRACT)
                    .map(ActionSupport::getOptionsType).toList();
            assertThat(options).as(kind.getKind()).isEqualTo(MicrosoftExtract.EXTRACTED.contains(kind.getKind())
                    ? List.of(ExtractOptions.getDescriptor().getFullName()) : List.of());
        }
        assertThat(kinds).filteredOn(kind -> kind.getCapabilities().getReportsAccess()).extracting(EntityKind::getKind)
                .containsExactlyInAnyOrder("site", "drive", "drive_item", "list", "list_item");
        assertThat(kinds).filteredOn(kind -> kind.getCapabilities().getIncrementalReportsDeletes())
                .extracting(EntityKind::getKind).containsExactlyInAnyOrder("drive_item", "list_item", "user", "group", "group_member");
    }

    @Test
    void aFullPassSendsEverySweepWithItsMarkersAndCursors() throws Exception {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "d1"),
                MicrosoftFixtures.rootJson("drive-1"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder().setConnection(siteA()).build());

        List<Change> changes = changes(events);
        assertThat(changes).extracting(c -> c.getEntity().getRef().getKind() + ":" + c.getEntity().getRef()
                .getNativeId()).containsExactly("site:site-a", "drive:drive-1", "drive_item:drive-1/root",
                "drive_item:drive-1/file-1");
        assertThat(changes).allMatch(c -> c.getOperation() == ChangeOperation.CHANGE_OPERATION_UPSERT)
                .allMatch(c -> c.getSource() == ChangeSource.CHANGE_SOURCE_CRAWL)
                .allMatch(c -> c.getEntity().getObservedAt().getSeconds() == NOW.getEpochSecond());
        Change file = changes.get(3);
        assertThat(file.getEntity().getScope()).isEqualTo(ref("drive", "drive-1"));
        assertThat(file.getEntity().getParentsList()).containsExactly(ref("drive_item", "drive-1/root"));
        assertThat(file.getEntity().getContent().getReference()).isEqualTo("/drives/drive-1/items/file-1");
        assertThat(file.getEntity().hasAccess()).isFalse();
        assertThat(file.getEntity().getPayload().unpack(DriveItem.class).getName()).isEqualTo("notes.txt");
        assertThat(changes.get(1).getEntity().getScope()).isEqualTo(ref("site", "site-a"));

        ScopeCompleted drive = marker(events, "drive", "drive-1");
        assertThat(drive.getEnumeratedKindsList()).containsExactly("drive_item");
        assertThat(drive.getReswept()).isFalse();
        assertThat(drive.getEntityCountsMap()).containsExactly(Map.entry("drive_item", 2L));
        ScopeCompleted site = marker(events, "site", "site-a");
        assertThat(site.getEnumeratedKindsList()).containsExactly("drive");
        assertThat(site.getEntityCountsMap()).containsExactly(Map.entry("drive", 1L));
        assertThat(connectionMarker(events).getEnumeratedKindsList()).containsExactly("site");
        assertThat(connectionMarker(events).getEntityCountsMap()).containsExactly(Map.entry("site", 1L));

        PassCompleted pass = pass(events);
        assertThat(pass.getFull()).isTrue();
        assertThat(pass.getEntityCountsMap()).containsEntry("site", 1L).containsEntry("drive", 1L)
                .containsEntry("drive_item", 2L);
        assertThat(drive.getCursor()).isEqualTo(driveCursor("drive-1", "d1").getCursor());
        assertThat(site.getCursor()).isEmpty();
        assertThat(connectionMarker(events).getCursor()).isEmpty();
        assertThat(pass.getCursorsList()).isEmpty();
    }

    @Test
    void aPassReportsEachReadGraphAnsweredWithoutItsQueryInTheTrailer() {
        stubSiteA("drive-1", "drive-2");
        String rejected = "Parsing OData Select and Expand failed: Could not find a property named "
                + "'sharepointIds' on type 'microsoft.graph.driveItem'.";
        for (String drive : List.of("drive-1", "drive-2")) {
            graph.stub("/drives/" + drive + "/root/delta?$select=" + GraphPaths.driveItemSelect(false),
                    new FakeGraphServer.Stub(400, ("{\"error\":{\"code\":\"BadRequest\",\"message\":\""
                            + rejected + "\"}}").getBytes(StandardCharsets.UTF_8),
                            Map.of("content-type", "application/json")));
            graph.stub("/drives/" + drive + "/root/delta", MicrosoftFixtures.deltaJson(link(drive, "t1"),
                    MicrosoftFixtures.fileJson("f-" + drive, "a.txt", drive)));
        }
        AtomicReference<Metadata> trailers = new AtomicReference<>();

        List<ExtractEvent> events = new ArrayList<>();
        stub.withInterceptors(MetadataUtils.newCaptureMetadataInterceptor(new AtomicReference<>(), trailers))
                .extract(ExtractRequest.newBuilder().setConnection(siteA()).build())
                .forEachRemaining(response -> events.add(response.getEvent()));

        assertThat(changes(events)).extracting(c -> c.getEntity().getRef().getNativeId())
                .contains("drive-1/f-drive-1", "drive-2/f-drive-2");
        DegradedProjections degraded = trailers.get().get(ProjectionReport.TRAILER);
        assertThat(degraded.getProjectionsList()).extracting(DegradedProjection::getRoute,
                DegradedProjection::getReads).containsExactly(tuple("/drives/drive-1/root/delta", 2L));
    }

    @Test
    void aPassFromCursorsSendsChangesAndDeletesAndListsNothingInFull() {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta?token=d1", MicrosoftFixtures.deltaJson(link("drive-1", "d2"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"),
                MicrosoftFixtures.deletedJson("file-2", "drive-1")));

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder().setConnection(siteA())
                .addSince(driveCursor("drive-1", "d1")).build());

        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).extracting(r -> r.query())
                .containsExactly("token=d1");
        Change deleted = changes(events).stream()
                .filter(c -> c.getEntity().getRef().getNativeId().equals("drive-1/file-2")).findFirst().orElseThrow();
        assertThat(deleted.getOperation()).isEqualTo(ChangeOperation.CHANGE_OPERATION_DELETE);
        assertThat(deleted.getSource()).isEqualTo(ChangeSource.CHANGE_SOURCE_INCREMENTAL);
        assertThat(deleted.getEntity().hasPayload()).isFalse();
        assertThat(deleted.getEntity().getScope()).isEqualTo(ref("drive", "drive-1"));
        assertThat(marker(events, "drive", "drive-1").getEnumeratedKindsList()).isEmpty();
        assertThat(marker(events, "drive", "drive-1").getEntityCountsMap())
                .containsExactly(Map.entry("drive_item", 1L));
        assertThat(pass(events).getFull()).isFalse();
        assertThat(PassCursors.of(events)).containsExactly(driveCursor("drive-1", "d2"));
    }

    @Test
    void aPassUsesTheCursorsOfWhatItReadsAndIgnoresTheOthersOfItsConnection() {
        stubSiteA("drive-1", "drive-2");
        graph.stub("/drives/drive-1/root/delta?token=d1", MicrosoftFixtures.deltaJson(link("drive-1", "d2")));
        graph.stub("/drives/drive-2/root/delta", MicrosoftFixtures.deltaJson(link("drive-2", "n1"),
                MicrosoftFixtures.fileJson("file-2", "new.txt", "drive-2")));
        String otherList = CrawlCursors.listKey("site-b", "list-b");
        List<ScopeCursor> others = List.of(driveCursor("drive-b", "b1"),
                ScopeCursor.newBuilder().setScope(ref("list", otherList)).setCursor(CrawlCursors.encode(
                        CrawlCursor.newBuilder().putListDeltaLinks(otherList,
                                graph.baseUrl() + "/sites/site-b/lists/list-b/items/delta?token=b1").build())).build(),
                ScopeCursor.newBuilder().setCursor(CrawlCursors.encode(CrawlCursor.newBuilder()
                        .setUsersDeltaLink(graph.baseUrl() + "/users/delta?token=u1").build())).build());
        ExtractRequest request = ExtractRequest.newBuilder()
                .setConnection(connection(settings -> settings.addSiteIds("site-a").addSiteIds("site-b")))
                .addScope(ref("site", "site-a")).addAllSince(others).build();

        List<ExtractEvent> resumed = extract(request.toBuilder().addSince(driveCursor("drive-1", "d1")).build());

        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).extracting(r -> r.query())
                .containsExactly("token=d1");
        assertThat(pass(resumed).getFull()).isFalse();
        assertThat(marker(resumed, "drive", "drive-1").getEnumeratedKindsList()).isEmpty();
        assertThat(marker(resumed, "drive", "drive-2").getEnumeratedKindsList()).containsExactly("drive_item");
        assertThat(PassCursors.of(resumed)).containsExactly(driveCursor("drive-1", "d2"),
                driveCursor("drive-2", "n1"));

        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "n1")));
        List<ExtractEvent> full = extract(request);

        assertThat(pass(full).getFull()).isTrue();
        assertThat(changes(full)).extracting(Change::getSource).containsOnly(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(marker(full, "site", "site-a").getEnumeratedKindsList()).containsExactly("drive");
        assertThat(PassCursors.of(full)).containsExactly(driveCursor("drive-1", "n1"), driveCursor("drive-2", "n1"));
        assertThat(graph.requestsTo("/sites/site-b")).isEmpty();
        assertThat(graph.requestsTo("/drives/drive-b/root/delta")).isEmpty();
        assertThat(graph.requestsTo("/users/delta")).isEmpty();
    }

    @Test
    void aDirectoryPassWithCursorsOfDrivesAloneIsAFullOne() {
        graph.stub("/users/delta", "{\"value\":[],\"@odata.deltaLink\":\"" + graph.baseUrl()
                + "/users/delta?token=u1\"}");
        graph.stub("/users/delta?token=u1", "{\"value\":[],\"@odata.deltaLink\":\"" + graph.baseUrl()
                + "/users/delta?token=u2\"}");
        ExtractRequest request = ExtractRequest.newBuilder().setConnection(siteA()).addKinds("user")
                .addSince(driveCursor("drive-1", "d1")).build();

        List<ExtractEvent> first = extract(request);
        List<ExtractEvent> second = extract(request.toBuilder().addAllSince(PassCursors.of(first)).build());

        assertThat(pass(first).getFull()).isTrue();
        assertThat(connectionMarker(first).getEnumeratedKindsList()).containsExactly("user");
        assertThat(pass(second).getFull()).isFalse();
        assertThat(connectionMarker(second).getEnumeratedKindsList()).isEmpty();
    }

    @Test
    void anExpiredCursorFailsThePassUnlessItAsksForAResweep() throws Exception {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta?token=stale", FakeGraphServer.error(410,
                "resyncChangesApplyDifferences", Map.of("Location", link("drive-1", "fresh"))));
        graph.stub("/drives/drive-1/root/delta?token=fresh", MicrosoftFixtures.deltaJson(link("drive-1", "d3"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        ExtractRequest request = ExtractRequest.newBuilder().setConnection(siteA())
                .addSince(driveCursor("drive-1", "stale")).build();

        StatusRuntimeException failed = assertThrows(StatusRuntimeException.class,
                () -> extract(request));
        assertThat(failed.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(errorInfo(failed).getReason()).isEqualTo("CURSOR_EXPIRED");
        assertThat(errorInfo(failed).getMetadataMap()).containsEntry("scope", "microsoft:conn-1:drive:drive-1");
        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).extracting(r -> r.query())
                .containsExactly("token=stale");

        List<ExtractEvent> events = extract(request.toBuilder()
                .setOnExpiredCursor(ExpiredCursorPolicy.EXPIRED_CURSOR_POLICY_RESWEEP).build());

        ScopeCompleted drive = marker(events, "drive", "drive-1");
        assertThat(drive.getReswept()).isTrue();
        assertThat(drive.getEnumeratedKindsList()).containsExactly("drive_item");
        assertThat(changes(events)).filteredOn(c -> c.getEntity().getRef().getNativeId().equals("drive-1/file-1"))
                .extracting(Change::getSource).containsExactly(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(PassCursors.of(events)).containsExactly(driveCursor("drive-1", "d3"));
    }

    @Test
    void theConnectionsDriveIdsLeaveOtherDrivesOfASiteOut() {
        stubSiteA("drive-1", "drive-2");
        graph.stub("/drives/drive-2/root/delta", MicrosoftFixtures.deltaJson(link("drive-2", "d1"),
                MicrosoftFixtures.rootJson("drive-2")));

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder()
                .setConnection(connection(settings -> settings.addSiteIds("site-a").addDriveIds("drive-2")))
                .build());

        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).isEmpty();
        assertThat(changes(events)).extracting(c -> c.getEntity().getRef().getNativeId())
                .containsExactly("site-a", "drive-2", "drive-2/root");
        assertThat(PassCursors.of(events)).containsExactly(driveCursor("drive-2", "d1"));
    }

    @Test
    void withoutSiteIdsAPassCoversEverySiteButPersonalOnes() {
        graph.stub("/sites/getAllSites", MicrosoftFixtures.sitesJson(MicrosoftFixtures.siteJson("site-a", "a"),
                "{\"id\":\"site-me\",\"name\":\"me\",\"isPersonalSite\":true}"));
        stubSiteA();

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder()
                .setConnection(connection(settings -> settings)).build());

        assertThat(changes(events)).extracting(c -> c.getEntity().getRef().getNativeId()).containsExactly("site-a");
        assertThat(markers(events)).extracting(m -> m.getScope().getNativeId()).containsExactly("site-a", "");
        assertThat(graph.requestsTo("/sites/site-me")).isEmpty();
    }

    @Test
    void kindsAndAScopeNarrowWhatIsSentAndListedInFull() {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "d1"),
                MicrosoftFixtures.rootJson("drive-1")));

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder().setConnection(siteA())
                .addScope(ref("site", "site-a")).addKinds("drive_item").setMetadataOnly(true).build());

        assertThat(changes(events)).extracting(c -> c.getEntity().getRef().getKind()).containsExactly("drive_item");
        assertThat(changes(events)).allMatch(c -> c.getEntity().getPartial());
        assertThat(marker(events, "drive", "drive-1").getEnumeratedKindsList()).containsExactly("drive_item");
        assertThat(marker(events, "site", "site-a").getEnumeratedKindsList()).isEmpty();
        assertThat(connectionMarker(events).getEnumeratedKindsList()).isEmpty();
        assertThat(pass(events).getEntityCountsMap()).containsExactly(Map.entry("drive_item", 1L));
    }

    @Test
    void aPassWithListsListsTheSitesListsAndEachListsItemsInFull() {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "d1"),
                MicrosoftFixtures.rootJson("drive-1")));
        graph.stub("/sites/site-a/lists", """
                {"value":[{"id":"L1","name":"Tasks","list":{"template":"genericList"}},
                          {"id":"L0","name":"Docs","list":{"template":"documentLibrary"}}]}
                """);
        graph.stub("/sites/site-a/lists/L1/items/delta", MicrosoftFixtures.deltaJson(
                graph.baseUrl() + "/sites/site-a/lists/L1/items/delta?token=l1",
                "{\"id\":\"1\",\"fields\":{\"Title\":\"T\"}}"));

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder().setConnection(siteA())
                .setOptions(Any.pack(ExtractOptions.newBuilder().setIncludeLists(true).build())).build());

        assertThat(graph.requestsTo("/sites/site-a/lists/L0/items/delta")).isEmpty();
        assertThat(marker(events, "site", "site-a").getEnumeratedKindsList()).containsExactly("drive", "list");
        assertThat(marker(events, "list", "site-a/L1").getEnumeratedKindsList()).containsExactly("list_item");
        assertThat(changes(events)).extracting(c -> c.getEntity().getRef().getKind())
                .contains("list", "list_item");
    }

    @Test
    void optionsThatChangeAPayloadMakeOnlyThatKindPartial() {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "d1"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        graph.stub("/drives/drive-1/items/file-1/permissions", "{\"value\":[]}");
        graph.stub("/sites/site-a/lists", """
                {"value":[{"id":"L1","name":"Tasks","list":{"template":"genericList"}}]}
                """);
        graph.stub("/sites/site-a/lists/L1/items/delta", MicrosoftFixtures.deltaJson(
                graph.baseUrl() + "/sites/site-a/lists/L1/items/delta?token=l1",
                "{\"id\":\"1\",\"fields\":{\"Title\":\"T\"}}"));
        graph.stub("/sites/site-a/lists/L1/items/1/permissions", "{\"value\":[]}");
        ExtractOptions plain = ExtractOptions.newBuilder().setIncludeLists(true).build();

        assertThat(partialKinds(plain)).isEmpty();
        assertThat(partialKinds(plain.toBuilder().setItemInclude(DriveItemInclude.newBuilder()
                .setListColumns(true)).build())).isEmpty();
        assertThat(partialKinds(plain.toBuilder().setItemInclude(DriveItemInclude.newBuilder()
                .setListColumns(true).setPermissions(true)).build())).containsExactly("drive_item");
        assertThat(partialKinds(plain.toBuilder().setItemInclude(DriveItemInclude.getDefaultInstance()).build()))
                .containsExactly("drive_item");
        assertThat(partialKinds(plain.toBuilder().setListItemInclude(ListItemInclude.newBuilder()
                .setPermissions(true)).build())).containsExactly("list_item");
    }

    /** The kinds a pass with {@code options} sends as partial envelopes. */
    private Set<String> partialKinds(ExtractOptions options) {
        Set<String> partial = new HashSet<>();
        for (Change change : changes(extract(ExtractRequest.newBuilder().setConnection(siteA())
                .setOptions(Any.pack(options)).build()))) {
            if (change.getEntity().getPartial()) {
                partial.add(change.getEntity().getRef().getKind());
            }
        }
        return partial;
    }

    @Test
    void aFolderPathListsNoDriveInFull() {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root:/Shared:", "{\"id\":\"folder-1\"}");
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "d1"),
                MicrosoftFixtures.rootJson("drive-1")));

        List<ExtractEvent> events = extract(ExtractRequest.newBuilder().setConnection(siteA())
                .setOptions(Any.pack(ExtractOptions.newBuilder().setFolderPath("/Shared").build())).build());

        assertThat(marker(events, "drive", "drive-1").getEnumeratedKindsList()).isEmpty();
        assertThat(marker(events, "site", "site-a").getEnumeratedKindsList()).containsExactly("drive");
    }

    @Test
    void aFolderIsMissingOnlyWhenNoDriveOfThePassHasIt() {
        stubSiteA("drive-1", "drive-2");
        String missing = "{\"error\":{\"code\":\"itemNotFound\",\"message\":\"The resource could not be found.\"}}";
        graph.stub("/drives/drive-1/root:/Shared:", FakeGraphServer.json(404, missing, Map.of()));
        graph.stub("/drives/drive-2/root:/Shared:", "{\"id\":\"folder-1\"}");
        graph.stub("/drives/drive-2/root/delta", MicrosoftFixtures.deltaJson(link("drive-2", "d1"),
                MicrosoftFixtures.rootJson("drive-2")));
        ExtractRequest request = ExtractRequest.newBuilder().setConnection(siteA())
                .setOptions(Any.pack(ExtractOptions.newBuilder().setFolderPath("/Shared").build())).build();

        List<ExtractEvent> one = extract(request);

        assertThat(one).noneMatch(ExtractEvent::hasEntityError);
        assertThat(pass(one).getErrors()).isZero();
        assertThat(markers(one)).extracting(marker -> marker.getScope().getNativeId())
                .contains("drive-2").doesNotContain("drive-1");

        // A file at the path is no folder.
        graph.stub("/drives/drive-2/root:/Shared:", "{\"id\":\"file-1\",\"file\":{}}");

        List<ExtractEvent> none = extract(request);

        assertThat(none).filteredOn(ExtractEvent::hasEntityError).extracting(ExtractEvent::getEntityError)
                .allSatisfy(error -> {
                    assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND.value());
                    assertThat(error.getStatus().getMessage()).contains("no folder /Shared");
                })
                .extracting(error -> error.getRef().getNativeId()).containsExactly("drive-1", "drive-2");
        assertThat(pass(none).getErrors()).isEqualTo(2);
    }

    @Test
    void aDriveWithMoreUnreadItemsThanTheCursorNamesIsSweptFromTheSamePlaceAgain() {
        stubSiteA("drive-1");
        String[] files = new String[ItemSweep.UNREAD_LIMIT + 2];
        for (int i = 0; i < files.length; i++) {
            files[i] = MicrosoftFixtures.fileJson("file-" + i, i + ".txt", "drive-1");
            if (i > 0) {
                graph.stub("/drives/drive-1/items/file-" + i + "/listItem", FakeGraphServer.json(403,
                        "{\"error\":{\"code\":\"accessDenied\",\"message\":\"Access denied\"}}", Map.of()));
            }
        }
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("drive-1", "d1"), files));

        List<ExtractEvent> full = extract(ExtractRequest.newBuilder().setConnection(siteA()).build());

        assertThat(full).filteredOn(ExtractEvent::hasEntityError).hasSize(ItemSweep.UNREAD_LIMIT + 1);
        assertThat(changes(full)).extracting(c -> c.getEntity().getRef().getNativeId()).contains("drive-1/file-0");
        assertThat(marker(full, "drive", "drive-1").getEnumeratedKindsList()).containsExactly("drive_item");
        assertThat(pass(full).getErrors()).isEqualTo(ItemSweep.UNREAD_LIMIT + 1);
        // An empty cursor: the drive is enumerated in full again.
        assertThat(marker(full, "drive", "drive-1").getCursor()).isEmpty();
        assertThat(pass(full).getCursorsList()).containsExactly(
                ScopeCursor.newBuilder().setScope(ref("drive", "drive-1")).build());

        List<ExtractEvent> changed = extract(ExtractRequest.newBuilder().setConnection(siteA())
                .addSince(driveCursor("drive-1", "d0")).build());

        assertThat(pass(changed).getErrors()).isEqualTo(ItemSweep.UNREAD_LIMIT + 1);
        assertThat(PassCursors.of(changed)).containsExactly(driveCursor("drive-1", "d0"));
    }

    private static List<ScopeCursor> progress(List<ExtractEvent> events) {
        return events.stream().filter(ExtractEvent::hasScopeProgress).map(ExtractEvent::getScopeProgress)
                .map(at -> ScopeCursor.newBuilder().setScope(at.getScope()).setSweepCursor(at.getCursor()).build())
                .toList();
    }

    /** A drive of three pages with a file each, whose second file cannot be read. */
    private void stubThreePages() {
        stubSiteA("drive-1");
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.pageJson(link("drive-1", "p2"),
                MicrosoftFixtures.fileJson("file-1", "one.txt", "drive-1")));
        graph.stub("/drives/drive-1/root/delta?token=p2", MicrosoftFixtures.pageJson(link("drive-1", "p3"),
                MicrosoftFixtures.fileJson("file-2", "two.txt", "drive-1")));
        graph.stub("/drives/drive-1/root/delta?token=p3", MicrosoftFixtures.deltaJson(link("drive-1", "d1"),
                MicrosoftFixtures.fileJson("file-3", "three.txt", "drive-1")));
        for (String item : List.of("file-1", "file-3")) {
            graph.stub("/drives/drive-1/items/" + item + "/listItem", "{\"fields\":{\"Notes\":\"n\"}}");
        }
        graph.stub("/drives/drive-1/items/file-2/listItem", FakeGraphServer.error(403, "accessDenied", Map.of()));
    }

    private ExtractRequest.Builder fullPass() {
        return ExtractRequest.newBuilder().setConnection(siteA());
    }

    private static List<String> items(List<ExtractEvent> events) {
        return changes(events).stream().map(change -> change.getEntity().getRef())
                .filter(ref -> ref.getKind().equals("drive_item")).map(EntityRef::getNativeId).toList();
    }

    @Test
    void aFullSweepSaysWhereItGoesOnAfterEachPageAndAPassGoesOnFromThere() throws Exception {
        stubThreePages();
        ExtractRequest request = fullPass().build();

        List<ExtractEvent> events = extract(request);

        List<ScopeCursor> progress = progress(events);
        assertThat(progress).hasSize(2).allMatch(at -> at.getScope().equals(ref("drive", "drive-1")));
        assertThat(events.stream().filter(e -> e.hasScopeProgress() || e.hasChange() && e.getChange().getEntity()
                .getRef().getKind().equals("drive_item")).map(e -> e.hasScopeProgress() ? "progress"
                        : e.getChange().getEntity().getRef().getNativeId()).toList())
                .containsExactly("drive-1/file-1", "progress", "progress", "drive-1/file-3");
        ScopeCompleted whole = marker(events, "drive", "drive-1");

        graph.stub("/drives/drive-1/items/file-2/listItem", "{\"fields\":{\"Notes\":\"n\"}}");
        List<ExtractEvent> rest = extract(request.toBuilder().addSince(progress.get(1)).build());

        assertThat(items(rest)).containsExactly("drive-1/file-3");
        assertThat(progress(rest)).isEmpty();
        ScopeCompleted end = marker(rest, "drive", "drive-1");
        assertThat(end.getCursor()).isEqualTo(whole.getCursor());
        assertThat(end.getStartedAt()).isEqualTo(whole.getStartedAt());
        assertThat(end.getEntityCountsMap()).isEqualTo(whole.getEntityCountsMap()).containsEntry("drive_item", 2L);
        assertThat(end.getEnumeratedKindsList()).isEqualTo(whole.getEnumeratedKindsList());

        List<ExtractEvent> next = extract(request.toBuilder().addSince(ScopeCursor.newBuilder()
                .setScope(ref("drive", "drive-1")).setCursor(end.getCursor())).build());
        assertThat(progress(next)).isEmpty();
    }

    @Test
    void aSweepWhoseNextPageGraphNoLongerAcceptsStartsOver() {
        for (int status : new int[] {400, 404, 410}) {
            stubThreePages();
            ScopeCursor at = progress(extract(fullPass().build())).getFirst();
            graph.stub("/drives/drive-1/root/delta?token=p2", FakeGraphServer.error(status, "resyncRequired",
                    status == 410 ? Map.of("Location", link("drive-1", "fresh")) : Map.of()));
            String fresh = MicrosoftFixtures.deltaJson(link("drive-1", "d2"),
                    MicrosoftFixtures.fileJson("file-1", "one.txt", "drive-1"));
            graph.stub("/drives/drive-1/root/delta", fresh);
            graph.stub("/drives/drive-1/root/delta?token=fresh", fresh);

            List<ExtractEvent> events = extract(fullPass().addSince(at).build());

            assertThat(items(events)).as("after %s", status).containsExactly("drive-1/file-1");
            assertThat(marker(events, "drive", "drive-1").getEntityCountsMap()).containsEntry("drive_item", 1L);
            assertThat(marker(events, "drive", "drive-1").getCursor())
                    .isEqualTo(driveCursor("drive-1", "d2").getCursor());
        }
    }

    @Test
    void aPassThatReadsSomethingElseStartsTheSweepOver() {
        stubThreePages();
        ScopeCursor at = progress(extract(fullPass().build())).getFirst();

        assertThat(items(extract(fullPass().setMetadataOnly(true).addSince(at).build())))
                .contains("drive-1/file-1", "drive-1/file-3");
    }

    @Test
    void refusesASweepCursorOfAnotherScopeOrThisConnectorDidNotSend() {
        stubThreePages();
        ScopeCursor at = progress(extract(fullPass().build())).getFirst();
        for (ScopeCursor since : List.of(at.toBuilder().setScope(ref("drive", "drive-2")).build(),
                at.toBuilder().clearScope().build(), at.toBuilder().setSweepCursor("page-2").build(),
                at.toBuilder().setSweepCursor(driveCursor("drive-1", "d1").getCursor()).build(),
                at.toBuilder().setSweepCursor(CrawlCursors.encode(CrawlCursor.newBuilder().putSweeps("drive-1",
                        SweepProgress.newBuilder().setNextLink("https://example.invalid/").build()).build()))
                        .build())) {
            assertThatThrownBy(() -> extract(fullPass().addSince(since).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, e ->
                            assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        }
    }

    @Test
    void refusesWhatAPassCannotRun() {
        ConnectionContext connection = siteA();
        Map<ExtractRequest, Status.Code> refused = Map.of(
                ExtractRequest.newBuilder().setConnection(connection).addKinds("permission").build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addKinds("user").addSince(ScopeCursor.newBuilder()
                        .setCursor(driveCursor("drive-1", "d1").getCursor())).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addScope(ref("drive", "drive-1")).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addScope(ref("site", "site-b")).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addSince(ScopeCursor.newBuilder()
                        .setScope(ref("drive", "drive-1")).setCursor("not-ours")).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addSince(driveCursor("drive-1", "d1")
                        .toBuilder().setScope(ref("drive", "drive-9"))).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addSince(ScopeCursor.newBuilder()
                        .setCursor("x")).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).addSince(ScopeCursor.newBuilder()
                        .setScope(ref("drive", "drive-1")).setCursor(CrawlCursors.encode(CrawlCursor.newBuilder()
                                .putDriveDeltaLinks("drive-1", "https://attacker.example/drives/drive-1/root/delta"
                                        + "?token=x").build()))).build(),
                Status.Code.INVALID_ARGUMENT,
                ExtractRequest.newBuilder().setConnection(connection).setIncludeSecurity(true).build(),
                Status.Code.FAILED_PRECONDITION,
                ExtractRequest.newBuilder().setConnection(connection)
                        .setOptions(Any.pack(ConnectorSettings.getDefaultInstance())).build(),
                Status.Code.INVALID_ARGUMENT);

        refused.forEach((request, code) -> assertThatThrownBy(() -> extract(request))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(code)));
        assertThat(graph.requestsTo("/sites/site-a")).isEmpty();
    }

    @Test
    void refusesToFollowAccessItDoesNotRead() {
        ExtractRequest request = ExtractRequest.newBuilder().setConnection(siteA())
                .setOptions(Any.pack(ExtractOptions.newBuilder().setFollowAccess(true).build())).build();

        assertThatThrownBy(() -> extract(request)).isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
            assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
            assertThat(e.getStatus().getDescription()).contains("follow_access", "include_security");
        });
        assertThat(graph.requestsTo("/sites/site-a")).isEmpty();
    }
}
