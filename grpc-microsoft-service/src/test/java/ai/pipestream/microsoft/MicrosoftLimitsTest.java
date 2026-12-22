package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The request budget settings: defaults, environment values, and refused values. */
class MicrosoftLimitsTest {

    @Test
    void anEmptyEnvironmentGivesTheDefaults() {
        MicrosoftLimits limits = MicrosoftLimits.fromEnvironment(Map.of());

        assertThat(limits).isEqualTo(MicrosoftLimits.DEFAULTS);
        assertThat(limits.maxInFlight()).isEqualTo(8);
        assertThat(limits.maxThrottleWait()).isEqualTo(Duration.ofSeconds(300));
        assertThat(limits.readRetries()).isEqualTo(4);
        assertThat(limits.readBackoff()).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void theEnvironmentSetsEachLimit() {
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(MicrosoftLimits.ENV_MAX_IN_FLIGHT, " 3 "))
                .maxInFlight()).isEqualTo(3);
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(
                MicrosoftLimits.ENV_MAX_IN_FLIGHT, "3",
                MicrosoftLimits.ENV_MAX_THROTTLE_WAIT_SECONDS, " 900 ",
                MicrosoftLimits.ENV_READ_RETRIES, " 2 ",
                MicrosoftLimits.ENV_READ_BACKOFF_MILLIS, "50")))
                .isEqualTo(new MicrosoftLimits(3, Duration.ofSeconds(900), 2, Duration.ofMillis(50)));
        // A blank value is an unset one; a wait of 0 is a setting, and so are 0 retries.
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(
                MicrosoftLimits.ENV_MAX_IN_FLIGHT, " ",
                MicrosoftLimits.ENV_MAX_THROTTLE_WAIT_SECONDS, " ",
                MicrosoftLimits.ENV_READ_RETRIES, " ",
                MicrosoftLimits.ENV_READ_BACKOFF_MILLIS, " ")))
                .isEqualTo(MicrosoftLimits.DEFAULTS);
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(
                MicrosoftLimits.ENV_MAX_THROTTLE_WAIT_SECONDS, "0")).maxThrottleWait()).isZero();
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(
                MicrosoftLimits.ENV_READ_RETRIES, "0")).readRetries()).isZero();
    }

    @Test
    void aValueThatIsNotALimitIsRefusedByName() {
        for (String value : new String[] {"many", "-1", "0", "2.5"}) {
            assertThatThrownBy(() -> MicrosoftLimits.fromEnvironment(
                    Map.of(MicrosoftLimits.ENV_MAX_IN_FLIGHT, value)))
                    .as("MICROSOFT_MAX_IN_FLIGHT=%s", value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("MICROSOFT_MAX_IN_FLIGHT");
        }
        for (String value : new String[] {"long", "-1", "2.5", "5m"}) {
            assertThatThrownBy(() -> MicrosoftLimits.fromEnvironment(
                    Map.of(MicrosoftLimits.ENV_MAX_THROTTLE_WAIT_SECONDS, value)))
                    .as("MICROSOFT_MAX_THROTTLE_WAIT_SECONDS=%s", value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("MICROSOFT_MAX_THROTTLE_WAIT_SECONDS");
        }
        for (String name : new String[] {"MICROSOFT_READ_RETRIES", "MICROSOFT_READ_BACKOFF_MILLIS"}) {
            for (String value : new String[] {"some", "-1", "2.5", "5s"}) {
                assertThatThrownBy(() -> MicrosoftLimits.fromEnvironment(Map.of(name, value)))
                        .as("%s=%s", name, value)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(name);
            }
        }
    }

    @Test
    void eachLimitCanBeReplaced() {
        assertThat(MicrosoftLimits.DEFAULTS.withMaxInFlight(2))
                .isEqualTo(new MicrosoftLimits(2, Duration.ofSeconds(300), 4, Duration.ofMillis(500)));
        assertThat(MicrosoftLimits.DEFAULTS.withMaxThrottleWait(Duration.ofMinutes(1)))
                .isEqualTo(new MicrosoftLimits(8, Duration.ofSeconds(60), 4, Duration.ofMillis(500)));
        assertThat(MicrosoftLimits.DEFAULTS.withReadRetries(1, Duration.ofSeconds(2)))
                .isEqualTo(new MicrosoftLimits(8, Duration.ofSeconds(300), 1, Duration.ofSeconds(2)));
        assertThatThrownBy(() -> MicrosoftLimits.DEFAULTS.withMaxInFlight(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MicrosoftLimits.DEFAULTS.withMaxThrottleWait(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
