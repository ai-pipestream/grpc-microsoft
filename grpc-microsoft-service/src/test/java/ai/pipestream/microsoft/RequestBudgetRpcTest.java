package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.GetMeRequest;
import ai.pipestream.microsoft.v1.GetMeResponse;
import ai.pipestream.microsoft.v1.GetSiteRequest;
import ai.pipestream.microsoft.v1.ListSiteGroupsRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.server.GrpcTransport;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.Any;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.text.MessageFormat;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The rpcs of one connection, Graph and SharePoint REST alike, keep to its request budget. */
class RequestBudgetRpcTest {

    private static final String WEB = "/sites/Team/_api";
    private static final int MAX_IN_FLIGHT = 2;

    private final AtomicInteger atFake = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicInteger held = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private FakeGraphServer fake;
    private GraphClient client;
    private MicrosoftConnectorConfig config;
    private Server server;
    private ManagedChannel channel;
    private MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub;

    @BeforeEach
    void start() throws Exception {
        fake = FakeGraphServer.startConcurrent();
        fake.stub("/me", MicrosoftFixtures.meJson());
        fake.stub("/sites/s1", "{\"id\":\"s1\",\"webUrl\":\"" + fake.baseUrl() + "/sites/Team\"}");
        fake.stub(WEB + "/web/sitegroups", "{\"value\":[]}");
        config = MicrosoftConnectorConfig.builder()
                .tenantId("t").clientId("c").clientSecret("s").graphBaseUrl(fake.baseUrl()).build();
        client = new GraphClient(fake.baseUrl(), () -> "graph-token",
                ai.pipestream.microsoft.v1.AuthMode.AUTH_MODE_DELEGATED,
                MicrosoftLimits.DEFAULTS.withMaxInFlight(MAX_IN_FLIGHT));
        MicrosoftGrpcService service = new MicrosoftGrpcService(config, new GraphFiles(client));
        service.sharePointTokens((session, resource) -> () -> "sharepoint-token");
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        release.countDown();
        channel.shutdownNow();
        server.shutdownNow();
        fake.close();
    }

    /**
     * Counts every request the fake has at a time, and holds the answers to
     * {@code /me} and to the SharePoint REST route until {@link #release} opens.
     */
    private void holdAnswers() {
        fake.intercept(request -> {
            peak.accumulateAndGet(atFake.incrementAndGet(), Math::max);
            try {
                if (request.path().equals("/me") || request.path().startsWith(WEB)) {
                    held.incrementAndGet();
                    release.await(30, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                atFake.decrementAndGet();
            }
            return null;
        });
    }

    @Test
    @Timeout(120)
    void graphAndSharePointRestRpcsOfOneConnectionShareTheInFlightBudget() throws Exception {
        int rpcs = 6;
        holdAnswers();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> answers = new ArrayList<>();
            // The SharePoint REST requests take every slot first: a Graph request
            // that goes out after that does not draw on the same budget.
            for (int i = 0; i < rpcs / 2; i++) {
                answers.add(pool.submit(() -> stub.listSiteGroups(
                        ListSiteGroupsRequest.newBuilder().setSiteId("s1").build())
                        .forEachRemaining(group -> { })));
            }
            // Two SharePoint REST requests hold the slots. The third rpc may still
            // wait for a slot for its site read, so its read is not awaited here.
            GraphClientBudgetTest.await(() -> held.get() == MAX_IN_FLIGHT,
                    "the SharePoint REST requests to take the slots");
            for (int i = 0; i < rpcs / 2; i++) {
                answers.add(pool.submit(() -> stub.getMe(GetMeRequest.getDefaultInstance())));
            }
            // Every rpc now has a held request at the fake or waits for a slot.
            GraphClientBudgetTest.await(() -> atFake.get() + client.waitingForSlot() == rpcs,
                    "every rpc to be held or waiting");
            assertThat(fake.requestsTo("/me")).isEmpty();
            assertThat(atFake.get()).isEqualTo(MAX_IN_FLIGHT);
            assertThat(client.idleSlots()).isZero();
            release.countDown();
            for (Future<?> answer : answers) {
                answer.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(peak.get()).isEqualTo(MAX_IN_FLIGHT);
        assertThat(fake.requestsTo("/me")).hasSize(rpcs / 2);
        assertThat(fake.requestsTo(WEB + "/web/sitegroups")).hasSize(rpcs / 2)
                .allMatch(request -> request.authorization().equals("Bearer sharepoint-token"));
        assertThat(client.idleSlots()).isEqualTo(MAX_IN_FLIGHT);
    }

    @Test
    @Timeout(120)
    void cancelledRpcsReturnTheirSlots() throws Exception {
        holdAnswers();
        MicrosoftServiceGrpc.MicrosoftServiceFutureStub async = MicrosoftServiceGrpc.newFutureStub(channel);

        // Two rpcs hold the slots with requests in flight, a third waits for one.
        List<ListenableFuture<GetMeResponse>> calls = new ArrayList<>();
        for (int i = 0; i < MAX_IN_FLIGHT; i++) {
            calls.add(async.getMe(GetMeRequest.getDefaultInstance()));
        }
        GraphClientBudgetTest.await(() -> held.get() == MAX_IN_FLIGHT, "the slots to be taken");
        calls.add(async.getMe(GetMeRequest.getDefaultInstance()));
        GraphClientBudgetTest.await(() -> client.waitingForSlot() == 1, "the third rpc to wait");
        for (ListenableFuture<GetMeResponse> call : calls) {
            call.cancel(true);
        }
        release.countDown();

        GraphClientBudgetTest.await(() -> client.idleSlots() == MAX_IN_FLIGHT
                && client.waitingForSlot() == 0, "every slot to come back");
        assertThat(calls).allMatch(Future::isCancelled);
        assertThat(stub.getMe(GetMeRequest.getDefaultInstance()).getUser().getId()).isEqualTo("user-1");
    }

    @Test
    @Timeout(120)
    void eachSavedConnectionHasABudgetOfItsOwnWithTheSameLimits() throws Exception {
        fake.stub("/tenant-a/oauth2/v2.0/token", "{\"access_token\":\"token-a\",\"expires_in\":3600}");
        fake.stub("/tenant-b/oauth2/v2.0/token", "{\"access_token\":\"token-b\",\"expires_in\":3600}");
        fake.intercept(request -> {
            if ("Bearer token-a".equals(request.authorization())) {
                held.incrementAndGet();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return null;
        });
        MicrosoftConnectorGrpcService connector = new MicrosoftConnectorGrpcService(
                MicrosoftLimits.DEFAULTS.withMaxInFlight(1), GrpcTransport.from(Map.of()),
                MicrosoftSessions.newHttpClient(), InstantSource.system());
        String name = InProcessServerBuilder.generateName();
        Server connectorServer = InProcessServerBuilder.forName(name)
                .executor(Executors.newVirtualThreadPerTaskExecutor()).addService(connector).build().start();
        ManagedChannel connectorChannel = InProcessChannelBuilder.forName(name).build();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> busy = pool.submit(() -> getSite(connectorChannel, "tenant-a"));
            GraphClientBudgetTest.await(() -> held.get() == 1, "the first connection to use its only slot");

            assertThat(getSite(connectorChannel, "tenant-b")).isNotEmpty();
            release.countDown();
            busy.get(30, TimeUnit.SECONDS);
        } finally {
            connectorChannel.shutdownNow();
            connectorServer.shutdownNow();
            connector.close();
        }
    }

    /** Reads site {@code s1} through {@code ConnectorService.InvokeAction} as a saved connection of {@code tenant}. */
    private List<InvokeActionResponse> getSite(ManagedChannel connectorChannel, String tenant) {
        ConnectionContext connection = ConnectionContext.newBuilder().setConnectionId(tenant)
                .setSettings(Any.pack(ConnectorSettings.newBuilder().setTenantId(tenant).setClientId("c")
                        .setGraphBaseUrl(fake.baseUrl()).setAuthority(fake.baseUrl()).build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret("s").build())).build();
        List<InvokeActionResponse> frames = new ArrayList<>();
        ConnectorServiceGrpc.newBlockingStub(connectorChannel).invokeAction(InvokeActionRequest.newBuilder()
                .setConnection(connection).setCustomActionId("get_site")
                .setRequest(Any.pack(GetSiteRequest.newBuilder().setSiteId("s1").build())).build())
                .forEachRemaining(frames::add);
        return frames;
    }

    @Test
    @Timeout(120)
    void aPassFinishesWhenEveryRequestIsThrottledForAFewSeconds() throws Exception {
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(
                fake.baseUrl() + "/drives/drive-1/root/delta?token=t1",
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        // Everything is refused for three seconds, and for at least five answers.
        AtomicLong firstAtNanos = new AtomicLong();
        AtomicInteger refused = new AtomicInteger();
        fake.intercept(request -> {
            long now = System.nanoTime();
            firstAtNanos.compareAndSet(0, now);
            if (now - firstAtNanos.get() < TimeUnit.SECONDS.toNanos(3) || refused.get() < 5) {
                refused.incrementAndGet();
                return FakeGraphServer.error(429, "tooManyRequests", Map.of("Retry-After", "1"));
            }
            return null;
        });

        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();
        MicrosoftCrawler.Result result = new MicrosoftCrawler(config, new GraphFiles(client), sink).crawl();

        assertThat(refused.get()).isGreaterThanOrEqualTo(5);
        assertThat(sink.changes()).anyMatch(change -> change.getEntity().getEntityId().equals("file-1"));
        assertThat(result.cursor().getDriveDeltaLinksMap()).isNotEmpty();
        assertThat(client.idleSlots()).isEqualTo(MAX_IN_FLIGHT);
    }

    @Test
    void aPassLogsItsRequestBudgetOnce() throws Exception {
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(
                fake.baseUrl() + "/drives/drive-1/root/delta?token=t1",
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        List<String> lines = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(MessageFormat.format(record.getMessage(), record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger crawler = Logger.getLogger(MicrosoftCrawler.class.getName());
        Level before = crawler.getLevel();
        crawler.setLevel(Level.INFO);
        crawler.addHandler(capture);
        MicrosoftCrawler.Result result;
        try {
            result = new MicrosoftCrawler(config, new GraphFiles(client), new InMemoryMicrosoftChangeSink()).crawl();
        } finally {
            crawler.removeHandler(capture);
            crawler.setLevel(before);
        }

        assertThat(result.cursor().getDriveDeltaLinksMap()).isNotEmpty();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).startsWith("crawl pass ").endsWith(": " + fake.requests().size()
                + " requests, at most 1 in flight, 0 answered 429 or 503, 0 ms waited for the request budget");
    }
}
