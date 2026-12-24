// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import org.pragmatica.aether.node.NodeStopSequence.Threw;
import org.pragmatica.aether.node.StorageFactory.StorageSetup;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.SnapshotManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// The final metadata snapshot of every storage instance at an orderly stop (#4419), written beside each other.
///
/// **What it earns.** Names confirmed before the stop began survive a planned restart, if the final snapshot was written; one confirmed
/// during the stop may be lost. Mechanism: the snapshots start once the node's own components have stopped and the periodic snapshot tick is
/// cancelled, and an instance's volume is given up only when its own write has ended ([#afterWrite]). Metadata changed after an instance's
/// snapshot was captured is not in it.
///
/// **What it costs the stop.** [#settled] waits for each write no longer than the bound, counted from the start of the writes. A write that
/// failed or was not confirmed by then is a failure naming the instance, which the stop logs once and goes on. The write itself is not
/// interrupted: it keeps the instance's volume until it ends.
///
/// `writes` holds the write of each instance by its name, `settled` the bounded wait for all of them.
record FinalSnapshots(Map<String, Write> writes, Promise<Unit> settled) {
    private static final Logger LOG = LoggerFactory.getLogger(FinalSnapshots.class);

    static FinalSnapshots finalSnapshots(Map<String, Write> writes, Promise<Unit> settled) {
        return new FinalSnapshots(writes, settled);
    }

    /// Before the snapshots start there is no write to wait for.
    static FinalSnapshots notStarted() {
        return finalSnapshots(Map.of(), Promise.unitPromise());
    }

    /// Starts the snapshot of every instance. `beforeWrite` runs first in each write (a test's hold). `writeEnded` runs with the instance's name
    /// when its write has ended, whatever its outcome, and before that write counts as ended. When the start itself throws, `writeEnded` runs
    /// for every instance whose write it did not start, so what the end of a write gives up is not kept (#3923).
    static FinalSnapshots started(Map<String, StorageSetup> setups,
                                  TimeSpan bound,
                                  Runnable beforeWrite,
                                  Consumer<String> writeEnded) {
        var writes = startedWrites(setups, beforeWrite, writeEnded);

        return finalSnapshots(writes,
                              NodeStopSequence.allSettled(writes.values()
                                                                .stream()
                                                                .map(write -> write.endedWithin(bound))
                                                                .toList()));
    }

    /// Only a `finally` reaches the instances not started: a `VirtualMachineError` is the throw expected here, and `Result.lift` rethrows it.
    private static Map<String, Write> startedWrites(Map<String, StorageSetup> setups,
                                                    Runnable beforeWrite,
                                                    Consumer<String> writeEnded) {
        var writes = new HashMap<String, Write>();

        try {
            setups.forEach((name, setup) -> writes.put(name, Write.started(setup, beforeWrite, writeEnded)));

            return Map.copyOf(writes);
        } finally {
            setups.keySet().stream().filter(name -> !writes.containsKey(name)).forEach(writeEnded);
        }
    }

    /// Runs `action` when the write of `instance` has ended: at once, on this thread, when it already has or there is none.
    @Contract
    void afterWrite(String instance, Runnable action) {
        Option.option(writes.get(instance))
              .map(Write::outcome)
              .filter(outcome -> !outcome.isResolved())
              .onPresent(outcome -> outcome.onResultRun(action))
              .onEmpty(action);
    }

    /// One instance's final snapshot. `outcome` is the write's own, however long it takes.
    record Write(String instance, SnapshotManager manager, Promise<Unit> outcome) {
        static Write write(String instance, SnapshotManager manager, Promise<Unit> outcome) {
            return new Write(instance, manager, outcome);
        }

        static Write started(StorageSetup setup, Runnable beforeWrite, Consumer<String> writeEnded) {
            return write(setup.name(),
                         setup.snapshotManager(),
                         snapshot(setup.snapshotManager(), beforeWrite).withResult(_ -> writeEnded.accept(setup.name())));
        }

        /// An instance that keeps nothing on disk has no snapshot to write, and its manager refuses one.
        private static Promise<Unit> snapshot(SnapshotManager manager, Runnable beforeWrite) {
            return manager == SnapshotManager.NOOP
                   ? Promise.unitPromise()
                   : Promise.promise(() -> snapshotNow(manager, beforeWrite));
        }

        private static Result<Unit> snapshotNow(SnapshotManager manager, Runnable beforeWrite) {
            return Result.lift(Threw::threw, beforeWrite::run)
                         .flatMap(() -> Result.lift(Threw::threw, manager::snapshotNow))
                         .flatMap(Result::mapToUnit);
        }

        /// The wait is a promise of its own, because a timeout fails the promise it is called on and `outcome` must stay the write's.
        Promise<Unit> endedWithin(TimeSpan bound) {
            return outcome.fold(Result::async)
                          .timeout(bound)
                          .fold(_ -> outcomeOrLate(bound));
        }

        private Promise<Unit> outcomeOrLate(TimeSpan bound) {
            return outcome.isResolved()
                   ? outcome.mapError(cause -> NotWritten.notWritten(instance, unsaved(), cause))
                   : late(bound);
        }

        /// A late failure is not logged here: the snapshot manager reports its own failed writes.
        private Promise<Unit> late(TimeSpan bound) {
            outcome.onSuccess(_ -> LOG.info("The final metadata snapshot of storage '{}' was written late", instance));

            return StillWriting.stillWriting(instance, bound, unsaved()).promise();
        }

        /// The age of the instance's last snapshot, or of the instance when this run of the node wrote none.
        private TimeSpan unsaved() {
            return timeSpan(Math.max(0L,
                                     System.currentTimeMillis() - manager.lastSnapshotTimestamp())).millis();
        }
    }

    /// The final snapshot of `instance` failed. The message carries the origin's text: it is read in the node's log and the stop report.
    record NotWritten(String instance, TimeSpan unsaved, Cause origin, String message) implements Cause.Wrapped {
        static NotWritten notWritten(String instance, TimeSpan unsaved, Cause origin) {
            return new NotWritten(instance,
                                  unsaved,
                                  origin,
                                  "The final metadata snapshot of storage '" + instance
                                 + "' was not written, its changes of the last " + unsaved.millis()
                                 + " ms may be lost: " + origin.message());
        }
    }

    /// The write of the final snapshot of `instance` was not confirmed when the stop's wait for it ended: it may have written the snapshot.
    record StillWriting(String instance, TimeSpan bound, TimeSpan unsaved, String message) implements Cause {
        static StillWriting stillWriting(String instance, TimeSpan bound, TimeSpan unsaved) {
            return new StillWriting(instance,
                                    bound,
                                    unsaved,
                                    "The final metadata snapshot of storage '" + instance
                                   + "' was not confirmed written within " + bound.millis()
                                   + " ms: it may still have been written, and if it was not, its changes of the last " + unsaved.millis()
                                   + " ms may be lost; its volume is kept until the write ends");
        }
    }
}
