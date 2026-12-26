package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import tools.jackson.databind.JsonNode;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A 429 or 503 answer pauses a {@link GraphClient} and its siblings, and is retried by elapsed time. */
class GraphClientThrottleTest {

    private static final String GRAPH = "https://graph.test/v1.0";
    private static final String SHAREPOINT = "https://tenant.sharepoint.test/sites/Team/_api";
    private static final Instant START = Instant.parse("2026-11-30T10:00:00Z");

    /** One scripted answer. */
    private record Answer(int status, Map<String, String> headers, String body) {
        static Answer ok() {
            return new Answer(200, Map.of(), "{\"id\":\"x1\"}");
        }

        static Answer throttled(int status, String retryAfter) {
            return new Answer(status, retryAfter == null ? Map.of() : Map.of("Retry-After", retryAfter),
                    "{\"error\":{\"code\":\"tooManyRequests\",\"message\":\"slow down\"}}");
        }
    }

    /** Answers from a script, then 200, and notes when each request was sent by the fake clock. */
    private static final class Scripted implements GraphTransport {
        private final FakeGraphClock clock;
        private final List<Answer> script = new ArrayList<>();
        private final List<Duration> sentAt = new ArrayList<>();
        private Answer afterwards = Answer.ok();

        Scripted(FakeGraphClock clock) {
            this.clock = clock;
        }

        Scripted then(Answer answer) {
            script.add(answer);
            return this;
        }

        Scripted afterwards(Answer answer) {
            afterwards = answer;
            return this;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            Answer answer = sentAt.size() < script.size() ? script.get(sentAt.size()) : afterwards;
            sentAt.add(clock.elapsed());
            return respond(request, answer, handler);
        }
    }

    private static <T> HttpResponse<T> respond(HttpRequest request, Answer answer,
            HttpResponse.BodyHandler<T> handler) {
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        answer.headers().forEach((name, value) -> headers.put(name, List.of(value)));
        return Recordings.respond(request, answer.status(), HttpHeaders.of(headers, (name, value) -> true),
                answer.body().getBytes(StandardCharsets.UTF_8), handler);
    }

    private static GraphClient client(GraphTransport transport, FakeGraphClock clock, Duration maxThrottleWait) {
        return new GraphClient(GRAPH, () -> "graph-token", AuthMode.AUTH_MODE_APPLICATION, transport,
                MicrosoftLimits.DEFAULTS.withMaxThrottleWait(maxThrottleWait), clock);
    }

    private static Duration seconds(long seconds) {
        return Duration.ofSeconds(seconds);
    }

    @Test
    @Timeout(120)
    void oneThrottledAnswerDelaysTheOtherCallersOfTheClientAndOfItsSibling() throws Exception {
        AtomicBoolean throttled = new AtomicBoolean();
        AtomicReference<Long> throttledAtNanos = new AtomicReference<>();
        Map<String, Long> arrivedAtNanos = new ConcurrentHashMap<>();
        GraphTransport transport = new GraphTransport() {
            @Override
            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                String url = request.uri().toString();
                if (url.endsWith("/busy") && throttled.compareAndSet(false, true)) {
                    throttledAtNanos.set(System.nanoTime());
                    return respond(request, Answer.throttled(429, "1"), handler);
                }
                arrivedAtNanos.put(url, System.nanoTime());
                return respond(request, Answer.ok(), handler);
            }
        };
        GraphClient graph = new GraphClient(GRAPH, () -> "graph-token", AuthMode.AUTH_MODE_APPLICATION,
                transport, MicrosoftLimits.DEFAULTS);
        GraphClient sharePoint = graph.sibling(SHAREPOINT, () -> "sharepoint-token");

        try (GraphClient.Usage usage = graph.measure();
                ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<JsonNode> first = pool.submit(() -> graph.get("/busy"));
            GraphClientBudgetTest.await(() -> usage.throttled() == 1, "the client to see the 429");
            Future<JsonNode> other = pool.submit(() -> graph.get("/other"));
            Future<JsonNode> sibling = pool.submit(() -> sharePoint.get("/web"));

            other.get(30, TimeUnit.SECONDS);
            sibling.get(30, TimeUnit.SECONDS);
            assertThat(first.get(30, TimeUnit.SECONDS).path("id").asString()).isEqualTo("x1");
            assertThat(usage.requests()).isEqualTo(4);
            assertThat(usage.waited()).isGreaterThanOrEqualTo(seconds(1));
        }

        // Neither of the other callers was throttled itself, and both waited out the pause.
        for (String url : List.of(GRAPH + "/busy", GRAPH + "/other", SHAREPOINT + "/web")) {
            assertThat(Duration.ofNanos(arrivedAtNanos.get(url) - throttledAtNanos.get()))
                    .as(url).isGreaterThanOrEqualTo(seconds(1));
        }
    }

    @Test
    void aRetryAfterOf120SecondsIsWaitedInFull() throws Exception {
        for (int status : new int[] {429, 503}) {
            // A clock about to pass the largest long, as System.nanoTime() may be.
            FakeGraphClock clock = new FakeGraphClock(START, Long.MAX_VALUE - seconds(30).toNanos());
            Scripted transport = new Scripted(clock).then(Answer.throttled(status, "120"));
            GraphClient graph = client(transport, clock, seconds(300));

            try (GraphClient.Usage usage = graph.measure()) {
                assertThat(graph.get("/drives/d1/items/x1").path("id").asString()).isEqualTo("x1");

                assertThat(transport.sentAt).as("status %d", status)
                        .containsExactly(Duration.ZERO, seconds(120));
                assertThat(clock.slept()).isEqualTo(seconds(120));
                assertThat(usage.throttled()).isEqualTo(1);
                assertThat(usage.waited()).isEqualTo(seconds(120));
            }
        }
    }

    @Test
    void aRequestSentAfterAPauseCarriesTheTokenOfThatTime() throws Exception {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        List<String> authorizations = new ArrayList<>();
        Scripted answers = new Scripted(clock).then(Answer.throttled(429, "120"))
                .then(new Answer(302, Map.of("Location", "https://blobs.test/preauth"), "moved"))
                .then(Answer.throttled(503, "120"));
        GraphTransport transport = new GraphTransport() {
            @Override
            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                authorizations.add(request.headers().firstValue("authorization").orElse(""));
                assertThat(request.headers().allValues("authorization")).hasSizeLessThan(2);
                return answers.send(request, handler);
            }
        };
        // The token changes while the first answer's pause lasts.
        GraphClient graph = new GraphClient(GRAPH,
                () -> clock.elapsed().compareTo(seconds(100)) < 0 ? "first-token" : "second-token",
                AuthMode.AUTH_MODE_APPLICATION, transport, MicrosoftLimits.DEFAULTS, clock);

        try (GraphClient.Content content = graph.openContent("/drives/d1/items/x1/content", "")) {
            assertThat(content.status()).isEqualTo(200);
        }

        // The download URL is asked without a token, before and after its own pause.
        assertThat(authorizations).containsExactly("Bearer first-token", "Bearer second-token", "", "");
        assertThat(answers.sentAt).containsExactly(Duration.ZERO, seconds(120), seconds(120), seconds(240));
    }

    @Test
    void aRetryAfterInHttpDateFormIsWaitedInFull() throws Exception {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(START.plusSeconds(90).atOffset(ZoneOffset.UTC));
        Scripted transport = new Scripted(clock).then(Answer.throttled(429, date));

        assertThat(date).isEqualTo("Mon, 30 Nov 2026 10:01:30 GMT");
        assertThat(client(transport, clock, seconds(300)).get("/drives/d1/items/x1").path("id").asString())
                .isEqualTo("x1");

        assertThat(transport.sentAt).containsExactly(Duration.ZERO, seconds(90));
    }

    @Test
    void aRetryAfterAboveTheMaximumIsWaitedUpToTheMaximumAndThenTheAnswerComesBack() {
        for (int status : new int[] {429, 503}) {
            FakeGraphClock clock = new FakeGraphClock(START, 0);
            Scripted transport = new Scripted(clock).afterwards(Answer.throttled(status, "120"));
            GraphClient graph = client(transport, clock, seconds(60));

            assertThatThrownBy(() -> graph.get("/drives/d1/items/x1"))
                    .isInstanceOfSatisfying(GraphClient.GraphApiException.class, e -> {
                        assertThat(e.status()).isEqualTo(status);
                        assertThat(e.code()).isEqualTo("tooManyRequests");
                        assertThat(e.retryAfterSeconds()).isEqualTo(120);
                    });

            assertThat(transport.sentAt).as("status %d", status).containsExactly(Duration.ZERO, seconds(60));
            assertThat(clock.slept()).isEqualTo(seconds(60));
            assertThat(graph.idleSlots()).isEqualTo(MicrosoftLimits.DEFAULT_MAX_IN_FLIGHT);
        }
    }

    @Test
    void throttlingThatOutlastsTheMaximumEndsWithTheLastThrottledAnswer() {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        Scripted transport = new Scripted(clock).afterwards(Answer.throttled(429, "7"));
        GraphClient graph = client(transport, clock, seconds(30));

        assertThatThrownBy(() -> graph.get("/drives/d1/items/x1"))
                .isInstanceOfSatisfying(GraphClient.GraphApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(429);
                    assertThat(e.retryAfterSeconds()).isEqualTo(7);
                });

        // Sent every 7 seconds while there is time left, and once more when the 30 seconds are up.
        assertThat(transport.sentAt).containsExactly(Duration.ZERO, seconds(7), seconds(14), seconds(21),
                seconds(28), seconds(30));
    }

    @Test
    void anAnswerThatNamesNoTimeAheadIsWaitedTwoSecondsAndThenTwiceAsLongEachTime() throws Exception {
        String past = DateTimeFormatter.RFC_1123_DATE_TIME.format(START.minusSeconds(5).atOffset(ZoneOffset.UTC));
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        Scripted transport = new Scripted(clock)
                .then(Answer.throttled(429, null))
                .then(Answer.throttled(503, "0"))
                .then(Answer.throttled(429, past))
                .then(Answer.throttled(429, "soon"));

        assertThat(client(transport, clock, seconds(300)).get("/drives/d1/items/x1").path("id").asString())
                .isEqualTo("x1");

        assertThat(clock.sleeps()).containsExactly(seconds(2), seconds(4), seconds(8), seconds(16));
        assertThat(transport.sentAt).hasSize(5);
    }

    @Test
    void theGrowingWaitEndsWhenTheMaximumIsReached() {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        Scripted transport = new Scripted(clock).afterwards(Answer.throttled(503, null));
        GraphClient graph = client(transport, clock, seconds(10));

        assertThatThrownBy(() -> graph.get("/drives/d1/items/x1"))
                .isInstanceOfSatisfying(GraphClient.GraphApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(503);
                    assertThat(e.retryAfterSeconds()).isEqualTo(-1);
                });

        assertThat(clock.sleeps()).containsExactly(seconds(2), seconds(4), seconds(4));
        assertThat(transport.sentAt).hasSize(4);
    }

    @Test
    void aNamedWaitStartsTheGrowingWaitAgain() throws Exception {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        Scripted transport = new Scripted(clock)
                .then(Answer.throttled(429, null))
                .then(Answer.throttled(429, null))
                .then(Answer.throttled(429, "30"))
                .then(Answer.throttled(429, null));

        client(transport, clock, seconds(300)).get("/drives/d1/items/x1");

        assertThat(clock.sleeps()).containsExactly(seconds(2), seconds(4), seconds(30), seconds(2));
    }

    @Test
    void aMaximumOfZeroReturnsTheFirstThrottledAnswerAndPausesNoOne() throws Exception {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        Scripted transport = new Scripted(clock).then(Answer.throttled(429, "120"));
        GraphClient graph = client(transport, clock, Duration.ZERO);

        assertThatThrownBy(() -> graph.get("/drives/d1/items/x1"))
                .isInstanceOfSatisfying(GraphClient.GraphApiException.class,
                        e -> assertThat(e.status()).isEqualTo(429));
        assertThat(graph.get("/drives/d1/items/x1").path("id").asString()).isEqualTo("x1");

        assertThat(clock.sleeps()).isEmpty();
        assertThat(transport.sentAt).hasSize(2);
    }

    @Test
    void aPauseIsNeverLongerThanTheMaximum() throws Exception {
        FakeGraphClock clock = new FakeGraphClock(START, 0);
        Scripted transport = new Scripted(clock).then(Answer.throttled(429, "600"));
        GraphClient graph = client(transport, clock, seconds(100));
        GraphClient sharePoint = graph.sibling(SHAREPOINT, () -> "sharepoint-token");

        // The pause is as long as the maximum, not as the 600 seconds asked for, so a
        // request that comes after it is sent at once.
        assertThat(graph.get("/drives/d1/items/x1").path("id").asString()).isEqualTo("x1");
        assertThat(transport.sentAt).containsExactly(Duration.ZERO, seconds(100));
        sharePoint.get("/web");

        assertThat(clock.sleeps()).containsExactly(seconds(100));
        assertThat(transport.sentAt).hasSize(3);
    }

    @Test
    @Timeout(120)
    void anInterruptedWaitThrowsAndFreesItsSlot() throws Exception {
        List<String> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        GraphTransport transport = new GraphTransport() {
            @Override
            public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                sent.add(request.uri().toString());
                return respond(request, Answer.throttled(429, "30"), handler);
            }
        };
        GraphClient graph = new GraphClient(GRAPH, () -> "graph-token", AuthMode.AUTH_MODE_APPLICATION,
                transport, MicrosoftLimits.DEFAULTS.withMaxInFlight(1));
        AtomicReference<Throwable> thrown = new AtomicReference<>();

        Thread caller = Thread.ofPlatform().start(() -> {
            try {
                graph.get("/drives/d1/items/x1");
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        // The caller holds the slot again and sleeps until the pause is over.
        GraphClientBudgetTest.await(() -> sent.size() == 1 && graph.idleSlots() == 0
                && caller.getState() == Thread.State.TIMED_WAITING, "the caller to wait for the pause");
        caller.interrupt();
        assertThat(caller.join(Duration.ofSeconds(30))).isTrue();

        assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
        assertThat(sent).hasSize(1);
        assertThat(graph.idleSlots()).isEqualTo(1);
    }

    @Test
    void retryAfterIsReadAsSecondsOrAsAnHttpDate() {
        assertThat(GraphClient.retryAfter("", START)).isEqualTo(-1);
        assertThat(GraphClient.retryAfter(" 120 ", START)).isEqualTo(120);
        assertThat(GraphClient.retryAfter("0", START)).isZero();
        assertThat(GraphClient.retryAfter("-5", START)).isZero();
        assertThat(GraphClient.retryAfter("Mon, 30 Nov 2026 10:02:00 GMT", START)).isEqualTo(120);
        assertThat(GraphClient.retryAfter("Mon, 30 Nov 2026 10:00:00 GMT", START)).isZero();
        assertThat(GraphClient.retryAfter("Mon, 30 Nov 2026 09:00:00 GMT", START)).isZero();
        assertThat(GraphClient.retryAfter("Mon, 30 Nov 2026 10:00:01 GMT", START.plusMillis(1))).isEqualTo(1);
        assertThat(GraphClient.retryAfter("in a while", START)).isEqualTo(-1);
    }
}
