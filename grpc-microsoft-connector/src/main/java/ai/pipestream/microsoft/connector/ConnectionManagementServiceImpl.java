package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.ConnectorRegistration;
import ai.pipestream.integration.v1.DiscoverEntitiesRequest;
import ai.pipestream.integration.v1.DiscoverEntitiesResponse;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.ListConnectorsRequest;
import ai.pipestream.integration.v1.ProbeConnectionRequest;
import ai.pipestream.integration.v1.ProbeResponse;
import ai.pipestream.microsoft.v1.DiscoverOptions;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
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
 * is checked by probing the catalog connection it names and looking for the
 * folder it names. The schema is the drive-item property list.
 *
 * <p>The agent waits 30 seconds for an answer, and the administrator cannot
 * change the custom configuration once the connection exists.
 */
public final class ConnectionManagementServiceImpl
        extends ConnectionManagementServiceGrpc.ConnectionManagementServiceImplBase {

    /** The connector id the core registers the Microsoft connector under. */
    static final String MICROSOFT = "microsoft";
    /** How long the sites of a connection are searched for a folder. */
    private static final long FOLDER_SECONDS = 20;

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
            ConnectorCustomConfig config = settings.configuration(request.getCustomConfiguration());
            config.requireConnectionId();
            status = withChannel(channel -> check(IntegrationClients.entities(channel), config));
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

    /** Probes the connection a configuration names, then looks for its folder. */
    private static OperationStatus check(EntityServiceGrpc.EntityServiceBlockingStub entities,
            ConnectorCustomConfig config) {
        String connection = "connection " + config.connectionId();
        ProbeResponse probe = entities.probeConnection(ProbeConnectionRequest.newBuilder()
                .setConnectionId(config.connectionId()).build()).getResult();
        if (!probe.getOk()) {
            return OperationStatuses.of(OperationResult.ValidationFailure,
                    connection + " failed its probe: " + probe.getErrorMessage());
        }
        String signedIn = connection + " signs in as " + probe.getIdentity();
        if (config.wholeDrives()) {
            return OperationStatuses.success(signedIn);
        }
        try {
            return holdsFolder(entities.withDeadlineAfter(FOLDER_SECONDS, TimeUnit.SECONDS), config)
                    ? OperationStatuses.success(signedIn + " and has the folder " + config.folderPath())
                    : OperationStatuses.of(OperationResult.ValidationFailure, "no document library of " + connection
                            + " has the folder " + config.folderPath());
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != Status.Code.DEADLINE_EXCEEDED) {
                throw e;
            }
            return OperationStatuses.success(signedIn + "; its sites were not searched for the folder "
                    + config.folderPath() + " in " + FOLDER_SECONDS + " seconds");
        }
    }

    /** Whether a document library the connection covers has the configured folder. */
    private static boolean holdsFolder(EntityServiceGrpc.EntityServiceBlockingStub entities,
            ConnectorCustomConfig config) {
        Any options = Any.pack(DiscoverOptions.newBuilder().setFolderPath(config.folderPath()).build());
        Context.CancellableContext search = Context.current().withCancellation();
        Context previous = search.attach();
        try {
            Iterator<DiscoverEntitiesResponse> sites = entities.discoverEntities(DiscoverEntitiesRequest.newBuilder()
                    .setConnectionId(config.connectionId()).build());
            while (sites.hasNext()) {
                DiscoverEntitiesResponse site = sites.next();
                if (!site.hasEntity()) {
                    continue;
                }
                Iterator<DiscoverEntitiesResponse> drives = entities.discoverEntities(
                        DiscoverEntitiesRequest.newBuilder().setConnectionId(config.connectionId()).addKinds("drive")
                                .setParent(site.getEntity().getRef()).setLimit(1).setOptions(options).build());
                while (drives.hasNext()) {
                    if (drives.next().hasEntity()) {
                        return true;
                    }
                }
            }
            return false;
        } finally {
            search.detach(previous);
            search.cancel(null);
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
