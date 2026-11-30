package ai.pipestream.microsoft;

import java.time.Duration;
import java.time.Instant;

/** The clock a {@link GraphClient} measures and waits by. */
interface GraphClock {

    /** The clock of the machine. */
    GraphClock SYSTEM = new GraphClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public Instant now() {
            return Instant.now();
        }

        @Override
        public void sleep(Duration time) throws InterruptedException {
            Thread.sleep(time);
        }
    };

    /**
     * A time that only moves forward, for measuring how long something took.
     *
     * @return nanoseconds since an arbitrary origin, as {@link System#nanoTime()}
     */
    long nanoTime();

    /**
     * The date and time.
     *
     * @return the current instant
     */
    Instant now();

    /**
     * Waits.
     *
     * @param time how long to wait
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    void sleep(Duration time) throws InterruptedException;
}
