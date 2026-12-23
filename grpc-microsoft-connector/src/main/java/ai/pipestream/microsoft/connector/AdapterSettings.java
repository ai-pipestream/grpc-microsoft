package ai.pipestream.microsoft.connector;

import ai.pipestream.server.BearerTokens;
import ai.pipestream.server.TextScan;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import microsoft.graph.connectors.contracts.grpc.AuthenticationData;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;

/**
 * What the process's environment sets for the adapter, and no request
 * changes: the core it calls, the connections it crawls, and the secrets it
 * takes from the agent.
 *
 * @param coreTarget the core's gRPC {@code host:port}
 * @param connectionIds the ids of the catalog connections the adapter crawls; at least one
 * @param agentSecrets the secrets a request may carry as its Basic password; at least one
 */
public record AdapterSettings(String coreTarget, Set<String> connectionIds, BearerTokens agentSecrets) {

    /** Environment variable for the core's gRPC target ({@code host:port}). */
    public static final String ENV_TARGET = "INTEGRATION_GRPC_TARGET";
    /** The core called when {@link #ENV_TARGET} is unset. */
    public static final String DEFAULT_TARGET = "localhost:9098";
    /** Environment variable for the ids of the connections the adapter crawls, separated by commas. */
    public static final String ENV_CONNECTION_IDS = "CONNECTOR_CONNECTION_IDS";
    /** Environment variable for the secrets the adapter takes from the agent, separated by commas. */
    public static final String ENV_AGENT_SECRETS = "CONNECTOR_AGENT_SECRETS";

    /**
     * Checks that there is a core, a connection and a secret.
     *
     * @throws IllegalArgumentException naming the variable that is not set
     */
    public AdapterSettings {
        if (coreTarget.isBlank()) {
            throw new IllegalArgumentException(ENV_TARGET + " names no host:port");
        }
        if (connectionIds.isEmpty()) {
            throw new IllegalArgumentException(ENV_CONNECTION_IDS
                    + " must name the catalog connections this adapter crawls, separated by commas");
        }
        if (agentSecrets.isEmpty()) {
            throw new IllegalArgumentException(ENV_AGENT_SECRETS
                    + " must hold the secret the agent sends as its Basic password, or several separated by commas");
        }
        connectionIds = Set.copyOf(connectionIds);
    }

    /**
     * Reads the settings of a process.
     *
     * @param env its environment
     * @return the settings
     * @throws IllegalArgumentException naming the variable that is required and not set, or that
     *         holds an empty entry or a secret with a character other than visible ASCII
     */
    public static AdapterSettings from(Map<String, String> env) {
        String target = env.getOrDefault(ENV_TARGET, "").strip();
        String ids = env.getOrDefault(ENV_CONNECTION_IDS, "").strip();
        Set<String> connections = new LinkedHashSet<>();
        if (!ids.isEmpty()) {
            for (String id : TextScan.splitLiteral(ids, ",")) {
                if (id.isBlank()) {
                    throw new IllegalArgumentException(ENV_CONNECTION_IDS + " holds an empty connection id");
                }
                connections.add(id.strip());
            }
        }
        return new AdapterSettings(target.isEmpty() ? DEFAULT_TARGET : target, connections,
                BearerTokens.from(env, ENV_AGENT_SECRETS));
    }

    /**
     * Whether a request comes from the agent: its Basic password is one of
     * the secrets. The user name is not looked at.
     *
     * @param credentials the credentials of the request
     * @return whether they hold an accepted secret
     */
    boolean fromAgent(AuthenticationData credentials) {
        return credentials.hasBasicCredential()
                && agentSecrets.accepts("Bearer " + credentials.getBasicCredential().getSecret());
    }

    /**
     * The custom configuration of a request.
     *
     * @param custom the string the administrator entered
     * @return the configuration
     * @throws IllegalArgumentException when it cannot be read, or names a connection this adapter does not crawl
     */
    ConnectorCustomConfig configuration(CustomConfiguration custom) {
        ConnectorCustomConfig config = ConnectorCustomConfig.parse(custom.getConfiguration());
        if (!config.connectionId().isEmpty() && !connectionIds.contains(config.connectionId())) {
            throw new IllegalArgumentException("connection " + config.connectionId()
                    + " is not one this adapter crawls (" + ENV_CONNECTION_IDS + ")");
        }
        return config;
    }
}
