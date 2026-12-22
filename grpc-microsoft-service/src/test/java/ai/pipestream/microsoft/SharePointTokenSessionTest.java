package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.ListSiteGroupsRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.server.GrpcTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Any;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import opennlp.tools.util.StringUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A SharePoint REST token is requested with the credential of the session that makes the call:
 * the process connection of {@code MicrosoftService}, or a saved connection that
 * {@code ConnectorService.InvokeAction} carries.
 */
class SharePointTokenSessionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WEB = "/sites/Team/_api";
    private static final String FIRST = "test-only-pkcs8.pem";
    private static final String SECOND = "test-only-second-pkcs8.pem";

    /** One request to the token endpoint and the access token it was answered with. */
    private record TokenRequest(String path, Map<String, String> form, String issued) {
    }

    private final List<TokenRequest> tokenRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger issued = new AtomicInteger();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private FakeGraphServer fake;
    private HttpServer authority;
    private Server server;
    private ManagedChannel channel;
    private MicrosoftGrpcService service;
    private MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub;
    private MicrosoftConnectorGrpcService connector;
    private Server connectorServer;
    private ManagedChannel connectorChannel;

    @BeforeEach
    void start() throws Exception {
        fake = FakeGraphServer.start();
        fake.stub("/sites/s1", "{\"id\":\"s1\",\"webUrl\":\"" + fake.baseUrl() + "/sites/Team\"}");
        fake.stub(WEB + "/web/sitegroups", "{\"value\":[]}");
        authority = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authority.createContext("/", exchange -> {
            Map<String, String> form = new LinkedHashMap<>();
            for (String pair : StringUtil.split(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), '&')) {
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
        MicrosoftConnectorConfig defaults = MicrosoftConnectorConfig.builder().tenantId("default-tenant")
                .clientId("default-client").clientCertificatePem(pem(FIRST)).graphBaseUrl(fake.baseUrl())
                .authority(authorityUrl()).build();
        service = new MicrosoftGrpcService(defaults,
                new GraphFiles(new GraphClient(fake.baseUrl(), () -> "default-graph-token")),
                MicrosoftGrpcService.DEFAULT_DOWNLOAD_CHUNK_BYTES);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(executor).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
        connector = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                GrpcTransport.from(Map.of()), MicrosoftSessions.newHttpClient(),
                InstantSource.system());
        String connectorName = InProcessServerBuilder.generateName();
        connectorServer = InProcessServerBuilder.forName(connectorName).executor(executor).addService(connector)
                .build().start();
        connectorChannel = InProcessChannelBuilder.forName(connectorName).build();
    }

    private String authorityUrl() {
        return "http://127.0.0.1:" + authority.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        connectorChannel.shutdownNow();
        connectorServer.shutdownNow();
        connector.close();
        channel.shutdownNow();
        server.shutdownNow();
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

    /** A saved connection signed in with the certificate in {@code pemName}. */
    private ConnectionContext saved(String connectionId, String tenantId, String clientId, String pemName)
            throws Exception {
        return ConnectionContext.newBuilder().setConnectionId(connectionId)
                .setSettings(Any.pack(ConnectorSettings.newBuilder().setTenantId(tenantId).setClientId(clientId)
                        .setGraphBaseUrl(fake.baseUrl()).setAuthority(authorityUrl()).build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientCertificatePem(pem(pemName)).build()))
                .build();
    }

    /** Lists the site groups of the process connection through {@code MicrosoftService}. */
    private void listSiteGroups() {
        stub.listSiteGroups(ListSiteGroupsRequest.newBuilder().setSiteId("s1").build())
                .forEachRemaining(group -> { });
    }

    /** Lists the site groups of a saved connection through {@code ConnectorService.InvokeAction}. */
    private void listSiteGroups(ConnectionContext connection) {
        ConnectorServiceGrpc.newBlockingStub(connectorChannel).invokeAction(InvokeActionRequest.newBuilder()
                .setConnection(connection).setCustomActionId("list_site_groups")
                .setRequest(Any.pack(ListSiteGroupsRequest.newBuilder().setSiteId("s1").build())).build())
                .forEachRemaining(frame -> { });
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
        List<String> parts = List.of(StringUtil.split(jwt, '.'));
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
        ConnectionContext first = saved("contoso", "contoso-tenant", "contoso-client", FIRST);
        listSiteGroups(first);
        listSiteGroups(first);

        assertThat(sharePointTokenRequests()).hasSize(1);
        TokenRequest firstToken = sharePointTokenRequests().get(0);
        claimsSignedBy(firstToken, FIRST);

        ConnectionContext replaced = saved("contoso", "contoso-tenant", "contoso-client", SECOND);
        listSiteGroups(replaced);
        listSiteGroups(replaced);

        assertThat(sharePointTokenRequests()).hasSize(2);
        TokenRequest second = sharePointTokenRequests().get(1);
        claimsSignedBy(second, SECOND);
        assertThat(second.path()).isEqualTo("/contoso-tenant/oauth2/v2.0/token");
        assertThat(second.form()).containsEntry("client_id", "contoso-client");
        assertThat(sharePointBearers()).containsExactly("Bearer " + firstToken.issued(),
                "Bearer " + firstToken.issued(), "Bearer " + second.issued(), "Bearer " + second.issued());
    }

    @Test
    void aChangedClientAndTenantAreUsedForTheNextSharePointToken() throws Exception {
        listSiteGroups(saved("contoso", "contoso-tenant", "contoso-client", FIRST));
        assertThat(sharePointTokenRequests()).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/contoso-tenant/oauth2/v2.0/token");
            assertThat(request.form()).containsEntry("client_id", "contoso-client");
        });

        listSiteGroups(saved("contoso", "fabrikam-tenant", "fabrikam-client", FIRST));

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
        listSiteGroups();
        listSiteGroups();
        listSiteGroups();

        assertThat(sharePointTokenRequests()).hasSize(1);
        TokenRequest only = sharePointTokenRequests().get(0);
        assertThat(only.path()).isEqualTo("/default-tenant/oauth2/v2.0/token");
        assertThat(only.form()).containsEntry("client_id", "default-client");
        claimsSignedBy(only, FIRST);
        assertThat(sharePointBearers()).hasSize(3).containsOnly("Bearer " + only.issued());
    }

    @Test
    void concurrentFirstCallsRequestOneSharePointToken() throws Exception {
        ConnectionContext contoso = saved("contoso", "contoso-tenant", "contoso-client", FIRST);
        int callers = 8;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    listSiteGroups(contoso);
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
    void eachSavedConnectionSignsWithItsOwnCredential() throws Exception {
        ConnectionContext one = saved("one", "tenant-one", "client-one", FIRST);
        ConnectionContext two = saved("two", "tenant-two", "client-two", SECOND);

        listSiteGroups(one);
        listSiteGroups(one);
        listSiteGroups(two);

        assertThat(sharePointTokenRequests()).hasSize(2);
        TokenRequest first = sharePointTokenRequests().get(0);
        TokenRequest second = sharePointTokenRequests().get(1);
        assertThat(first.path()).isEqualTo("/tenant-one/oauth2/v2.0/token");
        assertThat(claimsSignedBy(first, FIRST).path("iss").asText()).isEqualTo("client-one");
        assertThat(second.path()).isEqualTo("/tenant-two/oauth2/v2.0/token");
        assertThat(claimsSignedBy(second, SECOND).path("iss").asText()).isEqualTo("client-two");
        assertThat(sharePointBearers()).containsExactly("Bearer " + first.issued(), "Bearer " + first.issued(),
                "Bearer " + second.issued());
        List<TokenRequest> graphTokens = tokenRequests.stream()
                .filter(request -> !sharePointTokenRequests().contains(request)).toList();
        assertThat(graphTokens).hasSize(2);
        assertThat(claimsSignedBy(graphTokens.get(0), FIRST).path("iss").asText()).isEqualTo("client-one");
        assertThat(claimsSignedBy(graphTokens.get(1), SECOND).path("iss").asText()).isEqualTo("client-two");
    }
}
