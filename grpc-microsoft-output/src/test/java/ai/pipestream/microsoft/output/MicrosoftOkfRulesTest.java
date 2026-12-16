package ai.pipestream.microsoft.output;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.ContentTypeInfo;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.FileFacet;
import ai.pipestream.microsoft.v1.FileHashes;
import ai.pipestream.microsoft.v1.FolderFacet;
import ai.pipestream.microsoft.v1.GraphUser;
import ai.pipestream.microsoft.v1.Identity;
import ai.pipestream.microsoft.v1.IdentitySet;
import ai.pipestream.microsoft.v1.ItemReference;
import ai.pipestream.microsoft.v1.ListColumn;
import ai.pipestream.microsoft.v1.ListInfo;
import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.Permission;
import ai.pipestream.microsoft.v1.SharePointGroupIdentity;
import ai.pipestream.microsoft.v1.SharePointIdentity;
import ai.pipestream.microsoft.v1.SharePointIdentitySet;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.SharingLink;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.okf.CatalogEntry;
import ai.pipestream.okf.OkfEntries;
import ai.pipestream.okf.OkfPluginWriter;
import ai.pipestream.okf.OkfRules;
import ai.pipestream.okf.OkfYaml;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The OKF rule file maps every Microsoft entity as {@link MicrosoftCatalog} maps its sync.v1 record. */
class MicrosoftOkfRulesTest {

    private static final Timestamp READ_AT = Timestamp.newBuilder().setSeconds(1_765_000_000).setNanos(5_000_000)
            .build();
    private static final Timestamp NOW = Timestamp.newBuilder().setSeconds(1_766_000_000).build();

    private static OkfRules rules;

    @BeforeAll
    static void load(@TempDir Path plugins) throws Exception {
        rules = OkfPluginWriter.write(Path.of("src/main/okf/microsoft.okf.txtpb"),
                MicrosoftEntity.getDescriptor().getFile(), plugins);
    }

    private static IdentitySet who(String id, String name) {
        return IdentitySet.newBuilder().setUser(Identity.newBuilder().setId(id).setDisplayName(name)).build();
    }

    private static List<ListColumn> columns() {
        return List.of(ListColumn.newBuilder().setName("Title").setStringValue("Budget | 2026").build(),
                ListColumn.newBuilder().setName("Count").setIntValue(42).build(),
                ListColumn.newBuilder().setName("Ratio").setDoubleValue(0.25).build(),
                ListColumn.newBuilder().setName("Big").setDoubleValue(1.0E10).build(),
                ListColumn.newBuilder().setName("Done").setBoolValue(true).build(),
                ListColumn.newBuilder().setName("Due").setTimestampValue(READ_AT).build(),
                ListColumn.newBuilder().setName("Tags").addStringValues("a").addStringValues("b").build(),
                ListColumn.newBuilder().setName("Notes").setStringValue("line one\nline two").build());
    }

    @Test
    void sitesDrivesAndUsersMatch() {
        same("site-1", MicrosoftEntity.newBuilder().setSite(Site.newBuilder().setId("site-1").setName("pipestream")
                .setDisplayName("Welcome").setWebUrl("https://example.invalid/sites/Welcome")));
        same("site-2", MicrosoftEntity.newBuilder().setSite(Site.newBuilder().setId("site-2").setName("bare")));
        same("drive-1", MicrosoftEntity.newBuilder().setDrive(Drive.newBuilder().setId("drive-1").setName("Documents")
                .setDriveType("documentLibrary").setSiteId("site-1").setWebUrl("https://example.invalid/Shared")));
        same("user-1", MicrosoftEntity.newBuilder().setUser(GraphUser.newBuilder().setId("user-1")
                .setDisplayName("Ann").setMail("ann@example.invalid").setUserPrincipalName("ann@example.invalid")));
        same("user-2", MicrosoftEntity.newBuilder().setUser(GraphUser.newBuilder().setId("user-2")));
    }

    @Test
    void driveItemsMatchFetchedOrNot() {
        DriveItem file = DriveItem.newBuilder().setId("item-1").setName("plan.docx").setDriveId("drive-1")
                .setParentId("root").setWebUrl("https://example.invalid/plan.docx").setEtag("\"e1\"")
                .setDownloadUrl("https://example.invalid/download?token=secret").setSize(2048)
                .setDescription("The plan").setFile(FileFacet.newBuilder().setMimeType("application/msword")
                        .setHashes(FileHashes.newBuilder().setSha1("s1").setQuickXor("qx").setCrc32("c")))
                .setCreatedBy(who("u1", "Ann")).setLastModifiedBy(who("u2", " ")).addAllListColumns(columns())
                .build();
        same("item-1", MicrosoftEntity.newBuilder().setDriveItem(file));
        same("item-1", MicrosoftEntity.newBuilder().setDriveItem(file.toBuilder()
                .setContent(ByteString.copyFromUtf8("docx bytes"))));
        same("item-1", MicrosoftEntity.newBuilder().setDriveItem(file.toBuilder().clearDescription().clearFile()
                .clearListColumns().clearEtag().clearWebUrl().setContent(ByteString.copyFromUtf8("bytes"))));
        same("folder-1", MicrosoftEntity.newBuilder().setDriveItem(DriveItem.newBuilder().setId("folder-1")
                .setName("Specs").setDriveId("drive-1").setFolder(FolderFacet.newBuilder().setChildCount(3))
                .setCreatedBy(IdentitySet.getDefaultInstance())));
    }

    @Test
    void listsAndListItemsMatch() {
        same("list-1", MicrosoftEntity.newBuilder().setList(SharePointList.newBuilder().setId("list-1")
                .setName("tasks").setDisplayName("Tasks").setDescription("Team tasks").setSiteId("site-1")
                .setDriveId("drive-9").setWebUrl("https://example.invalid/lists/tasks").setCreatedBy(who("u1", "Ann"))
                .setList(ListInfo.newBuilder().setTemplate("genericList").setHidden(false))));
        same("list-2", MicrosoftEntity.newBuilder().setList(SharePointList.newBuilder().setId("list-2")
                .setName("hidden").setList(ListInfo.newBuilder().setHidden(true))));
        ListItem item = ListItem.newBuilder().setId("7").setListId("list-1").setSiteId("site-1").setEtag("\"3\"")
                .setWebUrl("https://example.invalid/lists/tasks/7").setContentType(ContentTypeInfo.newBuilder()
                        .setName("Item")).setCreatedBy(who("u1", "Ann")).setLastModifiedBy(who("", "Bob"))
                .addAllFields(columns()).build();
        same("7", MicrosoftEntity.newBuilder().setListItem(item));
        same("7", MicrosoftEntity.newBuilder().setListItem(item.toBuilder().setName("Named item")));
        same("8", MicrosoftEntity.newBuilder().setListItem(ListItem.newBuilder().setId("8").setListId("list-1")
                .addFields(ListColumn.newBuilder().setName("Title").setStringValue(" "))));
        same("9", MicrosoftEntity.newBuilder().setListItem(ListItem.newBuilder().setId("9").setListId("list-1")
                .addFields(ListColumn.newBuilder().setName("Title").setIntValue(5))));
    }

    @Test
    void permissionsMatch() {
        SharePointIdentitySet grantee = SharePointIdentitySet.newBuilder()
                .setUser(Identity.newBuilder().setId("u1").setDisplayName("Ann"))
                .setGroup(Identity.newBuilder().setId("g1"))
                .setSharePointGroup(SharePointGroupIdentity.newBuilder().setId("5").setDisplayName("Members"))
                .setSiteGroup(SharePointIdentity.newBuilder().setId("6").setDisplayName("Owners")).build();
        same("site-1/perm-1", MicrosoftEntity.newBuilder().setPermission(Permission.newBuilder().setId("perm-1")
                .addRoles("read").addRoles("write").setGrantedTo(grantee)
                .addGrantedToIdentities(SharePointIdentitySet.newBuilder()
                        .setApplication(Identity.newBuilder().setDisplayName("App")))
                .setLink(SharingLink.newBuilder().setType("view").setScope("organization"))
                .setInheritedFrom(ItemReference.newBuilder().setId("root"))));
        same("site-1/perm-2", MicrosoftEntity.newBuilder().setPermission(Permission.newBuilder().setId("perm-2")));
    }

    @Test
    void siteSecurityAndGroupsMatchAsGenericEntries() {
        for (FieldDescriptor variant : MicrosoftEntity.getDescriptor().getOneofs().getFirst().getFields()) {
            MicrosoftEntity.Builder record = MicrosoftEntity.newBuilder();
            record.setField(variant, record.newBuilderForField(variant).build());
            same("x-" + variant.getName(), record);
        }
    }

    @Test
    void kindsOutsideTheEntityAreNotWritten() {
        assertThat(rules.entry(entity("summary", "s", Timestamp.getDefaultInstance()), NOW)).isEmpty();
        assertThat(rules.kinds()).hasSize(MicrosoftEntity.getDescriptor().getOneofs().getFirst().getFieldCount());
    }

    /** Maps the record's variant through the rules and through MicrosoftCatalog and compares the results. */
    private static void same(String nativeId, MicrosoftEntity.Builder record) {
        record.setEntityId(nativeId).setIngestedAt(READ_AT);
        FieldDescriptor variant = record.getOneofFieldDescriptor(MicrosoftEntity.getDescriptor().getOneofs().getFirst());
        Entity entity = entity(variant.getName(), nativeId, (Message) record.getField(variant));

        CatalogEntry mapped = OkfEntries.catalogEntry(rules.entry(entity, NOW).orElseThrow());
        CatalogEntry expected = MicrosoftCatalog.from(record.build());

        assertThat(mapped.path()).as("path of %s", variant.getName()).isEqualTo(expected.path());
        assertThat(mapped.targetUri()).as("target of %s", variant.getName()).isEqualTo(expected.targetUri());
        assertThat(mapped.mediaType()).as("media type of %s", variant.getName()).isEqualTo(expected.mediaType());
        assertThat(mapped.kind()).as("kind of %s", variant.getName()).isEqualTo(expected.kind());
        assertThat(mapped.capture()).as("capture of %s", variant.getName()).isEqualTo(expected.capture());
        assertThat(mapped.resourceBody()).as("resource of %s", variant.getName()).isEqualTo(expected.resourceBody());
        assertThat(OkfYaml.render(mapped.concept())).as("concept of %s", variant.getName())
                .isEqualTo(OkfYaml.render(expected.concept()));
    }

    private static Entity entity(String kind, String nativeId, Message payload) {
        return Entity.newBuilder().setRef(EntityRef.newBuilder().setConnectorId("microsoft")
                .setConnectionId("conn-1").setKind(kind).setNativeId(nativeId)).setObservedAt(READ_AT)
                .setPayload(Any.pack(payload)).build();
    }
}
