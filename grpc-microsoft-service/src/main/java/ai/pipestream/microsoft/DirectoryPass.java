package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.ChangeSource;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.GraphGroup;
import ai.pipestream.microsoft.v1.GraphGroupMembers;
import ai.pipestream.microsoft.v1.GraphUser;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The Entra users and groups of one Extract pass, read by Graph delta from
 * the connection-wide cursor: everything when the cursor holds no link, else
 * what changed since it. A user of a full enumeration is sent as the delta
 * returns it; a changed user and every group (with its direct members) is
 * read again in full, and one that is gone by then is sent as a delete.
 */
final class DirectoryPass {

    /** The kind of an Entra user. */
    static final String USER = "user";
    /** The kind of an Entra group with its direct members. */
    static final String GROUP = "group";
    /** The kinds a pass reads only when its {@code kinds} name them. */
    static final Set<String> KINDS = Set.of(USER, GROUP);

    private final MicrosoftSessions.Session session;
    private final MicrosoftFetch fetch;
    private final InstantSource clock;
    private final String connectionId;
    private final boolean resweep;
    private final MicrosoftMapper mapper = new MicrosoftMapper();

    /**
     * What a pass read.
     *
     * @param listed the kinds it enumerated in full
     * @param cursor the directory links the next pass resumes from
     */
    record Result(List<String> listed, CrawlCursor cursor) {
    }

    /**
     * Prepares the directory read of one pass.
     *
     * @param session the connection's Graph session
     * @param fetch reads a changed user or group again
     * @param clock the time source of observed times
     * @param connectionId the connection the pass runs for
     * @param resweep true to enumerate everything again when Graph no longer accepts a link
     */
    DirectoryPass(MicrosoftSessions.Session session, MicrosoftFetch fetch, InstantSource clock, String connectionId,
            boolean resweep) {
        this.session = session;
        this.fetch = fetch;
        this.clock = clock;
        this.connectionId = connectionId;
        this.resweep = resweep;
    }

    /**
     * Reads the directory kinds of a pass and sends their changes.
     *
     * @param kinds the directory kinds to read; a subset of {@link #KINDS}
     * @param since the directory links of the connection-wide cursor
     * @param emit takes each change
     * @return the kinds enumerated in full and the next cursor; a link of a kind not read is kept
     * @throws IOException when Graph cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     * @throws StatusRuntimeException FAILED_PRECONDITION / CURSOR_EXPIRED when Graph no longer
     *         accepts a link and the pass does not resweep
     */
    Result run(Set<String> kinds, CrawlCursor since, Consumer<MicrosoftChange> emit)
            throws IOException, InterruptedException {
        CrawlCursor.Builder cursor = CrawlCursor.newBuilder().setUsersDeltaLink(since.getUsersDeltaLink())
                .setGroupsDeltaLink(since.getGroupsDeltaLink());
        List<String> listed = new ArrayList<>();
        if (kinds.contains(USER)) {
            cursor.setUsersDeltaLink(read(USER, since.getUsersDeltaLink(), listed, emit));
        }
        if (kinds.contains(GROUP)) {
            cursor.setGroupsDeltaLink(read(GROUP, since.getGroupsDeltaLink(), listed, emit));
        }
        return new Result(List.copyOf(listed), cursor.build());
    }

    /** Reads one kind from its link, sends its changes and returns the link to resume from. */
    private String read(String kind, String link, List<String> listed, Consumer<MicrosoftChange> emit)
            throws IOException, InterruptedException {
        boolean user = kind.equals(USER);
        boolean[] full = {link.isEmpty()};
        Map<String, Boolean> changed = new LinkedHashMap<>();
        GraphPager.DeltaOutcome outcome = MicrosoftGrpcService.directoryDelta(session, user ? "users" : "groups",
                user ? GraphPaths.USER_SELECT : GraphPaths.GROUP_SELECT + ",members", link, notice -> {
                    if (!resweep) {
                        throw expired(kind);
                    }
                    full[0] = true;
                    changed.clear();
                }, node -> {
                    if (user && full[0] && !node.has("@removed")) {
                        GraphUser read = mapper.toUser(node);
                        emit.accept(change(MicrosoftEntity.newBuilder().setEntityId(read.getId()).setUser(read)
                                .build(), ChangeOperation.CHANGE_OPERATION_UPSERT, true));
                    } else {
                        changed.put(node.path("id").asText(""), node.has("@removed"));
                    }
                });
        for (Map.Entry<String, Boolean> entry : changed.entrySet()) {
            String id = entry.getKey();
            if (id.isEmpty()) {
                continue;
            }
            MicrosoftEntity current = entry.getValue() ? null : current(kind, id);
            emit.accept(current == null
                    ? change(gone(user, id), ChangeOperation.CHANGE_OPERATION_DELETE, full[0])
                    : change(current, ChangeOperation.CHANGE_OPERATION_UPSERT, full[0]));
        }
        if (full[0]) {
            listed.add(kind);
        }
        return outcome.deltaLink();
    }

    /** The user or group as Graph holds it now; null when it is gone. */
    private MicrosoftEntity current(String kind, String id) throws IOException, InterruptedException {
        try {
            return fetch.record(kind, id);
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
    }

    private static MicrosoftEntity gone(boolean user, String id) {
        MicrosoftEntity.Builder record = MicrosoftEntity.newBuilder().setEntityId(id);
        return user ? record.setUser(GraphUser.newBuilder().setId(id)).build()
                : record.setGroup(GraphGroupMembers.newBuilder().setGroup(GraphGroup.newBuilder().setId(id))).build();
    }

    private MicrosoftChange change(MicrosoftEntity record, ChangeOperation operation, boolean full) {
        Instant now = clock.instant();
        return MicrosoftChange.newBuilder()
                .setChangeId(UUID.randomUUID().toString())
                .setOperation(operation)
                .setEntity(record)
                .setSource(full ? ChangeSource.CHANGE_SOURCE_CRAWL : ChangeSource.CHANGE_SOURCE_DELTA)
                .setOccurredAt(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .build();
    }

    /** FAILED_PRECONDITION / CURSOR_EXPIRED for a directory link Graph no longer accepts. */
    private StatusRuntimeException expired(String kind) {
        return ConnectorErrors.status(Status.Code.FAILED_PRECONDITION, ConnectorErrors.CURSOR_EXPIRED,
                "Graph no longer accepts the cursor of the " + kind + "s of the connection; run the pass with "
                        + "EXPIRED_CURSOR_POLICY_RESWEEP or without its connection-wide cursor",
                Map.of("scope", MicrosoftKinds.CONNECTOR_ID + ":" + connectionId));
    }
}
