package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.ContentState;
import ai.pipestream.microsoft.v1.DownloadItemRequest;
import ai.pipestream.microsoft.v1.DownloadItemResponse;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.SyncRequest;
import ai.pipestream.microsoft.v1.SyncResponse;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Inline content ({@code Sync} and {@code DownloadItem} with
 * {@code include_content}) is held to the tighter of the configured limit and
 * what one reply can hold: by the item's listed size, then by the download's
 * declared length before a body byte is read, then by the bytes read.
 */
@Timeout(120)
class InlineContentLimitTest {

    /** More than one protobuf message can hold. */
    private static final long THREE_GIB = 3L * 1024 * 1024 * 1024;

    /** The most a fake download writes when its client keeps reading. */
    private static final long ENDLESS = 256L * 1024 * 1024;

    private FakeGraphServer fake;
    private Server server;
    private ManagedChannel channel;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub;

    @BeforeEach
    void start() throws Exception {
        fake = FakeGraphServer.start();
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.builder()
                .tenantId("tenant-1").clientId("client-1").clientSecret("env-secret")
                .graphBaseUrl(fake.baseUrl()).authority(fake.baseUrl())
                .build();
        GraphFiles files = new GraphFiles(new GraphClient(fake.baseUrl(), () -> "token",
                AuthMode.AUTH_MODE_UNSPECIFIED));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(executor)
                .addService(new MicrosoftGrpcService(config, files, 0, null, null, 4))
                .build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
        fake.stub("/drives/d1", MicrosoftFixtures.driveJson("d1", "Docs"));
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        executor.shutdownNow();
        fake.close();
    }

    // ------------------------------------------------------------ no limit configured

    @Test
    void syncWithNoLimitDoesNotReadABodyThatOneReplyCannotHold() {
        // Listed as 5 bytes; the download declares 3 GiB and is served for as long as it is read.
        listed(file("huge", 5));
        AtomicLong served = fake.download("/drives/d1/items/huge/content", THREE_GIB,
                InlineContentLimitTest::endless);

        DriveItem item = sync(0).get("huge");

        assertThat(item.hasContent()).isFalse();
        assertThat(item.getContentState()).isEqualTo(ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT);
        assertThat(served.get()).as("body bytes served before the download was closed")
                .isLessThan(ENDLESS);
    }

    @Test
    void syncWithNoLimitDownloadsNothingOfAFileListedAsMoreThanOneReplyCanHold() {
        listed(file("huge", THREE_GIB));
        AtomicLong served = fake.download("/drives/d1/items/huge/content", THREE_GIB,
                InlineContentLimitTest::endless);

        DriveItem item = sync(0).get("huge");

        assertThat(item.hasContent()).isFalse();
        assertThat(item.getContentState()).isEqualTo(ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT);
        assertThat(fake.requestsTo("/drives/d1/items/huge/content")).isEmpty();
        assertThat(served.get()).isZero();
    }

    @Test
    @SuppressWarnings("deprecation")
    void downloadItemWithNoLimitDoesNotReadABodyThatOneReplyCannotHold() {
        fake.stub("/drives/d1/items/huge", file("huge", 5));
        AtomicLong served = fake.download("/drives/d1/items/huge/content", THREE_GIB,
                InlineContentLimitTest::endless);

        assertThatThrownBy(() -> stub.downloadItem(DownloadItemRequest.newBuilder().setDriveId("d1")
                .setItemId("huge").setIncludeContent(true).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
                    assertThat(e.getStatus().getDescription())
                            .contains("downloads as " + THREE_GIB + " bytes")
                            .contains("one reply can hold")
                            .contains("use DownloadContent");
                });
        assertThat(served.get()).as("body bytes served before the download was closed")
                .isLessThan(ENDLESS);
    }

    @Test
    @SuppressWarnings("deprecation")
    void downloadItemWithNoLimitDownloadsNothingOfAFileListedAsMoreThanOneReplyCanHold() {
        fake.stub("/drives/d1/items/huge", file("huge", THREE_GIB));

        assertThatThrownBy(() -> stub.downloadItem(DownloadItemRequest.newBuilder().setDriveId("d1")
                .setItemId("huge").setIncludeContent(true).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
                    assertThat(e.getStatus().getDescription())
                            .contains("is " + THREE_GIB + " bytes")
                            .contains("one reply can hold");
                });
        assertThat(fake.requestsTo("/drives/d1/items/huge/content")).isEmpty();
    }

    // ------------------------------------------------------------ declared length

    @Test
    void syncRefusesADeclaredLengthAboveTheLimitBeforeABodyByteIsRead() {
        // Listed as 5 bytes; the download declares 40 and ends without serving one.
        listed(file("grew", 5));
        AtomicLong served = fake.download("/drives/d1/items/grew/content", 40, out -> { });

        DriveItem item = sync(10).get("grew");

        assertThat(item.hasContent()).isFalse();
        assertThat(item.getContentState()).isEqualTo(ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT);
        assertThat(fake.requestsTo("/drives/d1/items/grew/content")).hasSize(1);
        assertThat(served.get()).isZero();
    }

    @Test
    @SuppressWarnings("deprecation")
    void downloadItemRefusesADeclaredLengthAboveTheLimitBeforeABodyByteIsRead() {
        fake.stub("/drives/d1/items/grew", file("grew", 5));
        AtomicLong served = fake.download("/drives/d1/items/grew/content", 40, out -> { });

        assertThatThrownBy(() -> stub.downloadItem(DownloadItemRequest.newBuilder().setDriveId("d1")
                .setItemId("grew").setIncludeContent(true).setMaxInlineBytes(10).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
                    assertThat(e.getStatus().getDescription())
                            .contains("downloads as 40 bytes, above the 10 byte inline limit");
                });
        assertThat(fake.requestsTo("/drives/d1/items/grew/content")).hasSize(1);
        assertThat(served.get()).isZero();
    }

    // ------------------------------------------------------------ bytes read

    @Test
    void syncHoldsABodyWithNoDeclaredLengthToTheLimitByTheBytesRead() {
        listed(file("grew", 5));
        AtomicLong served = fake.download("/drives/d1/items/grew/content", -1,
                InlineContentLimitTest::endless);

        DriveItem item = sync(10).get("grew");

        assertThat(item.hasContent()).isFalse();
        assertThat(item.getContentState()).isEqualTo(ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT);
        assertThat(served.get()).as("body bytes served before the download was closed")
                .isPositive().isLessThan(ENDLESS);
    }

    @Test
    @SuppressWarnings("deprecation")
    void downloadItemHoldsABodyWithNoDeclaredLengthToTheLimitByTheBytesRead() {
        fake.stub("/drives/d1/items/grew", file("grew", 5));
        AtomicLong served = fake.download("/drives/d1/items/grew/content", -1,
                InlineContentLimitTest::endless);

        assertThatThrownBy(() -> stub.downloadItem(DownloadItemRequest.newBuilder().setDriveId("d1")
                .setItemId("grew").setIncludeContent(true).setMaxInlineBytes(10).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
                    assertThat(e.getStatus().getDescription())
                            .contains("downloaded to more than the 10 byte inline limit");
                });
        assertThat(served.get()).as("body bytes served before the download was closed")
                .isPositive().isLessThan(ENDLESS);
    }

    @Test
    void anUnderstatedDeclaredLengthIsCaughtByTheBytesRead() throws IOException {
        Body body = new Body(40);

        DriveItemExpander.Inlined inlined = DriveItemExpander.inline(
                new GraphClient.Content(200, "text/plain", 3, body), 10);

        assertThat(inlined.content()).isNull();
        assertThat(inlined.declaredLength()).isEqualTo(3);
        assertThat(body.read).as("bytes read of the 40").isEqualTo(11);
    }

    @Test
    void anOverstatedDeclaredLengthIsRefusedWithoutReading() throws IOException {
        Body body = new Body(4);

        DriveItemExpander.Inlined inlined = DriveItemExpander.inline(
                new GraphClient.Content(200, "text/plain", 11, body), 10);

        assertThat(inlined.content()).isNull();
        assertThat(body.read).isZero();
    }

    // ------------------------------------------------------------ within the limit

    @Test
    void aBodyOfExactlyTheLimitIsInlinedWhole() throws IOException {
        byte[] bytes = "0123456789".getBytes(StandardCharsets.US_ASCII);

        for (long declared : new long[] {10, -1}) {
            DriveItemExpander.Inlined inlined = DriveItemExpander.inline(new GraphClient.Content(
                    200, "text/plain", declared, new ByteArrayInputStream(bytes)), 10);

            assertThat(inlined.content()).isEqualTo(ByteString.copyFrom(bytes));
        }
    }

    @Test
    void aBodyWithNoDeclaredLengthIsInlinedWhenItIsWithinTheLimit() {
        listed(file("small", 5));
        byte[] bytes = "hello".getBytes(StandardCharsets.US_ASCII);
        fake.download("/drives/d1/items/small/content", -1, out -> out.write(bytes, 0, bytes.length));

        for (long max : new long[] {0, 5}) {
            DriveItem item = sync(max).get("small");

            assertThat(item.getContentState()).isEqualTo(ContentState.CONTENT_STATE_INLINED);
            assertThat(item.getContent().toStringUtf8()).isEqualTo("hello");
        }
    }

    // ------------------------------------------------------------ what one reply can hold

    @Test
    void theRoomLeavesSpaceForEverythingElseInTheReply() {
        DriveItem item = DriveItem.newBuilder().setId("f").setDriveId("d1").setName("a.txt")
                .setSize(5).build();
        ByteString content = ByteString.copyFrom(new byte[1024]);
        DriveItem inlined = item.toBuilder().setContent(content)
                .setContentState(ContentState.CONTENT_STATE_INLINED).build();

        DownloadItemResponse unary = DownloadItemResponse.newBuilder().setItem(item).build();
        long unaryRoom = DriveItemExpander.inlineRoom(unary.getSerializedSize(), 1);
        long unaryOverhead = unary.toBuilder().setItem(inlined).build().getSerializedSize()
                - content.size();

        MicrosoftChange change = MicrosoftChange.newBuilder().setChangeId("c").setCursor("run")
                .setEntity(MicrosoftEntity.newBuilder().setEntityId("f").setDriveItem(item)).build();
        SyncResponse streamed = SyncResponse.newBuilder().setChange(change).build();
        long streamedRoom = DriveItemExpander.inlineRoom(streamed.getSerializedSize(), 3);
        long streamedOverhead = SyncResponse.newBuilder().setChange(change.toBuilder().setEntity(
                change.getEntity().toBuilder().setDriveItem(inlined))).build().getSerializedSize()
                - content.size();

        // A length prefix grows by at most 3 bytes between this content and the largest.
        assertThat(unaryRoom).isPositive()
                .isLessThanOrEqualTo(Integer.MAX_VALUE - unaryOverhead - 2 * 3);
        assertThat(streamedRoom).isPositive()
                .isLessThanOrEqualTo(Integer.MAX_VALUE - streamedOverhead - 4 * 3);
        assertThat(DriveItemExpander.inlineLimit(0, unaryRoom)).isEqualTo(unaryRoom);
        assertThat(DriveItemExpander.inlineLimit(10, unaryRoom)).isEqualTo(10);
        assertThat(DriveItemExpander.inlineLimit(Long.MAX_VALUE, unaryRoom)).isEqualTo(unaryRoom);
    }

    // ------------------------------------------------------------ helpers

    private void listed(String... items) {
        fake.stub("/drives/d1/root/delta", MicrosoftFixtures.deltaJson(
                fake.baseUrl() + "/drives/d1/root/delta?token=t1", items));
    }

    private Map<String, DriveItem> sync(long maxInlineBytes) {
        Map<String, DriveItem> items = new LinkedHashMap<>();
        stub.sync(SyncRequest.newBuilder().addDriveIds("d1").setIncludeContent(true)
                .setMaxInlineBytes(maxInlineBytes).build()).forEachRemaining(response -> {
                    if (response.getEventCase() == SyncResponse.EventCase.CHANGE && response.getChange()
                            .getEntity().getEntityCase() == MicrosoftEntity.EntityCase.DRIVE_ITEM) {
                        DriveItem item = response.getChange().getEntity().getDriveItem();
                        items.put(item.getId(), item);
                    }
                });
        return items;
    }

    private static String file(String id, long size) {
        return MicrosoftFixtures.fileJson(id, id + ".txt", "d1")
                .replace("\"size\": 12", "\"size\": " + size);
    }

    /** Writes blocks until {@link #ENDLESS} bytes are out or the client stops reading. */
    private static void endless(java.io.OutputStream out) throws IOException {
        byte[] block = new byte[64 * 1024];
        for (long written = 0; written < ENDLESS; written += block.length) {
            out.write(block, 0, block.length);
        }
    }

    /** A body of zeros that counts the bytes read from it. */
    private static final class Body extends InputStream {

        private long left;
        private long read;

        Body(long length) {
            this.left = length;
        }

        @Override
        public int read() {
            if (left == 0) {
                return -1;
            }
            left--;
            read++;
            return 0;
        }
    }
}
