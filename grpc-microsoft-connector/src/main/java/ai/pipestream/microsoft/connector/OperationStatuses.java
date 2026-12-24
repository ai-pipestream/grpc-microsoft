package ai.pipestream.microsoft.connector;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.Optional;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import microsoft.graph.connectors.contracts.grpc.RetryDetails;

/**
 * Maps the connector platform's gRPC statuses onto the GCA
 * {@link OperationStatus} vocabulary.
 */
public final class OperationStatuses {

    /** The core's reason for refusing a run while another covers its scope. */
    private static final String RUN_ACTIVE = "RUN_ACTIVE";
    /** How often and how far apart a crawl is tried again while another run covers the connection. */
    private static final int ACTIVE_RUN_RETRIES = 5;
    private static final int ACTIVE_RUN_PAUSE_MILLIS = 60_000;

    private OperationStatuses() {
    }

    /**
     * A successful {@link OperationStatus} with an empty message.
     *
     * @return success with no message
     */
    public static OperationStatus success() {
        return success("");
    }

    /**
     * A successful {@link OperationStatus} with {@code message}.
     *
     * @param message status message; {@code null} becomes empty
     * @return success
     */
    public static OperationStatus success(String message) {
        return OperationStatus.newBuilder()
                .setResult(OperationResult.Success)
                .setStatusMessage(message == null ? "" : message)
                .build();
    }

    /**
     * An {@link OperationStatus} with {@code result} and {@code message}.
     *
     * @param result GCA result code
     * @param message status message; {@code null} becomes empty
     * @return the status
     */
    public static OperationStatus of(OperationResult result, String message) {
        return OperationStatus.newBuilder()
                .setResult(result)
                .setStatusMessage(message == null ? "" : message)
                .build();
    }

    /**
     * Maps a thrown failure onto a GCA {@link OperationStatus}.
     *
     * @param t the failure
     * @return validation, auth, cancelled, or datasource error as appropriate
     */
    public static OperationStatus fromThrowable(Throwable t) {
        if (t instanceof IllegalArgumentException e) {
            return of(OperationResult.ValidationFailure, e.getMessage());
        }
        if (t instanceof StatusRuntimeException e) {
            if (activeRun(e).isPresent()) {
                return of(OperationResult.DatasourceError, e.getStatus().getDescription()).toBuilder()
                        .setRetryInfo(RetryDetails.newBuilder().setType(RetryDetails.RetryType.Standard)
                                .setNumberOfRetries(ACTIVE_RUN_RETRIES)
                                .setPauseBetweenRetriesInMilliseconds(ACTIVE_RUN_PAUSE_MILLIS))
                        .build();
            }
            return fromStatus(e.getStatus());
        }
        if (t instanceof InterruptedException e) {
            Thread.currentThread().interrupt();
            return of(OperationResult.Cancelled, e.getMessage());
        }
        return of(OperationResult.DatasourceError, String.valueOf(t.getMessage()));
    }

    /**
     * The run in progress that kept another one from starting.
     *
     * @param e what the core answered
     * @return the run's id; empty when the call failed for another reason
     */
    static Optional<String> activeRun(StatusRuntimeException e) {
        com.google.rpc.Status status = StatusProto.fromThrowable(e);
        if (status == null) {
            return Optional.empty();
        }
        for (Any detail : status.getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                try {
                    ErrorInfo info = detail.unpack(ErrorInfo.class);
                    if (info.getReason().equals(RUN_ACTIVE)) {
                        return Optional.of(info.getMetadataOrDefault("run_id", ""));
                    }
                } catch (InvalidProtocolBufferException broken) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Maps a gRPC {@link Status} onto a GCA {@link OperationStatus}.
     *
     * @param status the gRPC status
     * @return the mapped GCA status, with retry hints for network errors
     */
    public static OperationStatus fromStatus(Status status) {
        OperationResult result = switch (status.getCode()) {
            case UNAUTHENTICATED, PERMISSION_DENIED -> OperationResult.AuthenticationIssue;
            case INVALID_ARGUMENT, FAILED_PRECONDITION, OUT_OF_RANGE ->
                    OperationResult.ValidationFailure;
            case UNAVAILABLE -> OperationResult.NetworkError;
            case CANCELLED -> OperationResult.Cancelled;
            case DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED -> OperationResult.DatasourceError;
            default -> OperationResult.DatasourceError;
        };
        OperationStatus.Builder builder = OperationStatus.newBuilder()
                .setResult(result)
                .setStatusMessage(status.getDescription() == null ? status.getCode().name()
                        : status.getDescription());
        if (result == OperationResult.NetworkError || status.getCode() == Status.Code.RESOURCE_EXHAUSTED) {
            builder.setRetryInfo(RetryDetails.newBuilder()
                    .setType(RetryDetails.RetryType.Standard)
                    .setNumberOfRetries(3)
                    .setPauseBetweenRetriesInMilliseconds(2_000));
        }
        return builder.build();
    }
}
