package ai.pipestream.microsoft;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Answers as the real server does, without what some folders hold: listings
 * name neither the folders nor anything below them. A page that named any is
 * answered together with the pages after it, each item once, as the last page
 * that lists it has it.
 */
final class WithoutFolder implements GraphTransport {

    /** The properties Graph and SharePoint give the link to the next page in. */
    private static final List<String> NEXT_LINKS = List.of("@odata.nextLink", "odata.nextLink");
    /** The properties an item of Graph and one of SharePoint have their id in. */
    private static final List<String> IDS = List.of("id", "Id");

    private final GraphTransport real;
    private final List<String> folders;

    /**
     * Creates a transport that leaves folders out of listings.
     *
     * @param real sends the requests
     * @param folders the names of the folders, in letters, digits and hyphens
     */
    WithoutFolder(GraphTransport real, String... folders) {
        this.real = real;
        this.folders = List.of(folders);
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        HttpResponse<byte[]> response = real.send(request, HttpResponse.BodyHandlers.ofByteArray());
        Optional<ObjectNode> first = listing(response);
        if (first.isEmpty() || !leaveOut(first.get())) {
            return answer(request, response, body(response), handler);
        }
        ObjectNode joined = first.get();
        Map<String, JsonNode> items = new LinkedHashMap<>();
        add(items, joined);
        for (String next = takeNextLink(joined); !next.isEmpty(); next = takeNextLink(joined)) {
            HttpResponse<byte[]> page = real.send(HttpRequest.newBuilder(request, (name, value) -> true)
                    .uri(URI.create(next)).build(), HttpResponse.BodyHandlers.ofByteArray());
            Optional<ObjectNode> listed = listing(page);
            if (page.statusCode() != 200 || listed.isEmpty()) {
                return answer(request, page, body(page), handler);
            }
            leaveOut(listed.get());
            add(items, listed.get());
            joined.setAll(listed.get());
        }
        joined.putArray("value").addAll(items.values());
        return answer(request, response, Recordings.JSON.writeValueAsBytes(joined), handler);
    }

    private static <T> HttpResponse<T> answer(HttpRequest request, HttpResponse<?> response, byte[] body,
            HttpResponse.BodyHandler<T> handler) throws IOException {
        return Recordings.respond(request, response.statusCode(), response.headers(), body, handler);
    }

    private static byte[] body(HttpResponse<byte[]> response) {
        return response.body() == null ? new byte[0] : response.body();
    }

    /** What a response lists; empty when it is no listing. JSON that breaks off is a failure of the read. */
    private static Optional<ObjectNode> listing(HttpResponse<byte[]> response) throws IOException {
        byte[] body = body(response);
        if (body.length == 0
                || !response.headers().firstValue("content-type").orElse("").startsWith("application/json")) {
            return Optional.empty();
        }
        JsonNode answer;
        try {
            answer = Recordings.JSON.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (JacksonException e) {
            throw new IOException("the answer is not JSON: " + e.getMessage(), e);
        }
        return answer instanceof ObjectNode listing && listing.path("value").isArray()
                ? Optional.of(listing) : Optional.empty();
    }

    /** The link to the next page, removed from a listing; empty after the last one. */
    private static String takeNextLink(ObjectNode listing) {
        String next = "";
        for (String property : NEXT_LINKS) {
            JsonNode link = listing.remove(property);
            next = link == null ? next : link.asString();
        }
        return next;
    }

    private static void add(Map<String, JsonNode> items, ObjectNode listing) {
        for (JsonNode item : listing.path("value")) {
            String id = IDS.stream().filter(item::hasNonNull).map(property -> item.path(property).asString())
                    .findFirst().orElse("item " + items.size() + " without an id");
            items.remove(id);
            items.put(id, item);
        }
    }

    /** Takes the folders' items out of a listing; whether there were any. */
    private boolean leaveOut(ObjectNode listing) {
        ArrayNode items = (ArrayNode) listing.path("value");
        int listed = items.size();
        items.removeIf(this::inFolder);
        return items.size() < listed;
    }

    /** Whether the path Graph gives of an item's parent, or SharePoint's path of the item, leads through a folder. */
    private boolean inFolder(JsonNode item) {
        String graph = item.path("parentReference").path("path").asString() + "/" + item.path("name").asString() + "/";
        String sharePoint = item.path("FileRef").asString() + "/";
        return folders.stream().map(folder -> "/" + folder + "/")
                .anyMatch(path -> graph.contains(path) || sharePoint.contains(path));
    }
}
