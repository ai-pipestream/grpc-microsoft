package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import opennlp.tools.util.StringUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Entra and SharePoint token requests of the process connection send through the one
 * HTTP client of {@link MicrosoftSessions}, and only the owner of an HTTP client
 * shuts it down. One local server plays Entra, Graph and a SharePoint site and
 * counts every request it receives; {@link CountingHttpClient} counts every request
 * the shared client sends. The two counts are equal only when no other HTTP client
 * sent a request.
 */
class SharedHttpClientTest {

    private static final String SITE_GROUPS = "/sites/Team/_api/web/sitegroups";
    private static final String CERTIFICATE = "test-only-pkcs8.pem";

    /** One request to the token endpoint and the access token it was answered with. */
    private record TokenRequest(String path, Map<String, String> form, String issued) {
    }

    /** One request to Graph or SharePoint. */
    private record ApiRequest(String path, String authorization) {
    }

    private final List<TokenRequest> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<ApiRequest> apiRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger received = new AtomicInteger();
    private final AtomicInteger issued = new AtomicInteger();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer http;
    private String base;
    private CountingHttpClient shared;
    private Server server;
    private ManagedChannel channel;
    private MicrosoftConnectorConfig defaults;
    private MicrosoftGrpcService service;
    private MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub;

    @BeforeEach
    void start() throws Exception {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setExecutor(executor);
        http.createContext("/", exchange -> {
            received.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String answer;
            if (path.endsWith("/oauth2/v2.0/token")) {
                String token = "token-" + issued.incrementAndGet();
                tokenRequests.add(new TokenRequest(path, form(sent), token));
                answer = "{\"access_token\":\"" + token + "\",\"expires_in\":3600}";
            } else {
                apiRequests.add(new ApiRequest(path, exchange.getRequestHeaders().getFirst("authorization")));
                answer = answer(path);
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        http.start();
        base = "http://127.0.0.1:" + http.getAddress().getPort();
        shared = new CountingHttpClient(HttpClient.newHttpClient());
        defaults = MicrosoftConnectorConfig.builder().tenantId("default-tenant")
                .clientId("default-client").clientCertificatePem(pem()).graphBaseUrl(base)
                .authority(base).build();
        service = new MicrosoftGrpcService(defaults, defaultFiles(),
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_CHUNK_BYTES,
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES, shared);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(executor).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        http.stop(0);
        executor.shutdownNow();
        shared.shutdownNow();
    }

    /** The default connection's files API, sending through the shared client. */
    private GraphFiles defaultFiles() {
        return new GraphFiles(new GraphClient(base, () -> "default-token",
                AuthMode.AUTH_MODE_APPLICATION, shared::send));
    }

    private static String answer(String path) {
        if (path.startsWith("/drives/")) {
            return "{\"id\":\"" + path.substring("/drives/".length())
                    + "\",\"name\":\"Docs\",\"driveType\":\"business\"}";
        }
        if (path.equals("/sites/getAllSites")) {
            return "{\"value\":[{\"id\":\"site-1\"}]}";
        }
        if (path.equals(SITE_GROUPS)) {
            return "{\"value\":[]}";
        }
        return "{\"id\":\"site-1\"}";
    }

    private static Map<String, String> form(String body) {
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : StringUtil.split(body, '&')) {
            int equals = pair.indexOf('=');
            form.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }
        return form;
    }

    private static String pem() throws IOException {
        try (InputStream in = SharedHttpClientTest.class.getResourceAsStream("/certs/" + CERTIFICATE)) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    /** The bearer of the one request to {@code path}. */
    private String bearerOf(String path) {
        return apiRequests.stream().filter(request -> request.path().equals(path))
                .map(ApiRequest::authorization).reduce((first, second) -> {
                    throw new AssertionError("more than one request to " + path);
                }).orElseThrow(() -> new AssertionError("no request to " + path));
    }

    @Test
    void sharePointTokensAreRequestedThroughTheSharedHttpClient() throws Exception {
        SharePointRest rest = new SharePointRest(SharePointRest::certificateTokens);
        String site = base + "/sites/Team";

        rest.webAt(service.sessions().session(), site).get("/web/sitegroups");
        rest.webAt(service.sessions().session(), site).get("/web/sitegroups");

        assertThat(tokenRequests).extracting(TokenRequest::path)
                .containsExactly("/default-tenant/oauth2/v2.0/token");
        assertThat(tokenRequests).allSatisfy(request -> assertThat(request.form())
                .containsEntry("scope", base + "/.default").containsKey("client_assertion"));
        assertThat(apiRequests).extracting(ApiRequest::authorization)
                .containsExactly("Bearer token-1", "Bearer token-1");
        assertThat(shared.sends()).isEqualTo(received.get()).isEqualTo(3);
    }

    @Test
    void closingTheServiceShutsDownTheSharedHttpClient() throws Exception {
        MicrosoftSessions.Session session = service.sessions().session();
        assertThat(session.graph().get("/sites/root").path("id").asString()).isEqualTo("site-1");
        assertThat(shared.shutdowns()).isZero();

        service.close();

        assertThat(shared.shutdowns()).isEqualTo(1);
        assertThat(shared.awaitTermination(Duration.ofSeconds(10))).isTrue();
        assertThatThrownBy(() -> session.graph().get("/sites/root")).isInstanceOf(IOException.class);
    }

    @Test
    void sessionsGivenNoHttpClientMakeOneAndShutItDown() throws Exception {
        MicrosoftSessions sessions = new MicrosoftSessions(defaults, defaultFiles());
        SharePointRest rest = new SharePointRest(SharePointRest::certificateTokens);
        rest.webAt(sessions.session(), base + "/sites/Team").get("/web/sitegroups");
        assertThat(tokenRequests).hasSize(1);
        assertThat(shared.sends()).as("the SharePoint request alone").isEqualTo(1);
        assertThat(received.get()).isEqualTo(2);

        sessions.close();

        assertThatThrownBy(() -> sessions.session().auth().clientCredentials()).isInstanceOf(IOException.class);
        assertThat(shared.shutdowns()).isZero();
    }

    @Test
    void closingSessionsThatMadeNoHttpClientRefusesASignInThatNeedsOne() {
        MicrosoftSessions sessions = new MicrosoftSessions(defaults, defaultFiles());

        sessions.close();

        assertThatThrownBy(() -> sessions.session().auth())
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(
                        e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(received.get()).isZero();
    }

    @Test
    void aGraphClientOnAGivenTransportShutsNothingDown() throws Exception {
        GraphClient client = new GraphClient(base, () -> "token", AuthMode.AUTH_MODE_APPLICATION, shared::send);
        assertThat(client.get("/sites/root").path("id").asString()).isEqualTo("site-1");

        client.sibling(base + "/sites/Team/_api", () -> "token").close();
        client.close();

        assertThat(shared.shutdowns()).isZero();
        assertThat(client.get("/sites/root").path("id").asString()).isEqualTo("site-1");
        assertThat(shared.sends()).isEqualTo(received.get()).isEqualTo(2);
    }

    @Test
    void aGraphClientShutsDownTheHttpClientItMade() throws Exception {
        GraphClient client = new GraphClient(base, () -> "token");
        GraphClient sibling = client.sibling(base + "/sites/Team/_api", () -> "token");
        assertThat(client.get("/sites/root").path("id").asString()).isEqualTo("site-1");

        sibling.close();
        assertThat(client.get("/sites/root").path("id").asString()).isEqualTo("site-1");

        client.close();
        assertThatThrownBy(() -> client.get("/sites/root")).isInstanceOf(IOException.class);
        assertThat(received.get()).isEqualTo(2);
    }

    @Test
    void aGraphAuthShutsDownOnlyTheHttpClientItMade() throws Exception {
        GraphAuth.Config config = new GraphAuth.Config(base, "tenant", "client", "secret");
        GraphAuth given = new GraphAuth(config, shared);
        GraphAuth own = new GraphAuth(config);
        assertThat(given.clientCredentials().accessToken()).isEqualTo("token-1");
        assertThat(own.clientCredentials().accessToken()).isEqualTo("token-2");

        given.close();
        own.close();

        assertThat(shared.shutdowns()).isZero();
        assertThat(given.clientCredentials().accessToken()).isEqualTo("token-3");
        assertThatThrownBy(own::clientCredentials).isInstanceOf(IOException.class);
        assertThat(shared.sends()).isEqualTo(2);
        assertThat(received.get()).isEqualTo(3);
    }
}
