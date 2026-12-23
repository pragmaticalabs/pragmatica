package org.pragmatica.jbct.lint.cst;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Function;


/// Applies one action to every item of a list on a fixed number of threads (#4336).
///
/// - The results come back in list order, whichever item finishes first.
/// - An exception of the action reaches the caller as thrown, with its original type and message. When several items
///   throw, it is the exception of the first of them in list order: an item is started only after every item before it
///   was started, and the results are awaited in list order.
/// - The pool belongs to the call: when it returns or throws, the pool has terminated, so no item is still running (a
///   thread may take a moment longer to exit). After an exception no further item is started, and the items already
///   started are interrupted and awaited.
/// - One thread means the caller's own: no pool is made, and an exception leaves every later item untouched.
sealed interface FileWorkers {
    record unused() implements FileWorkers {}

    String THREAD_PREFIX = "jbct-file-";

    static <T, R> List<R> inOrder(List<T> items, int threads, Function<T, R> action) {
        var workers = Math.min(threads, items.size());

        return workers <= 1
               ? items.stream()
                      .map(action)
                      .toList()
               : pooled(items, action, Executors.newFixedThreadPool(workers, named()));
    }

    private static ThreadFactory named() {
        return Thread.ofPlatform()
                     .name(THREAD_PREFIX, 1)
                     .factory();
    }

    private static <T, R> List<R> pooled(List<T> items, Function<T, R> action, ExecutorService pool) {
        try {
            return joined(items.stream()
                               .map(item -> CompletableFuture.supplyAsync(() -> action.apply(item),
                                                                          pool))
                               .toList());
        } finally {
            pool.shutdownNow();
            pool.close();
        }
    }

    private static <R> List<R> joined(List<CompletableFuture<R>> started) {
        return started.stream()
                      .map(FileWorkers::join)
                      .toList();
    }

    /// The action's own exception, not the wrapper of the future: a run that dies on a file reports it as one thread does.
    @SuppressWarnings("JBCT-EX-03")  // the JDK boundary: `join` hands every exception over inside a CompletionException
    private static <R> R join(CompletableFuture<R> future) {
        try {
            return future.join();
        } catch (CompletionException wrapper) {
            switch (wrapper.getCause()) {
                case RuntimeException thrown -> throw thrown;
                case Error thrown -> throw thrown;
                case null, default -> throw wrapper;
            }
        }
    }
}
