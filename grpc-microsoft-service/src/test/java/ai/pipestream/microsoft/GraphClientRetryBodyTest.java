package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A response that {@link GraphClient} drops for a retry or a redirect has its body closed. */
class GraphClientRetryBodyTest {

    private static final String BASE = "https://graph.test/v1.0";
    private static final String CONTENT = "/drives/d1/items/x1/content";

    /** Answers from a script and keeps every stream body it handed out. */
    private static final class Scripted implements GraphTransport {
        private final Deque<Answer> script = new ArrayDeque<>();
        private final List<HttpRequest> requests = new ArrayList<>();
        private final List<InputStream> bodies = new ArrayList<>();
        /** Runs on the caller's thread while a request is in flight. */
        private Runnable whileSending = () -> { };

        private record Answer(int status, Map<String, String> headers, String body) {
        }

        Scripted then(int status, Map<String, String> headers, String body) {
            script.add(new Answer(status, headers, body));
            return this;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            Answer answer = script.remove();
            requests.add(request);
            whileSending.run();
            Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
            answer.headers().forEach((name, value) -> headers.put(name, List.of(value)));
            HttpResponse<T> response = Recordings.respond(request, answer.status(),
                    HttpHeaders.of(headers, (name, value) -> true),
                    answer.body().getBytes(StandardCharsets.UTF_8), handler);
            if (response.body() instanceof InputStream stream) {
                bodies.add(stream);
            }
            return response;
        }
    }

    private static GraphClient client(Scripted transport) {
        return new GraphClient(BASE, () -> "token", AuthMode.AUTH_MODE_APPLICATION, transport);
    }

    /**
     * Whether {@code body} was closed or read to its end. A body the script handed
     * out is never empty, so an open one that nobody read still has a byte.
     */
    private static boolean released(InputStream body) {
        try {
            return body.read() < 0;
        } catch (IOException e) {
            return true;
        }
    }

    @Test
    void aThrottledDownloadBodyIsClosedBeforeTheRetry() throws Exception {
        for (int status : new int[] {429, 503}) {
            Scripted transport = new Scripted()
                    .then(status, Map.of("Retry-After", "0"), "slow down")
                    .then(200, Map.of("content-type", "text/plain"), "the file");

            try (GraphClient.Content content = client(transport).openContent(CONTENT, "")) {
                assertThat(content.status()).isEqualTo(200);
                assertThat(new String(content.body().readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("the file");
            }

            assertThat(transport.requests).extracting(request -> request.uri().toString())
                    .as("status %d", status).containsExactly(BASE + CONTENT, BASE + CONTENT);
            assertThat(transport.bodies).hasSize(2);
            assertThat(released(transport.bodies.get(0))).as("the %d body is closed", status).isTrue();
        }
    }

    @Test
    void everyThrottledBodyIsClosedWhenTheRetriesRunOut() {
        Scripted transport = new Scripted();
        for (int i = 0; i < 4; i++) {
            transport.then(429, Map.of("Retry-After", "1"), "{\"error\":{\"code\":\"tooManyRequests\"}}");
        }
        // Three seconds of waiting are three retries a second apart.
        GraphClient client = new GraphClient(BASE, () -> "token", AuthMode.AUTH_MODE_APPLICATION,
                transport, MicrosoftLimits.DEFAULTS.withMaxThrottleWait(Duration.ofSeconds(3)),
                new FakeGraphClock(Instant.EPOCH, 0));

        assertThatThrownBy(() -> client.openContent(CONTENT, ""))
                .isInstanceOfSatisfying(GraphClient.GraphApiException.class,
                        e -> assertThat(e.status()).isEqualTo(429));

        assertThat(transport.requests).hasSize(4);
        assertThat(transport.bodies).hasSize(4).allMatch(GraphClientRetryBodyTest::released);
    }

    @Test
    void aRedirectAndAThrottledRedirectTargetAreClosedBeforeTheNextRequest() throws Exception {
        Scripted transport = new Scripted()
                .then(302, Map.of("Location", "https://blobs.test/preauth"), "moved")
                .then(429, Map.of("Retry-After", "0"), "slow down")
                .then(200, Map.of(), "the file");

        try (GraphClient.Content content = client(transport).openContent(CONTENT, "bytes=0-7")) {
            assertThat(new String(content.body().readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("the file");
        }

        assertThat(transport.requests).extracting(request -> request.uri().toString())
                .containsExactly(BASE + CONTENT, "https://blobs.test/preauth", "https://blobs.test/preauth");
        assertThat(transport.bodies).hasSize(3);
        assertThat(released(transport.bodies.get(0))).as("the redirect body is closed").isTrue();
        assertThat(released(transport.bodies.get(1))).as("the throttled body is closed").isTrue();
    }

    @Test
    void anInterruptedBackOffStillThrowsAndLeavesNoOpenBody() {
        Scripted transport = new Scripted().then(429, Map.of("Retry-After", "30"), "slow down");
        transport.whileSending = () -> Thread.currentThread().interrupt();

        try {
            assertThatThrownBy(() -> client(transport).openContent(CONTENT, ""))
                    .isInstanceOf(InterruptedException.class);
        } finally {
            Thread.interrupted();
        }

        assertThat(transport.requests).hasSize(1);
        assertThat(transport.bodies).hasSize(1).allMatch(GraphClientRetryBodyTest::released);
    }

    @Test
    void aThrottledJsonCallIsStillRetried() throws Exception {
        Scripted transport = new Scripted()
                .then(429, Map.of("Retry-After", "0"), "{\"error\":{\"code\":\"tooManyRequests\"}}")
                .then(200, Map.of(), "{\"id\":\"x1\"}");

        assertThat(client(transport).get("/drives/d1/items/x1").path("id").asString()).isEqualTo("x1");
        assertThat(transport.requests).hasSize(2);
        assertThat(transport.bodies).isEmpty();
    }
}
