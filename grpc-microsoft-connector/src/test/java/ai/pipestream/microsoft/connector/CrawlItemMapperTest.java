package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.Change;
import ai.pipestream.integration.v1.ChangeOperation;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.FileFacet;
import ai.pipestream.microsoft.v1.Identity;
import ai.pipestream.microsoft.v1.IdentitySet;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import microsoft.graph.connectors.contracts.grpc.Content;
import microsoft.graph.connectors.contracts.grpc.CrawlItem;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlItem;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CrawlItemMapperTest {

    @Test
    void mapsFileToContentItem() {
        DriveItem item = DriveItem.newBuilder()
                .setId("file-1")
                .setName("notes.txt")
                .setDriveId("drive-1")
                .setWebUrl("https://contoso/notes.txt")
                .setFile(FileFacet.newBuilder().setMimeType("text/plain"))
                .setSize(5)
                .setCreatedBy(IdentitySet.newBuilder()
                        .setUser(Identity.newBuilder().setId("u1").setDisplayName("Ada")))
                .build();

        CrawlItemMapper.Mapped<CrawlItem> mapped = CrawlItemMapper.toCrawlItem(item,
                Optional.of(ByteString.copyFromUtf8("hello")), true);
        CrawlItem crawl = mapped.item();

        assertThat(mapped.omittedContent()).isEmpty();
        assertThat(crawl.getItemType()).isEqualTo(CrawlItem.ItemType.ContentItem);
        assertThat(crawl.getItemId()).isEqualTo("drive-1/file-1");
        assertThat(crawl.getContentItem().getPropertyValues().getValuesMap()
                .get(DataSourceSchemas.TITLE).getStringValue()).isEqualTo("notes.txt");
        assertThat(crawl.getContentItem().getPropertyValues().getValuesMap()
                .get(DataSourceSchemas.FILE_EXTENSION).getStringValue()).isEqualTo("txt");
        assertThat(crawl.getContentItem().getPropertyValues().getValuesMap()
                .get(DataSourceSchemas.CREATED_BY).getPrincipalValue().getExternalName())
                .isEqualTo("Ada");
        assertThat(crawl.getContentItem().getContent().getContentType())
                .isEqualTo(Content.ContentType.Text);
        assertThat(crawl.getContentItem().getContent().getContentValue()).isEqualTo("hello");
    }

    @Test
    void aDeleteIsSentUnderTheIdItsUpsertWasIndexedWith() {
        DriveItem indexed = DriveItem.newBuilder().setId("file-1").setDriveId("drive-1")
                .setName("notes.txt").build();
        Change change = delete(FakeIntegrationCore.driveItem("drive-1/file-1"));

        IncrementalCrawlItem item = CrawlItemMapper.deletedItem(change).orElseThrow();

        assertThat(item.getItemType()).isEqualTo(IncrementalCrawlItem.ItemType.DeletedItem);
        assertThat(item.getItemId()).isEqualTo("drive-1/file-1")
                .isEqualTo(CrawlItemMapper.toCrawlItem(indexed, Optional.empty(), true).item().getItemId());
        assertThat(CrawlItemMapper.driveItem(change)).as("a delete is no upsert").isEmpty();
    }

    @Test
    void aDeleteThatNamesNoItemIsRefusedNotSentUnderAnotherId() {
        Change bare = delete(FakeIntegrationCore.driveItem(""));

        assertThatThrownBy(() -> CrawlItemMapper.deletedItem(bare))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("c1");
    }

    @Test
    void aDeleteOfAnEntityThatIsNeverIndexedIsSkippedLikeItsUpsert() {
        Change change = delete(FakeIntegrationCore.driveItem("site-a/L1/7").toBuilder().setKind("list_item").build());

        assertThat(CrawlItemMapper.deletedItem(change)).isEmpty();
    }

    private static Change delete(EntityRef ref) {
        return Change.newBuilder()
                .setChangeId("c1")
                .setOperation(ChangeOperation.CHANGE_OPERATION_DELETE)
                .setEntity(Entity.newBuilder().setRef(ref))
                .build();
    }

    @Test
    void skipsNonDriveItemEntities() {
        Change change = Change.newBuilder()
                .setChangeId("c2")
                .setOperation(ChangeOperation.CHANGE_OPERATION_UPSERT)
                .setEntity(Entity.newBuilder()
                        .setRef(FakeIntegrationCore.driveItem("drive-1").toBuilder().setKind("drive"))
                        .setPayload(Any.pack(Drive.newBuilder().setId("drive-1").build())))
                .build();

        assertThat(CrawlItemMapper.driveItem(change)).isEmpty();
    }

    @Test
    void aDriveItemChangeWhosePayloadIsNotADriveItemIsRefused() {
        Change change = Change.newBuilder()
                .setChangeId("c3")
                .setOperation(ChangeOperation.CHANGE_OPERATION_UPSERT)
                .setEntity(Entity.newBuilder()
                        .setRef(FakeIntegrationCore.driveItem("drive-1/file-1"))
                        .setPayload(Any.pack(Drive.newBuilder().setId("drive-1").build())))
                .build();

        assertThatThrownBy(() -> CrawlItemMapper.driveItem(change))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("c3").hasMessageContaining("drive-1/file-1");
    }

    @Test
    void textAtTheLimitIsSentAndOneByteMoreIsLeftOut() {
        byte[] atLimit = new byte[CrawlItemMapper.CONTENT_CAP_BYTES];
        java.util.Arrays.fill(atLimit, (byte) 'a');
        byte[] over = new byte[CrawlItemMapper.CONTENT_CAP_BYTES + 1];
        java.util.Arrays.fill(over, (byte) 'a');

        assertThat(map("text/plain", atLimit).item().getContentItem().getContent()
                .getContentValue()).hasSize(CrawlItemMapper.CONTENT_CAP_BYTES);
        CrawlItemMapper.Mapped<CrawlItem> mapped = map("text/plain", over);
        assertThat(mapped.item().getContentItem().hasContent()).isFalse();
        assertThat(mapped.omittedContent().orElseThrow().reason())
                .isEqualTo(OmittedContent.Reason.TOO_LARGE);
    }

    @Test
    void theLimitIsOnTheTextAsItIsSentNotOnTheFileBytes() {
        // Each of these characters is two bytes as UTF-16 and three as UTF-8:
        // the file is under the limit, the text GCA would receive is over it.
        String text = "\u4e2d".repeat(CrawlItemMapper.CONTENT_CAP_BYTES / 2 - 4);
        byte[] utf16 = ("\ufeff" + text).getBytes(StandardCharsets.UTF_16LE);
        assertThat(utf16.length).isLessThan(CrawlItemMapper.CONTENT_CAP_BYTES);

        CrawlItemMapper.Mapped<CrawlItem> mapped = map("text/plain", utf16);

        assertThat(mapped.item().getContentItem().hasContent()).isFalse();
        OmittedContent omitted = mapped.omittedContent().orElseThrow();
        assertThat(omitted.reason()).isEqualTo(OmittedContent.Reason.TOO_LARGE);
        assertThat(omitted.detail()).contains("UTF-8");
    }

    @Test
    void aUtf32ByteOrderMarkIsNotTakenForUtf16() {
        byte[] utf32 = ("\ufeff" + "héllo").getBytes(Charset.forName("UTF-32LE"));

        assertThat(map("text/plain", utf32).item().getContentItem().getContent()
                .getContentValue()).isEqualTo("héllo");
    }

    @Test
    void aByteOrderMarkWinsOverTheDeclaredCharset() {
        byte[] utf8 = ("\ufeff" + "héllo").getBytes(StandardCharsets.UTF_8);

        assertThat(map("text/plain; charset=iso-8859-1", utf8).item().getContentItem()
                .getContent().getContentValue()).isEqualTo("héllo");
    }

    @Test
    void aQuotedCharsetParameterIsRead() {
        assertThat(map("text/plain; format=flowed; charset=\"ISO-8859-1\"",
                "héllo".getBytes(StandardCharsets.ISO_8859_1)).item().getContentItem()
                .getContent().getContentValue()).isEqualTo("héllo");
    }

    @Test
    void anAsciiReadableDeclarationOfUtf16IsNotBelieved() {
        byte[] html = "<meta charset=\"utf-16\"><p>héllo</p>".getBytes(StandardCharsets.UTF_8);

        assertThat(map("text/html", html).item().getContentItem().getContent()
                .getContentValue()).isEqualTo("<meta charset=\"utf-16\"><p>héllo</p>");
    }

    @Test
    void richTextMarkupAndFilesWithoutAMediaTypeAreNotText() {
        byte[] rtf = "{\\rtf1\\ansi hello}".getBytes(StandardCharsets.US_ASCII);

        for (String mime : new String[] {"text/rtf", "application/rtf", "",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.ms-excel", "image/png", "application/zip"}) {
            CrawlItemMapper.Mapped<CrawlItem> mapped = map(mime, rtf);
            assertThat(mapped.item().getContentItem().hasContent()).as(mime).isFalse();
            assertThat(mapped.omittedContent().orElseThrow().reason()).as(mime)
                    .isEqualTo(OmittedContent.Reason.NOT_TEXT);
        }
    }

    @Test
    void mediaTypesAreMatchedWithoutRegardToCase() {
        assertThat(map("Text/Plain; Charset=UTF-8", "hello".getBytes(StandardCharsets.UTF_8))
                .item().getContentItem().getContent().getContentValue()).isEqualTo("hello");
    }

    private static CrawlItemMapper.Mapped<CrawlItem> map(String mimeType, byte[] content) {
        return CrawlItemMapper.toCrawlItem(DriveItem.newBuilder()
                .setId("file-1")
                .setName("file")
                .setDriveId("drive-1")
                .setFile(FileFacet.newBuilder().setMimeType(mimeType))
                .setSize(content.length)
                .build(), Optional.of(ByteString.copyFrom(content)), true);
    }
}
