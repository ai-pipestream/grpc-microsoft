package ai.pipestream.microsoft;

import io.grpc.Context;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Reads what a page of a listing leaves out of its elements, several elements at a time. */
final class PageReads {

    /** The read of one element. */
    @FunctionalInterface
    interface Read<T, R> {
        /**
         * Reads one element.
         *
         * @param element the element
         * @return what was read
         * @throws IOException if Graph fails
         * @throws InterruptedException if the calling thread is interrupted
         */
        R read(T element) throws IOException, InterruptedException;
    }

    /**
     * What became of one element; {@code value} or {@code failure} is set.
     *
     * @param <T> the element type
     * @param <R> the type of what was read
     * @param element the element
     * @param value what was read
     * @param failure why it could not be read
     */
    record Outcome<T, R>(T element, R value, Exception failure) {
    }

    private PageReads() {
    }

    /**
     * Reads every element and gives the outcomes in the order of the elements.
     *
     * @param <T> the element type
     * @param <R> the type of what is read
     * @param elements the elements of one page
     * @param atOnce the most requests the connection has in flight; 1 = read one after the other
     *        on the calling thread
     * @param read reads one element
     * @return one outcome per element
     * @throws IOException the first failure that {@link ReadFailures#endsPass ends the pass}
     * @throws InterruptedException if the calling thread is interrupted
     */
    static <T, R> List<Outcome<T, R>> all(List<T> elements, int atOnce, Read<T, R> read)
            throws IOException, InterruptedException {
        List<Outcome<T, R>> outcomes = new ArrayList<>(elements.size());
        if (atOnce == 1 || elements.size() < 2) {
            for (T element : elements) {
                outcomes.add(one(element, read));
            }
            return outcomes;
        }
        for (int i = 0; i < elements.size(); i++) {
            outcomes.add(null);
        }
        Context context = Context.current();
        // The request budget bounds what is in flight, so every element gets a thread.
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            ExecutorCompletionService<Integer> done = new ExecutorCompletionService<>(threads);
            for (int i = 0; i < elements.size(); i++) {
                int index = i;
                done.submit(context.wrap(() -> {
                    outcomes.set(index, one(elements.get(index), read));
                    return index;
                }));
            }
            try {
                for (int i = 0; i < elements.size(); i++) {
                    done.take().get();
                }
            } catch (ExecutionException e) {
                threads.shutdownNow();
                throw rethrown(e.getCause());
            } catch (InterruptedException e) {
                threads.shutdownNow();
                throw e;
            }
        }
        return outcomes;
    }

    private static <T, R> Outcome<T, R> one(T element, Read<T, R> read) throws IOException, InterruptedException {
        try {
            return new Outcome<>(element, read.read(element), null);
        } catch (IOException | RuntimeException e) {
            if (ReadFailures.endsPass(e)) {
                throw e;
            }
            return new Outcome<>(element, null, e instanceof RuntimeException unmapped
                    && !(e instanceof UnmappedRecordException) ? new UnmappedRecordException(unmapped) : e);
        }
    }

    private static IOException rethrown(Throwable failure) throws InterruptedException {
        switch (failure) {
            case IOException io -> {
                return io;
            }
            case InterruptedException interrupted -> throw interrupted;
            case RuntimeException unchecked -> throw unchecked;
            case Error error -> throw error;
            default -> throw new IllegalStateException(failure);
        }
    }
}
