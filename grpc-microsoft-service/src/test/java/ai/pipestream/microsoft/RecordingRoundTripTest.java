package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.AuthMode;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Records Graph calls made against the fake server, then replays them without it. */
class RecordingRoundTripTest {

    private static final String DRIVE = "b!Zm9vYmFyYmF6cXV4LWFiY2RlZl9naGlqa2xtbm9w";
    private static final String ITEM = "01ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final String USER = "3f2504e0-4f89-11d3-9a0c-0305e82c3301";

    private FakeGraphServer fake;
    private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
    private final byte[] content = "the file content\n".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void start() throws IOException {
        fake = FakeGraphServer.start();
        blobs.put(Recordings.sha256(content), content);
    }

    @AfterEach
    void stop() {
        fake.close();
    }

    /** The calls both the recording and the replaying client make. */
    private static String calls(GraphClient graph, String driveId, byte[] upload) throws Exception {
        JsonNode created = graph.putBytes("/drives/" + driveId + "/root:/a.txt:/content", upload,
                upload.length, "text/plain", Map.of("if-match", "\"e1\""));
        String itemId = created.path("id").asString();
        JsonNode patched = graph.execute(new GraphClient.Call("PATCH",
                "/drives/" + driveId + "/items/" + itemId, Map.of(),
                GraphClient.object().put("name", "b.txt"))).body();
        byte[] downloaded = graph.getBytes("/drives/" + driveId + "/items/" + itemId + "/content");
        return itemId + " " + patched.path("createdBy").path("user").path("displayName").asString()
                + " " + new String(downloaded, StandardCharsets.UTF_8);
    }

    @Test
    void aRecordedRunReplaysWithoutTheServerAndRefusesOtherRequests(@TempDir Path directory)
            throws Exception {
        String base = fake.baseUrl();
        String itemJson = "{\"id\":\"" + ITEM + "\",\"eTag\":\"\\\"{" + USER + "},1\\\"\","
                + "\"createdBy\":{\"user\":{\"id\":\"" + USER + "\",\"displayName\":\"Ada\","
                + "\"email\":\"ada@contoso.com\"}}}";
        fake.stub("PUT", "/drives/" + DRIVE + "/root:/a.txt:/content",
                FakeGraphServer.Stub.json(itemJson));
        fake.stub("PATCH", "/drives/" + DRIVE + "/items/" + ITEM,
                FakeGraphServer.Stub.json(itemJson));
        fake.stub("/drives/" + DRIVE + "/items/" + ITEM + "/content", FakeGraphServer.empty(302,
                Map.of("Location", "http://localhost:" + base.substring(base.lastIndexOf(':') + 1)
                        + "/download/1?tempauth=eyJ0eXAiOiJKV1QifQ.eyJhdWQiOiJ4In0.c2ln")));
        fake.stub("/download/1", FakeGraphServer.Stub.bytes(content, "text/plain"));

        RecordingScrubber scrubber = new RecordingScrubber(base);
        RecordingTransport recorder = new RecordingTransport(
                HttpClient.newHttpClient()::send, scrubber, blobs, base);
        String live = calls(new GraphClient(base, () -> "secret-token",
                AuthMode.AUTH_MODE_APPLICATION, recorder), DRIVE, content);
        assertThat(live).isEqualTo(ITEM + " Ada the file content\n");
        assertThat(recorder.save(directory)).isEqualTo(4);
        fake.close();

        List<Path> files = Recordings.exchanges(directory);
        assertThat(files).extracting(file -> file.getFileName().toString()).containsExactly(
                "001-PUT-drives-root-a.txt-content.json", "002-PATCH-drives-items.json",
                "003-GET-drives-items-content.json", "004-GET-external.json");
        for (Path file : files) {
            String text = Files.readString(file);
            assertThat(text).doesNotContain("secret-token", ITEM, DRIVE, USER, "Ada", "contoso",
                    "tempauth");
        }
        JsonNode put = Recordings.JSON.readTree(files.get(0).toFile());
        assertThat(put.path("request").path("url").asString())
                .isEqualTo(base + "/drives/b!drive-0001/root:/a.txt:/content");
        assertThat(put.path("request").path("authorized").asBoolean()).isTrue();
        assertThat(put.path("request").path("headers").path("if-match").asString())
                .isEqualTo("\"e1\"");
        assertThat(put.path("request").path("body").path("sha256").asString())
                .isEqualTo(Recordings.sha256(content));
        JsonNode download = Recordings.JSON.readTree(files.get(3).toFile());
        assertThat(download.path("request").path("authorized").asBoolean()).isFalse();
        assertThat(download.path("response").path("body").path("blob").asString())
                .isEqualTo(Recordings.sha256(content));

        ReplayTransport replay = new ReplayTransport(blobs);
        GraphClient replayed = new GraphClient(base, () -> "another-token",
                AuthMode.AUTH_MODE_APPLICATION, replay, ReplayTransport.LIMITS);
        replay.begin(directory);
        assertThat(calls(replayed, "b!drive-0001", content))
                .isEqualTo("item-0001 Identity 1 the file content\n");
        assertThat(replay.finish()).isEmpty();

        replay.begin(directory);
        assertThatThrownBy(() -> calls(replayed, "b!drive-0001",
                "other bytes".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IOException.class).hasMessageContaining("replay mismatch");
        assertThat(replay.finish()).hasSize(2);
    }

    @Test
    void aFolderLeftOutIsInNoListing(@TempDir Path directory) throws Exception {
        String base = fake.baseUrl();
        fake.stub("/drives/" + DRIVE + "/root/children", FakeGraphServer.Stub.json("{\"value\":["
                + "{\"id\":\"1\",\"name\":\"large\",\"parentReference\":{\"path\":\"/drives/d/root:\"}},"
                + "{\"id\":\"2\",\"name\":\"a.csv\",\"parentReference\":{\"path\":\"/drives/d/root:/large/b\"}},"
                + "{\"id\":\"3\",\"FileRef\":\"/Docs/large/a.txt\"},"
                + "{\"id\":\"4\",\"name\":\"b.txt\",\"parentReference\":{\"path\":\"/drives/d/root:/larger\"}},"
                + "{\"id\":\"5\",\"FileRef\":\"/Docs/c.txt\"}],\"@odata.count\":5}"));
        RecordingTransport recorder = new RecordingTransport(
                new WithoutFolder(RecordingTransport.http(), "large"), new RecordingScrubber(base), blobs, base);

        JsonNode listing = new GraphClient(base, () -> "secret-token", AuthMode.AUTH_MODE_APPLICATION, recorder)
                .get("/drives/" + DRIVE + "/root/children");
        assertThat(listing.path("value").findValuesAsString("id")).containsExactly("4", "5");
        assertThat(listing.path("@odata.count").asInt()).isEqualTo(5);

        assertThat(recorder.save(directory)).isEqualTo(1);
        JsonNode recorded = Recordings.JSON.readTree(Recordings.exchanges(directory).getFirst().toFile());
        assertThat(recorded.path("response").path("body").path("json").path("value")).hasSize(2);
    }

    @Test
    void aListingWithAFolderLeftOutIsOnePage() throws Exception {
        String base = fake.baseUrl();
        String route = "/drives/" + DRIVE + "/root/delta";
        fake.stub(route, FakeGraphServer.Stub.json("{\"value\":[{\"id\":\"0\",\"name\":\"root\",\"size\":1},"
                + "{\"id\":\"1\",\"name\":\"large\"}],\"@odata.nextLink\":\"" + base + route + "?token=2\"}"));
        fake.stub(route + "?token=2", FakeGraphServer.Stub.json("{\"value\":[{\"id\":\"2\",\"name\":\"a.txt\"},"
                + "{\"id\":\"0\",\"name\":\"root\",\"size\":2}],\"@odata.nextLink\":\"" + base + route + "?token=3\"}"));
        fake.stub(route + "?token=3", FakeGraphServer.Stub.json("{\"value\":[{\"id\":\"3\",\"name\":\"other\"}],"
                + "\"@odata.deltaLink\":\"" + base + route + "?token=4\"}"));

        JsonNode listing = new GraphClient(base, () -> "secret-token", AuthMode.AUTH_MODE_APPLICATION,
                new WithoutFolder(RecordingTransport.http(), "large", "other")).get(route);

        assertThat(listing.path("value").findValuesAsString("id")).containsExactly("2", "0");
        assertThat(listing.path("value").path(1).path("size").asInt()).isEqualTo(2);
        assertThat(listing.has("@odata.nextLink")).isFalse();
        assertThat(listing.path("@odata.deltaLink").asString()).endsWith("token=4");
    }

    @Test
    void aListingThatBreaksOffIsAFailureOfTheReadAsWithoutTheWrapper() {
        String route = "/drives/" + DRIVE + "/root/children";
        fake.stub(route, FakeGraphServer.Stub.json("{\"value\":[{\"id\":\"1\""));

        assertThatThrownBy(() -> new GraphClient(fake.baseUrl(), () -> "secret-token",
                AuthMode.AUTH_MODE_APPLICATION, new WithoutFolder(RecordingTransport.http(), "large")).get(route))
                .isInstanceOf(IOException.class).hasMessageStartingWith("the answer is not JSON: ");
    }
}
