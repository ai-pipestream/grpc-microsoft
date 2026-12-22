package ai.pipestream.microsoft;

import java.time.Duration;
import java.util.Map;

/**
 * The request budget one {@link GraphClient} keeps to, together with the
 * clients for other API roots made from it.
 *
 * @param maxInFlight the most requests the clients of one connection have in
 *        flight at a time ({@code MICROSOFT_MAX_IN_FLIGHT}, default 8); at least 1
 * @param maxThrottleWait the longest one request waits in total on 429 and 503
 *        answers before such an answer is returned to its caller, and the longest
 *        pause one such answer sets ({@code MICROSOFT_MAX_THROTTLE_WAIT_SECONDS},
 *        default 300); zero = never wait
 * @param readRetries how often a read is sent again after a 500, 502 or 504
 *        answer or a failed connection ({@code MICROSOFT_READ_RETRIES}, default
 *        4); zero = never
 * @param readBackoff the wait before a failed read is sent again for the first
 *        time; it doubles with each further time, and up to half of it is added
 *        at random ({@code MICROSOFT_READ_BACKOFF_MILLIS}, default 500)
 */
public record MicrosoftLimits(int maxInFlight, Duration maxThrottleWait, int readRetries, Duration readBackoff) {

    /** Environment variable for the most requests in flight per connection. */
    public static final String ENV_MAX_IN_FLIGHT = "MICROSOFT_MAX_IN_FLIGHT";
    /** Environment variable for the longest wait on throttling per request, in seconds. */
    public static final String ENV_MAX_THROTTLE_WAIT_SECONDS = "MICROSOFT_MAX_THROTTLE_WAIT_SECONDS";

    /** Environment variable for how often a failed read is sent again. */
    public static final String ENV_READ_RETRIES = "MICROSOFT_READ_RETRIES";
    /** Environment variable for the first wait before a failed read is sent again, in milliseconds. */
    public static final String ENV_READ_BACKOFF_MILLIS = "MICROSOFT_READ_BACKOFF_MILLIS";

    /** Default for {@link #ENV_MAX_IN_FLIGHT}. */
    public static final int DEFAULT_MAX_IN_FLIGHT = 8;
    /** Default for {@link #ENV_MAX_THROTTLE_WAIT_SECONDS}. */
    public static final long DEFAULT_MAX_THROTTLE_WAIT_SECONDS = 300L;
    /** Default for {@link #ENV_READ_RETRIES}. */
    public static final int DEFAULT_READ_RETRIES = 4;
    /** Default for {@link #ENV_READ_BACKOFF_MILLIS}. */
    public static final int DEFAULT_READ_BACKOFF_MILLIS = 500;

    /** The limits used when the environment sets none. */
    public static final MicrosoftLimits DEFAULTS = new MicrosoftLimits(DEFAULT_MAX_IN_FLIGHT,
            Duration.ofSeconds(DEFAULT_MAX_THROTTLE_WAIT_SECONDS), DEFAULT_READ_RETRIES,
            Duration.ofMillis(DEFAULT_READ_BACKOFF_MILLIS));

    /** Validates the fields. */
    public MicrosoftLimits {
        if (maxInFlight < 1) {
            throw new IllegalArgumentException(ENV_MAX_IN_FLIGHT + " must be at least 1");
        }
        if (maxThrottleWait == null || maxThrottleWait.isNegative()) {
            throw new IllegalArgumentException(ENV_MAX_THROTTLE_WAIT_SECONDS
                    + " must be 0 (never wait) or a positive time");
        }
        if (readRetries < 0) {
            throw new IllegalArgumentException(ENV_READ_RETRIES + " must be 0 (never) or more");
        }
        if (readBackoff == null || readBackoff.isNegative()) {
            throw new IllegalArgumentException(ENV_READ_BACKOFF_MILLIS + " must be 0 or a positive time");
        }
    }

    /**
     * Reads the limits from an environment; an unset or blank variable keeps
     * its default.
     *
     * @param env the environment to read
     * @return the limits
     * @throws IllegalArgumentException when a variable is set to something that is not a valid limit
     */
    public static MicrosoftLimits fromEnvironment(Map<String, String> env) {
        return new MicrosoftLimits(parseInt(env, ENV_MAX_IN_FLIGHT, DEFAULT_MAX_IN_FLIGHT),
                Duration.ofSeconds(parseSeconds(env.get(ENV_MAX_THROTTLE_WAIT_SECONDS))),
                parseInt(env, ENV_READ_RETRIES, DEFAULT_READ_RETRIES),
                Duration.ofMillis(parseInt(env, ENV_READ_BACKOFF_MILLIS, DEFAULT_READ_BACKOFF_MILLIS)));
    }

    /**
     * These limits with another number of requests in flight.
     *
     * @param maxInFlight the most requests in flight at a time; at least 1
     * @return the limits with that number
     */
    public MicrosoftLimits withMaxInFlight(int maxInFlight) {
        return new MicrosoftLimits(maxInFlight, maxThrottleWait, readRetries, readBackoff);
    }

    /**
     * These limits with another longest wait on throttling.
     *
     * @param maxThrottleWait the longest one request waits on 429 and 503 answers; zero = never wait
     * @return the limits with that wait
     */
    public MicrosoftLimits withMaxThrottleWait(Duration maxThrottleWait) {
        return new MicrosoftLimits(maxInFlight, maxThrottleWait, readRetries, readBackoff);
    }

    /**
     * These limits with other retries of a failed read.
     *
     * @param readRetries how often a failed read is sent again; zero = never
     * @param readBackoff the wait before the first time
     * @return the limits with those retries
     */
    public MicrosoftLimits withReadRetries(int readRetries, Duration readBackoff) {
        return new MicrosoftLimits(maxInFlight, maxThrottleWait, readRetries, readBackoff);
    }

    private static int parseInt(Map<String, String> env, String name, int fallback) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number (got \"" + value
                    + "\")");
        }
    }

    private static long parseSeconds(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_MAX_THROTTLE_WAIT_SECONDS;
        }
        long seconds;
        try {
            seconds = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            seconds = -1L;
        }
        if (seconds < 0) {
            throw new IllegalArgumentException(ENV_MAX_THROTTLE_WAIT_SECONDS
                    + " must be 0 (never wait) or a positive whole number of seconds (got \""
                    + value + "\")");
        }
        return seconds;
    }
}
