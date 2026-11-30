package ai.pipestream.connect;

import ai.pipestream.microsoft.GraphAuth;
import ai.pipestream.microsoft.GraphClient;
import ai.pipestream.microsoft.GraphFiles;
import ai.pipestream.microsoft.InMemoryMicrosoftChangeSink;
import ai.pipestream.microsoft.MicrosoftConnectorConfig;
import ai.pipestream.microsoft.MicrosoftCrawler;
import ai.pipestream.microsoft.MicrosoftLimits;
import ai.pipestream.microsoft.SyncCursors;
import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.SyncCursor;
import ai.pipestream.microsoft.v1.SyncRequest;
import ai.pipestream.microsoft.v1.SyncResponse;
import io.grpc.Channel;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * One poll is one MicrosoftService.Sync (gRPC) or one crawler pass
 * (direct). The offset is the pass's resume cursor (an encoded
 * {@code SyncCursor}), and the next poll resumes from it: a delta pass that
 * publishes only what changed since, deletes included. With no offset the
 * pass is a full enumeration.
 *
 * <p>In direct mode the task signs in and makes its Graph client once, when it
 * starts; every poll uses them, the token is requested again only when it nears
 * its expiry, and {@link #stop()} closes both.</p>
 */
public final class MicrosoftSourceTask extends ChangeSourceTask<MicrosoftChange> {

    /** Why a pass whose stream had no terminal cursor fails. */
    static final String NO_RESUME_CURSOR = "Sync ended without its resume cursor";

    private static final System.Logger LOG =
            System.getLogger(MicrosoftSourceTask.class.getName());

    /** Kafka Connect task that pulls MicrosoftChange protobuf bytes. */
    public MicrosoftSourceTask() {
        super("microsoft");
    }

    private boolean includeContent;
    private long maxInlineBytes;
    private List<String> driveIds = List.of();
    private String folderPath = "/";
    private MicrosoftConnectorConfig direct;
    /** Direct mode's Entra helper; {@code null} in gRPC mode and after {@link #stop()}. */
    private volatile GraphAuth directAuth;
    /** Direct mode's Graph files API; {@code null} in gRPC mode and after {@link #stop()}. */
    private volatile GraphFiles directFiles;
    private MicrosoftLimits limits = MicrosoftLimits.DEFAULTS;

    @Override
    protected void configure(Map<String, String> props, boolean directMode) {
        includeContent = Boolean.parseBoolean(
                props.getOrDefault(MicrosoftSourceConnector.INCLUDE_CONTENT, "false"));
        maxInlineBytes = maxInlineBytes(
                props.getOrDefault(MicrosoftSourceConnector.MAX_INLINE_BYTES, "0"));
        driveIds = splitCsv(props.getOrDefault(MicrosoftSourceConnector.DRIVE_IDS, ""));
        folderPath = props.getOrDefault(MicrosoftSourceConnector.FOLDER_PATH, "/");
        limits = MicrosoftLimits.DEFAULTS.withMaxThrottleWait(maxThrottleWait(props.getOrDefault(
                MicrosoftSourceConnector.MAX_THROTTLE_WAIT_SECONDS,
                Long.toString(MicrosoftLimits.DEFAULT_MAX_THROTTLE_WAIT_SECONDS))));
        if (directMode) {
            MicrosoftConnectorConfig.Builder builder = MicrosoftConnectorConfig.builder()
                    .tenantId(required(props, MicrosoftSourceConnector.TENANT_ID))
                    .clientId(required(props, MicrosoftSourceConnector.CLIENT_ID))
                    .clientSecret(required(props, MicrosoftSourceConnector.CLIENT_SECRET))
                    .siteId(props.getOrDefault(MicrosoftSourceConnector.SITE_ID, ""))
                    .driveIds(driveIds)
                    .folderPath(folderPath);
            String graph = props.getOrDefault(MicrosoftSourceConnector.GRAPH_BASE_URL, "");
            if (!graph.isBlank()) {
                builder.graphBaseUrl(graph);
            }
            String authority = props.getOrDefault(MicrosoftSourceConnector.AUTHORITY, "");
            if (!authority.isBlank()) {
                builder.authority(authority);
            }
            direct = builder.build();
            closeDirect();
            directAuth = new GraphAuth(direct.authConfig());
            directFiles = new GraphFiles(new GraphClient(direct.graphBaseUrl(),
                    directAuth.tokens(GraphAuth.GRAPH_SCOPE), AuthMode.AUTH_MODE_UNSPECIFIED, limits));
        }
    }

    /** Closes direct mode's Graph client and Entra helper. */
    @Override
    public void stop() {
        closeDirect();
    }

    private synchronized void closeDirect() {
        GraphFiles files = directFiles;
        directFiles = null;
        if (files != null) {
            files.client().close();
        }
        GraphAuth auth = directAuth;
        directAuth = null;
        if (auth != null) {
            auth.close();
        }
    }

    /**
     * Direct mode's Entra helper.
     *
     * @return the helper; {@code null} in gRPC mode and after {@link #stop()}
     */
    GraphAuth directAuth() {
        return directAuth;
    }

    /**
     * Direct mode's Graph files API.
     *
     * @return the files API; {@code null} in gRPC mode and after {@link #stop()}
     */
    GraphFiles directFiles() {
        return directFiles;
    }

    private static long maxInlineBytes(String value) {
        long bytes;
        try {
            bytes = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new org.apache.kafka.common.config.ConfigException(
                    MicrosoftSourceConnector.MAX_INLINE_BYTES, value, "must be a whole number of bytes");
        }
        if (bytes < 0) {
            throw new org.apache.kafka.common.config.ConfigException(
                    MicrosoftSourceConnector.MAX_INLINE_BYTES, value, "must not be negative");
        }
        return bytes;
    }

    private static Duration maxThrottleWait(String value) {
        long seconds;
        try {
            seconds = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new org.apache.kafka.common.config.ConfigException(
                    MicrosoftSourceConnector.MAX_THROTTLE_WAIT_SECONDS, value,
                    "must be a whole number of seconds");
        }
        if (seconds < 0) {
            throw new org.apache.kafka.common.config.ConfigException(
                    MicrosoftSourceConnector.MAX_THROTTLE_WAIT_SECONDS, value, "must not be negative");
        }
        return Duration.ofSeconds(seconds);
    }

    @Override
    protected String pollGrpc(Channel channel, String lastCursor, List<MicrosoftChange> out) {
        MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub =
                MicrosoftServiceGrpc.newBlockingStub(channel);
        SyncRequest.Builder request = SyncRequest.newBuilder()
                .setIncludeContent(includeContent)
                .setMaxInlineBytes(includeContent ? maxInlineBytes : 0)
                .setSinceCursor(sinceCursor(lastCursor));
        request.addAllDriveIds(driveIds).setFolderPath(folderPath);
        Iterator<SyncResponse> events = stub.sync(request.build());
        String cursor = "";
        while (events.hasNext()) {
            SyncResponse event = events.next();
            if (event.hasChange()) {
                out.add(event.getChange());
            } else if (event.getEventCase() == SyncResponse.EventCase.RESUME_CURSOR) {
                cursor = event.getResumeCursor();
            }
        }
        if (cursor.isEmpty()) {
            // Every Sync stream ends with its resume cursor; one without it
            // was cut short, and committing it would lose what was not sent.
            throw new IllegalStateException(NO_RESUME_CURSOR);
        }
        return cursor;
    }

    @Override
    protected String pollDirect(String lastCursor, List<MicrosoftChange> out) throws Exception {
        SyncCursor since = SyncCursors.decode(sinceCursor(lastCursor), direct.graphBaseUrl());
        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();
        GraphFiles files = directFiles;
        if (files == null) {
            throw new IllegalStateException("the task is stopped");
        }
        MicrosoftCrawler.Result result = new MicrosoftCrawler(direct, files, sink,
                MicrosoftCrawler.Options.defaults(direct, includeContent, maxInlineBytes)
                        .withSince(since)).crawl();
        out.addAll(sink.changes());
        return SyncCursors.encode(result.cursor());
    }

    /**
     * The stored offset as a {@code since_cursor}. Versions before the
     * resume cursor was sent back stored a wall-clock ISO-8601 instant as
     * the offset; that was never a cursor Sync issued, so it reads as "no
     * cursor" and the next pass is the full enumeration that starts delta
     * tracking. Anything else is passed on as stored, and Sync refuses what
     * it did not issue.
     *
     * @param lastCursor the stored offset, or {@code null}
     * @return the cursor to resume from; empty asks for a full enumeration
     */
    static String sinceCursor(String lastCursor) {
        if (lastCursor == null || lastCursor.isBlank()) {
            return "";
        }
        try {
            Instant.parse(lastCursor);
        } catch (DateTimeParseException notAnInstant) {
            return lastCursor;
        }
        LOG.log(System.Logger.Level.WARNING,
                "stored offset {0} is a wall-clock time from an older version, not a resume"
                        + " cursor: this pass is a full enumeration and reports no deletes",
                lastCursor);
        return "";
    }

    @Override
    protected String recordKey(MicrosoftChange change) {
        return change.getEntity().getEntityId();
    }
}
