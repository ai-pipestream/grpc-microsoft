package ai.pipestream.microsoft;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * Answers as the real server does, without what a folder holds: listings name
 * neither the folder nor anything below it.
 */
final class WithoutFolder implements GraphTransport {

    private final GraphTransport real;
    private final String folder;

    /**
     * Creates a transport that leaves a folder out of listings.
     *
     * @param real sends the requests
     * @param folder the folder's name, in letters, digits and hyphens
     */
    WithoutFolder(GraphTransport real, String folder) {
        this.real = real;
        this.folder = "/" + folder + "/";
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        HttpResponse<byte[]> response = real.send(request, HttpResponse.BodyHandlers.ofByteArray());
        byte[] received = response.body() == null ? new byte[0] : response.body();
        return Recordings.respond(request, response.statusCode(), response.headers(),
                json(response) ? without(received) : received, handler);
    }

    private static boolean json(HttpResponse<?> response) {
        return response.headers().firstValue("content-type").orElse("").startsWith("application/json");
    }

    /** A listing without the folder's items; the same bytes when it names none. */
    private byte[] without(byte[] body) throws IOException {
        if (!new String(body, StandardCharsets.UTF_8).contains(folder.substring(1, folder.length() - 1))) {
            return body;
        }
        JsonNode listing = Recordings.JSON.readTree(body);
        boolean left = false;
        for (Iterator<JsonNode> items = listing.path("value").elements(); items.hasNext();) {
            if (inFolder(items.next())) {
                items.remove();
                left = true;
            }
        }
        return left ? Recordings.JSON.writeValueAsBytes(listing) : body;
    }

    /** Whether the path Graph gives of an item's parent, or SharePoint's path of the item, leads through the folder. */
    private boolean inFolder(JsonNode item) {
        return (item.path("parentReference").path("path").asText() + "/" + item.path("name").asText() + "/")
                .contains(folder) || (item.path("FileRef").asText() + "/").contains(folder);
    }
}
