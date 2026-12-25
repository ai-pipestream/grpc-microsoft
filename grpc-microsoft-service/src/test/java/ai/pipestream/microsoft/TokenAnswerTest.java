package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

/** What a token endpoint and a token may hold in place of the JSON they should. */
class TokenAnswerTest {

    private final HttpServer authority;
    private final GraphAuth auth;
    private volatile String answer = "";

    TokenAnswerTest() throws IOException {
        authority = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authority.createContext("/", exchange -> {
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        authority.start();
        auth = new GraphAuth(new GraphAuth.Config(
                "http://127.0.0.1:" + authority.getAddress().getPort(), "tenant", "client", "secret"));
    }

    @AfterEach
    void stop() {
        auth.close();
        authority.stop(0);
    }

    @Test
    void anAnswerThatIsNotJsonFailsTheRequestWithWhatItSaid() {
        answer = "<html>Service unavailable</html>";

        assertThatThrownBy(auth::clientCredentials).isInstanceOf(IOException.class)
                .hasMessageContaining("returned HTTP 503 and body was not JSON: <html>Service unavailable</html>")
                .hasCauseInstanceOf(JacksonException.class);
    }

    @Test
    void anErrorThatIsAnObjectFailsTheRequestWithWhatItSaid() {
        answer = "{\"error\":{\"code\":\"ServiceUnavailable\",\"message\":\"busy\"}}";
        String said = "Token request failed: {\"code\":\"ServiceUnavailable\",\"message\":\"busy\"} - ";

        assertThatThrownBy(auth::clientCredentials).isInstanceOf(IOException.class).hasMessage(said);
        assertThatThrownBy(() -> auth.tokens("https://graph.test/.default").get())
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith(said)
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void aTokenWhoseClaimsAreNotJsonHasNoKnownMode() {
        for (String claims : List.of("not json", "{\"idtyp\":\"app\"", "[]", "")) {
            assertThat(GraphTokens.authMode(token(claims))).as(claims)
                    .isEqualTo(AuthMode.AUTH_MODE_UNSPECIFIED);
        }
        assertThat(GraphTokens.authMode(token("{\"idtyp\":\"app\"}"))).isEqualTo(AuthMode.AUTH_MODE_APPLICATION);
    }

    private static String token(String claims) {
        return "header." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }
}
