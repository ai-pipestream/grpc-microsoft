package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.net.ConnectException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The elements of a page are read at the same time and come back in order, failures included. */
@Timeout(60)
class PageReadsTest {

    @Test
    void elementsAreReadAtTheSameTimeAndComeBackInOrder() throws Exception {
        CountDownLatch all = new CountDownLatch(3);

        List<PageReads.Outcome<Integer, String>> outcomes = PageReads.all(List.of(1, 2, 3), 8, element -> {
            all.countDown();
            // None goes on before every one has started.
            assertThat(all.await(30, TimeUnit.SECONDS)).isTrue();
            return "read " + element;
        });

        assertThat(outcomes).extracting(PageReads.Outcome::value).containsExactly("read 1", "read 2", "read 3");
        assertThat(outcomes).extracting(PageReads.Outcome::element).containsExactly(1, 2, 3);
    }

    @Test
    void aConnectionWithOneRequestInFlightReadsOnTheCallersThread() throws Exception {
        Map<Integer, Thread> threads = new ConcurrentHashMap<>();

        PageReads.all(List.of(1, 2), 1, element -> threads.put(element, Thread.currentThread()));

        assertThat(threads.values()).containsOnly(Thread.currentThread());
    }

    @Test
    void aFailureAboutOneElementIsItsOutcome() throws Exception {
        for (int atOnce : new int[] {1, 8}) {
            List<PageReads.Outcome<Integer, String>> outcomes = PageReads.all(List.of(1, 2, 3), atOnce, element -> {
                if (element == 1) {
                    throw new IOException("half an answer");
                }
                if (element == 2) {
                    throw new IllegalArgumentException("no date");
                }
                return "read";
            });

            assertThat(outcomes.get(0).failure()).isInstanceOf(IOException.class).hasMessage("half an answer");
            assertThat(outcomes.get(1).failure()).isInstanceOf(UnmappedRecordException.class)
                    .hasMessageContaining("no date");
            assertThat(ConnectorErrors.of(outcomes.get(1).failure()).getStatus().getCode())
                    .isEqualTo(Status.Code.INTERNAL);
            assertThat(outcomes.get(2).failure()).isNull();
        }
    }

    @Test
    void aFailureEveryElementMeetsEndsTheReadAndInterruptsTheOthers() {
        for (Exception failure : List.of(new ConnectException("refused"),
                Status.CANCELLED.asRuntimeException(),
                new IllegalStateException("no token", new IOException("Entra is away")))) {
            CountDownLatch interrupted = new CountDownLatch(1);

            assertThatThrownBy(() -> PageReads.all(List.of(1, 2), 8, element -> {
                if (element == 1) {
                    throwAny(failure);
                }
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw e;
                }
                return "read";
            })).isSameAs(failure);
            assertThat(interrupted.getCount()).isZero();
        }
    }

    @Test
    void theReadsSeeTheCallersContext() throws Exception {
        Context.CancellableContext context = Context.current().withCancellation();
        context.cancel(null);

        List<PageReads.Outcome<Integer, Boolean>> outcomes = context.call(() -> PageReads.all(List.of(1, 2), 8,
                element -> Context.current().isCancelled()));

        assertThat(outcomes).extracting(PageReads.Outcome::value).containsExactly(true, true);
    }

    private static void throwAny(Exception failure) throws IOException {
        if (failure instanceof IOException io) {
            throw io;
        }
        if (failure instanceof StatusRuntimeException status) {
            throw status;
        }
        throw (RuntimeException) failure;
    }
}
