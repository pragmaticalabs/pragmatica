package org.pragmatica.storage;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.AppendLog.TornTailSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// Streams A2 (d-05): [AppendLog#openAsync] runs recovery on the storage layer's bounded I/O executor ([RecoveryPool]). At most
/// [RecoveryPool#CONCURRENCY] recoveries run at once and the excess waits, none refused; the result and the typed failure are
/// those of the synchronous open for the same file.
class AppendLogOpenAsyncTest {
    private static final int EXCESS = 3;

    @TempDir
    Path dir;

    @AfterEach
    void removeProbe() {
        RecoveryPool.recoveryProbe = () -> {};
    }

    /// More opens than the bound: exactly the bound's worth run, on the pool's threads, while the excess waits in its queue; once
    /// released, every open succeeds.
    @Test
    void openAsync_moreOpensThanTheBound_theExcessWaitsAndNoneFails() throws InterruptedException {
        var entered = new CountDownLatch(RecoveryPool.CONCURRENCY);
        var release = new CountDownLatch(1);
        var inFlight = new AtomicInteger();
        var maxInFlight = new AtomicInteger();
        var threads = ConcurrentHashMap.<String> newKeySet();

        RecoveryPool.recoveryProbe = () -> hold(entered, release, inFlight, maxInFlight, threads);
        try {
            var opens = IntStream.range(0, RecoveryPool.CONCURRENCY + EXCESS)
                                 .mapToObj(i -> AppendLog.openAsync(dir.resolve("log-" + i + ".wal"), TornTailSink.logOnly()))
                                 .toList();

            assertThat(entered.await(30, TimeUnit.SECONDS)).as("the bound's worth of recoveries started").isTrue();
            assertThat(inFlight.get()).as("exactly the bound runs").isEqualTo(RecoveryPool.CONCURRENCY);
            assertThat(RecoveryPool.queued()).as("the excess waits in the pool's queue").isEqualTo(EXCESS);
            release.countDown();
            awaitAll(opens);
        } finally {
            release.countDown();
        }
        assertThat(maxInFlight.get()).as("never more than the bound at once").isEqualTo(RecoveryPool.CONCURRENCY);
        assertThat(threads).as("recovery ran on the pool's threads").allMatch(name -> name.startsWith("append-log-recovery-"));
    }

    /// The async open recovers the same log as the synchronous open of the same file.
    @Test
    void openAsync_sameFile_matchesTheSynchronousOpen() {
        var file = dir.resolve("p.wal");
        var writer = AppendLog.open(file).unwrap();

        for (var i = 0; i < 5; i++) {
            writer.append(i, new byte[]{(byte) i}, i).await().onFailure(c -> fail(c.message()));
        }
        writer.close();

        var sync = AppendLog.open(file).unwrap();
        var syncHead = sync.lastOffset();

        sync.close();
        var async = AppendLog.openAsync(file, TornTailSink.logOnly()).await().unwrap();

        assertThat(async.lastOffset()).isEqualTo(syncHead).isEqualTo(4L);
        async.close();
    }

    /// A damaged log (its valid prefix ends below the caller's promise) fails with the synchronous open's LogDamaged, carried by
    /// the promise.
    @Test
    void openAsync_damagedLog_failsWithTheSynchronousLogDamaged() {
        var file = dir.resolve("p.wal");
        var writer = AppendLog.open(file).unwrap();

        for (var i = 0; i < 3; i++) {
            writer.append(i, new byte[]{(byte) i}, i).await().onFailure(c -> fail(c.message()));
        }
        writer.close();

        var syncFailure = failureOf(AppendLog.open(file, TornTailSink.logOnly(), 10L));
        var asyncFailure = failureOf(AppendLog.openAsync(file, TornTailSink.logOnly(), 10L).await());

        assertThat(syncFailure).isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(asyncFailure).isEqualTo(syncFailure);
    }

    private static void hold(CountDownLatch entered,
                             CountDownLatch release,
                             AtomicInteger inFlight,
                             AtomicInteger maxInFlight,
                             Set<String> threads) {
        threads.add(Thread.currentThread().getName());
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        entered.countDown();
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        inFlight.decrementAndGet();
    }

    private static Cause failureOf(Result<AppendLog> opened) {
        return opened.fold(cause -> cause, AppendLogOpenAsyncTest::unexpectedOpen);
    }

    private static Cause unexpectedOpen(AppendLog log) {
        log.close();

        return fail("the damaged log opened");
    }

    private static void awaitAll(List<Promise<AppendLog>> opens) {
        opens.forEach(open -> open.await().onFailure(c -> fail("an open beyond the bound failed: " + c.message())).onSuccess(AppendLog::close));
    }
}
