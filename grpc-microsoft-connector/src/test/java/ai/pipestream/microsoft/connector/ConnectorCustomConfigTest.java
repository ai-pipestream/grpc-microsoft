package ai.pipestream.microsoft.connector;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorCustomConfigTest {

    @Test
    void blankJsonUsesDefaults() {
        ConnectorCustomConfig config = ConnectorCustomConfig.parse("", null);

        assertThat(config.target()).isEqualTo(ConnectorCustomConfig.DEFAULT_TARGET);
        assertThat(config.plaintext()).isTrue();
        assertThat(config.connectionId()).isEmpty();
        assertThat(config.folderPath()).isEqualTo("/");
        assertThat(config.includeContent()).isFalse();
    }

    @Test
    void parsesAdminJson() {
        ConnectorCustomConfig config = ConnectorCustomConfig.parse("""
                {
                  "target": "integration:9098",
                  "plaintext": false,
                  "connectionId": " sharepoint-main ",
                  "folderPath": "/Shared",
                  "includeContent": true
                }
                """, "https://contoso.sharepoint.com");

        assertThat(config.target()).isEqualTo("integration:9098");
        assertThat(config.plaintext()).isFalse();
        assertThat(config.connectionId()).isEqualTo("sharepoint-main");
        assertThat(config.requireConnectionId()).isEqualTo("sharepoint-main");
        assertThat(config.folderPath()).isEqualTo("/Shared");
        assertThat(config.includeContent()).isTrue();
    }

    @Test
    void rejectsNonJson() {
        assertThatThrownBy(() -> ConnectorCustomConfig.parse("not-json", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not JSON");
    }

    @Test
    void aCrawlNeedsTheConnectionItReads() {
        assertThat(ConnectorCustomConfig.DEFAULT_TARGET).isEqualTo("localhost:9098");
        assertThatThrownBy(() -> ConnectorCustomConfig.parse("{}", null).requireConnectionId())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connectionId");
    }

    @Test
    void hostPortDatasourceUrlIsTheGrpcTarget() {
        ConnectorCustomConfig config = ConnectorCustomConfig.parse("", "127.0.0.1:9098");
        assertThat(config.target()).isEqualTo("127.0.0.1:9098");
        assertThat(ConnectorCustomConfig.parse("", "grpc://integration:9098").target())
                .isEqualTo("integration:9098");
        assertThat(ConnectorCustomConfig.parse("", "https://contoso.sharepoint.com").target())
                .isEqualTo(ConnectorCustomConfig.DEFAULT_TARGET);
    }
}
