package ai.pipestream.microsoft;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * The revision ids of this connector's entities. Graph keeps an eTag while
 * values it returns with it change: the size and child count of a folder,
 * the last-modified time of a list, the web URL of an item whose folder was
 * renamed. A revision is therefore the eTag and a digest of what was read
 * under it, {@code etag#digest}.
 */
final class MicrosoftRevisions {

    /** Stands between the eTag and the digest; Graph's eTags do not contain it. */
    private static final char SEPARATOR = '#';
    /** Bytes of the SHA-256 the digest keeps. */
    private static final int DIGEST_BYTES = 8;

    private MicrosoftRevisions() {
    }

    /**
     * The revision of an entity.
     *
     * @param etag the entity's eTag; blank when Graph gave none
     * @param observed what was read of the entity, without what depends on the request that read it
     * @return the revision; empty when there is no eTag, so the core sets it from the fingerprint
     */
    static String of(String etag, Message observed) {
        return etag.isBlank() ? "" : etag + SEPARATOR + digest(observed);
    }

    /**
     * The eTag a revision was made from, for {@code If-Match}.
     *
     * @param revision a revision of this connector, or a bare eTag; may be empty
     * @return the eTag
     */
    static String etag(String revision) {
        int separator = revision.lastIndexOf(SEPARATOR);
        return separator < 0 ? revision : revision.substring(0, separator);
    }

    private static String digest(Message message) {
        byte[] bytes = new byte[message.getSerializedSize()];
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.useDeterministicSerialization();
        try {
            message.writeTo(out);
            out.checkNoSpaceLeft();
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(Arrays.copyOf(hash, DIGEST_BYTES));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java platform", e);
        }
    }
}
