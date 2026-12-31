package ai.pipestream.microsoft;

import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The files of the scale proof in the test site's document library: folder {@value #ROOT} with sections of
 * {@value #FILES_PER_SECTION} files. Each file's name and bytes follow from its number alone: text, CSV, Markdown
 * or bytes that do not compress, from 1 KiB to 6 MiB. Seeding uploads only what the library does not hold yet, or
 * holds with another size, and leaves everything on the site.
 */
final class ScaleFiles {

    /** The folder at the root of the library that holds the seed. */
    static final String ROOT = "pipestream-scale";
    static final int FILES_PER_SECTION = 100;
    private static final int WORKERS = 8;
    private static final String[] EXTENSIONS = {".txt", ".csv", ".md", ".bin"};
    private static final String[] WORDS = ("index pipeline document search vector shard replica segment token "
            + "embedding chunk metadata lineage connector source sink ledger cursor revision batch stream schema "
            + "mapping projection access group member site drive item list column version status queue worker "
            + "backoff retry latency throughput memory storage archive bundle record field query filter score "
            + "rank analyzer synonym phrase language parser extract transform load commit checkpoint snapshot")
            .split(" ");

    private final GraphFiles graph;
    private final String driveId;

    /**
     * A seed of the library.
     *
     * @param graph the client that uploads
     * @param driveId the library
     */
    ScaleFiles(GraphFiles graph, String driveId) {
        this.graph = graph;
        this.driveId = driveId;
    }

    /** What one seeding found and wrote. */
    record Result(int found, int uploaded, long bytes, Duration listing, Duration writing,
            Map<String, Integer> failures) {
    }

    /**
     * Uploads the numbered files up to {@code files} that the library does not hold yet.
     *
     * @param files how many numbered files the seed holds
     * @return what was written
     */
    Result seed(int files) throws IOException, InterruptedException {
        long started = System.nanoTime();
        Map<String, Long> existing = new HashMap<>();
        int sections = (files + FILES_PER_SECTION - 1) / FILES_PER_SECTION;
        Set<String> folders = new HashSet<>();
        try {
            graph.childrenAll(driveId, "/" + ROOT).forEach(item -> folders.add(item.path("name").asString()));
        } catch (GraphClient.GraphApiException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
        for (int section = 0; section < sections; section++) {
            String folder = section(section);
            if (folders.contains(folder)) {
                for (JsonNode item : graph.childrenAll(driveId, "/" + ROOT + "/" + folder)) {
                    existing.put(item.path("name").asString(), item.path("size").asLong());
                }
            }
        }
        Duration listing = Duration.ofNanos(System.nanoTime() - started);
        long writing = System.nanoTime();
        Map<String, Integer> failures = new ConcurrentHashMap<>();
        AtomicLong bytes = new AtomicLong();
        AtomicInteger uploaded = new AtomicInteger();
        try (ExecutorService workers = Executors.newFixedThreadPool(WORKERS)) {
            List<Future<?>> made = new ArrayList<>();
            for (int number = 0; number < files; number++) {
                Scaled file = file(number);
                if (existing.getOrDefault(file.name(), -1L) == file.bytes().length) {
                    continue;
                }
                String folder = section(number / FILES_PER_SECTION);
                Callable<Void> upload = () -> {
                    graph.uploadOrSession(driveId, "/" + ROOT + "/" + folder + "/" + file.name(), file.bytes(),
                            file.mediaType());
                    bytes.addAndGet(file.bytes().length);
                    uploaded.incrementAndGet();
                    return null;
                };
                Future<Void> future = workers.submit(upload);
                made.add(future);
                if (folders.add(folder)) {
                    // The first upload of a folder makes it; the others wait for that.
                    settle(future);
                }
            }
            for (Future<?> future : made) {
                try {
                    future.get();
                } catch (ExecutionException e) {
                    String code = e.getCause() instanceof GraphClient.GraphApiException graphError
                            ? "HTTP " + graphError.status() : e.getCause().getClass().getSimpleName();
                    failures.merge(code, 1, Integer::sum);
                }
            }
        }
        return new Result(existing.size(), uploaded.get(), bytes.get(), listing,
                Duration.ofNanos(System.nanoTime() - writing), new TreeMap<>(failures));
    }

    /**
     * What the library holds in the seed's folder.
     *
     * @param rootId the folder's item id, empty when there is no such folder
     * @param sections the item id of each section by its name
     * @param files how many of the seed's files the sections hold
     * @param bytes the size of those files together
     * @param others the path of everything the seed did not put there
     */
    record Held(String rootId, Map<String, String> sections, int files, long bytes, List<String> others) {

        /** True when the library has no folder of the seed. */
        boolean isEmpty() {
            return rootId.isEmpty();
        }
    }

    /** Lists the seed's folder. */
    Held held() throws IOException, InterruptedException {
        String rootId = "";
        for (JsonNode item : graph.childrenAll(driveId, "/")) {
            if (ROOT.equals(item.path("name").asString()) && item.has("folder")) {
                rootId = item.path("id").asString();
            }
        }
        Map<String, String> sections = new TreeMap<>();
        List<String> others = new ArrayList<>();
        int files = 0;
        long bytes = 0;
        if (!rootId.isEmpty()) {
            for (JsonNode item : graph.childrenAll(driveId, "/" + ROOT)) {
                String name = item.path("name").asString();
                if (item.has("folder") && isSection(name)) {
                    sections.put(name, item.path("id").asString());
                } else {
                    others.add(ROOT + "/" + name);
                }
            }
        }
        for (String section : sections.keySet()) {
            for (JsonNode item : graph.childrenAll(driveId, "/" + ROOT + "/" + section)) {
                String name = item.path("name").asString();
                int number = number(name);
                if (number >= 0 && item.has("file") && name.equals(name(number))
                        && section.equals(section(number / FILES_PER_SECTION))) {
                    files++;
                    bytes += item.path("size").asLong();
                } else {
                    others.add(ROOT + "/" + section + "/" + name);
                }
            }
        }
        return new Held(rootId, sections, files, bytes, others);
    }

    /**
     * Deletes the seed for good, section by section and then its folder. Refuses, before it deletes anything, when
     * the folder holds something else.
     *
     * @param held what {@link #held()} answered
     */
    void delete(Held held) throws IOException, InterruptedException {
        if (!held.others().isEmpty()) {
            throw new IllegalStateException("the folder " + ROOT + " holds what the seed did not write: "
                    + held.others());
        }
        for (String section : held.sections().values()) {
            deleteForGood(section);
        }
        if (!held.isEmpty()) {
            deleteForGood(held.rootId());
        }
    }

    private void deleteForGood(String itemId) throws IOException, InterruptedException {
        graph.client().execute(new GraphClient.Call("POST", GraphPaths.item(driveId, itemId) + "/permanentDelete",
                Map.of(), GraphClient.object()));
    }

    private static boolean isSection(String name) {
        String start = "section-";
        return name.startsWith(start) && name.length() >= start.length() + 3
                && name.chars().skip(start.length()).allMatch(digit -> digit >= '0' && digit <= '9');
    }

    private static void settle(Future<?> future) throws InterruptedException {
        try {
            future.get();
        } catch (ExecutionException e) {
            // Counted with the others.
        }
    }

    static String section(int section) {
        return String.format("section-%03d", section);
    }

    /** A numbered file. */
    record Scaled(String name, String mediaType, byte[] bytes) {
    }

    /**
     * The name and bytes of a numbered file.
     *
     * @param number its number
     * @return the file
     */
    static Scaled file(int number) {
        SplittableRandom random = new SplittableRandom(number);
        int roll = random.nextInt(100);
        int size = roll < 75 ? random.nextInt(1024, 32 * 1024)
                : roll < 97 ? random.nextInt(32 * 1024, 512 * 1024) : random.nextInt(1024 * 1024, 6 * 1024 * 1024);
        String name = name(number);
        return switch (number % 4) {
            case 0 -> new Scaled(name, "text/plain", text(random, size, ' '));
            case 1 -> new Scaled(name, "text/csv", text(random, size, ','));
            case 2 -> new Scaled(name, "text/markdown", text(random, size, ' '));
            default -> {
                byte[] bytes = new byte[size];
                for (int i = 0; i < size; i++) {
                    bytes[i] = (byte) random.nextInt(256);
                }
                yield new Scaled(name, "application/octet-stream", bytes);
            }
        };
    }

    private static String name(int number) {
        return String.format("%s-%05d", ROOT, number) + EXTENSIONS[number % EXTENSIONS.length];
    }

    /**
     * The number of a seeded file by its name.
     *
     * @param name a file name
     * @return its number, or -1 for a name the seed does not give
     */
    static int number(String name) {
        String start = ROOT + "-";
        if (!name.startsWith(start) || name.length() < start.length() + 5) {
            return -1;
        }
        String digits = name.substring(start.length(), start.length() + 5);
        return digits.chars().allMatch(Character::isDigit) ? Integer.parseInt(digits) : -1;
    }

    private static byte[] text(SplittableRandom random, int size, char separator) {
        StringBuilder text = new StringBuilder(size + 16);
        int column = 0;
        while (text.length() < size) {
            text.append(WORDS[random.nextInt(WORDS.length)]);
            text.append(++column % 12 == 0 ? '\n' : separator);
        }
        return text.substring(0, size).getBytes(StandardCharsets.UTF_8);
    }
}
