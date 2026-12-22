package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.UploadItemEnd;
import ai.pipestream.microsoft.v1.UploadItemHeader;
import ai.pipestream.microsoft.v1.UploadItemRequest;
import ai.pipestream.microsoft.v1.UploadItemResponse;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The spool file of an {@code UploadItem} call that declares no size: held to
 * the operator's limit while receiving, refused with RESOURCE_EXHAUSTED when
 * its volume is full, and deleted however the call ends.
 */
@Timeout(120)
class UploadSpoolTest {

    private static final GrpcTransport TRANSPORT = GrpcTransport.from(Map.of());
    private static final String CONTENT_ROUTE = "/drives/d1/root:/file.bin:/content";

    @TempDir
    Path spoolDirectory;

    private FakeGraphServer fake;
    private MicrosoftGrpcService service;
    private Server server;
    private ManagedChannel channel;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private MicrosoftServiceGrpc.MicrosoftServiceStub async;

    @BeforeEach
    void start() throws Exception {
        fake = FakeGraphServer.start();
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.builder()
                .tenantId("tenant-1").clientId("client-1").clientSecret("env-secret")
                .graphBaseUrl(fake.baseUrl()).authority(fake.baseUrl())
                .build();
        service = new MicrosoftGrpcService(config,
                new GraphFiles(new GraphClient(fake.baseUrl(), () -> "token")));
        service.uploadSpool(new UploadSpool(spoolDirectory));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(executor)
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        async = MicrosoftServiceGrpc.newStub(channel);
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        executor.shutdownNow();
        fake.close();
    }

    // ------------------------------------------------------------ the limit

    @Test
    void anUploadOfUndeclaredSizePastTheLimitIsRefusedWhileReceivingAndItsFileIsRemoved()
            throws Exception {
        service.uploadMaxSpoolBytes(1000);
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);

        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(700)));
        assertThat(awaitSpooled(700)).as("the spool file of the first chunk").hasSize(1);
        requests.onNext(chunk(bytes(301)));

        // No end frame was sent: the call is refused by the chunk that passes the limit.
        Status status = responses.awaitError();
        assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(status.getDescription())
                .contains("MICROSOFT_UPLOAD_MAX_SPOOL_BYTES")
                .contains("1000 bytes")
                .contains("declare size in the header");
        awaitNoSpoolFile();
        assertThat(fake.requestsTo(CONTENT_ROUTE)).isEmpty();
    }

    @Test
    void anUploadOfUndeclaredSizeOfExactlyTheLimitIsStored() throws Exception {
        service.uploadMaxSpoolBytes(1000);
        byte[] content = bytes(1000);

        List<UploadItemResponse> responses = upload(undeclared(), content, 700, sha256(content)).await();

        assertThat(responses.get(responses.size() - 1).getItem().getId()).isEqualTo("uploaded");
        assertThat(fake.only(CONTENT_ROUTE).bodyLength()).isEqualTo(1000);
        awaitNoSpoolFile();
    }

    @Test
    void withNoLimitAnUploadOfUndeclaredSizeIsSpooledStoredAndItsFileRemoved() throws Exception {
        assertThat(MicrosoftGrpcService.DEFAULT_UPLOAD_MAX_SPOOL_BYTES).isZero();
        byte[] content = bytes(300_000);
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);

        requests.onNext(header(undeclared()));
        requests.onNext(chunk(content));
        assertThat(awaitSpooled(content.length)).hasSize(1);
        requests.onNext(end(sha256(content)));
        requests.onCompleted();

        assertThat(responses.await().get(0).getItem().getId()).isEqualTo("uploaded");
        assertThat(fake.only(CONTENT_ROUTE).bodyLength()).isEqualTo(content.length);
        awaitNoSpoolFile();
    }

    @Test
    void theLimitDoesNotApplyToAnUploadThatDeclaresItsSize() throws Exception {
        AtomicInteger created = new AtomicInteger();
        service.uploadSpool(new UploadSpool(spoolDirectory) {
            @Override
            Path create() throws IOException {
                created.incrementAndGet();
                return super.create();
            }
        });
        service.uploadMaxSpoolBytes(10);
        byte[] content = bytes(2000);

        List<UploadItemResponse> responses = upload(undeclared().setSize(content.length), content, 700,
                sha256(content)).await();

        assertThat(responses.get(0).getItem().getId()).isEqualTo("uploaded");
        assertThat(fake.only(CONTENT_ROUTE).bodyLength()).isEqualTo(2000);
        assertThat(created).as("spool files created").hasValue(0);
    }

    @Test
    void aNegativeLimitIsRefused() {
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.uploadMaxSpoolBytes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------ every exit deletes the file

    @Test
    void aCancelledUploadLeavesNoFile() throws Exception {
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);
        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(5000)));
        assertThat(awaitSpooled(5000)).hasSize(1);

        requests.onError(Status.CANCELLED.withDescription("the caller gave up").asRuntimeException());

        awaitNoSpoolFile();
        assertThat(fake.requestsTo(CONTENT_ROUTE)).isEmpty();
    }

    @Test
    void anUploadThatGraphRefusesLeavesNoFile() throws Exception {
        fake.stub("PUT", CONTENT_ROUTE, FakeGraphServer.error(403, "accessDenied", Map.of()));
        byte[] content = bytes(5000);

        Status status = upload(undeclared(), content, 700, "").awaitError();

        assertThat(status.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(fake.requestsTo(CONTENT_ROUTE)).hasSize(1);
        awaitNoSpoolFile();
    }

    @Test
    void anUploadWithAWrongDigestLeavesNoFile() throws Exception {
        Status status = upload(undeclared(), bytes(5000), 700, "00").awaitError();

        assertThat(status.getCode()).isEqualTo(Status.Code.DATA_LOSS);
        assertThat(fake.requestsTo(CONTENT_ROUTE)).isEmpty();
        awaitNoSpoolFile();
    }

    @Test
    void anUploadThatEndsWithoutAnEndFrameLeavesNoFile() throws Exception {
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);
        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(5000)));
        assertThat(awaitSpooled(5000)).hasSize(1);

        requests.onCompleted();

        assertThat(responses.awaitError().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        awaitNoSpoolFile();
    }

    @Test
    void anUploadWithASecondHeaderLeavesNoFile() throws Exception {
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);
        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(5000)));
        assertThat(awaitSpooled(5000)).hasSize(1);

        requests.onNext(header(undeclared()));

        assertThat(responses.awaitError().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        awaitNoSpoolFile();
    }

    @Test
    void aClientWhoseConnectionIsLostMidStreamLeavesNoFile() throws Exception {
        Server netty = MicrosoftServer.start(TRANSPORT, 0, service);
        try (Relay relay = Relay.to(netty.getPort())) {
            ManagedChannel remote = TRANSPORT.channel("127.0.0.1:" + relay.port()).build();
            try {
                Collector responses = new Collector();
                StreamObserver<UploadItemRequest> requests =
                        MicrosoftServiceGrpc.newStub(remote).uploadItem(responses);
                requests.onNext(header(undeclared()));
                requests.onNext(chunk(bytes(5000)));
                assertThat(awaitSpooled(5000)).hasSize(1);

                // The connection is reset under the client: no cancel is sent for the call.
                relay.reset();

                awaitNoSpoolFile();
                assertThat(responses.awaitError().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(fake.requestsTo(CONTENT_ROUTE)).isEmpty();
            } finally {
                remote.shutdownNow();
            }
        } finally {
            netty.shutdownNow();
            netty.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aSpoolFileIsRemovedEvenWhenClosingItFails() throws Exception {
        service.uploadSpool(new UploadSpool(spoolDirectory) {
            @Override
            OutputStream open(Path file) throws IOException {
                return new FilterOutputStream(super.open(file)) {
                    @Override
                    public void write(byte[] buffer, int offset, int length) throws IOException {
                        out.write(buffer, offset, length);
                    }

                    @Override
                    public void close() throws IOException {
                        super.close();
                        throw new IOException("close failed");
                    }
                };
            }
        });
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);
        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(5000)));
        assertThat(awaitSpooled(5000)).hasSize(1);

        requests.onError(Status.CANCELLED.asRuntimeException());

        awaitNoSpoolFile();
    }

    // ------------------------------------------------------------ a full volume

    @Test
    void aChunkTheSpoolVolumeReportsAsFullIsResourceExhaustedAndItsFileIsRemoved() throws Exception {
        service.uploadSpool(failingAfter(1000, "No space left on device", Long.MAX_VALUE));

        Status status = uploadUntilRefused();

        assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(status.getDescription())
                .contains("spool volume has no space left")
                .contains("No space left on device")
                .contains("declare size in the header");
        awaitNoSpoolFile();
        assertThat(fake.requestsTo(CONTENT_ROUTE)).isEmpty();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aChunkTheOperatingSystemHasNoSpaceForIsResourceExhausted() throws Exception {
        // Every write to /dev/full fails as a write to a full volume does.
        service.uploadSpool(new UploadSpool(spoolDirectory) {
            @Override
            OutputStream open(Path file) throws IOException {
                return Files.newOutputStream(Path.of("/dev/full"));
            }
        });
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);

        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(700)));

        Status status = responses.awaitError();
        assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(status.getDescription()).contains("spool volume has no space left");
        awaitNoSpoolFile();
        assertThat(fake.requestsTo(CONTENT_ROUTE)).isEmpty();
    }

    @Test
    void aFailedChunkOnAVolumeWithLessRoomThanItNeedsIsResourceExhausted() throws Exception {
        service.uploadSpool(failingAfter(1000, "Write failed", 12));

        Status status = uploadUntilRefused();

        assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(status.getDescription()).contains("spool volume has no space left");
        awaitNoSpoolFile();
    }

    @Test
    void aFailedChunkOnAVolumeWithRoomKeepsItsOwnErrorAndItsFileIsRemoved() throws Exception {
        service.uploadSpool(failingAfter(1000, "Input/output error", Long.MAX_VALUE));

        Status status = uploadUntilRefused();

        assertThat(status.getCode()).isNotEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(status.getDescription()).contains("Input/output error");
        awaitNoSpoolFile();
    }

    @Test
    void aSpoolFileThatAFullVolumeCannotCreateIsResourceExhausted() throws Exception {
        service.uploadSpool(new UploadSpool(spoolDirectory) {
            @Override
            Path create() throws IOException {
                throw new IOException("No space left on device");
            }
        });
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);

        requests.onNext(header(undeclared()));

        assertThat(responses.awaitError().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        awaitNoSpoolFile();
    }

    // ------------------------------------------------------------ helpers

    /** Sends 700 byte chunks with no end frame until the server refuses the call. */
    private Status uploadUntilRefused() throws Exception {
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);
        requests.onNext(header(undeclared()));
        requests.onNext(chunk(bytes(700)));
        assertThat(awaitSpooled(700)).hasSize(1);
        requests.onNext(chunk(bytes(700)));
        return responses.awaitError();
    }

    /**
     * Spool files whose writes fail with {@code message} once more than
     * {@code capacity} bytes were written, on a volume reporting {@code usable}
     * bytes of room.
     */
    private UploadSpool failingAfter(long capacity, String message, long usable) {
        return new UploadSpool(spoolDirectory) {
            @Override
            OutputStream open(Path file) throws IOException {
                OutputStream out = super.open(file);
                return new OutputStream() {
                    private long written;

                    @Override
                    public void write(int value) throws IOException {
                        write(new byte[] {(byte) value}, 0, 1);
                    }

                    @Override
                    public void write(byte[] buffer, int offset, int length) throws IOException {
                        if (written + length > capacity) {
                            throw new IOException(message);
                        }
                        out.write(buffer, offset, length);
                        written += length;
                    }

                    @Override
                    public void close() throws IOException {
                        out.close();
                    }
                };
            }

            @Override
            long usableBytes(Path file) {
                return usable;
            }
        };
    }

    private static UploadItemHeader.Builder undeclared() {
        return UploadItemHeader.newBuilder().setDriveId("d1").setName("file.bin");
    }

    private Collector upload(UploadItemHeader.Builder header, byte[] content, int chunk, String sha256) {
        Collector responses = new Collector();
        StreamObserver<UploadItemRequest> requests = async.uploadItem(responses);
        requests.onNext(header(header));
        for (int offset = 0; offset < content.length; offset += chunk) {
            requests.onNext(chunk(java.util.Arrays.copyOfRange(content, offset,
                    Math.min(content.length, offset + chunk))));
        }
        requests.onNext(end(sha256));
        requests.onCompleted();
        return responses;
    }

    private List<Path> spoolFiles() throws IOException {
        try (Stream<Path> files = Files.list(spoolDirectory)) {
            return files.toList();
        }
    }

    /** Waits until the spool directory holds {@code bytes} bytes, and returns its files. */
    private List<Path> awaitSpooled(long bytes) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            long total = 0;
            List<Path> files = spoolFiles();
            for (Path file : files) {
                total += Files.size(file);
            }
            if (total == bytes) {
                return files;
            }
            assertThat(System.nanoTime()).as("spooled %d of %d bytes within 30 s", total, bytes)
                    .isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private void awaitNoSpoolFile() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!spoolFiles().isEmpty()) {
            assertThat(System.nanoTime()).as("spool files gone within 30 s: %s", spoolFiles())
                    .isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static byte[] bytes(int length) {
        byte[] content = new byte[length];
        new Random(length).nextBytes(content);
        return content;
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static UploadItemRequest header(UploadItemHeader.Builder header) {
        return UploadItemRequest.newBuilder().setHeader(header).build();
    }

    private static UploadItemRequest chunk(byte[] content) {
        return UploadItemRequest.newBuilder().setChunk(ByteString.copyFrom(content)).build();
    }

    private static UploadItemRequest end(String sha256) {
        return UploadItemRequest.newBuilder()
                .setEnd(UploadItemEnd.newBuilder().setSha256(sha256)).build();
    }

    /** Collects the responses of one upload. */
    private static final class Collector implements StreamObserver<UploadItemResponse> {
        private final List<UploadItemResponse> all = new ArrayList<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public synchronized void onNext(UploadItemResponse value) {
            all.add(value);
        }

        @Override
        public void onError(Throwable t) {
            error.set(t);
            done.countDown();
        }

        @Override
        public void onCompleted() {
            done.countDown();
        }

        List<UploadItemResponse> await() throws InterruptedException {
            assertThat(done.await(30, TimeUnit.SECONDS)).as("the call ended").isTrue();
            assertThat(error.get()).isNull();
            synchronized (this) {
                return List.copyOf(all);
            }
        }

        Status awaitError() throws InterruptedException {
            assertThat(done.await(30, TimeUnit.SECONDS)).as("the call ended").isTrue();
            assertThat(error.get()).isNotNull();
            return Status.fromThrowable(error.get());
        }
    }

    /** Forwards one TCP connection to a port, until it is reset. */
    private static final class Relay implements AutoCloseable {
        private final ServerSocket listener;
        private final int target;
        private volatile Socket inbound;
        private volatile Socket outbound;

        private Relay(ServerSocket listener, int target) {
            this.listener = listener;
            this.target = target;
        }

        static Relay to(int target) throws IOException {
            Relay relay = new Relay(new ServerSocket(0, 1, InetAddress.getLoopbackAddress()), target);
            Thread.ofVirtual().start(relay::serve);
            return relay;
        }

        int port() {
            return listener.getLocalPort();
        }

        private void serve() {
            try {
                inbound = listener.accept();
                outbound = new Socket(InetAddress.getLoopbackAddress(), target);
                Socket from = inbound;
                Socket to = outbound;
                Thread.ofVirtual().start(() -> pump(from, to));
                pump(to, from);
            } catch (IOException e) {
                // The relay was closed.
            }
        }

        private static void pump(Socket from, Socket to) {
            try {
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                byte[] buffer = new byte[16 * 1024];
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException e) {
                // The connection was reset.
            }
        }

        /** Resets both sides of the connection. */
        void reset() throws IOException {
            for (Socket socket : new Socket[] {inbound, outbound}) {
                socket.setSoLinger(true, 0);
                socket.close();
            }
        }

        @Override
        public void close() throws IOException {
            listener.close();
            for (Socket socket : new Socket[] {inbound, outbound}) {
                if (socket != null) {
                    socket.close();
                }
            }
        }
    }
}
