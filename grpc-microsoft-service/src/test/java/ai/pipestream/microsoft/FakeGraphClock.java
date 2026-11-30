package ai.pipestream.microsoft;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** A clock that moves only when something waits by it, so a wait takes no time. Not thread-safe. */
final class FakeGraphClock implements GraphClock {

    private final Instant start;
    private final long origin;
    private long nanos;
    private final List<Duration> sleeps = new ArrayList<>();

    /**
     * A clock that starts at {@code start}.
     *
     * @param start the date and time at the start
     * @param origin what {@link #nanoTime()} gives at the start
     */
    FakeGraphClock(Instant start, long origin) {
        this.start = start;
        this.origin = origin;
        this.nanos = origin;
    }

    @Override
    public long nanoTime() {
        return nanos;
    }

    @Override
    public Instant now() {
        return start.plusNanos(nanos - origin);
    }

    @Override
    public void sleep(Duration time) throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        sleeps.add(time);
        nanos += time.toNanos();
    }

    /** The time since the start. */
    Duration elapsed() {
        return Duration.ofNanos(nanos - origin);
    }

    /** Every wait, in order. */
    List<Duration> sleeps() {
        return List.copyOf(sleeps);
    }

    /** The sum of the waits. */
    Duration slept() {
        return sleeps.stream().reduce(Duration.ZERO, Duration::plus);
    }
}
