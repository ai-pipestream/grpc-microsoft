package ai.pipestream.microsoft.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AdapterSettingsTest {

    private static final Map<String, String> COMPLETE = Map.of(
            AdapterSettings.ENV_TARGET, "core:9098",
            AdapterSettings.ENV_CONNECTION_IDS, "sharepoint-main, hr-site",
            AdapterSettings.ENV_AGENT_SECRETS, "new-secret, old-secret");

    @Test
    void readsTheCoreTheConnectionsAndTheSecrets() {
        AdapterSettings settings = AdapterSettings.from(COMPLETE);

        assertThat(settings.coreTarget()).isEqualTo("core:9098");
        assertThat(settings.connectionIds()).containsExactlyInAnyOrder("sharepoint-main", "hr-site");
        assertThat(settings.fromAgent(FakeIntegrationCore.basic("new-secret"))).isTrue();
        assertThat(settings.fromAgent(FakeIntegrationCore.basic("old-secret"))).isTrue();
        assertThat(settings.fromAgent(FakeIntegrationCore.basic("new-secret, old-secret"))).isFalse();
        assertThat(settings.toString()).doesNotContain("new-secret", "old-secret");
    }

    @Test
    void theCoreIsOnThisComputerWhenNoneIsNamed() {
        assertThat(AdapterSettings.from(with(AdapterSettings.ENV_TARGET, " ")).coreTarget())
                .isEqualTo("localhost:9098");
    }

    @ParameterizedTest
    @ValueSource(strings = {AdapterSettings.ENV_CONNECTION_IDS, AdapterSettings.ENV_AGENT_SECRETS})
    void aProcessWithoutAConnectionOrASecretDoesNotStart(String variable) {
        Map<String, String> unset = new HashMap<>(COMPLETE);
        unset.remove(variable);

        assertThatThrownBy(() -> AdapterSettings.from(unset)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable);
        assertThatThrownBy(() -> AdapterSettings.from(with(variable, "  "))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            CONNECTOR_CONNECTION_IDS | sharepoint-main,,hr-site
            CONNECTOR_CONNECTION_IDS | sharepoint-main,
            CONNECTOR_AGENT_SECRETS  | hunter22,
            CONNECTOR_AGENT_SECRETS  | hunter22 with-a-space
            CONNECTOR_AGENT_SECRETS  | hunter22é
            """)
    void aListWithAnEntryThatCannotBeUsedIsRefusedWithoutShowingASecret(String variable, String value) {
        assertThatThrownBy(() -> AdapterSettings.from(with(variable, value)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable)
                .message().doesNotContain("hunter22");
    }

    private static Map<String, String> with(String variable, String value) {
        Map<String, String> env = new HashMap<>(COMPLETE);
        env.put(variable, value);
        return env;
    }
}
