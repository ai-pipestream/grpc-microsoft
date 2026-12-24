package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.SweepProgress;
import com.google.protobuf.Timestamp;

/**
 * Where the Microsoft crawler's output goes. The crawler calls it from the
 * thread that runs the pass.
 */
public interface MicrosoftChangeSink {

    /**
     * One upsert or delete against the Microsoft Graph mirror.
     *
     * @param change the change to emit
     * @throws UnmappedRecordException when the sink cannot represent the record; the crawler
     *         reports it as {@link #failed} and goes on
     */
    void emit(MicrosoftChange change);

    /**
     * One site, drive, list or item the pass could not read and goes on without.
     *
     * @param record what could not be read, with its ids at least
     * @param cause why
     */
    void failed(MicrosoftEntity record, Exception cause);

    /**
     * The marker for one completed drive or list sweep; its {@code source} says
     * whether the sweep was a full enumeration.
     *
     * @param snapshot the snapshot to emit
     * @param resume where the next sweep of the drive or list resumes: its entries alone,
     *        empty when it starts over
     */
    void snapshot(MicrosoftSnapshot snapshot, CrawlCursor resume);

    /**
     * Where the full sweep of a drive or list goes on, after a page of its items.
     *
     * @param scope the drive or list
     * @param progress what goes on with it, covering what was emitted before
     */
    void progress(SweepScope scope, SweepProgress progress);

    /**
     * The marker for one site whose drives, and lists when the pass covers
     * them, were all listed; it follows theirs.
     *
     * @param siteId the site
     * @param full whether every one of them was enumerated in full
     * @param startedAt when the crawler began to read the site
     */
    void site(String siteId, boolean full, Timestamp startedAt);
}
