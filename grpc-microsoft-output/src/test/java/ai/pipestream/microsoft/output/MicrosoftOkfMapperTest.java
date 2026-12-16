package ai.pipestream.microsoft.output;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.okf.CatalogEntry;
import ai.pipestream.okf.OkfEntityMapper;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;

/** Microsoft entities of the new contract mapped for the OKF sink. */
class MicrosoftOkfMapperTest {

    private static final Timestamp READ_AT = Timestamp.newBuilder().setSeconds(1_765_000_000).build();

    private final MicrosoftOkfMapper mapper = new MicrosoftOkfMapper();

    private static Entity entity(String kind, String nativeId, Message payload) {
        return Entity.newBuilder().setRef(EntityRef.newBuilder().setConnectorId("microsoft")
                .setConnectionId("conn-1").setKind(kind).setNativeId(nativeId)).setObservedAt(READ_AT)
                .setPayload(Any.pack(payload)).build();
    }

    @Test
    void anEntityMapsAsTheSameRecordDidOnTheSyncPath() {
        DriveItem item = DriveItem.newBuilder().setId("item-1").setDriveId("drive-1").setName("Plan.docx")
                .setWebUrl("https://example.invalid/sites/x/Plan.docx").build();

        CatalogEntry entry = mapper.entry(entity("drive_item", "drive-1/item-1", item)).orElseThrow();

        CatalogEntry sync = MicrosoftCatalog.from(MicrosoftEntity.newBuilder().setEntityId("drive-1/item-1")
                .setDriveItem(item).setIngestedAt(READ_AT).build());
        assertThat(entry.path()).isEqualTo(sync.path());
        assertThat(entry.concept()).usingRecursiveComparison().isEqualTo(sync.concept());
        assertThat(entry.targetUri()).isEqualTo("https://example.invalid/sites/x/Plan.docx");
    }

    @Test
    void everyKindTheConnectorDeclaresMaps() {
        assertThat(MicrosoftEntity.getDescriptor().getOneofs().getFirst().getFields())
                .allSatisfy(variant -> assertThat(mapper.entry(entity(variant.getName(), "X",
                        MicrosoftEntity.newBuilder().newBuilderForField(variant).build()))).isPresent());
    }

    @Test
    void aKindTheConnectorDoesNotDeclareMapsToNothingAndAWrongPayloadIsRefused() {
        assertThat(mapper.entry(entity("summary", "X/summary", Timestamp.getDefaultInstance()))).isEmpty();
        assertThatThrownBy(() -> mapper.entry(entity("drive_item", "d/i", Timestamp.getDefaultInstance())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Timestamp");
    }

    @Test
    void theMapperRegistersForTheOkfSink() {
        assertThat(ServiceLoader.load(OkfEntityMapper.class)).extracting(OkfEntityMapper::connectorId)
                .containsExactly("microsoft");
    }
}
