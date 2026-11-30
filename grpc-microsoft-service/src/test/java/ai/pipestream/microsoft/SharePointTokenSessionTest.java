package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.microsoft.v1.ListSiteGroupsRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.sync.v1.Connection;
import ai.pipestream.sync.v1.ConnectionKind;
import ai.pipestream.sync.v1.ConnectionServiceGrpc;
import ai.pipestream.sync.v1.GetConnectionRequest;
import ai.pipestream.sync.v1.GetConnectionResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Timestamp;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A SharePoint REST token is requested with the credential of the session that makes the call. */
class SharePointTokenSessionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WEB = "/sites/Team/_api";
    private static final String FIRST = "test-only-pkcs8.pem";
    private static final String SECOND = "test-only-second-pkcs8.pem";

    /** One request to the token endpoint and the access token it was answered with. */
    private record TokenRequest(String path, Map<String, String> form, String issued) {
    }

    private final Map<String, Connection> rows = new ConcurrentHashMap<>();
    private final List<TokenRequest> tokenRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger issued = new AtomicInteger();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private FakeGraphServer fake;
    private HttpServer authority;
    private Server catalog;
    private Server server;
    private ManagedChannel catalogChannel;
    private ManagedChannel channel;
    private MicrosoftGrpcService service;
    private MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub;

    @BeforeEach
    void start() throws Exception {
        fake = FakeGraphServer.start();
        fake.stub("/sites/s1", "{\"id\":\"s1\",\"webUrl\":\"" + fake.baseUrl() + "/sites/Team\"}");
        fake.stub(WEB + "/web/sitegroups", "{\"value\":[]}");
        authority = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authority.createContext("/", exchange -> {
            Map<String, String> form = new LinkedHashMap<>();
            for (String pair : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                    .split("&")) {
                int equals = pair.indexOf('=');
                form.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
            String token = "token-" + issued.incrementAndGet();
            tokenRequests.add(new TokenRequest(exchange.getRequestURI().getPath(), form, token));
            byte[] bytes = ("{\"access_token\":\"" + token + "\",\"expires_in\":3600}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        authority.start();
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
        MicrosoftConnectorConfig defaults = MicrosoftConnectorConfig.builder().tenantId("default-tenant")
                .clientId("default-client").clientCertificatePem(pem(FIRST)).graphBaseUrl(fake.baseUrl())
                .authority("http://127.0.0.1:" + authority.getAddress().getPort()).build();
        service = new MicrosoftGrpcService(defaults,
                new GraphFiles(new GraphClient(fake.baseUrl(), () -> "default-graph-token")), 0, null,
                ConnectionServiceGrpc.newBlockingStub(catalogChannel),
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_CHUNK_BYTES);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(executor).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        catalogChannel.shutdownNow();
        catalog.shutdownNow();
        executor.shutdownNow();
        authority.stop(0);
        fake.close();
    }

    private static String pem(String name) throws Exception {
        try (InputStream in = SharePointTokenSessionTest.class.getResourceAsStream("/certs/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static Certificate certificate(String pem) throws Exception {
        String end = "-----END CERTIFICATE-----";
        String block = pem.substring(pem.indexOf("-----BEGIN CERTIFICATE-----"), pem.indexOf(end) + end.length());
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(block.getBytes(StandardCharsets.US_ASCII)));
    }

    private void row(String tenantId, String clientId, String pemName, long updatedAtSeconds) throws Exception {
        rows.put("contoso", Connection.newBuilder().setConnectionId("contoso")
                .setKind(ConnectionKind.CONNECTION_KIND_MICROSOFT).setTenantId(tenantId).setClientId(clientId)
                .setClientCertificatePem(pem(pemName))
                .setUpdatedAt(Timestamp.newBuilder().setSeconds(updatedAtSeconds)).build());
    }

    private void listSiteGroups(String connectionId) {
        stub.listSiteGroups(ListSiteGroupsRequest.newBuilder().setSiteId("s1").setConnectionId(connectionId)
                .build()).forEachRemaining(group -> { });
    }

    /** The token requests for the SharePoint host, in order. */
    private List<TokenRequest> sharePointTokenRequests() {
        return tokenRequests.stream()
                .filter(request -> (fake.baseUrl() + "/.default").equals(request.form().get("scope"))).toList();
    }

    /** The bearer of every SharePoint REST call so far, in order. */
    private List<String> sharePointBearers() {
        return fake.requestsTo(WEB + "/web/sitegroups").stream()
                .map(FakeGraphServer.RecordedRequest::authorization).toList();
    }

    /** Checks that {@code request} carries an assertion signed by the certificate in {@code pemName}. */
    private static JsonNode claimsSignedBy(TokenRequest request, String pemName) throws Exception {
        assertThat(request.form()).doesNotContainKey("client_secret");
        String jwt = request.form().get("client_assertion");
        List<String> parts = List.of(jwt.split("\\."));
        assertThat(parts).hasSize(3);
        assertThat(JSON.readTree(Base64.getUrlDecoder().decode(parts.get(0))).path("x5t").asText())
                .isEqualTo(ClientCertificate.fromPem(pem(pemName)).thumbprint());
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(certificate(pem(pemName)).getPublicKey());
        signature.update((parts.get(0) + "." + parts.get(1)).getBytes(StandardCharsets.US_ASCII));
        assertThat(signature.verify(Base64.getUrlDecoder().decode(parts.get(2)))).isTrue();
        return JSON.readTree(Base64.getUrlDecoder().decode(parts.get(1)));
    }

    @Test
    void aReplacedCertificateSignsTheNextSharePointToken() throws Exception {
        row("contoso-tenant", "contoso-client", FIRST, 100);
        listSiteGroups("contoso");
        listSiteGroups("contoso");

        assertThat(sharePointTokenRequests()).hasSize(1);
        TokenRequest first = sharePointTokenRequests().get(0);
        claimsSignedBy(first, FIRST);

        row("contoso-tenant", "contoso-client", SECOND, 200);
        listSiteGroups("contoso");
        listSiteGroups("contoso");

        assertThat(sharePointTokenRequests()).hasSize(2);
        TokenRequest second = sharePointTokenRequests().get(1);
        claimsSignedBy(second, SECOND);
        assertThat(second.path()).isEqualTo("/contoso-tenant/oauth2/v2.0/token");
        assertThat(second.form()).containsEntry("client_id", "contoso-client");
        assertThat(sharePointBearers()).containsExactly("Bearer " + first.issued(),
                "Bearer " + first.issued(), "Bearer " + second.issued(), "Bearer " + second.issued());
    }

    @Test
    void aChangedClientAndTenantAreUsedForTheNextSharePointToken() throws Exception {
        row("contoso-tenant", "contoso-client", FIRST, 100);
        listSiteGroups("contoso");
        assertThat(sharePointTokenRequests()).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/contoso-tenant/oauth2/v2.0/token");
            assertThat(request.form()).containsEntry("client_id", "contoso-client");
        });

        row("fabrikam-tenant", "fabrikam-client", FIRST, 200);
        listSiteGroups("contoso");

        assertThat(sharePointTokenRequests()).hasSize(2);
        TokenRequest second = sharePointTokenRequests().get(1);
        assertThat(second.path()).isEqualTo("/fabrikam-tenant/oauth2/v2.0/token");
        assertThat(second.form()).containsEntry("client_id", "fabrikam-client");
        JsonNode claims = claimsSignedBy(second, FIRST);
        assertThat(claims.path("iss").asText()).isEqualTo("fabrikam-client");
        assertThat(claims.path("aud").asText()).endsWith("/fabrikam-tenant/oauth2/v2.0/token");
        assertThat(sharePointBearers()).last().isEqualTo("Bearer " + second.issued());
    }

    @Test
    void theDefaultConnectionRequestsItsSharePointTokenOnce() throws Exception {
        listSiteGroups("");
        listSiteGroups("");
        listSiteGroups(MicrosoftSessions.DEFAULT_CONNECTION_ID);

        assertThat(sharePointTokenRequests()).hasSize(1);
        TokenRequest only = sharePointTokenRequests().get(0);
        assertThat(only.path()).isEqualTo("/default-tenant/oauth2/v2.0/token");
        assertThat(only.form()).containsEntry("client_id", "default-client");
        claimsSignedBy(only, FIRST);
        assertThat(sharePointBearers()).hasSize(3).containsOnly("Bearer " + only.issued());
    }

    @Test
    void concurrentFirstCallsRequestOneSharePointToken() throws Exception {
        row("contoso-tenant", "contoso-client", FIRST, 100);
        int callers = 8;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    listSiteGroups("contoso");
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> call : calls) {
                call.get();
            }
        }

        assertThat(sharePointBearers()).hasSize(callers);
        assertThat(sharePointTokenRequests()).hasSize(1);
        assertThat(tokenRequests).hasSize(2);
    }

    @Test
    void eachInlineSessionSignsWithItsOwnCredential() throws Exception {
        SharePointRest rest = new SharePointRest(SharePointRest::certificateTokens);
        String site = fake.baseUrl() + "/sites/Team";
        MicrosoftSessions.Session one = service.sessions().inline("tenant-one", "client-one", "", pem(FIRST));
        MicrosoftSessions.Session two = service.sessions().inline("tenant-two", "client-two", "", pem(SECOND));

        rest.webAt(one, site).get("/web/sitegroups");
        rest.webAt(one, site).get("/web/sitegroups");
        rest.webAt(two, site).get("/web/sitegroups");

        assertThat(sharePointTokenRequests()).hasSize(2);
        TokenRequest first = sharePointTokenRequests().get(0);
        TokenRequest second = sharePointTokenRequests().get(1);
        assertThat(first.path()).isEqualTo("/tenant-one/oauth2/v2.0/token");
        assertThat(claimsSignedBy(first, FIRST).path("iss").asText()).isEqualTo("client-one");
        assertThat(second.path()).isEqualTo("/tenant-two/oauth2/v2.0/token");
        assertThat(claimsSignedBy(second, SECOND).path("iss").asText()).isEqualTo("client-two");
        assertThat(sharePointBearers()).containsExactly("Bearer " + first.issued(), "Bearer " + first.issued(),
                "Bearer " + second.issued());
    }
}
