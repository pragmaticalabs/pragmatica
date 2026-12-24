// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;


/// Bounds the stop of a node that a permanent consensus fence keeps in `JOINING` (#1516), retained by ruling C-RHa-2
/// (a) on #4115 and deleted with the re-persist fence in RHc. One failure is bounded: the persist of a restored or
/// adopted state failed (`restoredStateSaveFailure`). Rabia is in memory, so this is `KVStore.makeSnapshot` failing
/// (an encode error or an out-of-memory while encoding a large store on a resyncing node), not a disk fault.
///
/// Such a node never activates (fail-closed): it stays `JOINING` and `start()` does not resolve, so without a bound
/// the outage is silent and unbounded. This watchdog ends that wedge. When the failure has been continuously present
/// for [#BOUND] the process exits with [AetherNode#EXIT_CONSENSUS_STATE_PERSIST_FAILED]; the cause is logged at FATAL
/// first. It still never starts on state it did not persist, so the exit changes only how long the stop lasts, not
/// what the node is allowed to serve.
///
/// **Why 120 seconds (CHOSEN, not measured).** The engine's failure is permanent within the process: nothing clears it,
/// so waiting longer never lets the node recover by itself. The bound therefore exists only for the operator and the
/// supervisor. It covers more than three periodic `still SYNCING` WARN lines (about 30s apart at the default 5s sync
/// interval), each naming the cause, so a log reader sees the diagnosis several times before the process disappears;
/// and it stays short enough that a supervisor honouring the distinct exit code is not left with a silent unready
/// member for minutes. Do not read it as a recovery window.
///
/// The clock restarts if the failure clears and returns later; the engine never clears it in-process today, so that is
/// tolerance of a clearing source, not an observed path. The exit is taken once. In-JVM hosts (Forge, Ember) do not arm
/// it: they own their nodes' lifecycle.
public record OwnRestoreWatchdog(Supplier<Option<Cause>> failure,
                                 LongSupplier nowMillis,
                                 long boundMillis,
                                 Consumer<Cause> exit,
                                 AtomicLong firstSeenMillis,
                                 AtomicBoolean exited) {
    /// How long the failure may persist before the process exits.
    public static final TimeSpan BOUND = TimeSpan.timeSpan(120).seconds();
    /// How often the failure is sampled; the bound is therefore exact to within one interval.
    public static final TimeSpan CHECK_INTERVAL = TimeSpan.timeSpan(1).seconds();
    private static final long NOT_SEEN = -1L;

    public static OwnRestoreWatchdog ownRestoreWatchdog(Supplier<Option<Cause>> failure,
                                                        LongSupplier nowMillis,
                                                        TimeSpan bound,
                                                        Consumer<Cause> exit) {
        return new OwnRestoreWatchdog(failure,
                                      nowMillis,
                                      bound.millis(),
                                      exit,
                                      new AtomicLong(NOT_SEEN),
                                      new AtomicBoolean());
    }

    /// Starts sampling. Production entry point; [#tick] is what tests drive directly.
    @Contract
    public void arm(TimeSpan interval) {
        SharedScheduler.scheduleAtFixedRate(this::tick, interval, interval);
    }

    /// One sample of the failure.
    @Contract
    public void tick() {
        failure.get().onPresent(this::observe).onEmpty(this::forget);
    }

    private void forget() {
        firstSeenMillis.set(NOT_SEEN);
    }

    private void observe(Cause cause) {
        var first = firstSeenMillis.updateAndGet(this::stampIfUnseen);

        if (nowMillis.getAsLong() - first >= boundMillis && exited.compareAndSet(false, true)) {
            exit.accept(cause);
        }
    }

    private long stampIfUnseen(long seen) {
        return seen == NOT_SEEN
               ? nowMillis.getAsLong()
               : seen;
    }
}
