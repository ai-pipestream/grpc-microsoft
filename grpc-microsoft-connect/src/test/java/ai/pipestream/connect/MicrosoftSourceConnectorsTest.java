package ai.pipestream.connect;

import ai.pipestream.microsoft.GraphAuth;
import ai.pipestream.microsoft.GraphClient;
import ai.pipestream.microsoft.GraphFiles;
import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.SyncCursor;
import ai.pipestream.microsoft.v1.SyncRequest;
import ai.pipestream.microsoft.v1.SyncResponse;
import com.google.protobuf.Timestamp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MicrosoftSourceConnectorsTest {

    private Server server;
    private HttpServer graph;
    /** Requests the token endpoint of {@link #startCountingGraph} received. */
    private final AtomicInteger tokenRequests = new AtomicInteger();
    /** Client addresses of the connections that carried a Graph request to {@link #startCountingGraph}. */
    private final Set<InetSocketAddress> graphConnections = ConcurrentHashMap.newKeySet();

    @AfterEach
    void stop() {
        if (server != null) {
            server.shutdownNow();
        }
        if (graph != null) {
            graph.stop(0);
        }
    }

    @Test
    void microsoftConnectorMetadata() {
        MicrosoftSourceConnector connector = new MicrosoftSourceConnector();
        connector.start(Map.of("topic", "microsoft.changes"));
        assertThat(connector.version()).isEqualTo(ConnectVersion.VALUE);
        assertThat(connector.taskClass()).isEqualTo(MicrosoftSourceTask.class);
        assertThat(connector.taskConfigs(3)).hasSize(1);
        assertThat(connector.config().configKeys()).containsKeys(MicrosoftSourceConnector.TOPIC,
                MicrosoftSourceConnector.TENANT_ID, MicrosoftSourceConnector.DRIVE_IDS);
        connector.stop();
    }

    @Test
    void microsoftGrpcPollEmitsProtobufBytes() throws Exception {
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new MicrosoftServiceGrpc.MicrosoftServiceImplBase() {
                    @Override
                    public void sync(ai.pipestream.microsoft.v1.SyncRequest request,
                            StreamObserver<ai.pipestream.microsoft.v1.SyncResponse> observer) {
                        observer.onNext(ai.pipestream.microsoft.v1.SyncResponse.newBuilder()
                                .setChange(MicrosoftChange.newBuilder()
                                        .setChangeId("c1")
                                        .setOperation(
                                                ai.pipestream.microsoft.v1.ChangeOperation.CHANGE_OPERATION_UPSERT)
                                        .setEntity(MicrosoftEntity.newBuilder()
                                                .setEntityId("file-1")
                                                .setIngestedAt(Timestamp.newBuilder().setSeconds(1))
                                                .setDriveItem(DriveItem.newBuilder()
                                                        .setId("file-1")
                                                        .setName("notes.txt"))))
                                .build());
                        observer.onNext(ai.pipestream.microsoft.v1.SyncResponse.newBuilder()
                                .setResumeCursor("cursor-9")
                                .build());
                        observer.onCompleted();
                    }
                })
                .build()
                .start();

        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(Map.of(
                MicrosoftSourceConnector.TOPIC, "ms.changes",
                MicrosoftSourceConnector.GRPC_TARGET, "127.0.0.1:" + server.getPort(),
                MicrosoftSourceConnector.GRPC_PLAINTEXT, "true"));
        List<SourceRecord> records = task.poll();
        task.stop();

        assertThat(records).hasSize(1);
        assertThat(records.get(0).topic()).isEqualTo("ms.changes");
        MicrosoftChange parsed = MicrosoftChange.parseFrom((byte[]) records.get(0).value());
        assertThat(parsed.getEntity().getEntityId()).isEqualTo("file-1");
        assertThat(records.get(0).sourceOffset().get("cursor")).isEqualTo("cursor-9");
    }

    @Test
    void grpcPollSendsTheStoredCursorAndThenItsOwn() throws Exception {
        RecordingSync sync = new RecordingSync("cursor-9", "cursor-10");
        server = start(sync);

        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.withOffset(Map.of("cursor", "cursor-8")));
        task.start(grpcProps());
        List<SourceRecord> first = task.poll();
        List<SourceRecord> second = task.poll();
        task.stop();

        // Each pass is a delta pass from the cursor before it, so deletes
        // arrive and the drive is not republished.
        assertThat(sync.requests).extracting(r -> r.getSinceCursor())
                .containsExactly("cursor-8", "cursor-9");
        assertThat(first.get(0).sourceOffset().get("cursor")).isEqualTo("cursor-9");
        assertThat(second.get(0).sourceOffset().get("cursor")).isEqualTo("cursor-10");
    }

    @Test
    void grpcPollWithNoOffsetAsksForAFullEnumeration() throws Exception {
        RecordingSync sync = new RecordingSync("cursor-9");
        server = start(sync);

        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(grpcProps());
        task.poll();
        task.stop();

        assertThat(sync.requests).extracting(r -> r.getSinceCursor()).containsExactly("");
    }

    @Test
    void aWallClockOffsetFromAnOlderVersionIsNotSentAsACursor() throws Exception {
        RecordingSync sync = new RecordingSync("cursor-9");
        server = start(sync);

        // Older versions stored the poll's wall-clock time as the offset.
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.withOffset(
                Map.of("cursor", "2026-11-01T08:15:30.123456789Z")));
        task.start(grpcProps());
        List<SourceRecord> records = task.poll();
        task.stop();

        assertThat(sync.requests).extracting(r -> r.getSinceCursor()).containsExactly("");
        assertThat(records.get(0).sourceOffset().get("cursor")).isEqualTo("cursor-9");
    }

    @Test
    void grpcPollFailsWhenTheStreamEndsWithoutItsResumeCursor() throws Exception {
        RecordingSync sync = new RecordingSync();
        server = start(sync);

        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.withOffset(Map.of("cursor", "cursor-8")));
        task.start(grpcProps());

        // A truncated pass commits nothing: no records, no new offset.
        assertThatThrownBy(task::poll)
                .hasRootCauseMessage("Sync ended without its resume cursor");
        task.stop();
    }

    @Test
    void directPollResumesFromItsOffsetAndPublishesTheDelete() throws Exception {
        graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + graph.getAddress().getPort();
        List<String> deltaQueries = new CopyOnWriteArrayList<>();
        graph.createContext("/tenant-1/oauth2/v2.0/token", exchange -> reply(exchange, 200,
                "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":3600}"));
        graph.createContext("/drives/drive-1", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            if (path.equals("/drives/drive-1")) {
                reply(exchange, 200, "{\"id\":\"drive-1\",\"name\":\"Docs\","
                        + "\"driveType\":\"business\"}");
            } else if (path.equals("/drives/drive-1/root/delta")) {
                deltaQueries.add(query == null ? "" : query);
                if ("token=d1".equals(query)) {
                    reply(exchange, 200, "{\"value\":[{\"id\":\"file-1\",\"file\":{},"
                            + "\"deleted\":{},\"parentReference\":{\"id\":\"root\","
                            + "\"driveId\":\"drive-1\"}}],\"@odata.deltaLink\":\""
                            + base + "/drives/drive-1/root/delta?token=d2\"}");
                } else {
                    reply(exchange, 200, "{\"value\":[{\"id\":\"file-1\","
                            + "\"name\":\"notes.txt\",\"size\":12,"
                            + "\"file\":{\"mimeType\":\"text/plain\"},"
                            + "\"parentReference\":{\"id\":\"root\",\"driveId\":\"drive-1\"}}],"
                            + "\"@odata.deltaLink\":\"" + base
                            + "/drives/drive-1/root/delta?token=d1\"}");
                }
            } else {
                reply(exchange, 404, "{\"error\":{\"code\":\"notFound\",\"message\":\"none\"}}");
            }
        });
        graph.start();

        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(Map.of(
                MicrosoftSourceConnector.TOPIC, "ms.changes",
                MicrosoftSourceConnector.TENANT_ID, "tenant-1",
                MicrosoftSourceConnector.CLIENT_ID, "client-1",
                MicrosoftSourceConnector.CLIENT_SECRET, "secret-1",
                MicrosoftSourceConnector.DRIVE_IDS, "drive-1",
                MicrosoftSourceConnector.GRAPH_BASE_URL, base,
                MicrosoftSourceConnector.AUTHORITY, base));
        List<SourceRecord> first = task.poll();
        List<SourceRecord> second = task.poll();
        task.stop();

        // The first pass enumerates; its offset is the encoded SyncCursor
        // holding the drive's delta link, not a wall-clock string.
        assertThat(changes(first)).extracting(c -> c.getEntity().getEntityId())
                .contains("file-1");
        String offset = (String) first.get(0).sourceOffset().get("cursor");
        assertThat(SyncCursor.parseFrom(Base64.getUrlDecoder().decode(offset))
                .getDriveDeltaLinksMap())
                .containsEntry("drive-1", base + "/drives/drive-1/root/delta?token=d1");

        // The second pass reads the delta link, so the delete is published.
        assertThat(deltaQueries.get(deltaQueries.size() - 1)).isEqualTo("token=d1");
        assertThat(changes(second))
                .filteredOn(c -> c.getEntity().getEntityId().equals("file-1"))
                .extracting(MicrosoftChange::getOperation)
                .containsExactly(ChangeOperation.CHANGE_OPERATION_DELETE);
        String next = (String) second.get(0).sourceOffset().get("cursor");
        assertThat(SyncCursor.parseFrom(Base64.getUrlDecoder().decode(next))
                .getDriveDeltaLinksMap())
                .containsEntry("drive-1", base + "/drives/drive-1/root/delta?token=d2");
    }

    @Test
    void twoDirectPollsRequestOneTokenAndUseOneClient() throws Exception {
        String base = startCountingGraph(3600);
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(directProps(base));
        GraphAuth auth = task.directAuth();
        GraphFiles files = task.directFiles();
        assertThat(tokenRequests).hasValue(0);

        List<SourceRecord> first = task.poll();
        assertThat(tokenRequests).hasValue(1);
        Set<InetSocketAddress> firstPollConnections = Set.copyOf(graphConnections);
        List<SourceRecord> second = task.poll();

        // A connection is never shared by two HTTP clients, so a second poll
        // on the first poll's connection used the first poll's client.
        assertThat(changes(first)).isNotEmpty();
        assertThat(changes(second)).isNotEmpty();
        assertThat(tokenRequests).hasValue(1);
        assertThat(graphConnections).hasSize(1).isEqualTo(firstPollConnections);
        assertThat(task.directAuth()).isSameAs(auth);
        assertThat(task.directFiles()).isSameAs(files);
        task.stop();
    }

    @Test
    void aDirectModeTokenNearItsExpiryIsRequestedAgain() throws Exception {
        // Entra's answer says the token lasts 30 seconds, less than the
        // minute before expiry at which a token is replaced.
        String base = startCountingGraph(30);
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(directProps(base));

        task.poll();
        int afterFirst = tokenRequests.get();
        task.poll();
        task.stop();

        assertThat(afterFirst).isPositive();
        assertThat(tokenRequests.get()).isGreaterThan(afterFirst);
    }

    @Test
    void aDirectPollFailsWhenEntraRefusesTheToken() throws Exception {
        graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + graph.getAddress().getPort();
        graph.createContext("/tenant-1/oauth2/v2.0/token", exchange -> reply(exchange, 401,
                "{\"error\":\"invalid_client\",\"error_description\":\"refused\"}"));
        graph.start();
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(directProps(base));

        assertThatThrownBy(task::poll)
                .hasRootCauseMessage("Token request failed: invalid_client - refused");
        task.stop();
    }

    @Test
    void stopClosesWhatADirectModeStartBuilt() throws Exception {
        String base = startCountingGraph(3600);
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(directProps(base));
        GraphAuth auth = task.directAuth();
        GraphFiles files = task.directFiles();
        task.poll();
        assertThat(auth.clientCredentials().accessToken()).isEqualTo("t");
        try (GraphClient.Content drive = files.client().openContent("/drives/drive-1", "")) {
            assertThat(drive.status()).isEqualTo(200);
        }

        task.stop();

        assertThatThrownBy(auth::clientCredentials).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> files.client().openContent("/drives/drive-1", ""))
                .isInstanceOf(IOException.class);
        assertThat(task.directAuth()).isNull();
        assertThat(task.directFiles()).isNull();
        assertThatThrownBy(task::poll).hasRootCauseMessage("the task is stopped");
        task.stop();
    }

    @Test
    void aGrpcModeTaskBuildsNoDirectModeClients() throws Exception {
        RecordingSync sync = new RecordingSync("cursor-9");
        server = start(sync);
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(grpcProps());

        assertThat(task.directAuth()).isNull();
        assertThat(task.directFiles()).isNull();
        task.stop();
    }

    @Test
    void directPollInlinesContentWhenAskedTo() throws Exception {
        String base = startGraphWithOneFile();

        List<MicrosoftChange> changes = directPoll(base, Map.of(
                MicrosoftSourceConnector.INCLUDE_CONTENT, "true"));

        assertThat(changes).filteredOn(c -> c.getEntity().getEntityId().equals("file-1"))
                .singleElement()
                .satisfies(c -> assertThat(c.getEntity().getDriveItem().getContent().toStringUtf8())
                        .as("the file's bytes, with include.content=true in direct mode")
                        .isEqualTo("hello world!"));
    }

    @Test
    void directPollLeavesContentOutByDefault() throws Exception {
        String base = startGraphWithOneFile();

        List<MicrosoftChange> changes = directPoll(base, Map.of());

        assertThat(changes).filteredOn(c -> c.getEntity().getEntityId().equals("file-1"))
                .singleElement()
                .satisfies(c -> assertThat(c.getEntity().getDriveItem().hasContent()).isFalse());
    }

    @Test
    void directPollSaysWhenAFileIsOverTheInlineLimit() throws Exception {
        String base = startGraphWithOneFile();

        List<MicrosoftChange> changes = directPoll(base, Map.of(
                MicrosoftSourceConnector.INCLUDE_CONTENT, "true",
                MicrosoftSourceConnector.MAX_INLINE_BYTES, "5"));

        assertThat(changes).filteredOn(c -> c.getEntity().getEntityId().equals("file-1"))
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.getEntity().getDriveItem().hasContent()).isFalse();
                    assertThat(c.getEntity().getDriveItem().getContentState()).isEqualTo(
                            ai.pipestream.microsoft.v1.ContentState.CONTENT_STATE_OMITTED_OVER_LIMIT);
                });
    }

    @Test
    void directPollMarksInlinedContent() throws Exception {
        String base = startGraphWithOneFile();

        List<MicrosoftChange> changes = directPoll(base, Map.of(
                MicrosoftSourceConnector.INCLUDE_CONTENT, "true",
                MicrosoftSourceConnector.MAX_INLINE_BYTES, "12"));

        assertThat(changes).filteredOn(c -> c.getEntity().getEntityId().equals("file-1"))
                .singleElement()
                .satisfies(c -> assertThat(c.getEntity().getDriveItem().getContentState()).isEqualTo(
                        ai.pipestream.microsoft.v1.ContentState.CONTENT_STATE_INLINED));
    }

    @Test
    void aNegativeOrMalformedInlineLimitIsRefused() {
        for (String bad : List.of("-1", "ten")) {
            MicrosoftSourceTask task = new MicrosoftSourceTask();
            task.initialize(ConnectTestContexts.empty());
            assertThatThrownBy(() -> task.start(Map.of(
                    MicrosoftSourceConnector.TOPIC, "ms.changes",
                    MicrosoftSourceConnector.GRPC_TARGET, "127.0.0.1:1",
                    MicrosoftSourceConnector.GRPC_PLAINTEXT, "true",
                    MicrosoftSourceConnector.MAX_INLINE_BYTES, bad)))
                    .as("max.inline.bytes=%s", bad)
                    .isInstanceOf(org.apache.kafka.common.config.ConfigException.class);
        }
        assertThat(MicrosoftSourceConnector.definition().configKeys())
                .containsKey(MicrosoftSourceConnector.MAX_INLINE_BYTES);
    }

    @Test
    void aNegativeOrMalformedThrottleWaitIsRefused() {
        for (String bad : List.of("-1", "long")) {
            MicrosoftSourceTask task = new MicrosoftSourceTask();
            task.initialize(ConnectTestContexts.empty());
            assertThatThrownBy(() -> task.start(Map.of(
                    MicrosoftSourceConnector.TOPIC, "ms.changes",
                    MicrosoftSourceConnector.GRPC_TARGET, "127.0.0.1:1",
                    MicrosoftSourceConnector.GRPC_PLAINTEXT, "true",
                    MicrosoftSourceConnector.MAX_THROTTLE_WAIT_SECONDS, bad)))
                    .as("microsoft.max.throttle.wait.seconds=%s", bad)
                    .isInstanceOf(org.apache.kafka.common.config.ConfigException.class);
        }
        assertThat(MicrosoftSourceConnector.definition().configKeys())
                .containsKey(MicrosoftSourceConnector.MAX_THROTTLE_WAIT_SECONDS);
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void directPollGivesAThrottledAnswerBackAtOnceWhenTheThrottleWaitIsZero() throws Exception {
        graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + graph.getAddress().getPort();
        graph.createContext("/tenant-1/oauth2/v2.0/token", exchange -> reply(exchange, 200,
                "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":3600}"));
        java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        graph.createContext("/drives/drive-1", exchange -> {
            refused.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "600");
            reply(exchange, 429, "{\"error\":{\"code\":\"tooManyRequests\",\"message\":\"slow down\"}}");
        });
        graph.start();

        assertThatThrownBy(() -> directPoll(base, Map.of(
                MicrosoftSourceConnector.MAX_THROTTLE_WAIT_SECONDS, "0")))
                .hasRootCauseInstanceOf(ai.pipestream.microsoft.GraphClient.GraphApiException.class)
                .rootCause().hasMessageContaining("429");
        assertThat(refused.get()).isEqualTo(1);
    }

    @Test
    void grpcPollAsksForContentWithTheConfiguredLimit() throws Exception {
        RecordingSync sync = new RecordingSync("cursor-1");
        server = start(sync);
        Map<String, String> props = new java.util.HashMap<>(grpcProps());
        props.put(MicrosoftSourceConnector.INCLUDE_CONTENT, "true");
        props.put(MicrosoftSourceConnector.MAX_INLINE_BYTES, "1048576");
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(props);
        task.poll();
        task.stop();

        assertThat(sync.requests.get(0).getIncludeContent()).isTrue();
        assertThat(sync.requests.get(0).getMaxInlineBytes()).isEqualTo(1048576L);
    }

    /** A Graph with drive-1 holding the 12-byte notes.txt; returns its base URL. */
    private String startGraphWithOneFile() throws IOException {
        graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + graph.getAddress().getPort();
        graph.createContext("/tenant-1/oauth2/v2.0/token", exchange -> reply(exchange, 200,
                "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":3600}"));
        graph.createContext("/drives/drive-1", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/drives/drive-1")) {
                reply(exchange, 200, "{\"id\":\"drive-1\",\"name\":\"Docs\","
                        + "\"driveType\":\"business\"}");
            } else if (path.equals("/drives/drive-1/root/delta")) {
                reply(exchange, 200, "{\"value\":[{\"id\":\"file-1\","
                        + "\"name\":\"notes.txt\",\"size\":12,"
                        + "\"file\":{\"mimeType\":\"text/plain\"},"
                        + "\"parentReference\":{\"id\":\"root\",\"driveId\":\"drive-1\"}}],"
                        + "\"@odata.deltaLink\":\"" + base
                        + "/drives/drive-1/root/delta?token=d1\"}");
            } else if (path.equals("/drives/drive-1/items/file-1/content")) {
                reply(exchange, 200, "hello world!");
            } else {
                reply(exchange, 404, "{\"error\":{\"code\":\"notFound\",\"message\":\"none\"}}");
            }
        });
        graph.start();
        return base;
    }

    /**
     * A Graph with drive-1 holding notes.txt that counts the token requests and
     * the connections its Graph requests arrive on; returns its base URL.
     *
     * @param tokenLifetimeSeconds the {@code expires_in} of every token it issues
     */
    private String startCountingGraph(int tokenLifetimeSeconds) throws IOException {
        graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + graph.getAddress().getPort();
        graph.createContext("/tenant-1/oauth2/v2.0/token", exchange -> {
            tokenRequests.incrementAndGet();
            reply(exchange, 200, "{\"access_token\":\"t\",\"token_type\":\"Bearer\","
                    + "\"expires_in\":" + tokenLifetimeSeconds + "}");
        });
        graph.createContext("/drives/drive-1", exchange -> {
            graphConnections.add(exchange.getRemoteAddress());
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/drives/drive-1")) {
                reply(exchange, 200, "{\"id\":\"drive-1\",\"name\":\"Docs\","
                        + "\"driveType\":\"business\"}");
            } else if (path.equals("/drives/drive-1/root/delta")) {
                reply(exchange, 200, "{\"value\":[{\"id\":\"file-1\","
                        + "\"name\":\"notes.txt\",\"size\":12,"
                        + "\"file\":{\"mimeType\":\"text/plain\"},"
                        + "\"parentReference\":{\"id\":\"root\",\"driveId\":\"drive-1\"}}],"
                        + "\"@odata.deltaLink\":\"" + base
                        + "/drives/drive-1/root/delta?token=d1\"}");
            } else {
                reply(exchange, 404, "{\"error\":{\"code\":\"notFound\",\"message\":\"none\"}}");
            }
        });
        graph.start();
        return base;
    }

    private static Map<String, String> directProps(String base) {
        return Map.of(
                MicrosoftSourceConnector.TOPIC, "ms.changes",
                MicrosoftSourceConnector.TENANT_ID, "tenant-1",
                MicrosoftSourceConnector.CLIENT_ID, "client-1",
                MicrosoftSourceConnector.CLIENT_SECRET, "secret-1",
                MicrosoftSourceConnector.DRIVE_IDS, "drive-1",
                MicrosoftSourceConnector.GRAPH_BASE_URL, base,
                MicrosoftSourceConnector.AUTHORITY, base);
    }

    private static List<MicrosoftChange> directPoll(String base, Map<String, String> extra)
            throws Exception {
        Map<String, String> props = new java.util.HashMap<>(Map.of(
                MicrosoftSourceConnector.TOPIC, "ms.changes",
                MicrosoftSourceConnector.TENANT_ID, "tenant-1",
                MicrosoftSourceConnector.CLIENT_ID, "client-1",
                MicrosoftSourceConnector.CLIENT_SECRET, "secret-1",
                MicrosoftSourceConnector.DRIVE_IDS, "drive-1",
                MicrosoftSourceConnector.GRAPH_BASE_URL, base,
                MicrosoftSourceConnector.AUTHORITY, base));
        props.putAll(extra);
        MicrosoftSourceTask task = new MicrosoftSourceTask();
        task.initialize(ConnectTestContexts.empty());
        task.start(props);
        try {
            return changes(task.poll());
        } finally {
            task.stop();
        }
    }

    private Map<String, String> grpcProps() {
        return Map.of(
                MicrosoftSourceConnector.TOPIC, "ms.changes",
                MicrosoftSourceConnector.GRPC_TARGET, "127.0.0.1:" + server.getPort(),
                MicrosoftSourceConnector.GRPC_PLAINTEXT, "true");
    }

    private static Server start(RecordingSync sync) throws IOException {
        return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(sync)
                .build()
                .start();
    }

    private static List<MicrosoftChange> changes(List<SourceRecord> records) throws Exception {
        List<MicrosoftChange> out = new ArrayList<>();
        for (SourceRecord record : records) {
            out.add(MicrosoftChange.parseFrom((byte[]) record.value()));
        }
        return out;
    }

    private static void reply(HttpExchange exchange, int status, String json) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    /**
     * A MicrosoftService whose every Sync sends one change and then the
     * next of {@code cursors}; with none left it ends the stream without a
     * resume cursor.
     */
    private static final class RecordingSync extends MicrosoftServiceGrpc.MicrosoftServiceImplBase {

        final List<SyncRequest> requests = new CopyOnWriteArrayList<>();
        private final Queue<String> cursors;

        RecordingSync(String... cursors) {
            this.cursors = new ConcurrentLinkedQueue<>(List.of(cursors));
        }

        @Override
        public void sync(SyncRequest request, StreamObserver<SyncResponse> observer) {
            requests.add(request);
            observer.onNext(SyncResponse.newBuilder()
                    .setChange(MicrosoftChange.newBuilder()
                            .setChangeId("c" + requests.size())
                            .setOperation(ChangeOperation.CHANGE_OPERATION_UPSERT)
                            .setEntity(MicrosoftEntity.newBuilder()
                                    .setEntityId("file-1")
                                    .setIngestedAt(Timestamp.newBuilder().setSeconds(1))
                                    .setDriveItem(DriveItem.newBuilder()
                                            .setId("file-1")
                                            .setName("notes.txt"))))
                    .build());
            String cursor = cursors.poll();
            if (cursor != null) {
                observer.onNext(SyncResponse.newBuilder().setResumeCursor(cursor).build());
            }
            observer.onCompleted();
        }
    }
}
