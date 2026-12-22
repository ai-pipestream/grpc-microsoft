package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.ChangeSource;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.GraphGroup;
import ai.pipestream.microsoft.v1.GraphUser;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Entra users, groups and group members of one Extract pass, each kind
 * read by its own {@link DirectorySweep} from the connection-wide cursor:
 * everything when the cursor holds no link of the kind, else what changed
 * since it. A user or group of a full enumeration is sent as the delta
 * returns it, a changed one is read again in full. The members of a group
 * are listed in full whenever the delta names the group ({@link GroupMembers}).
 */
final class DirectoryPass {

    /** The kind of an Entra user. */
    static final String USER = "user";
    /** The kind of an Entra group. */
    static final String GROUP = "group";
    /** The kind of a direct member of an Entra group. */
    static final String GROUP_MEMBER = "group_member";
    /** The kinds a pass reads only when its {@code kinds} name them. */
    static final Set<String> KINDS = Set.of(USER, GROUP, GROUP_MEMBER);

    private static final System.Logger LOG = System.getLogger(DirectoryPass.class.getName());
    /** The kinds in the order a pass reads them: a group before its members. */
    private static final List<String> ORDER = List.of(USER, GROUP, GROUP_MEMBER);

    /** Takes what the pass reads. Called by several threads at once. */
    interface Output {
        /**
         * One change.
         *
         * @param change the change
         * @throws UnmappedRecordException when its record cannot be made an entity
         */
        void emit(MicrosoftChange change);

        /**
         * One user or group that could not be read, or a group whose members could not be.
         *
         * @param record a record that holds its id alone
         * @param cause why
         */
        void failed(MicrosoftEntity record, Exception cause);

        /**
         * Every member of a group was sent.
         *
         * @param groupId the group
         * @param reswept whether that was because Graph no longer accepted the link of the members
         * @param startedAt when the first of them was asked for
         */
        void members(String groupId, boolean reswept, Timestamp startedAt);
    }

    /**
     * What a pass read.
     *
     * @param listed {@code user} and {@code group}, where it enumerated them in full
     * @param reswept whether one of them was because Graph no longer accepted its link
     * @param full whether it enumerated every kind it read in full
     * @param cursor the directory links the next pass resumes from
     */
    record Result(List<String> listed, boolean reswept, boolean full, CrawlCursor cursor) {
    }

    private final MicrosoftSessions.Session session;
    private final MicrosoftFetch fetch;
    private final InstantSource clock;
    private final String connectionId;
    private final boolean resweep;
    private final Output output;

    /**
     * Prepares the directory read of one pass.
     *
     * @param session the connection's Graph session
     * @param fetch reads a changed user or group again
     * @param clock the time source of observed times
     * @param connectionId the connection the pass runs for
     * @param resweep true to enumerate everything again when Graph no longer accepts a link
     * @param output takes what is read
     */
    DirectoryPass(MicrosoftSessions.Session session, MicrosoftFetch fetch, InstantSource clock, String connectionId,
            boolean resweep, Output output) {
        this.session = session;
        this.fetch = fetch;
        this.clock = clock;
        this.connectionId = connectionId;
        this.resweep = resweep;
        this.output = output;
    }

    /**
     * Reads the directory kinds of a pass and sends their changes.
     *
     * @param kinds the directory kinds to read; a subset of {@link #KINDS}
     * @param since the directory links of the connection-wide cursor
     * @return the kinds enumerated in full and the next cursor; the link of a kind not read is kept
     * @throws IOException when Graph cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     * @throws StatusRuntimeException FAILED_PRECONDITION / CURSOR_EXPIRED when Graph no longer
     *         accepts a link and the pass does not resweep
     */
    Result run(Set<String> kinds, CrawlCursor since) throws IOException, InterruptedException {
        CrawlCursor.Builder cursor = CrawlCursor.newBuilder();
        List<String> listed = new ArrayList<>();
        boolean reswept = false;
        boolean full = true;
        for (String kind : ORDER) {
            ItemSweep.Position position = CrawlCursors.position(since, kind);
            if (kinds.contains(kind)) {
                DirectorySweep.Outcome outcome = new DirectorySweep(session.graph(), kind.equals(GROUP_MEMBER)
                        ? new GroupMembers(session.pager(), this) : new Principals(kind)).run(position);
                position = outcome.next();
                full &= outcome.full();
                if (outcome.full() && !kind.equals(GROUP_MEMBER)) {
                    listed.add(kind);
                    reswept |= outcome.resynced();
                }
            }
            CrawlCursors.resume(cursor, kind, position);
        }
        return new Result(List.copyOf(listed), reswept, full, cursor.build());
    }

    /** The users or the groups. */
    private final class Principals implements DirectorySweep.Objects {

        private final String kind;
        private final MicrosoftMapper mapper = new MicrosoftMapper();

        Principals(String kind) {
            this.kind = kind;
        }

        @Override
        public String collection() {
            return kind.equals(USER) ? "users" : "groups";
        }

        @Override
        public String select() {
            return kind.equals(USER) ? GraphPaths.USER_SELECT : GraphPaths.GROUP_SELECT;
        }

        @Override
        public void expired() {
            DirectoryPass.this.expired(kind);
        }

        @Override
        public void removed(String id, boolean full) {
            send(alone(id), ChangeOperation.CHANGE_OPERATION_DELETE, full);
        }

        @Override
        public boolean named(String id, JsonNode record, boolean full) {
            if (full) {
                MicrosoftEntity.Builder read = MicrosoftEntity.newBuilder().setEntityId(id);
                send(kind.equals(USER) ? read.setUser(mapper.toUser(record)).build()
                        : read.setGroup(mapper.toGroup(record)).build(), ChangeOperation.CHANGE_OPERATION_UPSERT, true);
            }
            return full;
        }

        @Override
        public Runnable read(String id, List<JsonNode> records, boolean full)
                throws IOException, InterruptedException {
            MicrosoftEntity record = fetch.record(kind, id);
            return () -> send(record, ChangeOperation.CHANGE_OPERATION_UPSERT, full);
        }

        @Override
        public void unread(String id, Exception cause) {
            failed(kind, alone(id), cause);
        }

        private MicrosoftEntity alone(String id) {
            MicrosoftEntity.Builder record = MicrosoftEntity.newBuilder().setEntityId(id);
            return kind.equals(USER) ? record.setUser(GraphUser.newBuilder().setId(id)).build()
                    : record.setGroup(GraphGroup.newBuilder().setId(id)).build();
        }
    }

    /**
     * Sends one change.
     *
     * @param record the record
     * @param operation whether it exists or is gone
     * @param full whether the sweep enumerates everything
     */
    void send(MicrosoftEntity record, ChangeOperation operation, boolean full) {
        output.emit(MicrosoftChange.newBuilder()
                .setChangeId(UUID.randomUUID().toString())
                .setOperation(operation)
                .setEntity(record)
                .setSource(full ? ChangeSource.CHANGE_SOURCE_CRAWL : ChangeSource.CHANGE_SOURCE_DELTA)
                .setOccurredAt(now())
                .build());
    }

    /**
     * Sends that every member of a group was sent.
     *
     * @param groupId the group
     * @param reswept whether that was because Graph no longer accepted the link of the members
     * @param startedAt when the first of them was asked for
     */
    void members(String groupId, boolean reswept, Timestamp startedAt) {
        output.members(groupId, reswept, startedAt);
    }

    /**
     * Logs and sends what could not be read.
     *
     * @param what the words the log names it by
     * @param record a record that holds its id alone
     * @param cause why
     */
    void failed(String what, MicrosoftEntity record, Exception cause) {
        LOG.log(System.Logger.Level.WARNING, "directory pass of connection {0}: {1} {2} could not be read: {3}",
                connectionId, what, record.getEntityId(), cause.getMessage());
        output.failed(record, cause);
    }

    /** The time now. */
    Timestamp now() {
        Instant now = clock.instant();
        return Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()).build();
    }

    /**
     * Graph no longer accepts the link of a kind.
     *
     * @param kind the kind
     * @throws StatusRuntimeException FAILED_PRECONDITION / CURSOR_EXPIRED unless the pass resweeps
     */
    void expired(String kind) {
        if (!resweep) {
            throw ConnectorErrors.status(Status.Code.FAILED_PRECONDITION, ConnectorErrors.CURSOR_EXPIRED,
                    "Graph no longer accepts the cursor of the " + kind + "s of the connection; run the pass with "
                            + "EXPIRED_CURSOR_POLICY_RESWEEP or without its connection-wide cursor",
                    Map.of("scope", MicrosoftKinds.CONNECTOR_ID + ":" + connectionId));
        }
    }
}
