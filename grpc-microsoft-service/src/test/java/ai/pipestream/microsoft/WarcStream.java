package ai.pipestream.microsoft;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/** Reads the archive of a bundle one record at a time, so an archive larger than the heap can be checked. */
final class WarcStream {

    /** Takes one archived resource. */
    interface Resource {
        void read(String uri, byte[] bytes);
    }

    private WarcStream() {
    }

    /**
     * Reads every resource record.
     *
     * @param archive the {@code bundle.warc.gz}
     * @param resource takes the target URI and the block of each
     * @return how many there are
     */
    static int resources(Path archive, Resource resource) throws IOException {
        int resources = 0;
        try (InputStream in = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(archive), 1 << 16),
                1 << 16)) {
            for (String version = line(in); version != null; version = line(in)) {
                if (!version.startsWith("WARC/")) {
                    throw new IOException("expected a WARC record, got a line of " + version.length() + " characters");
                }
                String type = "";
                String uri = "";
                int length = 0;
                for (String header = line(in); header != null && !header.isEmpty(); header = line(in)) {
                    int colon = header.indexOf(':');
                    String value = header.substring(colon + 1).strip();
                    switch (header.substring(0, colon)) {
                        case "WARC-Type" -> type = value;
                        case "WARC-Target-URI" -> uri = value;
                        case "Content-Length" -> length = Integer.parseInt(value);
                        default -> { }
                    }
                }
                if (type.equals("resource")) {
                    byte[] block = in.readNBytes(length);
                    if (block.length != length) {
                        throw new EOFException("the archive ends inside a record");
                    }
                    resource.read(uri, block);
                    resources++;
                } else {
                    in.skipNBytes(length);
                }
                in.skipNBytes(4);
            }
        }
        return resources;
    }

    /** The next line without its CRLF; null at the end. */
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int next = in.read(); next >= 0; next = in.read()) {
            if (next == '\n') {
                String text = line.toString(StandardCharsets.UTF_8);
                return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
            }
            line.write(next);
        }
        return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
    }
}
