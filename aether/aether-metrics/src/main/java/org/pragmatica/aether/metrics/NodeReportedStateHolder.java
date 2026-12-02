// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.pragmatica.lang.Contract;


/// Node-local holder for the node's self-reported readiness state
/// (membership-architecture-v2-spec §7.5.1). Owned per-node (NOT leader-only). The
/// node ANDs its own local conditions and reports a single [NodeReportedState] on
/// every outgoing pong; `ClusterSyncCollector.buildPong` reads [current] and stamps
/// the value onto `ClusterSyncPong.lifecycleState` (repurposed per §7.5.3).
///
/// State is recomputed on every read of [current] from one LIVE input and three latched flags:
/// - **consensus-active** — a LIVE LEVEL signal sampled on every [current] call via the
///   injected `consensusActiveLevel` supplier (wired to `RabiaEngine::isActive`, the SAME
///   accessor leader election uses as its `consensusReadySupplier`). This replaces the former
///   edge-cached flag, which desynced when a `ConsensusPassive` edge was not followed by a
///   fresh `ConsensusActive` edge (the CAS quorum edge `false→true` does not re-fire while
///   quorum is already established) — leaving a healthy in-quorum node stuck reporting
///   `SYNCING`. Sampling the level every pong self-heals: a catching-up node reports `SYNCING`
///   (RabiaEngine `isActive` returns false during `Syncing`) and flips to `READY` on the next
///   pong once active.
/// - **subsystems-ready** — latched by [onSubsystemsReady] once local subsystems are up.
/// - **draining** — a sticky flag set by [onDrainStarted]; once draining the node
///   stays [NodeReportedState#DRAINING] (drain is uninterruptible per spec I9).
/// - **settled** — a sticky flag set by [onPushSettled], which `DrainProcedure` calls when the departure push
///   settles, and from no other path. Once settled the node reports [NodeReportedState#SETTLED].
///
/// Resulting state: [NodeReportedState#SETTLED] if settled, else [NodeReportedState#DRAINING] if draining,
/// else [NodeReportedState#READY]
/// if BOTH consensus-active (live) and subsystems-ready, else [NodeReportedState#SYNCING].
/// Starts in [NodeReportedState#SYNCING] (consensus-active level false at construction).
///
/// The three latched flags are held in a single [AtomicReference] over an immutable snapshot
/// updated with a CAS loop; the consensus-active level is read directly from the supplier.
/// Latch methods are idempotent.
@Contract
public interface NodeReportedStateHolder {
    /// Read the current node-reported state. Invoked by `ClusterSyncCollector` when
    /// building outgoing pongs. Samples the live consensus-active level on each call.
    NodeReportedState current();

    /// Local subsystems are up. Combined with a live consensus-active level this promotes the
    /// node to `READY`.
    @Contract
    void onSubsystemsReady();

    /// The node has entered the §8 drain procedure. Sticky: once set the node stays
    /// `DRAINING` regardless of subsequent consensus level / subsystem state (I9).
    @Contract
    void onDrainStarted();

    /// The departure push has settled (acks in, or its bounded window ended). Sticky: the node reports
    /// `SETTLED` from here on. Called only by `DrainProcedure`'s push-settled step.
    @Contract
    void onPushSettled();

    /// Default in-memory holder backed by an [AtomicReference] of an immutable latch snapshot.
    /// `consensusActiveLevel` is a LIVE level signal sampled on each [current] call (wire it to
    /// `RabiaEngine::isActive`). Starts in [NodeReportedState#SYNCING].
    static NodeReportedStateHolder nodeReportedStateHolder(BooleanSupplier consensusActiveLevel) {
        return new AtomicNodeReportedStateHolder(consensusActiveLevel);
    }

    final class AtomicNodeReportedStateHolder implements NodeReportedStateHolder {
        private final BooleanSupplier consensusActiveLevel;
        private final AtomicReference<Latches> latches = new AtomicReference<>(Latches.INITIAL);

        private AtomicNodeReportedStateHolder(BooleanSupplier consensusActiveLevel) {
            this.consensusActiveLevel = consensusActiveLevel;
        }

        @Override
        public NodeReportedState current() {
            return latches.get()
                          .toState(consensusActiveLevel.getAsBoolean());
        }

        @Override
        @Contract
        public void onSubsystemsReady() {
            latches.updateAndGet(Latches::withSubsystemsReady);
        }

        @Override
        @Contract
        public void onDrainStarted() {
            latches.updateAndGet(Latches::withDraining);
        }

        @Override
        @Contract
        public void onPushSettled() {
            latches.updateAndGet(Latches::withSettled);
        }

        private record Latches(boolean subsystemsReady, boolean draining, boolean settled) {
            private static final Latches INITIAL = new Latches(false, false, false);

            private NodeReportedState toState(boolean consensusActive) {
                return settled
                       ? NodeReportedState.SETTLED
                       : draining
                         ? NodeReportedState.DRAINING
                         : consensusActive && subsystemsReady
                           ? NodeReportedState.READY
                           : NodeReportedState.SYNCING;
            }

            private Latches withSubsystemsReady() {
                return new Latches(true, draining, settled);
            }

            private Latches withDraining() {
                return new Latches(subsystemsReady, true, settled);
            }

            private Latches withSettled() {
                return new Latches(subsystemsReady, draining, true);
            }
        }
    }
}
