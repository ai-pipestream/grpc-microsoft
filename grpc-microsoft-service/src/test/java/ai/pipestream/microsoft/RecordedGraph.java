package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.ExtractOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Graph and SharePoint as recorded scenarios answered them, whatever order
 * the requests come in, with chosen requests answered otherwise. A request
 * that was not recorded gets Graph's recorded {@code itemNotFound}.
 */
final class RecordedGraph implements GraphTransport {

    /** Graph's 404 for an item. */
    static final String NOT_FOUND = "delete-drive-item/004";
    /** Graph's 403 for something the site forbids. */
    static final String FORBIDDEN = "create-sharing-link-anonymous/001";
    /** SharePoint's 500, given for a change token it cannot parse. */
    static final String SERVER_ERROR = "list-site-changes-bad-token/002";

    /** An answer that replaces the recorded one for the first {@code times} requests of a URL. */
    private static final class Fault {
        private final String url;
        private final JsonNode response;
        private final IOException failure;
        private int times;

        Fault(String url, JsonNode response, IOException failure, int times) {
            this.url = url;
            this.response = response;
            this.failure = failure;
            this.times = times;
        }
    }

    /**
     * The events of one Extract pass.
     *
     * @param events what was sent, in order
     * @param failure what ended the pass; null when it completed
     */
    record Pass(List<ExtractEvent> events, Exception failure) {

        /** The upserts and deletes. */
        List<Change> changes() {
            return events.stream().filter(ExtractEvent::hasChange).map(ExtractEvent::getChange).toList();
        }

        /** The native ids of the changes of one kind. */
        List<String> changed(String kind) {
            return changes().stream().map(change -> change.getEntity().getRef())
                    .filter(ref -> ref.getKind().equals(kind)).map(EntityRef::getNativeId).toList();
        }

        /** What could not be read. */
        List<EntityError> errors() {
            return events.stream().filter(ExtractEvent::hasEntityError).map(ExtractEvent::getEntityError).toList();
        }

        /** The scopes that completed, as {@code kind/native id}, with their markers. */
        Map<String, ScopeCompleted> markers() {
            Map<String, ScopeCompleted> markers = new HashMap<>();
            events.stream().filter(ExtractEvent::hasScopeCompleted).map(ExtractEvent::getScopeCompleted)
                    .forEach(marker -> markers.put(marker.getScope().getKind() + "/"
                            + marker.getScope().getNativeId(), marker));
            return markers;
        }

        /** The pass marker. */
        PassCompleted completed() {
            return events.getLast().getPassCompleted();
        }
    }

    private final Path recordings = Recordings.dir();
    private final Map<String, List<JsonNode>> answers = new HashMap<>();
    private final List<Fault> faults = new CopyOnWriteArrayList<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final MicrosoftGrpcService service;
    private final JsonNode run;

    /**
     * Serves the exchanges of recorded scenarios.
     *
     * @param scenarios their directories
     * @throws IOException when one cannot be read
     */
    RecordedGraph(String... scenarios) throws IOException {
        run = Recordings.JSON.readTree(recordings.resolve(Recordings.RUN_FILE).toFile());
        for (String scenario : scenarios) {
            for (Path file : Recordings.exchanges(recordings.resolve(scenario))) {
                JsonNode exchange = Recordings.JSON.readTree(file.toFile());
                answers.computeIfAbsent(key(exchange.path("request")), key -> new ArrayList<>())
                        .add(exchange.path("response"));
            }
        }
        String base = run.path("graphBaseUrl").asText();
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.builder()
                .tenantId("replay-tenant").clientId("replay-client").clientSecret("replay-secret")
                .graphBaseUrl(base).authority(base).build();
        service = new MicrosoftGrpcService(config, new GraphFiles(new GraphClient(base, () -> "replay-token",
                AuthMode.AUTH_MODE_APPLICATION, this,
                MicrosoftLimits.DEFAULTS.withReadRetries(2, Duration.ZERO))));
        service.sharePointTokens((session, resource) -> () -> "replay-token");
    }

    /** The recorded site. */
    String siteId() {
        return run.path("siteId").asText();
    }

    /** The recorded drive. */
    String driveId() {
        return run.path("driveId").asText();
    }

    /**
     * Answers requests with an exchange of another scenario.
     *
     * @param url a part of the URLs to answer so
     * @param exchange scenario and exchange number, such as {@link #NOT_FOUND}
     * @param times how many requests to answer so
     */
    void fault(String url, String exchange, int times) throws IOException {
        faults.add(new Fault(url, exchange(exchange), null, times));
    }

    /** The response of a recorded exchange, named by scenario and number. */
    private JsonNode exchange(String name) throws IOException {
        int slash = name.indexOf('/');
        for (Path file : Recordings.exchanges(recordings.resolve(name.substring(0, slash)))) {
            if (file.getFileName().toString().startsWith(name.substring(slash + 1))) {
                return Recordings.JSON.readTree(file.toFile()).path("response");
            }
        }
        throw new IOException("no recorded exchange " + name);
    }

    /** Fails requests before they are answered. */
    void fault(String url, IOException failure, int times) {
        faults.add(new Fault(url, null, failure, times));
    }

    /**
     * Answers the own route of a drive item with the item as a recorded delta returned it.
     *
     * @param exchange scenario and exchange number of the delta
     * @param driveId the drive
     * @param itemId the item
     */
    synchronized void serveFromDelta(String exchange, String driveId, String itemId) throws IOException {
        for (JsonNode item : exchange(exchange).path("body").path("json").path("value")) {
            if (item.path("id").asText().equals(itemId)) {
                ObjectNode response = Recordings.JSON.createObjectNode().put("status", 200);
                response.putObject("headers").put("content-type", "application/json");
                response.putObject("body").set("json", item);
                String url = run.path("graphBaseUrl").asText() + GraphPaths.item(driveId, itemId) + "?$select="
                        + GraphPaths.driveItemSelect(false);
                answers.put("GET " + url + " ", new ArrayList<>(List.of(response)));
                return;
            }
        }
        throw new IOException("the delta " + exchange + " does not list " + itemId);
    }

    /** Answers every request as recorded again. */
    void clearFaults() {
        faults.clear();
    }

    /** The URLs asked for, in order. */
    List<String> requests() {
        return List.copyOf(requests);
    }

    /** Runs one Extract pass as the connector service does. */
    Pass extract(ExtractRequest request, ExtractOptions options) throws InterruptedException {
        MicrosoftSessions.Session session = service.sessions().session();
        InstantSource clock = InstantSource.fixed(Instant.parse("2026-12-22T12:00:00Z"));
        MicrosoftCrawler.SiteWebs webs = service.siteWebs(session);
        MicrosoftExtract extract = new MicrosoftExtract(session, webs, new MicrosoftFetch(session,
                ConnectorSettings.getDefaultInstance(), webs, clock), clock);
        List<ExtractEvent> events = new ArrayList<>();
        CrawlCursor since = extract.check(request, List.of(), true);
        try {
            extract.run(request, options, since, List.of(siteId()), events::add, () -> false);
        } catch (IOException | RuntimeException e) {
            return new Pass(events, e);
        }
        return new Pass(events, null);
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        requests.add(request.uri().toString());
        JsonNode response = answer(request);
        return Recordings.respond(request, response.path("status").asInt(), Recordings.headers(response.path("headers")),
                Recordings.responseBody(response, Map.of()), handler);
    }

    private synchronized JsonNode answer(HttpRequest request) throws IOException {
        String url = request.uri().toString();
        for (Fault fault : faults) {
            if (fault.times > 0 && url.contains(fault.url)) {
                fault.times--;
                if (fault.failure != null) {
                    throw fault.failure;
                }
                return fault.response;
            }
        }
        List<JsonNode> recorded = answers.get(key(Recordings.request(request, Recordings.body(request), null)));
        if (recorded == null) {
            return exchange(NOT_FOUND);
        }
        return recorded.size() == 1 ? recorded.getFirst() : recorded.removeFirst();
    }

    private static String key(JsonNode request) {
        return request.path("method").asText() + " " + request.path("url").asText() + " " + request.path("body");
    }
}
