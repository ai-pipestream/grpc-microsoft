package ai.pipestream.microsoft;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.server.TextScan;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * A thin authorized client for the Microsoft Graph REST API: JSON in, JSON out, bearer token
 * from a supplier (so token refresh lives with {@link GraphAuth}, not here), and Graph's
 * throttling contract honored — 429/503 responses are retried after the server-directed
 * {@code Retry-After}. No Microsoft SDK: the surface this toolkit needs is a handful of
 * routes, and the whole client stays inspectable.
 *
 * <p>A client built by a public constructor makes its own HTTP client and
 * {@link #close()} shuts that down. A client built on a transport closes nothing.</p>
 *
 * <p>A client and the clients made from it with {@link #sibling} keep to one
 * {@link MicrosoftLimits request budget}: every request takes one of
 * {@link MicrosoftLimits#maxInFlight()} slots, in arrival order, and frees it when the
 * response's status and headers have arrived, not while a streamed body is read.
 *
 * <p>A 429 or 503 answer pauses every request of the client and its siblings until the
 * time its {@code Retry-After} names, as seconds or as an HTTP date, has passed; an answer
 * that names no time ahead pauses them for 2 seconds, and for twice as long each time the
 * same request is answered that way again. No pause is longer than
 * {@link MicrosoftLimits#maxThrottleWait()}. The throttled request is sent again after the
 * pause, with the access token the supplier gives at that time. A request that has waited
 * on pauses for that long in total gets its next 429 or 503 answer back.
 *
 * <p>A read (every GET, and {@link #read}) that is answered 500, 502 or 504 or whose
 * connection fails is sent again up to {@link MicrosoftLimits#readRetries()} times, after
 * {@link MicrosoftLimits#readBackoff()}, twice that, and so on, or after the
 * {@code Retry-After} of the answer when that is longer. A 500 with which SharePoint
 * refuses an argument of the request is returned at once.
 */
public final class GraphClient implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(GraphClient.class.getName());

    /** A Graph error, with the service's own code and message (client-relevant by design). */
    public static class GraphApiException extends IOException {

        private static final long serialVersionUID = 1L;

        /** {@link #status()} for a failure Graph never expressed as an HTTP status. */
        public static final int NO_HTTP_STATUS = 0;

        /** HTTP status of the failing response, or {@link #NO_HTTP_STATUS}. */
        private final int status;
        /** Graph error {@code code} field, or empty. */
        private final String code;
        /** Raw error response body. */
        private final String body;
        /** {@code Location} header of the failing response, or empty. */
        private final String location;
        /** {@code Retry-After} seconds of the failing response, or -1. */
        private final long retryAfterSeconds;

        GraphApiException(int status, String code, String message) {
            this(status, code, message, "");
        }

        GraphApiException(int status, String code, String message, String body) {
            this(status, code, message, body, "");
        }

        GraphApiException(int status, String code, String message, String body,
                String location) {
            this(status, code, message, body, location, -1L);
        }

        GraphApiException(int status, String code, String message, String body,
                String location, long retryAfterSeconds) {
            super("Graph " + (status == NO_HTTP_STATUS ? "operation" : Integer.toString(status))
                    + (code.isEmpty() ? "" : " (" + code + ")") + ": " + message);
            this.status = status;
            this.code = code;
            this.body = body;
            this.location = location == null ? "" : location;
            this.retryAfterSeconds = retryAfterSeconds;
        }

        /**
         * The {@code Retry-After} header of the failing response, in seconds; a
         * header in HTTP-date form is given as the seconds from when the response
         * was read until that date.
         *
         * @return the delay; -1 when absent
         */
        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }

        /**
         * The {@code Location} header of the failing response. Graph sets it on a
         * {@code 410 Gone} delta response to the URL of a fresh enumeration.
         *
         * @return the header value; empty when absent
         */
        public String location() {
            return location;
        }

        /**
         * The HTTP status of the failing Graph response, or {@link #NO_HTTP_STATUS} when the
         * failure was not an HTTP one — an async operation that reported failure, or one this
         * client stopped waiting on. Both arrive over a 200 poll, so reporting 200 would name
         * a success.
         *
         * @return the HTTP status, or {@link #NO_HTTP_STATUS}
         */
        public int status() {
            return status;
        }

        /**
         * Graph's error {@code code} field, or empty when the body had none.
         *
         * @return the Graph error code
         */
        public String code() {
            return code;
        }

        /**
         * Graph's full error response body; {@code innerError} often names the real cause.
         *
         * @return the raw body; empty when none was captured
         */
        public String body() {
            return body;
        }

        /**
         * Whether this is Graph refusing the request's query options: a
         * {@code 400} whose message or body names {@code $select},
         * {@code $expand}, a query option or an unknown property. Any other
         * {@code 400} is about the request itself, and asking again without
         * the query options would not be the same request.
         *
         * @return whether the query options were rejected
         */
        public boolean rejectsQueryOptions() {
            return status == 400
                    && namesQueryOption((getMessage() + " " + body).toLowerCase(Locale.ROOT));
        }
    }

    /** Whether lower-cased text uses the words Graph rejects query options with. */
    private static boolean namesQueryOption(String lowerCased) {
        return lowerCased.contains("query option")
                || lowerCased.contains("property named")
                || TextScan.containsWord(lowerCased, "select")
                || TextScan.containsWord(lowerCased, "expand");
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Seconds a throttled answer that names no time ahead pauses the requests for, at first. */
    private static final long FIRST_BACK_OFF_SECONDS = 2L;
    /** The longest time a pause is computed for, in nanoseconds; keeps clock arithmetic in range. */
    private static final long LONGEST_PAUSE_NANOS = Long.MAX_VALUE / 4;

    /** Most redirects {@link #openContent} follows before giving up. */
    private static final int MAX_REDIRECTS = 5;

    private final String baseUrl;
    private final Supplier<String> bearer;
    private final GraphTransport http;
    private final AuthMode authMode;
    /** The HTTP client this instance made; {@code null} when it sends through a given transport. */
    private final HttpClient ownedHttp;
    /** The request budget, shared with every sibling. */
    private final Budget budget;

    /** The request budget of a client and its siblings. */
    private static final class Budget {
        /** The limits the budget was made from. */
        private final MicrosoftLimits limits;
        /** One permit per request that may be in flight. */
        private final Semaphore inFlight;
        /** Requests being sent now. */
        private final AtomicInteger sending = new AtomicInteger();
        /** The open {@link Usage} measurements. */
        private final CopyOnWriteArrayList<Usage> measurements = new CopyOnWriteArrayList<>();
        /** Measures the waits and does the waiting. */
        private final GraphClock clock;
        /** {@link MicrosoftLimits#maxThrottleWait()} in nanoseconds. */
        private final long maxThrottleWaitNanos;
        /** The {@link GraphClock#nanoTime()} before which no request is sent, set by a 429 or 503. */
        private final AtomicLong pausedUntilNanos;

        private Budget(MicrosoftLimits limits, GraphClock clock) {
            this.limits = Objects.requireNonNull(limits, "limits");
            this.clock = Objects.requireNonNull(clock, "clock");
            this.inFlight = new Semaphore(limits.maxInFlight(), true);
            this.maxThrottleWaitNanos = nanos(limits.maxThrottleWait());
            this.pausedUntilNanos = new AtomicLong(clock.nanoTime());
        }

        /**
         * Keeps every request back until {@code untilNanos}, unless a later pause is in force.
         *
         * @return whether no pause was in force at {@code now}
         */
        private boolean pauseUntil(long untilNanos, long now) {
            return pausedUntilNanos.getAndAccumulate(untilNanos,
                    (current, candidate) -> candidate - current > 0 ? candidate : current) - now <= 0;
        }

        /** Counts one request that is about to be sent. */
        private void sent(int inFlightNow) {
            for (Usage usage : measurements) {
                usage.requests.increment();
                usage.peakInFlight.accumulateAndGet(inFlightNow, Math::max);
            }
        }

        /** Counts one 429 or 503 answer. */
        private void throttled() {
            for (Usage usage : measurements) {
                usage.throttled.increment();
            }
        }

        /** Counts time a caller spent waiting. */
        private void waited(long nanos) {
            for (Usage usage : measurements) {
                usage.waitedNanos.add(nanos);
            }
        }
    }

    /**
     * What a client and its siblings did while a measurement was open: every
     * request of every caller counts, not only the opener's.
     */
    public static final class Usage implements AutoCloseable {
        private final Budget budget;
        private final LongAdder requests = new LongAdder();
        private final LongAdder throttled = new LongAdder();
        private final LongAdder waitedNanos = new LongAdder();
        private final AtomicInteger peakInFlight = new AtomicInteger();

        private Usage(Budget budget) {
            this.budget = budget;
        }

        /**
         * The requests sent.
         *
         * @return the number of requests, retries included
         */
        public long requests() {
            return requests.sum();
        }

        /**
         * The requests answered with 429 or 503.
         *
         * @return the number of throttled answers
         */
        public long throttled() {
            return throttled.sum();
        }

        /**
         * The time callers spent waiting for an in-flight slot or for the end
         * of a pause set by a 429 or 503 answer, summed over all callers.
         *
         * @return the total wait
         */
        public Duration waited() {
            return Duration.ofNanos(waitedNanos.sum());
        }

        /**
         * The most requests that were in flight at once.
         *
         * @return the peak number of requests in flight
         */
        public int peakInFlight() {
            return peakInFlight.get();
        }

        /** Stops counting; the values read stay as they are. */
        @Override
        public void close() {
            budget.measurements.remove(this);
        }
    }

    /**
     * Builds a client against the public Graph v1.0 endpoint.
     *
     * @param bearer supplies a current access token for each request
     */
    public GraphClient(Supplier<String> bearer) {
        this("https://graph.microsoft.com/v1.0", bearer);
    }

    /**
     * Builds a client against {@code baseUrl} (tests and national-cloud
     * endpoints).
     *
     * @param baseUrl Graph root URL, no trailing slash required
     * @param bearer supplies a current access token for each request
     */
    public GraphClient(String baseUrl, Supplier<String> bearer) {
        this(baseUrl, bearer, AuthMode.AUTH_MODE_UNSPECIFIED);
    }

    /**
     * Builds a client against {@code baseUrl} whose tokens are known to come from
     * {@code authMode} (client credentials = application, device code = delegated).
     *
     * @param baseUrl Graph root URL, no trailing slash required
     * @param bearer supplies a current access token for each request
     * @param authMode how the tokens are issued; {@code AUTH_MODE_UNSPECIFIED} lets
     *        {@link #authMode()} inspect the token's claims instead
     */
    public GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode) {
        this(baseUrl, bearer, authMode, MicrosoftLimits.DEFAULTS);
    }

    /**
     * Builds a client that sends its requests through {@code transport} and closes
     * nothing.
     *
     * @param baseUrl Graph root URL
     * @param bearer supplies a current access token for each request
     * @param authMode how the tokens are issued
     * @param transport sends the HTTP requests
     */
    GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode,
            GraphTransport transport) {
        this(baseUrl, bearer, authMode, transport, MicrosoftLimits.DEFAULTS);
    }

    /**
     * Builds a client against {@code baseUrl} that keeps to {@code limits}.
     *
     * @param baseUrl Graph root URL, no trailing slash required
     * @param bearer supplies a current access token for each request
     * @param authMode how the tokens are issued; {@code AUTH_MODE_UNSPECIFIED} lets
     *        {@link #authMode()} inspect the token's claims instead
     * @param limits the request budget of this client and its siblings
     */
    public GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode,
            MicrosoftLimits limits) {
        this(baseUrl, bearer, authMode,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build(), limits);
    }

    private GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode,
            HttpClient ownedHttp, MicrosoftLimits limits) {
        this(baseUrl, bearer, authMode, ownedHttp::send, new Budget(limits, GraphClock.SYSTEM),
                ownedHttp);
    }

    /**
     * Builds a client that sends its requests through {@code transport}, keeps to
     * {@code limits} and closes nothing.
     *
     * @param baseUrl Graph root URL
     * @param bearer supplies a current access token for each request
     * @param authMode how the tokens are issued
     * @param transport sends the HTTP requests
     * @param limits the request budget of this client and its siblings
     */
    GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode,
            GraphTransport transport, MicrosoftLimits limits) {
        this(baseUrl, bearer, authMode, transport, limits, GraphClock.SYSTEM);
    }

    /**
     * Builds a client that sends its requests through {@code transport}, keeps
     * to {@code limits} and waits by {@code clock}.
     *
     * @param baseUrl Graph root URL
     * @param bearer supplies a current access token for each request
     * @param authMode how the tokens are issued
     * @param transport sends the HTTP requests
     * @param limits the request budget of this client and its siblings
     * @param clock measures the waits and does the waiting
     */
    GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode,
            GraphTransport transport, MicrosoftLimits limits, GraphClock clock) {
        this(baseUrl, bearer, authMode, transport, new Budget(limits, clock), null);
    }

    private GraphClient(String baseUrl, Supplier<String> bearer, AuthMode authMode,
            GraphTransport transport, Budget budget, HttpClient ownedHttp) {
        this.baseUrl = GraphLinks.stripTrailingSlashes(Objects.requireNonNull(baseUrl, "baseUrl"));
        this.bearer = Objects.requireNonNull(bearer, "bearer");
        this.http = Objects.requireNonNull(transport, "transport");
        this.authMode = authMode == null ? AuthMode.AUTH_MODE_UNSPECIFIED : authMode;
        this.budget = budget;
        this.ownedHttp = ownedHttp;
    }

    /**
     * A client for another API root that sends through the same transport,
     * draws on the same request budget and is paused by the same 429 and 503
     * answers. Closing it closes nothing.
     *
     * @param baseUrl the other API's root URL
     * @param bearer supplies a current access token for that API
     * @return the client
     */
    GraphClient sibling(String baseUrl, Supplier<String> bearer) {
        return new GraphClient(baseUrl, bearer, authMode, http, budget, null);
    }

    /**
     * The request budget this client and its siblings keep to.
     *
     * @return the limits
     */
    public MicrosoftLimits limits() {
        return budget.limits;
    }

    /**
     * Starts measuring what this client and its siblings do.
     *
     * @return the measurement; close it to stop counting
     */
    public Usage measure() {
        Usage usage = new Usage(budget);
        budget.measurements.add(usage);
        return usage;
    }

    /**
     * The in-flight slots no request holds now.
     *
     * @return the free slots; {@code maxInFlight} when the client and its siblings are idle
     */
    int idleSlots() {
        return budget.inFlight.availablePermits();
    }

    /**
     * The callers waiting for an in-flight slot now.
     *
     * @return an estimate of the number of waiting callers
     */
    int waitingForSlot() {
        return budget.inFlight.getQueueLength();
    }

    /**
     * Shuts down the HTTP client this instance made; requests still running fail.
     * Does nothing when the client sends through a transport given to the
     * constructor.
     */
    @Override
    public void close() {
        if (ownedHttp != null) {
            ownedHttp.shutdownNow();
        }
    }

    /**
     * The Graph root URL every relative path is resolved against.
     *
     * @return the base URL without a trailing slash
     */
    public String baseUrl() {
        return baseUrl;
    }

    /**
     * Which auth mode the held token has: the mode given at construction, or else
     * the one the current access token's claims declare ({@code idtyp=app} or a
     * {@code roles} claim without {@code scp} = application; {@code scp} =
     * delegated).
     *
     * @return the auth mode; {@code AUTH_MODE_UNSPECIFIED} when the token is not
     *         a readable JWT
     */
    public AuthMode authMode() {
        if (authMode != AuthMode.AUTH_MODE_UNSPECIFIED) {
            return authMode;
        }
        try {
            return GraphTokens.authMode(bearer.get());
        } catch (RuntimeException e) {
            return AuthMode.AUTH_MODE_UNSPECIFIED;
        }
    }

    /**
     * GET {@code path} as JSON with extra request headers (for example
     * {@code Prefer}).
     *
     * @param path Graph path relative to the base URL, or an absolute URL under it
     * @param headers extra request headers; empty for none
     * @return the JSON body; an empty object when the body is blank
     * @throws IOException if Graph returns an error, the body is not JSON, or an
     *         absolute URL is not under the configured Graph base URL
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode get(String path, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = request(requireOnGraph(path)).GET();
        headers.forEach(builder::header);
        return json(send(builder.build(), HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * An open binary response: the body stream plus what the server said about it.
     *
     * @param status final HTTP status (200, or 206 for a ranged response)
     * @param contentType {@code Content-Type}; empty when absent
     * @param contentLength {@code Content-Length}; -1 when absent
     * @param body the body stream; the caller closes it
     */
    public record Content(int status, String contentType, long contentLength, InputStream body)
            implements AutoCloseable {

        /**
         * Closes the body stream.
         *
         * @throws IOException if closing fails
         */
        @Override
        public void close() throws IOException {
            body.close();
        }
    }

    /**
     * Opens a binary download. The request to {@code path} carries the bearer token;
     * Graph answers {@code /content} with a 302 to a pre-authenticated URL, which is
     * followed <em>without</em> the {@code Authorization} header (sending the token
     * there would leak it and Graph documents the URL as needing none).
     * {@code range} is sent only to that pre-authenticated URL, as Graph requires;
     * when Graph serves the bytes without a redirect the whole body comes back
     * (status 200) and the caller applies the range itself.
     *
     * @param path Graph path or absolute URL under the base URL
     * @param range an HTTP {@code Range} value such as {@code bytes=0-1023}; empty
     *        for the whole body
     * @return the open response; status 206 when the range was honoured, 200 when
     *         the whole body is returned (the range may be ignored)
     * @throws IOException if Graph returns an error or redirects too often
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Content openContent(String path, String range)
            throws IOException, InterruptedException {
        HttpRequest first = request(requireOnGraph(path)).GET().build();
        HttpResponse<InputStream> response = send(first, HttpResponse.BodyHandlers.ofInputStream());
        int redirects = 0;
        while (isRedirect(response.statusCode())) {
            String location = response.headers().firstValue("Location").orElse("");
            response.body().close();
            if (location.isEmpty() || ++redirects > MAX_REDIRECTS) {
                throw new GraphApiException(response.statusCode(), "redirect",
                        "download redirect without a usable Location");
            }
            URI target = URI.create(response.uri().toString()).resolve(location);
            HttpRequest.Builder next = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMinutes(10)).GET();
            if (range != null && !range.isEmpty()) {
                next.header("range", range);
            }
            response = send(next.build(), HttpResponse.BodyHandlers.ofInputStream());
        }
        if (response.statusCode() >= 400) {
            String body;
            try (InputStream in = response.body()) {
                body = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            throw error(response, body);
        }
        return new Content(response.statusCode(),
                response.headers().firstValue("content-type").orElse(""),
                response.headers().firstValueAsLong("content-length").orElse(-1L),
                response.body());
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /**
     * Refuses absolute URLs that are not under the configured Graph base URL so a
     * link (from a client or a response) is never fetched with the bearer token
     * on another host.
     */
    private String requireOnGraph(String path) throws IOException {
        if (path.startsWith("http") && !GraphLinks.isUnderBase(baseUrl, path)) {
            throw new IOException("refusing to send the Graph token to a URL outside "
                    + baseUrl);
        }
        return path;
    }

    /**
     * GET {@code path} (relative to the base URL, or an absolute URL) as JSON.
     *
     * @param path Graph path or absolute URL
     * @return the JSON body; an empty object when the body is blank
     * @throws IOException if Graph returns an error or the body is not JSON
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode get(String path) throws IOException, InterruptedException {
        return json(send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * GET {@code path} as raw bytes (file content downloads).
     *
     * @param path Graph path or absolute URL
     * @return the response body bytes
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public byte[] getBytes(String path) throws IOException, InterruptedException {
        try (Content content = openContent(path, "")) {
            return content.body().readAllBytes();
        }
    }

    /**
     * POST JSON to {@code path}.
     *
     * @param path Graph path or absolute URL
     * @param body JSON request body
     * @return the JSON response body
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode post(String path, JsonNode body) throws IOException, InterruptedException {
        return json(send(request(path)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * POST that answers 202 with a Location header (Graph's async operations).
     *
     * @param path Graph path or absolute URL
     * @param body JSON request body
     * @return the {@code Location} header when present
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Optional<String> postAsync(String path, JsonNode body)
            throws IOException, InterruptedException {
        HttpResponse<String> response = send(request(path)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw error(response, response.body());
        }
        return response.headers().firstValue("Location");
    }

    /**
     * PATCH JSON at {@code path}.
     *
     * @param path Graph path or absolute URL
     * @param body JSON request body
     * @return the JSON response body
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode patch(String path, JsonNode body) throws IOException, InterruptedException {
        return json(send(request(path)
                        .header("content-type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build(),
                HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * PUT JSON at {@code path}.
     *
     * @param path Graph path or absolute URL
     * @param body JSON request body
     * @return the JSON response body
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode put(String path, JsonNode body) throws IOException, InterruptedException {
        return json(send(request(path)
                        .header("content-type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * PUT raw bytes at {@code path} with {@code contentType}.
     *
     * @param path Graph path or absolute URL
     * @param content body bytes
     * @param contentType {@code Content-Type} header value
     * @return the JSON response body
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode putBytes(String path, byte[] content, String contentType)
            throws IOException, InterruptedException {
        return putBytes(path, content, content.length, contentType, Map.of());
    }

    /**
     * PUT the first {@code length} bytes of {@code content} at {@code path}.
     *
     * @param path Graph path or absolute URL
     * @param content body bytes
     * @param length how many bytes of {@code content} to send
     * @param contentType {@code Content-Type} header value
     * @param headers extra request headers; empty for none
     * @return the JSON response body
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode putBytes(String path, byte[] content, int length, String contentType,
            Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder builder = request(path)
                .timeout(Duration.ofMinutes(10))
                .header("content-type", contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(content, 0, length));
        headers.forEach(builder::header);
        return json(send(builder.build(), HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * PUT bytes at an absolute URL with no {@code Authorization} header.
     * Graph upload-session URLs are pre-authenticated; sending a bearer token
     * makes them fail.
     *
     * @param url absolute upload URL from {@code createUploadSession}
     * @param content chunk bytes
     * @param contentType {@code Content-Type}; {@code null} becomes
     *        {@code application/octet-stream}
     * @param contentRange {@code Content-Range} value, for example
     *        {@code bytes 0-3276799/5000000}
     * @return the JSON body, or an empty object when Graph returns no body
     *        (intermediate 202 chunks)
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode putRangeUnauthenticated(String url, byte[] content, String contentType,
            String contentRange) throws IOException, InterruptedException {
        return putRangeUnauthenticated(url, content, content.length, contentType, contentRange);
    }

    /**
     * PUT the first {@code length} bytes of {@code content} at an absolute URL with no
     * {@code Authorization} header.
     *
     * @param url absolute upload URL from {@code createUploadSession}
     * @param content chunk bytes
     * @param length how many bytes of {@code content} to send
     * @param contentType {@code Content-Type}; {@code null} becomes
     *        {@code application/octet-stream}
     * @param contentRange {@code Content-Range} value
     * @return the JSON body, or an empty object when Graph returns no body
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public JsonNode putRangeUnauthenticated(String url, byte[] content, int length,
            String contentType, String contentRange) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(10))
                .header("content-type",
                        contentType == null ? "application/octet-stream" : contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(content, 0, length));
        if (contentRange != null && !contentRange.isBlank()) {
            builder.header("content-range", contentRange);
        }
        HttpResponse<String> response = send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw error(response, response.body());
        }
        return parse(response.body());
    }

    /**
     * DELETE {@code path}.
     *
     * @param path Graph path or absolute URL
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public void delete(String path) throws IOException, InterruptedException {
        HttpResponse<String> response = send(request(path).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw error(response, response.body());
        }
    }

    /**
     * One Graph request.
     *
     * @param method HTTP method
     * @param path Graph path relative to the base URL
     * @param headers extra request headers
     * @param body JSON body; {@code null} for none
     */
    public record Call(String method, String path, Map<String, String> headers, JsonNode body) {
    }

    /**
     * A successful Graph response.
     *
     * @param status HTTP status
     * @param location {@code Location} header; empty when absent
     * @param body JSON body; an empty object when there was none
     */
    public record Reply(int status, String location, JsonNode body) {
    }

    /**
     * One request of a {@code $batch}.
     *
     * @param call the request
     * @param dependsOn indexes of earlier requests of the batch that must succeed first
     */
    public record BatchCall(Call call, List<Integer> dependsOn) {
    }

    /**
     * The answer to one request of a {@code $batch}; exactly one component is set.
     *
     * @param reply the response when the request succeeded
     * @param error the error when it failed
     */
    public record BatchReply(Reply reply, GraphApiException error) {
    }

    /** Most requests Graph accepts in one {@code $batch}. */
    public static final int MAX_BATCH_SIZE = 20;

    /**
     * Sends one request.
     *
     * @param call the request
     * @return the response
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Reply execute(Call call) throws IOException, InterruptedException {
        return reply(send(request(call), HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * Sends one request that changes nothing whatever its method, so a
     * failed one is sent again as a GET is.
     *
     * @param call the request
     * @return the response
     * @throws IOException if Graph returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Reply read(Call call) throws IOException, InterruptedException {
        return reply(send(request(call), HttpResponse.BodyHandlers.ofString(), true));
    }

    private HttpRequest request(Call call) {
        HttpRequest.Builder builder = request(call.path());
        if (call.body() == null) {
            builder.method(call.method(), HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("content-type", "application/json")
                    .method(call.method(), HttpRequest.BodyPublishers.ofString(call.body().toString()));
        }
        call.headers().forEach(builder::header);
        return builder.build();
    }

    /**
     * Sends up to {@link #MAX_BATCH_SIZE} requests as one {@code POST /$batch}.
     *
     * @param calls the requests
     * @return one answer per request, in request order
     * @throws IOException if the batch request itself fails
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public List<BatchReply> batch(List<BatchCall> calls) throws IOException, InterruptedException {
        if (calls.size() > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("a batch holds at most " + MAX_BATCH_SIZE + " requests");
        }
        ObjectNode envelope = JSON.createObjectNode();
        ArrayNode requests = envelope.putArray("requests");
        for (int i = 0; i < calls.size(); i++) {
            BatchCall batched = calls.get(i);
            Call call = batched.call();
            ObjectNode request = requests.addObject()
                    .put("id", Integer.toString(i))
                    .put("method", call.method())
                    .put("url", call.path());
            ObjectNode headers = JSON.createObjectNode();
            call.headers().forEach(headers::put);
            if (call.body() != null) {
                headers.put("Content-Type", "application/json");
                request.set("body", call.body());
            }
            if (!headers.isEmpty()) {
                request.set("headers", headers);
            }
            if (!batched.dependsOn().isEmpty()) {
                ArrayNode dependsOn = request.putArray("dependsOn");
                batched.dependsOn().forEach(index -> dependsOn.add(Integer.toString(index)));
            }
        }
        JsonNode answer = post("/$batch", envelope);
        BatchReply[] replies = new BatchReply[calls.size()];
        for (JsonNode response : answer.path("responses")) {
            int index;
            try {
                index = Integer.parseInt(response.path("id").asString(""));
            } catch (NumberFormatException e) {
                continue;
            }
            if (index < 0 || index >= replies.length) {
                continue;
            }
            int status = response.path("status").asInt(0);
            JsonNode headers = response.path("headers");
            JsonNode body = response.path("body");
            if (status >= 400) {
                replies[index] = new BatchReply(null, error(status,
                        body.isMissingNode() ? "" : body.toString(), header(headers, "Location"),
                        retryAfter(header(headers, "Retry-After"), Instant.now())));
            } else {
                replies[index] = new BatchReply(new Reply(status, header(headers, "Location"),
                        body.isObject() ? body : JSON.createObjectNode()), null);
            }
        }
        for (int i = 0; i < replies.length; i++) {
            if (replies[i] == null) {
                replies[i] = new BatchReply(null, new GraphApiException(
                        GraphApiException.NO_HTTP_STATUS, "noBatchResponse",
                        "the batch response has no entry for this request"));
            }
        }
        return List.of(replies);
    }

    private static String header(JsonNode headers, String name) {
        for (Map.Entry<String, JsonNode> entry : headers.properties()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue().asString("");
            }
        }
        return "";
    }

    /**
     * GET an absolute URL with no {@code Authorization} header (upload-session and
     * operation-monitor URLs).
     *
     * @param url absolute pre-authenticated URL
     * @return the response; redirects are returned, not followed
     * @throws IOException if the server returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public Reply getUnauthenticated(String url) throws IOException, InterruptedException {
        return reply(send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .GET().build(), HttpResponse.BodyHandlers.ofString()));
    }

    /**
     * DELETE an absolute URL with no {@code Authorization} header (cancels an upload
     * session).
     *
     * @param url absolute pre-authenticated URL
     * @throws IOException if the server returns an error
     * @throws InterruptedException if the HTTP call is interrupted
     */
    public void deleteUnauthenticated(String url) throws IOException, InterruptedException {
        reply(send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString()));
    }

    private static Reply reply(HttpResponse<String> response) throws IOException {
        if (response.statusCode() >= 400) {
            throw error(response, response.body());
        }
        JsonNode body;
        try {
            body = parse(response.body());
        } catch (IOException e) {
            body = JSON.createObjectNode();
        }
        return new Reply(response.statusCode(),
                response.headers().firstValue("Location").orElse(""), body);
    }

    /**
     * Follows an async-operation URL until it reports {@code completed} (or fails).
     *
     * @param operationUrl Graph operation monitor URL
     * @param timeout how long to poll before giving up
     * @return the completed operation JSON
     * @throws IOException if Graph reports failure or the wait times out
     * @throws InterruptedException if polling sleep or HTTP is interrupted
     */
    public JsonNode awaitOperation(String operationUrl, Duration timeout)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            JsonNode operation = get(operationUrl);
            String status = operation.path("status").asString("");
            if (status.equalsIgnoreCase("completed")) {
                return operation;
            }
            if (status.equalsIgnoreCase("failed")) {
                throw new GraphApiException(GraphApiException.NO_HTTP_STATUS, "operationFailed",
                        operation.path("error").path("message").asString("operation failed"),
                        operation.toString());
            }
            if (System.nanoTime() >= deadline) {
                throw new GraphApiException(GraphApiException.NO_HTTP_STATUS, "operationTimeout",
                        "Async operation still " + status + " after " + timeout);
            }
            Thread.sleep(Duration.ofSeconds(2));
        }
    }

    private HttpRequest.Builder request(String path) {
        String url = path.startsWith("http") ? path : baseUrl + path;
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("authorization", "Bearer " + bearer.get());
    }

    /**
     * What is left of the time one request may wait on throttling. The time
     * counts from a throttled answer, or from when the request first waits for
     * a pause, until the request is sent.
     */
    private static final class Patience {
        /** Nanoseconds the request may still wait, not counting a wait that is going on. */
        private long leftNanos;
        /** Whether the request is waiting on throttling now. */
        private boolean waiting;
        /** The {@link GraphClock#nanoTime()} at which the wait that is going on began. */
        private long waitingSinceNanos;
        /** Throttled answers the request got in a row that named no time ahead. */
        private int unnamed;

        private Patience(long leftNanos) {
            this.leftNanos = leftNanos;
        }

        /** Starts a wait at {@code now}, unless one is going on. */
        private void startWaiting(long now) {
            if (!waiting) {
                waiting = true;
                waitingSinceNanos = now;
            }
        }

        /** Ends the wait that is going on, if any, at {@code now}. */
        private void stopWaiting(long now) {
            if (waiting) {
                leftNanos -= now - waitingSinceNanos;
                waiting = false;
            }
        }

        /** Nanoseconds the request may still wait at {@code now}. */
        private long left(long now) {
            return waiting ? leftNanos - (now - waitingSinceNanos) : leftNanos;
        }
    }

    /** {@link #send(HttpRequest, HttpResponse.BodyHandler, boolean)}, with a GET as the only read. */
    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return send(req, handler, req.method().equals("GET"));
    }

    /**
     * Sends within the request budget and with Graph's throttling contract: a 429 or
     * 503 answer is sent again after the pause it set, until the request has waited
     * on throttling for {@link MicrosoftLimits#maxThrottleWait()}. A failed read is
     * sent again after a wait of its own, which pauses no other request. The body of
     * a response that is retried is closed first.
     */
    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler, boolean read)
            throws IOException, InterruptedException {
        Patience patience = new Patience(budget.maxThrottleWaitNanos);
        int retries = read ? budget.limits.readRetries() : 0;
        int failed = 0;
        while (true) {
            HttpResponse<T> response;
            try {
                response = sendOnce(req, handler, patience);
            } catch (IOException e) {
                if (failed == retries) {
                    throw e;
                }
                backOff(failed++, -1L);
                continue;
            }
            boolean throttled = throttled(response.statusCode());
            if (throttled ? patience.leftNanos <= 0 : failed == retries || !passingFault(response)) {
                return response;
            }
            if (response.body() instanceof java.io.Closeable streamed) {
                streamed.close();
            }
            if (!throttled) {
                backOff(failed++, retryAfter(response.headers()));
            }
        }
    }

    /** Whether an answer is a fault of the server that the same request may not meet again. */
    private static boolean passingFault(HttpResponse<?> response) {
        return switch (response.statusCode()) {
            case 502, 504 -> true;
            case 500 -> !(response.body() instanceof String body && refusesArgument(error(500, body, "", -1L).code()));
            default -> false;
        };
    }

    /** Whether SharePoint's error code names the exception .NET throws for a value it cannot take. */
    private static boolean refusesArgument(String code) {
        return code.contains("System.FormatException") || code.contains("System.Argument");
    }

    /**
     * Waits as before a failed read is sent again, for a caller that reads
     * again what an answer does not hold yet.
     *
     * @param failed how often it read again before
     * @throws InterruptedException if the calling thread is interrupted
     */
    void awaitRetry(int failed) throws InterruptedException {
        backOff(failed, -1L);
    }

    /**
     * Waits before a failed read is sent again.
     *
     * @param failed how often the read was sent again before
     * @param retryAfterSeconds the wait the answer asked for; -1 for none
     */
    private void backOff(int failed, long retryAfterSeconds) throws InterruptedException {
        long backoff = nanos(budget.limits.readBackoff().multipliedBy(1L << Math.min(failed, 20)));
        long wait = backoff + ThreadLocalRandom.current().nextLong(backoff / 2 + 1);
        long asked = Math.min(nanos(Duration.ofSeconds(Math.max(0L, retryAfterSeconds))),
                budget.maxThrottleWaitNanos);
        wait = Math.max(wait, asked);
        if (wait > 0) {
            budget.clock.sleep(Duration.ofNanos(wait));
            budget.waited(wait);
        }
    }

    /**
     * Sends one request within the budget: takes an in-flight slot, waits out a
     * pause, sends with the access token of that moment, and frees the slot when
     * {@code handler} has the response. A 429 or 503 answer pauses every caller.
     */
    private <T> HttpResponse<T> sendOnce(HttpRequest req, HttpResponse.BodyHandler<T> handler,
            Patience patience) throws IOException, InterruptedException {
        GraphClock clock = budget.clock;
        long began = clock.nanoTime();
        budget.inFlight.acquire();
        try {
            try {
                awaitPause(patience);
            } finally {
                budget.waited(clock.nanoTime() - began);
            }
            HttpRequest current = withCurrentToken(req);
            int now = budget.sending.incrementAndGet();
            try {
                budget.sent(now);
                HttpResponse<T> response = http.send(current, handler);
                if (throttled(response.statusCode())) {
                    long answered = clock.nanoTime();
                    patience.startWaiting(answered);
                    long pause = pauseAsked(response.headers(), patience);
                    if (budget.pauseUntil(answered + pause, answered)) {
                        LOG.log(System.Logger.Level.INFO, "answered {0}; every request waits {1} ms",
                                String.valueOf(response.statusCode()),
                                String.valueOf(Duration.ofNanos(pause).toMillis()));
                    }
                    budget.throttled();
                }
                return response;
            } finally {
                budget.sending.decrementAndGet();
            }
        } finally {
            budget.inFlight.release();
        }
    }

    /**
     * {@code req} with the access token the supplier gives now, when {@code req}
     * carries an older one. A request without an {@code Authorization} header
     * stays without.
     */
    private HttpRequest withCurrentToken(HttpRequest req) {
        Optional<String> carried = req.headers().firstValue("authorization");
        if (carried.isEmpty()) {
            return req;
        }
        String current = "Bearer " + bearer.get();
        if (current.equals(carried.get())) {
            return req;
        }
        return HttpRequest.newBuilder(req, (name, value) -> !name.equalsIgnoreCase("authorization"))
                .header("authorization", current).build();
    }

    /** Waits until no pause is in force, or until the request has no time left to wait. */
    private void awaitPause(Patience patience) throws InterruptedException {
        GraphClock clock = budget.clock;
        while (true) {
            long now = clock.nanoTime();
            long wait = Math.min(budget.pausedUntilNanos.get() - now, patience.left(now));
            if (wait <= 0) {
                patience.stopWaiting(now);
                return;
            }
            patience.startWaiting(now);
            clock.sleep(Duration.ofNanos(wait));
        }
    }

    /**
     * How long a throttled answer pauses the requests for, in nanoseconds: its
     * {@code Retry-After}, or else a time that starts at
     * {@link #FIRST_BACK_OFF_SECONDS} and doubles with every such answer the request
     * gets in a row. Never more than {@link MicrosoftLimits#maxThrottleWait()}.
     */
    private long pauseAsked(HttpHeaders headers, Patience patience) {
        long seconds = retryAfter(headers.firstValue("Retry-After").orElse(""), budget.clock.now());
        if (seconds > 0) {
            patience.unnamed = 0;
        } else {
            seconds = FIRST_BACK_OFF_SECONDS << Math.min(patience.unnamed, 40);
            patience.unnamed++;
        }
        return Math.min(nanos(Duration.ofSeconds(seconds)), budget.maxThrottleWaitNanos);
    }

    /** A time in nanoseconds, at most {@link #LONGEST_PAUSE_NANOS}. */
    private static long nanos(Duration time) {
        return time.compareTo(Duration.ofNanos(LONGEST_PAUSE_NANOS)) >= 0 ? LONGEST_PAUSE_NANOS
                : time.toNanos();
    }

    private static boolean throttled(int status) {
        return status == 429 || status == 503;
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        String body = response.body();
        if (response.statusCode() >= 400) {
            throw error(response, body);
        }
        return parse(body);
    }

    /**
     * Parses an answer's body; an empty object when it has none. An answer that is not
     * JSON is a failure of the call, like a dropped connection, so the parser's unchecked
     * {@link JacksonException} is rethrown as an {@link IOException}.
     */
    private static JsonNode parse(String body) throws IOException {
        if (body == null || body.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(body);
        } catch (JacksonException e) {
            throw new IOException("the answer is not JSON: " + e.getMessage(), e);
        }
    }

    /** {@code Retry-After} in seconds from now; -1 when absent or neither seconds nor an HTTP date. */
    private static long retryAfter(HttpHeaders headers) {
        return retryAfter(headers.firstValue("Retry-After").orElse(""), Instant.now());
    }

    /**
     * The seconds a {@code Retry-After} value asks to wait.
     *
     * @param header the header value: a number of seconds, or an HTTP date
     * @param now the time an HTTP date is measured from
     * @return the seconds, 0 for a date that is not after {@code now}; -1 when the value
     *         is empty or neither form
     */
    static long retryAfter(String header, Instant now) {
        String value = header.trim();
        if (value.isEmpty()) {
            return -1L;
        }
        try {
            return Math.max(0L, Long.parseLong(value));
        } catch (NumberFormatException e) {
            // not a number of seconds; an HTTP date is the other form
        }
        try {
            Duration ahead = Duration.between(now,
                    Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value)));
            if (ahead.isNegative()) {
                return 0L;
            }
            return ahead.getNano() > 0 ? ahead.getSeconds() + 1 : ahead.getSeconds();
        } catch (DateTimeException | ArithmeticException e) {
            return -1L;
        }
    }

    private static GraphApiException error(HttpResponse<?> response, String body) {
        return error(response.statusCode(), body,
                response.headers().firstValue("Location").orElse(""),
                retryAfter(response.headers()));
    }

    static GraphApiException error(int status, String body, String location,
            long retryAfterSeconds) {
        String code = "";
        String message = body == null ? "" : body;
        try {
            JsonNode node = JSON.readTree(body);
            JsonNode sharePoint = node.path("odata.error");
            if (sharePoint.isObject()) {
                code = sharePoint.path("code").asString("");
                message = sharePoint.path("message").path("value").asString(message);
            } else {
                code = node.path("error").path("code").asString("");
                message = node.path("error").path("message").asString(message);
            }
        } catch (Exception ignored) {
            // not JSON; keep the raw body as the message
        }
        return new GraphApiException(status, code, message, body == null ? "" : body, location,
                retryAfterSeconds);
    }

    static ObjectNode object() {
        return JSON.createObjectNode();
    }
}
