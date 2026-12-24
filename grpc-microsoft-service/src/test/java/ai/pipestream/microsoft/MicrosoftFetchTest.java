package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.FetchFrame;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.GraphUser;
import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.SharepointIds;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fetch of the Microsoft ConnectorService against a fake Graph and Entra. */
class MicrosoftFetchTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";
    private static final Instant NOW = Instant.parse("2026-12-15T04:00:00Z");
    private static final String SITE = "contoso.sharepoint.com,aaa,111";
    private static final String DRIVE_WITH_SITE = """
            {"id":"drive-1","name":"Documents","eTag":"d1",
             "sharePointIds":{"siteUrl":"https://contoso.sharepoint.com/sites/a","siteId":"aaa","webId":"111",
                              "listId":"lib-1"}}
            """;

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

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    private List<FetchFrame> fetch(FetchRequest request) {
        List<FetchFrame> frames = new ArrayList<>();
        stub.fetch(request).forEachRemaining(response -> frames.add(response.getFrame()));
        return frames;
    }

    private Entity entity(EntityRef ref) {
        List<FetchFrame> frames = fetch(FetchRequest.newBuilder().setConnection(connection(s -> s)).setRef(ref)
                .build());
        assertThat(frames).hasSize(2);
        assertThat(frames.get(1).getCompleted().getContentBytes()).isZero();
        return frames.get(0).getEntity();
    }

    private static String reason(StatusRuntimeException e) throws Exception {
        for (Any detail : StatusProto.fromThrowable(e).getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                return detail.unpack(ErrorInfo.class).getReason();
            }
        }
        return "";
    }

    @Test
    void theDriveOfItemsIsReadOnceForAConnectionAndStillChecked() {
        graph.stub("/drives/drive-1", DRIVE_WITH_SITE);
        FetchRequest.Builder first = FetchRequest.newBuilder().setConnection(connection(s -> s.addSiteIds(SITE)));
        for (String id : List.of("file-1", "file-2", "file-3")) {
            graph.stub("/drives/drive-1/items/" + id, MicrosoftFixtures.fileJson(id, id + ".txt", "drive-1"));
            fetch(first.setRef(ref("drive_item", "drive-1/" + id)).build());
        }
        assertThat(graph.requestsTo("/drives/drive-1")).hasSize(1);

        FetchRequest elsewhere = first.setConnection(connection(s -> s.addSiteIds("contoso.sharepoint.com,b,2")))
                .build();
        assertThat(assertThrows(StatusRuntimeException.class, () -> fetch(elsewhere)).getStatus().getCode())
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void aDriveItemComesWithItsBytesInChunksAndTheirDigest() throws Exception {
        byte[] bytes = "twelve bytes".getBytes(StandardCharsets.UTF_8);
        graph.stub("/drives/drive-1/items/file-1", MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"));
        graph.stub("/drives/drive-1/items/file-1/content", FakeGraphServer.Stub.bytes(bytes, "text/plain"));

        List<FetchFrame> frames = fetch(FetchRequest.newBuilder().setConnection(connection(s -> s))
                .setRef(ref("drive_item", "drive-1/file-1")).setIncludeContent(true).build());

        Entity entity = frames.get(0).getEntity();
        assertThat(entity.getRef()).isEqualTo(ref("drive_item", "drive-1/file-1"));
        assertThat(entity.getScope()).isEqualTo(ref("drive", "drive-1"));
        assertThat(entity.getParentsList()).containsExactly(ref("drive_item", "drive-1/root"));
        assertThat(entity.getContent().getReference()).isEqualTo("/drives/drive-1/items/file-1");
        assertThat(entity.getContent().getSizeBytes()).isEqualTo(12);
        assertThat(entity.getObservedAt().getSeconds()).isEqualTo(NOW.getEpochSecond());
        assertThat(entity.getPayload().unpack(DriveItem.class).getName()).isEqualTo("notes.txt");
        ByteString streamed = frames.subList(1, frames.size() - 1).stream().map(FetchFrame::getContentChunk)
                .reduce(ByteString.EMPTY, ByteString::concat);
        assertThat(streamed.toByteArray()).isEqualTo(bytes);
        assertThat(frames.getLast().getCompleted().getContentBytes()).isEqualTo(12);
        assertThat(frames.getLast().getCompleted().getSha256())
                .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }

    @Test
    void contentComesInMessagesACallerWithASmallLimitCanRead() {
        byte[] bytes = new byte[300_000];
        new Random(1).nextBytes(bytes);
        graph.stub("/drives/drive-1/items/file-1", MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"));
        graph.stub("/drives/drive-1/items/file-1/content", FakeGraphServer.Stub.bytes(bytes, "text/plain"));

        List<FetchFrame> frames = fetch(FetchRequest.newBuilder().setConnection(connection(s -> s))
                .setRef(ref("drive_item", "drive-1/file-1")).setIncludeContent(true).build());

        assertThat(frames.subList(1, frames.size() - 1).stream().map(FetchFrame::getContentChunk)
                .reduce(ByteString.EMPTY, ByteString::concat).toByteArray()).isEqualTo(bytes);
        assertThat(frames).allMatch(frame -> frame.getSerializedSize() <= 65 * 1024);
    }

    @Test
    void contentAboveTheCallersCeilingIsRefusedBeforeAByteIsSent() throws Exception {
        graph.stub("/drives/drive-1/items/file-1", MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"));

        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class,
                () -> fetch(FetchRequest.newBuilder().setConnection(connection(s -> s))
                        .setRef(ref("drive_item", "drive-1/file-1")).setIncludeContent(true).setMaxBytes(5).build()));

        assertThat(refused.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(reason(refused)).isEqualTo("CONTENT_TOO_LARGE");
        assertThat(graph.requestsTo("/drives/drive-1/items/file-1/content")).isEmpty();
    }

    @Test
    void aDriveNamesTheSiteItsSharePointIdsName() throws Exception {
        graph.stub("/drives/drive-1", DRIVE_WITH_SITE);

        Entity drive = entity(ref("drive", "drive-1"));

        assertThat(drive.getScope()).isEqualTo(ref("site", SITE));
        assertThat(drive.getPayload().unpack(Drive.class).getSiteId()).isEqualTo(SITE);
        assertThat(MicrosoftFetch.siteId(SharepointIds.newBuilder().setSiteId("aaa").build())).isEmpty();
    }

    @Test
    void aSiteAListAListItemAndAUserReadByTheirNativeIds() throws Exception {
        graph.stub("/sites/" + SITE, MicrosoftFixtures.siteJson(SITE, "a"));
        graph.stub("/sites/" + SITE + "/lists/list-1",
                "{\"id\":\"list-1\",\"name\":\"Tasks\",\"displayName\":\"Team tasks\",\"eTag\":\"l1\"}");
        graph.stub("/sites/" + SITE + "/lists/list-1/items/7",
                "{\"id\":\"7\",\"eTag\":\"i7\",\"fields\":{\"Title\":\"Do it\"}}");
        graph.stub("/users/user-1", "{\"id\":\"user-1\",\"displayName\":\"Ada\"}");

        assertThat(entity(ref("site", SITE)).getTitle()).isEqualTo("a");
        Entity list = entity(ref("list", SITE + "/list-1"));
        assertThat(list.getScope()).isEqualTo(ref("site", SITE));
        assertThat(list.getPayload().unpack(SharePointList.class).getSiteId()).isEqualTo(SITE);
        Entity item = entity(ref("list_item", SITE + "/list-1/7"));
        assertThat(item.getScope()).isEqualTo(ref("list", SITE + "/list-1"));
        assertThat(item.getPayload().unpack(ListItem.class).getId()).isEqualTo("7");
        Entity user = entity(ref("user", "user-1"));
        assertThat(user.hasScope()).isFalse();
        assertThat(user.getPayload().unpack(GraphUser.class).getDisplayName()).isEqualTo("Ada");
    }

    @Test
    void aRevisionThatIsNotTheCurrentOneIsUnavailable() throws Exception {
        graph.stub("/sites/" + SITE, MicrosoftFixtures.siteJson(SITE, "a"));
        FetchRequest request = FetchRequest.newBuilder().setConnection(connection(s -> s)).setRef(ref("site", SITE))
                .build();
        String current = entity(ref("site", SITE)).getRevisionId();

        assertThat(fetch(request.toBuilder().setRevisionId(current).build())).hasSize(2);
        StatusRuntimeException stale = assertThrows(StatusRuntimeException.class,
                () -> fetch(request.toBuilder().setRevisionId("old").build()));
        assertThat(reason(stale)).isEqualTo("CONTENT_UNAVAILABLE");
    }

    @Test
    void theConnectionsSiteAndDriveIdsBoundWhatItReads() {
        graph.stub("/drives/drive-1", DRIVE_WITH_SITE);
        ConnectionContext otherSite = connection(s -> s.addSiteIds("contoso.sharepoint.com,bbb,222"));
        ConnectionContext otherDrive = connection(s -> s.addDriveIds("drive-9"));

        for (FetchRequest request : List.of(
                FetchRequest.newBuilder().setConnection(otherSite).setRef(ref("drive", "drive-1")).build(),
                FetchRequest.newBuilder().setConnection(otherSite).setRef(ref("drive_item", "drive-1/file-1")).build(),
                FetchRequest.newBuilder().setConnection(otherSite).setRef(ref("list", SITE + "/list-1")).build(),
                FetchRequest.newBuilder().setConnection(otherDrive).setRef(ref("drive_item", "drive-1/file-1")).build())) {
            assertThatThrownBy(() -> fetch(request)).isInstanceOfSatisfying(StatusRuntimeException.class,
                    e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        }
        assertThat(graph.requestsTo("/drives/drive-1/items/file-1")).isEmpty();
    }

    @Test
    void refusesWhatFetchDoesNotRead() {
        ConnectionContext connection = connection(s -> s);
        Map<FetchRequest, Status.Code> refused = Map.of(
                FetchRequest.newBuilder().setConnection(connection).setRef(ref("folder", "x")).build(),
                Status.Code.INVALID_ARGUMENT,
                FetchRequest.newBuilder().setConnection(connection).setRef(ref("drive_item", "file-1")).build(),
                Status.Code.INVALID_ARGUMENT,
                FetchRequest.newBuilder().setConnection(connection).setRef(ref("list_item", "a//7")).build(),
                Status.Code.INVALID_ARGUMENT,
                FetchRequest.newBuilder().setConnection(connection)
                        .setRef(MicrosoftEntities.ref("conn-2", "site", SITE)).build(),
                Status.Code.INVALID_ARGUMENT,
                FetchRequest.newBuilder().setConnection(connection).setRef(ref("site", SITE)).setMaxBytes(-1).build(),
                Status.Code.INVALID_ARGUMENT,
                FetchRequest.newBuilder().setConnection(connection).setRef(ref("site", SITE))
                        .setIncludeSecurity(true).build(),
                Status.Code.FAILED_PRECONDITION);

        refused.forEach((request, code) -> assertThatThrownBy(() -> fetch(request))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).as(request.getRef().getNativeId()).isEqualTo(code)));
    }

    @Test
    void aGoneEntityIsNotFound() {
        assertThatThrownBy(() -> fetch(FetchRequest.newBuilder().setConnection(connection(s -> s))
                .setRef(ref("drive_item", "drive-1/gone")).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
    }
}
