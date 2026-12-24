package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.FileFacet;
import ai.pipestream.microsoft.v1.FolderFacet;
import ai.pipestream.microsoft.v1.Malware;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import microsoft.graph.connectors.contracts.grpc.Content;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ContentItem;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * With {@code includeContent} on, a crawl item either carries the file's
 * text, correctly decoded, or says on its own status that the content was
 * left out and why. It never reports plain success for a file whose content
 * it dropped, and it never sends bytes that are not text as text.
 */
class ContentOmissionTest {

    private static final String DOCX =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    private FakeIntegrationCore core;
    private Server connectorServer;
    private ManagedChannel connectorChannel;
    private ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceBlockingStub crawler;

    @BeforeEach
    void startStack() throws Exception {
        core = new FakeIntegrationCore();
        String name = InProcessServerBuilder.generateName();
        connectorServer = InProcessServerBuilder.forName(name)
                .directExecutor()
                .addService(new ConnectorCrawlerServiceImpl(FakeIntegrationCore.PLAINTEXT, core.settings()))
                .build()
                .start();
        connectorChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        crawler = ConnectorCrawlerServiceGrpc.newBlockingStub(connectorChannel);
    }

    @AfterEach
    void stopStack() throws InterruptedException {
        if (connectorChannel != null) {
            connectorChannel.shutdownNow();
        }
        if (connectorServer != null) {
            connectorServer.shutdownNow();
            connectorServer.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (core != null) {
            core.close();
        }
    }

    @Test
    void anOfficeDocumentIsNotSentAsText() {
        // A docx is a zip. Its media type contains "xml" but its bytes are not text.
        byte[] zip = {'P', 'K', 3, 4, 20, 0, 6, 0, 8, 0, (byte) 0x9d, (byte) 0xe2, (byte) 0xff};
        core.changes.add(file("doc-1", "plan.docx", DOCX, zip));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(bit.getCrawlItem().getContentItem().hasContent())
                .as("zip bytes sent as the document's text").isFalse();
        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bit.getStatus().getStatusMessage()).contains("drive-1/doc-1", DOCX);
        assertThat(core.readRequests).as("bytes read that could never be sent").isEmpty();
    }

    @Test
    void aFileWhoseContentIsLeftOutSaysSoOnItsOwnStatus() {
        core.changes.add(file("pdf-1", "report.pdf", "application/pdf",
                "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)));
        core.changes.add(file("txt-1", "notes.txt", "text/plain",
                "hello".getBytes(StandardCharsets.UTF_8)));

        List<CrawlStreamBit> bits = fullCrawl(true);

        // The item is still indexed by its properties.
        assertThat(bits.get(0).getCrawlItem().getContentItem().getPropertyValues().getValuesMap())
                .containsKey(DataSourceSchemas.TITLE);
        assertThat(bits.get(0).getCrawlItem().getContentItem().hasContent()).isFalse();
        assertThat(bits.get(0).getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bits.get(0).getStatus().getStatusMessage())
                .contains("drive-1/pdf-1", "application/pdf");
        // The text file next to it is a plain success with its text.
        assertThat(bits.get(1).getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(bits.get(1).getCrawlItem().getContentItem().getContent().getContentValue())
                .isEqualTo("hello");
        // The crawl ends normally and counts what it left out.
        CrawlStreamBit last = bits.get(bits.size() - 1);
        assertThat(last.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(ConnectorCrawlerServiceImpl.cursors(last.getCrawlProgressMarker().getCustomMarkerData()))
                .isEqualTo(core.cursors);
        assertThat(last.getStatus().getStatusMessage()).contains("emitted 2", "1");
    }

    @Test
    void anIncrementalCrawlMarksLeftOutContentTheSameWay() {
        core.changes.add(file("pdf-1", "report.pdf", "application/pdf",
                "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)));

        List<IncrementalCrawlStreamBit> bits = new ArrayList<>();
        crawler.getIncrementalCrawlStream(GetIncrementalCrawlStreamRequest.newBuilder()
                .setCustomConfiguration(config(true))
                .build()).forEachRemaining(bits::add);

        assertThat(bits.get(0).getCrawlItem().getContentItem().hasContent()).isFalse();
        assertThat(bits.get(0).getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bits.get(0).getStatus().getStatusMessage())
                .contains("drive-1/pdf-1", "application/pdf");
    }

    @Test
    void aFileTooLargeToSendIsMarkedAndNeverRead() {
        core.changes.add(file("big-1", "big.log", "text/plain", null,
                CrawlItemMapper.CONTENT_CAP_BYTES + 1L));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(core.startRequests.get(0).getMetadataOnly()).isFalse();
        assertThat(core.readRequests).isEmpty();
        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bit.getStatus().getStatusMessage())
                .contains("drive-1/big-1", String.valueOf(CrawlItemMapper.CONTENT_CAP_BYTES));
    }

    @Test
    void aTextFileIsReadAtTheRevisionItsChangeCarries() {
        core.changes.add(file("txt-1", "notes.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8)));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(content(bit).getContentValue()).isEqualTo("hello");
        assertThat(core.readRequests).singleElement().satisfies(read -> {
            assertThat(read.getRevision().getRef()).isEqualTo(FakeIntegrationCore.driveItem("drive-1/txt-1"));
            assertThat(read.getRevision().getRevisionId()).isEqualTo("r-txt-1");
        });
    }

    @Test
    void aTextFileTheCoreCouldNotReadIsMarkedAndTheCrawlGoesOn() {
        core.changes.add(file("txt-1", "notes.txt", "text/plain", null, 12));
        core.changes.add(file("txt-2", "more.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8)));

        List<CrawlStreamBit> bits = fullCrawl(true);

        assertThat(bits.get(0).getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bits.get(0).getStatus().getStatusMessage()).contains("drive-1/txt-1", "NOT_READ");
        assertThat(content(bits.get(1)).getContentValue()).isEqualTo("hello");
        assertThat(bits.get(bits.size() - 1).getStatus().getResult()).isEqualTo(OperationResult.Success);
    }

    @Test
    void nothingIsReadOrMarkedWhenTheConnectionDoesNotAskForContent() {
        core.changes.add(file("pdf-1", "report.pdf", "application/pdf", null, 4096));
        core.changes.add(file("txt-1", "notes.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8)));

        List<CrawlStreamBit> bits = fullCrawl(false);

        assertThat(core.startRequests.get(0).getMetadataOnly()).isTrue();
        assertThat(core.readRequests).isEmpty();
        assertThat(bits).extracting(bit -> bit.getStatus().getResult())
                .containsOnly(OperationResult.Success);
    }

    @Test
    void foldersAndEmptyFilesHaveNoContentToLeaveOut() {
        core.changes.add(change(DriveItem.newBuilder().setId("dir-1").setName("Shared")
                .setDriveId("drive-1").setFolder(FolderFacet.getDefaultInstance()).build()));
        core.changes.add(file("empty-1", "empty.txt", "text/plain", null, 0));

        List<CrawlStreamBit> bits = fullCrawl(true);

        assertThat(bits).extracting(bit -> bit.getStatus().getResult())
                .containsOnly(OperationResult.Success);
        assertThat(core.readRequests).isEmpty();
    }

    @Test
    void aUtf16FileIsDecodedByItsByteOrderMark() {
        core.changes.add(file("txt-1", "notes.txt", "text/plain",
                withBom(new byte[] {(byte) 0xff, (byte) 0xfe}, "Größe: 5 €",
                        StandardCharsets.UTF_16LE)));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(content(bit).getContentValue()).isEqualTo("Größe: 5 €");
        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.Success);
    }

    @Test
    void aUtf8ByteOrderMarkIsNotPartOfTheText() {
        core.changes.add(file("csv-1", "people.csv", "text/csv",
                withBom(new byte[] {(byte) 0xef, (byte) 0xbb, (byte) 0xbf}, "name,city",
                        StandardCharsets.UTF_8)));

        assertThat(content(fullCrawl(true).get(0)).getContentValue()).isEqualTo("name,city");
    }

    @Test
    void theCharsetTheMediaTypeDeclaresIsUsed() {
        core.changes.add(file("txt-1", "menu.txt", "text/plain; charset=windows-1252",
                "café, 5 €".getBytes(Charset.forName("windows-1252"))));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(content(bit).getContentValue()).isEqualTo("café, 5 €");
        assertThat(content(bit).getContentType()).isEqualTo(Content.ContentType.Text);
    }

    @Test
    void anHtmlPageIsDecodedWithTheCharsetItDeclares() {
        String html = "<html><head><meta charset=\"iso-8859-1\"></head><body>Übersicht</body></html>";
        core.changes.add(file("page-1", "index.html", "text/html",
                html.getBytes(StandardCharsets.ISO_8859_1)));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(content(bit).getContentValue()).isEqualTo(html);
        assertThat(content(bit).getContentType()).isEqualTo(Content.ContentType.Html);
    }

    @Test
    void anXmlFileIsDecodedWithTheEncodingItDeclares() {
        String xml = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><note>Grüße</note>";
        core.changes.add(file("xml-1", "note.xml", "application/xml",
                xml.getBytes(StandardCharsets.ISO_8859_1)));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(content(bit).getContentValue()).isEqualTo(xml);
        assertThat(content(bit).getContentType()).isEqualTo(Content.ContentType.Text);
    }

    @Test
    void textThatIsNotValidInItsCharsetIsLeftOutNotSentAsGarbage() {
        // Latin-1 bytes with no declared charset: not valid UTF-8.
        core.changes.add(file("txt-1", "menu.txt", "text/plain",
                "café".getBytes(StandardCharsets.ISO_8859_1)));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(bit.getCrawlItem().getContentItem().hasContent())
                .as("content with replacement characters: %s",
                        bit.getCrawlItem().getContentItem().getContent().getContentValue())
                .isFalse();
        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bit.getStatus().getStatusMessage()).contains("drive-1/txt-1", "UTF-8");
    }

    @Test
    void aCharsetThisJvmDoesNotKnowLeavesTheContentOut() {
        core.changes.add(file("txt-1", "notes.txt", "text/plain; charset=x-no-such-charset",
                "hello".getBytes(StandardCharsets.UTF_8)));

        OperationStatus status = fullCrawl(true).get(0).getStatus();

        assertThat(status.getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(status.getStatusMessage()).contains("x-no-such-charset");
    }

    @Test
    void structuredTextTypesAreSentAsText() {
        core.changes.add(file("json-1", "a.json", "application/json",
                "{\"a\":1}".getBytes(StandardCharsets.UTF_8)));
        core.changes.add(file("feed-1", "feed.atom", "application/atom+xml",
                "<feed/>".getBytes(StandardCharsets.UTF_8)));
        core.changes.add(file("page-1", "page.xhtml", "application/xhtml+xml",
                "<html/>".getBytes(StandardCharsets.UTF_8)));

        List<CrawlStreamBit> bits = fullCrawl(true);
        Map<String, Content> contents = bits.stream().filter(CrawlStreamBit::hasCrawlItem)
                .collect(Collectors.toMap(bit -> bit.getCrawlItem().getItemId(), ContentOmissionTest::content));

        assertThat(contents.get("drive-1/json-1").getContentValue()).isEqualTo("{\"a\":1}");
        assertThat(contents.get("drive-1/json-1").getContentType()).isEqualTo(Content.ContentType.Text);
        assertThat(contents.get("drive-1/feed-1").getContentValue()).isEqualTo("<feed/>");
        assertThat(contents.get("drive-1/page-1").getContentType()).isEqualTo(Content.ContentType.Html);
        assertThat(bits).extracting(bit -> bit.getStatus().getResult())
                .containsOnly(OperationResult.Success);
    }

    private static Content content(CrawlStreamBit bit) {
        ContentItem item = bit.getCrawlItem().getContentItem();
        assertThat(item.hasContent()).as("content of %s: %s", bit.getCrawlItem().getItemId(),
                bit.getStatus().getStatusMessage()).isTrue();
        return item.getContent();
    }

    private static byte[] withBom(byte[] bom, String text, Charset charset) {
        byte[] encoded = text.getBytes(charset);
        byte[] out = new byte[bom.length + encoded.length];
        System.arraycopy(bom, 0, out, 0, bom.length);
        System.arraycopy(encoded, 0, out, bom.length, encoded.length);
        return out;
    }

    @Test
    void aFileLargerThanItWasListedIsMarkedTooLarge() {
        // Listed as 12 bytes, so it is read; the bytes read are over the limit.
        core.changes.add(file("txt-1", "notes.txt", "text/plain", null, 12));
        byte[] over = new byte[CrawlItemMapper.CONTENT_CAP_BYTES + 1];
        java.util.Arrays.fill(over, (byte) 'a');
        core.contents.put("drive-1/txt-1", ByteString.copyFrom(over));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(bit.getCrawlItem().getContentItem().hasContent()).isFalse();
        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bit.getStatus().getStatusMessage()).contains("drive-1/txt-1", "TOO_LARGE");
    }

    @Test
    void aFileFlaggedAsMalwareSaysSoAndIsNeverRead() {
        core.changes.add(FakeIntegrationCore.upsert(DriveItem.newBuilder()
                .setId("bad-1").setName("notes.txt").setDriveId("drive-1")
                .setFile(FileFacet.newBuilder().setMimeType("text/plain")).setSize(12)
                .setMalware(Malware.getDefaultInstance()).build()));
        core.contents.put("drive-1/bad-1", ByteString.copyFromUtf8("hello there!"));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(core.readRequests).isEmpty();
        assertThat(bit.getCrawlItem().getContentItem().hasContent()).isFalse();
        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bit.getStatus().getStatusMessage()).contains("drive-1/bad-1", "MALWARE");
    }

    @Test
    void aPackageHasNoContentToLeaveOut() {
        core.changes.add(FakeIntegrationCore.upsert(DriveItem.newBuilder()
                .setId("nb-1").setName("Notebook").setDriveId("drive-1").setSize(4096).build()));

        CrawlStreamBit bit = fullCrawl(true).get(0);

        assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(core.readRequests).isEmpty();
    }

    private List<CrawlStreamBit> fullCrawl(boolean includeContent) {
        List<CrawlStreamBit> bits = new ArrayList<>();
        crawler.getCrawlStream(GetCrawlStreamRequest.newBuilder()
                .setCustomConfiguration(config(includeContent))
                .build()).forEachRemaining(bits::add);
        return bits;
    }

    private CustomConfiguration config(boolean includeContent) {
        return CustomConfiguration.newBuilder().setConfiguration(FakeIntegrationCore.config(includeContent)).build();
    }

    private Change file(String id, String name, String mimeType, byte[] content) {
        return file(id, name, mimeType, content, content.length);
    }

    /** A file change; {@code content} is {@code null} when the core has no bytes for it. */
    private Change file(String id, String name, String mimeType, byte[] content, long size) {
        if (content != null) {
            core.contents.put("drive-1/" + id, ByteString.copyFrom(content));
        }
        return FakeIntegrationCore.upsert(DriveItem.newBuilder()
                .setId(id)
                .setName(name)
                .setDriveId("drive-1")
                .setFile(FileFacet.newBuilder().setMimeType(mimeType))
                .setSize(size)
                .build());
    }

    private static Change change(DriveItem item) {
        return FakeIntegrationCore.upsert(item);
    }
}
