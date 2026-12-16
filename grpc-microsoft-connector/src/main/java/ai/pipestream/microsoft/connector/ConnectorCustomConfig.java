package ai.pipestream.microsoft.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Locale;

/**
 * GCA {@code CustomConfiguration.configuration} JSON decoded by this
 * adapter. The Graph Connector Agent does not interpret the string; we
 * do. The adapter reads through the connector platform's core: the
 * Microsoft credentials, sites and drives belong to the catalog connection
 * it names, not to this configuration.
 *
 * <pre>
 * {
 *   "target": "localhost:9098",
 *   "plaintext": true,
 *   "connectionId": "sharepoint-main",
 *   "folderPath": "/",
 *   "includeContent": false
 * }
 * </pre>
 *
 * @param target the core's gRPC {@code host:port}
 * @param plaintext {@code true} when the core channel is plaintext
 * @param connectionId the catalog connection crawled; empty when the JSON names none
 * @param folderPath only drive items under this folder; default {@code "/"}, the whole drive
 * @param includeContent whether file bytes are read for the items
 */
public record ConnectorCustomConfig(
        String target,
        boolean plaintext,
        String connectionId,
        String folderPath,
        boolean includeContent) {

    /** Environment variable for the core's gRPC target ({@code host:port}). */
    public static final String ENV_TARGET = "INTEGRATION_GRPC_TARGET";
    /** Environment variable for plaintext gRPC ({@code true}/{@code false}). */
    public static final String ENV_PLAINTEXT = "INTEGRATION_GRPC_PLAINTEXT";
    /** Default core target when neither JSON nor env supplies one. */
    public static final String DEFAULT_TARGET = "localhost:9098";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Trims {@code target} and {@code connectionId}, and defaults a blank
     * {@code folderPath} to {@code "/"}.
     */
    public ConnectorCustomConfig {
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("target is required (gRPC host:port of the connector platform core)");
        }
        target = target.trim();
        connectionId = connectionId == null ? "" : connectionId.trim();
        if (folderPath == null || folderPath.isBlank()) {
            folderPath = "/";
        }
    }

    /**
     * The catalog connection a crawl or a check reads.
     *
     * @return the connection id
     * @throws IllegalArgumentException when the configuration names none
     */
    public String requireConnectionId() {
        if (connectionId.isEmpty()) {
            throw new IllegalArgumentException("connectionId is required (the catalog connection to crawl)");
        }
        return connectionId;
    }

    /**
     * Config from process environment and {@link #DEFAULT_TARGET}, with no JSON
     * overlay.
     *
     * @return the default config
     */
    public static ConnectorCustomConfig defaults() {
        return parse("", null);
    }

    /**
     * Decode the admin-supplied JSON, falling back to process environment
     * and {@link #DEFAULT_TARGET}. Blank JSON is valid and means defaults.
     *
     * @param configuration GCA custom-configuration string, possibly blank
     * @param datasourceUrl GCA's datasource URL; a {@code host:port} or
     *        {@code grpc://host:port} there is the core's target
     * @return the resolved config
     */
    public static ConnectorCustomConfig parse(String configuration, String datasourceUrl) {
        String target = firstNonBlank(System.getenv(ENV_TARGET), DEFAULT_TARGET);
        boolean plaintext = parseBoolean(System.getenv(ENV_PLAINTEXT), true);
        String connectionId = "";
        String folderPath = "/";
        boolean includeContent = false;
        String json = configuration == null ? "" : configuration.trim();
        if (!json.isEmpty()) {
            JsonNode node;
            try {
                node = JSON.readTree(json);
            } catch (IOException e) {
                throw new IllegalArgumentException("custom configuration is not JSON: " + e.getMessage(), e);
            }
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("custom configuration must be a JSON object");
            }
            target = firstNonBlank(text(node, "target"), target);
            if (node.has("plaintext")) {
                plaintext = node.path("plaintext").asBoolean(plaintext);
            }
            connectionId = firstNonBlank(text(node, "connectionId"), connectionId);
            folderPath = firstNonBlank(text(node, "folderPath"), folderPath);
            if (node.has("includeContent")) {
                includeContent = node.path("includeContent").asBoolean(false);
            }
        }
        String fromDatasource = grpcTarget(datasourceUrl);
        if (!fromDatasource.isEmpty() && (target.equals(DEFAULT_TARGET) || json.isEmpty())) {
            // GCA's datasource URL is usually a SharePoint site. When an
            // admin puts host:port (or grpc://host:port) there instead, it
            // is the core's target, the only place
            // ValidateAuthentication can send one.
            target = fromDatasource;
        }
        return new ConnectorCustomConfig(target, plaintext, connectionId, folderPath, includeContent);
    }

    static String grpcTarget(String datasourceUrl) {
        if (datasourceUrl == null || datasourceUrl.isBlank()) {
            return "";
        }
        String value = datasourceUrl.trim();
        if (value.startsWith("grpc://")) {
            return value.substring("grpc://".length());
        }
        if (!value.contains("://") && value.contains(":")) {
            return value;
        }
        return "";
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : "";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static boolean parseBoolean(String value, boolean fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "1", "true", "yes" -> true;
            case "0", "false", "no" -> false;
            default -> fallback;
        };
    }
}
