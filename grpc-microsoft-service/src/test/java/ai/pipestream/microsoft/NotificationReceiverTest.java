package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeNotification;
import ai.pipestream.server.GrpcTransport;
import ai.pipestream.server.TestAuthority;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The receiver's protocol duties: handshake echo, clientState check, 202. */
class NotificationReceiverTest {

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void echoesTheDecodedValidationToken() throws Exception {
        try (NotificationReceiver receiver = NotificationReceiver.start(0, "state",
                new NotificationBus(), Clock.systemUTC(), Optional.empty())) {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + receiver.port() + NotificationReceiver.NOTIFICATIONS_PATH
                            + "?validationToken=Validation%3A%20Testing%20client%20application"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(answer.statusCode()).isEqualTo(200);
            assertThat(answer.body()).isEqualTo("Validation: Testing client application");
            assertThat(answer.headers().firstValue("content-type")).hasValueSatisfying(
                    type -> assertThat(type).startsWith("text/plain"));
        }
    }

    @Test
    void publishesOnlyItemsWithTheRightClientState() throws Exception {
        NotificationBus bus = new NotificationBus();
        try (NotificationReceiver receiver = NotificationReceiver.start(0, "state", bus,
                Clock.systemUTC(), Optional.empty()); NotificationBus.Listener listener = bus.listen()) {
            String body = "{\"value\":[{\"subscriptionId\":\"a\",\"clientState\":\"state\","
                    + "\"changeType\":\"updated\",\"resource\":\"drives/x/root\"},"
                    + "{\"subscriptionId\":\"b\",\"clientState\":\"wrong\",\"changeType\":\"updated\"}]}";
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + receiver.port() + NotificationReceiver.NOTIFICATIONS_PATH))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(answer.statusCode()).isEqualTo(202);
            ChangeNotification first = listener.queue().poll(5, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            assertThat(first.getSubscriptionId()).isEqualTo("a");
            assertThat(listener.queue().poll(200, TimeUnit.MILLISECONDS)).isNull();
        }
    }

    @Test
    void answers400ToABodyThatIsNotJsonAndServesTheNextOne() throws Exception {
        try (NotificationReceiver receiver = NotificationReceiver.start(0, "state", new NotificationBus(),
                Clock.systemUTC(), Optional.empty())) {
            URI address = URI.create("http://127.0.0.1:" + receiver.port() + NotificationReceiver.NOTIFICATIONS_PATH);
            for (Map.Entry<String, Integer> sent : List.of(Map.entry("{\"value\":[", 400),
                    Map.entry("not json", 400), Map.entry("{\"value\":[]}", 202))) {
                HttpResponse<String> answer = http.send(HttpRequest.newBuilder(address)
                        .POST(HttpRequest.BodyPublishers.ofString(sent.getKey())).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(answer.statusCode()).as(sent.getKey()).isEqualTo(sent.getValue());
            }
        }
    }

    @Test
    void underTlsItServesHttpsWithTheProcesssCertificate(@TempDir Path directory) throws Exception {
        TestAuthority authority = TestAuthority.in(directory);
        TestAuthority.Identity identity = authority.issue("receiver");
        GrpcTransport transport = GrpcTransport.from(Map.of(
                GrpcTransport.ENV_TLS_CERT_FILE, identity.certificate().toString(),
                GrpcTransport.ENV_TLS_KEY_FILE, identity.key().toString()));
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        try (InputStream pem = Files.newInputStream(authority.certificate())) {
            trusted.setCertificateEntry("authority", CertificateFactory.getInstance("X.509").generateCertificate(pem));
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        try (NotificationReceiver receiver = NotificationReceiver.start(0, "state", new NotificationBus(),
                Clock.systemUTC(), transport.httpsContext());
                HttpClient https = HttpClient.newBuilder().sslContext(context).build()) {
            String address = "://localhost:" + receiver.port() + NotificationReceiver.NOTIFICATIONS_PATH
                    + "?validationToken=token-1";

            HttpResponse<String> answer = https.send(HttpRequest.newBuilder(URI.create("https" + address))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

            assertThat(answer.statusCode()).isEqualTo(200);
            assertThat(answer.body()).isEqualTo("token-1");
            assertThatThrownBy(() -> http.send(HttpRequest.newBuilder(URI.create("http" + address))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void refusesAMissingOrOverlongClientState() {
        assertThatThrownBy(() -> NotificationReceiver.start(0, "", new NotificationBus(),
                Clock.systemUTC(), Optional.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NotificationReceiver.start(0, "x".repeat(129),
                new NotificationBus(), Clock.systemUTC(), Optional.empty())).isInstanceOf(IllegalArgumentException.class);
    }
}
