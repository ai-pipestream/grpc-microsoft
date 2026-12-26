package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.microsoft.v1.AuthMode;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CrawlCursor;
import ai.pipestream.microsoft.v1.ExtractOptions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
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
import java.util.function.Consumer;

/**
 * Graph and SharePoint as recorded scenarios answered them, whatever order
 * the requests come in, with chosen requests answered otherwise. A request
 * that was not recorded gets Graph's recorded {@code itemNotFound}.
 */
final class RecordedGraph implements GraphTransport {

    private static final String DRIVE_DELTA = "/root/delta";

    /** Graph's 404 for an item. */
    static final Refusal NOT_FOUND = new Refusal("delete-drive-item", 404);
    /** Graph's 403 for something the site forbids. */
    static final Refusal FORBIDDEN = new Refusal("create-sharing-link-anonymous", 403);
    /** SharePoint's 500, given for a change token it cannot parse. */
    static final Refusal SERVER_ERROR = new Refusal("list-site-changes-bad-token", 500);

    /**
     * An error a scenario recorded.
     *
     * @param scenario its directory
     * @param status the HTTP status
     */
    record Refusal(String scenario, int status) {
    }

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

        /** The cursors it leaves for the next pass, however it ended. */
        List<ScopeCursor> cursors() {
            return PassCursors.of(events);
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
    /** Whether a delta or change log that was not recorded reports no change. */
    private boolean quiet;
    /** The tombstone the next delta of the drive that was not recorded holds; null for none. */
    private JsonNode tombstone;

    /**
     * Serves the exchanges of recorded scenarios.
     *
     * @param scenarios their directories
     * @throws IOException when one cannot be read
     */
    RecordedGraph(String... scenarios) throws IOException {
        run = Recordings.JSON.readTree(recordings.resolve(Recordings.RUN_FILE).toFile());
        for (String scenario : scenarios) {
            for (JsonNode exchange : exchanges(scenario)) {
                answers.computeIfAbsent(key(exchange.path("request")), key -> new ArrayList<>())
                        .add(exchange.path("response"));
            }
        }
        String base = run.path("graphBaseUrl").asString();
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
        return run.path("siteId").asString();
    }

    /** The recorded drive. */
    String driveId() {
        return run.path("driveId").asString();
    }

    /**
     * Answers requests with an error another scenario recorded.
     *
     * @param url a part of the URLs to answer so
     * @param refusal the error, such as {@link #NOT_FOUND}
     * @param times how many requests to answer so
     */
    void fault(String url, Refusal refusal, int times) throws IOException {
        faults.add(new Fault(url, response(refusal), null, times));
    }

    private JsonNode response(Refusal refusal) throws IOException {
        for (JsonNode exchange : exchanges(refusal.scenario())) {
            if (exchange.path("response").path("status").asInt() == refusal.status()) {
                return exchange.path("response");
            }
        }
        throw new IOException("the scenario " + refusal.scenario() + " recorded no " + refusal.status());
    }

    private List<JsonNode> exchanges(String scenario) throws IOException {
        List<JsonNode> exchanges = new ArrayList<>();
        for (Path file : Recordings.exchanges(recordings.resolve(scenario))) {
            exchanges.add(Recordings.JSON.readTree(file.toFile()));
        }
        return exchanges;
    }

    /** Fails requests before they are answered. */
    void fault(String url, IOException failure, int times) {
        faults.add(new Fault(url, null, failure, times));
    }

    /** The items the recorded deltas of the drive return, in order. */
    synchronized List<JsonNode> driveItems() {
        List<JsonNode> items = new ArrayList<>();
        answers.forEach((request, recorded) -> {
            if (request.contains(DRIVE_DELTA)) {
                recorded.forEach(answer -> answer.path("body").path("json").path("value").forEach(items::add));
            }
        });
        return items;
    }

    /** The item of a name the recorded deltas of the drive return. */
    JsonNode driveItem(String name) {
        return driveItems().stream().filter(item -> item.path("name").asString().equals(name)).findFirst().orElseThrow();
    }

    /** The id of the list whose recorded display name starts as given. */
    synchronized String listId(String displayName) {
        return answers.entrySet().stream().filter(entry -> entry.getKey().contains(siteId() + "/lists?"))
                .flatMap(entry -> entry.getValue().stream())
                .flatMap(answer -> answer.path("body").path("json").path("value").valueStream())
                .filter(list -> list.path("displayName").asString().startsWith(displayName))
                .findFirst().orElseThrow().path("id").asString();
    }

    /** Leaves an item out of every delta of the drive from now on. */
    synchronized void leaveOut(String itemId) {
        answers.forEach((request, recorded) -> {
            if (request.contains(DRIVE_DELTA)) {
                recorded.forEach(answer -> ((ArrayNode) answer.path("body").path("json").path("value"))
                        .removeIf(item -> item.path("id").asString().equals(itemId)));
            }
        });
    }

    /** Reports no change from now on to every request for the changes since a pass. */
    synchronized void settle() {
        answers.keySet().removeIf(request -> request.contains("/delta?") && request.contains("token="));
        quiet = true;
    }

    /**
     * Changes what recorded requests answer from now on.
     *
     * @param url a part of the URLs of those requests
     * @param change changes the body of an answer
     */
    synchronized void edit(String url, Consumer<ObjectNode> change) {
        List<String> edited = answers.keySet().stream().filter(request -> request.contains(url)).toList();
        if (edited.isEmpty()) {
            throw new IllegalArgumentException("no recorded request names " + url);
        }
        for (String request : edited) {
            ObjectNode last = (ObjectNode) answers.get(request).getLast().deepCopy();
            change.accept((ObjectNode) last.path("body").path("json"));
            answers.put(request, new ArrayList<>(List.of(last)));
        }
    }

    /** Leaves an item out of every recorded delta of the drive, and reports it deleted in the next other one. */
    synchronized void delete(JsonNode item) {
        String id = item.path("id").asString();
        leaveOut(id);
        ObjectNode gone = Recordings.JSON.createObjectNode().put("id", id);
        gone.putObject("deleted").put("state", "deleted");
        tombstone = gone;
    }

    /** Answers the own routes of a drive item with the item as a delta returned it. */
    synchronized void serveItem(JsonNode item) {
        String select = "?$select=" + GraphPaths.driveItemSelect(false);
        serve(GraphPaths.item(driveId(), item.path("id").asString()) + select, item);
        JsonNode ids = item.path("sharepointIds");
        if (ids.has("listItemId")) {
            serve(GraphPaths.listItem(siteId(), ids.path("listId").asString(), ids.path("listItemId").asString())
                    + "/driveItem" + select, item);
        }
    }

    private void serve(String path, JsonNode item) {
        ObjectNode response = Recordings.JSON.createObjectNode().put("status", 200);
        response.putObject("headers").put("content-type", "application/json");
        response.putObject("body").set("json", item);
        answers.put("GET " + run.path("graphBaseUrl").asString() + path + " ", new ArrayList<>(List.of(response)));
    }

    /**
     * Answers a request that was not recorded with the last answer a scenario recorded for another.
     *
     * @param path path and query of the request, below the Graph root
     * @param scenario the scenario
     * @param recorded path and query of the recorded request
     * @return the body of that answer
     */
    synchronized JsonNode serve(String path, String scenario, String recorded) throws IOException {
        String base = run.path("graphBaseUrl").asString();
        JsonNode last = null;
        for (JsonNode exchange : exchanges(scenario)) {
            if (exchange.path("request").path("url").asString().equals(base + recorded)) {
                last = exchange.path("response");
            }
        }
        if (last == null) {
            throw new IOException("the scenario " + scenario + " did not ask for " + recorded);
        }
        answers.put("GET " + base + path + " ", new ArrayList<>(List.of(last)));
        return last.path("body").path("json");
    }

    /** The URLs a scenario asked for when it was recorded, in order. */
    List<String> recorded(String scenario) throws IOException {
        return exchanges(scenario).stream().map(exchange -> exchange.path("request").path("url").asString()).toList();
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
            extract.run(request, options, since, MicrosoftExtract.readsSites(request) ? List.of(siteId()) : List.of(),
                    events::add, () -> false);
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
            return quiet && (url.contains("/delta?") || url.endsWith("/getchanges")) ? unchanged(request)
                    : response(NOT_FOUND);
        }
        return recorded.size() == 1 ? recorded.getFirst() : recorded.removeFirst();
    }

    /** An answer to a request of the same route, without what it lists; a delta goes on from the same link. */
    private JsonNode unchanged(HttpRequest request) {
        String url = request.uri().toString();
        String route = request.method() + " " + (url.contains("?") ? url.substring(0, url.indexOf('?')) : url);
        ObjectNode answer = (ObjectNode) answers.entrySet().stream().filter(entry -> entry.getKey().startsWith(route))
                .map(entry -> entry.getValue().getLast()).findFirst().orElseThrow().deepCopy();
        ObjectNode body = (ObjectNode) answer.path("body").path("json");
        ArrayNode changes = body.putArray("value");
        if (body.has("@odata.deltaLink")) {
            body.put("@odata.deltaLink", url);
        }
        if (tombstone != null && url.contains(DRIVE_DELTA)) {
            changes.add(tombstone);
            tombstone = null;
        }
        return answer;
    }

    private static String key(JsonNode request) {
        return request.path("method").asString() + " " + request.path("url").asString() + " " + request.path("body");
    }
}
