package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorDescriptor;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.CustomAction;
import ai.pipestream.integration.v1.DescribeRequest;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CreateFolderRequest;
import ai.pipestream.microsoft.v1.CreateFolderResponse;
import ai.pipestream.microsoft.v1.DeleteListItemRequest;
import ai.pipestream.microsoft.v1.CopyDriveItemRequest;
import ai.pipestream.microsoft.v1.CopyDriveItemResponse;
import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.FieldValue;
import ai.pipestream.microsoft.v1.GetItemRequest;
import ai.pipestream.microsoft.v1.GetItemResponse;
import ai.pipestream.microsoft.v1.ListChildrenRequest;
import ai.pipestream.microsoft.v1.ListChildrenResponse;
import ai.pipestream.microsoft.v1.ListItemPatch;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListItemTarget;
import ai.pipestream.microsoft.v1.UpdateListItemFieldsRequest;
import com.google.protobuf.Any;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Duration;
import com.google.protobuf.Message;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** InvokeAction of the Microsoft ConnectorService against a fake Graph and Entra. */
class MicrosoftActionTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";
    private static final Instant NOW = Instant.parse("2026-12-15T05:00:00Z");
    private static final String SITE = "contoso.sharepoint.com,aaa,111";

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        graph.stub(TOKEN, "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        service = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS, MicrosoftSessions.newHttpClient(),
                InstantSource.fixed(NOW));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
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

    private static InvokeActionRequest.Builder action(String id, Message request) {
        return InvokeActionRequest.newBuilder().setCustomActionId(id).setRequest(Any.pack(request));
    }

    private List<InvokeActionResponse> invoke(InvokeActionRequest.Builder request) {
        return invoke(request, s -> s);
    }

    private List<InvokeActionResponse> invoke(InvokeActionRequest.Builder request,
            Function<ConnectorSettings.Builder, ConnectorSettings.Builder> settings) {
        List<InvokeActionResponse> frames = new ArrayList<>();
        ConnectorServiceGrpc.newBlockingStub(channel).invokeAction(request.setConnection(connection(settings))
                .build()).forEachRemaining(frames::add);
        return frames;
    }

    private static String reason(StatusRuntimeException e) throws Exception {
        for (Any detail : StatusProto.fromThrowable(e).getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                return detail.unpack(ErrorInfo.class).getReason();
            }
        }
        return "";
    }

    private static String folder(String etag) {
        return """
                {"id":"new-folder","name":"Reports","eTag":"%s","folder":{"childCount":0},
                 "webUrl":"https://contoso.sharepoint.com/Shared/Reports",
                 "parentReference":{"id":"folder-1","driveId":"drive-1"}}
                """.formatted(etag);
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    @Test
    void describeDeclaresTheReadAndWriteRpcsAsActionsWithTheirTypes() {
        ConnectorDescriptor connector = ConnectorServiceGrpc.newBlockingStub(channel)
                .describe(DescribeRequest.getDefaultInstance()).getConnector();
        Map<String, CustomAction> actions = new HashMap<>();
        connector.getCustomActionsList().forEach(action -> actions.put(action.getCustomActionId(), action));

        assertThat(actions).hasSize(67);
        assertThat(actions.get("get_item").getMutating()).isFalse();
        assertThat(actions.get("get_item").getRequestType()).isEqualTo(GetItemRequest.getDescriptor().getFullName());
        assertThat(actions.get("list_children").getResponseType())
                .isEqualTo(ListChildrenResponse.getDescriptor().getFullName());
        assertThat(actions.get("create_folder").getMutating()).isTrue();
        assertThat(actions.get("ensure_list").getMutating()).isTrue();
        assertThat(actions).doesNotContainKeys("sync", "probe_connection", "upload_item", "mutate");
        assertThat(actions.get("copy_drive_item").getMutating()).isTrue();
        assertThat(actions.get("create_group").getMutating()).isTrue();
        assertThat(actions.get("create_sharing_link").getMutating()).isTrue();
        assertThat(connector.getTypes().getFileList()).extracting(FileDescriptorProto::getName)
                .contains(GetItemRequest.getDescriptor().getFile().getName());
    }

    @Test
    void aReadActionAnswersTheRpcsResponse() throws Exception {
        graph.stub("/drives/drive-1/items/file-1", MicrosoftFixtures.fileJson("file-1", "a.txt", "drive-1"));

        List<InvokeActionResponse> frames = invoke(action("get_item",
                GetItemRequest.newBuilder().setDriveId("drive-1").setItemId("file-1").build()));

        assertThat(frames).hasSize(1);
        assertThat(frames.getFirst().getResult().unpack(GetItemResponse.class).getItem().getId())
                .isEqualTo("file-1");
    }

    @Test
    void aStreamingReadActionAnswersOneResultForEachResponse() throws Exception {
        graph.stub("/drives/drive-1/items/folder-1/children", MicrosoftFixtures.childrenJson(
                MicrosoftFixtures.fileJson("a", "a.txt", "drive-1"), MicrosoftFixtures.fileJson("b", "b.txt", "drive-1")));

        List<InvokeActionResponse> frames = invoke(action("list_children",
                ListChildrenRequest.newBuilder().setDriveId("drive-1").setFolderId("folder-1").build()));

        List<String> ids = new ArrayList<>();
        for (InvokeActionResponse frame : frames) {
            ids.add(frame.getResult().unpack(ListChildrenResponse.class).getItem().getId());
        }
        assertThat(ids).containsExactly("a", "b");
    }

    @Test
    void aWriteActionAnswersTheResultThenTheReceiptReadBackThroughFetch() throws Exception {
        graph.stub("POST", "/drives/drive-1/items/folder-1/children",
                FakeGraphServer.Stub.json(folder("f1")));
        graph.stub("GET", "/drives/drive-1/items/new-folder", FakeGraphServer.Stub.json(folder("f2")));

        List<InvokeActionResponse> frames = invoke(action("create_folder", CreateFolderRequest.newBuilder()
                .setDriveId("drive-1").setParentId("folder-1").setName("Reports").build())
                .setIdempotencyKey("k1"));

        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).getResult().unpack(CreateFolderResponse.class).getItem().getId())
                .isEqualTo("new-folder");
        WriteReceipt receipt = frames.get(1).getReceipt();
        assertThat(receipt.getEntity()).isEqualTo(ref("drive_item", "drive-1/new-folder"));
        assertThat(receipt.getIdempotencyKey()).isEqualTo("k1");
        assertThat(receipt.getRevisionId()).isEqualTo("f2");
        assertThat(receipt.getWarningsList()).isEmpty();
        assertThat(receipt.getWrittenAt().getSeconds()).isEqualTo(NOW.getEpochSecond());
    }

    @Test
    void anActionSentAgainWithItsKeyIsAnsweredFromTheFirstRun() throws Exception {
        String item = "/sites/" + SITE + "/lists/list-1/items/7";
        graph.stub("DELETE", item, FakeGraphServer.empty(204, Map.of()));
        InvokeActionRequest.Builder delete = action("delete_list_item", DeleteListItemRequest.newBuilder()
                .setItem(ListItemRef.newBuilder().setSiteId(SITE).setListId("list-1").setItemId("7")).build())
                .setIdempotencyKey("k2");

        List<InvokeActionResponse> first = invoke(delete);
        List<InvokeActionResponse> again = invoke(delete);

        assertThat(first.get(1).getReceipt().getEntity()).isEqualTo(ref("list_item", SITE + "/list-1/7"));
        assertThat(first.get(1).getReceipt().getReplayed()).isFalse();
        assertThat(again.get(1).getReceipt().getReplayed()).isTrue();
        assertThat(graph.requestsTo(item)).hasSize(1);
    }

    @Test
    void aDryRunWritesNoReceipt() {
        graph.stub("GET", "/drives/drive-1/items/file-1/listItem/fields",
                FakeGraphServer.Stub.json("{\"Title\":\"Old\"}"));
        graph.stub("GET", "/drives/drive-1/items/file-1/listItem",
                FakeGraphServer.Stub.json("{\"id\":\"3\",\"eTag\":\"i1\",\"fields\":{\"Title\":\"Old\"}}"));

        List<InvokeActionResponse> frames = invoke(action("update_list_item_fields", UpdateListItemFieldsRequest
                .newBuilder().setDryRun(true).setPatch(ListItemPatch.newBuilder()
                        .setTarget(ListItemTarget.newBuilder().setDriveItem(DriveItemRef.newBuilder()
                                .setDriveId("drive-1").setItemId("file-1")))
                        .addFields(FieldValue.newBuilder().setName("Title").setText("New"))).build()));

        assertThat(frames).noneMatch(InvokeActionResponse::hasReceipt);
        assertThat(graph.requests()).noneMatch(r -> r.method().equals("PATCH"));
    }

    @Test
    void aWriteOutsideTheConnectionsDrivesIsRefusedBeforeGraphIsCalled() {
        assertThatThrownBy(() -> invoke(action("create_folder", CreateFolderRequest.newBuilder()
                .setDriveId("drive-9").setParentId("root").setName("Reports").build()),
                s -> s.addDriveIds("drive-1")))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(e.getStatus().getCode())
                        .isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThat(graph.requests()).noneMatch(r -> r.method().equals("POST") && r.path().startsWith("/drives"));
    }

    @Test
    void aCopyAnswersItsProgressAndTheNewItemThenTheCopysReceipt() throws Exception {
        graph.stub("POST", "/drives/drive-1/items/file-1/copy", FakeGraphServer.empty(202,
                Map.of("Location", graph.baseUrl() + "/monitor/1")));
        graph.stubOnce("/monitor/1", FakeGraphServer.json(202,
                "{\"status\":\"inProgress\",\"percentageComplete\":40}", Map.of()));
        graph.stub("/monitor/1", "{\"status\":\"completed\",\"resourceId\":\"copy-1\"}");
        graph.stub("/drives/drive-1/items/copy-1", MicrosoftFixtures.fileJson("copy-1", "b.txt", "drive-1"));

        List<InvokeActionResponse> frames = invoke(action("copy_drive_item", CopyDriveItemRequest.newBuilder()
                .setItem(DriveItemRef.newBuilder().setDriveId("drive-1").setItemId("file-1")).setName("b.txt")
                .setPollInterval(Duration.newBuilder().setNanos(1_000_000)).build()));

        assertThat(frames).hasSize(3);
        assertThat(frames.get(0).getResult().unpack(CopyDriveItemResponse.class).getProgress()
                .getPercentageComplete()).isEqualTo(40);
        assertThat(frames.get(1).getResult().unpack(CopyDriveItemResponse.class).getItem().getId())
                .isEqualTo("copy-1");
        assertThat(frames.get(2).getReceipt().getEntity()).isEqualTo(ref("drive_item", "drive-1/copy-1"));
    }

    @Test
    void aRequestNamingAConnectionOfItsOwnOrAnUndeclaredActionIsRefused() throws Exception {
        assertThatThrownBy(() -> invoke(action("get_item", GetItemRequest.newBuilder().setDriveId("drive-1")
                .setItemId("file-1").setConnectionId("other").build())))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(e.getStatus().getCode())
                        .isEqualTo(Status.Code.INVALID_ARGUMENT));
        StatusRuntimeException undeclared = assertThrows(
                StatusRuntimeException.class, () -> invoke(action("sync",
                        GetItemRequest.getDefaultInstance())));
        assertThat(undeclared.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
        assertThat(reason(undeclared)).isEqualTo("ACTION_UNSUPPORTED");
    }

    @Test
    void aGraphRefusalOfTheCredentialsCarriesTheContractsReason() throws Exception {
        graph.stub("GET", "/drives/drive-1/items/file-1",
                FakeGraphServer.error(401, "InvalidAuthenticationToken", Map.of()));

        StatusRuntimeException refused = assertThrows(
                StatusRuntimeException.class, () -> invoke(action("get_item",
                        GetItemRequest.newBuilder().setDriveId("drive-1").setItemId("file-1").build())));

        assertThat(refused.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(reason(refused)).isEqualTo("UPSTREAM_UNAUTHENTICATED");
    }
}
