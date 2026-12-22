package ai.pipestream.microsoft;

import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;

/** Tells a failure to read one entity from a failure that every other read of the pass meets too. */
final class ReadFailures {

    private ReadFailures() {
    }

    /**
     * Whether a failed read ends the pass. It does when it is about the
     * connection or its load and not about what was read: credentials, a
     * 401, a 429 or 503 the request budget no longer waits for, no
     * connection to the server, a delta link the pass must not replace, and
     * a caller that went away.
     *
     * @param failure what the read threw, after the retries of {@link GraphClient}
     * @return false when the pass goes on without the entity
     */
    static boolean endsPass(Exception failure) {
        return switch (failure) {
            case GraphClient.GraphApiException graph ->
                    graph.status() == 401 || graph.status() == 429 || graph.status() == 503;
            case MicrosoftCrawler.ExpiredDeltaLinkException expired -> true;
            case GraphAuth.RejectedCredentialsException rejected -> true;
            case ConnectException refused -> true;
            case HttpConnectTimeoutException silent -> true;
            case UnknownHostException unknown -> true;
            case IOException read -> false;
            case UnmappedRecordException unmapped -> false;
            case StatusRuntimeException status -> true;
            case UncheckedIOException token -> true;
            // A token that could not be had surfaces as a RuntimeException around its cause.
            case RuntimeException other -> other.getCause() instanceof IOException
                    || other.getCause() instanceof InterruptedException;
            default -> true;
        };
    }
}
