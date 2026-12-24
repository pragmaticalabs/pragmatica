package org.pragmatica.testlogging;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;


/// Applies a source scan's per-file step to every item on as many threads as the machine has, for the scans that read the whole
/// repository (#4507). The results come back in the order of the items, never in completion order, so a scan that concatenates
/// them reports what a single thread would have reported. The pool lives for one call and is shut down before it returns.
///
/// A failure of any step fails the call: a runtime exception or error is rethrown as it is, so a scan cannot silently lose a
/// file. `step` runs concurrently and must not write shared state that is not thread safe. Test-only.
public final class ParallelScan {
    private ParallelScan() {}

    /// `step` applied to every item of `items`; the result at position `i` belongs to the item at position `i`.
    public static <T, R> List<R> map(List<T> items, Function<? super T, ? extends R> step) {
        try (var pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())) {
            var futures = items.stream().map(item -> pool.submit(() -> (R) step.apply(item))).toList();

            return futures.stream()
                          .map(ParallelScan::<R> result)
                          .toList();
        }
    }

    private static <R> R result(Future<R> future) {
        try {
            return future.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }

            throw (RuntimeException) e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("interrupted while scanning sources", e);
        }
    }
}
