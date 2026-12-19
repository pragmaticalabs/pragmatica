package org.pragmatica.storage;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// The bounded I/O executor the storage layer owns for log recovery ([AppendLog#openAsync], streams A2, d-05): at most
/// [#CONCURRENCY] recoveries run at once, each on its own platform thread; any more wait in an unbounded FIFO queue and none is
/// refused. Recovery reads the log, may cut a torn tail and forces files, so it blocks; running it here keeps that off the
/// caller's thread.
final class RecoveryPool {
    /// MARKED GUESS: recovery is a sequential read of one log (from a tail-index hint, only its tail) plus a few forces. Four
    /// concurrent streams keep a local volume's queue busy at a node restart; more interleave the reads and contend on the forces.
    /// Settled by timing the open of many logs at 2, 4 and 8 on the target volume.
    static final int CONCURRENCY = 4;

    static volatile Runnable recoveryProbe = () -> {};  // test seam: runs on the pool thread before each recovery

    private static final ThreadPoolExecutor POOL = pool();

    private RecoveryPool() {}

    /// Runs `recovery` on the pool. The returned promise carries its result; a submission the pool refuses fails the promise
    /// with the cause, never a thrown exception. Dependent steps continue on the virtual-thread pool, so a caller's steps never
    /// hold a recovery thread.
    static <T> Promise<T> recover(Supplier<Result<T>> recovery) {
        var recovered = Promise.<T> promise();

        return Result.lift(Causes::fromThrowable,
                           () -> POOL.execute(() -> resolveWith(recovered, recovery)))
                     .fold(recovered::fail, _ -> recovered)
                     .continueOn();
    }

    /// Recoveries waiting for a thread.
    static int queued() {
        return POOL.getQueue().size();
    }

    private static <T> Promise<T> resolveWith(Promise<T> recovered, Supplier<Result<T>> recovery) {
        recoveryProbe.run();

        return recovered.resolve(recovery.get());
    }

    private static ThreadPoolExecutor pool() {
        var pool = new ThreadPoolExecutor(CONCURRENCY,
                                          CONCURRENCY,
                                          30,
                                          TimeUnit.SECONDS,
                                          new LinkedBlockingQueue<>(),
                                          Thread.ofPlatform().daemon().name("append-log-recovery-", 0).factory());

        pool.allowCoreThreadTimeOut(true);

        return pool;
    }
}
