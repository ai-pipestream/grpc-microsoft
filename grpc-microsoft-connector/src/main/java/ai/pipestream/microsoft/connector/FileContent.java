package ai.pipestream.microsoft.connector;

import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.server.TextScan;
import com.google.protobuf.ByteString;
import microsoft.graph.connectors.contracts.grpc.Content;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import opennlp.tools.util.StringUtil;

/**
 * Turns a drive item's bytes into GCA {@link Content}, or says why
 * it could not.
 *
 * <p>GCA content is text or HTML, so only text media types are sent. The
 * bytes are decoded strictly with the charset the file names: a byte order
 * mark first, then the media type's {@code charset} parameter, then the
 * declaration inside an HTML or XML document, and UTF-8 when nothing names
 * one. Bytes that are not valid in that charset are left out instead of
 * being sent with replacement characters.
 */
final class FileContent {

    /** Media types outside {@code text/} whose bytes are text. */
    private static final Set<String> TEXT_APPLICATION_TYPES = Set.of(
            "application/json",
            "application/xml",
            "application/javascript",
            "application/x-javascript",
            "application/yaml",
            "application/x-yaml",
            "application/ndjson",
            "application/x-ndjson");

    /** {@code text/} types that are markup of a binary-era format, not readable text. */
    private static final Set<String> NOT_PLAIN_TEXT_TYPES = Set.of("text/rtf", "text/richtext");

    private static final Set<String> HTML_TYPES = Set.of("text/html", "application/xhtml+xml");

    /** How far into a document its own charset declaration is looked for. */
    private static final int DECLARATION_SCAN_BYTES = 1024;

    private FileContent() {
    }

    /**
     * The outcome for one drive item: content, an omission, or neither when
     * there was nothing to send.
     *
     * @param content the content to set on the GCA item
     * @param omitted why the file's content is not on the item
     */
    record Outcome(Optional<Content> content, Optional<OmittedContent> omitted) {

        private static final Outcome NOTHING = new Outcome(Optional.empty(), Optional.empty());

        private static Outcome omitted(OmittedContent.Reason reason, String detail) {
            return new Outcome(Optional.empty(), Optional.of(new OmittedContent(reason, detail)));
        }
    }

    /**
     * Whether a crawl that asked for content reads {@code item}'s bytes: a
     * non-empty text file within {@link CrawlItemMapper#CONTENT_CAP_BYTES}
     * that Graph did not flag as malware.
     *
     * @param item the drive item
     * @return whether its bytes are read
     */
    static boolean wanted(DriveItem item) {
        return isFile(item) && !item.hasMalware() && item.getSize() > 0
                && item.getSize() <= CrawlItemMapper.CONTENT_CAP_BYTES
                && MediaType.parse(item.getFile().getMimeType()).isText();
    }

    /**
     * Maps {@code item}'s bytes to GCA content.
     *
     * @param item the drive item
     * @param read the file's bytes, when they were read
     * @param contentRequested whether the crawl asked for file bytes; when
     *        it did not, a file without bytes is not an omission
     * @return the content, the reason there is none, or neither for a
     *         folder, a package, an empty file and a crawl that did not ask
     *         for content
     */
    static Outcome of(DriveItem item, Optional<ByteString> read, boolean contentRequested) {
        boolean hasBytes = read.isPresent() && !read.get().isEmpty();
        if (!isFile(item) || (!hasBytes && (!contentRequested || item.getSize() == 0))) {
            return Outcome.NOTHING;
        }
        if (item.hasMalware()) {
            return Outcome.omitted(OmittedContent.Reason.MALWARE,
                    "Graph flagged the file as malware; it was not downloaded");
        }
        MediaType mediaType = MediaType.parse(item.getFile().getMimeType());
        if (!mediaType.isText()) {
            return Outcome.omitted(OmittedContent.Reason.NOT_TEXT, mediaType.type().isEmpty()
                    ? "the file has no media type"
                    : "media type " + mediaType.type() + " is not text");
        }
        long rawSize = hasBytes ? read.get().size() : item.getSize();
        if (rawSize > CrawlItemMapper.CONTENT_CAP_BYTES) {
            return tooLarge("the file is " + rawSize + " bytes");
        }
        if (!hasBytes) {
            return Outcome.omitted(OmittedContent.Reason.NOT_READ,
                    "the connector platform returned none of the file's " + item.getSize() + " bytes");
        }
        byte[] bytes = read.get().toByteArray();
        Bom bom = Bom.of(bytes);
        Charset charset;
        try {
            charset = bom != null ? bom.charset() : charset(mediaType, bytes);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            return Outcome.omitted(OmittedContent.Reason.NOT_DECODABLE,
                    "charset " + e.getMessage() + " is not supported");
        }
        int offset = bom == null ? 0 : bom.length();
        String text;
        try {
            text = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                    .toString();
        } catch (CharacterCodingException e) {
            return Outcome.omitted(OmittedContent.Reason.NOT_DECODABLE,
                    "the bytes are not valid " + charset.name());
        }
        // The limit is on what goes on the wire, and GCA strings travel as UTF-8.
        int utf8Size = charset.equals(StandardCharsets.UTF_8)
                ? bytes.length - offset
                : text.getBytes(StandardCharsets.UTF_8).length;
        if (utf8Size > CrawlItemMapper.CONTENT_CAP_BYTES) {
            return tooLarge("the text is " + utf8Size + " bytes as UTF-8");
        }
        return new Outcome(Optional.of(Content.newBuilder()
                .setContentType(mediaType.isHtml() ? Content.ContentType.Html
                        : Content.ContentType.Text)
                .setContentValue(text)
                .build()), Optional.empty());
    }

    /** A file with a binary of its own: not a folder and not a package. */
    private static boolean isFile(DriveItem item) {
        return item.hasFile() && !item.hasFolder() && !item.hasPackage();
    }

    private static Outcome tooLarge(String found) {
        return Outcome.omitted(OmittedContent.Reason.TOO_LARGE,
                found + ", over the " + CrawlItemMapper.CONTENT_CAP_BYTES + " byte limit");
    }

    /** The charset of a document without a byte order mark. */
    private static Charset charset(MediaType mediaType, byte[] bytes) {
        if (mediaType.charset().isPresent()) {
            return Charset.forName(mediaType.charset().get());
        }
        if (mediaType.isHtml() || mediaType.isXml()) {
            String head = new String(bytes, 0, Math.min(bytes.length, DECLARATION_SCAN_BYTES),
                    StandardCharsets.ISO_8859_1);
            String name = mediaType.isHtml() ? htmlCharset(head) : xmlEncoding(head);
            if (name != null) {
                Charset declared = Charset.forName(name);
                // A declaration that could be read as single bytes is not in a
                // multi-byte-unit charset, whatever it says.
                String upper = declared.name().toUpperCase(Locale.ROOT);
                return upper.startsWith("UTF-16") || upper.startsWith("UTF-32")
                        ? StandardCharsets.UTF_8 : declared;
            }
        }
        return StandardCharsets.UTF_8;
    }

    /**
     * The charset named by the first {@code <meta ... charset=NAME>} tag of
     * {@code head}, or {@code null} when no tag names one.
     */
    private static String htmlCharset(String head) {
        int tag = TextScan.indexOfIgnoreCase(head, "<meta", 0);
        while (tag >= 0) {
            int tagEnd = head.indexOf('>', tag);
            int limit = tagEnd < 0 ? head.length() : tagEnd;
            int key = TextScan.indexOfIgnoreCase(head, "charset", tag + "<meta".length());
            while (key >= 0 && key < limit) {
                String name = declaredName(head, key + "charset".length(), false);
                if (name != null) {
                    return name;
                }
                key = TextScan.indexOfIgnoreCase(head, "charset", key + 1);
            }
            tag = TextScan.indexOfIgnoreCase(head, "<meta", tag + 1);
        }
        return null;
    }

    /**
     * The encoding named by an XML declaration that opens {@code head}, or
     * {@code null} when there is none.
     */
    private static String xmlEncoding(String head) {
        int start = 0;
        while (start < head.length() && StringUtil.isAsciiWhitespace(head.charAt(start))) {
            start++;
        }
        if (!head.startsWith("<?xml", start)) {
            return null;
        }
        int tagEnd = head.indexOf('>', start);
        int limit = tagEnd < 0 ? head.length() : tagEnd;
        int key = head.indexOf("encoding", start + "<?xml".length());
        while (key >= 0 && key < limit) {
            String name = declaredName(head, key + "encoding".length(), true);
            if (name != null) {
                return name;
            }
            key = head.indexOf("encoding", key + 1);
        }
        return null;
    }

    /**
     * Reads {@code = ["']NAME} (and, when {@code quoted}, the matching
     * closing quote) from {@code at}; {@code null} when the text is not that.
     */
    private static String declaredName(String text, int at, boolean quoted) {
        int i = skipWhitespace(text, at);
        if (i >= text.length() || text.charAt(i) != '=') {
            return null;
        }
        i = skipWhitespace(text, i + 1);
        boolean quote = i < text.length() && (text.charAt(i) == '"' || text.charAt(i) == '\'');
        if (quote) {
            i++;
            if (!quoted) {
                i = skipWhitespace(text, i);
            }
        } else if (quoted) {
            return null;
        }
        int start = i;
        i += TextScan.runLength(text, i, c -> isNameChar((char) c));
        if (i == start || (quoted && (i >= text.length()
                || (text.charAt(i) != '"' && text.charAt(i) != '\'')))) {
            return null;
        }
        return text.substring(start, i);
    }

    private static int skipWhitespace(String text, int from) {
        int i = from;
        while (i < text.length() && StringUtil.isAsciiWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isNameChar(char c) {
        return StringUtil.isAsciiLetter(c) || StringUtil.isAsciiDigit(c)
                || c == '.' || c == '_' || c == ':' || c == '-';
    }

    /** A media type without its parameters, and its {@code charset} parameter. */
    private record MediaType(String type, Optional<String> charset) {

        static MediaType parse(String raw) {
            String[] parts = StringUtil.split(raw, ';');
            String type = parts[0].trim().toLowerCase(Locale.ROOT);
            Optional<String> charset = Optional.empty();
            for (int i = 1; i < parts.length; i++) {
                String parameter = parts[i].trim();
                int equals = parameter.indexOf('=');
                if (equals > 0 && parameter.substring(0, equals).trim()
                        .equalsIgnoreCase("charset")) {
                    String value = parameter.substring(equals + 1).trim();
                    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                        value = value.substring(1, value.length() - 1);
                    }
                    if (!value.isEmpty()) {
                        charset = Optional.of(value);
                    }
                }
            }
            return new MediaType(type, charset);
        }

        boolean isHtml() {
            return HTML_TYPES.contains(type);
        }

        boolean isXml() {
            return type.equals("text/xml") || type.equals("application/xml")
                    || type.endsWith("+xml");
        }

        boolean isText() {
            if (NOT_PLAIN_TEXT_TYPES.contains(type)) {
                return false;
            }
            return type.startsWith("text/") || TEXT_APPLICATION_TYPES.contains(type)
                    || type.endsWith("+json") || type.endsWith("+xml");
        }
    }

    /** A byte order mark: the charset it names and how many bytes it takes. */
    private record Bom(Charset charset, int length) {

        static Bom of(byte[] b) {
            if (starts(b, 0xEF, 0xBB, 0xBF)) {
                return new Bom(StandardCharsets.UTF_8, 3);
            }
            // The UTF-32 marks begin with the UTF-16 ones, so they go first.
            if (starts(b, 0x00, 0x00, 0xFE, 0xFF)) {
                return new Bom(Charset.forName("UTF-32BE"), 4);
            }
            if (starts(b, 0xFF, 0xFE, 0x00, 0x00)) {
                return new Bom(Charset.forName("UTF-32LE"), 4);
            }
            if (starts(b, 0xFE, 0xFF)) {
                return new Bom(StandardCharsets.UTF_16BE, 2);
            }
            if (starts(b, 0xFF, 0xFE)) {
                return new Bom(StandardCharsets.UTF_16LE, 2);
            }
            return null;
        }

        private static boolean starts(byte[] bytes, int... mark) {
            if (bytes.length < mark.length) {
                return false;
            }
            for (int i = 0; i < mark.length; i++) {
                if ((bytes[i] & 0xFF) != mark[i]) {
                    return false;
                }
            }
            return true;
        }
    }
}
