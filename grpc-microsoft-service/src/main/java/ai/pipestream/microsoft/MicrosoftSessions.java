package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import io.grpc.Status;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The process connection (the environment) as an authorized Graph session, and the
 * HTTP client its Entra token requests and the SharePoint token requests of every
 * session send through, which {@link #close()} shuts down.
 */
final class MicrosoftSessions implements AutoCloseable {

    /** Connection id of the process connection. */
    static final String DEFAULT_CONNECTION_ID = "default";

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
        private final Map<String, String> driveSites = new ConcurrentHashMap<>();

        /**
         * Creates a session.
         *
         * @param connectionId the connection id receipts and ledger rows carry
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

        /** The connection id receipts and ledger rows carry. */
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

        /**
         * The site of a drive this session has read. A drive never moves to another site.
         *
         * @param driveId the drive id
         * @return the Graph site id, or {@code null} when the drive was not read yet
         */
        String driveSite(String driveId) {
            return driveSites.get(driveId);
        }

        /**
         * Keeps the site of a drive for {@link #driveSite}.
         *
         * @param driveId the drive id
         * @param siteId the Graph site id
         */
        void driveSite(String driveId, String siteId) {
            driveSites.put(driveId, siteId);
        }
    }

    private final MicrosoftConnectorConfig defaultConfig;
    private final Session defaultSession;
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
     */
    MicrosoftSessions(MicrosoftConnectorConfig defaultConfig, GraphFiles defaultFiles) {
        this(defaultConfig, defaultFiles, null);
    }

    /**
     * Creates the sessions of a process on a given HTTP client.
     *
     * @param defaultConfig the environment connection's credentials and endpoints
     * @param defaultFiles the environment connection's authorized Graph files API
     * @param http the HTTP client the sessions share, which {@link #close()} shuts
     *        down; {@code null} makes one on first use
     */
    MicrosoftSessions(MicrosoftConnectorConfig defaultConfig, GraphFiles defaultFiles, HttpClient http) {
        this.defaultConfig = Objects.requireNonNull(defaultConfig, "defaultConfig");
        this.defaultSession = new Session(DEFAULT_CONNECTION_ID, defaultConfig,
                Objects.requireNonNull(defaultFiles, "defaultFiles"), this::defaultAuth);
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
     * Shuts down the shared HTTP client. Token requests through it fail from then
     * on, and a sign-in that would need it is refused with {@code UNAVAILABLE}.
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
     * The process connection.
     *
     * @return the session
     */
    Session session() {
        return defaultSession;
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
