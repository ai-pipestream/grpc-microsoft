package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.GetDriveRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.ProbeConnectionRequest;
import ai.pipestream.microsoft.v1.ProbeConnectionResponse;
import ai.pipestream.sync.v1.Connection;
import ai.pipestream.sync.v1.ConnectionKind;
import ai.pipestream.sync.v1.ConnectionServiceGrpc;
import ai.pipestream.sync.v1.GetConnectionRequest;
import ai.pipestream.sync.v1.GetConnectionResponse;
import com.google.protobuf.Timestamp;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Catalog sessions, inline probes and SharePoint token requests send through the one
 * HTTP client of {@link MicrosoftSessions}, and only the owner of an HTTP client
 * shuts it down. One local server plays Entra, Graph and a SharePoint site and
 * counts every request it receives; {@link CountingHttpClient} counts every request
 * the shared client sends. The two counts are equal only when no other HTTP client
 * sent a request.
 */
class SharedHttpClientTest {

    private static final String SLOW_DRIVE = "/drives/slow-drive";
    private static final String FAST_DRIVE = "/drives/fast-drive";
    private static final String SITE_GROUPS = "/sites/Team/_api/web/sitegroups";
    private static final String CERTIFICATE = "test-only-pkcs8.pem";

    /** One request to the token endpoint and the access token it was answered with. */
    private record TokenRequest(String path, Map<String, String> form, String issued) {
    }

    /** One request to Graph or SharePoint. */
    private record ApiRequest(String path, String authorization) {
    }

    private final Map<String, Connection> rows = new ConcurrentHashMap<>();
    private final List<TokenRequest> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<ApiRequest> apiRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger received = new AtomicInteger();
    private final AtomicInteger issued = new AtomicInteger();
    private final CountDownLatch slowArrived = new CountDownLatch(1);
    private final CountDownLatch releaseSlow = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer http;
    private String base;
    private CountingHttpClient shared;
    private Server catalog;
    private Server server;
    private ManagedChannel catalogChannel;
    private ManagedChannel channel;
    private MicrosoftConnectorConfig defaults;
    private ConnectionServiceGrpc.ConnectionServiceBlockingStub connections;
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
                if (path.equals(SLOW_DRIVE)) {
                    slowArrived.countDown();
                    try {
                        releaseSlow.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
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
        String catalogName = InProcessServerBuilder.generateName();
        catalog = InProcessServerBuilder.forName(catalogName).directExecutor()
                .addService(new ConnectionServiceGrpc.ConnectionServiceImplBase() {
                    @Override
                    public void getConnection(GetConnectionRequest request,
                            StreamObserver<GetConnectionResponse> observer) {
                        Connection row = rows.get(request.getConnectionId());
                        if (row == null || !request.getIncludeSecret()) {
                            observer.onError(Status.NOT_FOUND.asRuntimeException());
                            return;
                        }
                        observer.onNext(GetConnectionResponse.newBuilder().setConnection(row).build());
                        observer.onCompleted();
                    }
                }).build().start();
        catalogChannel = InProcessChannelBuilder.forName(catalogName).directExecutor().build();
        connections = ConnectionServiceGrpc.newBlockingStub(catalogChannel);
        defaults = MicrosoftConnectorConfig.builder().tenantId("default-tenant")
                .clientId("default-client").clientCertificatePem(pem()).graphBaseUrl(base)
                .authority(base).build();
        service = new MicrosoftGrpcService(defaults, defaultFiles(), 0, null, connections,
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_CHUNK_BYTES,
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES, shared);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(executor).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        releaseSlow.countDown();
        channel.shutdownNow();
        server.shutdownNow();
        catalogChannel.shutdownNow();
        catalog.shutdownNow();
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
        for (String pair : body.split("&")) {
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

    /** Stores the catalog row {@code contoso} with a client secret. */
    private void row(String clientId, long updatedAtSeconds) {
        rows.put("contoso", Connection.newBuilder().setConnectionId("contoso")
                .setKind(ConnectionKind.CONNECTION_KIND_MICROSOFT).setTenantId("contoso-tenant")
                .setClientId(clientId).setClientSecret("contoso-secret")
                .setUpdatedAt(Timestamp.newBuilder().setSeconds(updatedAtSeconds)).build());
    }

    private String driveId(String connectionId, String driveId) {
        return stub.getDrive(GetDriveRequest.newBuilder().setConnectionId(connectionId).setDriveId(driveId)
                .build()).getDrive().getId();
    }

    /** The bearer of the one request to {@code path}. */
    private String bearerOf(String path) {
        return apiRequests.stream().filter(request -> request.path().equals(path))
                .map(ApiRequest::authorization).reduce((first, second) -> {
                    throw new AssertionError("more than one request to " + path);
                }).orElseThrow(() -> new AssertionError("no request to " + path));
    }

    @Test
    void anInlineProbeSendsThroughTheSharedHttpClient() {
        ProbeConnectionRequest probe = ProbeConnectionRequest.newBuilder().setTenantId("probe-tenant")
                .setClientId("probe-client").setClientSecret("probe-secret").build();

        ProbeConnectionResponse first = stub.probeConnection(probe);
        ProbeConnectionResponse second = stub.probeConnection(probe);

        assertThat(first.getOk()).as(first.getErrorMessage()).isTrue();
        assertThat(second.getOk()).as(second.getErrorMessage()).isTrue();
        assertThat(second.getSiteIdsList()).containsExactly("site-1");
        assertThat(tokenRequests).hasSize(2).allSatisfy(request -> {
            assertThat(request.path()).isEqualTo("/probe-tenant/oauth2/v2.0/token");
            assertThat(request.form()).containsEntry("client_id", "probe-client")
                    .containsEntry("client_secret", "probe-secret");
        });
        assertThat(apiRequests).extracting(ApiRequest::authorization)
                .containsExactly("Bearer token-1", "Bearer token-2");
        assertThat(shared.sends()).isEqualTo(received.get()).isEqualTo(4);
        assertThat(shared.shutdowns()).isZero();
    }

    @Test
    void aReplacedCatalogSessionSharesTheHttpClientAndItsRunningRpcFinishes() throws Exception {
        row("first-client", 100);
        Future<String> running = executor.submit(() -> driveId("contoso", "slow-drive"));
        assertThat(slowArrived.await(10, TimeUnit.SECONDS)).isTrue();
        MicrosoftSessions.Session old = service.sessions().resolve("contoso");

        row("second-client", 200);
        assertThat(driveId("contoso", "fast-drive")).isEqualTo("fast-drive");
        assertThat(service.sessions().resolve("contoso")).isNotSameAs(old);
        assertThat(running).isNotDone();

        releaseSlow.countDown();
        assertThat(running.get(10, TimeUnit.SECONDS)).isEqualTo("slow-drive");
        assertThat(tokenRequests).extracting(request -> request.form().get("client_id"))
                .containsExactly("first-client", "second-client");
        assertThat(bearerOf(SLOW_DRIVE)).isEqualTo("Bearer " + tokenRequests.get(0).issued());
        assertThat(bearerOf(FAST_DRIVE)).isEqualTo("Bearer " + tokenRequests.get(1).issued());
        assertThat(shared.sends()).isEqualTo(received.get()).isEqualTo(4);
        assertThat(shared.shutdowns()).isZero();
        assertThat(service.sessions().cachedSessions()).isEqualTo(1);
    }

    @Test
    void aConnectionTheCatalogDoesNotHaveLeavesTheSessionCache() throws Exception {
        row("first-client", 100);
        MicrosoftSessions.Session first = service.sessions().resolve("contoso");
        assertThat(service.sessions().resolve("contoso")).isSameAs(first);
        assertThat(service.sessions().cachedSessions()).isEqualTo(1);

        rows.remove("contoso");
        assertThatThrownBy(() -> service.sessions().resolve("contoso"))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(
                        e.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
        assertThat(service.sessions().cachedSessions()).isZero();

        row("first-client", 100);
        MicrosoftSessions.Session again = service.sessions().resolve("contoso");
        assertThat(again).isNotSameAs(first);
        assertThat(again.graph().get("/sites/root").path("id").asText()).isEqualTo("site-1");
        assertThat(tokenRequests).hasSize(1);
        assertThat(service.sessions().cachedSessions()).isEqualTo(1);
    }

    @Test
    void sharePointTokensAreRequestedThroughTheSharedHttpClient() throws Exception {
        SharePointRest rest = new SharePointRest(SharePointRest::certificateTokens);
        String site = base + "/sites/Team";
        MicrosoftSessions.Session inline = service.sessions().inline("inline-tenant", "inline-client", "", pem());

        rest.webAt(service.sessions().resolve(""), site).get("/web/sitegroups");
        rest.webAt(service.sessions().resolve(""), site).get("/web/sitegroups");
        rest.webAt(inline, site).get("/web/sitegroups");

        assertThat(tokenRequests).extracting(TokenRequest::path).containsExactly(
                "/default-tenant/oauth2/v2.0/token", "/inline-tenant/oauth2/v2.0/token");
        assertThat(tokenRequests).allSatisfy(request -> assertThat(request.form())
                .containsEntry("scope", base + "/.default").containsKey("client_assertion"));
        assertThat(apiRequests).extracting(ApiRequest::authorization)
                .containsExactly("Bearer token-1", "Bearer token-1", "Bearer token-2");
        assertThat(shared.sends()).isEqualTo(received.get()).isEqualTo(5);
    }

    @Test
    void closingTheServiceShutsDownTheSharedHttpClient() throws Exception {
        row("first-client", 100);
        MicrosoftSessions.Session session = service.sessions().resolve("contoso");
        assertThat(session.graph().get("/sites/root").path("id").asText()).isEqualTo("site-1");
        assertThat(shared.shutdowns()).isZero();

        service.close();

        assertThat(shared.shutdowns()).isEqualTo(1);
        assertThat(shared.awaitTermination(Duration.ofSeconds(10))).isTrue();
        assertThatThrownBy(() -> session.graph().get("/sites/root")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.sessions().inline("probe-tenant", "probe-client", "probe-secret", ""))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(
                        e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
    }

    @Test
    void sessionsGivenNoHttpClientMakeOneAndShutItDown() throws Exception {
        row("first-client", 100);
        GraphFiles defaultFiles = defaultFiles();
        MicrosoftSessions sessions = new MicrosoftSessions(defaults, defaultFiles, connections);
        MicrosoftSessions.Session fromCatalog = sessions.resolve("contoso");
        MicrosoftSessions.Session inline = sessions.inline("probe-tenant", "probe-client", "probe-secret", "");
        assertThat(fromCatalog.graph().get("/sites/root").path("id").asText()).isEqualTo("site-1");
        assertThat(inline.graph().get("/sites/root").path("id").asText()).isEqualTo("site-1");
        assertThat(shared.sends()).isZero();

        sessions.close();

        assertThatThrownBy(() -> fromCatalog.graph().get("/sites/root")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> inline.graph().get("/sites/root")).isInstanceOf(IOException.class);
        assertThat(defaultFiles.client().get("/sites/root").path("id").asText()).isEqualTo("site-1");
        assertThat(shared.shutdowns()).isZero();
    }

    @Test
    void closingSessionsThatMadeNoHttpClientRefusesLaterSessions() {
        row("first-client", 100);
        MicrosoftSessions sessions = new MicrosoftSessions(defaults, defaultFiles(), connections);

        sessions.close();

        assertThatThrownBy(() -> sessions.resolve("contoso"))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(
                        e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(sessions.resolve("")).isNotNull();
        assertThat(received.get()).isZero();
    }

    @Test
    void aGraphClientOnAGivenTransportShutsNothingDown() throws Exception {
        GraphClient client = new GraphClient(base, () -> "token", AuthMode.AUTH_MODE_APPLICATION, shared::send);
        assertThat(client.get("/sites/root").path("id").asText()).isEqualTo("site-1");

        client.sibling(base + "/sites/Team/_api", () -> "token").close();
        client.close();

        assertThat(shared.shutdowns()).isZero();
        assertThat(client.get("/sites/root").path("id").asText()).isEqualTo("site-1");
        assertThat(shared.sends()).isEqualTo(received.get()).isEqualTo(2);
    }

    @Test
    void aGraphClientShutsDownTheHttpClientItMade() throws Exception {
        GraphClient client = new GraphClient(base, () -> "token");
        GraphClient sibling = client.sibling(base + "/sites/Team/_api", () -> "token");
        assertThat(client.get("/sites/root").path("id").asText()).isEqualTo("site-1");

        sibling.close();
        assertThat(client.get("/sites/root").path("id").asText()).isEqualTo("site-1");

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
