package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Action;
import ai.pipestream.integration.v1.ActionSupport;
import ai.pipestream.integration.v1.Content;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DeleteMode;
import ai.pipestream.integration.v1.DescribeRequest;
import ai.pipestream.integration.v1.EntityKind;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.WriteContentChunk;
import ai.pipestream.integration.v1.WriteContentEnd;
import ai.pipestream.integration.v1.WriteHeader;
import ai.pipestream.integration.v1.WriteOperation;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.integration.v1.WriteRequest;
import ai.pipestream.integration.v1.WriteResponse;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DriveItemCreate;
import ai.pipestream.microsoft.v1.DriveItemUpdate;
import ai.pipestream.microsoft.v1.FieldValue;
import ai.pipestream.microsoft.v1.ListItemCreate;
import ai.pipestream.microsoft.v1.ListItemUpdate;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Write of the Microsoft ConnectorService against a fake Graph and Entra. */
class MicrosoftWriteTest {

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
        service = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                GrpcTransport.from(Map.of()), MicrosoftSessions.newHttpClient(),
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

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    private WriteHeader.Builder header(String id, WriteOperation operation) {
        return WriteHeader.newBuilder().setWriteId(id).setConnection(connection(s -> s)).setOperation(operation);
    }

    private static WriteHeader.Builder patch(WriteHeader.Builder header, Message patch) {
        return header.setPatch(Any.pack(patch));
    }

    private static List<WriteRequest> withContent(WriteHeader header, byte[] bytes) {
        List<WriteRequest> frames = new ArrayList<>();
        frames.add(WriteRequest.newBuilder().setHeader(header).build());
        frames.add(WriteRequest.newBuilder().setChunk(WriteContentChunk.newBuilder().setWriteId(header.getWriteId())
                .setData(ByteString.copyFrom(bytes))).build());
        frames.add(WriteRequest.newBuilder().setEnd(WriteContentEnd.newBuilder().setWriteId(header.getWriteId()))
                .build());
        return frames;
    }

    private List<WriteResponse> write(List<WriteRequest> frames) throws Exception {
        List<WriteResponse> responses = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        StreamObserver<WriteRequest> requests = ConnectorServiceGrpc.newStub(channel).write(new StreamObserver<>() {
            @Override
            public void onNext(WriteResponse response) {
                responses.add(response);
            }

            @Override
            public void onError(Throwable t) {
                failed.set(t);
                done.countDown();
            }

            @Override
            public void onCompleted() {
                done.countDown();
            }
        });
        frames.forEach(requests::onNext);
        requests.onCompleted();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        if (failed.get() != null) {
            throw new AssertionError("the Write call failed", failed.get());
        }
        return responses;
    }

    private WriteResponse one(WriteHeader header) throws Exception {
        List<WriteResponse> responses = write(List.of(WriteRequest.newBuilder().setHeader(header).build()));
        assertThat(responses).hasSize(1);
        return responses.getFirst();
    }

    private static String reason(WriteResponse response) throws Exception {
        for (Any detail : response.getError().getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                return detail.unpack(ErrorInfo.class).getReason();
            }
        }
        return "";
    }

    private static String file(String id, String name, String etag) {
        return """
                {"id":"%s","name":"%s","size":12,"eTag":"%s","cTag":"c-%s",
                 "webUrl":"https://contoso.sharepoint.com/Shared/%s",
                 "file":{"mimeType":"text/plain"},"parentReference":{"id":"root","driveId":"drive-1"}}
                """.formatted(id, name, etag, etag, name);
    }

    @Test
    void describeDeclaresWriteForDriveItemsAndListItems() {
        List<EntityKind> kinds = ConnectorServiceGrpc.newBlockingStub(channel)
                .describe(DescribeRequest.getDefaultInstance()).getConnector().getKindsList();
        EntityKind driveItem = kinds.stream().filter(kind -> kind.getKind().equals("drive_item")).findFirst()
                .orElseThrow();
        assertThat(driveItem.getActionsList()).extracting(ActionSupport::getAction).contains(Action.ACTION_WRITE);
        assertThat(driveItem.getCapabilities().getCreateType())
                .isEqualTo(DriveItemCreate.getDescriptor().getFullName());
        assertThat(driveItem.getCapabilities().getWriteType())
                .isEqualTo(DriveItemUpdate.getDescriptor().getFullName());
        assertThat(driveItem.getCapabilities().getSupportsContentWrite()).isTrue();
        EntityKind listItem = kinds.stream().filter(kind -> kind.getKind().equals("list_item")).findFirst()
                .orElseThrow();
        assertThat(listItem.getCapabilities().getCreateType()).isEqualTo(ListItemCreate.getDescriptor().getFullName());
        assertThat(listItem.getCapabilities().getSupportsContentWrite()).isFalse();
        assertThat(kinds.stream().filter(kind -> kind.getKind().equals("site")).findFirst().orElseThrow()
                .getActionsList()).extracting(ActionSupport::getAction).doesNotContain(Action.ACTION_WRITE);
    }

    @Test
    void aFileIsCreatedUnderTheDriveRootWithItsBytesAndReadBack() throws Exception {
        byte[] bytes = "twelve bytes".getBytes(StandardCharsets.UTF_8);
        graph.stub("PUT", "/drives/drive-1/root:/notes.txt:/content",
                FakeGraphServer.Stub.json(file("file-1", "notes.txt", "e1")));
        graph.stub("/drives/drive-1/items/file-1", file("file-1", "notes.txt", "e1"));
        WriteHeader header = patch(header("w1", WriteOperation.WRITE_OPERATION_CREATE), DriveItemCreate.newBuilder()
                .setName("notes.txt").build())
                .setParent(ref("drive", "drive-1"))
                .setContent(Content.newBuilder().setMediaType("text/plain").setSizeBytes(bytes.length))
                .build();

        List<WriteResponse> responses = write(withContent(header, bytes));

        WriteReceipt receipt = responses.getLast().getAck();
        assertThat(receipt.getEntity()).isEqualTo(ref("drive_item", "drive-1/file-1"));
        assertThat(receipt.getRevisionId()).startsWith("e1#");
        assertThat(receipt.getContentRevisionId()).isEqualTo("c-e1");
        assertThat(receipt.getContentBytes()).isEqualTo(12);
        assertThat(receipt.getWebUrl()).isEqualTo("https://contoso.sharepoint.com/Shared/notes.txt");
        assertThat(receipt.getWrittenAt().getSeconds()).isEqualTo(NOW.getEpochSecond());
        FakeGraphServer.RecordedRequest put = graph.requestsTo("/drives/drive-1/root:/notes.txt:/content").getFirst();
        assertThat(put.method()).isEqualTo("PUT");
        assertThat(put.bodyLength()).isEqualTo(12);
    }

    @Test
    void aFolderAndAFileInItGoInOneStreamThroughParentWriteId() throws Exception {
        graph.stub("POST", "/drives/drive-1/items/folder-1/children",
                FakeGraphServer.Stub.json(MicrosoftFixtures.folderJson("new-folder", "Reports", "drive-1")));
        graph.stub("/drives/drive-1/items/new-folder", MicrosoftFixtures.folderJson("new-folder", "Reports", "drive-1"));
        graph.stub("PUT", "/drives/drive-1/items/new-folder:/a.txt:/content",
                FakeGraphServer.Stub.json(file("file-2", "a.txt", "e2")));
        graph.stub("/drives/drive-1/items/file-2", file("file-2", "a.txt", "e2"));
        List<WriteRequest> frames = new ArrayList<>();
        frames.add(WriteRequest.newBuilder().setHeader(patch(header("folder", WriteOperation.WRITE_OPERATION_CREATE),
                DriveItemCreate.newBuilder().setName("Reports").setFolder(true).build())
                .setParent(ref("drive_item", "drive-1/folder-1"))).build());
        frames.addAll(withContent(patch(header("file", WriteOperation.WRITE_OPERATION_CREATE),
                DriveItemCreate.newBuilder().setName("a.txt").build())
                .setParentWriteId("folder").setContent(Content.newBuilder().setSizeBytes(3)).build(),
                "abc".getBytes(StandardCharsets.UTF_8)));

        List<WriteResponse> responses = write(frames);

        assertThat(responses).hasSize(2);
        WriteResponse folder = responses.stream().filter(r -> r.getWriteId().equals("folder")).findFirst()
                .orElseThrow();
        WriteResponse inside = responses.stream().filter(r -> r.getWriteId().equals("file")).findFirst()
                .orElseThrow();
        assertThat(folder.getAck().getEntity()).isEqualTo(ref("drive_item", "drive-1/new-folder"));
        assertThat(inside.getAck().getEntity()).isEqualTo(ref("drive_item", "drive-1/file-2"));
        assertThat(graph.requestsTo("/drives/drive-1/items/folder-1/children").getFirst().body())
                .contains("\"folder\"").contains("Reports");
    }

    @Test
    void aLargeFileOfUnknownLengthIsSpooledAndSentThroughAnUploadSession() throws Exception {
        byte[] bytes = new byte[GraphFiles.SIMPLE_UPLOAD_LIMIT + 10];
        Arrays.fill(bytes, (byte) 7);
        graph.stub("POST", "/drives/drive-1/root:/big.bin:/createUploadSession",
                FakeGraphServer.Stub.json("{\"uploadUrl\":\"" + graph.baseUrl() + "/upload/session-1\"}"));
        graph.stub("PUT", "/upload/session-1", FakeGraphServer.Stub.json(file("big-1", "big.bin", "e3")));
        graph.stub("/drives/drive-1/items/big-1", file("big-1", "big.bin", "e3"));
        WriteHeader header = patch(header("big", WriteOperation.WRITE_OPERATION_CREATE),
                DriveItemCreate.newBuilder().setName("big.bin").build())
                .setParent(ref("drive", "drive-1")).setContent(Content.getDefaultInstance()).build();

        WriteReceipt receipt = write(withContent(header, bytes)).getLast().getAck();

        assertThat(receipt.getEntity()).isEqualTo(ref("drive_item", "drive-1/big-1"));
        assertThat(receipt.getContentBytes()).isEqualTo(bytes.length);
        FakeGraphServer.RecordedRequest fragment = graph.requestsTo("/upload/session-1").getFirst();
        assertThat(fragment.contentRange()).isEqualTo("bytes 0-" + (bytes.length - 1) + "/" + bytes.length);
        assertThat(fragment.bodyLength()).isEqualTo(bytes.length);
        assertThat(fragment.authorization()).isNull();
    }

    @Test
    void anUpdateWithContentSendsTheExpectedRevisionOnTheUploadOnlyThenRenames() throws Exception {
        graph.stub("PUT", "/drives/drive-1/items/file-1/content",
                FakeGraphServer.Stub.json(file("file-1", "notes.txt", "e5")));
        graph.stub("PATCH", "/drives/drive-1/items/file-1",
                FakeGraphServer.Stub.json(file("file-1", "renamed.txt", "e6")));
        graph.stub("GET", "/drives/drive-1/items/file-1", FakeGraphServer.Stub.json(file("file-1", "renamed.txt", "e6")));
        WriteHeader header = patch(header("u1", WriteOperation.WRITE_OPERATION_UPDATE),
                DriveItemUpdate.newBuilder().setName("renamed.txt").build())
                .setTarget(ref("drive_item", "drive-1/file-1")).setExpectedRevisionId("e4")
                .setContent(Content.newBuilder().setSizeBytes(3)).build();

        WriteReceipt receipt = write(withContent(header, "new".getBytes(StandardCharsets.UTF_8))).getLast().getAck();

        assertThat(receipt.getRevisionId()).startsWith("e6#");
        assertThat(receipt.getContentBytes()).isEqualTo(3);
        List<FakeGraphServer.RecordedRequest> requests = graph.requestsTo("/drives/drive-1/items/file-1/content");
        assertThat(requests.getFirst().ifMatch()).isEqualTo("e4");
        FakeGraphServer.RecordedRequest rename = graph.requests().stream()
                .filter(r -> r.method().equals("PATCH")).findFirst().orElseThrow();
        assertThat(rename.ifMatch()).isNull();
        assertThat(rename.body()).contains("renamed.txt");
    }

    @Test
    void aColumnsOnlyUpdateAtAStaleRevisionIsAConflictAndWritesNothing() throws Exception {
        graph.stub("/drives/drive-1/items/file-1", file("file-1", "notes.txt", "e9"));
        WriteHeader header = patch(header("u2", WriteOperation.WRITE_OPERATION_UPDATE),
                DriveItemUpdate.newBuilder().addFields(FieldValue.newBuilder().setName("Status").setText("Done"))
                        .build())
                .setTarget(ref("drive_item", "drive-1/file-1")).setExpectedRevisionId("e8").build();

        WriteResponse response = one(header);

        assertThat(response.getError().getCode()).isEqualTo(io.grpc.Status.Code.FAILED_PRECONDITION.value());
        assertThat(reason(response)).isEqualTo("WRITE_CONFLICT");
        assertThat(graph.requests()).noneMatch(r -> r.method().equals("PATCH"));
    }

    @Test
    void aListItemIsCreatedUpdatedAndDeleted() throws Exception {
        String items = "/sites/" + SITE + "/lists/list-1/items";
        graph.stub("POST", items, FakeGraphServer.Stub.json("{\"id\":\"7\",\"eTag\":\"i1\",\"fields\":{\"Title\":\"Do it\"}}"));
        graph.stub("PATCH", items + "/7/fields", FakeGraphServer.Stub.json("{\"@odata.etag\":\"i2\",\"Title\":\"Done\"}"));
        graph.stub("DELETE", items + "/7", FakeGraphServer.empty(204, Map.of()));
        graph.stub("GET", items + "/7", FakeGraphServer.Stub.json("{\"id\":\"7\",\"eTag\":\"i2\",\"fields\":{}}"));
        EntityRef item = ref("list_item", SITE + "/list-1/7");

        WriteReceipt created = one(patch(header("c", WriteOperation.WRITE_OPERATION_CREATE), ListItemCreate.newBuilder()
                .addFields(FieldValue.newBuilder().setName("Title").setText("Do it")).build())
                .setParent(ref("list", SITE + "/list-1")).build()).getAck();
        WriteReceipt updated = one(patch(header("u", WriteOperation.WRITE_OPERATION_UPDATE), ListItemUpdate.newBuilder()
                .addFields(FieldValue.newBuilder().setName("Title").setText("Done")).build())
                .setTarget(item).setExpectedRevisionId("i1").build()).getAck();
        WriteReceipt deleted = one(header("d", WriteOperation.WRITE_OPERATION_DELETE).setTarget(item).build())
                .getAck();
        WriteResponse permanent = one(header("p", WriteOperation.WRITE_OPERATION_DELETE).setTarget(item)
                .setDeleteMode(DeleteMode.DELETE_MODE_PERMANENT).build());

        assertThat(created.getEntity()).isEqualTo(item);
        assertThat(created.getRevisionId()).startsWith("i2#");
        assertThat(graph.requestsTo(items).getFirst().body()).contains("Do it");
        assertThat(updated.getEntity()).isEqualTo(item);
        assertThat(graph.requestsTo(items + "/7/fields").getFirst().ifMatch()).isEqualTo("i1");
        assertThat(deleted.getEntity()).isEqualTo(item);
        assertThat(reason(permanent)).isEqualTo("WRITE_UNSUPPORTED");
    }

    @Test
    void aDriveItemDeleteRecyclesOrDeletesPermanentlyAndMapsGraphRefusals() throws Exception {
        graph.stub("DELETE", "/drives/drive-1/items/file-1", FakeGraphServer.empty(204, Map.of()));
        graph.stub("POST", "/drives/drive-1/items/file-2/permanentDelete", FakeGraphServer.empty(204, Map.of()));
        graph.stub("DELETE", "/drives/drive-1/items/file-3", FakeGraphServer.error(412, "preconditionFailed", Map.of()));

        WriteReceipt recycled = one(header("r", WriteOperation.WRITE_OPERATION_DELETE)
                .setTarget(ref("drive_item", "drive-1/file-1")).setExpectedRevisionId("e1").build()).getAck();
        WriteReceipt gone = one(header("p", WriteOperation.WRITE_OPERATION_DELETE)
                .setTarget(ref("drive_item", "drive-1/file-2")).setDeleteMode(DeleteMode.DELETE_MODE_PERMANENT)
                .build()).getAck();
        WriteResponse stale = one(header("s", WriteOperation.WRITE_OPERATION_DELETE)
                .setTarget(ref("drive_item", "drive-1/file-3")).setExpectedRevisionId("old").build());
        WriteResponse missing = one(header("m", WriteOperation.WRITE_OPERATION_DELETE)
                .setTarget(ref("drive_item", "drive-1/file-4")).build());

        assertThat(recycled.getReceipt()).contains("recycle bin");
        assertThat(graph.requestsTo("/drives/drive-1/items/file-1").getFirst().ifMatch()).isEqualTo("e1");
        assertThat(gone.getReceipt()).contains("permanently");
        assertThat(reason(stale)).isEqualTo("WRITE_CONFLICT");
        assertThat(reason(missing)).isEqualTo("WRITE_TARGET_MISSING");
        assertThat(missing.getError().getCode()).isEqualTo(io.grpc.Status.Code.NOT_FOUND.value());
    }

    @Test
    void aDryRunReadsTheParentAndTakesTheBytesButWritesNothing() throws Exception {
        graph.stub("/drives/drive-1", "{\"id\":\"drive-1\",\"name\":\"Documents\",\"sharePointIds\":{"
                + "\"siteUrl\":\"https://contoso.sharepoint.com/sites/a\",\"siteId\":\"aaa\",\"webId\":\"111\"}}");
        WriteHeader header = patch(header("dry", WriteOperation.WRITE_OPERATION_CREATE),
                DriveItemCreate.newBuilder().setName("notes.txt").build())
                .setParent(ref("drive", "drive-1")).setDryRun(true).setContent(Content.getDefaultInstance()).build();

        WriteReceipt receipt = write(withContent(header, "abc".getBytes(StandardCharsets.UTF_8))).getLast().getAck();

        assertThat(receipt.getReceipt()).startsWith("dry run");
        assertThat(receipt.getContentBytes()).isEqualTo(3);
        assertThat(graph.requests()).noneMatch(r -> r.method().equals("PUT") || r.method().equals("POST")
                && !r.path().equals(TOKEN));
    }

    @Test
    void writesOutsideTheConnectionOrOfOtherKindsOrPatchesAreRefused() throws Exception {
        WriteResponse foreign = one(header("f", WriteOperation.WRITE_OPERATION_CREATE)
                .setPatch(Any.pack(Site.getDefaultInstance())).setParent(ref("drive", "drive-1")).build());
        WriteResponse acl = one(header("a", WriteOperation.WRITE_OPERATION_DELETE)
                .setTarget(ref("site_acl", SITE)).build());
        WriteResponse outside = write(List.of(WriteRequest.newBuilder().setHeader(patch(
                WriteHeader.newBuilder().setWriteId("o").setOperation(WriteOperation.WRITE_OPERATION_CREATE)
                        .setConnection(connection(s -> s.addDriveIds("drive-2"))),
                DriveItemCreate.newBuilder().setName("x").setFolder(true).build())
                .setParent(ref("drive", "drive-1"))).build())).getFirst();
        WriteResponse underSite = one(patch(header("s", WriteOperation.WRITE_OPERATION_CREATE),
                ListItemCreate.getDefaultInstance()).setParent(ref("site", SITE)).build());

        assertThat(reason(foreign)).isEqualTo("WRITE_INVALID_PATCH");
        assertThat(reason(acl)).isEqualTo("WRITE_UNSUPPORTED");
        assertThat(outside.getError().getMessage()).contains("outside the connection's drive_ids");
        assertThat(underSite.getError().getMessage()).contains("is not created under kind site");
    }
}
