package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.Checkpoint;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.EntityRevision;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.ExtractCompleted;
import ai.pipestream.integration.v1.GetRunRequest;
import ai.pipestream.integration.v1.ReadContentRequest;
import ai.pipestream.integration.v1.ReadContentResponse;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.WatchRunRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlItem;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlItem;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * GCA crawl streams: one Extract run of the catalog connection through the
 * connector platform's core, its drive item changes mapped onto
 * {@link CrawlItem} / {@link IncrementalCrawlItem}.
 *
 * <p>Checkpoint {@code customMarkerData} is only ever the cursors a run ended
 * with (or empty), those it was started with and those of its scope markers.
 * The last bit with an item and the closing bit carry the cursors the run
 * ended with ({@link ItemBits}); every bit before them repeats the marker the
 * request carried. So a crawl resumed from any checkpoint has cursors a run
 * issued. A crawl without items leaves the agent with the checkpoint it had.
 *
 * <p>An incremental crawl hands the stored cursors back as
 * {@code StartExtractRequest.since}, which makes the run a delta pass: only
 * changes since then, deletes included. With no stored marker it is a full
 * pass, which carries no deletes. A full crawl never sends cursors; GCA
 * works out its deletes from what the crawl did not return.
 *
 * <p>A crawl asked for while a run answers the same request follows that
 * run. While a run with another request covers the connection, a full crawl
 * ends with {@link OperationResult#DatasourceError} and asks to be tried
 * again.
 *
 * <p>A run that does not end completed fails the crawl with an error status
 * and no new checkpoint. A run that ends completed but could not read some
 * entities ends an incremental crawl with {@link OperationResult#PartialSuccess}
 * and a full crawl with {@link OperationResult#DatasourceError}, both with the
 * run's cursors: GCA deletes what a successful full crawl did not return, and
 * takes that error for a passing one.
 *
 * <p>The run reads SharePoint's permissions too, and every item carries the
 * list of who may read it ({@link AccessLists}). An incremental crawl also
 * returns the items whose readers changed since. An item whose permissions
 * could not be read in full grants nothing for what was not read, and its
 * bit reports {@link OperationResult#PartialSuccess} with what that is.
 *
 * <p>When the connection asks for content, an item whose file content is
 * not on it (not text, too large, not read, not decodable) is still emitted
 * with its properties, and its bit reports {@link OperationResult#PartialSuccess}
 * with the reason. The last bit of the crawl counts those items, and those
 * whose readers are not known in full.
 */
public final class ConnectorCrawlerServiceImpl
        extends ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceImplBase {

    private static final System.Logger LOG =
            System.getLogger(ConnectorCrawlerServiceImpl.class.getName());

    /** Why a crawl whose run sent no terminal frame fails. */
    static final String NO_COMPLETION = "the Extract run ended without its completion frame";

    /** The most bytes of a message the agent takes: gRPC's default, and GCA's ceiling for an item. */
    static final int MESSAGE_BYTES = 4 * 1024 * 1024;
    /** What a status and the rest of a checkpoint may take of a message. */
    static final int STATUS_BYTES = 64 * 1024;
    /** The most bytes of a marker, which every message of the next crawl carries beside its item. */
    static final int MARKER_BYTES = 3 * 1024 * 1024;
    /** What a checkpoint takes of a message beside its marker. */
    static final int CHECKPOINT_BYTES = 64;
    /** How many permissions that were not read a status names. */
    private static final int NAMED_UNKNOWN = 5;
    /** How many entities a run could not read a status names. */
    private static final int NAMED_UNREAD = 3;

    private final GrpcTransport transport;
    private final AdapterSettings settings;

    /**
     * Creates the GCA service implementation.
     *
     * @param transport builds the channels to the core
     * @param settings names the core and the connections a crawl may read
     */
    public ConnectorCrawlerServiceImpl(GrpcTransport transport, AdapterSettings settings) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Takes one mapped change of a run. */
    @FunctionalInterface
    private interface Items {
        /**
         * Takes a change.
         *
         * @param change the change
         * @param content reads the bytes of a drive item
         * @param access who may read the items of the run
         * @return the item that was sent; empty when the change is of none
         */
        Optional<? extends CrawlItemMapper.Mapped<?>> accept(Change change, ContentReader content, AccessLists access);
    }

    /** Reads the bytes of a drive item a change carries. */
    @FunctionalInterface
    private interface ContentReader {
        /**
         * Reads the item's bytes when the crawl wants them.
         *
         * @param change the change that carries the item
         * @param item the item
         * @return the bytes; empty when they are not wanted or could not be read
         */
        Optional<ByteString> read(Change change, DriveItem item);
    }

    /**
     * The end of a run.
     *
     * @param emitted the items sent
     * @param withoutContent those whose content was left out
     * @param withoutReaders those whose readers are not known in full
     * @param unread how many entities the run could not read
     * @param named the first of those, with the reason
     * @param marker the marker of its cursors
     */
    private record Crawled(int emitted, int withoutContent, int withoutReaders, int unread, List<String> named,
            String marker) {

        /** What the last bit of the crawl says. */
        String summary() {
            return "emitted " + emitted
                    + (withoutContent == 0 ? "" : ", content not sent for " + withoutContent)
                    + (withoutReaders == 0 ? "" : ", readers not known in full for " + withoutReaders)
                    + (unread == 0 ? "" : ", " + unread + " could not be read"
                            + (named.isEmpty() ? "" : ": " + String.join("; ", named))
                            + (named.isEmpty() || unread <= named.size() ? ""
                                    : " and " + (unread - named.size()) + " more"));
        }

        /** Success, or {@code incomplete} when the run could not read everything. */
        OperationStatus status(OperationResult incomplete) {
            return unread == 0 ? OperationStatuses.success(summary()) : OperationStatuses.of(incomplete, summary());
        }
    }

    @Override
    public void getCrawlStream(GetCrawlStreamRequest request,
            StreamObserver<CrawlStreamBit> observer) {
        String stored = request.getCrawlProgressMarker().getCustomMarkerData();
        ItemBits<CrawlStreamBit> bits = new ItemBits<>(stored,
                (bit, checkpoint) -> bit.toBuilder().setCrawlProgressMarker(checkpoint).build(), observer::onNext);
        try {
            ConnectorCustomConfig config = settings.configuration(request.getCustomConfiguration());
            CrawlItemMapper.Asked asked = asked(config, stored);
            Crawled crawled = crawl(config, List.of(), (change, content, access) -> {
                Optional<CrawlItemMapper.Mapped<CrawlItem>> mapped = CrawlItemMapper.driveItem(change)
                        .map(item -> CrawlItemMapper.toCrawlItem(item, content.read(change, item), asked,
                                access.of(change.getEntity())));
                mapped.ifPresent(sent -> bits.add(sent.item().getItemId(), CrawlStreamBit.newBuilder()
                        .setStatus(itemStatus(sent.item().getItemId(), sent))
                        .setCrawlItem(sent.item())
                        .build()));
                return mapped;
            });
            finish(bits, crawled);
            observer.onNext(CrawlStreamBit.newBuilder()
                    .setStatus(crawled.status(OperationResult.DatasourceError))
                    .setCrawlProgressMarker(checkpoint(crawled.emitted(), crawled.marker()))
                    .build());
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "GetCrawlStream failed: {0}", t.toString());
            bits.flush();
            observer.onNext(CrawlStreamBit.newBuilder()
                    .setStatus(OperationStatuses.fromThrowable(t))
                    .build());
        }
        observer.onCompleted();
    }

    @Override
    public void getIncrementalCrawlStream(GetIncrementalCrawlStreamRequest request,
            StreamObserver<IncrementalCrawlStreamBit> observer) {
        String stored = request.getCrawlProgressMarker().getCustomMarkerData();
        ConnectorCustomConfig config;
        List<ScopeCursor> since;
        try {
            config = settings.configuration(request.getCustomConfiguration());
            since = cursors(stored);
        } catch (Throwable t) {
            observer.onNext(IncrementalCrawlStreamBit.newBuilder()
                    .setStatus(OperationStatuses.fromThrowable(t))
                    .build());
            observer.onCompleted();
            return;
        }
        ItemBits<IncrementalCrawlStreamBit> bits = new ItemBits<>(stored,
                (bit, checkpoint) -> bit.toBuilder().setCrawlProgressMarker(checkpoint).build(), observer::onNext);
        try {
            CrawlItemMapper.Asked asked = asked(config, stored);
            Crawled crawled = crawl(config, since, (change, content, access) -> {
                Optional<CrawlItemMapper.Mapped<IncrementalCrawlItem>> mapped = CrawlItemMapper.deletedItem(change)
                        .map(item -> new CrawlItemMapper.Mapped<>(item, Optional.empty(), List.of()))
                        .or(() -> CrawlItemMapper.driveItem(change).map(item -> CrawlItemMapper.toIncrementalCrawlItem(
                                item, content.read(change, item), asked, access.of(change.getEntity()))));
                mapped.ifPresent(sent -> bits.add(sent.item().getItemId(), IncrementalCrawlStreamBit.newBuilder()
                        .setStatus(itemStatus(sent.item().getItemId(), sent))
                        .setCrawlItem(sent.item())
                        .build()));
                return mapped;
            });
            finish(bits, crawled);
            observer.onNext(IncrementalCrawlStreamBit.newBuilder()
                    .setStatus(crawled.status(OperationResult.PartialSuccess))
                    .setCrawlProgressMarker(checkpoint(crawled.emitted(), crawled.marker()))
                    .build());
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "GetIncrementalCrawlStream failed: {0}", t.toString());
            bits.flush();
            observer.onNext(IncrementalCrawlStreamBit.newBuilder()
                    .setStatus(OperationStatuses.of(OperationResult.DatasourceError, t.getMessage()))
                    .build());
        }
        observer.onCompleted();
    }

    /** Sends the item kept back with the checkpoint of the run. */
    private static void finish(ItemBits<?> bits, Crawled crawled) {
        if (!bits.finish(crawled.marker())) {
            LOG.log(System.Logger.Level.WARNING, "the checkpoint of the crawl, {0} bytes, does not fit beside its "
                    + "smallest item: the next crawl starts from the one before", crawled.marker().length());
        }
    }

    /** What a crawl puts on its items, beside a checkpoint that holds {@code stored}. */
    private static CrawlItemMapper.Asked asked(ConnectorCustomConfig config, String stored) {
        return new CrawlItemMapper.Asked(config.includeContent(), MESSAGE_BYTES - STATUS_BYTES - stored.length());
    }

    /**
     * Runs one Extract of the configured connection's drive items and their
     * permissions, from {@code since} when it holds cursors, and hands each
     * change to {@code items}.
     */
    private Crawled crawl(ConnectorCustomConfig config, List<ScopeCursor> since, Items items) {
        StartExtractRequest.Builder start = StartExtractRequest.newBuilder()
                .setConnectionId(config.requireConnectionId())
                .addKinds(CrawlItemMapper.DRIVE_ITEM)
                .addAllKinds(AccessLists.KINDS)
                .setIncludeSecurity(true)
                .setMetadataOnly(!config.includeContent())
                .setOptions(Any.pack(ExtractOptions.newBuilder().setFollowAccess(true)
                        .setFolderPath(config.wholeDrives() ? "" : config.folderPath()).build()))
                .addAllSince(since);
        ManagedChannel channel = IntegrationClients.channel(transport, settings);
        try {
            EntityServiceGrpc.EntityServiceBlockingStub entities = IntegrationClients.entities(channel);
            String runId = run(entities, start.build());
            ContentReader content = (change, item) -> config.includeContent() && FileContent.wanted(item)
                    ? read(entities, change) : Optional.empty();
            Iterator<WatchRunResponse> frames = entities.watchRun(WatchRunRequest.newBuilder().setRunId(runId).build());
            AccessLists access = new AccessLists();
            int emitted = 0;
            int withoutContent = 0;
            int withoutReaders = 0;
            List<String> unread = new ArrayList<>();
            Map<EntityRef, ScopeCursor> cursors = new LinkedHashMap<>();
            since.forEach(cursor -> cursors.put(cursor.getScope(), cursor));
            ExtractCompleted completed = null;
            while (frames.hasNext()) {
                WatchRunResponse frame = frames.next();
                if (frame.hasCompleted()) {
                    completed = frame.getCompleted();
                } else if (frame.getConnector().hasEntityError()) {
                    if (unread.size() < NAMED_UNREAD) {
                        unread.add(unread(frame.getConnector().getEntityError()));
                    }
                } else if (frame.getConnector().hasScopeCompleted()) {
                    ScopeCompleted marker = frame.getConnector().getScopeCompleted();
                    resume(cursors, marker.getScope(), marker.getCursor());
                } else if (frame.getConnector().hasPassCompleted()) {
                    frame.getConnector().getPassCompleted().getCursorsList()
                            .forEach(cursor -> resume(cursors, cursor.getScope(), cursor.getCursor()));
                } else if (frame.getConnector().hasChange()) {
                    Change change = frame.getConnector().getChange();
                    access.take(change);
                    Optional<? extends CrawlItemMapper.Mapped<?>> sent = items.accept(change, content, access);
                    if (sent.isPresent()) {
                        emitted++;
                        withoutContent += sent.get().omittedContent().isPresent() ? 1 : 0;
                        withoutReaders += sent.get().unknownReaders().isEmpty() ? 0 : 1;
                    }
                }
            }
            if (completed == null) {
                throw new IllegalStateException(NO_COMPLETION);
            }
            if (completed.getState() != RunState.RUN_STATE_COMPLETED) {
                String error = entities.getRun(GetRunRequest.newBuilder().setRunId(runId).build()).getRun().getError()
                        .getMessage();
                throw new IllegalStateException("Extract run " + runId + " ended " + completed.getState()
                        + (error.isEmpty() ? "" : ": " + error));
            }
            return new Crawled(emitted, withoutContent, withoutReaders, completed.getErrors(), unread,
                    marker(List.copyOf(cursors.values())));
        } finally {
            IntegrationClients.shutdown(channel);
        }
    }

    /**
     * Starts a run, or finds the one in progress that answers the same
     * request. The agent opens the first crawl of a connection twice at once,
     * and starts one again while the run of a stream it lost goes on; each
     * stream carries every frame of the run it follows.
     *
     * @return the id of the run
     * @throws StatusRuntimeException when it cannot start, one with another request in progress included
     */
    private static String run(EntityServiceGrpc.EntityServiceBlockingStub entities, StartExtractRequest start) {
        try {
            return entities.startExtract(start).getRun().getRunId();
        } catch (StatusRuntimeException e) {
            Optional<String> active = OperationStatuses.activeRun(e);
            if (active.isEmpty() || !entities.getRun(GetRunRequest.newBuilder().setRunId(active.get()).build())
                    .getRun().getRequest().equals(start)) {
                throw e;
            }
            LOG.log(System.Logger.Level.INFO, "following {0}, which answers the same request", active.get());
            return active.get();
        }
    }

    /** Why a run could not read an entity. */
    private static String unread(EntityError error) {
        return error.getRef().getKind() + " " + error.getRef().getNativeId() + ": " + error.getStatus().getMessage();
    }

    /**
     * The bytes of the drive item a change carries, at the revision it
     * carries; empty when the core refuses the read, which leaves that one
     * item without content.
     */
    private static Optional<ByteString> read(EntityServiceGrpc.EntityServiceBlockingStub entities, Change change) {
        ReadContentRequest request = ReadContentRequest.newBuilder()
                .setRevision(EntityRevision.newBuilder().setRef(change.getEntity().getRef())
                        .setRevisionId(change.getEntity().getRevisionId()))
                .build();
        try {
            Iterator<ReadContentResponse> frames = entities.readContent(request);
            ByteString bytes = ByteString.EMPTY;
            while (frames.hasNext()) {
                ReadContentResponse frame = frames.next();
                if (frame.hasChunk()) {
                    bytes = bytes.concat(frame.getChunk());
                }
            }
            return Optional.of(bytes);
        } catch (StatusRuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "ReadContent of {0} failed: {1}",
                    change.getEntity().getRef().getNativeId(), e.getStatus());
            return Optional.empty();
        }
    }

    /** Notes where the next crawl resumes a scope; an empty cursor reads it in full. */
    private static void resume(Map<EntityRef, ScopeCursor> cursors, EntityRef scope, String cursor) {
        if (cursor.isEmpty()) {
            cursors.remove(scope);
        } else {
            cursors.put(scope, ScopeCursor.newBuilder().setScope(scope).setCursor(cursor).build());
        }
    }

    /**
     * The marker of a run's cursors: their {@link Checkpoint} form, base64url.
     *
     * @param cursors the cursors
     * @return the marker
     * @throws IllegalStateException when it is over {@link #MARKER_BYTES}
     */
    static String marker(List<ScopeCursor> cursors) {
        String marker = Base64.getUrlEncoder().withoutPadding().encodeToString(
                Checkpoint.newBuilder().addAllCursors(cursors).build().toByteArray());
        if (marker.length() > MARKER_BYTES) {
            throw new IllegalStateException("the checkpoint of the crawl takes " + marker.length() + " bytes, over the "
                    + MARKER_BYTES + " it may take: crawl fewer sites with one connection");
        }
        return marker;
    }

    /**
     * The cursors a stored marker holds.
     *
     * @param marker the checkpoint's marker; empty for none
     * @return the cursors; empty for a full pass
     * @throws IllegalArgumentException when the marker is not one this adapter wrote
     */
    static List<ScopeCursor> cursors(String marker) {
        if (marker.isEmpty()) {
            return List.of();
        }
        try {
            return Checkpoint.parseFrom(Base64.getUrlDecoder().decode(marker)).getCursorsList();
        } catch (IllegalArgumentException | InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("the crawl checkpoint holds a marker this connector did not write", e);
        }
    }

    /** Success, or {@code PartialSuccess} naming the item and what is not on it. */
    private static OperationStatus itemStatus(String itemId, CrawlItemMapper.Mapped<?> sent) {
        List<String> missing = new ArrayList<>();
        sent.omittedContent().ifPresent(omitted -> missing.add(
                "content of " + itemId + " not sent (" + omitted.reason() + "): " + omitted.detail()));
        if (!sent.unknownReaders().isEmpty()) {
            int unknown = sent.unknownReaders().size();
            missing.add("readers of " + itemId + " not known in full, not read and granting nothing: "
                    + String.join(", ", sent.unknownReaders().subList(0, Math.min(unknown, NAMED_UNKNOWN)))
                    + (unknown > NAMED_UNKNOWN ? " and " + (unknown - NAMED_UNKNOWN) + " more" : ""));
        }
        return missing.isEmpty() ? OperationStatuses.success()
                : OperationStatuses.of(OperationResult.PartialSuccess, String.join("; ", missing));
    }

    /** A checkpoint whose marker holds a run's cursors, or empty for none. */
    static CrawlCheckpoint checkpoint(int emitted, String marker) {
        return CrawlCheckpoint.newBuilder()
                .setPagenumber(1)
                .setBatchSize(emitted)
                .setCustomMarkerData(marker)
                .build();
    }
}
