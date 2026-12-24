// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.storage;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.DemotionManager;
import org.pragmatica.storage.StorageGarbageCollector;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


public final class DelegatedStorageAdapter {
    private static final Logger log = LoggerFactory.getLogger(DelegatedStorageAdapter.class);
    /// The operator-warning subject of the leader-pinned group, which belongs to no single storage instance (#800, #1736).
    public static final String REPORT_SUBJECT = "leader-maintenance";
    /// #800: retries of a failed activation or deactivation per leader-change call, one per maintenance tick.
    static final int MAX_RETRIES = 3;

    private final DemotionManager demotionManager;
    private final StorageGarbageCollector garbageCollector;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final DegradeReporter degrade;
    /// #800: what the latest `activate()` / `deactivate()` asked for, and how many retries of it remain. Guarded by `this`.
    private boolean wantActive = false;
    private int retriesLeft = 0;
    /// #1736: a stop failed, in a deactivation or in the rollback of a partial activation, so a manager may still run (or, with [#active]
    /// still true, one of the two may already be stopped). The next activation starts both again and the next deactivation stops both,
    /// whatever [#active] says. Cleared by a successful stop or activation. Guarded by `this`.
    private boolean stopFailed = false;

    private DelegatedStorageAdapter(DemotionManager demotionManager,
                                    StorageGarbageCollector garbageCollector,
                                    DegradeReporter degrade) {
        this.demotionManager = demotionManager;
        this.garbageCollector = garbageCollector;
        this.degrade = degrade;
    }

    /// The group reports nowhere: its activation failure is the log line alone.
    public static DelegatedStorageAdapter delegatedStorageAdapter(DemotionManager demotionManager,
                                                                  StorageGarbageCollector garbageCollector) {
        return new DelegatedStorageAdapter(demotionManager,
                                           garbageCollector,
                                           DegradeReporter.degradeReporter(REPORT_SUBJECT));
    }

    /// A0b: as above, with a failed activation of the leader-pinned group raised through `degrade` as an operator warning
    /// (and closed when a later activation succeeds). The group spans instances, so its subject is [#REPORT_SUBJECT].
    public static DelegatedStorageAdapter delegatedStorageAdapter(DemotionManager demotionManager,
                                                                  StorageGarbageCollector garbageCollector,
                                                                  DegradeReporter degrade) {
        return new DelegatedStorageAdapter(demotionManager, garbageCollector, degrade);
    }

    public static DelegatedStorageAdapter noOp() {
        return new DelegatedStorageAdapter(noOpDemotionManager(),
                                           noOpGarbageCollector(),
                                           DegradeReporter.degradeReporter(REPORT_SUBJECT));
    }

    private static DemotionManager noOpDemotionManager() {
        return new DemotionManager() {
            @Override
            public int demote() {
                return 0;
            }

            @Override
            public DemotionStats stats() {
                return new DemotionStats(0, 0, 0);
            }

            @Override
            public Result<Unit> activate() {
                return Result.success(unit());
            }

            @Override
            public Result<Unit> deactivate() {
                return Result.success(unit());
            }

            @Override
            public boolean isActive() {
                return false;
            }
        };
    }

    private static StorageGarbageCollector noOpGarbageCollector() {
        return new StorageGarbageCollector() {
            @Override
            public int collectGarbage() {
                return 0;
            }

            @Override
            public GCStats stats() {
                return new GCStats(0, 0);
            }

            @Override
            public Result<Unit> activate() {
                return Result.success(unit());
            }

            @Override
            public Result<Unit> deactivate() {
                return Result.success(unit());
            }

            @Override
            public boolean isActive() {
                return false;
            }
        };
    }

    /// #250 review: `active` must reflect whether both managers actually started, not merely that
    /// activation was attempted -- a caller reading `isActive()` after this returns needs "true" to
    /// mean the group is really running, so the flag is set only once both activations succeeded.
    ///
    /// #804: a PARTIAL activation (one manager started, the other failed) stops the one that started
    /// before returning. Otherwise it kept running while the adapter reported inactive, and no later
    /// `deactivate()` could reach it, because that guards on the adapter being active. Both methods are
    /// synchronized so an activation and a deactivation never interleave their manager calls.
    public synchronized Promise<Unit> activate() {
        wantActive = true;
        retriesLeft = MAX_RETRIES;
        degrade.recovered(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STOPPED,
                          "Leader-pinned storage maintenance runs on the leader again");

        return Promise.success(attemptActivation());
    }

    private Unit attemptActivation() {
        if (active.get() && !stopFailed) {
            return unit();
        }

        active.set(false);
        var demotion = demotionManager.activate().onFailure(cause -> logActivationFailure("demotion manager", cause));
        var collector = garbageCollector.activate()
                                        .onFailure(cause -> logActivationFailure("garbage collector", cause));

        Result.all(demotion, collector)
              .map((_, _) -> unit())
              .onSuccessRun(() -> active.set(true))
              .onSuccessRun(() -> stopFailed = false)
              .onSuccessRun(() -> log.info("STORAGE delegation group activated"))
              .onSuccessRun(this::reportActivated)
              .onFailure(this::reportNotActivated)
              .onFailureRun(() -> stopPartiallyActivated(demotion, collector));

        return unit();
    }

    /// #800: retries what the last `activate()` or `deactivate()` failed to reach, at most [#MAX_RETRIES] times per such call
    /// (FER: the failure is already raised as an operator warning; the retry only shortens the time to the next election).
    /// Driven by the maintenance tick, so the interval is the maintenance cadence. A no-op when the adapter is in the wanted state.
    public synchronized Unit retryPending() {
        if (retriesLeft > 0 && (wantActive != active.get() || stopFailed)) {
            retriesLeft--;
            log.info("STORAGE delegation group not in the wanted state (wanted active={}), retrying; {} retries left after this one",
                     wantActive,
                     retriesLeft);

            return wantActive
                   ? attemptActivation()
                   : attemptDeactivation().or(unit());
        }

        return unit();
    }

    private void reportActivated() {
        degrade.recovered(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STOPPED,
                          "Leader-pinned storage maintenance runs on the leader again");
        degrade.recovered(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                          "Leader-pinned storage maintenance started");
    }

    private void reportNotActivated(Cause cause) {
        degrade.degraded(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                         "Leader-pinned storage maintenance (demotion, garbage collection) could not be started: {}; "
                        + "it is retried on the next maintenance ticks and on the next leader election",
                         cause.message());
    }

    /// Stops what this activation started, and after an earlier failed stop both managers, since either may still be running.
    private Result<Unit> stopPartiallyActivated(Result<Unit> demotion, Result<Unit> collector) {
        var earlierStopFailed = stopFailed;

        return Result.all(stopIfMayRun(earlierStopFailed || demotion.isSuccess(),
                                       demotionManager::deactivate,
                                       "demotion manager"),
                          stopIfMayRun(earlierStopFailed || collector.isSuccess(),
                                       garbageCollector::deactivate,
                                       "garbage collector"))
                     .map((_, _) -> unit())
                     .onSuccessRun(() -> stopFailed = false)
                     .onSuccessRun(this::reportDeactivated)
                     .onFailureRun(() -> stopFailed = true)
                     .onFailure(this::reportNotRolledBack);
    }

    private static Result<Unit> stopIfMayRun(boolean mayRun, Supplier<Result<Unit>> stop, String component) {
        return mayRun
               ? stop.get()
                     .onFailure(cause -> logDeactivationFailure(component, cause))
               : Result.success(unit());
    }

    private void reportNotRolledBack(Cause cause) {
        degrade.degraded(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STOPPED,
                         "Leader-pinned storage maintenance (demotion, garbage collection) could not be stopped after a failed start: "
                        + "{}; part of it may still be running and is retried on the next maintenance ticks and on the next leader "
                        + "election",
                         cause.message());
    }

    /// #804 — mirror of `activate()`: the adapter reports inactive only once BOTH managers deactivated.
    /// A failed deactivation keeps it active (a maintenance pass may still be scheduled or running) and
    /// is logged at WARN with the cause; a later `deactivate()` retries. An inactive adapter whose rollback
    /// could not stop a manager (#1736) stops both here.
    public synchronized Promise<Unit> deactivate() {
        wantActive = false;
        retriesLeft = MAX_RETRIES;
        degrade.recovered(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                          "Leader-pinned storage maintenance is no longer expected to start: this node is not the leader");

        return Promise.success(attemptDeactivation().or(unit()));
    }

    private Result<Unit> attemptDeactivation() {
        if (!active.get() && !stopFailed) {
            return Result.success(unit());
        }

        return Result.all(garbageCollector.deactivate()
                                          .onFailure(cause -> logDeactivationFailure("garbage collector", cause)),
                          demotionManager.deactivate()
                                         .onFailure(cause -> logDeactivationFailure("demotion manager", cause)))
                     .map((_, _) -> unit())
                     .onSuccessRun(() -> active.set(false))
                     .onSuccessRun(() -> stopFailed = false)
                     .onFailureRun(() -> stopFailed = true)
                     .onSuccessRun(() -> log.info("STORAGE delegation group deactivated"))
                     .onSuccessRun(this::reportDeactivated)
                     .onFailure(this::reportNotDeactivated);
    }

    private void reportDeactivated() {
        degrade.recovered(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STOPPED,
                          "Leader-pinned storage maintenance stopped");
    }

    private void reportNotDeactivated(Cause cause) {
        degrade.degraded(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STOPPED,
                         "Leader-pinned storage maintenance (demotion, garbage collection) could not be stopped: {}; it keeps "
                        + "running on a node that is not the leader and is retried on the next maintenance ticks",
                         cause.message());
    }

    public boolean isActive() {
        return active.get();
    }

    /// #250 review: `activate()`/`deactivate()` on the delegated managers now do real work (they were
    /// no-ops before #250) and can fail -- discarding the `Result` would hide a manager that never
    /// actually started or stopped while the adapter reports itself active/inactive regardless.
    private static void logActivationFailure(String component, Cause cause) {
        log.warn("STORAGE {} activation failed: {}", component, cause.message());
    }

    private static void logDeactivationFailure(String component, Cause cause) {
        log.warn("STORAGE {} deactivation failed: {}", component, cause.message());
    }
}
