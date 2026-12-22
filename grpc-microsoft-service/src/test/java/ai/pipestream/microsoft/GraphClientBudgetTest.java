package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A {@link GraphClient} and its siblings keep to one in-flight request budget. */
class GraphClientBudgetTest {

    private static final String GRAPH = "https://graph.test/v1.0";
    private static final String SHAREPOINT = "https://tenant.sharepoint.test/sites/Team/_api";

    /** Holds every answer until released and counts the requests it has at a time. */
    private static final class Holding implements GraphTransport {
        private final AtomicInteger arrived = new AtomicInteger();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private final CountDownLatch release = new CountDownLatch(1);
        private final List<String> urls = new CopyOnWriteArrayList<>();

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws InterruptedException {
            arrived.incrementAndGet();
            urls.add(request.uri().toString());
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("the held answer was never released");
                }
            } finally {
                // Counted out before the answer leaves, so a later request never overlaps it.
                inFlight.decrementAndGet();
            }
            return answer(request, 200, Map.of(), "{}", handler);
        }
    }

    private static <T> HttpResponse<T> answer(HttpRequest request, int status,
            Map<String, String> headers, String body, HttpResponse.BodyHandler<T> handler) {
        Map<String, List<String>> all = new java.util.LinkedHashMap<>();
        headers.forEach((name, value) -> all.put(name, List.of(value)));
        return Recordings.respond(request, status, HttpHeaders.of(all, (name, value) -> true),
                body.getBytes(StandardCharsets.UTF_8), handler);
    }

    private static GraphClient client(GraphTransport transport, int maxInFlight) {
        return new GraphClient(GRAPH, () -> "graph-token", AuthMode.AUTH_MODE_APPLICATION, transport,
                MicrosoftLimits.DEFAULTS.withMaxInFlight(maxInFlight).withReadRetries(0, Duration.ZERO));
    }

    /** Waits until {@code condition} holds; fails when it does not within 30 seconds. */
    static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(2);
        }
    }

    @Test
    @Timeout(120)
    void atMostMaxInFlightRequestsAreInFlightAcrossGraphAndASharePointSibling() throws Exception {
        int callers = 6;
        Holding transport = new Holding();
        GraphClient graph = client(transport, 2);
        GraphClient sharePoint = graph.sibling(SHAREPOINT, () -> "sharepoint-token");

        try (GraphClient.Usage usage = graph.measure();
                ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonNode>> answers = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                GraphClient caller = i % 2 == 0 ? graph : sharePoint;
                answers.add(pool.submit(() -> caller.get("/web")));
            }
            // Every caller is now at the transport or waiting for a slot.
            await(() -> transport.arrived.get() + graph.waitingForSlot() == callers, "all callers");
            assertThat(transport.arrived.get()).isEqualTo(2);
            assertThat(sharePoint.waitingForSlot()).isEqualTo(callers - 2);
            assertThat(sharePoint.idleSlots()).isZero();
            transport.release.countDown();
            for (Future<JsonNode> answer : answers) {
                assertThat(answer.get(30, TimeUnit.SECONDS).isObject()).isTrue();
            }

            assertThat(transport.peak.get()).isEqualTo(2);
            assertThat(transport.urls).hasSize(callers)
                    .filteredOn(url -> url.startsWith(SHAREPOINT)).hasSize(callers / 2);
            assertThat(usage.requests()).isEqualTo(callers);
            assertThat(usage.peakInFlight()).isEqualTo(2);
            assertThat(usage.throttled()).isZero();
        }
        assertThat(graph.idleSlots()).isEqualTo(2);
        assertThat(sharePoint.limits()).isEqualTo(graph.limits());
    }

    @Test
    @Timeout(120)
    void aFailedSendFreesItsSlot() throws Exception {
        AtomicInteger sends = new AtomicInteger();
        GraphTransport failing = new GraphTransport() {
            @Override
            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                    throws IOException {
                if (sends.incrementAndGet() == 1) {
                    throw new IOException("connection reset");
                }
                return answer(request, 500, Map.of(), "{\"error\":{\"code\":\"generalException\"}}",
                        handler);
            }
        };
        GraphClient bounded = client(failing, 1);

        // A send that throws, an error answer, and an error answer to a streamed download.
        assertThatThrownBy(() -> bounded.get("/me")).isInstanceOf(IOException.class)
                .hasMessage("connection reset");
        assertThat(bounded.idleSlots()).isEqualTo(1);
        assertThatThrownBy(() -> bounded.get("/me"))
                .isInstanceOfSatisfying(GraphClient.GraphApiException.class,
                        e -> assertThat(e.status()).isEqualTo(500));
        assertThatThrownBy(() -> bounded.openContent("/drives/d1/items/x1/content", ""))
                .isInstanceOf(GraphClient.GraphApiException.class);
        assertThat(sends.get()).isEqualTo(3);
        assertThat(bounded.idleSlots()).isEqualTo(1);
    }

    @Test
    @Timeout(120)
    void anInterruptedCallerFreesItsSlotAndAWaitingOneNeverTakesOne() throws Exception {
        Holding transport = new Holding();
        GraphClient bounded = client(transport, 1);
        AtomicReference<Throwable> sending = new AtomicReference<>();
        AtomicReference<Throwable> waiting = new AtomicReference<>();

        // One caller interrupted while its request is in flight, one while it waits for the slot.
        Thread sender = Thread.ofVirtual().start(() -> {
            try {
                bounded.get("/me");
            } catch (Throwable t) {
                sending.set(t);
            }
        });
        await(() -> transport.arrived.get() == 1, "the first request to be in flight");
        Thread waiter = Thread.ofVirtual().start(() -> {
            try {
                bounded.get("/me");
            } catch (Throwable t) {
                waiting.set(t);
            }
        });
        await(() -> bounded.waitingForSlot() == 1, "the second caller to wait for the slot");
        waiter.interrupt();
        assertThat(waiter.join(Duration.ofSeconds(30))).isTrue();
        sender.interrupt();
        assertThat(sender.join(Duration.ofSeconds(30))).isTrue();

        assertThat(waiting.get()).isInstanceOf(InterruptedException.class);
        assertThat(sending.get()).isInstanceOf(InterruptedException.class);
        assertThat(transport.arrived.get()).isEqualTo(1);
        assertThat(bounded.idleSlots()).isEqualTo(1);
        assertThat(bounded.waitingForSlot()).isZero();
        transport.release.countDown();
        assertThat(bounded.get("/me").isObject()).isTrue();
    }

    @Test
    void aCallerInterruptedBeforeItsCallSendsNothing() {
        Holding transport = new Holding();
        GraphClient bounded = client(transport, 1);

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> bounded.get("/me")).isInstanceOf(InterruptedException.class);
        } finally {
            Thread.interrupted();
        }

        assertThat(transport.arrived.get()).isZero();
        assertThat(bounded.idleSlots()).isEqualTo(1);
    }

    @Test
    @Timeout(120)
    void aStreamedBodyThatStaysOpenHoldsNoSlot() throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        // The headers and the first bytes leave at once; the rest of the body waits.
        server.createContext("/drives/d1/items/x1/content", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("first".getBytes(StandardCharsets.UTF_8));
                out.flush();
                finish.await(30, TimeUnit.SECONDS);
                out.write(" last".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.createContext("/me", exchange -> {
            byte[] body = "{\"id\":\"user-1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            GraphClient bounded = new GraphClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    () -> "token", AuthMode.AUTH_MODE_APPLICATION,
                    MicrosoftLimits.DEFAULTS.withMaxInFlight(1));

            try (GraphClient.Content content = bounded.openContent("/drives/d1/items/x1/content", "")) {
                assertThat(content.body().read()).isEqualTo('f');
                // The body is still being sent; with its slot held the next call would wait for ever.
                assertThat(bounded.idleSlots()).isEqualTo(1);
                assertThat(bounded.get("/me").path("id").asText()).isEqualTo("user-1");
                finish.countDown();
                assertThat(new String(content.body().readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("irst last");
            }
            assertThat(bounded.idleSlots()).isEqualTo(1);
        } finally {
            finish.countDown();
            server.stop(0);
        }
    }

    @Test
    void redirectHopsUploadChunksAndThrottledRetriesAllGoThroughTheBudget() throws Exception {
        List<String> authorizations = new ArrayList<>();
        AtomicInteger sends = new AtomicInteger();
        GraphTransport scripted = new GraphTransport() {
            @Override
            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                authorizations.add(request.headers().firstValue("authorization").orElse(""));
                return switch (sends.incrementAndGet()) {
                    case 1 -> answer(request, 302, Map.of("Location", "https://blobs.test/preauth"),
                            "moved", handler);
                    case 2 -> answer(request, 200, Map.of(), "the file", handler);
                    case 3 -> answer(request, 429, Map.of("Retry-After", "0"), "slow down", handler);
                    default -> answer(request, 202, Map.of(), "", handler);
                };
            }
        };
        GraphClient bounded = new GraphClient(GRAPH, () -> "graph-token",
                AuthMode.AUTH_MODE_APPLICATION, scripted, MicrosoftLimits.DEFAULTS.withMaxInFlight(1),
                new FakeGraphClock(java.time.Instant.EPOCH, 0));

        try (GraphClient.Usage usage = bounded.measure()) {
            assertThat(bounded.getBytes("/drives/d1/items/x1/content")).asString().isEqualTo("the file");
            bounded.putRangeUnauthenticated("https://uploads.test/session", new byte[] {1, 2, 3},
                    null, "bytes 0-2/3");

            assertThat(authorizations).containsExactly("Bearer graph-token", "", "", "");
            assertThat(usage.requests()).isEqualTo(4);
            assertThat(usage.throttled()).isEqualTo(1);
            assertThat(usage.peakInFlight()).isEqualTo(1);
        }
        assertThat(bounded.idleSlots()).isEqualTo(1);
    }

    @Test
    void aClosedMeasurementStopsCounting() throws Exception {
        GraphTransport ok = new GraphTransport() {
            @Override
            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                return answer(request, 200, Map.of(), "{}", handler);
            }
        };
        GraphClient graph = client(ok, 2);
        GraphClient.Usage usage = graph.measure();
        graph.get("/me");
        graph.sibling(SHAREPOINT, () -> "sharepoint-token").get("/web");
        usage.close();
        graph.get("/me");

        assertThat(usage.requests()).isEqualTo(2);
        assertThat(usage.peakInFlight()).isEqualTo(1);
    }
}
