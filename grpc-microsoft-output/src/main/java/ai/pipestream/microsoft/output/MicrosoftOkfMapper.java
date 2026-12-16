package ai.pipestream.microsoft.output;

import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.okf.CatalogEntry;
import ai.pipestream.okf.OkfEntityMapper;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.util.Optional;

/**
 * Maps Microsoft connector entities onto OKF catalog entries for the OKF
 * sink: the payload of an entity is the {@link MicrosoftEntity} variant its
 * kind names, mapped by {@link MicrosoftCatalog}.
 */
public final class MicrosoftOkfMapper implements OkfEntityMapper {

    /** The Microsoft connector's id. */
    public static final String CONNECTOR_ID = "microsoft";

    /**
     * Creates the mapper (ServiceLoader).
     */
    public MicrosoftOkfMapper() {
    }

    @Override
    public String connectorId() {
        return CONNECTOR_ID;
    }

    @Override
    public Optional<CatalogEntry> entry(Entity entity) {
        FieldDescriptor variant = MicrosoftEntity.getDescriptor().findFieldByName(entity.getRef().getKind());
        if (variant == null || variant.getContainingOneof() == null || !entity.hasPayload()) {
            return Optional.empty();
        }
        String type = variant.getMessageType().getFullName();
        if (!entity.getPayload().getTypeUrl().endsWith("/" + type)) {
            throw new IllegalArgumentException(entity.getRef().getKind() + " " + entity.getRef().getNativeId()
                    + " carries a " + entity.getPayload().getTypeUrl() + ", not a " + type);
        }
        MicrosoftEntity.Builder record = MicrosoftEntity.newBuilder().setEntityId(entity.getRef().getNativeId());
        try {
            Message payload = record.newBuilderForField(variant).mergeFrom(entity.getPayload().getValue()).build();
            record.setField(variant, payload);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("the payload of " + entity.getRef().getNativeId()
                    + " is not a readable " + type, e);
        }
        if (entity.hasObservedAt()) {
            record.setIngestedAt(entity.getObservedAt());
        }
        return Optional.of(MicrosoftCatalog.from(record.build()));
    }

    @Override
    public String title() {
        return "Microsoft 365";
    }

    @Override
    public String description() {
        return "OKF v0.2 capture of the Microsoft 365 entities delivered to the OKF sink.";
    }

    @Override
    public String actor() {
        return MicrosoftCatalog.ACTOR;
    }

    @Override
    public String software() {
        return "grpc-microsoft/okf-producer";
    }
}
