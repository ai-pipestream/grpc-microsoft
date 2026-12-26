package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Deletes from the test tenant what the live tests made there, by id or by the names they give. */
final class LiveLeftovers {

    /** How the description of every Entra group of a live test ends. */
    static final String NOTE = " created by a live test run; safe to delete";
    /** How long Entra may answer that a new group does not exist. */
    private static final Duration KNOWN_WITHIN = Duration.ofMinutes(10);
    private static final Duration BETWEEN_TRIES = Duration.ofSeconds(2);

    private LiveLeftovers() {
    }

    /** A Graph client of the test app, from the environment. */
    static GraphClient client() {
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        return new GraphClient(config.graphBaseUrl(),
                new GraphAuth(config.authConfig()).tokens(GraphAuth.GRAPH_SCOPE), AuthMode.AUTH_MODE_APPLICATION);
    }

    /**
     * Deletes the folders at the root of the site's document library whose name starts as given.
     *
     * @param siteId the test site
     * @param prefix how the names start
     * @return the names
     */
    static List<String> folders(String siteId, String prefix) throws IOException, InterruptedException {
        List<String> deleted = new ArrayList<>();
        try (GraphClient graph = client()) {
            String driveId = graph.get("/sites/" + GraphPaths.site(siteId) + "/drive?$select=id").path("id").asString();
            for (JsonNode item : new GraphFiles(graph).childrenAll(driveId, "/")) {
                String name = item.path("name").asString();
                if (item.has("folder") && name.startsWith(prefix)) {
                    graph.delete("/drives/" + driveId + "/items/" + item.path("id").asString());
                    deleted.add(name);
                }
            }
        }
        return deleted;
    }

    /**
     * Deletes the Entra groups of earlier runs.
     *
     * @param graph sends the requests
     * @param prefix how their names start; their description ends with {@link #NOTE}
     * @return the names
     */
    static List<String> groups(GraphClient graph, String prefix) throws IOException, InterruptedException {
        List<String> deleted = new ArrayList<>();
        for (JsonNode group : graph.get("/groups?$filter=startswith(displayName,'" + prefix
                + "')&$select=id,displayName,description&$top=999").path("value")) {
            if (group.path("description").asString("").endsWith(NOTE) && deleted(graph, group.path("id").asString())) {
                deleted.add(group.path("displayName").asString());
            }
        }
        return deleted;
    }

    /** Deletes an Entra group, trying again while Entra does not know it yet. */
    static void group(GraphClient graph, String groupId) throws IOException, InterruptedException {
        Instant end = Instant.now().plus(KNOWN_WITHIN);
        while (!deleted(graph, groupId)) {
            if (Instant.now().isAfter(end)) {
                throw new AssertionError("Entra does not know the group " + groupId + ", so it was not deleted");
            }
            Thread.sleep(BETWEEN_TRIES);
        }
    }

    /** Deletes an Entra group; false when Entra answers that there is none. */
    private static boolean deleted(GraphClient graph, String groupId) throws IOException, InterruptedException {
        try {
            graph.delete("/groups/" + groupId);
            return true;
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                return false;
            }
            throw e;
        }
    }
}
