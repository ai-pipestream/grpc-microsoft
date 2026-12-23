package ai.pipestream.microsoft.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.ListConnectorsRequest;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.stream.Stream;
import microsoft.graph.connectors.contracts.grpc.AuthenticationData;
import microsoft.graph.connectors.contracts.grpc.BasicCredential;
import microsoft.graph.connectors.contracts.grpc.ConnectionManagementServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorOAuthServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.OAuth2ClientCredential;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import microsoft.graph.connectors.contracts.grpc.RefreshAccessTokenRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationRequest;
import microsoft.graph.connectors.contracts.grpc.WindowsCredential;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What the port the agent calls refuses, asked over that port. */
class AgentRefusalTest {

    private static final String CONTRACTS = "Microsoft.Graph.Connectors.Contracts.Grpc.";
    private static final String REFRESH = CONTRACTS + "ConnectorOAuthService/RefreshAccessToken";
    private static final String VALIDATE_AUTHENTICATION =
            CONTRACTS + "ConnectionManagementService/ValidateAuthentication";

    /** Every method that takes credentials: what it answers to them and a custom configuration. */
    private final Map<String, BiFunction<AuthenticationData, CustomConfiguration, List<OperationStatus>>> methods =
            Map.of(
                    VALIDATE_AUTHENTICATION, (credentials, custom) -> List.of(
                            management().validateAuthentication(ValidateAuthenticationRequest.newBuilder()
                                    .setAuthenticationData(credentials).build()).getStatus()),
                    CONTRACTS + "ConnectionManagementService/ValidateCustomConfiguration", (credentials, custom) ->
                            List.of(management().validateCustomConfiguration(ValidateCustomConfigurationRequest
                                    .newBuilder().setAuthenticationData(credentials).setCustomConfiguration(custom)
                                    .build()).getStatus()),
                    CONTRACTS + "ConnectionManagementService/GetDataSourceSchema", (credentials, custom) -> List.of(
                            management().getDataSourceSchema(GetDataSourceSchemaRequest.newBuilder()
                                    .setAuthenticationData(credentials).setCustomConfiguration(custom).build())
                                    .getStatus()),
                    CONTRACTS + "ConnectorCrawlerService/GetCrawlStream", (credentials, custom) -> {
                        List<OperationStatus> statuses = new ArrayList<>();
                        crawler().getCrawlStream(GetCrawlStreamRequest.newBuilder().setAuthenticationData(credentials)
                                .setCustomConfiguration(custom).build()).forEachRemaining(bit ->
                                statuses.add(bit.getStatus()));
                        return statuses;
                    },
                    CONTRACTS + "ConnectorCrawlerService/GetIncrementalCrawlStream", (credentials, custom) -> {
                        List<OperationStatus> statuses = new ArrayList<>();
                        crawler().getIncrementalCrawlStream(GetIncrementalCrawlStreamRequest.newBuilder()
                                .setAuthenticationData(credentials).setCustomConfiguration(custom).build())
                                .forEachRemaining(bit -> statuses.add(bit.getStatus()));
                        return statuses;
                    },
                    REFRESH, (credentials, custom) -> List.of(oauth().refreshAccessToken(
                            RefreshAccessTokenRequest.newBuilder()
                                    .setAuthenticationData(credentials).build()).getStatus()));

    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final Handler log = new Handler() {
        @Override
        public void publish(LogRecord entry) {
            logged.add(new SimpleFormatter().format(entry));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private FakeIntegrationCore core;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void start() throws Exception {
        core = new FakeIntegrationCore();
        core.changes.add(FakeIntegrationCore.upsertFile("file-1", "notes.txt"));
        AdapterSettings settings = AdapterSettings.from(Map.of(AdapterSettings.ENV_TARGET, core.target(),
                AdapterSettings.ENV_CONNECTION_IDS, FakeIntegrationCore.CONNECTION,
                AdapterSettings.ENV_AGENT_SECRETS, "next-secret,agent-secret"));
        server = ConnectorServer.start(FakeIntegrationCore.PLAINTEXT, settings, ConnectorServer.DEFAULT_GRPC_HOST, 0);
        channel = FakeIntegrationCore.PLAINTEXT.channel("127.0.0.1:" + server.getPort()).build();
        Logger.getLogger("").addHandler(log);
    }

    @AfterEach
    void stop() throws Exception {
        Logger.getLogger("").removeHandler(log);
        channel.shutdownNow();
        server.shutdownNow();
        core.close();
    }

    @Test
    void everyMethodThatTakesCredentialsIsAskedHere() {
        assertThat(server.getServices().stream().flatMap(service -> service.getMethods().stream())
                .map(method -> method.getMethodDescriptor().getFullMethodName())
                .filter(name -> !name.startsWith("grpc.health.v1.Health/")
                        && !name.startsWith(CONTRACTS + "ConnectorInfoService/")))
                .containsExactlyInAnyOrderElementsOf(methods.keySet());
    }

    static Stream<AuthenticationData> credentialsWithoutTheSecret() {
        return Stream.of(
                AuthenticationData.getDefaultInstance(),
                AuthenticationData.newBuilder().setAuthType(AuthenticationData.AuthenticationType.Basic).build(),
                FakeIntegrationCore.basic(""),
                FakeIntegrationCore.basic("guessed-secret"),
                FakeIntegrationCore.basic("agent-secret "),
                FakeIntegrationCore.basic("agent-secre"),
                FakeIntegrationCore.basic("next-secret,agent-secret"),
                AuthenticationData.newBuilder().setAuthType(AuthenticationData.AuthenticationType.Basic)
                        .setBasicCredential(BasicCredential.newBuilder().setUsername("agent-secret")).build(),
                AuthenticationData.newBuilder().setAuthType(AuthenticationData.AuthenticationType.Windows)
                        .setWindowsCredential(WindowsCredential.newBuilder().setSecret("agent-secret")).build(),
                AuthenticationData.newBuilder()
                        .setAuthType(AuthenticationData.AuthenticationType.OAuth2ClientCredential)
                        .setOAuth2ClientCredential(OAuth2ClientCredential.newBuilder().setAppSecret("agent-secret"))
                        .build());
    }

    @ParameterizedTest
    @MethodSource("credentialsWithoutTheSecret")
    void aRequestWithoutTheSecretIsAnAuthenticationIssueAndTheCoreIsNotCalled(AuthenticationData credentials) {
        methods.forEach((name, method) -> assertThat(method.apply(credentials, configured())).as(name)
                .singleElement().satisfies(status -> {
                    assertThat(status.getResult()).isEqualTo(OperationResult.AuthenticationIssue);
                    assertThat(status.getStatusMessage()).isEqualTo(AgentCheck.REFUSED);
                }));

        assertThat(core.calls()).isZero();
        assertThat(logged).hasSize(methods.size()).allMatch(line -> line.contains("refused"))
                .noneMatch(line -> line.contains("-secre"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"next-secret", "agent-secret"})
    void everyAcceptedSecretIsServedAndNoneIsLogged(String secret) {
        methods.forEach((name, method) -> assertThat(method.apply(FakeIntegrationCore.basic(secret), configured()))
                .as(name).isNotEmpty().allSatisfy(status ->
                        assertThat(status.getResult()).isEqualTo(OperationResult.Success)));

        assertThat(core.startRequests).hasSize(2);
        assertThat(logged).noneMatch(line -> line.contains(secret));
    }

    @Test
    void aConnectionTheAdapterDoesNotCrawlIsRefusedByEveryMethodThatNamesOne() {
        methods.forEach((name, method) -> {
            if (!name.equals(REFRESH) && !name.equals(VALIDATE_AUTHENTICATION)) {
                assertThat(method.apply(FakeIntegrationCore.CREDENTIALS, custom("{\"connectionId\":\"hr-site\"}")))
                        .as(name).singleElement().satisfies(status -> {
                            assertThat(status.getResult()).isEqualTo(OperationResult.ValidationFailure);
                            assertThat(status.getStatusMessage()).contains("hr-site", "CONNECTOR_CONNECTION_IDS");
                        });
            }
        });

        assertThat(core.calls()).isZero();
    }

    @Test
    void aRequestCannotNameTheCore() throws Exception {
        FakeIntegrationCore other = new FakeIntegrationCore();
        try {
            CustomConfiguration named = custom("{\"connectionId\":\"" + FakeIntegrationCore.CONNECTION
                    + "\",\"target\":\"" + other.target() + "\"}");
            methods.forEach((name, method) -> {
                if (!name.equals(REFRESH) && !name.equals(VALIDATE_AUTHENTICATION)) {
                    assertThat(method.apply(FakeIntegrationCore.CREDENTIALS, named)).as(name)
                            .singleElement().satisfies(status -> {
                                assertThat(status.getResult()).isEqualTo(OperationResult.ValidationFailure);
                                assertThat(status.getStatusMessage()).contains("\"target\"");
                            });
                }
            });
            assertThat(core.calls()).isZero();

            for (String url : List.of(other.target(), "grpc://" + other.target())) {
                AuthenticationData credentials = FakeIntegrationCore.CREDENTIALS.toBuilder().setDatasourceUrl(url)
                        .build();
                methods.forEach((name, method) -> assertThat(method.apply(credentials, configured())).as(name)
                        .allSatisfy(status -> assertThat(status.getResult()).isEqualTo(OperationResult.Success)));
            }
            assertThat(core.calls()).isPositive();
            assertThat(other.calls()).isZero();
        } finally {
            other.close();
        }
    }

    @Test
    void thePortDoesNotDescribeItself() throws Exception {
        assertThat(reflect(channel)).isEqualTo(Status.Code.UNIMPLEMENTED);
    }

    @Test
    void aMethodWithNoPlaceForTheSecretIsUnauthenticated() throws Exception {
        String name = InProcessServerBuilder.generateName();
        Server checked = InProcessServerBuilder.forName(name).directExecutor()
                .intercept(new AgentCheck(core.settings()))
                .addService(ProtoReflectionServiceV1.newInstance())
                .addService(new CatalogServiceGrpc.CatalogServiceImplBase() {
                })
                .build().start();
        ManagedChannel direct = InProcessChannelBuilder.forName(name).directExecutor().build();
        try {
            assertThat(reflect(direct)).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(catchThrowableOfType(StatusRuntimeException.class, () -> CatalogServiceGrpc
                    .newBlockingStub(direct).listConnectors(ListConnectorsRequest.getDefaultInstance()))
                    .getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        } finally {
            direct.shutdownNow();
            checked.shutdownNow();
        }
    }

    /** How a server ends a request for its services. */
    private static Status.Code reflect(ManagedChannel channel) throws Exception {
        CompletableFuture<Status.Code> ended = new CompletableFuture<>();
        StreamObserver<ServerReflectionRequest> requests = ServerReflectionGrpc.newStub(channel)
                .serverReflectionInfo(new StreamObserver<>() {
                    @Override
                    public void onNext(ServerReflectionResponse response) {
                        ended.complete(Status.Code.OK);
                    }

                    @Override
                    public void onError(Throwable failure) {
                        ended.complete(Status.fromThrowable(failure).getCode());
                    }

                    @Override
                    public void onCompleted() {
                        ended.complete(Status.Code.OK);
                    }
                });
        requests.onNext(ServerReflectionRequest.newBuilder().setListServices("").build());
        return ended.get(10, TimeUnit.SECONDS);
    }

    private ConnectionManagementServiceGrpc.ConnectionManagementServiceBlockingStub management() {
        return ConnectionManagementServiceGrpc.newBlockingStub(channel);
    }

    private ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceBlockingStub crawler() {
        return ConnectorCrawlerServiceGrpc.newBlockingStub(channel);
    }

    private ConnectorOAuthServiceGrpc.ConnectorOAuthServiceBlockingStub oauth() {
        return ConnectorOAuthServiceGrpc.newBlockingStub(channel);
    }

    private static CustomConfiguration configured() {
        return custom(FakeIntegrationCore.config(false));
    }

    private static CustomConfiguration custom(String json) {
        return CustomConfiguration.newBuilder().setConfiguration(json).build();
    }
}
