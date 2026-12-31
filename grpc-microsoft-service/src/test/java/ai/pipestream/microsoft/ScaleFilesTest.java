package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What {@link ScaleFiles} takes for its own files, and that it deletes nothing else. */
class ScaleFilesTest {

    private static final String ROOT = "/drives/d1/root/children";
    private static final String SEED = "/drives/d1/root:/pipestream-scale:/children";
    private static final String SECTION = "/drives/d1/root:/pipestream-scale/section-000:/children";

    private FakeGraphServer graph;
    private GraphClient client;
    private ScaleFiles files;

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        client = new GraphClient(graph.baseUrl(), () -> "token",
                ai.pipestream.microsoft.v1.AuthMode.AUTH_MODE_APPLICATION);
        files = new ScaleFiles(new GraphFiles(client), "d1");
        graph.stub(ROOT, list(folder("docs", "Documents"), folder("seed", "pipestream-scale")));
        graph.stub(SEED, list(folder("s0", "section-000")));
        graph.stub(SECTION, list(file("f0", "pipestream-scale-00000.txt"), file("f1", "pipestream-scale-00001.csv")));
        for (String id : new String[] {"s0", "seed"}) {
            graph.stub("POST", "/drives/d1/items/" + id + "/permanentDelete", FakeGraphServer.empty(204, Map.of()));
        }
    }

    @AfterEach
    void stop() {
        client.close();
        graph.close();
    }

    @Test
    void theSeedsFoldersAreDeletedForGoodAndNothingElse() throws Exception {
        ScaleFiles.Held held = files.held();
        assertThat(held.files()).isEqualTo(2);
        assertThat(held.bytes()).isEqualTo(20);
        assertThat(held.others()).isEmpty();

        files.delete(held);

        assertThat(graph.requests()).filteredOn(request -> !"GET".equals(request.method()))
                .extracting(FakeGraphServer.RecordedRequest::path)
                .containsExactly("/drives/d1/items/s0/permanentDelete", "/drives/d1/items/seed/permanentDelete");
    }

    @Test
    void anythingElseInTheSeedsFolderStopsTheDelete() throws Exception {
        graph.stub(SEED, list(folder("s0", "section-000"), file("x1", "notes.txt")));
        graph.stub(SECTION, list(file("f0", "pipestream-scale-00000.txt"), file("x2", "pipestream-scale-00001.txt"),
                file("x3", "pipestream-scale-00100.txt")));
        ScaleFiles.Held held = files.held();
        assertThat(held.files()).isEqualTo(1);
        assertThat(held.others()).containsExactly("pipestream-scale/notes.txt",
                "pipestream-scale/section-000/pipestream-scale-00001.txt",
                "pipestream-scale/section-000/pipestream-scale-00100.txt");

        assertThatThrownBy(() -> files.delete(held)).isInstanceOf(IllegalStateException.class);

        assertThat(graph.requests()).allMatch(request -> "GET".equals(request.method()));
    }

    @Test
    void aLibraryWithoutTheSeedHasNothingToDelete() throws Exception {
        graph.stub(ROOT, list(folder("docs", "Documents")));
        ScaleFiles.Held held = files.held();
        assertThat(held.isEmpty()).isTrue();

        files.delete(held);

        assertThat(graph.requests()).hasSize(1);
    }

    private static String list(String... items) {
        return "{\"value\":[" + String.join(",", items) + "]}";
    }

    private static String folder(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"folder\":{}}";
    }

    private static String file(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"size\":10,\"file\":{}}";
    }
}
