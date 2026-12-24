package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.SweepProgress;
import com.google.protobuf.Timestamp;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A {@link MicrosoftChangeSink} that collects everything in memory.
 * Thread-safe by construction.
 */
final class InMemoryMicrosoftChangeSink implements MicrosoftChangeSink {

    private final List<MicrosoftChange> changes = new CopyOnWriteArrayList<>();
    private final List<MicrosoftSnapshot> snapshots = new CopyOnWriteArrayList<>();
    private final List<Failure> failures = new CopyOnWriteArrayList<>();
    private final List<String> sites = new CopyOnWriteArrayList<>();
    /** Where the full sweeps went on, in order. */
    final List<SweepProgress> progress = new CopyOnWriteArrayList<>();

    /**
     * What the crawler could not read.
     *
     * @param record its ids
     * @param cause why
     */
    record Failure(MicrosoftEntity record, Exception cause) {
    }

    /** Creates an empty collector. */
    InMemoryMicrosoftChangeSink() {
    }

    @Override
    public void emit(MicrosoftChange change) {
        changes.add(change);
    }

    @Override
    public void failed(MicrosoftEntity record, Exception cause) {
        failures.add(new Failure(record, cause));
    }

    @Override
    public void snapshot(MicrosoftSnapshot snapshot, CrawlCursor resume) {
        snapshots.add(snapshot);
    }

    @Override
    public void progress(SweepScope scope, SweepProgress progress) {
        this.progress.add(progress);
    }

    @Override
    public void site(String siteId, boolean full, Timestamp startedAt) {
        sites.add(siteId);
    }

    /**
     * What could not be read so far, in order.
     *
     * @return an immutable copy
     */
    List<Failure> failures() {
        return List.copyOf(failures);
    }

    /**
     * The sites completed so far, in order.
     *
     * @return an immutable copy
     */
    List<String> sites() {
        return List.copyOf(sites);
    }

    /**
     * The changes collected so far, in emission order.
     *
     * @return an immutable copy
     */
    public List<MicrosoftChange> changes() {
        return List.copyOf(changes);
    }

    /**
     * The snapshots collected so far, in emission order.
     *
     * @return an immutable copy
     */
    public List<MicrosoftSnapshot> snapshots() {
        return List.copyOf(snapshots);
    }
}
