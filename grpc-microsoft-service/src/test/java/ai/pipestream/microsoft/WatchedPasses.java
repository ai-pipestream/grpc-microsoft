package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.CancelRunRequest;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.PassRecorded;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.StartWatchRequest;
import ai.pipestream.integration.v1.WatchRunRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import io.grpc.ManagedChannel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A watch run of the core, read pass by pass. Closing it cancels the run. */
final class WatchedPasses implements AutoCloseable {

    /** The longest a watch of a test lasts. */
    private static final long MINUTES = 20;

    /**
     * A recorded pass.
     *
     * @param recorded what the core recorded of it
     * @param markers its scope markers, in order
     * @param errors what the connector could not read
     */
    record Pass(PassRecorded recorded, List<ScopeCompleted> markers, List<EntityError> errors) {
    }

    private final EntityServiceGrpc.EntityServiceBlockingStub entities;
    private final String runId;
    private final Iterator<WatchRunResponse> frames;

    /**
     * Starts a watch run.
     *
     * @param channel the core; not closed
     * @param request what to watch
     */
    WatchedPasses(ManagedChannel channel, StartWatchRequest request) {
        entities = EntityServiceGrpc.newBlockingStub(channel);
        runId = entities.startWatch(request).getRun().getRunId();
        frames = entities.withDeadlineAfter(MINUTES, TimeUnit.MINUTES)
                .watchRun(WatchRunRequest.newBuilder().setRunId(runId).build());
    }

    /** Waits until the core has recorded the next pass. */
    Pass next() {
        List<ScopeCompleted> markers = new ArrayList<>();
        List<EntityError> errors = new ArrayList<>();
        while (true) {
            WatchRunResponse frame = frames.next();
            switch (frame.getEventCase()) {
                case PASS_RECORDED -> {
                    return new Pass(frame.getPassRecorded(), markers, errors);
                }
                case COMPLETED -> throw new AssertionError("the watch run ended: " + frame.getCompleted());
                case CONNECTOR -> {
                    if (frame.getConnector().hasScopeCompleted()) {
                        markers.add(frame.getConnector().getScopeCompleted());
                    } else if (frame.getConnector().hasEntityError()) {
                        errors.add(frame.getConnector().getEntityError());
                    }
                }
                default -> {
                }
            }
        }
    }

    @Override
    public void close() {
        entities.cancelRun(CancelRunRequest.newBuilder().setRunId(runId).build());
    }
}
