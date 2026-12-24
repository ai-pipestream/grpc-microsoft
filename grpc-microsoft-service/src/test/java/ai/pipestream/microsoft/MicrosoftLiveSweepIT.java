package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.sinks.v1.FilesystemSinkSettings;
import ai.pipestream.integration.sinks.v1.OkfSinkSettings;
import ai.pipestream.integration.v1.Action;
import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.HookPhase;
import ai.pipestream.integration.v1.HookRegistration;
import ai.pipestream.integration.v1.HookResult;
import ai.pipestream.integration.v1.PutSinkBindingRequest;
import ai.pipestream.integration.v1.RegisterHookRequest;
import ai.pipestream.integration.v1.RegisterSinkRequest;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.SinkBinding;
import ai.pipestream.integration.v1.SinkDelivery;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.integration.v1.WatchRunResponse;
import ai.pipestream.microsoft.v1.SweepProgress;
import ai.pipestream.server.SweepCursors;
import com.google.protobuf.Any;
import com.google.protobuf.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A full pass over the test site through the deployed core and connector that
 * breaks twice inside the document library. First the core is killed, and its
 * run goes on when it is back; then the connector, which fails the run, and a
 * new one goes on. Each time the library is read on from the delta page it had
 * reached, and no row of a file read before the breaks is deleted. All the
 * while a hook on every drive item is frozen, and holds back no cursor, no run
 * and no delivery. Reads the tenant only. Runs in {@code liveStackSweepTest},
 * which {@code scripts/live-stack.sh --sweep} starts; skips without
 * {@code STACK_DIR} or {@code MICROSOFT_SITE_ID}. The library must hold more
 * files than two delta pages of Graph, about 200 each.
 */
class MicrosoftLiveSweepIT {

    private static final String CONNECTION = "live-sweep";
    private static final String BINDING = "live-sweep-okf";
    private static final String HOOK = "live-sweep";
    /** The sink that is frozen; it serves no hooks, so once it goes on it refuses every call. */
    private static final String FROZEN = "stuck-sink";
    /** Longer than the test lasts, so that no call of the frozen hook ends by itself. */
    private static final Duration HOOK_TIMEOUT = Duration.newBuilder().setSeconds(4 * 3600).build();
    private static final java.time.Duration PATIENCE = java.time.Duration.ofMinutes(120);
    private static final java.time.Duration BETWEEN_LOOKS = java.time.Duration.ofMillis(200);

    private final ComposeStack compose = new ComposeStack();
    private LiveStack stack;
    private CoreClient core;

    @BeforeEach
    void connect() throws Exception {
        stack = LiveStack.connect(CONNECTION);
        core = stack.core();
        stack.catalog().registerSink(RegisterSinkRequest.newBuilder().setEndpoint("sinks:9099").build());
        stack.catalog().putSinkBinding(PutSinkBindingRequest.newBuilder().setBinding(SinkBinding.newBuilder()
                .setBindingId(BINDING).setSinkId("okf").setConnectionId(CONNECTION)
                .setSettings(Any.pack(OkfSinkSettings.newBuilder()
                        .setFilesystem(FilesystemSinkSettings.newBuilder().setDirectory("/bundles")).build())))
                .build());
        stack.catalog().registerHook(RegisterHookRequest.newBuilder().setHook(HookRegistration.newBuilder()
                .setHookId(HOOK).setVersion("1").setConnectorId("microsoft").setAction(Action.ACTION_EXTRACT)
                .setPhase(HookPhase.HOOK_PHASE_POST).addKinds("drive_item").setEndpoint(FROZEN + ":9099")
                .setTimeout(HOOK_TIMEOUT)).build());
        compose.pause(FROZEN);
    }

    @AfterEach
    void disconnect() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void aPassThatBreaksInsideALibraryGoesOnWhereItWasAndAFrozenHookHoldsNothingBack() throws Exception {
        String runId = start(false);
        ScopeCursor first = reaches(runId, "");
        long logged = core.run(runId).getLastSequence();
        compose.restart("core");
        compose.ready("core");
        ScopeCursor second = reaches(runId, sweep(first).getNextLink());
        assertThat(second.getScope()).isEqualTo(first.getScope());
        assertThat(sweep(second).getStartedAt()).as("the sweep began once").isEqualTo(sweep(first).getStartedAt());
        report("the core killed inside the library", "its run went on to a later delta page when it was back");

        compose.restart("connector");
        waitFor(() -> core.run(runId).getState() != RunState.RUN_STATE_RUNNING, "the run to fail");
        assertThat(core.run(runId).getState()).isEqualTo(RunState.RUN_STATE_FAILED);
        compose.ready("connector");
        waitFor(core::probe, "the core to reach the connector again");
        ScopeCursor stored = progress().orElseThrow();
        assertThat(sweep(stored).getStartedAt()).isEqualTo(sweep(first).getStartedAt());
        assertThat(stored.getCursor()).as("no pass has finished the library").isEmpty();
        long again = items(core.log(runId).stream().filter(frame -> frame.getSequence() > logged).toList());
        Map<String, Asset> before = core.assets();
        report("the connector killed inside the library", "the run failed after " + again
                + " more items; where the sweep goes on is stored");

        String last = start(true);
        List<WatchRunResponse> log = core.log(last);
        assertThat(core.run(last).getState()).as("%s", core.run(last).getError())
                .isEqualTo(RunState.RUN_STATE_COMPLETED);
        ScopeCompleted marker = log.stream().map(frame -> frame.getConnector().getScopeCompleted())
                .filter(completed -> completed.getScope().equals(stored.getScope())).findFirst().orElseThrow();
        assertThat(marker.getStartedAt()).as("the sweep counts from when it began")
                .isEqualTo(sweep(first).getStartedAt());
        assertThat(marker.getEnumeratedKindsList()).contains("drive_item");
        Map<String, Asset> after = core.assets();
        long all = after.values().stream().filter(MicrosoftLiveSweepIT::item).count();
        assertThat(again).as("items sent after the core was back").isPositive().isLessThan(all);
        assertThat(items(log)).as("items the last run sent").isPositive().isLessThan(all);
        assertThat(after.keySet()).containsAll(before.keySet());
        assertThat(after.values()).noneMatch(Asset::hasDeletedAt).allMatch(row -> row.getHookRunsList().isEmpty());
        assertThat(core.cursors()).allSatisfy(entry -> assertThat(entry.getSweepCursor()).isEmpty())
                .anySatisfy(entry -> assertThat(entry.getScope()).isEqualTo(stored.getScope()));
        report("the run that goes on", "sent " + items(log) + " of " + all + " items, completed the library, deleted"
                + " none of the " + after.size() + " rows, with the hook still frozen");

        waitForRows(row -> {
            assertThat(delivery(row).getFailedRowVersion()).as("%s was refused: %s", row.getRef(),
                    delivery(row).getErrorMessage()).isZero();
            return delivery(row).getDeliveredRowVersion() >= row.getChangePosition();
        }, "to be delivered");
        assertThat(core.assets().values()).allMatch(row -> row.getHookRunsList().isEmpty());
        report("the OKF sink", "took every row, with the hook still frozen");

        compose.unpause(FROZEN);
        waitForRows(row -> !item(row) || !row.getHookRunsList().isEmpty(), "to have an ended hook");
        Collection<Asset> ended = core.assets().values();
        assertThat(ended).filteredOn(MicrosoftLiveSweepIT::item).allSatisfy(row ->
                assertThat(row.getHookRunsList()).singleElement().satisfies(run -> {
                    assertThat(run.getHookId()).isEqualTo(HOOK);
                    assertThat(run.getResult()).isEqualTo(HookResult.HOOK_RESULT_FAILED);
                }));
        assertThat(ended).filteredOn(row -> !item(row)).allMatch(row -> row.getHookRunsList().isEmpty());
        report("the hook", "refused every drive item once it went on; the failure is on the row of each");
    }

    private String start(boolean resume) {
        return core.start(StartExtractRequest.newBuilder().setResume(resume).setReconcile(true)
                .setIncludeSecurity(stack.security()).build());
    }

    /** Waits until the sweep of the library goes on from another delta page than an earlier one. */
    private ScopeCursor reaches(String runId, String earlier) throws InterruptedException {
        while (true) {
            Optional<ScopeCursor> entry = progress().filter(stored -> !sweep(stored).getNextLink().equals(earlier));
            if (entry.isPresent()) {
                return entry.get();
            }
            assertThat(core.run(runId).getState())
                    .as("the pass still reads the library, which needs more files than two delta pages")
                    .isEqualTo(RunState.RUN_STATE_RUNNING);
            Thread.sleep(BETWEEN_LOOKS);
        }
    }

    /** The checkpoint's entry of a drive whose sweep has not ended. */
    private Optional<ScopeCursor> progress() {
        return core.cursors().stream().filter(entry -> !entry.getSweepCursor().isEmpty())
                .filter(entry -> entry.getScope().getKind().equals("drive")).findFirst();
    }

    /** Where the sweep of an entry goes on. */
    private static SweepProgress sweep(ScopeCursor entry) {
        return CrawlCursors.decode(SweepCursors.own(List.of(entry)).getFirst().getSweepCursor(),
                MicrosoftConnectorConfig.fromEnvironment().graphBaseUrl())
                .getSweepsOrThrow(entry.getScope().getNativeId());
    }

    private static long items(List<WatchRunResponse> log) {
        return log.stream().filter(frame -> frame.getConnector().getChange().getEntity().getRef().getKind()
                .equals("drive_item")).count();
    }

    private static boolean item(Asset row) {
        return row.getRef().getKind().equals("drive_item");
    }

    private static SinkDelivery delivery(Asset row) {
        return row.getDeliveriesList().stream().filter(delivery -> delivery.getBindingId().equals(BINDING))
                .findFirst().orElse(SinkDelivery.getDefaultInstance());
    }

    /** Waits until every row of the ledger passes a check. */
    private void waitForRows(Predicate<Asset> check, String what) throws InterruptedException {
        waitFor(() -> core.assets().values().stream().allMatch(check), "every row " + what);
    }

    private static void waitFor(BooleanSupplier check, String what) throws InterruptedException {
        Instant end = Instant.now().plus(PATIENCE);
        while (!check.getAsBoolean()) {
            assertThat(Instant.now()).as("waiting for %s", what).isBefore(end);
            Thread.sleep(BETWEEN_LOOKS);
        }
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftLiveSweepIT] " + step + " -> " + result);
    }
}
