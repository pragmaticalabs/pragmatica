package org.pragmatica.jbct.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// The LineIndex cache of [Cursor] is shared by all threads of a run. An unguarded `WeakHashMap` loops
/// forever under concurrent use instead of failing, so the time limit is what reports the defect.
class LineIndexCacheConcurrencyTest {
    private static final int THREADS = 8;
    private static final int BATCHES = 25;
    private static final int TREES_PER_BATCH = 400;

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void lineIndexCache_returnsOwnLines_underConcurrentUse() throws InterruptedException, ExecutionException {
        // Daemon threads: a worker caught in a broken map never returns and must not keep the JVM alive.
        var pool = Executors.newFixedThreadPool(THREADS, Thread.ofPlatform().daemon().factory());
        var tasks = IntStream.range(0, THREADS)
                             .<Callable<Integer>> mapToObj(worker -> () -> queryFreshTrees(worker))
                             .toList();

        try {
            for (var done : pool.invokeAll(tasks)) {
                assertThat(done.get()).isEqualTo(BATCHES * TREES_PER_BATCH);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /// Trees stay alive for one batch, so the cache both grows and drops collected entries while in use.
    private static int queryFreshTrees(int worker) {
        var queried = 0;

        for (var batch = 0; batch < BATCHES; batch++) {
            List<Cursor> alive = new ArrayList<>();

            for (var i = 0; i < TREES_PER_BATCH; i++) {
                var blankLines = 1 + (worker * 7 + i) % 9;
                var tree = new Java25Parser().parse("\n".repeat(blankLines) + "class A{}\n")
                                             .fold(cause -> fail(cause.message()), parsed -> parsed);

                assertThat(CstNodes.stream(tree).anyMatch(node -> node.startLine() == blankLines + 1)).isTrue();
                alive.add(tree);
                queried++;
            }
        }

        return queried;
    }
}
