package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.Content;
import ai.pipestream.integration.v1.DeleteMode;
import ai.pipestream.integration.v1.DiscoverRequest;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.FetchFrame;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.integration.v1.WriteContentChunk;
import ai.pipestream.integration.v1.WriteContentEnd;
import ai.pipestream.integration.v1.WriteHeader;
import ai.pipestream.integration.v1.WriteOperation;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.integration.v1.WriteRequest;
import ai.pipestream.integration.v1.WriteResponse;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItemCreate;
import ai.pipestream.microsoft.v1.DriveItemUpdate;
import ai.pipestream.microsoft.v1.FieldValue;
import ai.pipestream.microsoft.v1.ListItemCreate;
import ai.pipestream.microsoft.v1.ListItemUpdate;
import ai.pipestream.microsoft.v1.SharePointList;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * {@code ConnectorService.Write} against the real tenant, in a new folder of
 * the site's document library that it deletes, and in the coverage list
 * ({@link MicrosoftLiveFixtureIT#LIST_NAME}), where it adds one item and
 * deletes it. Runs in {@code liveWriteTest} with {@code MICROSOFT_LIVE_WRITE=1}
 * and {@code MICROSOFT_SITE_ID}; skips otherwise.
 */
class MicrosoftConnectorWriteIT {

    private ConnectorServiceGrpc.ConnectorServiceBlockingStub blocking;
    private ManagedChannel channel;
    private ConnectionContext connection;

    @Test
    void filesFoldersAndListItemsAreWrittenReadBackAndDeleted() throws Exception {
        assumeTrue("1".equals(System.getenv("MICROSOFT_LIVE_WRITE")), "MICROSOFT_LIVE_WRITE is not 1; skipping");
        String siteId = System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID);
        assumeTrue(siteId != null && !siteId.isBlank(), "no MICROSOFT_SITE_ID; skipping");
        connection = ConnectionContext.newBuilder().setConnectionId("live-write")
                .setSettings(Any.pack(ConnectorSettings.newBuilder()
                        .setTenantId(System.getenv(MicrosoftConnectorConfig.ENV_TENANT_ID).trim())
                        .setClientId(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_ID).trim())
                        .addSiteIds(siteId.trim()).build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder()
                        .setClientSecret(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_SECRET)).build()))
                .build();
        String name = InProcessServerBuilder.generateName();
        try (MicrosoftConnectorGrpcService connector = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS)) {
            Server server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                    .addService(connector).build().start();
            channel = InProcessChannelBuilder.forName(name).build();
            try {
                blocking = ConnectorServiceGrpc.newBlockingStub(channel);
                List<Entity> containers = new ArrayList<>();
                blocking.discover(DiscoverRequest.newBuilder().setConnection(connection)
                        .setParent(MicrosoftEntities.ref("live-write", "site", siteId.trim())).build())
                        .forEachRemaining(response -> containers.add(response.getEntity()));
                driveItems(containers);
                listItems(containers);
            } finally {
                channel.shutdownNow();
                server.shutdownNow();
            }
        }
    }

    /** A folder and a file in it in one stream, the file replaced and renamed, a stale update, both deleted. */
    private void driveItems(List<Entity> containers) throws Exception {
        Entity drive = containers.stream().filter(entity -> entity.getRef().getKind().equals("drive"))
                .filter(entity -> !unpack(entity, Drive.class).getIsSystem())
                .min(Comparator.comparing(entity -> !unpack(entity, Drive.class).getName().equals("Documents")))
                .orElseThrow();
        String folderName = "pipestream-connector-write-" + System.currentTimeMillis();
        byte[] first = "first bytes".getBytes(StandardCharsets.UTF_8);
        List<WriteRequest> frames = new ArrayList<>();
        frames.add(frame(header("folder", WriteOperation.WRITE_OPERATION_CREATE, DriveItemCreate.newBuilder()
                .setName(folderName).setFolder(true).build()).setParent(drive.getRef()).build()));
        frames.addAll(content(header("file", WriteOperation.WRITE_OPERATION_CREATE, DriveItemCreate.newBuilder()
                .setName("a.txt").build()).setParentWriteId("folder")
                .setContent(Content.newBuilder().setMediaType("text/plain").setSizeBytes(first.length)).build(), first));
        List<WriteResponse> created = write(frames);
        WriteReceipt folder = ack(created, "folder");
        WriteReceipt file = ack(created, "file");
        assertThat(file.getContentBytes()).isEqualTo(first.length);
        assertThat(file.getRevisionId()).isNotBlank();
        report("CREATE folder + file through parent_write_id", folder.getEntity().getNativeId() + ", "
                + file.getEntity().getNativeId() + " at " + file.getRevisionId());

        byte[] second = "second, longer bytes".getBytes(StandardCharsets.UTF_8);
        WriteReceipt updated = ack(write(content(header("update", WriteOperation.WRITE_OPERATION_UPDATE,
                DriveItemUpdate.newBuilder().setName("b.txt").build()).setTarget(file.getEntity())
                .setExpectedRevisionId(file.getRevisionId())
                .setContent(Content.newBuilder().setMediaType("text/plain").setSizeBytes(second.length)).build(),
                second)), "update");
        assertThat(updated.getRevisionId()).isNotEqualTo(file.getRevisionId());
        Entity read = fetched(updated.getEntity(), second);
        assertThat(read.getTitle()).isEqualTo("b.txt");
        report("UPDATE content + rename at the expected revision", read.getTitle() + " now at "
                + updated.getRevisionId());

        WriteResponse stale = write(List.of(frame(header("stale", WriteOperation.WRITE_OPERATION_UPDATE,
                DriveItemUpdate.newBuilder().setName("c.txt").build()).setTarget(file.getEntity())
                .setExpectedRevisionId(file.getRevisionId()).build()))).getFirst();
        assertThat(reason(stale)).isEqualTo("WRITE_CONFLICT");
        report("UPDATE at a stale revision", "refused " + reason(stale));

        WriteReceipt recycled = ack(write(List.of(frame(header("delete-file", WriteOperation.WRITE_OPERATION_DELETE,
                null).setTarget(file.getEntity()).setExpectedRevisionId(updated.getRevisionId()).build()))),
                "delete-file");
        WriteReceipt removed = ack(write(List.of(frame(header("delete-folder", WriteOperation.WRITE_OPERATION_DELETE,
                null).setTarget(folder.getEntity()).setDeleteMode(DeleteMode.DELETE_MODE_PERMANENT).build()))),
                "delete-folder");
        report("DELETE file (recycle bin) and folder (permanent)", recycled.getReceipt() + "; " + removed.getReceipt());
    }

    /** One item of the coverage list: created, updated at its revision, deleted. */
    private void listItems(List<Entity> containers) throws Exception {
        Entity list = containers.stream().filter(entity -> entity.getRef().getKind().equals("list"))
                .filter(entity -> MicrosoftLiveFixtureIT.LIST_NAME.equals(unpack(entity, SharePointList.class)
                        .getDisplayName()) || MicrosoftLiveFixtureIT.LIST_NAME.equals(unpack(entity,
                        SharePointList.class).getName()))
                .findFirst().orElseThrow(() -> new AssertionError("the site has no list "
                        + MicrosoftLiveFixtureIT.LIST_NAME + "; run run_live_fixture first"));
        String title = "pipestream-connector-write-" + System.currentTimeMillis();
        WriteReceipt created = ack(write(List.of(frame(header("item", WriteOperation.WRITE_OPERATION_CREATE,
                ListItemCreate.newBuilder().addFields(FieldValue.newBuilder().setName("Title").setText(title))
                        .build()).setParent(list.getRef()).build()))), "item");
        WriteReceipt updated = ack(write(List.of(frame(header("item-update", WriteOperation.WRITE_OPERATION_UPDATE,
                ListItemUpdate.newBuilder().addFields(FieldValue.newBuilder().setName("Title")
                        .setText(title + "-updated")).build()).setTarget(created.getEntity())
                .setExpectedRevisionId(created.getRevisionId()).build()))), "item-update");
        assertThat(fetched(created.getEntity(), null).getRevisionId()).isEqualTo(updated.getRevisionId());
        WriteResponse permanent = write(List.of(frame(header("item-permanent", WriteOperation.WRITE_OPERATION_DELETE,
                null).setTarget(created.getEntity()).setDeleteMode(DeleteMode.DELETE_MODE_PERMANENT).build())))
                .getFirst();
        assertThat(reason(permanent)).isEqualTo("WRITE_UNSUPPORTED");
        WriteReceipt deleted = ack(write(List.of(frame(header("item-delete", WriteOperation.WRITE_OPERATION_DELETE,
                null).setTarget(created.getEntity()).build()))), "item-delete");
        report("list item CREATE, UPDATE at its revision, DELETE", created.getEntity().getNativeId() + ": "
                + created.getRevisionId() + " -> " + updated.getRevisionId() + "; " + deleted.getReceipt());
    }

    private WriteHeader.Builder header(String id, WriteOperation operation, Message patch) {
        WriteHeader.Builder header = WriteHeader.newBuilder().setWriteId(id).setConnection(connection)
                .setOperation(operation);
        return patch == null ? header : header.setPatch(Any.pack(patch));
    }

    private static WriteRequest frame(WriteHeader header) {
        return WriteRequest.newBuilder().setHeader(header).build();
    }

    private static List<WriteRequest> content(WriteHeader header, byte[] bytes) {
        return List.of(frame(header),
                WriteRequest.newBuilder().setChunk(WriteContentChunk.newBuilder().setWriteId(header.getWriteId())
                        .setData(ByteString.copyFrom(bytes))).build(),
                WriteRequest.newBuilder().setEnd(WriteContentEnd.newBuilder().setWriteId(header.getWriteId()))
                        .build());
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
        assertThat(done.await(2, TimeUnit.MINUTES)).isTrue();
        if (failed.get() != null) {
            throw new AssertionError("the Write call failed", failed.get());
        }
        return responses;
    }

    private static WriteReceipt ack(List<WriteResponse> responses, String writeId) {
        WriteResponse response = responses.stream().filter(r -> r.getWriteId().equals(writeId)).findFirst()
                .orElseThrow();
        assertThat(response.hasAck()).as("write " + writeId + ": " + response.getError().getMessage()).isTrue();
        return response.getAck();
    }

    /** The entity as Fetch reads it; with {@code bytes}, its content must be those bytes. */
    private Entity fetched(EntityRef ref, byte[] bytes) {
        List<FetchFrame> frames = new ArrayList<>();
        blocking.fetch(FetchRequest.newBuilder().setConnection(connection).setRef(ref)
                .setIncludeContent(bytes != null).build()).forEachRemaining(response -> frames.add(response.getFrame()));
        if (bytes != null) {
            ByteString streamed = frames.subList(1, frames.size() - 1).stream().map(FetchFrame::getContentChunk)
                    .reduce(ByteString.EMPTY, ByteString::concat);
            assertThat(streamed.toByteArray()).isEqualTo(bytes);
        }
        return frames.getFirst().getEntity();
    }

    private static String reason(WriteResponse response) throws Exception {
        for (Any detail : response.getError().getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                return detail.unpack(ErrorInfo.class).getReason();
            }
        }
        return "";
    }

    private static <T extends Message> T unpack(Entity entity, Class<T> type) {
        try {
            return entity.getPayload().unpack(type);
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftConnectorWriteIT] " + step + " -> " + result);
    }
}
