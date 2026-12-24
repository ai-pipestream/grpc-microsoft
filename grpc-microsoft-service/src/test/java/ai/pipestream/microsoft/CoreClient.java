package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.FetchEntityRequest;
import ai.pipestream.integration.v1.GetCheckpointRequest;
import ai.pipestream.integration.v1.GetCheckpointResponse;
import ai.pipestream.integration.v1.GetRunRequest;
import ai.pipestream.integration.v1.InvokeEntityActionRequest;
import ai.pipestream.integration.v1.LedgerServiceGrpc;
import ai.pipestream.integration.v1.ListAssetsRequest;
import ai.pipestream.integration.v1.ListAssetsResponse;
import ai.pipestream.integration.v1.ProbeConnectionRequest;
import ai.pipestream.integration.v1.Run;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.StartWatchRequest;
import ai.pipestream.integration.v1.WatchRunRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import ai.pipestream.integration.v1.WriteReceipt;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Runs and reads one saved connection of a core. */
class CoreClient {

    /** A finished run and the entities it reported errors for. */
    record Finished(Run run, List<EntityError> errors) {
    }

    private final ManagedChannel channel;
    private final String connection;

    /**
     * Creates a client.
     *
     * @param channel the core; not closed
     * @param connection the id of the saved connection
     */
    CoreClient(ManagedChannel channel, String connection) {
        this.channel = channel;
        this.connection = connection;
    }

    /** Runs one Extract to its end; {@code request} needs no connection. */
    Finished extract(StartExtractRequest request) {
        String id = start(request);
        List<EntityError> errors = log(id).stream().filter(frame -> frame.getConnector().hasEntityError())
                .map(frame -> frame.getConnector().getEntityError()).toList();
        return new Finished(run(id), errors);
    }

    /** Starts an Extract; {@code request} needs no connection. Returns the id of the run. */
    String start(StartExtractRequest request) {
        return EntityServiceGrpc.newBlockingStub(channel).startExtract(request.toBuilder().setConnectionId(connection)
                .build()).getRun().getRunId();
    }

    /** Whether the core reaches the connector and the connector the site. */
    boolean probe() {
        try {
            return EntityServiceGrpc.newBlockingStub(channel).probeConnection(ProbeConnectionRequest.newBuilder()
                    .setConnectionId(connection).build()).getResult().getOk();
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.UNAVAILABLE) {
                return false;
            }
            throw e;
        }
    }

    /** A run as it stands. */
    Run run(String id) {
        return EntityServiceGrpc.newBlockingStub(channel).getRun(GetRunRequest.newBuilder().setRunId(id).build())
                .getRun();
    }

    /** The log of a run up to its end. */
    List<WatchRunResponse> log(String id) {
        List<WatchRunResponse> log = new ArrayList<>();
        EntityServiceGrpc.newBlockingStub(channel).watchRun(WatchRunRequest.newBuilder().setRunId(id).build())
                .forEachRemaining(log::add);
        return log;
    }

    /** Starts a watch run; {@code request} needs no connection. */
    WatchedPasses watch(StartWatchRequest request) {
        return new WatchedPasses(channel, request.toBuilder().setConnectionId(connection).build());
    }

    /**
     * Runs a custom action that names no entity.
     *
     * @param action its id
     * @param request its request
     * @return the receipt of each entity it wrote
     */
    List<WriteReceipt> invoke(String action, Message request) {
        List<WriteReceipt> receipts = new ArrayList<>();
        EntityServiceGrpc.newBlockingStub(channel).invokeEntityAction(InvokeEntityActionRequest.newBuilder()
                .setConnectionId(connection).setCustomActionId(action).setRequest(Any.pack(request)).build())
                .forEachRemaining(frame -> {
                    if (frame.hasReceipt()) {
                        receipts.add(frame.getReceipt());
                    }
                });
        return receipts;
    }

    /** One entity as the connector reads it now. */
    Entity fetch(EntityRef ref) {
        return EntityServiceGrpc.newBlockingStub(channel).fetchEntity(FetchEntityRequest.newBuilder().setRef(ref)
                .build()).next().getFrame().getEntity();
    }

    /** The cursors of the connection's checkpoint. */
    List<ScopeCursor> cursors() {
        LedgerServiceGrpc.LedgerServiceBlockingStub ledger = LedgerServiceGrpc.newBlockingStub(channel);
        List<ScopeCursor> cursors = new ArrayList<>();
        GetCheckpointRequest.Builder request = GetCheckpointRequest.newBuilder().setConnectionId(connection);
        GetCheckpointResponse page;
        do {
            page = ledger.getCheckpoint(request.build());
            cursors.addAll(page.getCheckpoint().getCursorsList());
            request.setPageToken(page.getNextPageToken());
        } while (!page.getNextPageToken().isEmpty());
        return cursors;
    }

    /** The rows of the ledger, by kind and native id. */
    Map<String, Asset> assets() {
        LedgerServiceGrpc.LedgerServiceBlockingStub ledger = LedgerServiceGrpc.newBlockingStub(channel);
        Map<String, Asset> assets = new LinkedHashMap<>();
        ListAssetsRequest.Builder request = ListAssetsRequest.newBuilder().setConnectionId(connection);
        ListAssetsResponse page;
        do {
            page = ledger.listAssets(request.build());
            page.getAssetsList().forEach(asset -> assets.put(asset.getRef().getKind() + ":"
                    + asset.getRef().getNativeId(), asset));
            request.setPageToken(page.getNextPageToken());
        } while (!page.getNextPageToken().isEmpty());
        return assets;
    }
}
