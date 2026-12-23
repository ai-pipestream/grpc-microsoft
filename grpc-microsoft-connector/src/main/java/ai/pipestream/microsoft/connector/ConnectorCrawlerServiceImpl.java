package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.EntityRevision;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.integration.v1.ExtractCompleted;
import ai.pipestream.integration.v1.ReadContentRequest;
import ai.pipestream.integration.v1.ReadContentResponse;
import ai.pipestream.integration.v1.RunState;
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

import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * GCA crawl streams: one Extract run of the catalog connection through the
 * connector platform's core, its drive item changes mapped onto
 * {@link CrawlItem} / {@link IncrementalCrawlItem}.
 *
 * <p>Checkpoint {@code customMarkerData} is only ever the cursors a run ended
 * with (or empty): every checkpoint written while a run streams repeats the
 * marker the request carried, and the last bit carries the cursors the run
 * ended with. So a crawl resumed from any checkpoint has cursors a run
 * issued.
 *
 * <p>An incremental crawl hands the stored cursors back as
 * {@code StartExtractRequest.since}, which makes the run a delta pass: only
 * changes since then, deletes included. With no stored marker it is a full
 * pass, which carries no deletes. A full crawl never sends cursors; GCA
 * works out its deletes from what the crawl did not return.
 *
 * <p>A run that does not end completed fails the crawl with an error status
 * and no new checkpoint. A run that ends completed but could not read some
 * entities ends an incremental crawl with {@link OperationResult#PartialSuccess}
 * and a full crawl with {@link OperationResult#DatasourceError}, both with the
 * run's cursors: GCA deletes what a successful full crawl did not return, and
 * takes that error for a passing one.
 *
 * <p>When the connection asks for content, an item whose file content is
 * not on it (not text, too large, not read, not decodable) is still emitted
 * with its properties, and its bit reports {@link OperationResult#PartialSuccess}
 * with the reason. The last bit of the crawl counts those items.
 */
public final class ConnectorCrawlerServiceImpl
        extends ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceImplBase {

    private static final System.Logger LOG =
            System.getLogger(ConnectorCrawlerServiceImpl.class.getName());

    /** Why a crawl whose run sent no terminal frame fails. */
    static final String NO_COMPLETION = "the Extract run ended without its completion frame";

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
         * @return whether an item was sent, and whether its content was left out
         */
        Sent accept(Change change, ContentReader content);
    }

    /** What became of one change. */
    private enum Sent {
        NOTHING, ITEM, ITEM_WITHOUT_CONTENT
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

    /** The end of a run: the items sent, how many entities the run could not read, and the marker of its cursors. */
    private record Crawled(int emitted, int withoutContent, int unread, String marker) {

        /** What the last bit of the crawl says. */
        String summary() {
            return "emitted " + emitted
                    + (withoutContent == 0 ? "" : ", content not sent for " + withoutContent)
                    + (unread == 0 ? "" : ", " + unread + " could not be read");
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
        try {
            ConnectorCustomConfig config = settings.configuration(request.getCustomConfiguration());
            int[] emitted = new int[1];
            Crawled crawled = crawl(config, List.of(), (change, content) -> {
                Optional<DriveItem> item = CrawlItemMapper.driveItem(change);
                if (item.isEmpty()) {
                    return Sent.NOTHING;
                }
                CrawlItemMapper.Mapped<CrawlItem> mapped = CrawlItemMapper.toCrawlItem(
                        item.get(), content.read(change, item.get()), config.includeContent());
                emitted[0]++;
                observer.onNext(CrawlStreamBit.newBuilder()
                        .setStatus(itemStatus(mapped.item().getItemId(), mapped.omittedContent()))
                        .setCrawlItem(mapped.item())
                        .setCrawlProgressMarker(checkpoint(emitted[0], stored))
                        .build());
                return mapped.omittedContent().isPresent() ? Sent.ITEM_WITHOUT_CONTENT : Sent.ITEM;
            });
            observer.onNext(CrawlStreamBit.newBuilder()
                    .setStatus(crawled.status(OperationResult.DatasourceError))
                    .setCrawlProgressMarker(checkpoint(crawled.emitted(), crawled.marker()))
                    .build());
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "GetCrawlStream failed: {0}", t.toString());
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
        try {
            int[] emitted = new int[1];
            Crawled crawled = crawl(config, since, (change, content) -> {
                Optional<IncrementalCrawlItem> deleted = CrawlItemMapper.deletedItem(change);
                Optional<CrawlItemMapper.Mapped<IncrementalCrawlItem>> mapped = deleted.isPresent()
                        ? deleted.map(item -> new CrawlItemMapper.Mapped<>(item, Optional.empty()))
                        : CrawlItemMapper.driveItem(change).map(item -> CrawlItemMapper.toIncrementalCrawlItem(
                                item, content.read(change, item), config.includeContent()));
                if (mapped.isEmpty()) {
                    return Sent.NOTHING;
                }
                emitted[0]++;
                observer.onNext(IncrementalCrawlStreamBit.newBuilder()
                        .setStatus(itemStatus(mapped.get().item().getItemId(), mapped.get().omittedContent()))
                        .setCrawlItem(mapped.get().item())
                        .setCrawlProgressMarker(checkpoint(emitted[0], stored))
                        .build());
                return mapped.get().omittedContent().isPresent() ? Sent.ITEM_WITHOUT_CONTENT : Sent.ITEM;
            });
            observer.onNext(IncrementalCrawlStreamBit.newBuilder()
                    .setStatus(crawled.status(OperationResult.PartialSuccess))
                    .setCrawlProgressMarker(checkpoint(crawled.emitted(), crawled.marker()))
                    .build());
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "GetIncrementalCrawlStream failed: {0}", t.toString());
            observer.onNext(IncrementalCrawlStreamBit.newBuilder()
                    .setStatus(OperationStatuses.of(OperationResult.DatasourceError, t.getMessage()))
                    .build());
        }
        observer.onCompleted();
    }

    /**
     * Runs one Extract of the configured connection's drive items, from
     * {@code since} when it holds cursors, and hands each change to {@code items}.
     */
    private Crawled crawl(ConnectorCustomConfig config, List<ScopeCursor> since, Items items) {
        StartExtractRequest.Builder start = StartExtractRequest.newBuilder()
                .setConnectionId(config.requireConnectionId())
                .addKinds(CrawlItemMapper.DRIVE_ITEM)
                .setMetadataOnly(!config.includeContent())
                .addAllSince(since);
        if (!config.folderPath().equals("/")) {
            start.setOptions(Any.pack(ExtractOptions.newBuilder().setFolderPath(config.folderPath()).build()));
        }
        ManagedChannel channel = IntegrationClients.channel(transport, settings);
        try {
            EntityServiceGrpc.EntityServiceBlockingStub entities = IntegrationClients.entities(channel);
            String runId = entities.startExtract(start.build()).getRun().getRunId();
            ContentReader content = (change, item) -> config.includeContent() && FileContent.wanted(item)
                    ? read(entities, change) : Optional.empty();
            Iterator<WatchRunResponse> frames = entities.watchRun(WatchRunRequest.newBuilder().setRunId(runId).build());
            int emitted = 0;
            int withoutContent = 0;
            ExtractCompleted completed = null;
            while (frames.hasNext()) {
                WatchRunResponse frame = frames.next();
                if (frame.hasCompleted()) {
                    completed = frame.getCompleted();
                } else if (frame.hasConnector() && frame.getConnector().hasChange()) {
                    switch (items.accept(frame.getConnector().getChange(), content)) {
                        case ITEM -> emitted++;
                        case ITEM_WITHOUT_CONTENT -> {
                            emitted++;
                            withoutContent++;
                        }
                        case NOTHING -> {
                        }
                    }
                }
            }
            if (completed == null) {
                throw new IllegalStateException(NO_COMPLETION);
            }
            if (completed.getState() != RunState.RUN_STATE_COMPLETED) {
                throw new IllegalStateException("Extract run " + runId + " ended " + completed.getState());
            }
            return new Crawled(emitted, withoutContent, completed.getErrors(), marker(completed.getCursorsList()));
        } finally {
            IntegrationClients.shutdown(channel);
        }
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

    /** The marker of a run's cursors: their {@link ExtractCompleted} form, base64url. */
    static String marker(List<ScopeCursor> cursors) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                ExtractCompleted.newBuilder().addAllCursors(cursors).build().toByteArray());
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
            return ExtractCompleted.parseFrom(Base64.getUrlDecoder().decode(marker)).getCursorsList();
        } catch (IllegalArgumentException | InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("the crawl checkpoint holds a marker this connector did not write", e);
        }
    }

    /** Success, or {@code PartialSuccess} naming the item and why its content is not on it. */
    private static OperationStatus itemStatus(String itemId, Optional<OmittedContent> omitted) {
        return omitted
                .map(o -> OperationStatuses.of(OperationResult.PartialSuccess,
                        "content of " + itemId + " not sent (" + o.reason() + "): " + o.detail()))
                .orElseGet(OperationStatuses::success);
    }

    /** A checkpoint whose marker holds a run's cursors, or empty for none. */
    private static CrawlCheckpoint checkpoint(int emitted, String marker) {
        return CrawlCheckpoint.newBuilder()
                .setPagenumber(1)
                .setBatchSize(emitted)
                .setCustomMarkerData(marker)
                .build();
    }
}
