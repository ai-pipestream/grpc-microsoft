package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.WatchOpen;
import ai.pipestream.server.WatchSource;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * What one WatchChanges call of the connector platform watches: an Extract
 * pass of the connection, from the cursors of the pass before. The stream
 * itself is grpc-integration's {@code WatchStream}.
 */
final class MicrosoftWatch implements WatchSource {

    /** Wait between passes when the caller names none. */
    static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMinutes(15);

    /** Runs one Extract pass of the connection. */
    @FunctionalInterface
    interface Extraction {

        /**
         * Runs one pass.
         *
         * @param request the pass, with the cursors it starts from
         * @param send takes every event of the pass
         * @param cancelled true once the pass should stop
         * @throws Exception when the pass fails
         */
        void run(ExtractRequest request, Consumer<ExtractEvent> send, BooleanSupplier cancelled) throws Exception;
    }

    private final ExtractRequest pass;
    private final Extraction extraction;

    /**
     * Prepares the watch of an open.
     *
     * @param open the open frame of the call
     * @param extraction runs the passes
     */
    MicrosoftWatch(WatchOpen open, Extraction extraction) {
        this.pass = passRequest(open);
        this.extraction = extraction;
    }

    /**
     * The Extract request each pass of an open runs, without cursors.
     *
     * @param open the open frame
     * @return the request
     */
    static ExtractRequest passRequest(WatchOpen open) {
        ExtractRequest.Builder request = ExtractRequest.newBuilder()
                .setConnection(open.getConnection())
                .addAllScope(open.getScopeList())
                .addAllKinds(open.getKindsList())
                .setMetadataOnly(open.getMetadataOnly())
                .setRunId(open.getRunId())
                .setIncludeSecurity(open.getIncludeSecurity())
                .setOnExpiredCursor(open.getOnExpiredCursor());
        if (open.hasOptions()) {
            request.setOptions(open.getOptions());
        }
        return request.build();
    }

    @Override
    public PassCompleted pass(List<ScopeCursor> since, Trigger trigger, Consumer<ExtractEvent> send,
            BooleanSupplier ended) throws Exception {
        PassCompleted[] completed = new PassCompleted[1];
        extraction.run(pass.toBuilder().addAllSince(since).build(), event -> {
            if (event.hasPassCompleted()) {
                completed[0] = event.getPassCompleted();
            } else {
                send.accept(event);
            }
        }, ended);
        if (completed[0] == null) {
            throw new IllegalStateException("the pass ended without its pass_completed");
        }
        return completed[0];
    }
}
