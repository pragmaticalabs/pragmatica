package org.pragmatica.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.ToDoubleFunction;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// #4427: what a store pays for asking the disk tier whether the bytes behind a restored record are there. Not a test of the
/// suite (its name matches no surefire include): run it by name.
///
/// Three arms over the same block size, the first two over the same blocks: `trusted` stores onto a record written or
/// confirmed since the start (no check, the cost before the fix), `doubted` onto a restored record (one check), `fresh` writes
/// a new block. The arms alternate within a round, so that a drift of the host falls on all of them.
@Tag("Benchmark")
class DoubtedRecordCostProbe {
    private static final int BLOCKS = 3_200;
    private static final int BLOCK_BYTES = 4 * 1024;
    private static final int WARMUP_ROUNDS = 5;
    private static final int ROUNDS = 15;

    @TempDir(factory = UnderTarget.class)
    Path dir;

    @Test
    void storeOntoRestoredRecords_32Callers() throws InterruptedException {
        measure(32);
    }

    @Test
    void storeOntoRestoredRecords_1Caller() throws InterruptedException {
        measure(1);
    }

    private void measure(int callers) throws InterruptedException {
        var disk = LocalDiskTier.localDiskTier(dir.resolve("blocks"), Long.MAX_VALUE).unwrap();
        var store = MetadataStore.inMemoryMetadataStore("doubt-cost");
        var storage = StorageInstance.storageInstance("doubt-cost", List.of(disk), store);
        var trusted = new ArrayList<Run>();
        var doubted = new ArrayList<Run>();
        var fresh = new ArrayList<Run>();

        run(storage, callers, index -> content(0, index));
        for (var round = 1; round <= WARMUP_ROUNDS + ROUNDS; round++) {
            var generation = round;

            store.restoreLifecycles(store.listAllLifecycles());

            var inDoubt = run(storage, callers, index -> content(0, index));
            var withoutDoubt = run(storage, callers, index -> content(0, index));
            var written = run(storage, callers, index -> content(generation, index));

            assertThat(store.bytesInDoubt(BlockId.blockId(content(0, 0)).unwrap()).isPresent()).isFalse();
            if (round > WARMUP_ROUNDS) {
                doubted.add(inDoubt);
                trusted.add(withoutDoubt);
                fresh.add(written);
            }
        }

        report(callers, "trusted", trusted);
        report(callers, "doubted", doubted);
        report(callers, "fresh", fresh);
    }

    private static Run run(StorageInstance storage, int callers, IntFunction<byte[]> contents) throws InterruptedException {
        var next = new AtomicInteger();
        var failures = new AtomicInteger();
        var latencies = new long[BLOCKS];
        var go = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();

        for (var i = 0; i < callers; i++) {
            threads.add(Thread.ofPlatform().start(() -> call(storage, contents, next, failures, latencies, go)));
        }

        var started = System.nanoTime();

        go.countDown();
        for (var thread : threads) {
            thread.join();
        }

        var elapsed = System.nanoTime() - started;

        assertThat(failures.get()).as("failed stores").isZero();
        Arrays.sort(latencies);

        return new Run(BLOCKS * 1e9 / elapsed, latencies[BLOCKS / 2] / 1e3, latencies[BLOCKS * 99 / 100] / 1e3);
    }

    private static void call(StorageInstance storage,
                             IntFunction<byte[]> contents,
                             AtomicInteger next,
                             AtomicInteger failures,
                             long[] latencies,
                             CountDownLatch go) {
        awaitStart(go);
        for (var index = next.getAndIncrement(); index < BLOCKS; index = next.getAndIncrement()) {
            var content = contents.apply(index);
            var started = System.nanoTime();
            var stored = storage.put(content).await();

            latencies[index] = System.nanoTime() - started;
            stored.onFailure(_ -> failures.incrementAndGet());
        }
    }

    private static void awaitStart(CountDownLatch go) {
        try {
            go.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] content(int generation, int index) {
        return ByteBuffer.allocate(BLOCK_BYTES).putInt(generation).putInt(index).array();
    }

    private static void report(int callers, String arm, List<Run> runs) {
        System.out.println(String.format(Locale.ROOT,
                                         "PROBE callers=%d arm=%s rounds=%d stores/s min=%.0f median=%.0f max=%.0f | latency us, median of rounds: p50=%.1f p99=%.1f",
                                         callers,
                                         arm,
                                         runs.size(),
                                         sorted(runs, Run::perSecond)[0],
                                         median(runs, Run::perSecond),
                                         sorted(runs, Run::perSecond)[runs.size() - 1],
                                         median(runs, Run::p50),
                                         median(runs, Run::p99)));
    }

    private static double median(List<Run> runs, ToDoubleFunction<Run> field) {
        return sorted(runs, field)[runs.size() / 2];
    }

    private static double[] sorted(List<Run> runs, ToDoubleFunction<Run> field) {
        return runs.stream().mapToDouble(field).sorted().toArray();
    }

    private record Run(double perSecond, double p50, double p99) {}

    /// The build directory is on the host's disk; the default temporary directory can be a memory file system.
    static final class UnderTarget implements TempDirFactory {
        @Override
        public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext extension) throws IOException {
            return Files.createTempDirectory(Files.createDirectories(Path.of("target").toAbsolutePath()), "doubt-cost");
        }
    }
}
