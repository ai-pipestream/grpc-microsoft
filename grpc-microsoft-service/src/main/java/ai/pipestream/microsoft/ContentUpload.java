package ai.pipestream.microsoft;

import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.Status;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Sends the bytes of one {@code ConnectorService.Write} to a drive item: one
 * request up to Graph's simple upload limit, an upload session above it.
 * Content of unknown length above that limit is kept in a spool file first,
 * since an upload session needs the total length.
 */
final class ContentUpload {

    private static final System.Logger LOG = System.getLogger(ContentUpload.class.getName());

    /**
     * What Graph stored.
     *
     * @param item the drive item JSON Graph answered with
     * @param bytes how many bytes were sent
     */
    record Stored(JsonNode item, long bytes) {
    }

    private final GraphFiles files;
    private final UploadSpool spool;
    private final long maxSpoolBytes;

    /**
     * Creates the uploader of one connection.
     *
     * @param files the connection's Graph file client
     * @param spool where content of unknown length is kept
     * @param maxSpoolBytes the most bytes kept in a spool file; 0 = no limit
     */
    ContentUpload(GraphFiles files, UploadSpool spool, long maxSpoolBytes) {
        this.files = files;
        this.spool = spool;
        this.maxSpoolBytes = maxSpoolBytes;
    }

    /**
     * Sends the content to a drive item.
     *
     * @param itemRoute the item's address: by parent and name for a new file, by id for an existing one
     * @param name the file name; blank to keep the name of an existing item
     * @param conflict Graph {@code conflictBehavior}; blank for Graph's default
     * @param ifMatch eTag the existing item must have; blank for unconditional
     * @param mediaType media type of the content; blank for {@code application/octet-stream}
     * @param declared the content's declared length; 0 when not known
     * @param content the bytes
     * @return what Graph stored
     * @throws IOException when the content cannot be read or Graph refuses it
     * @throws InterruptedException when the calling thread is interrupted
     */
    Stored send(String itemRoute, String name, String conflict, String ifMatch, String mediaType, long declared,
            InputStream content) throws IOException, InterruptedException {
        byte[] head = content.readNBytes(GraphFiles.SIMPLE_UPLOAD_LIMIT + 1);
        if (head.length <= GraphFiles.SIMPLE_UPLOAD_LIMIT) {
            return new Stored(files.putContent(itemRoute, head, head.length, mediaType, conflict, ifMatch),
                    head.length);
        }
        InputStream all = new SequenceInputStream(new ByteArrayInputStream(head), content);
        if (declared > 0) {
            return session(itemRoute, name, conflict, ifMatch, all, declared);
        }
        Path file = spool(all);
        try (InputStream spooled = Files.newInputStream(file)) {
            return session(itemRoute, name, conflict, ifMatch, spooled, Files.size(file));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** Writes content of unknown length to a spool file, within the spool limit. */
    private Path spool(InputStream content) throws IOException {
        Path file = spool.create();
        try (OutputStream out = spool.open(file)) {
            byte[] buffer = new byte[64 * 1024];
            long kept = 0;
            for (int read = content.read(buffer); read >= 0; read = content.read(buffer)) {
                kept += read;
                if (maxSpoolBytes > 0 && kept > maxSpoolBytes) {
                    throw Status.RESOURCE_EXHAUSTED.withDescription("the content declares no size_bytes and is "
                            + "longer than the " + maxSpoolBytes + " bytes " + MicrosoftServer.ENV_UPLOAD_MAX_SPOOL_BYTES
                            + " lets the server keep; declare content.size_bytes").asRuntimeException();
                }
                out.write(buffer, 0, read);
            }
            return file;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    /** Sends content of a known length through an upload session, cancelled when it does not end. */
    private Stored session(String itemRoute, String name, String conflict, String ifMatch, InputStream content,
            long total) throws IOException, InterruptedException {
        String uploadUrl = files.createUploadSession(itemRoute, name, conflict, ifMatch);
        boolean stored = false;
        try {
            byte[] fragment = new byte[(int) Math.min(UploadHandler.fragmentBytes(0), total)];
            long offset = 0;
            JsonNode answer = null;
            while (offset < total) {
                int length = content.readNBytes(fragment, 0, (int) Math.min(fragment.length, total - offset));
                if (length == 0) {
                    throw new IOException("the content ended after " + offset + " of " + total + " bytes");
                }
                answer = files.putFragment(uploadUrl, fragment, length, offset, total);
                offset += length;
                long expected = offset < total ? GraphFiles.nextExpectedOffset(answer, offset) : offset;
                if (expected != offset) {
                    throw new IOException("the upload session expects offset " + expected + " after " + offset
                            + " bytes were sent");
                }
            }
            if (content.read() >= 0) {
                throw new IOException("the content is longer than " + total + " bytes");
            }
            stored = true;
            return new Stored(answer, total);
        } finally {
            if (!stored) {
                cancel(uploadUrl);
            }
        }
    }

    private void cancel(String uploadUrl) throws InterruptedException {
        try {
            files.cancelUploadSession(uploadUrl);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "an upload failed and its upload session was not cancelled: {0}",
                    e.toString());
        }
    }
}
