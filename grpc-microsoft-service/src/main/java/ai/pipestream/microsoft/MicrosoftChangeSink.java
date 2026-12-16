package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;

/**
 * Where the Microsoft crawler's output goes. Implementations must be
 * thread-safe: the crawler may emit from virtual threads. Which kinds, drives
 * and lists a pass enumerated in full is in its {@link MicrosoftCrawler.Result}.
 */
public interface MicrosoftChangeSink {

    /**
     * One upsert or delete against the Microsoft Graph mirror.
     *
     * @param change the change to emit
     */
    void emit(MicrosoftChange change);

    /**
     * The marker for one completed drive or list sweep; its {@code source} says
     * whether the sweep was a full enumeration.
     *
     * @param snapshot the snapshot to emit
     */
    void snapshot(MicrosoftSnapshot snapshot);
}
