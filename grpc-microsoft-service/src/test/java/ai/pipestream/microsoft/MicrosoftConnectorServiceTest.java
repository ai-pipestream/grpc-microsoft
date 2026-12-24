package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.integration.v1.Action;
import ai.pipestream.integration.v1.ActionSupport;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorDescriptor;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DescribeRequest;
import ai.pipestream.integration.v1.DiscoverRequest;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityKind;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.KindRole;
import ai.pipestream.integration.v1.ProbeRequest;
import ai.pipestream.integration.v1.ProbeResponse;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DiscoverOptions;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
import com.google.protobuf.Any;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.rpc.ErrorInfo;
import com.google.rpc.RetryInfo;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Describe, Probe and Discover of the Microsoft ConnectorService against a fake Graph and Entra. */
class MicrosoftConnectorServiceTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";
    private static final String SECRET = "s3cret-value";
    private static final String SITE_A = "contoso.sharepoint.com,aaa,111";
    private static final String SITE_B = "contoso.sharepoint.com,bbb,222";
    private static final Instant NOW = Instant.parse("2026-12-15T02:00:00Z");

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private Server server;
    private ManagedChannel channel;
    private ConnectorServiceGrpc.ConnectorServiceBlockingStub stub;

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        graph.stub(TOKEN, "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        serve(MicrosoftLimits.DEFAULTS);
    }

    private void serve(MicrosoftLimits limits) throws Exception {
        service = new MicrosoftConnectorGrpcService(limits,
                TestTransport.PLAINTEXT, MicrosoftSessions.newHttpClient(),
                InstantSource.fixed(NOW));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = ConnectorServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        stopServing();
        graph.close();
    }

    private void stopServing() {
        channel.shutdownNow();
        server.shutdownNow();
        service.close();
    }

    private ConnectionContext connection(Function<ConnectorSettings.Builder, ConnectorSettings.Builder> settings,
            ConnectorSecrets secrets) {
        ConnectorSettings.Builder base = ConnectorSettings.newBuilder().setTenantId("tenant-1")
                .setClientId("client-1").setGraphBaseUrl(graph.baseUrl()).setAuthority(graph.baseUrl());
        return ConnectionContext.newBuilder().setConnectionId("conn-1")
                .setSettings(Any.pack(settings.apply(base).build())).setSecrets(Any.pack(secrets)).build();
    }

    private ConnectionContext connection() {
        return connection(settings -> settings, ConnectorSecrets.newBuilder().setClientSecret(SECRET).build());
    }

    private static String site(String id, String name, boolean personal) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"displayName\":\"" + name + " site\","
                + "\"webUrl\":\"https://contoso.sharepoint.com/sites/" + name + "\",\"eTag\":\"etag-" + name + "\","
                + "\"lastModifiedDateTime\":\"2026-12-01T10:00:00Z\",\"isPersonalSite\":" + personal + "}";
    }

    private void stubAllSites(String... sites) {
        graph.stub("/sites/getAllSites", "{\"value\":[" + String.join(",", sites) + "]}");
    }

    private List<Entity> discover(DiscoverRequest request) {
        List<Entity> entities = new ArrayList<>();
        stub.discover(request).forEachRemaining(response -> entities.add(response.getEntity()));
        return entities;
    }

    private static <T extends Message> T payload(Entity entity, Class<T> type)
            throws InvalidProtocolBufferException {
        return entity.getPayload().unpack(type);
    }

    private static ErrorInfo errorInfo(StatusRuntimeException e) throws InvalidProtocolBufferException {
        for (Any detail : StatusProto.fromThrowable(e).getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                return detail.unpack(ErrorInfo.class);
            }
        }
        return ErrorInfo.getDefaultInstance();
    }

    @Test
    void describeDeclaresOneKindPerEntityVariantWithItsRoleAndScope() {
        ConnectorDescriptor descriptor = stub.describe(DescribeRequest.getDefaultInstance()).getConnector();

        assertThat(descriptor.getConnectorId()).isEqualTo("microsoft");
        assertThat(descriptor.getSettingsType()).isEqualTo("ai.pipestream.microsoft.v1.ConnectorSettings");
        assertThat(descriptor.getSecretsType()).isEqualTo("ai.pipestream.microsoft.v1.ConnectorSecrets");
        assertThat(descriptor.getKindsList()).extracting(EntityKind::getKind).containsExactlyElementsOf(
                MicrosoftEntity.getDescriptor().getOneofs().get(0).getFields().stream()
                        .map(FieldDescriptor::getName).toList());
        Map<String, EntityKind> kinds = new HashMap<>();
        descriptor.getKindsList().forEach(kind -> kinds.put(kind.getKind(), kind));
        assertThat(kinds.get("site").getTopLevel()).isTrue();
        assertThat(kinds.get("site").getScoped()).isFalse();
        assertThat(kinds.get("user").getScoped()).isFalse();
        assertThat(kinds.get("drive_item").getBinary()).isTrue();
        assertThat(kinds.get("drive").getParentKindsList()).containsExactly("site");
        assertThat(kinds.get("site_acl").getRole()).isEqualTo(KindRole.KIND_ROLE_ACCESS_CONTROL);
        assertThat(kinds.get("permission").getRole()).isEqualTo(KindRole.KIND_ROLE_ACCESS_CONTROL);
        assertThat(kinds.get("user").getRole()).isEqualTo(KindRole.KIND_ROLE_PRINCIPAL);
        assertThat(kinds.get("site_group").getRole()).isEqualTo(KindRole.KIND_ROLE_MEMBERSHIP);
        assertThat(kinds.get("list_item").getRole()).isEqualTo(KindRole.KIND_ROLE_CONTENT);
        for (String discovered : List.of("site", "drive", "list")) {
            assertThat(kinds.get(discovered).getActionsList()).extracting(ActionSupport::getAction)
                    .containsExactly(Action.ACTION_DISCOVER, Action.ACTION_FETCH, Action.ACTION_EXTRACT,
                            Action.ACTION_WATCH);
        }
        for (String written : List.of("drive_item", "list_item")) {
            assertThat(kinds.get(written).getActionsList()).extracting(ActionSupport::getAction)
                    .containsExactly(Action.ACTION_FETCH, Action.ACTION_EXTRACT, Action.ACTION_WATCH,
                            Action.ACTION_WRITE);
        }
        assertThat(kinds.get("user").getActionsList()).extracting(ActionSupport::getAction)
                .containsExactly(Action.ACTION_FETCH, Action.ACTION_EXTRACT, Action.ACTION_WATCH);
        assertThat(kinds.get("permission").getActionsList()).extracting(ActionSupport::getAction)
                .containsExactly(Action.ACTION_FETCH);
        for (String access : List.of("site_acl", "site_group", "site_admins")) {
            assertThat(kinds.get(access).getActionsList()).extracting(ActionSupport::getAction)
                    .contains(Action.ACTION_FETCH);
        }
        assertThat(descriptor.getTypes().getFileList()).extracting(file -> file.getName())
                .contains(ConnectorSettings.getDescriptor().getFile().getName(),
                        MicrosoftEntity.getDescriptor().getFile().getName());
    }

    @Test
    void theDescriptorsTypesBuildEveryPayloadType() throws Exception {
        ConnectorDescriptor descriptor = stub.describe(DescribeRequest.getDefaultInstance()).getConnector();
        Map<String, FileDescriptor> built = new LinkedHashMap<>();
        for (FileDescriptorProto proto : descriptor.getTypes().getFileList()) {
            FileDescriptor[] dependencies = proto.getDependencyList().stream().map(built::get)
                    .toArray(FileDescriptor[]::new);
            built.put(proto.getName(), FileDescriptor.buildFrom(proto, dependencies));
        }
        for (EntityKind kind : descriptor.getKindsList()) {
            String type = kind.getPayloadType();
            assertThat(built.values().stream().anyMatch(file -> file.getPackage().length() > 0
                    && file.findMessageTypeByName(type.substring(file.getPackage().length() + 1)) != null
                    && type.startsWith(file.getPackage() + "."))).as(type).isTrue();
        }
    }

    @Test
    void probeSignsInAndShowsTheSitesAsEvidence() {
        stubAllSites(site(SITE_A, "a", false), site(SITE_B, "b", false));

        ProbeResponse probe = stub.probe(ProbeRequest.newBuilder().setConnection(connection()).setLimit(1).build());

        assertThat(probe.getOk()).isTrue();
        assertThat(probe.getIdentity()).isEqualTo("client-1");
        assertThat(probe.getEvidenceList()).containsExactly(EntityRef.newBuilder().setConnectorId("microsoft")
                .setConnectionId("conn-1").setKind("site").setNativeId(SITE_A).build());
        assertThat(graph.requests()).filteredOn(request -> request.path().equals(TOKEN)).hasSize(1);
        assertThat(graph.requests()).filteredOn(request -> request.path().equals("/sites/getAllSites"))
                .allSatisfy(request -> assertThat(request.authorization()).isEqualTo("Bearer tok-1"));
    }

    @Test
    void aProbeWhoseSecretEntraRefusesIsNotOkAndDoesNotRepeatTheSecret() {
        graph.stub(TOKEN, FakeGraphServer.json(401, "{\"error\":\"invalid_client\",\"error_description\":"
                + "\"AADSTS7000215: Invalid client secret provided: " + SECRET + "\"}", Map.of()));

        ProbeResponse probe = stub.probe(ProbeRequest.newBuilder().setConnection(connection()).build());

        assertThat(probe.getOk()).isFalse();
        assertThat(probe.getErrorMessage()).contains("invalid_client").doesNotContain(SECRET);
        assertThat(probe.getEvidenceList()).isEmpty();
    }

    @Test
    void discoverListsEverySiteButPersonalOnesAsEnvelopes() throws Exception {
        stubAllSites(site(SITE_A, "a", false), site("contoso-my.sharepoint.com,ccc,333", "me", true));

        List<Entity> sites = discover(DiscoverRequest.newBuilder().setConnection(connection()).build());

        assertThat(sites).singleElement().satisfies(entity -> {
            assertThat(entity.getRef().getKind()).isEqualTo("site");
            assertThat(entity.getRef().getNativeId()).isEqualTo(SITE_A);
            assertThat(entity.getRevisionId()).startsWith("etag-a#");
            assertThat(entity.getTitle()).isEqualTo("a site");
            assertThat(entity.getSourceUri()).isEqualTo("https://contoso.sharepoint.com/sites/a");
            assertThat(entity.getObservedAt().getSeconds()).isEqualTo(NOW.getEpochSecond());
            assertThat(entity.getModifiedAt().getSeconds())
                    .isEqualTo(Instant.parse("2026-12-01T10:00:00Z").getEpochSecond());
            assertThat(entity.hasScope()).isFalse();
            assertThat(entity.getParentsList()).isEmpty();
        });
        assertThat(payload(sites.get(0), Site.class).getName()).isEqualTo("a");

        List<Entity> withPersonal = discover(DiscoverRequest.newBuilder().setConnection(connection())
                .setOptions(Any.pack(DiscoverOptions.newBuilder().setIncludePersonalSites(true).build())).build());
        assertThat(withPersonal).hasSize(2);
    }

    @Test
    void discoverReadsTheSitesTheConnectionNamesAndStopsAtTheLimit() {
        graph.stub("/sites/" + SITE_A, site(SITE_A, "a", false));
        graph.stub("/sites/" + SITE_B, site(SITE_B, "b", false));
        ConnectionContext named = connection(settings -> settings.addSiteIds(SITE_A).addSiteIds(SITE_B),
                ConnectorSecrets.newBuilder().setClientSecret(SECRET).build());

        assertThat(discover(DiscoverRequest.newBuilder().setConnection(named).build()))
                .extracting(entity -> entity.getRef().getNativeId()).containsExactly(SITE_A, SITE_B);
        assertThat(discover(DiscoverRequest.newBuilder().setConnection(named).setLimit(1).build())).hasSize(1);
        assertThat(graph.requests()).noneMatch(request -> request.path().equals("/sites/getAllSites"));
    }

    @Test
    void aSearchKeepsToTheSitesTheConnectionNames() {
        graph.stub("/sites", "{\"value\":[" + site(SITE_A, "a", false) + "," + site(SITE_B, "b", false) + "]}");
        ConnectionContext named = connection(settings -> settings.addSiteIds(SITE_B),
                ConnectorSecrets.newBuilder().setClientSecret(SECRET).build());

        List<Entity> found = discover(DiscoverRequest.newBuilder().setConnection(named)
                .setOptions(Any.pack(DiscoverOptions.newBuilder().setSearch("team b").build())).build());

        assertThat(found).extracting(entity -> entity.getRef().getNativeId()).containsExactly(SITE_B);
        assertThat(graph.requests()).filteredOn(request -> request.path().equals("/sites")).first()
                .satisfies(request -> assertThat(request.query()).startsWith("search=team%20b&"));
    }

    @Test
    void underASiteDiscoverReturnsItsCoveredDrivesAndItsListsScopedToTheSite() throws Exception {
        graph.stub("/sites/" + SITE_A + "/drives", "{\"value\":["
                + "{\"id\":\"drive-1\",\"name\":\"Documents\",\"eTag\":\"d1\",\"webUrl\":\"https://x/d1\"},"
                + "{\"id\":\"drive-2\",\"name\":\"Other\",\"eTag\":\"d2\"},"
                + "{\"id\":\"drive-3\",\"name\":\"Hidden\",\"eTag\":\"d3\",\"system\":{}}]}");
        graph.stub("/sites/" + SITE_A + "/lists", "{\"value\":["
                + "{\"id\":\"list-1\",\"name\":\"Tasks\",\"displayName\":\"Team tasks\",\"eTag\":\"l1\"},"
                + "{\"id\":\"list-2\",\"name\":\"appdata\",\"eTag\":\"l2\",\"system\":{}}]}");
        ConnectionContext covered = connection(settings -> settings.addDriveIds("drive-1").addDriveIds("drive-3"),
                ConnectorSecrets.newBuilder().setClientSecret(SECRET).build());
        EntityRef site = MicrosoftEntities.ref("conn-1", "site", SITE_A);

        List<Entity> children = discover(DiscoverRequest.newBuilder().setConnection(covered).setParent(site)
                .build());

        assertThat(children).extracting(entity -> entity.getRef().getKind() + " " + entity.getRef().getNativeId())
                .containsExactly("drive drive-1", "list " + SITE_A + "/list-1");
        assertThat(children).allSatisfy(entity -> {
            assertThat(entity.getScope()).isEqualTo(site);
            assertThat(entity.getParentsList()).containsExactly(site);
        });
        assertThat(payload(children.get(0), Drive.class).getSiteId()).isEqualTo(SITE_A);
        assertThat(children.get(1).getTitle()).isEqualTo("Team tasks");
        assertThat(payload(children.get(1), SharePointList.class).getSiteId()).isEqualTo(SITE_A);

        List<Entity> system = discover(DiscoverRequest.newBuilder().setConnection(covered).setParent(site)
                .addKinds("drive")
                .setOptions(Any.pack(DiscoverOptions.newBuilder().setIncludeSystem(true).build())).build());
        assertThat(system).extracting(entity -> entity.getRef().getNativeId()).containsExactly("drive-1", "drive-3");
    }

    @Test
    void underASiteDiscoverReturnsTheDrivesThatHoldAFolder() throws Exception {
        graph.stub("/sites/" + SITE_A + "/drives", "{\"value\":["
                + "{\"id\":\"drive-1\",\"name\":\"Documents\",\"eTag\":\"d1\"},"
                + "{\"id\":\"drive-2\",\"name\":\"Other\",\"eTag\":\"d2\"}]}");
        graph.stub("/drives/drive-1/root:/Shared:", FakeGraphServer.json(404,
                "{\"error\":{\"code\":\"itemNotFound\",\"message\":\"The resource could not be found.\"}}", Map.of()));
        graph.stub("/drives/drive-2/root:/Shared:", "{\"id\":\"folder-1\"}");

        List<Entity> holding = discover(DiscoverRequest.newBuilder().setConnection(connection())
                .setParent(MicrosoftEntities.ref("conn-1", "site", SITE_A))
                .setOptions(Any.pack(DiscoverOptions.newBuilder().setFolderPath("/Shared").build())).build());

        assertThat(holding).extracting(entity -> entity.getRef().getNativeId()).containsExactly("drive-2");
    }

    @Test
    void discoverRefusesWhatItDoesNotReturn() {
        assertThatThrownBy(() -> discover(DiscoverRequest.newBuilder().setConnection(connection())
                .addKinds("drive").build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(e.getStatus().getCode())
                        .isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThatThrownBy(() -> discover(DiscoverRequest.newBuilder().setConnection(connection())
                .setParent(MicrosoftEntities.ref("conn-1", "drive", "drive-1")).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(e.getStatus().getCode())
                        .isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThat(graph.requests()).isEmpty();
    }

    @Test
    void aConnectionMustCarryItsTypedSettingsAndExactlyOneCredential() {
        ConnectionContext noSecrets = connection().toBuilder().clearSecrets().build();
        ConnectionContext both = connection(settings -> settings, ConnectorSecrets.newBuilder()
                .setClientSecret(SECRET).setClientCertificatePem("-----BEGIN-----").build());
        ConnectionContext foreign = connection().toBuilder()
                .setSettings(Any.pack(DiscoverOptions.getDefaultInstance())).build();
        ConnectionContext noTenant = connection(settings -> settings.clearTenantId(),
                ConnectorSecrets.newBuilder().setClientSecret(SECRET).build());

        for (ConnectionContext bad : List.of(noSecrets, both, foreign, noTenant)) {
            assertThatThrownBy(() -> stub.probe(ProbeRequest.newBuilder().setConnection(bad).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, e -> assertThat(e.getStatus().getCode())
                            .isEqualTo(Status.Code.INVALID_ARGUMENT));
        }
        assertThat(graph.requests()).isEmpty();
    }

    @Test
    void credentialsEntraRefusesFailADiscoverAsUpstreamUnauthenticated() {
        graph.stub(TOKEN, FakeGraphServer.json(400, "{\"error\":\"invalid_client\",\"error_description\":"
                + "\"AADSTS7000215\"}", Map.of()));

        assertThatThrownBy(() -> discover(DiscoverRequest.newBuilder().setConnection(connection()).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
                    try {
                        assertThat(errorInfo(e).getReason()).isEqualTo("UPSTREAM_UNAUTHENTICATED");
                    } catch (InvalidProtocolBufferException x) {
                        throw new AssertionError(x);
                    }
                });
    }

    @Test
    void aThrottledDiscoverIsRateLimitedWithTheWaitGraphNamed() throws Exception {
        stopServing();
        serve(MicrosoftLimits.DEFAULTS.withMaxThrottleWait(Duration.ZERO));
        graph.stub("/sites/getAllSites", FakeGraphServer.error(429, "tooManyRequests",
                Map.of("Retry-After", "7")));

        assertThatThrownBy(() -> discover(DiscoverRequest.newBuilder().setConnection(connection()).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
                    assertThat(StatusProto.fromThrowable(e).getDetailsList()).anyMatch(any -> any.is(RetryInfo.class));
                    try {
                        assertThat(errorInfo(e).getReason()).isEqualTo("RATE_LIMITED");
                    } catch (InvalidProtocolBufferException x) {
                        throw new AssertionError(x);
                    }
                });
    }

    @Test
    void aConnectionKeepsItsSignInUntilItsCredentialsChange() {
        stubAllSites(site(SITE_A, "a", false));

        discover(DiscoverRequest.newBuilder().setConnection(connection()).build());
        discover(DiscoverRequest.newBuilder().setConnection(connection()).build());
        assertThat(graph.requests()).filteredOn(request -> request.path().equals(TOKEN)).hasSize(1);

        discover(DiscoverRequest.newBuilder().setConnection(connection(settings -> settings,
                ConnectorSecrets.newBuilder().setClientSecret("rotated").build())).build());
        assertThat(graph.requests()).filteredOn(request -> request.path().equals(TOKEN)).hasSize(2);
    }
}
