package ai.pipestream.microsoft;

import java.util.Map;

/**
 * The request budget one {@link GraphClient} keeps to, together with the
 * clients for other API roots made from it.
 *
 * @param maxInFlight the most requests the clients of one connection have in
 *        flight at a time ({@code MICROSOFT_MAX_IN_FLIGHT}, default 8); at least 1
 */
public record MicrosoftLimits(int maxInFlight) {

    /** Environment variable for the most requests in flight per connection. */
    public static final String ENV_MAX_IN_FLIGHT = "MICROSOFT_MAX_IN_FLIGHT";

    /** Default for {@link #ENV_MAX_IN_FLIGHT}. */
    public static final int DEFAULT_MAX_IN_FLIGHT = 8;

    /** The limits used when the environment sets none. */
    public static final MicrosoftLimits DEFAULTS = new MicrosoftLimits(DEFAULT_MAX_IN_FLIGHT);

    /** Validates the fields. */
    public MicrosoftLimits {
        if (maxInFlight < 1) {
            throw new IllegalArgumentException(ENV_MAX_IN_FLIGHT + " must be at least 1");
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
        return new MicrosoftLimits(parseInt(env, ENV_MAX_IN_FLIGHT, DEFAULT_MAX_IN_FLIGHT));
    }

    /**
     * These limits with another number of requests in flight.
     *
     * @param maxInFlight the most requests in flight at a time; at least 1
     * @return the limits with that number
     */
    public MicrosoftLimits withMaxInFlight(int maxInFlight) {
        return new MicrosoftLimits(maxInFlight);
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
}
