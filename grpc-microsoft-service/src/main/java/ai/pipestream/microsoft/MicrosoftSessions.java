package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.sync.v1.Connection;
import ai.pipestream.sync.v1.ConnectionKind;
import ai.pipestream.sync.v1.ConnectionServiceGrpc;
import ai.pipestream.sync.v1.GetConnectionRequest;
import ai.pipestream.sync.v1.RecordProbeRequest;
import io.grpc.Status;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Resolves a request's {@code connection_id} to an authorized Graph session: the
 * process-default (environment) connection, a catalog connection read from
 * {@code ConnectionService} (secret or certificate included, held in memory only), or an
 * unsaved inline credential set for {@code ProbeConnection}. Catalog and inline
 * sessions use the client-credentials flow against the default config's
 * authority and Graph endpoint, so their auth mode is application.
 */
final class MicrosoftSessions {

    /** Catalog id that means the process-default connection. */
    static final String DEFAULT_CONNECTION_ID = SyncTableMicrosoftChangeSink.DEFAULT_CONNECTION_ID;

    /**
     * One resolved connection. It keeps the token suppliers made for it, so a
     * session that replaces it starts with none.
     */
    static final class Session {

        private final String connectionId;
        private final MicrosoftConnectorConfig config;
        private final GraphFiles files;
        private final Map<String, Supplier<String>> resourceTokens = new ConcurrentHashMap<>();

        /**
         * Creates a session.
         *
         * @param connectionId catalog id, {@link #DEFAULT_CONNECTION_ID}, or empty for an
         *        inline probe
         * @param config the connection's credentials and crawl scope (site id, drive
         *        allowlist)
         * @param files the authorized Graph files API
         */
        Session(String connectionId, MicrosoftConnectorConfig config, GraphFiles files) {
            this.connectionId = connectionId;
            this.config = config;
            this.files = files;
        }

        /** Catalog id, {@link #DEFAULT_CONNECTION_ID}, or empty for an inline probe. */
        String connectionId() {
            return connectionId;
        }

        /** The connection's credentials and crawl scope. */
        MicrosoftConnectorConfig config() {
            return config;
        }

        /** The authorized Graph files API. */
        GraphFiles files() {
            return files;
        }

        GraphClient graph() {
            return files.client();
        }

        GraphPager pager() {
            return new GraphPager(files.client());
        }

        AuthMode authMode() {
            return files.client().authMode();
        }

        /**
         * This session's token supplier for a resource other than Graph.
         *
         * @param resource scheme and host of the resource
         * @param create makes the supplier on the first call for {@code resource}
         * @return the supplier, the same one on every call
         */
        Supplier<String> resourceTokens(String resource, Function<String, Supplier<String>> create) {
            return resourceTokens.computeIfAbsent(resource, create);
        }
    }

    private record Cached(long updatedAtSeconds, Session session) {
    }

    private final MicrosoftConnectorConfig defaultConfig;
    private final Session defaultSession;
    private final ConnectionServiceGrpc.ConnectionServiceBlockingStub connections;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    MicrosoftSessions(MicrosoftConnectorConfig defaultConfig, GraphFiles defaultFiles,
            ConnectionServiceGrpc.ConnectionServiceBlockingStub connections) {
        this.defaultConfig = Objects.requireNonNull(defaultConfig, "defaultConfig");
        this.defaultSession = new Session(DEFAULT_CONNECTION_ID, defaultConfig,
                Objects.requireNonNull(defaultFiles, "defaultFiles"));
        this.connections = connections;
    }

    /**
     * The session for {@code connectionId}.
     *
     * @param connectionId empty or {@code default} = the environment connection
     * @return the session
     */
    Session resolve(String connectionId) {
        if (connectionId == null || connectionId.isBlank()
                || connectionId.equals(DEFAULT_CONNECTION_ID)) {
            return defaultSession;
        }
        if (connections == null) {
            throw Status.FAILED_PRECONDITION
                    .withDescription("connection_id " + connectionId
                            + " needs ConnectionService, which is not configured")
                    .asRuntimeException();
        }
        Connection row = connections.getConnection(GetConnectionRequest.newBuilder()
                .setConnectionId(connectionId)
                .setIncludeSecret(true)
                .build()).getConnection();
        if (row.getKind() != ConnectionKind.CONNECTION_KIND_UNSPECIFIED
                && row.getKind() != ConnectionKind.CONNECTION_KIND_MICROSOFT) {
            throw Status.INVALID_ARGUMENT
                    .withDescription("connection " + connectionId + " is not a Microsoft connection")
                    .asRuntimeException();
        }
        if (row.getTenantId().isBlank() || row.getClientId().isBlank()
                || (row.getClientSecret().isBlank() && row.getClientCertificatePem().isBlank())) {
            throw Status.FAILED_PRECONDITION
                    .withDescription("connection " + connectionId + " is missing credentials")
                    .asRuntimeException();
        }
        long updated = row.getUpdatedAt().getSeconds();
        return cache.compute(connectionId, (id, cached) ->
                cached != null && cached.updatedAtSeconds() == updated
                        ? cached : new Cached(updated, session(row))).session();
    }

    private Session session(Connection row) {
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.builder()
                .tenantId(row.getTenantId())
                .clientId(row.getClientId())
                .clientSecret(row.getClientSecret())
                .clientCertificatePem(row.getClientCertificatePem())
                .siteId(row.getSiteId())
                .driveIds(row.getDriveIdsList())
                .graphBaseUrl(defaultConfig.graphBaseUrl())
                .authority(defaultConfig.authority())
                .build();
        return new Session(row.getConnectionId(), config, clientCredentials(config));
    }

    /**
     * A throwaway session for an unsaved credential set.
     *
     * @param tenantId Entra tenant
     * @param clientId application id
     * @param clientSecret client secret; never logged
     * @param clientCertificatePem private key and certificate in PEM; never logged
     * @return the session
     */
    Session inline(String tenantId, String clientId, String clientSecret, String clientCertificatePem) {
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.builder()
                .tenantId(tenantId)
                .clientId(clientId)
                .clientSecret(clientSecret)
                .clientCertificatePem(clientCertificatePem)
                .graphBaseUrl(defaultConfig.graphBaseUrl())
                .authority(defaultConfig.authority())
                .build();
        return new Session("", config, clientCredentials(config));
    }

    /**
     * Records a probe result on the catalog row; best effort.
     *
     * @param connectionId catalog id; blank or default skips
     * @param ok whether the probe worked
     * @param errorMessage failure detail (already scrubbed of secrets)
     */
    void recordProbe(String connectionId, boolean ok, String errorMessage) {
        if (connections == null || connectionId == null || connectionId.isBlank()
                || connectionId.equals(DEFAULT_CONNECTION_ID)) {
            return;
        }
        try {
            RecordProbeRequest.Builder record = RecordProbeRequest.newBuilder()
                    .setConnectionId(connectionId)
                    .setOk(ok);
            if (!ok && errorMessage != null) {
                record.setErrorMessage(errorMessage);
            }
            connections.recordProbe(record.build());
        } catch (RuntimeException ignored) {
            // catalog status is best-effort
        }
    }

    private static GraphFiles clientCredentials(MicrosoftConnectorConfig config) {
        GraphAuth auth = new GraphAuth(config.authConfig());
        return new GraphFiles(new GraphClient(config.graphBaseUrl(), tokenSupplier(auth),
                AuthMode.AUTH_MODE_APPLICATION));
    }

    /**
     * A lazily refreshed client-credentials token. A token failure surfaces as an
     * {@link IllegalStateException} whose message never carries the secret.
     *
     * @param auth the Entra helper
     * @return the bearer supplier
     */
    static Supplier<String> tokenSupplier(GraphAuth auth) {
        return tokenSupplier(auth, GraphAuth.GRAPH_SCOPE);
    }

    /**
     * A lazily refreshed client-credentials token for one resource.
     *
     * @param auth the Entra helper
     * @param scope the resource's {@code .default} scope
     * @return the bearer supplier
     */
    static Supplier<String> tokenSupplier(GraphAuth auth, String scope) {
        return auth.tokens(scope);
    }
}
