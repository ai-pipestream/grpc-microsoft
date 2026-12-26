package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Entity;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.ItemRetentionLabel;
import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.PublicationFacet;
import ai.pipestream.microsoft.v1.SharePointList;
import tools.jackson.databind.JsonNode;
import com.google.protobuf.Timestamp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Revision ids: one per state of an entity, whichever read it came from. */
class MicrosoftRevisionsTest {

    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");
    private static final String DRIVE = "drive-1";

    private final MicrosoftMapper mapper = new MicrosoftMapper();

    private static Entity entity(MicrosoftEntity.Builder record) {
        return MicrosoftEntities.toEntity("conn-1", record.build(), NOW, false, false);
    }

    private static Entity entity(DriveItem item) {
        return entity(MicrosoftEntity.newBuilder().setDriveItem(item));
    }

    private DriveItem file() throws IOException {
        return mapper.toDriveItem(Recordings.JSON.readTree(
                MicrosoftFixtures.fileJsonWithHashes("file-1", "notes.txt", DRIVE)), DRIVE);
    }

    @Test
    void aRevisionIsTheEtagAndADigestAndGivesTheEtagBack() {
        DriveItem small = DriveItem.newBuilder().setId("folder-1").setSize(1).build();
        String revision = MicrosoftRevisions.of("\"{ABC},2\"", small);

        assertThat(revision).startsWith("\"{ABC},2\"#").hasSize("\"{ABC},2\"#".length() + 16);
        assertThat(MicrosoftRevisions.of("\"{ABC},2\"", small)).isEqualTo(revision);
        assertThat(MicrosoftRevisions.of("\"{ABC},2\"", small.toBuilder().setSize(2).build()))
                .isNotEqualTo(revision);
        assertThat(MicrosoftRevisions.etag(revision)).isEqualTo("\"{ABC},2\"");
        assertThat(MicrosoftRevisions.etag("\"{ABC},2\"")).isEqualTo("\"{ABC},2\"");
        assertThat(MicrosoftRevisions.etag("")).isEmpty();
    }

    @Test
    void anEntityWithoutAnEtagHasNoRevision() {
        assertThat(MicrosoftRevisions.of("", DriveItem.newBuilder().setId("root").build())).isEmpty();
    }

    @Test
    void aDriveItemCarriesNeitherItsDownloadUrlNorTheMarkOfASharingChange() throws Exception {
        DriveItem file = file();
        assertThat(file.getDownloadUrl()).isNotEmpty();
        Entity first = entity(file);
        Entity again = entity(file.toBuilder().setDownloadUrl("https://contoso.sharepoint.com/download/other")
                .setSharingChanged(true).build());

        assertThat(first.getPayload().unpack(DriveItem.class).getDownloadUrl()).isEmpty();
        assertThat(again).isEqualTo(first);
        Entity attachment = entity(MicrosoftEntity.newBuilder().setListItem(ListItem.newBuilder().setSiteId("site-a")
                .setListId("list-1").setId("7").setDriveItem(file)));
        assertThat(attachment.getPayload().unpack(ListItem.class).getDriveItem().getDownloadUrl()).isEmpty();
    }

    @Test
    void whatOnlyTheOptionsOfAPassAddLeavesTheRevisionAsItIs() throws Exception {
        DriveItem file = file();
        DriveItem expanded = file.toBuilder().setRetentionLabel(ItemRetentionLabel.newBuilder().setName("Keep"))
                .setPublication(PublicationFacet.newBuilder().setVersionId("3.0")).build();

        assertThat(entity(expanded).getRevisionId()).isEqualTo(entity(file).getRevisionId());
        assertThat(entity(expanded).getPayload()).isNotEqualTo(entity(file).getPayload());
    }

    @Test
    void aFolderAndAListThatChangeUnderOneEtagGetANewRevision() {
        DriveItem folder = DriveItem.newBuilder().setDriveId(DRIVE).setId("folder-1").setEtag("\"f,1\"")
                .setSize(10).build();
        assertThat(entity(folder.toBuilder().setSize(22).build()).getRevisionId())
                .isNotEqualTo(entity(folder).getRevisionId());
        SharePointList list = SharePointList.newBuilder().setSiteId("site-a").setId("list-1").setEtag("\"l,1\"")
                .setDisplayName("Tasks").build();
        assertThat(entity(MicrosoftEntity.newBuilder().setList(list.toBuilder().setLastModifiedAt(
                Timestamp.newBuilder().setSeconds(NOW.getEpochSecond())))).getRevisionId())
                .isNotEqualTo(entity(MicrosoftEntity.newBuilder().setList(list)).getRevisionId());
    }

    /**
     * The delta, item and children reads of the recorded runs: every read of
     * one item under one eTag gives one revision and one payload, but for
     * folders whose size or child count moved, which get another revision.
     */
    @Test
    void theRecordedReadsOfOneEtagGiveOneRevision() throws Exception {
        int readAgain = 0;
        Set<String> routes = new HashSet<>();
        for (String run : List.of("microsoft", "microsoft-changes")) {
            Map<String, Map<String, List<Entity>>> read = new LinkedHashMap<>();
            for (DriveItem item : recordedDriveItems(Path.of("src/test/resources/recordings", run), routes)) {
                Entity entity = entity(item);
                read.computeIfAbsent(item.getId() + " " + item.getEtag(), key -> new HashMap<>())
                        .computeIfAbsent(folderState(item), key -> new ArrayList<>()).add(entity);
            }
            for (Map.Entry<String, Map<String, List<Entity>>> states : read.entrySet()) {
                Set<String> revisions = new HashSet<>();
                for (List<Entity> reads : states.getValue().values()) {
                    assertThat(reads).as(states.getKey()).extracting(Entity::getRevisionId).containsOnly(
                            reads.getFirst().getRevisionId());
                    assertThat(reads).as(states.getKey()).extracting(Entity::getPayload).containsOnly(
                            reads.getFirst().getPayload());
                    revisions.add(reads.getFirst().getRevisionId());
                    readAgain += reads.size() - 1;
                }
                assertThat(revisions).as(states.getKey()).hasSameSizeAs(states.getValue().keySet());
            }
        }
        assertThat(routes).contains("delta", "children", "item");
        assertThat(readAgain).isPositive();
    }

    private static String folderState(DriveItem item) {
        return item.hasFolder() ? item.getSize() + "/" + item.getFolder().getChildCount() : "";
    }

    /**
     * Every drive item with an eTag in the delta, item and children reads of
     * a recorded run that ask for an entity's properties.
     */
    private List<DriveItem> recordedDriveItems(Path run, Set<String> routes) throws IOException {
        List<Path> scenarios;
        try (Stream<Path> children = Files.list(run)) {
            scenarios = children.filter(Files::isDirectory).sorted().toList();
        }
        List<DriveItem> items = new ArrayList<>();
        for (Path scenario : scenarios) {
            for (Path file : Recordings.exchanges(scenario)) {
                JsonNode exchange = Recordings.JSON.readTree(file.toFile());
                String url = exchange.path("request").path("url").asString();
                JsonNode body = exchange.path("response").path("body").path("json");
                boolean entityRead = url.contains("/drives/") && (url.contains("/delta?")
                        || url.contains("$select=" + GraphPaths.driveItemSelect(false)));
                if (!exchange.path("request").path("method").asString().equals("GET") || !entityRead) {
                    continue;
                }
                Iterable<JsonNode> answered = body.path("value").isArray() ? body.path("value") : List.of(body);
                for (JsonNode node : answered) {
                    String driveId = node.path("parentReference").path("driveId").asString();
                    if (node.path("eTag").asString().isEmpty() || driveId.isEmpty()) {
                        continue;
                    }
                    routes.add(url.contains("/delta") ? "delta" : url.contains("/children") ? "children" : "item");
                    items.add(mapper.toDriveItem(node, driveId));
                }
            }
        }
        return items;
    }
}
