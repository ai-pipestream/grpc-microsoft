package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.PassRecorded;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.StartWatchRequest;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ExtractOptions;
import com.google.protobuf.Any;
import com.google.protobuf.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * A watch run whose scopes are swept in full once per interval, around a file
 * that has role assignments of its own and is deleted after the first pass.
 * The delete of the file comes with the next changes; the row of its role
 * assignments is only found missing by the next full sweep. The steps are the
 * same on recorded answers and on the test site.
 */
final class FullSweepWatch {

    /**
     * The file.
     *
     * @param row its key among the rows of the ledger
     * @param listId the list of its drive
     * @param listItemId its number in that list
     */
    record SharedFile(String row, String listId, String listItemId) {

        private String acl(CoreClient core) {
            return core.assets().keySet().stream().filter(row -> row.startsWith("site_acl:")
                    && row.endsWith(listId + "/" + listItemId)).findFirst()
                    .orElseThrow(() -> new AssertionError("no row of the file's role assignments"));
        }
    }

    /** Deletes the file. */
    @FunctionalInterface
    interface Deletion {
        void run() throws Exception;
    }

    private final CoreClient core;
    private final Duration poll;
    private final Duration interval;
    private final BiConsumer<String, String> report;

    /**
     * Prepares the watch.
     *
     * @param core the core and its connection
     * @param poll the wait between passes
     * @param interval how long a full sweep counts
     * @param report takes each step and its result
     */
    FullSweepWatch(CoreClient core, Duration poll, Duration interval, BiConsumer<String, String> report) {
        this.core = core;
        this.poll = poll;
        this.interval = interval;
        this.report = report;
    }

    /**
     * Watches until the pass after the second full sweep.
     *
     * @param file the file, which is on the site
     * @param deletion deletes it
     */
    void run(SharedFile file, Deletion deletion) throws Exception {
        try (WatchedPasses watch = core.watch(StartWatchRequest.newBuilder().setIncludeSecurity(true)
                .setPollInterval(proto(poll))
                .setFullPassInterval(proto(interval))
                .setOptions(Any.pack(ExtractOptions.newBuilder().setIncludeLists(true)
                        .setItemInclude(DriveItemInclude.getDefaultInstance()).build())).build())) {
            Swept first = next(watch);
            Timestamp began = sweptAt(first);
            assertThat(first.checkpoint()).allSatisfy(entry ->
                    assertThat(entry.getCursor().isEmpty()).as("%s", entry.getScope())
                            .isEqualTo(!List.of("drive", "list").contains(entry.getScope().getKind())));
            assertThat(first.checkpoint()).extracting(entry -> entry.getScope().getKind())
                    .contains("site", "drive", "list", "");
            String acl = file.acl(core);
            report.accept("the first pass", "every scope swept in full; " + entries(first.checkpoint()));

            deletion.run();
            Swept pass = next(watch);
            int within = 0;
            boolean gone = false;
            for (; pass.markers().stream().noneMatch(ScopeCompleted::hasFullSweepAt); pass = next(watch)) {
                within++;
                assertThat(pass.recorded().getReconciled()).isZero();
                assertThat(pass.checkpoint()).isNotEmpty().allSatisfy(entry ->
                        assertThat(entry.getFullSweepAt()).as("%s", entry.getScope()).isEqualTo(began));
                gone |= deletedBy(core.assets().get(file.row()), pass);
            }
            assertThat(gone).as("a pass within the interval deleted the file's row").isTrue();
            report.accept("passes within the interval", within + ", nothing reconciled, the times unchanged; the"
                    + " file's row deleted by its delta");

            Timestamp again = sweptAt(pass);
            assertThat(Duration.between(instant(began), instant(again))).as("the time between the full sweeps")
                    .isGreaterThanOrEqualTo(interval);
            assertThat(pass.markers()).filteredOn(marker -> marker.getScope().getKind().equals("site"))
                    .singleElement().satisfies(marker -> assertThat(marker.getEnumeratedKindsList())
                            .contains("site_acl"));
            assertThat(pass.recorded().getReconciled()).isPositive();
            assertThat(deletedBy(core.assets().get(acl), pass)).as("the reconcile deleted the row of the file's"
                    + " role assignments").isTrue();
            report.accept("the pass after the interval", "every scope swept in full; "
                    + pass.recorded().getReconciled() + " row(s) reconciled away, among them the role assignments of"
                    + " the file; " + entries(pass.checkpoint()));

            Swept last = next(watch);
            assertThat(last.markers()).noneMatch(ScopeCompleted::hasFullSweepAt);
            assertThat(last.recorded().getReconciled()).isZero();
            report.accept("the pass after it", "nothing reconciled");
        }
    }

    /** A recorded pass and the checkpoint after it. */
    private record Swept(PassRecorded recorded, List<ScopeCompleted> markers, List<ScopeCursor> checkpoint) {
    }

    private Swept next(WatchedPasses watch) {
        WatchedPasses.Pass pass = watch.next();
        assertThat(pass.errors()).isEmpty();
        return new Swept(pass.recorded(), pass.markers(), core.cursors());
    }

    /** The one time every marker and every checkpoint entry of a full sweep carries. */
    private static Timestamp sweptAt(Swept pass) {
        List<Timestamp> times = pass.markers().stream().map(ScopeCompleted::getFullSweepAt).distinct().toList();
        assertThat(times).hasSize(1).doesNotContain(Timestamp.getDefaultInstance());
        assertThat(pass.checkpoint()).extracting(ScopeCursor::getScope)
                .containsExactlyInAnyOrderElementsOf(pass.markers().stream().map(ScopeCompleted::getScope).toList());
        assertThat(pass.checkpoint()).extracting(ScopeCursor::getFullSweepAt)
                .containsOnly(times.getFirst());
        return times.getFirst();
    }

    /** Whether a row was marked deleted by this pass. */
    private static boolean deletedBy(Asset row, Swept pass) {
        return row.hasDeletedAt() && row.getRunId().equals(pass.recorded().getPassRunId());
    }

    /** Checkpoint entries, without the ids of the tenant. */
    private static String entries(List<ScopeCursor> entries) {
        return "checkpoint " + entries.stream().map(entry -> kind(entry.getScope())
                + (entry.getCursor().isEmpty() ? " without" : " with") + " a cursor at "
                + instant(entry.getFullSweepAt())).collect(Collectors.joining(", ", "[", "]"));
    }

    private static Instant instant(Timestamp time) {
        return Instant.ofEpochSecond(time.getSeconds(), time.getNanos());
    }

    private static com.google.protobuf.Duration proto(Duration duration) {
        return com.google.protobuf.Duration.newBuilder().setSeconds(duration.getSeconds())
                .setNanos(duration.getNano()).build();
    }

    private static String kind(EntityRef scope) {
        return scope.getKind().isEmpty() ? "connection" : scope.getKind();
    }
}
