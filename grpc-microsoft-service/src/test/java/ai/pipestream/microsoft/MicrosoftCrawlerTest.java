package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.ChangeSource;
import ai.pipestream.microsoft.v1.DeltaPreferences;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.CrawlCursor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MicrosoftCrawlerTest {

    private FakeGraphServer fake;
    private MicrosoftConnectorConfig config;
    private GraphFiles files;

    @BeforeEach
    void start() throws Exception {
        fake = FakeGraphServer.start();
        config = MicrosoftConnectorConfig.builder()
                .tenantId("t")
                .clientId("c")
                .clientSecret("s")
                .graphBaseUrl(fake.baseUrl())
                .build();
        files = new GraphFiles(new GraphClient(fake.baseUrl(), () -> "token"));
    }

    @AfterEach
    void stop() {
        fake.close();
    }

    private String link(String token) {
        return fake.baseUrl() + "/drives/drive-1/root/delta?token=" + token;
    }

    @Test
    void firstPassIsAFullDeltaEnumerationAcrossPages() throws Exception {
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root/delta", MicrosoftFixtures.pageJson(link("page2"),
                MicrosoftFixtures.rootJson("drive-1"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"),
                MicrosoftFixtures.folderJson("folder-1", "Shared", "drive-1")));
        fake.stub("/drives/drive-1/root/delta?token=page2", MicrosoftFixtures.deltaJson(link("d1"),
                MicrosoftFixtures.fileJson("file-2", "nested.txt", "drive-1")));
        fake.stub("/drives/drive-1/items/file-1/listItem?$expand=fields", """
                {"id":"7","contentType":{"id":"0x0101","name":"Document"},
                 "fields":{"Title":"Notes","Count":2,"@odata.etag":"e"}}
                """);

        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();
        MicrosoftCrawler.Result result = new MicrosoftCrawler(config, files, sink).crawl();

        FakeGraphServer.RecordedRequest first = fake.requestsTo("/drives/drive-1/root/delta").get(0);
        assertThat(first.query()).isEqualTo("$select=" + GraphPaths.DRIVE_ITEM_SELECT);
        assertThat(first.prefer()).isNull();
        assertThat(fake.requestsTo("/drives/drive-1/root/delta")).extracting(r -> r.query())
                .containsExactly("$select=" + GraphPaths.DRIVE_ITEM_SELECT, "token=page2");
        assertThat(fake.requestsTo("/drives/drive-1/root/children")).isEmpty();

        assertThat(sink.changes()).extracting(c -> c.getEntity().getEntityId())
                .containsExactly("drive-1", "root", "file-1", "folder-1", "file-2");
        assertThat(sink.changes()).allMatch(c -> c.getSource() == ChangeSource.CHANGE_SOURCE_CRAWL)
                .allMatch(c -> c.getOperation() == ChangeOperation.CHANGE_OPERATION_UPSERT)
                .allMatch(c -> !c.getCursor().isBlank()
                        && c.getCursor().equals(sink.changes().getFirst().getCursor()));
        MicrosoftSnapshot snapshot = sink.snapshots().get(0);
        assertThat(snapshot.getSource()).isEqualTo(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(snapshot.getCursor()).isEqualTo(link("d1"));
        assertThat(snapshot.getEntityCountsMap()).containsEntry("drive", 1L)
                .containsEntry("file", 2L).containsEntry("folder", 1L).containsEntry("root", 1L);
        assertThat(result.fullSweep()).isTrue();
        assertThat(result.cursor().getDriveDeltaLinksMap()).containsEntry("drive-1", link("d1"));

        DriveItem notes = item(sink, "file-1");
        assertThat(notes.getListColumnsList()).extracting(c -> c.getName())
                .containsExactly("Title", "Count");
        assertThat(notes.getListItemId()).isEqualTo("7");
        assertThat(notes.getContentType().getName()).isEqualTo("Document");
        assertThat(item(sink, "file-2").getListColumnsList()).isEmpty();
        assertThat(item(sink, "folder-1").getFolder().getChildCount()).isEqualTo(1);
    }

    @Test
    void incrementalPassEmitsOnlyChangesAndDeletes() throws Exception {
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root/delta?token=d1", MicrosoftFixtures.deltaJson(link("d2"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1"),
                MicrosoftFixtures.deletedJson("file-2", "drive-1")));
        CrawlCursor since = CrawlCursor.newBuilder().putDriveDeltaLinks("drive-1", link("d1")).build();
        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();

        MicrosoftCrawler.Result result = new MicrosoftCrawler(config, files, sink,
                options(since, DeltaPreferences.newBuilder().setHierarchicalSharing(true)
                        .setShowRemovedAsDeleted(true).build())).crawl();

        FakeGraphServer.RecordedRequest delta = fake.only("/drives/drive-1/root/delta");
        assertThat(delta.query()).isEqualTo("token=d1");
        assertThat(delta.prefer()).isEqualTo("hierarchicalsharing, deltashowremovedasdeleted");
        MicrosoftChange deleted = sink.changes().stream()
                .filter(c -> c.getEntity().getEntityId().equals("file-2")).findFirst().orElseThrow();
        assertThat(deleted.getOperation()).isEqualTo(ChangeOperation.CHANGE_OPERATION_DELETE);
        assertThat(deleted.getSource()).isEqualTo(ChangeSource.CHANGE_SOURCE_DELTA);
        assertThat(deleted.getCursor()).isEqualTo(link("d1"));
        assertThat(deleted.getEntity().getDriveItem().hasDeleted()).isTrue();
        assertThat(fake.requestsTo("/drives/drive-1/items/file-2/listItem")).isEmpty();
        assertThat(sink.snapshots().get(0).getSource()).isEqualTo(ChangeSource.CHANGE_SOURCE_DELTA);
        assertThat(sink.snapshots().get(0).getEntityCountsMap()).containsEntry("deleted", 1L);
        assertThat(result.fullSweep()).isFalse();
        assertThat(result.cursor().getDriveDeltaLinksMap()).containsEntry("drive-1", link("d2"));
    }

    @Test
    void goneDeltaLinkRestartsTheDriveAsAFullSweep() throws Exception {
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root/delta?token=stale", FakeGraphServer.error(410,
                "resyncChangesApplyDifferences", Map.of("Location", link("fresh"))));
        fake.stub("/drives/drive-1/root/delta?token=fresh", MicrosoftFixtures.deltaJson(link("d3"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        CrawlCursor since = CrawlCursor.newBuilder().putDriveDeltaLinks("drive-1", link("stale")).build();
        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();

        MicrosoftCrawler.Result result = new MicrosoftCrawler(config, files, sink,
                options(since, DeltaPreferences.getDefaultInstance())).crawl();

        assertThat(fake.requestsTo("/drives/drive-1/root/delta")).extracting(r -> r.query())
                .containsExactly("token=stale", "token=fresh");
        MicrosoftChange file = sink.changes().stream()
                .filter(c -> c.getEntity().getEntityId().equals("file-1")).findFirst().orElseThrow();
        assertThat(file.getSource()).isEqualTo(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(file.getCursor()).isNotBlank().doesNotStartWith("http");
        assertThat(sink.snapshots().get(0).getSource()).isEqualTo(ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(result.fullSweep()).isTrue();
        assertThat(result.cursor().getDriveDeltaLinksMap()).containsEntry("drive-1", link("d3"));
    }

    @Test
    void folderPathFiltersTheWholeDriveFeedByAncestry() throws Exception {
        fake.stub("/me/drive", MicrosoftFixtures.driveJson("drive-1", "Docs"));
        fake.stub("/drives/drive-1/root:/Shared:", "{\"id\":\"folder-1\"}");
        fake.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("d1"),
                MicrosoftFixtures.rootJson("drive-1"),
                MicrosoftFixtures.fileJson("file-1", "top.txt", "drive-1"),
                MicrosoftFixtures.folderJson("folder-1", "Shared", "drive-1"),
                """
                {"id":"file-2","name":"nested.txt","size":3,"file":{"mimeType":"text/plain"},
                 "parentReference":{"id":"folder-1","driveId":"drive-1"}}
                """,
                """
                {"id":"file-3","name":"deep.txt","size":3,"file":{"mimeType":"text/plain"},
                 "parentReference":{"id":"sub-1","driveId":"drive-1"}}
                """));
        fake.stub("/drives/drive-1/items/sub-1",
                "{\"id\":\"sub-1\",\"parentReference\":{\"id\":\"folder-1\"}}");
        MicrosoftConnectorConfig scoped = MicrosoftConnectorConfig.builder()
                .tenantId("t").clientId("c").clientSecret("s").graphBaseUrl(fake.baseUrl())
                .folderPath("/Shared").build();
        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();

        new MicrosoftCrawler(scoped, files, sink).crawl();

        assertThat(sink.changes()).extracting(c -> c.getEntity().getEntityId())
                .containsExactly("drive-1", "file-2", "file-3");
        assertThat(fake.only("/drives/drive-1/items/sub-1").query())
                .isEqualTo("$select=id,parentReference");
    }

    @Test
    void aPassSweepsSitesDrivesAndListsThenResumesFromItsCursor() throws Exception {
        String site = "contoso.sharepoint.com,c1,w1";
        String lists = "/sites/" + site + "/lists";
        String driveLink = fake.baseUrl() + "/drives/d1/root/delta?token=a";
        String listLink = fake.baseUrl() + lists + "/L1/items/delta?token=a";
        fake.stub("/sites/" + site, "{\"id\":\"" + site + "\",\"name\":\"finance\"}");
        fake.stub("/sites/" + site + "/drives", """
                {"value":[{"id":"d1","name":"Docs","driveType":"documentLibrary"},
                          {"id":"d9","name":"Site Assets","driveType":"documentLibrary","system":{}}]}
                """);
        fake.stub("/drives/d1/root/delta", MicrosoftFixtures.deltaJson(driveLink,
                MicrosoftFixtures.fileJson("x1", "a.txt", "d1")));
        fake.stub(lists, """
                {"value":[{"id":"L1","name":"Tasks","list":{"template":"genericList"}},
                          {"id":"L0","name":"Docs","list":{"template":"documentLibrary"}}]}
                """);
        fake.stub(lists + "/L1/items/delta", MicrosoftFixtures.deltaJson(listLink,
                "{\"id\":\"1\",\"fields\":{\"Title\":\"T\"}}"));
        MicrosoftCrawler.Options options = new MicrosoftCrawler.Options(List.of(), List.of(site), "", true, false,
                false, false, true, false, false, DeltaPreferences.getDefaultInstance(), false, false, false,
                CrawlCursor.getDefaultInstance());

        InMemoryMicrosoftChangeSink first = new InMemoryMicrosoftChangeSink();
        CrawlCursor cursor = new MicrosoftCrawler(config, files, first, options).crawl().cursor();

        assertThat(fake.requestsTo("/drives/d9/root/delta")).isEmpty();
        assertThat(fake.requestsTo(lists + "/L0/items/delta")).isEmpty();
        assertThat(first.changes()).extracting(c -> c.getEntity().getEntityId())
                .containsExactly(site, "d1", "x1", "L1", "L1/1");
        assertThat(first.snapshots()).extracting(MicrosoftSnapshot::getSource)
                .containsExactly(ChangeSource.CHANGE_SOURCE_CRAWL, ChangeSource.CHANGE_SOURCE_CRAWL);
        assertThat(cursor.getDriveDeltaLinksMap()).containsEntry("d1", driveLink);
        assertThat(cursor.getListDeltaLinksMap()).containsEntry(site + "/L1", listLink);

        fake.stub("/drives/d1/root/delta?token=a", MicrosoftFixtures.deltaJson(driveLink + "b",
                MicrosoftFixtures.deletedJson("x1", "d1")));
        fake.stub(lists + "/L1/items/delta?token=a", MicrosoftFixtures.deltaJson(listLink + "b",
                "{\"id\":\"1\",\"deleted\":{\"state\":\"deleted\"}}"));
        InMemoryMicrosoftChangeSink second = new InMemoryMicrosoftChangeSink();
        CrawlCursor next = new MicrosoftCrawler(config, files, second, options.withSince(cursor)).crawl().cursor();

        assertThat(second.changes()).filteredOn(c -> c.getOperation() == ChangeOperation.CHANGE_OPERATION_DELETE)
                .extracting(c -> c.getEntity().getEntityId()).containsExactly("x1", "L1/1");
        assertThat(second.snapshots()).extracting(MicrosoftSnapshot::getSource)
                .containsExactly(ChangeSource.CHANGE_SOURCE_DELTA, ChangeSource.CHANGE_SOURCE_DELTA);
        assertThat(next.getDriveDeltaLinksMap()).containsEntry("d1", driveLink + "b");
    }

    @Test
    void withSinceKeepsEveryOtherOption() {
        MicrosoftCrawler.Options security = new MicrosoftCrawler.Options(List.of("d"), List.of("s"),
                "/f", true, true, true, true, true, true, true,
                DeltaPreferences.getDefaultInstance(), true, true, true, CrawlCursor.getDefaultInstance());
        CrawlCursor since = CrawlCursor.newBuilder().putDriveDeltaLinks("d", "link").build();

        MicrosoftCrawler.Options resumed = security.withSince(since);

        assertThat(resumed.since()).isEqualTo(since);
        assertThat(resumed.withSince(security.since())).isEqualTo(security);
    }

    private MicrosoftCrawler.Options options(CrawlCursor since, DeltaPreferences prefs) {
        return new MicrosoftCrawler.Options(List.of(), List.of(), "", true, false, false,
                false, false, false, false, prefs, false, false, false, since);
    }

    private static DriveItem item(InMemoryMicrosoftChangeSink sink, String id) {
        return sink.changes().stream()
                .filter(c -> id.equals(c.getEntity().getEntityId()))
                .findFirst().orElseThrow()
                .getEntity().getDriveItem();
    }
}
