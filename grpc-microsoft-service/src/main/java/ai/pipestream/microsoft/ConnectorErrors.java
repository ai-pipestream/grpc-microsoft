package ai.pipestream.microsoft;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.rpc.ErrorInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.Map;

/**
 * The failures of the connector platform's {@code ConnectorService}: gRPC
 * statuses that carry a {@code google.rpc.ErrorInfo} with one of the
 * contract's reasons where the contract names one.
 */
final class ConnectorErrors {

    /** Domain of every {@code ErrorInfo} reason of the contract. */
    static final String DOMAIN = "integration.pipestream.ai";
    /** Reason of credentials Entra or Graph rejected. */
    static final String UPSTREAM_UNAUTHENTICATED = "UPSTREAM_UNAUTHENTICATED";
    /** Reason of a request Graph throttled. */
    static final String RATE_LIMITED = "RATE_LIMITED";
    /** Reason of a cursor the source no longer accepts. */
    static final String CURSOR_EXPIRED = "CURSOR_EXPIRED";
    /** Reason of content larger than the caller's ceiling. */
    static final String CONTENT_TOO_LARGE = "CONTENT_TOO_LARGE";
    /** Reason of a revision that cannot be read any more. */
    static final String CONTENT_UNAVAILABLE = "CONTENT_UNAVAILABLE";
    /** Reason of a custom action the connector does not declare. */
    static final String ACTION_UNSUPPORTED = "ACTION_UNSUPPORTED";
    /** Reason of a write whose expected revision is not the current one. */
    static final String WRITE_CONFLICT = "WRITE_CONFLICT";
    /** Reason of a write the connector does not make for the kind. */
    static final String WRITE_UNSUPPORTED = "WRITE_UNSUPPORTED";
    /** Reason of a patch whose type or values are refused. */
    static final String WRITE_INVALID_PATCH = "WRITE_INVALID_PATCH";
    /** Reason of a target or parent that does not exist. */
    static final String WRITE_TARGET_MISSING = "WRITE_TARGET_MISSING";

    private ConnectorErrors() {
    }

    /**
     * Maps a failure of a call. A status a handler built is kept as it is.
     * Credentials Entra refuses and a 401 of Graph are UNAUTHENTICATED with
     * UPSTREAM_UNAUTHENTICATED; a 429 of Graph is RESOURCE_EXHAUSTED with
     * RATE_LIMITED and the wait Graph named; a record that cannot be mapped is
     * INTERNAL; an object Graph does not serve yet is UNAVAILABLE; everything else maps as the connector's own service maps it.
     *
     * @param failure what the handler threw
     * @return the status to end the call with
     */
    static StatusRuntimeException of(Throwable failure) {
        if (failure instanceof StatusRuntimeException status) {
            return status;
        }
        if (failure instanceof UnmappedRecordException) {
            return Status.INTERNAL.withDescription(failure.getMessage()).asRuntimeException();
        }
        if (failure instanceof DirectorySweep.NotServedYetException) {
            return Status.UNAVAILABLE.withDescription(failure.getMessage()).asRuntimeException();
        }
        GraphAuth.RejectedCredentialsException rejected = rejected(failure);
        if (rejected != null) {
            return StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                    .setCode(Status.Code.UNAUTHENTICATED.value())
                    .setMessage(String.valueOf(rejected.getMessage()))
                    .addDetails(reason(UPSTREAM_UNAUTHENTICATED))
                    .build());
        }
        StatusRuntimeException mapped = GraphErrors.toException(failure);
        int http = httpStatus(failure);
        String reason = http == 401 ? UPSTREAM_UNAUTHENTICATED : http == 429 ? RATE_LIMITED : "";
        if (reason.isEmpty()) {
            return mapped;
        }
        com.google.rpc.Status detailed = StatusProto.fromThrowable(mapped);
        com.google.rpc.Status.Builder builder = detailed == null
                ? com.google.rpc.Status.newBuilder().setCode(mapped.getStatus().getCode().value())
                        .setMessage(String.valueOf(mapped.getStatus().getDescription()))
                : detailed.toBuilder();
        return StatusProto.toStatusRuntimeException(builder.addDetails(reason(reason)).build());
    }

    /**
     * A status with one of the contract's reasons.
     *
     * @param code the gRPC code
     * @param reason the {@code ErrorInfo} reason
     * @param message the description
     * @param metadata the {@code ErrorInfo} metadata
     * @return the status as an exception
     */
    static StatusRuntimeException status(Status.Code code, String reason, String message,
            Map<String, String> metadata) {
        return StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                .setCode(code.value())
                .setMessage(message)
                .addDetails(Any.pack(ErrorInfo.newBuilder().setReason(reason).setDomain(DOMAIN)
                        .putAllMetadata(metadata).build()))
                .build());
    }

    /**
     * Content above the caller's {@code max_bytes}.
     *
     * @param message what is too large
     * @return FAILED_PRECONDITION with CONTENT_TOO_LARGE
     */
    static StatusRuntimeException contentTooLarge(String message) {
        return status(Status.Code.FAILED_PRECONDITION, CONTENT_TOO_LARGE, message, Map.of());
    }

    /**
     * A revision that is not the entity's current one.
     *
     * @param message which revision
     * @return FAILED_PRECONDITION with CONTENT_UNAVAILABLE
     */
    static StatusRuntimeException contentUnavailable(String message) {
        return status(Status.Code.FAILED_PRECONDITION, CONTENT_UNAVAILABLE, message, Map.of());
    }

    /**
     * An argument the request got wrong.
     *
     * @param message what is wrong
     * @return INVALID_ARGUMENT
     */
    static StatusRuntimeException invalid(String message) {
        return Status.INVALID_ARGUMENT.withDescription(message).asRuntimeException();
    }

    /**
     * Unpacks a connector-owned message the caller sent as {@code Any}.
     *
     * @param <T> the message type
     * @param any the packed value
     * @param type the expected type
     * @param field the request field, for the error
     * @return the message
     */
    static <T extends Message> T unpack(Any any, Class<T> type, String field) {
        if (!any.is(type)) {
            throw invalid(field + " must be a " + type.getSimpleName() + " of this connector, not "
                    + any.getTypeUrl());
        }
        try {
            return any.unpack(type);
        } catch (InvalidProtocolBufferException e) {
            throw invalid(field + " does not parse as " + type.getSimpleName());
        }
    }

    private static Any reason(String reason) {
        return Any.pack(ErrorInfo.newBuilder().setReason(reason).setDomain(DOMAIN).build());
    }

    private static GraphAuth.RejectedCredentialsException rejected(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof GraphAuth.RejectedCredentialsException rejected) {
                return rejected;
            }
        }
        return null;
    }

    private static int httpStatus(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof GraphClient.GraphApiException graph) {
                return graph.status();
            }
        }
        return 0;
    }
}
