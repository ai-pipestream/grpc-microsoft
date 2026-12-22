package ai.pipestream.microsoft.output;

import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.okf.CatalogEntry;
import ai.pipestream.okf.MeasuredContent;
import ai.pipestream.okf.OkfEntries;
import ai.pipestream.okf.OkfPluginWriter;
import ai.pipestream.okf.OkfRules;
import ai.pipestream.okf.v1.OkfContent;
import ai.pipestream.okf.v1.OkfEntry;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** The Microsoft OKF rule file, compiled once, and entries mapped through it. */
final class MicrosoftOkfTestRules {

    /** When the entries are kept. */
    static final Timestamp NOW = Timestamp.newBuilder().setSeconds(1_766_000_000).build();

    private static OkfRules rules;

    private MicrosoftOkfTestRules() {
    }

    /** The rules of {@code src/main/okf/microsoft.okf.txtpb}. */
    static synchronized OkfRules rules() {
        if (rules == null) {
            try {
                Path plugins = Files.createTempDirectory("microsoft-okf");
                rules = OkfPluginWriter.write(Path.of("src/main/okf/microsoft.okf.txtpb"),
                        MicrosoftEntity.getDescriptor().getFile(), plugins);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return rules;
    }

    /** The entry the rules map {@code record} to, as a kind of its set variant, without content. */
    static CatalogEntry entry(MicrosoftEntity record) {
        return entry(record, ByteString.EMPTY);
    }

    /** The entry the rules map {@code record} with its content bytes to, as a kind of its set variant. */
    static CatalogEntry entry(MicrosoftEntity record, ByteString content) {
        FieldDescriptor variant = record.getOneofFieldDescriptor(
                MicrosoftEntity.getDescriptor().getOneofs().getFirst());
        Entity entity = Entity.newBuilder().setRef(EntityRef.newBuilder().setConnectorId("microsoft")
                        .setConnectionId("conn-1").setKind(variant.getName()).setNativeId(record.getEntityId()))
                .setObservedAt(record.getIngestedAt())
                .setPayload(Any.pack((Message) record.getField(variant))).build();
        byte[] bytes = content.toByteArray();
        OkfEntry mapped = rules().entry(entity, content(bytes), NOW).orElseThrow();
        return mapped.hasResourceContent() ? OkfEntries.catalogEntry(mapped, MeasuredContent.of(bytes))
                : OkfEntries.catalogEntry(mapped);
    }

    /** What the rules see of content bytes. */
    static OkfContent content(byte[] bytes) {
        try {
            return bytes.length == 0 ? OkfContent.getDefaultInstance() : OkfContent.newBuilder()
                    .setSizeBytes(bytes.length).setSha256(HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(bytes))).build();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
