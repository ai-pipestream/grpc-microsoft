package ai.pipestream.microsoft.output;

import ai.pipestream.microsoft.v1.FolderFacet;
import ai.pipestream.microsoft.v1.FileFacet;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.FileHashes;
import ai.pipestream.microsoft.v1.ListColumn;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.okf.CatalogEntry;
import ai.pipestream.okf.KnowledgeBundle;
import ai.pipestream.okf.OkfConformance;
import ai.pipestream.okf.warc.WarcArchive;
import ai.pipestream.okf.warc.WarcParse;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end OKF + WARC shape a Microsoft Graph crawl should present: the
 * stable web URL as WARC-Target-URI, a resource record only for fetched
 * bytes, SharePoint columns in markdown (not JSON), zip as a sibling never
 * nested in WARC.
 */
class MicrosoftOkfWarcPresentationTest {

    private static Timestamp ts() {
        return Timestamp.newBuilder().setSeconds(1_700_000_000).build();
    }

    @Test
    void graphBundleHasSiblingWarcNotZipInsideWarc() throws Exception {
        byte[] notes = "hello notes".getBytes(StandardCharsets.UTF_8);
        List<CatalogEntry> entries = new ArrayList<>();
        entries.add(entry(MicrosoftEntity.newBuilder()
                .setEntityId("site-1")
                .setSite(Site.newBuilder().setId("site-1").setName("ENG")
                        .setDisplayName("Engineering")
                        .setWebUrl("https://contoso.sharepoint.com/sites/ENG"))));
        entries.add(entry(MicrosoftEntity.newBuilder()
                .setEntityId("drive-1")
                .setDrive(Drive.newBuilder().setId("drive-1").setName("Docs")
                        .setDriveType("documentLibrary")
                        .setWebUrl("https://contoso.sharepoint.com/sites/ENG/Docs"))));
        entries.add(entry(MicrosoftEntity.newBuilder()
                .setEntityId("folder-1")
                .setDriveItem(DriveItem.newBuilder()
                        .setId("folder-1").setName("Shared").setDriveId("drive-1")
                        .setFolder(FolderFacet.newBuilder().setChildCount(1))
                        .setWebUrl("https://contoso.sharepoint.com/sites/ENG/Shared"))));
        entries.add(MicrosoftOkfTestRules.entry(MicrosoftEntity.newBuilder()
                .setEntityId("file-1")
                .setDriveItem(DriveItem.newBuilder()
                        .setId("file-1").setName("notes.txt").setDriveId("drive-1")
                        .setFile(FileFacet.newBuilder().setMimeType("text/plain")
                                .setHashes(FileHashes.newBuilder().setSha256("abc")))
                        .setWebUrl("https://contoso.sharepoint.com/sites/ENG/notes.txt")
                        .setDownloadUrl("https://contoso.sharepoint.com/download/notes.txt")
                        .setEtag("etag-1")
                        .addListColumns(ListColumn.newBuilder().setName("Title")
                                .setStringValue("Notes")))
                .setIngestedAt(ts()).build(), ByteString.copyFrom(notes)));

        KnowledgeBundle bundle = KnowledgeBundle.assemble(
                "Engineering library",
                "OKF v0.2 capture of a Microsoft connection.",
                MicrosoftOkfTestRules.rules().mapping().getActor(),
                Instant.parse("2026-08-23T12:00:00Z"),
                "grpc-microsoft/okf-producer",
                entries);
        Map<String, byte[]> written = new HashMap<>();
        bundle.write(object -> written.put(object.key(), object.content()), "eng");

        assertThat(OkfConformance.check(bundle.okf())).isEmpty();
        assertThat(text(written, "eng/okf/index.md")).contains("okf_version: \"0.2\"");
        assertThat(written).containsKeys("eng/okf/sites/site-1.md", "eng/okf/drives/drive-1.md",
                "eng/okf/items/drive-1/folder-1.md", "eng/okf/items/drive-1/file-1.md");
        String fileMd = text(written, "eng/okf/items/drive-1/file-1.md");
        assertThat(fileMd).contains("| Title | Notes |").contains("SHA-256: `abc`");
        assertThat(fileMd).doesNotContain("\"Title\": \"Notes\"");

        String collection = text(written, "eng/okf/collection.html");
        assertThat(collection).contains("href=\"https://contoso.sharepoint.com/sites/ENG/notes.txt\"");
        // The folder has no bytes: it is linked, and has no resource record.
        assertThat(collection).contains("href=\"https://contoso.sharepoint.com/sites/ENG/Shared\"");
        assertThat(collection).doesNotContain("contoso.sharepoint.com/download/");
        assertThat(collection).contains("href=\"https://contoso.sharepoint.com/sites/ENG\"");
        assertThat(collection).doesNotContain("href=\"items/drive-1/file-1.md\"");

        byte[] zip = written.get("eng/bundle.zip");
        assertThat(zipEntries(zip)).contains("items/drive-1/file-1.md", "collection.html");

        byte[] warcBytes;
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(written.get("eng/bundle.warc.gz")))) {
            warcBytes = in.readAllBytes();
        }
        List<WarcParse.Record> records = WarcParse.parse(warcBytes);
        assertThat(records.get(0).type()).isEqualTo("warcinfo");
        assertThat(records.get(0).headers()).doesNotContainKey("WARC-Target-URI");

        List<WarcParse.Record> resources = records.stream()
                .filter(r -> "resource".equals(r.type())).toList();
        List<WarcParse.Record> conversions = records.stream()
                .filter(r -> "conversion".equals(r.type())).toList();
        assertThat(conversions).hasSize(entries.size());
        List<String> captured = entries.stream().filter(CatalogEntry::captured)
                .map(CatalogEntry::targetUri).toList();
        assertThat(captured).hasSize(3);
        assertThat(resources).extracting(WarcParse.Record::targetUri)
                .containsExactlyInAnyOrderElementsOf(
                        java.util.stream.Stream.concat(captured.stream(),
                                java.util.stream.Stream.of(WarcArchive.COLLECTION_URI)).toList())
                .doesNotContain("https://contoso.sharepoint.com/sites/ENG/Shared");

        WarcParse.Record fileResource = records.stream()
                .filter(r -> "https://contoso.sharepoint.com/sites/ENG/notes.txt".equals(r.targetUri()))
                .findFirst().orElseThrow();
        assertThat(fileResource.block()).isEqualTo(notes);

        String warcText = new String(warcBytes, StandardCharsets.ISO_8859_1);
        assertThat(warcText).doesNotContain("PK\u0003\u0004");
        assertThat(zip).isNotEmpty();
        assertThat(warcBytes.length).isNotEqualTo(zip.length);
    }

    private static CatalogEntry entry(MicrosoftEntity.Builder entity) {
        return MicrosoftOkfTestRules.entry(entity.setIngestedAt(ts()).build());
    }

    private static String text(Map<String, byte[]> written, String key) {
        assertThat(written).containsKey(key);
        return new String(written.get(key), StandardCharsets.UTF_8);
    }

    private static List<String> zipEntries(byte[] zip) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                names.add(entry.getName());
            }
        }
        return names;
    }
}
