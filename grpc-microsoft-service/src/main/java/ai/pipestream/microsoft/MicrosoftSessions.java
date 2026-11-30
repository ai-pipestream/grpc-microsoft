package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.sync.v1.Connection;
import ai.pipestream.sync.v1.ConnectionKind;
import ai.pipestream.sync.v1.ConnectionServiceGrpc;
import ai.pipestream.sync.v1.GetConnectionRequest;
import ai.pipestream.sync.v1.RecordProbeRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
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
 * authority and Graph endpoint, so their auth mode is application. Each has a
 * client of its own with the request limits of the default connection's client.
 *
 * <p>Every catalog and inline session, and the SharePoint token requests of every
 * session, send through one HTTP client, which {@link #close()} shuts down. Each
 * session keeps its own tokens. A catalog session is replaced when its row's
 * {@code updated_at} changes and dropped when the catalog answers
 * {@code NOT_FOUND} for its id.</p>
 */
final class MicrosoftSessions implements AutoCloseable {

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
        private final Supplier<GraphAuth> auth;
        private final Map<String, Supplier<String>> resourceTokens = new ConcurrentHashMap<>();

        /**
         * Creates a session.
         *
         * @param connectionId catalog id, {@link #DEFAULT_CONNECTION_ID}, or empty for an
         *        inline probe
         * @param config the connection's credentials and crawl scope (site id, drive
         *        allowlist)
         * @param files the authorized Graph files API
         * @param auth supplies the Entra helper that signs in with {@code config}'s
         *        credentials
         */
        Session(String connectionId, MicrosoftConnectorConfig config, GraphFiles files,
                Supplier<GraphAuth> auth) {
            this.connectionId = connectionId;
            this.config = config;
            this.files = files;
            this.auth = auth;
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

        /**
         * The Entra helper that signs in with this connection's credentials.
         *
         * @return the helper, on the HTTP client the sessions share
         */
        GraphAuth auth() {
            return auth.get();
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
    /** The HTTP client the sessions share; {@code null} until the first use of one that is made here. */
    private HttpClient http;
    /** The default connection's Entra helper; {@code null} until its first use. */
    private GraphAuth defaultAuth;
    private boolean closed;

    /**
     * Creates the sessions of a process. The shared HTTP client is made on first use.
     *
     * @param defaultConfig the environment connection's credentials and endpoints
     * @param defaultFiles the environment connection's authorized Graph files API
     * @param connections {@code ConnectionService} stub; {@code null} when no catalog
     *        is configured
     */
    MicrosoftSessions(MicrosoftConnectorConfig defaultConfig, GraphFiles defaultFiles,
            ConnectionServiceGrpc.ConnectionServiceBlockingStub connections) {
        this(defaultConfig, defaultFiles, connections, null);
    }

    /**
     * Creates the sessions of a process on a given HTTP client.
     *
     * @param defaultConfig the environment connection's credentials and endpoints
     * @param defaultFiles the environment connection's authorized Graph files API
     * @param connections {@code ConnectionService} stub; {@code null} when no catalog
     *        is configured
     * @param http the HTTP client the sessions share, which {@link #close()} shuts
     *        down; {@code null} makes one on first use
     */
    MicrosoftSessions(MicrosoftConnectorConfig defaultConfig, GraphFiles defaultFiles,
            ConnectionServiceGrpc.ConnectionServiceBlockingStub connections, HttpClient http) {
        this.defaultConfig = Objects.requireNonNull(defaultConfig, "defaultConfig");
        this.defaultSession = new Session(DEFAULT_CONNECTION_ID, defaultConfig,
                Objects.requireNonNull(defaultFiles, "defaultFiles"), this::defaultAuth);
        this.connections = connections;
        this.http = http;
    }

    /**
     * An HTTP client with the connect timeout every Graph and Entra call uses.
     *
     * @return a new client; the caller shuts it down
     */
    static HttpClient newHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }

    /**
     * Shuts down the shared HTTP client. Requests of catalog and inline sessions
     * fail from then on, and a session that would have to be built is refused with
     * {@code UNAVAILABLE}.
     */
    @Override
    public synchronized void close() {
        closed = true;
        if (http != null) {
            http.shutdownNow();
        }
    }

    private synchronized HttpClient http() {
        if (closed) {
            throw Status.UNAVAILABLE.withDescription("the service is shut down").asRuntimeException();
        }
        if (http == null) {
            http = newHttpClient();
        }
        return http;
    }

    private synchronized GraphAuth defaultAuth() {
        if (defaultAuth == null) {
            defaultAuth = new GraphAuth(defaultConfig.authConfig(), http());
        }
        return defaultAuth;
    }

    /**
     * How many catalog connections have a session now.
     *
     * @return the number of cached sessions
     */
    int cachedSessions() {
        return cache.size();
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
        Connection row;
        try {
            row = connections.getConnection(GetConnectionRequest.newBuilder()
                    .setConnectionId(connectionId)
                    .setIncludeSecret(true)
                    .build()).getConnection();
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                cache.remove(connectionId);
            }
            throw e;
        }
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
        return clientCredentials(row.getConnectionId(), config);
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
        return clientCredentials("", config);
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

    /** A client-credentials session whose Entra and Graph calls send through the shared HTTP client. */
    private Session clientCredentials(String connectionId, MicrosoftConnectorConfig config) {
        HttpClient shared = http();
        GraphAuth auth = new GraphAuth(config.authConfig(), shared);
        GraphFiles files = new GraphFiles(new GraphClient(config.graphBaseUrl(), tokenSupplier(auth),
                AuthMode.AUTH_MODE_APPLICATION, shared::send, defaultSession.graph().limits()));
        return new Session(connectionId, config, files, () -> auth);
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
