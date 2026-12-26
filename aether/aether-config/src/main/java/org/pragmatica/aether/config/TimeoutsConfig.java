// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.consensus.net.ReadmitGrace;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


public record TimeoutsConfig(InvocationTimeouts invocation,
                             ForwardingTimeouts forwarding,
                             DeploymentTimeouts deployment,
                             ClusterTimeouts cluster,
                             ElectionTimeouts election,
                             SwimTimeouts swim,
                             ObservabilityTimeouts observability,
                             DhtTimeouts dht,
                             ScalingTimeouts scaling,
                             StorageMaintenanceTimeouts storageMaintenance) {
    public static TimeoutsConfig timeoutsConfig() {
        return new TimeoutsConfig(InvocationTimeouts.invocationTimeouts(),
                                  ForwardingTimeouts.forwardingTimeouts(),
                                  DeploymentTimeouts.deploymentTimeouts(),
                                  ClusterTimeouts.clusterTimeouts(),
                                  ElectionTimeouts.electionTimeouts(),
                                  SwimTimeouts.swimTimeouts(),
                                  ObservabilityTimeouts.observabilityTimeouts(),
                                  DhtTimeouts.dhtTimeouts(),
                                  ScalingTimeouts.scalingTimeouts(),
                                  StorageMaintenanceTimeouts.storageMaintenanceTimeouts());
    }

    /// #420 — the DHT timeouts replaced, the rest kept; lets a boot test shorten
    /// `anti_entropy_interval` without restating nine sibling records.
    public TimeoutsConfig withDht(DhtTimeouts dht) {
        return new TimeoutsConfig(invocation,
                                  forwarding,
                                  deployment,
                                  cluster,
                                  election,
                                  swim,
                                  observability,
                                  dht,
                                  scaling,
                                  storageMaintenance);
    }

    /// The storage maintenance cadence replaced, the rest kept; lets a boot test tick demotion and promotion every
    /// second instead of every five minutes.
    public TimeoutsConfig withStorageMaintenance(StorageMaintenanceTimeouts storageMaintenance) {
        return new TimeoutsConfig(invocation,
                                  forwarding,
                                  deployment,
                                  cluster,
                                  election,
                                  swim,
                                  observability,
                                  dht,
                                  scaling,
                                  storageMaintenance);
    }

    /// `maxRetries` (`timeouts.invocation.max_retries`, default 3) bounds the NotSent re-routes of one typed
    /// slice-to-slice call (#2807): a call the transport provably refused to write goes to another instance, at most
    /// this many times. A call that may have reached its target (timeout, departed target, callee failure) is never
    /// re-sent.
    public record InvocationTimeouts(TimeSpan timeout, TimeSpan invokerTimeout, int maxRetries) {
        public static InvocationTimeouts invocationTimeouts() {
            return new InvocationTimeouts(timeSpan(15).seconds(), timeSpan(20).seconds(), 3);
        }
    }

    /// `requestBudget` / `managementRequestBudget` are the per-request deadline budgets minted when
    /// a client request enters the app HTTP server or a management request is forwarded off-node.
    /// The layers that consume it — each taking `min(own default, remaining)` — are: forward hops
    /// (share of remaining per attempt, wire-propagated so a receiver drops an abandoned request),
    /// entity owner-forwards, and remote stream read/publish ack waits, including the shared
    /// forward-publish retry ladder. The invocation-layer timeouts above ([InvocationTimeouts]:
    /// east-west slice invocation, 15s/20s) do NOT yet consume the budget — capping them needs
    /// budget propagation on `InvokeRequest`, recorded as follow-up work. Deadlock of stacked
    /// constants is what the budget removes: 02w measured 5s hops × 30s entity forwards × harness
    /// sweeps burning minutes per operation against a 30s client. Defaults sized under the
    /// integration harness's 30s curl cap (owner ruling 2026-08-24: 10s app / 10s management).
    ///
    /// `storedUploadTimeout` (#4766) replaces both `appTimeout` and `requestBudget` for a forwarded request whose body this
    /// node has already stored: the receiver's time covers reading that body. Its default and its most is
    /// [#MAX_STORED_UPLOAD_TIMEOUT].
    public record ForwardingTimeouts(TimeSpan retryDelay,
                                     int maxRetries,
                                     TimeSpan appTimeout,
                                     TimeSpan managementTimeout,
                                     TimeSpan requestBudget,
                                     TimeSpan managementRequestBudget,
                                     TimeSpan storedUploadTimeout) {
        /// The HTTP server's own response timeout, which answers a request 504 whether it is served locally or forwarded: a
        /// longer forward wait would have no effect. A test in `aether/node` holds the two equal.
        public static final TimeSpan MAX_STORED_UPLOAD_TIMEOUT = timeSpan(60).seconds();

        public static ForwardingTimeouts forwardingTimeouts() {
            return new ForwardingTimeouts(timeSpan(200).millis(),
                                          3,
                                          timeSpan(5).seconds(),
                                          timeSpan(5).seconds(),
                                          timeSpan(10).seconds(),
                                          timeSpan(10).seconds(),
                                          MAX_STORED_UPLOAD_TIMEOUT);
        }
    }

    /// `applyDeadline` and `applySchemaPauseMax` (R-4.1.7, #970) bound a blueprint apply that never resolves: `applyDeadline` is the
    /// unpaused time an open apply may wait for its slices before it reaches a terminal (ROLLED_BACK under ALL_OR_NOTHING, FAILED under
    /// BEST_EFFORT), and `applySchemaPauseMax` is the most time an open schema migration gate may pause that clock. Both are policy
    /// defaults, not measured values.
    public record DeploymentTimeouts(TimeSpan loading,
                                     TimeSpan activating,
                                     TimeSpan deactivating,
                                     TimeSpan unloading,
                                     TimeSpan activationChain,
                                     TimeSpan transitionRetryDelay,
                                     TimeSpan reconciliationInterval,
                                     int maxLifecycleRetries,
                                     TimeSpan applyDeadline,
                                     TimeSpan applySchemaPauseMax) {
        public static DeploymentTimeouts deploymentTimeouts() {
            return new DeploymentTimeouts(timeSpan(2).minutes(),
                                          timeSpan(1).minutes(),
                                          timeSpan(30).seconds(),
                                          timeSpan(2).minutes(),
                                          timeSpan(90).seconds(),
                                          timeSpan(2).seconds(),
                                          timeSpan(30).seconds(),
                                          60,
                                          timeSpan(15).minutes(),
                                          timeSpan(2).hours());
        }
    }

    /// `coreAbsence` and `communityAbsence` are the two halves of ONE mechanism (#590) and their
    /// ordering is a correctness invariant, not a tuning preference.
    ///
    /// The LEADER broadcasts a `ClusterSyncPing` to the whole cluster every `pingInterval` and every
    /// live node answers with a pong, so that one exchange carries liveness in BOTH directions. A node
    /// that has seen no term-accepted ping for `coreAbsence` fences itself locally; the core reads a member
    /// it has had no pong from for `communityAbsence` as absent. Re-placement does not wait for that window: a
    /// worker declared Dead has its slots held for [ClusterTimeouts#workerStopBound] and refilled after it
    /// (#3374). (The signal is the leader's broadcast, NOT `SpokesmanPingLoop`'s governor-targeted ping:
    /// that loop only activates once a spokesman role is assigned, and nothing currently assigns one.)
    ///
    /// **[ClusterTimeouts#workerStopBound] MUST be strictly less than `communityAbsence`** — checked by
    /// `ConfigValidator` via [ClusterTimeouts#absenceWindowsOrdered]. If the core re-placed a community's
    /// work before that community stopped serving it, both would be live on the same slices at once.
    /// Comparing `coreAbsence` alone is not enough (#3374): a fenced worker still notices late and drains.
    ///
    /// The defaults are multiples of the 1s `pingInterval`: 10s to fence, 17s to have stopped, 20s to be read as absent. `coreAbsence`
    /// has a second floor to clear — pings originate from the leader, so a leader election is a
    /// legitimate ping gap, and a value below worst-case election time dissolves healthy communities
    /// during a routine election.
    ///
    /// `offlineBufferCap` (#1996) is the longest ANY frame may be held in a peer's offline buffer while the peer is
    /// unreachable; nothing is held for ever. A request with a caller deadline (an invocation, a forward, a stream or
    /// replication request, a command forward) is dropped at the flush once that deadline has passed, and never held longer
    /// than this; every other frame (consensus, DHT, responses, a fire-and-forget invocation) is bounded by the cap alone.
    /// A policy default matching the longest caller wait the cluster ships with, not a measured value.
    public record ClusterTimeouts(TimeSpan hello,
                                  TimeSpan reconciliationInterval,
                                  TimeSpan pingInterval,
                                  TimeSpan channelProtection,
                                  TimeSpan coreAbsence,
                                  TimeSpan communityAbsence,
                                  TimeSpan offlineBufferCap) {
        /// How long a node that fenced itself on core absence waits for its requests in flight before it exits (#3374). Shorter than
        /// the default drain grace because the core may already be re-placing its slices; a request that runs longer is killed.
        /// A guess, not a measured value: `FullCutWorkerStopTest` logs the drain of an idle worker only, so it does not settle it; drain
        /// times under load would. [#workerStopBound] is the latest stop it leads to.
        public static final TimeSpan CORE_ABSENCE_DRAIN_GRACE = timeSpan(5).seconds();

        public static ClusterTimeouts clusterTimeouts() {
            return new ClusterTimeouts(timeSpan(5).seconds(),
                                       timeSpan(5).seconds(),
                                       timeSpan(1).seconds(),
                                       timeSpan(15).seconds(),
                                       timeSpan(10).seconds(),
                                       timeSpan(20).seconds(),
                                       timeSpan(30).seconds());
        }

        /// How long after a worker lost the core its fence fires at the latest (#3374): `coreAbsence`, the ping that was under way when the
        /// core went silent, and one tick of the detector that notices (it checks once per `pingInterval`).
        public TimeSpan latestFence() {
            return coreAbsence.plus(pingInterval)
                              .plus(pingInterval);
        }

        /// How long after a worker lost the core it may still run (#3374): [#latestFence] and the grace its drain gets. The one
        /// definition: the leader holds the slots of a worker declared Dead for this long, 17 s at the defaults. It bounds a process that
        /// runs; one paused for longer (a stopped VM) is outside it.
        public TimeSpan workerStopBound() {
            return latestFence().plus(CORE_ABSENCE_DRAIN_GRACE);
        }

        /// The #590 ordering invariant as a predicate, so the one comparison that matters lives beside
        /// the fields it relates. Reported as a validation error by `ConfigValidator` rather than
        /// enforced by a throwing factory: an operator-supplied value that is merely wrong belongs in
        /// the collected-errors report with every other config problem, not as an exception that hides
        /// the rest.
        public boolean absenceWindowsOrdered() {
            return workerStopBound().nanos() < communityAbsence.nanos();
        }

        /// Whether a worker the cores removed has fenced itself before a core accepts its connection again ([ReadmitGrace#FLOOR], #3374).
        /// If not, it hears a core in time, its fence never fires, and it can keep running beside its replacement long after the stop
        /// bound; only the quorum-loss fence may still stop it. Strictly less: equal deadlines race. Reported by `ConfigValidator`,
        /// like [#absenceWindowsOrdered].
        public boolean fencedBeforeReadmission() {
            return latestFence().nanos() < ReadmitGrace.FLOOR.nanos();
        }
    }

    public record ElectionTimeouts(TimeSpan baseDelay, TimeSpan perRankDelay, TimeSpan retryDelay) {
        public static ElectionTimeouts electionTimeouts() {
            return new ElectionTimeouts(timeSpan(2).seconds(), timeSpan(1).seconds(), timeSpan(500).millis());
        }
    }

    public record SwimTimeouts(TimeSpan period, TimeSpan probeTimeout, TimeSpan suspectTimeout) {
        public static SwimTimeouts swimTimeouts() {
            return new SwimTimeouts(timeSpan(1).seconds(), timeSpan(500).millis(), timeSpan(10).seconds());
        }
    }

    public record ObservabilityTimeouts(TimeSpan metricsSlidingWindow,
                                        TimeSpan eventLoopProbe,
                                        TimeSpan invocationCleanup) {
        public static ObservabilityTimeouts observabilityTimeouts() {
            return new ObservabilityTimeouts(timeSpan(2).hours(), timeSpan(100).millis(), timeSpan(60).seconds());
        }
    }

    public record DhtTimeouts(TimeSpan operation, TimeSpan antiEntropyInterval) {
        public static DhtTimeouts dhtTimeouts() {
            // operation=30s aligns with `DHTConfig.DEFAULT_TIMEOUT` (raised
            // from 10s to give the `/api/blueprints/deploy` chain — which
            // hits `dht.get` via BuiltinRepository — enough headroom during
            // cluster bootstrap + parallel-suite-load. See DHTConfig javadoc.
            return new DhtTimeouts(timeSpan(30).seconds(), timeSpan(30).seconds());
        }
    }

    /// #675: the three `auto_heal_*` keys are the operator surface of the three auto-heal timings the
    /// runtime reads (`AutoHealConfig`); `Main.resolveAutoHeal` carries them across. Their defaults ARE
    /// `AutoHealConfig`'s, so an absent key and `AutoHealConfig.DEFAULT` cannot disagree.
    public record ScalingTimeouts(TimeSpan autoHealStartupCooldown,
                                  TimeSpan autoHealProvisioningTimeout,
                                  TimeSpan autoHealSwimHintsTtl) {
        public static ScalingTimeouts scalingTimeouts() {
            return new ScalingTimeouts(AutoHealConfig.DEFAULT_STARTUP_COOLDOWN,
                                       AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT,
                                       AutoHealConfig.DEFAULT_SWIM_HINTS_TTL);
        }
    }

    /// #250: single tick interval driving BOTH `DemotionManager.demote()` and
    /// `StorageGarbageCollector.collectGarbage()` across every storage setup. One shared cadence is
    /// sufficient because each operation is already internally self-limiting regardless of how often
    /// it is ticked -- demotion only acts once a tier crosses its high watermark, GC only collects
    /// blocks already past their grace period -- so a conservative 5-minute tick costs nothing when
    /// neither is due. This is a maintenance cadence, not a request-path deadline, hence the wider
    /// scale than [ClusterTimeouts] / [DhtTimeouts].
    public record StorageMaintenanceTimeouts(TimeSpan interval) {
        public static StorageMaintenanceTimeouts storageMaintenanceTimeouts() {
            return new StorageMaintenanceTimeouts(timeSpan(5).minutes());
        }
    }
}
