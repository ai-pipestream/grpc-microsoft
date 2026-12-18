package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.GetItemRequest;
import ai.pipestream.microsoft.v1.GetMeRequest;
import ai.pipestream.microsoft.v1.ListChildrenRequest;
import ai.pipestream.microsoft.v1.ListChildrenResponse;
import ai.pipestream.microsoft.v1.ListDrivesRequest;
import ai.pipestream.microsoft.v1.ListSitesRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MicrosoftGrpcServiceTest {

    private FakeGraphServer fake;
    private Server server;
    private ManagedChannel channel;
    private MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub;

    @BeforeEach
    void startStack() throws Exception {
        fake = FakeGraphServer.start();
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.builder()
                .tenantId("t")
                .clientId("c")
                .clientSecret("s")
                .graphBaseUrl(fake.baseUrl())
                .build();
        GraphFiles files = new GraphFiles(new GraphClient(fake.baseUrl(), () -> "token"));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                // The service blocks on outbound flow control, as in production:
                // a direct executor would run it on the client thread and stall.
                .executor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
                .addService(new MicrosoftGrpcService(config, files))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        stub = MicrosoftServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stopStack() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdownNow();
        }
        if (fake != null) {
            fake.close();
        }
    }

    @Test
    void getMeAndListChildren() {
        fake.stub("/me", MicrosoftFixtures.meJson());
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root/children", MicrosoftFixtures.childrenJson(
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));

        assertThat(stub.getMe(GetMeRequest.getDefaultInstance()).getUser().getId())
                .isEqualTo("user-1");

        List<ListChildrenResponse> children = new ArrayList<>();
        stub.listChildren(ListChildrenRequest.newBuilder().setDriveId("drive-1").build())
                .forEachRemaining(children::add);
        assertThat(children).extracting(r -> r.getItem().getId()).containsExactly("file-1");
        assertThat(children.get(0).getItem().getListColumnsList()).isEmpty();

        assertThat(fake.requests()).allMatch(r -> r.authorization().equals("Bearer token"));
    }

    @Test
    void listSitesDrivesAndGetItem() {
        fake.stub("/sites", MicrosoftFixtures.sitesJson(
                MicrosoftFixtures.siteJson("site-1", "Docs")));
        fake.stub("/me/drives", MicrosoftFixtures.drivesJson(
                MicrosoftFixtures.driveJson("drive-1", "Docs")));
        fake.stub("/sites/site-1/drives", MicrosoftFixtures.drivesJson(
                MicrosoftFixtures.driveJson("drive-2", "Library")));
        fake.stub("/drives/drive-1/items/file-1",
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"));

        assertThat(stub.listSites(ListSitesRequest.newBuilder().setLimit(1).build())
                .getSitesList()).extracting(s -> s.getId()).containsExactly("site-1");
        assertThat(stub.listDrives(ListDrivesRequest.getDefaultInstance())
                .getDrivesList()).extracting(d -> d.getId()).containsExactly("drive-1");
        assertThat(stub.listDrives(ListDrivesRequest.newBuilder().setSiteId("site-1").build())
                .getDrivesList()).extracting(d -> d.getId()).containsExactly("drive-2");
        assertThat(stub.getItem(GetItemRequest.newBuilder()
                .setDriveId("drive-1")
                .setItemId("file-1")
                .build()).getItem().getName()).isEqualTo("notes.txt");
    }

    @Test
    void getItemAttachesListColumns() {
        fake.stub("/drives/drive-1/items/file-1",
                MicrosoftFixtures.fileJsonWithHashes("file-1", "notes.txt", "drive-1"));
        fake.stub("/drives/drive-1/items/file-1/listItem?$expand=fields",
                MicrosoftFixtures.listItemFieldsJson());
        DriveItem item = stub.getItem(GetItemRequest.newBuilder()
                .setDriveId("drive-1")
                .setItemId("file-1")
                .build()).getItem();
        assertThat(item.getName()).isEqualTo("notes.txt");
        assertThat(item.getEtag()).isEqualTo("etag-1");
        assertThat(item.getFile().getHashes().getSha256()).isEqualTo("bbb");
        assertThat(item.getListColumnsList()).extracting(c -> c.getName())
                .containsExactly("Title", "Count", "Flag", "When");
        assertThat(item.getListColumns(0).getStringValue()).isEqualTo("Notes");
        assertThat(item.getListColumns(1).getIntValue()).isEqualTo(3);
    }

    @Test
    void getItemWithMissingListItemHasEmptyColumns() {
        fake.stub("/drives/drive-1/items/file-1",
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"));
        DriveItem item = stub.getItem(GetItemRequest.newBuilder()
                .setDriveId("drive-1")
                .setItemId("file-1")
                .build()).getItem();
        assertThat(item.getName()).isEqualTo("notes.txt");
        assertThat(item.getListColumnsList()).isEmpty();
    }
}
