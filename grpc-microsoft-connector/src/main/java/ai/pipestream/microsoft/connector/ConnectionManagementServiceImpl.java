package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.ConnectorRegistration;
import ai.pipestream.integration.v1.ListConnectorsRequest;
import ai.pipestream.integration.v1.ProbeConnectionRequest;
import ai.pipestream.integration.v1.ProbeResponse;
import ai.pipestream.server.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.function.Function;
import microsoft.graph.connectors.contracts.grpc.ConnectionManagementServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaRequest;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaResponse;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationResponse;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationResponse;

/**
 * GCA connection-creation APIs. Authentication checks that the connector
 * platform's core serves the Microsoft connector; the custom configuration
 * is checked by probing the catalog connection it names. The schema is the
 * drive-item property list.
 */
public final class ConnectionManagementServiceImpl
        extends ConnectionManagementServiceGrpc.ConnectionManagementServiceImplBase {

    /** The connector id the core registers the Microsoft connector under. */
    static final String MICROSOFT = "microsoft";

    private final GrpcTransport transport;
    private final AdapterSettings settings;

    /**
     * Creates the GCA service implementation.
     *
     * @param transport builds the channels to the core
     * @param settings names the core and the connections a configuration may name
     */
    public ConnectionManagementServiceImpl(GrpcTransport transport, AdapterSettings settings) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    @Override
    public void validateAuthentication(ValidateAuthenticationRequest request,
            StreamObserver<ValidateAuthenticationResponse> observer) {
        try {
            boolean served = withChannel(channel -> IntegrationClients.catalog(channel)
                    .listConnectors(ListConnectorsRequest.getDefaultInstance()).getConnectorsList().stream()
                    .map(ConnectorRegistration::getConnector)
                    .anyMatch(connector -> connector.getConnectorId().equals(MICROSOFT)));
            observer.onNext(ValidateAuthenticationResponse.newBuilder()
                    .setStatus(served
                            ? OperationStatuses.success("the connector platform at " + settings.coreTarget()
                                    + " serves the Microsoft connector")
                            : OperationStatuses.of(OperationResult.AuthenticationIssue,
                                    "the connector platform at " + settings.coreTarget()
                                            + " has no Microsoft connector registered"))
                    .build());
            observer.onCompleted();
        } catch (Throwable t) {
            observer.onNext(ValidateAuthenticationResponse.newBuilder()
                    .setStatus(OperationStatuses.fromThrowable(t))
                    .build());
            observer.onCompleted();
        }
    }

    @Override
    public void validateCustomConfiguration(ValidateCustomConfigurationRequest request,
            StreamObserver<ValidateCustomConfigurationResponse> observer) {
        OperationStatus status;
        try {
            String connectionId = settings.configuration(request.getCustomConfiguration()).requireConnectionId();
            ProbeResponse probe = withChannel(channel -> IntegrationClients.entities(channel)
                    .probeConnection(ProbeConnectionRequest.newBuilder().setConnectionId(connectionId).build())
                    .getResult());
            status = probe.getOk()
                    ? OperationStatuses.success("connection " + connectionId + " signs in as " + probe.getIdentity())
                    : OperationStatuses.of(OperationResult.ValidationFailure,
                            "connection " + connectionId + " failed its probe: " + probe.getErrorMessage());
        } catch (IllegalArgumentException e) {
            status = OperationStatuses.of(OperationResult.ValidationFailure, e.getMessage());
        } catch (Throwable t) {
            status = OperationStatuses.fromThrowable(t);
        }
        observer.onNext(ValidateCustomConfigurationResponse.newBuilder().setStatus(status).build());
        observer.onCompleted();
    }

    @Override
    public void getDataSourceSchema(GetDataSourceSchemaRequest request,
            StreamObserver<GetDataSourceSchemaResponse> observer) {
        try {
            settings.configuration(request.getCustomConfiguration());
            observer.onNext(GetDataSourceSchemaResponse.newBuilder()
                    .setStatus(OperationStatuses.success())
                    .setDataSourceSchema(DataSourceSchemas.driveItem())
                    .build());
            observer.onCompleted();
        } catch (Throwable t) {
            observer.onNext(GetDataSourceSchemaResponse.newBuilder()
                    .setStatus(OperationStatuses.fromThrowable(t))
                    .build());
            observer.onCompleted();
        }
    }

    private <T> T withChannel(Function<ManagedChannel, T> call) {
        ManagedChannel channel = IntegrationClients.channel(transport, settings);
        try {
            return call.apply(channel);
        } finally {
            IntegrationClients.shutdown(channel);
        }
    }
}
