package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.sinks.v1.FilesystemSinkSettings;
import ai.pipestream.integration.sinks.v1.OkfSinkSettings;
import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.PutSinkBindingRequest;
import ai.pipestream.integration.v1.RegisterSinkRequest;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.SinkBinding;
import ai.pipestream.integration.v1.SinkDelivery;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.microsoft.v1.ExtractOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.Any;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The scale proof: seeds the test site's document library with thousands of files ({@link ScaleFiles}, left on the
 * site), then runs a full pass, a pass from the cursors and a pass after a few files change through the core's
 * compose stack, and reports how long each took, how fast rows reached the OKF sink, what the containers used and
 * how large their stores grew. Runs in {@code liveStackScaleTest}, which {@code scripts/live-stack.sh --scale}
 * starts; skips without {@code STACK_DIR} or {@code MICROSOFT_SITE_ID}.
 */
class MicrosoftLiveScaleIT {

    private static final String CONNECTION = "live-scale";
    private static final String BINDING = "live-scale-okf";
    /** How many numbered files the seed holds ({@code SCALE_FILES}). */
    private static final int FILES = setting("SCALE_FILES", 2000);
    /** How long one pass and its delivery may take ({@code SCALE_PATIENCE_MINUTES}). */
    private static final Duration PATIENCE = Duration.ofMinutes(setting("SCALE_PATIENCE_MINUTES", 180));
    private static final Duration POLL = Duration.ofSeconds(15);
    /** How long the sink may take to write the bundle once it has every row. */
    private static final Duration BUNDLE_PATIENCE = Duration.ofMinutes(30);
    private static final Duration SAMPLE = Duration.ofSeconds(5);
    /** Longer than the bundle's quiet time and the sink's check for due bundles together. */
    private static final Duration SETTLED = Duration.ofSeconds(30);
    private static final int EDITS = 10;
    /** How many files are downloaded from Graph directly, to tell its time from the stack's. */
    private static final int DOWNLOADS = 20;
    /** How often the seed tries what Graph refused. */
    private static final int SEED_ROUNDS = 3;

    private LiveStack stack;
    private CoreClient core;
    private boolean security;

    @Test
    void thousandsOfFilesReachTheSinkAndAPassFromTheCursorsDeliversNothing() throws Exception {
        stack = LiveStack.connect(CONNECTION);
        try (LiveStack open = stack; GraphClient graph = LiveLeftovers.client(); Sampler sampler = new Sampler()) {
            core = open.core();
            security = open.security();
            GraphFiles files = new GraphFiles(graph);
            String driveId = graph.get("/sites/" + GraphPaths.site(MicrosoftConnectorConfig.fromEnvironment()
                    .siteId()) + "/drive?$select=id").path("id").asText();
            report("Scale proof with " + FILES + " numbered files" + (security ? ", with security" : ""));
            seed(files, driveId);
            bind();
            sampler.start();
            try {
                String drivePath = "/drives/" + driveId;
                JsonNode drive = graph.get(drivePath);
                long started = firstPass();
                compare(started);
                sizes();
                downloads(files, driveId);
                List<String> changed = passFromTheCursors();
                Set<String> moved = differing(drive, graph.get(drivePath));
                report("Fields of the drive that Graph answers differently since before the first pass: " + moved);
                editPass(files, driveId);
                // Graph recounts a drive's quota for a while after an upload, and the drive's row carries it.
                assertThat(changed).as("rows changed by a pass from the cursors; the drive moved in " + moved)
                        .isSubsetOf(moved.isEmpty() ? List.of() : List.of("drive"));
            } finally {
                sampler.report();
                warnings();
            }
        }
    }

    private void seed(GraphFiles files, String driveId) throws IOException, InterruptedException {
        ScaleFiles.Result result = null;
        for (int round = 0; round < SEED_ROUNDS && (result == null || !result.failures().isEmpty()); round++) {
            result = new ScaleFiles(files, driveId).seed(FILES);
            report("Listing the seed's folders took " + seconds(result.listing()) + " and found " + result.found()
                    + " files");
            report("Seeding uploaded " + result.uploaded() + " files, " + mib(result.bytes()) + " MiB, in "
                    + seconds(result.writing()) + "; failures " + result.failures());
        }
        assertThat(result.failures()).as("uploads Graph refused in the last round of seeding").isEmpty();
    }

    private void bind() {
        stack.catalog().registerSink(RegisterSinkRequest.newBuilder().setEndpoint("sinks:9099").build());
        stack.catalog().putSinkBinding(PutSinkBindingRequest.newBuilder().setBinding(SinkBinding.newBuilder()
                .setBindingId(BINDING).setSinkId("okf").setConnectionId(CONNECTION)
                .setSettings(Any.pack(OkfSinkSettings.newBuilder()
                        .setFilesystem(FilesystemSinkSettings.newBuilder().setDirectory("/bundles"))
                        .setQuiet(com.google.protobuf.Duration.newBuilder().setSeconds(1)).build()))).build());
    }

    /**
     * Sweeps the site in full, looks at the rows while it runs, and waits until the sink has acknowledged every
     * row.
     *
     * @return when the pass started, in {@link System#nanoTime()}
     */
    private long firstPass() throws Exception {
        long started = System.nanoTime();
        long deadline = started + PATIENCE.toNanos();
        AtomicLong ended = new AtomicLong();
        List<String> progress = new ArrayList<>();
        try (ExecutorService runner = Executors.newSingleThreadExecutor()) {
            Future<CoreClient.Finished> pass = runner.submit(() -> {
                CoreClient.Finished finished = pass(false);
                ended.set(System.nanoTime());
                return finished;
            });
            while (true) {
                boolean done = pass.isDone();
                long listed = System.nanoTime();
                Map<String, Asset> rows = core.assets();
                Duration listing = Duration.ofNanos(System.nanoTime() - listed);
                long delivered = rows.values().stream().filter(MicrosoftLiveScaleIT::isDelivered).count();
                progress.add(since(started) + " " + delivered + "/" + rows.size() + " in " + listing.toMillis()
                        + " ms");
                if (done) {
                    CoreClient.Finished finished = pass.get();
                    if (delivered == rows.size()) {
                        Duration took = Duration.ofNanos(ended.get() - started);
                        Duration all = Duration.ofNanos(System.nanoTime() - started);
                        report("First pass took " + seconds(took) + ": " + rate(finished.run().getEntityCountsMap()
                                .values().stream().mapToLong(Long::longValue).sum(), took) + " entities a second");
                        report("Every one of " + rows.size() + " rows delivered within " + seconds(all)
                                + " of the start of the pass");
                        break;
                    }
                }
                if (System.nanoTime() > deadline) {
                    rows.values().stream().filter(row -> delivery(row).getFailedRowVersion() != 0)
                            .map(row -> "Refused: " + row.getRef().getKind() + ": "
                                    + delivery(row).getErrorMessage())
                            .distinct().limit(20).forEach(MicrosoftLiveScaleIT::report);
                    throw new AssertionError(delivered + " of " + rows.size() + " rows delivered after " + PATIENCE);
                }
                TimeUnit.MILLISECONDS.sleep(POLL.toMillis());
            }
        } finally {
            report("Rows delivered/recorded and the time the ledger took to list them: " + thin(progress));
        }
        return started;
    }

    private void sizes() throws IOException {
        Compose compose = new Compose();
        report("Core store: " + compose.du("core"));
        report("Sink store: " + compose.du("sinks"));
        Path bundle = stack.bundle(CONNECTION);
        long count;
        long bytes = 0;
        try (Stream<Path> tree = Files.walk(bundle)) {
            List<Path> all = tree.filter(Files::isRegularFile).toList();
            count = all.size();
            for (Path file : all) {
                bytes += Files.size(file);
            }
        }
        Path warc = bundle.resolve("bundle.warc.gz");
        report("Bundle: " + count + " files, " + mib(bytes) + " MiB; its archive "
                + (Files.exists(warc) ? mib(Files.size(warc)) + " MiB" : "missing"));
    }

    /** Every seeded file is in the archive of the bundle with its bytes. */
    private void compare(long started) throws IOException, InterruptedException {
        Map<String, Integer> seeded = new HashMap<>();
        core.assets().values().stream().filter(row -> row.getRef().getKind().equals("drive_item"))
                .filter(row -> ScaleFiles.number(row.getTitle()) >= 0 && ScaleFiles.number(row.getTitle()) < FILES)
                .forEach(row -> seeded.put(row.getSourceUri(), ScaleFiles.number(row.getTitle())));
        assertThat(seeded).as("seeded files in the ledger").hasSize(FILES);
        Path archive = stack.bundle(CONNECTION).resolve("bundle.warc.gz");
        long deadline = System.nanoTime() + BUNDLE_PATIENCE.toNanos();
        while (true) {
            Set<Integer> right = new HashSet<>();
            long read = System.nanoTime();
            int resources = Files.exists(archive) ? WarcStream.resources(archive, (uri, bytes) -> {
                Integer number = seeded.get(uri);
                if (number != null && Arrays.equals(ScaleFiles.file(number).bytes(), bytes)) {
                    right.add(number);
                }
            }) : 0;
            boolean whole = right.size() == FILES;
            if (whole || System.nanoTime() > deadline) {
                report((whole ? "The bundle was whole within " : "The bundle was NOT whole after ") + since(started)
                        + " of the start of the pass: its archive (" + resources + " resources, read in "
                        + since(read) + ") holds " + right.size() + " of " + FILES + " seeded files byte for byte");
                assertThat(right).as("seeded files in the archive with their bytes").hasSize(FILES);
                return;
            }
            TimeUnit.MILLISECONDS.sleep(POLL.toMillis());
        }
    }

    /**
     * Reports how many lines of each container's log are warnings, what the first ones say, and how often
     * Microsoft made the connector wait.
     */
    private static void warnings() throws IOException, InterruptedException {
        for (String service : List.of("core", "sinks", "connector")) {
            List<String> log = new Compose().run("logs", "--no-color", "--no-log-prefix", service).lines().toList();
            List<String> pauses = log.stream().filter(line -> line.contains("every request waits")).toList();
            if (service.equals("connector")) {
                report("Pauses Microsoft asked for: " + pauses.size() + " " + pauses.stream()
                        .map(line -> line.substring(line.indexOf("answered"))).distinct().limit(8).toList());
            }
            List<String> lines = log.stream()
                    .filter(line -> line.contains("WARN") || line.contains("SEVERE") || line.contains("Exception"))
                    .toList();
            report("Warnings of " + service + ": " + lines.size());
            lines.stream().filter(line -> !line.contains("@")).distinct().limit(8)
                    .forEach(line -> report("  " + line.substring(0, Math.min(300, line.length()))));
        }
    }

    /** Times Graph alone: a few seeded files downloaded one after another, without connector, core or sink. */
    private static void downloads(GraphFiles files, String driveId) throws IOException, InterruptedException {
        List<String> ids = files.childrenAll(driveId, "/" + ScaleFiles.ROOT + "/" + ScaleFiles.section(0)).stream()
                .limit(DOWNLOADS).map(item -> item.path("id").asText()).toList();
        long started = System.nanoTime();
        for (String id : ids) {
            files.download(driveId, id);
        }
        report("Graph alone served " + ids.size() + " files, one after another, in " + since(started));
    }

    /** The names of the top-level fields whose values differ between two answers. */
    private static Set<String> differing(JsonNode before, JsonNode after) {
        Set<String> names = new TreeSet<>();
        before.fieldNames().forEachRemaining(names::add);
        after.fieldNames().forEachRemaining(names::add);
        names.removeIf(name -> before.path(name).equals(after.path(name)));
        return names;
    }

    /**
     * Reads the site from the stored cursors: only a row whose source Graph answers differently may change.
     *
     * @return the kinds of the rows that did change
     */
    private List<String> passFromTheCursors() throws InterruptedException {
        Map<String, Long> before = versions(core.assets());
        long started = System.nanoTime();
        pass(true);
        report("A pass from the cursors took " + seconds(Duration.ofNanos(System.nanoTime() - started)));
        TimeUnit.MILLISECONDS.sleep(SETTLED.toMillis());
        Map<String, Asset> after = core.assets();
        List<String> changed = after.entrySet().stream()
                .filter(row -> row.getValue().getRowVersion() != before.getOrDefault(row.getKey(), 0L))
                .map(row -> row.getValue().getRef().getKind()).sorted().toList();
        report("Rows the pass from the cursors changed: " + changed.size() + " of " + after.size() + " "
                + changed.stream().distinct().toList());
        return changed;
    }

    /**
     * Overwrites a few seeded files, times how long a pass from the cursors takes to bring them to the sink, and
     * gives them their seeded bytes again.
     */
    private void editPass(GraphFiles files, String driveId) throws Exception {
        byte[] bytes = ("changed by the scale proof at " + Instant.now()).getBytes(StandardCharsets.UTF_8);
        List<ScaleFiles.Scaled> edited = new ArrayList<>();
        int step = Math.max(1, FILES / EDITS);
        try {
            for (int number = step / 2; number < FILES && edited.size() < EDITS; number += step) {
                ScaleFiles.Scaled file = ScaleFiles.file(number);
                edited.add(file);
                upload(files, driveId, file, bytes);
            }
            Set<String> names = edited.stream().map(ScaleFiles.Scaled::name).collect(Collectors.toSet());
            Map<String, Long> before = versions(core.assets());
            long started = System.nanoTime();
            pass(true);
            String took = since(started);
            long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
            while (true) {
                long done = core.assets().entrySet().stream().filter(row -> names.contains(row.getValue().getTitle()))
                        .filter(row -> row.getValue().getRef().getKind().equals("drive_item"))
                        .filter(row -> row.getValue().getRowVersion() != before.getOrDefault(row.getKey(), 0L))
                        .filter(row -> isDelivered(row.getValue())).count();
                if (done == names.size()) {
                    break;
                }
                assertThat(System.nanoTime()).as("%s of %s changed files delivered", done, names.size())
                        .isLessThan(deadline);
                TimeUnit.SECONDS.sleep(2);
            }
            report("A pass from the cursors after " + names.size() + " changed files took " + took
                    + "; they were delivered within " + since(started) + " of its start");
        } finally {
            for (ScaleFiles.Scaled file : edited) {
                upload(files, driveId, file, file.bytes());
            }
        }
    }

    private static void upload(GraphFiles files, String driveId, ScaleFiles.Scaled file, byte[] bytes)
            throws IOException, InterruptedException {
        files.uploadOrSession(driveId, "/" + ScaleFiles.ROOT + "/"
                + ScaleFiles.section(ScaleFiles.number(file.name()) / ScaleFiles.FILES_PER_SECTION) + "/"
                + file.name(), bytes, file.mediaType());
    }

    private CoreClient.Finished pass(boolean resume) {
        CoreClient.Finished pass = core.extract(StartExtractRequest.newBuilder().setResume(resume)
                .setReconcile(!resume).setIncludeSecurity(security)
                .setOptions(Any.pack(ExtractOptions.newBuilder().setIncludeLists(true).build())).build());
        report((resume ? "Extract from the cursors" : "Extract in full") + ": sent "
                + new TreeMap<>(pass.run().getEntityCountsMap()) + ", entity errors " + pass.errors().size());
        assertThat(pass.run().getState()).as("%s", pass.run().getError()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        return pass;
    }

    private static SinkDelivery delivery(Asset row) {
        return row.getDeliveriesList().stream().filter(delivery -> delivery.getBindingId().equals(BINDING))
                .findFirst().orElse(SinkDelivery.getDefaultInstance());
    }

    private static boolean isDelivered(Asset row) {
        return delivery(row).getDeliveredRowVersion() >= row.getChangePosition();
    }

    private static Map<String, Long> versions(Map<String, Asset> rows) {
        Map<String, Long> versions = new TreeMap<>();
        rows.forEach((key, row) -> versions.put(key, row.getRowVersion()));
        return versions;
    }

    /** At most about 20 entries of a long list, evenly spread, with the last one. */
    private static String thin(List<String> entries) {
        int step = Math.max(1, entries.size() / 20);
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < entries.size(); i += step) {
            kept.add(entries.get(i));
        }
        if (!kept.getLast().equals(entries.getLast())) {
            kept.add(entries.getLast());
        }
        return String.join("; ", kept);
    }

    private static String seconds(Duration duration) {
        return String.format("%.1f s", duration.toMillis() / 1000.0);
    }

    private static String since(long started) {
        return seconds(Duration.ofNanos(System.nanoTime() - started));
    }

    private static String rate(long count, Duration duration) {
        return String.format("%.1f", count * 1000.0 / Math.max(1, duration.toMillis()));
    }

    private static String mib(long bytes) {
        return String.format("%.1f", bytes / 1048576.0);
    }

    private static int setting(String variable, int unset) {
        String value = System.getenv(variable);
        return value == null || value.isBlank() ? unset : Integer.parseInt(value.strip());
    }

    private static void report(String line) {
        System.out.println("[MicrosoftLiveScaleIT] " + line);
    }

    /**
     * Runs {@code docker compose} on the stack that the environment names with {@code COMPOSE_FILE},
     * {@code COMPOSE_PROJECT_NAME} and {@code COMPOSE_ENV_FILES}, as {@code scripts/live-stack.sh} sets them.
     */
    private static final class Compose {

        /** What each container of the stack uses now: name, CPU share and memory, separated by tabs. */
        List<String> stats() throws IOException, InterruptedException {
            return run("stats", "--no-stream", "--format", "{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}").lines()
                    .filter(line -> !line.isBlank()).toList();
        }

        /** The total size of a service's {@code /data} and of each file in it. */
        String du(String service) {
            try {
                List<String> files = new ArrayList<>();
                long total = 0;
                for (String line : run("exec", "-T", service, "sh", "-c", "du -sb /data/*").lines().toList()) {
                    int tab = line.indexOf('\t');
                    if (tab > 0) {
                        long bytes = Long.parseLong(line.substring(0, tab).strip());
                        total += bytes;
                        files.add(line.substring(line.lastIndexOf('/') + 1) + " " + mib(bytes) + " MiB");
                    }
                }
                return mib(total) + " MiB (" + String.join(", ", files) + ")";
            } catch (IOException | RuntimeException e) {
                return "unknown: " + e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "unknown";
            }
        }

        private String run(String... arguments) throws IOException, InterruptedException {
            List<String> command = new ArrayList<>(List.of("docker", "compose"));
            command.addAll(List.of(arguments));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor() != 0) {
                throw new IOException("docker compose " + arguments[0] + " failed: "
                        + output.substring(Math.max(0, output.length() - 300)));
            }
            return output;
        }
    }

    /** Samples what each container uses while the proof runs and reports the peaks. */
    private static final class Sampler implements AutoCloseable {

        private final Compose compose = new Compose();
        private final Map<String, double[]> peaks = new TreeMap<>();
        private final Map<String, double[]> sums = new TreeMap<>();
        private Thread thread;

        void start() {
            thread = Thread.ofPlatform().daemon().name("scale-sampler").start(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        sample();
                        TimeUnit.MILLISECONDS.sleep(SAMPLE.toMillis());
                    } catch (InterruptedException e) {
                        return;
                    } catch (IOException | RuntimeException e) {
                        // A sample that fails is left out.
                    }
                }
            });
        }

        private void sample() throws IOException, InterruptedException {
            List<String> lines = compose.stats();
            synchronized (this) {
                for (String line : lines) {
                    String[] fields = line.split("\t");
                    if (fields.length < 3) {
                        continue;
                    }
                    String service = service(fields[0]);
                    double cpu = Double.parseDouble(fields[1].replace("%", "").strip());
                    double memory = bytes(fields[2].split("/")[0].strip());
                    double[] peak = peaks.computeIfAbsent(service, key -> new double[2]);
                    peak[0] = Math.max(peak[0], cpu);
                    peak[1] = Math.max(peak[1], memory);
                    double[] sum = sums.computeIfAbsent(service, key -> new double[2]);
                    sum[0] += cpu;
                    sum[1]++;
                }
            }
        }

        synchronized void report() {
            peaks.forEach((service, peak) -> MicrosoftLiveScaleIT.report(String.format(
                    "Container %s: peak CPU %.0f%%, mean CPU %.0f%%, peak memory %.0f MiB (%d samples)", service,
                    peak[0], sums.get(service)[0] / sums.get(service)[1], peak[1] / 1048576.0,
                    (long) sums.get(service)[1])));
            if (peaks.isEmpty()) {
                MicrosoftLiveScaleIT.report("No container sample was taken");
            }
        }

        @Override
        public void close() {
            if (thread != null) {
                thread.interrupt();
            }
        }

        /** The service of a container name such as {@code microsoft-live-stack-123-core-1}. */
        private static String service(String container) {
            String project = System.getenv().getOrDefault("COMPOSE_PROJECT_NAME", "");
            String name = container.startsWith(project + "-") ? container.substring(project.length() + 1)
                    : container;
            int last = name.lastIndexOf('-');
            return last > 0 ? name.substring(0, last) : name;
        }

        /** Bytes of a size such as {@code 512.3MiB} or {@code 1.2GiB}. */
        private static double bytes(String size) {
            int unit = 0;
            while (unit < size.length() && (Character.isDigit(size.charAt(unit)) || size.charAt(unit) == '.')) {
                unit++;
            }
            double value = Double.parseDouble(size.substring(0, unit));
            return value * switch (size.substring(unit)) {
                case "KiB", "kB" -> 1024.0;
                case "MiB", "MB" -> 1048576.0;
                case "GiB", "GB" -> 1073741824.0;
                default -> 1.0;
            };
        }
    }
}
