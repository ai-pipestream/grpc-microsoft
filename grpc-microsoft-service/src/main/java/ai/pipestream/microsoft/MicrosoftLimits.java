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
 */
public record MicrosoftLimits(int maxInFlight, Duration maxThrottleWait) {

    /** Environment variable for the most requests in flight per connection. */
    public static final String ENV_MAX_IN_FLIGHT = "MICROSOFT_MAX_IN_FLIGHT";
    /** Environment variable for the longest wait on throttling per request, in seconds. */
    public static final String ENV_MAX_THROTTLE_WAIT_SECONDS = "MICROSOFT_MAX_THROTTLE_WAIT_SECONDS";

    /** Default for {@link #ENV_MAX_IN_FLIGHT}. */
    public static final int DEFAULT_MAX_IN_FLIGHT = 8;
    /** Default for {@link #ENV_MAX_THROTTLE_WAIT_SECONDS}. */
    public static final long DEFAULT_MAX_THROTTLE_WAIT_SECONDS = 300L;

    /** The limits used when the environment sets none. */
    public static final MicrosoftLimits DEFAULTS = new MicrosoftLimits(DEFAULT_MAX_IN_FLIGHT,
            Duration.ofSeconds(DEFAULT_MAX_THROTTLE_WAIT_SECONDS));

    /** Validates the fields. */
    public MicrosoftLimits {
        if (maxInFlight < 1) {
            throw new IllegalArgumentException(ENV_MAX_IN_FLIGHT + " must be at least 1");
        }
        if (maxThrottleWait == null || maxThrottleWait.isNegative()) {
            throw new IllegalArgumentException(ENV_MAX_THROTTLE_WAIT_SECONDS
                    + " must be 0 (never wait) or a positive time");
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
                Duration.ofSeconds(parseSeconds(env.get(ENV_MAX_THROTTLE_WAIT_SECONDS))));
    }

    /**
     * These limits with another number of requests in flight.
     *
     * @param maxInFlight the most requests in flight at a time; at least 1
     * @return the limits with that number
     */
    public MicrosoftLimits withMaxInFlight(int maxInFlight) {
        return new MicrosoftLimits(maxInFlight, maxThrottleWait);
    }

    /**
     * These limits with another longest wait on throttling.
     *
     * @param maxThrottleWait the longest one request waits on 429 and 503 answers; zero = never wait
     * @return the limits with that wait
     */
    public MicrosoftLimits withMaxThrottleWait(Duration maxThrottleWait) {
        return new MicrosoftLimits(maxInFlight, maxThrottleWait);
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
