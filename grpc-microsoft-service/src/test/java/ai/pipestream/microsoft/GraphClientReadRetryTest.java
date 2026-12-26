package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A read that fails for a passing reason is sent again after a growing wait; a write is not. */
class GraphClientReadRetryTest {

    private static final String BASE = "https://graph.test/v1.0";
    private static final Duration BACKOFF = Duration.ofMillis(100);

    private final FakeGraphClock clock = new FakeGraphClock(Instant.EPOCH, 0);
    private final Deque<Object> script = new ArrayDeque<>();
    private int sent;

    /** An answer of the script; {@code retryAfter} is null for none. */
    private record Answer(int status, String retryAfter, String body) {
    }

    private final GraphClient client = new GraphClient(BASE, () -> "token", AuthMode.AUTH_MODE_APPLICATION,
            new GraphTransport() {
                @Override
                public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                        throws IOException {
                    sent++;
                    Object next = script.isEmpty() ? new Answer(200, null, "{\"id\":\"x1\"}") : script.remove();
                    if (next instanceof IOException failure) {
                        throw failure;
                    }
                    Answer answer = (Answer) next;
                    return Recordings.respond(request, answer.status(), HttpHeaders.of(answer.retryAfter() == null
                            ? Map.of() : Map.of("Retry-After", List.of(answer.retryAfter())), (name, value) -> true),
                            answer.body().getBytes(StandardCharsets.UTF_8), handler);
                }
            }, MicrosoftLimits.DEFAULTS.withReadRetries(3, BACKOFF), clock);

    private static Answer failed(int status) {
        return new Answer(status, null, "{\"error\":{\"code\":\"generalException\",\"message\":\"try again\"}}");
    }

    @Test
    void aReadIsSentAgainAfterWaitsThatDouble() throws Exception {
        script.addAll(List.of(failed(500), new IOException("connection reset"), failed(504)));

        assertThat(client.get("/me").path("id").asString()).isEqualTo("x1");

        assertThat(sent).isEqualTo(4);
        assertThat(clock.sleeps()).hasSize(3);
        for (int i = 0; i < 3; i++) {
            Duration least = BACKOFF.multipliedBy(1L << i);
            assertThat(clock.sleeps().get(i)).isBetween(least, least.multipliedBy(3).dividedBy(2));
        }
    }

    @Test
    void theLastFailureIsReturnedWhenTheRetriesAreUsed() {
        script.addAll(List.of(failed(502), failed(502), failed(502), failed(502), failed(502)));
        assertThatThrownBy(() -> client.get("/me")).isInstanceOfSatisfying(GraphClient.GraphApiException.class,
                e -> assertThat(e.status()).isEqualTo(502));
        assertThat(sent).isEqualTo(4);

        script.clear();
        sent = 0;
        for (int i = 0; i < 4; i++) {
            script.add(new IOException("connection reset " + i));
        }
        assertThatThrownBy(() -> client.get("/me")).isInstanceOf(IOException.class).hasMessage("connection reset 3");
        assertThat(sent).isEqualTo(4);
    }

    @Test
    void anAnswerThatIsNotJsonIsAnIoFailureOfTheCall() {
        for (String body : List.of("<html>Bad gateway</html>", "{\"id\":\"x1\"", "{\"id\":\"x1\"}{")) {
            sent = 0;
            script.add(new Answer(200, null, body));

            assertThatThrownBy(() -> client.get("/me")).as(body).isInstanceOf(IOException.class)
                    .hasMessageStartingWith("the answer is not JSON: ")
                    .hasCauseInstanceOf(JacksonException.class);

            assertThat(sent).as(body).isEqualTo(1);
        }
    }

    @Test
    void aLongerRetryAfterIsWaitedFor() throws Exception {
        script.add(new Answer(504, "7", ""));

        client.get("/me");

        assertThat(clock.sleeps()).containsExactly(Duration.ofSeconds(7));
    }

    @Test
    void aWriteIsNotSentAgainAndAReadSentAsAPostIs() throws Exception {
        JsonNode body = Recordings.JSON.createObjectNode();
        GraphClient.Call post = new GraphClient.Call("POST", "/me/thing", Map.of(), body);
        script.add(failed(502));
        assertThatThrownBy(() -> client.execute(post)).isInstanceOf(GraphClient.GraphApiException.class);
        script.add(new IOException("connection reset"));
        assertThatThrownBy(() -> client.execute(post)).isInstanceOf(IOException.class).hasMessage("connection reset");
        assertThat(sent).isEqualTo(2);
        assertThat(clock.sleeps()).isEmpty();

        script.add(failed(502));
        client.read(post);

        assertThat(sent).isEqualTo(4);
        assertThat(clock.sleeps()).hasSize(1);
    }

    @Test
    void otherAnswersAreNotRetried() {
        for (int status : new int[] {400, 401, 403, 404, 409, 410, 501}) {
            sent = 0;
            script.add(failed(status));
            assertThatThrownBy(() -> client.get("/me")).isInstanceOf(GraphClient.GraphApiException.class);
            assertThat(sent).as("status %s", status).isEqualTo(1);
        }
    }

    @Test
    void theAnswerWithWhichSharePointRefusesAChangeTokenIsNotRetried() throws Exception {
        Path recorded = Recordings.exchanges(Recordings.dir().resolve("list-site-changes-bad-token")).get(1);
        JsonNode response = Recordings.JSON.readTree(recorded.toFile()).path("response");
        assertThat(response.path("status").asInt()).isEqualTo(500);
        script.add(new Answer(500, null, response.path("body").path("json").toString()));

        assertThatThrownBy(() -> client.read(new GraphClient.Call("POST", "/getchanges", Map.of(),
                Recordings.JSON.createObjectNode()))).isInstanceOf(GraphClient.GraphApiException.class);

        assertThat(sent).isEqualTo(1);
        assertThat(clock.sleeps()).isEmpty();
    }

    @Test
    void aFailedDownloadIsClosedAndAskedForAgain() throws Exception {
        script.add(failed(500));

        assertThat(client.getBytes("/drives/d1/items/x1/content")).asString().contains("x1");

        assertThat(sent).isEqualTo(2);
        assertThat(client.idleSlots()).isEqualTo(client.limits().maxInFlight());
    }
}
