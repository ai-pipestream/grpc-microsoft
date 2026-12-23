package ai.pipestream.microsoft.connector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorCustomConfigTest {

    @Test
    void blankJsonUsesDefaults() {
        ConnectorCustomConfig config = ConnectorCustomConfig.parse(" ");

        assertThat(config.connectionId()).isEmpty();
        assertThat(config.folderPath()).isEqualTo("/");
        assertThat(config.includeContent()).isFalse();
    }

    @Test
    void parsesAdminJson() {
        ConnectorCustomConfig config = ConnectorCustomConfig.parse("""
                {
                  "connectionId": " sharepoint-main ",
                  "folderPath": "/Shared",
                  "includeContent": true
                }
                """);

        assertThat(config.connectionId()).isEqualTo("sharepoint-main");
        assertThat(config.requireConnectionId()).isEqualTo("sharepoint-main");
        assertThat(config.folderPath()).isEqualTo("/Shared");
        assertThat(config.includeContent()).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            not-json                                                | not JSON
            ["connectionId"]                                        | JSON object
            {"connectionId":"a","target":"localhost:9098"}          | "target"
            {"conectionId":"a"}                                     | "conectionId"
            {"connectionId":7}                                      | connectionId must be a string
            {"connectionId":"a","folderPath":null}                  | folderPath must be a string
            {"connectionId":"a","includeContent":"yes"}             | includeContent must be true or false
            """)
    void refusesWhatItCannotUseAndNamesIt(String configuration, String named) {
        assertThatThrownBy(() -> ConnectorCustomConfig.parse(configuration))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(named);
    }

    @Test
    void aCrawlNeedsTheConnectionItReads() {
        assertThatThrownBy(() -> ConnectorCustomConfig.parse("{}").requireConnectionId())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connectionId");
    }
}
