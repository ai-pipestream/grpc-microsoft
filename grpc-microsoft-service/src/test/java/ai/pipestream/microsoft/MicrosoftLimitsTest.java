package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The request budget settings: defaults, environment values, and refused values. */
class MicrosoftLimitsTest {

    @Test
    void anEmptyEnvironmentGivesTheDefaults() {
        MicrosoftLimits limits = MicrosoftLimits.fromEnvironment(Map.of());

        assertThat(limits).isEqualTo(MicrosoftLimits.DEFAULTS);
        assertThat(limits.maxInFlight()).isEqualTo(8);
    }

    @Test
    void theEnvironmentSetsEachLimit() {
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(MicrosoftLimits.ENV_MAX_IN_FLIGHT, " 3 "))
                .maxInFlight()).isEqualTo(3);
        // A blank value is an unset one.
        assertThat(MicrosoftLimits.fromEnvironment(Map.of(MicrosoftLimits.ENV_MAX_IN_FLIGHT, " ")))
                .isEqualTo(MicrosoftLimits.DEFAULTS);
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
    }

    @Test
    void theNumberInFlightCanBeReplaced() {
        assertThat(MicrosoftLimits.DEFAULTS.withMaxInFlight(2).maxInFlight()).isEqualTo(2);
        assertThatThrownBy(() -> MicrosoftLimits.DEFAULTS.withMaxInFlight(0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
