package ai.pipestream.microsoft;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Microsoft Entra OAuth2 for Graph, with no SDK: the two token flows a headless toolkit
 * needs. <b>Client credentials</b> (an app registration with a secret and application
 * permissions) is the service lane — connector ingestion, scheduled crawls.
 * <b>Device code</b> (a public-client registration, delegated permissions) is the operator
 * lane — sign in as yourself from any terminal, no browser on this machine required.
 *
 * <p>Tokens stay in memory. Persisting a refresh token is credential storage and therefore
 * the operator's deliberate act, never this class's default.</p>
 *
 * <p>An instance built without an HTTP client makes its own and {@link #close()} shuts
 * that client down. An instance built on a given HTTP client leaves it open.</p>
 */
public final class GraphAuth implements AutoCloseable {

    /**
     * Where tokens come from; override {@code authority} only in tests.
     *
     * @param authority Entra authority host; blank becomes
     *        {@code https://login.microsoftonline.com}
     * @param tenantId Microsoft Entra tenant id
     * @param clientId application (client) id
     * @param clientSecret client secret; {@code null} for delegated (device-code)
     *        flows and when a certificate is used
     * @param certificate certificate credential; {@code null} when a secret is
     *        used. Wins over the secret when both are set.
     */
    public record Config(String authority, String tenantId, String clientId,
                         String clientSecret, ClientCertificate certificate) {

        /**
         * Defaults a blank {@code authority} to the public-cloud login host and
         * requires {@code tenantId} and {@code clientId}.
         */
        public Config {
            authority = authority == null || authority.isBlank()
                    ? "https://login.microsoftonline.com" : GraphLinks.stripTrailingSlashes(authority);
            Objects.requireNonNull(tenantId, "tenantId");
            Objects.requireNonNull(clientId, "clientId");
        }

        /**
         * A config with no certificate.
         *
         * @param authority Entra authority host; blank becomes the public cloud
         * @param tenantId Microsoft Entra tenant id
         * @param clientId application (client) id
         * @param clientSecret client secret; {@code null} for delegated flows
         */
        public Config(String authority, String tenantId, String clientId, String clientSecret) {
            this(authority, tenantId, clientId, clientSecret, null);
        }

        /**
         * A public-client config for the device-code (delegated) flow.
         *
         * @param tenantId Microsoft Entra tenant id
         * @param clientId application (client) id
         * @return a config with no client secret
         */
        public static Config delegated(String tenantId, String clientId) {
            return new Config(null, tenantId, clientId, null);
        }

        /**
         * A confidential-client config for the client-credentials flow.
         *
         * @param tenantId Microsoft Entra tenant id
         * @param clientId application (client) id
         * @param clientSecret client secret
         * @return a config with a required client secret
         */
        public static Config application(String tenantId, String clientId, String clientSecret) {
            return new Config(null, tenantId, clientId,
                    Objects.requireNonNull(clientSecret, "clientSecret"));
        }
    }

    /**
     * An issued token; {@code refreshToken} is null in the client-credentials
     * flow.
     *
     * @param accessToken bearer token for Graph
     * @param expiresAt when the access token expires
     * @param refreshToken delegated refresh token; {@code null} for client
     *        credentials
     */
    public record Token(String accessToken, Instant expiresAt, String refreshToken) {

        /**
         * Whether the access token is expired or within 60 seconds of expiry.
         *
         * @return {@code true} when a refresh is due
         */
        public boolean expired() {
            return Instant.now().isAfter(expiresAt.minusSeconds(60));
        }
    }

    /**
     * What the operator must do to finish a device-code sign-in.
     *
     * @param verificationUri URL the operator opens
     * @param userCode code the operator enters there
     * @param message human-readable instruction from Entra
     */
    public record DeviceCodePrompt(String verificationUri, String userCode, String message) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** The scope of every Graph application permission the app holds. */
    public static final String GRAPH_SCOPE = "https://graph.microsoft.com/.default";

    private final Config config;
    private final HttpClient http;
    /** Whether {@link #http} was made by this instance. */
    private final boolean ownsHttp;

    /**
     * Builds an auth helper with an HTTP client of its own, which {@link #close()}
     * shuts down.
     *
     * @param config tenant, client, and optional secret
     */
    public GraphAuth(Config config) {
        this(config, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build(), true);
    }

    /**
     * Builds an auth helper that sends through {@code http} and never closes it.
     *
     * @param config tenant, client, and optional secret
     * @param http sends the token requests
     */
    GraphAuth(Config config, HttpClient http) {
        this(config, http, false);
    }

    private GraphAuth(Config config, HttpClient http, boolean ownsHttp) {
        this.config = Objects.requireNonNull(config, "config");
        this.http = Objects.requireNonNull(http, "http");
        this.ownsHttp = ownsHttp;
    }

    /**
     * Shuts down the HTTP client this instance made; token requests still running
     * fail. Does nothing when the HTTP client was given to the constructor.
     */
    @Override
    public void close() {
        if (ownsHttp) {
            http.shutdownNow();
        }
    }

    /**
     * A lazily refreshed client-credentials token for one resource. A token
     * failure surfaces as an {@link IllegalStateException} whose message never
     * carries the secret.
     *
     * @param scope the resource's {@code .default} scope
     * @return supplies a current access token
     */
    public Supplier<String> tokens(String scope) {
        Object lock = new Object();
        Token[] holder = new Token[1];
        return () -> {
            synchronized (lock) {
                if (holder[0] == null || holder[0].expired()) {
                    try {
                        holder[0] = clientCredentials(scope);
                    } catch (IOException e) {
                        throw new IllegalStateException("token request failed: " + e.getMessage(), e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("token request interrupted", e);
                    }
                }
                return holder[0].accessToken();
            }
        };
    }

    /**
     * Application permissions against {@code https://graph.microsoft.com/.default}.
     *
     * @return an access token with no refresh token
     * @throws IOException if the token endpoint fails
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Token clientCredentials() throws IOException, InterruptedException {
        return clientCredentials(GRAPH_SCOPE);
    }

    /**
     * Application permissions against another resource, such as
     * {@code https://contoso.sharepoint.com/.default}. Signs with the
     * certificate when one is configured, else sends the secret.
     *
     * @param scope the resource's {@code .default} scope
     * @return an access token with no refresh token
     * @throws IOException if the token endpoint fails
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Token clientCredentials(String scope) throws IOException, InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", config.clientId());
        if (config.certificate() != null) {
            form.put("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
            form.put("client_assertion",
                    config.certificate().assertion(config.clientId(), tokenEndpoint(), Instant.now()));
        } else if (config.clientSecret() != null) {
            form.put("client_secret", config.clientSecret());
        } else {
            throw new IllegalStateException(
                    "The client-credentials flow needs a clientSecret or a certificate");
        }
        form.put("scope", scope);
        return token(postForm(tokenEndpoint(), form));
    }

    /**
     * Delegated sign-in: surfaces the verification URL and code through {@code prompt},
     * then blocks (polling at the server-directed interval) until the operator approves,
     * the code expires, or the flow is denied.
     *
     * @param scope OAuth2 scope string (space-separated)
     * @param prompt called once with the URL and user code to display
     * @return an access token plus refresh token
     * @throws IOException if the flow fails or expires unapproved
     * @throws InterruptedException if polling sleep or HTTP is interrupted
     */
    public Token deviceCode(String scope, Consumer<DeviceCodePrompt> prompt)
            throws IOException, InterruptedException {
        JsonNode start = postForm(config.authority() + "/" + config.tenantId()
                        + "/oauth2/v2.0/devicecode",
                Map.of("client_id", config.clientId(), "scope", scope));
        if (start.has("error")) {
            throw new IOException("Device-code start failed: " + said(start, "error")
                    + " - " + said(start, "error_description"));
        }
        prompt.accept(new DeviceCodePrompt(
                start.path("verification_uri").asString(""),
                start.path("user_code").asString(""),
                start.path("message").asString("")));

        long intervalSeconds = Math.max(1, start.path("interval").asLong(5));
        Instant deadline = Instant.now().plusSeconds(start.path("expires_in").asLong(900));
        while (Instant.now().isBefore(deadline)) {
            Thread.sleep(Duration.ofSeconds(intervalSeconds));
            JsonNode poll = postForm(tokenEndpoint(), Map.of(
                    "grant_type", "urn:ietf:params:oauth:grant-type:device_code",
                    "client_id", config.clientId(),
                    "device_code", start.path("device_code").asString("")));
            String error = said(poll, "error");
            switch (error) {
                case "" -> {
                    return token(poll);
                }
                case "authorization_pending" -> {
                    // keep polling
                }
                case "slow_down" -> intervalSeconds += 5;
                default -> throw new IOException("Device-code sign-in failed: " + error
                        + " - " + said(poll, "error_description"));
            }
        }
        throw new IOException("Device-code sign-in expired before it was approved");
    }

    /**
     * Exchanges a delegated refresh token for a fresh access token.
     *
     * @param refreshToken refresh token from a prior device-code sign-in
     * @param scope OAuth2 scope string (space-separated)
     * @return a fresh access token, possibly with a rotated refresh token
     * @throws IOException if the token endpoint fails
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Token refresh(String refreshToken, String scope)
            throws IOException, InterruptedException {
        JsonNode response = postForm(tokenEndpoint(), Map.of(
                "grant_type", "refresh_token",
                "client_id", config.clientId(),
                "refresh_token", Objects.requireNonNull(refreshToken, "refreshToken"),
                "scope", scope));
        return token(response);
    }

    private String tokenEndpoint() {
        return config.authority() + "/" + config.tenantId() + "/oauth2/v2.0/token";
    }

    /** A field of an answer as text; its JSON when it is an object or an array, empty when it is missing. */
    private static String said(JsonNode answer, String field) {
        JsonNode value = answer.path(field);
        return value.asString(value.toString());
    }

    private static Token token(JsonNode response) throws IOException {
        if (response.has("error")) {
            String message = "Token request failed: " + said(response, "error")
                    + " - " + said(response, "error_description");
            if (REJECTED.contains(said(response, "error"))) {
                throw new RejectedCredentialsException(message);
            }
            throw new IOException(message);
        }
        String accessToken = response.path("access_token").asString("");
        if (accessToken.isBlank()) {
            throw new IOException(
                    "Token response carried neither an access_token nor an error field");
        }
        return new Token(
                accessToken,
                Instant.now().plusSeconds(response.path("expires_in").asLong(3600)),
                response.path("refresh_token").isMissingNode()
                        ? null : response.path("refresh_token").asString(""));
    }

    /** The OAuth errors of a token request whose client id, secret or certificate Entra refuses. */
    private static final Set<String> REJECTED = Set.of("invalid_client", "unauthorized_client");

    /** Entra refused the application's credentials. */
    public static final class RejectedCredentialsException extends IOException {

        private static final long serialVersionUID = 1L;

        /**
         * Creates the failure.
         *
         * @param message what Entra answered; never the secret
         */
        public RejectedCredentialsException(String message) {
            super(message);
        }
    }

    /** How much of an unusable response body to quote back in the failure message. */
    private static final int ERROR_BODY_EXCERPT = 512;

    /**
     * Posts a form and returns the parsed JSON object.
     *
     * <p>A non-2xx status is not by itself an error: the device-code flow polls the token
     * endpoint and Entra answers {@code 400} carrying {@code authorization_pending} until the
     * operator approves. So a body that parses to an object with an {@code error} field is
     * returned to the caller whatever the status, and only a body that is unusable — blank,
     * not JSON, or not an object — or a non-2xx status with no {@code error} field is raised
     * here. Without that check an empty 5xx body would parse to a missing node and yield a
     * {@link Token} holding an empty access token.
     */
    private JsonNode postForm(String url, Map<String, String> form)
            throws IOException, InterruptedException {
        Map<String, String> ordered = new LinkedHashMap<>(form);
        StringBuilder body = new StringBuilder();
        ordered.forEach((key, value) -> {
            if (!body.isEmpty()) {
                body.append('&');
            }
            body.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                        .header("content-type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        JsonNode parsed;
        try {
            parsed = JSON.readTree(response.body());
        } catch (JacksonException e) {
            throw new IOException(tokenEndpointFailure(url, response, "body was not JSON"), e);
        }
        if (parsed == null || !parsed.isObject()) {
            throw new IOException(
                    tokenEndpointFailure(url, response, "body was not a JSON object"));
        }
        if (response.statusCode() / 100 != 2 && !parsed.has("error")) {
            throw new IOException(
                    tokenEndpointFailure(url, response, "no error field to explain it"));
        }
        return parsed;
    }

    private static String tokenEndpointFailure(
            String url, HttpResponse<String> response, String problem) {
        String body = response.body() == null ? "" : response.body();
        String excerpt = body.length() > ERROR_BODY_EXCERPT
                ? body.substring(0, ERROR_BODY_EXCERPT) + "..." : body;
        return "OAuth request to " + url + " returned HTTP " + response.statusCode()
                + " and " + problem + ": " + excerpt;
    }
}
