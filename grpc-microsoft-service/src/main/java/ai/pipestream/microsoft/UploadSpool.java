package ai.pipestream.microsoft;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The files that hold the content of uploads of undeclared size until their
 * end frame.
 */
class UploadSpool {

    private final Path directory;

    /** Spool files in the system temporary directory. */
    UploadSpool() {
        this.directory = null;
    }

    /**
     * Spool files in a directory.
     *
     * @param directory the existing directory the files are created in
     */
    UploadSpool(Path directory) {
        this.directory = java.util.Objects.requireNonNull(directory, "directory");
    }

    /**
     * Creates an empty spool file.
     *
     * @return the new file
     * @throws IOException if the file cannot be created
     */
    Path create() throws IOException {
        return directory == null ? Files.createTempFile("upload-", ".part")
                : Files.createTempFile(directory, "upload-", ".part");
    }

    /**
     * Opens a spool file for writing.
     *
     * @param file a file from {@link #create()}
     * @return the stream; the caller closes it
     * @throws IOException if the file cannot be opened
     */
    OutputStream open(Path file) throws IOException {
        return Files.newOutputStream(file);
    }

    /**
     * The bytes the volume of a spool file can still take.
     *
     * @param file a file from {@link #create()}
     * @return the usable bytes of the file's store
     * @throws IOException if the store cannot be read
     */
    long usableBytes(Path file) throws IOException {
        return Files.getFileStore(file).getUsableSpace();
    }
}
