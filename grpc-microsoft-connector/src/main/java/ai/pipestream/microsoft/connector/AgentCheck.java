package ai.pipestream.microsoft.connector;

import com.google.protobuf.Message;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.health.v1.HealthGrpc;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import microsoft.graph.connectors.contracts.grpc.AuthenticationData;
import microsoft.graph.connectors.contracts.grpc.ConnectorInfoServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaRequest;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaResponse;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import microsoft.graph.connectors.contracts.grpc.RefreshAccessTokenRequest;
import microsoft.graph.connectors.contracts.grpc.RefreshAccessTokenResponse;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationResponse;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationResponse;

/**
 * Answers a request whose {@link AuthenticationData} holds no accepted secret
 * with {@link OperationResult#AuthenticationIssue}, before its handler runs.
 * The health service and {@code ConnectorInfoService}, whose requests are
 * empty, are called without a secret. A method whose request has no place for
 * one ends with UNAUTHENTICATED.
 */
final class AgentCheck implements ServerInterceptor {

    /** What a refused request is told; the agent shows it to the administrator. */
    static final String REFUSED = "the request holds no secret this connector accepts: choose Basic authentication"
            + " and enter the connector's secret as the password";

    private static final System.Logger LOG = System.getLogger(AgentCheck.class.getName());

    private final AdapterSettings settings;

    AgentCheck(AdapterSettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** The credentials of a request, and the response that carries a status to its caller. */
    private record Asked(AuthenticationData credentials, Function<OperationStatus, Message> answer) {
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
            ServerCallHandler<Q, R> next) {
        MethodDescriptor<Q, R> method = call.getMethodDescriptor();
        String service = method.getServiceName();
        if (HealthGrpc.SERVICE_NAME.equals(service) || ConnectorInfoServiceGrpc.SERVICE_NAME.equals(service)) {
            return next.startCall(call, headers);
        }
        if (!method.getType().clientSendsOneMessage()) {
            unauthenticated(call);
            return new ServerCall.Listener<>() {
            };
        }
        return new SimpleForwardingServerCallListener<>(next.startCall(call, headers)) {

            private boolean refused;

            @Override
            public void onMessage(Q request) {
                Optional<Asked> asked = asked(request);
                if (asked.isPresent() && settings.fromAgent(asked.get().credentials())) {
                    super.onMessage(request);
                    return;
                }
                refused = true;
                LOG.log(System.Logger.Level.WARNING, "{0} refused: no accepted secret", method.getFullMethodName());
                if (asked.isEmpty()) {
                    unauthenticated(call);
                    return;
                }
                call.sendHeaders(new Metadata());
                call.sendMessage(method.parseResponse(asked.get().answer()
                        .apply(OperationStatuses.of(OperationResult.AuthenticationIssue, REFUSED))
                        .toByteString().newInput()));
                call.close(Status.OK, new Metadata());
            }

            @Override
            public void onHalfClose() {
                if (!refused) {
                    super.onHalfClose();
                }
            }
        };
    }

    private static void unauthenticated(ServerCall<?, ?> call) {
        call.close(Status.UNAUTHENTICATED.withDescription(call.getMethodDescriptor().getFullMethodName()
                + " takes no secret, and this connector answers no request without one"), new Metadata());
    }

    private static Optional<Asked> asked(Object request) {
        return Optional.ofNullable(switch (request) {
            case ValidateAuthenticationRequest r -> new Asked(r.getAuthenticationData(),
                    status -> ValidateAuthenticationResponse.newBuilder().setStatus(status).build());
            case ValidateCustomConfigurationRequest r -> new Asked(r.getAuthenticationData(),
                    status -> ValidateCustomConfigurationResponse.newBuilder().setStatus(status).build());
            case GetDataSourceSchemaRequest r -> new Asked(r.getAuthenticationData(),
                    status -> GetDataSourceSchemaResponse.newBuilder().setStatus(status).build());
            case GetCrawlStreamRequest r -> new Asked(r.getAuthenticationData(),
                    status -> CrawlStreamBit.newBuilder().setStatus(status).build());
            case GetIncrementalCrawlStreamRequest r -> new Asked(r.getAuthenticationData(),
                    status -> IncrementalCrawlStreamBit.newBuilder().setStatus(status).build());
            case RefreshAccessTokenRequest r -> new Asked(r.getAuthenticationData(),
                    status -> RefreshAccessTokenResponse.newBuilder().setStatus(status).build());
            default -> null;
        });
    }
}
