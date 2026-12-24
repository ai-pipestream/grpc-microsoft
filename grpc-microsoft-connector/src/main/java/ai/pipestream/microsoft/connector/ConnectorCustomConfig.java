package ai.pipestream.microsoft.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Set;

/**
 * GCA {@code CustomConfiguration.configuration} JSON decoded by this
 * adapter. The Graph Connector Agent does not interpret the string; we
 * do. The adapter reads through the connector platform's core: the
 * Microsoft credentials, sites and drives belong to the catalog connection
 * it names, not to this configuration.
 *
 * <pre>
 * {
 *   "connectionId": "sharepoint-main",
 *   "folderPath": "/",
 *   "includeContent": false
 * }
 * </pre>
 *
 * @param connectionId the catalog connection crawled; empty when the JSON names none
 * @param folderPath only drive items under this folder; default {@code "/"}, the whole drive
 * @param includeContent whether file bytes are read for the items
 */
public record ConnectorCustomConfig(
        String connectionId,
        String folderPath,
        boolean includeContent) {

    private static final String CONNECTION_ID = "connectionId";
    private static final String FOLDER_PATH = "folderPath";
    private static final String INCLUDE_CONTENT = "includeContent";
    private static final Set<String> FIELDS = Set.of(CONNECTION_ID, FOLDER_PATH, INCLUDE_CONTENT);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Trims {@code connectionId}, and defaults a blank {@code folderPath} to {@code "/"}. */
    public ConnectorCustomConfig {
        connectionId = connectionId.strip();
        if (folderPath.isBlank()) {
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

    /** Whether the drives are crawled whole: the folder path is the root. */
    boolean wholeDrives() {
        return folderPath.equals("/");
    }

    /**
     * Decodes the JSON the administrator entered.
     *
     * @param configuration GCA custom-configuration string; blank for the defaults
     * @return the config
     * @throws IllegalArgumentException when it is not a JSON object, holds a field this adapter
     *         does not have, or holds a value of another type than its field's
     */
    public static ConnectorCustomConfig parse(String configuration) {
        if (configuration.isBlank()) {
            return new ConnectorCustomConfig("", "", false);
        }
        JsonNode node;
        try {
            node = JSON.readTree(configuration);
        } catch (IOException e) {
            throw new IllegalArgumentException("custom configuration is not JSON: " + e.getMessage(), e);
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("custom configuration must be a JSON object");
        }
        node.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) {
                throw new IllegalArgumentException("custom configuration has no field \"" + field + "\"");
            }
        });
        return new ConnectorCustomConfig(text(node, CONNECTION_ID), text(node, FOLDER_PATH), includeContent(node));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isMissingNode() && !value.isTextual()) {
            throw new IllegalArgumentException(field + " must be a string");
        }
        return value.asText();
    }

    private static boolean includeContent(JsonNode node) {
        JsonNode value = node.path(INCLUDE_CONTENT);
        if (!value.isMissingNode() && !value.isBoolean()) {
            throw new IllegalArgumentException(INCLUDE_CONTENT + " must be true or false");
        }
        return value.asBoolean();
    }
}
