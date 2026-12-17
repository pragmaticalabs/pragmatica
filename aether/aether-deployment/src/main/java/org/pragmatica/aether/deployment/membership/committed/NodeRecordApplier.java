// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The node's pure step for the committed record and ring view it watches (lane L4, part b): `(NodeSide, message) ->
/// NodeSide`, one method per node action of the model `CommittedMembership`, each carrying that action's fragment
/// verbatim. The quorum monitor that alone sets `procServing` is [QuorumServingRule]; the drain-side node actions are
/// `NodeDrainGate` (lane L4, part a).
///
/// What the code leaves out of each fragment, and why that removes no guarantee:
/// - `~procLinkCut[n]` and `m \in msgs` are the network: a cut link delivers nothing, so the step only ever runs on a
///   message that arrived;
/// - `m.type` is the method the message is routed to;
/// - `UNCHANGED` is the record copy: a component the step does not name keeps its value.
///
/// A refused message (a disabled action) returns the node unchanged.
public sealed interface NodeRecordApplier {
    /// The node-side variables of one node that lane L4b moves, as the code keeps them. Lane L4a keeps its own
    /// (`NodeDrainGate`); the slice that runs both (lane L9) owns the one copy of `procPushing`, `procExpiredSeq` and
    /// `procHasCopy`, which [#applyRecord] writes here because `NodeApplyRecord` writes them.
    ///
    /// - `self`, `ring`: the node `n` and its ring `RingOf(n)`, fixed for the NodeId.
    /// - `applied`: the record-applied variables ([AppliedRecord]).
    /// - `view`: the ring-view variables ([AppliedRingView]).
    /// - `quorum`: the quorum-monitor variables, `procServing` among them ([QuorumServingRule.Quorum]).
    record NodeSide(NodeId self,
                    RingId ring,
                    AppliedRecord applied,
                    AppliedRingView view,
                    QuorumServingRule.Quorum quorum) {
        public static NodeSide nodeSide(NodeId self,
                                        RingId ring,
                                        AppliedRecord applied,
                                        AppliedRingView view,
                                        QuorumServingRule.Quorum quorum) {
            return new NodeSide(self, ring, applied, view, quorum);
        }

        /// The model's `Init` for one node: no record applied, no ring view, not serving.
        public static NodeSide nodeSide(NodeId self, RingId ring) {
            return nodeSide(self,
                            ring,
                            AppliedRecord.appliedRecord(),
                            AppliedRingView.appliedRingView(),
                            QuorumServingRule.Quorum.quorum());
        }

        /// `procAlive[n] /\ ~procCrashed[n]`.
        public boolean running() {
            return applied.running();
        }

        public NodeSide withApplied(AppliedRecord newApplied) {
            return nodeSide(self, ring, newApplied, view, quorum);
        }

        public NodeSide withView(AppliedRingView newView) {
            return nodeSide(self, ring, applied, newView, quorum);
        }

        public NodeSide withQuorum(QuorumServingRule.Quorum newQuorum) {
            return nodeSide(self, ring, applied, view, newQuorum);
        }
    }

    /// The variables `NodeApplyRecord` writes: `procAlive`, `procCrashed`, `procBoot`, `procAppliedEp` (`ep`),
    /// `procPhase` (`phase`, absent for `"NONE"`), `procDrainSeq`, `procPushing`, `procExpiredSeq`, `procHasCopy`.
    record AppliedRecord(boolean alive,
                         boolean crashed,
                         long boot,
                         long ep,
                         Option<NodePhase> phase,
                         long drainSeq,
                         boolean pushing,
                         long expiredSeq,
                         boolean hasCopy) {
        public static AppliedRecord appliedRecord(boolean alive,
                                                  boolean crashed,
                                                  long boot,
                                                  long ep,
                                                  Option<NodePhase> phase,
                                                  long drainSeq,
                                                  boolean pushing,
                                                  long expiredSeq,
                                                  boolean hasCopy) {
            return new AppliedRecord(alive, crashed, boot, ep, phase, drainSeq, pushing, expiredSeq, hasCopy);
        }

        /// The model's `Init`: no record applied.
        public static AppliedRecord appliedRecord() {
            return appliedRecord(false, false, 0, 0, none(), 0, false, 0, false);
        }

        /// `procAlive[n] /\ ~procCrashed[n]`: the process runs the node actions.
        public boolean running() {
            return alive && !crashed;
        }

        /// `procPhase[n] \in {"ACTIVE", "DRAINING"}`: the phases a node may serve in.
        public boolean servePhase() {
            return phase.filter(NodePhase::isVoter)
                        .isPresent();
        }

        /// The `LET ... IN` of `NodeApplyRecord` on these variables: the record's values and the process flags it
        /// implies.
        public AppliedRecord applying(NodeRecord record) {
            var newLiveLife = isNewLife(this, record) && isLive(record.phase());
            var departed = isDeparted(record.phase());

            return appliedRecord(isLive(record.phase()) || !departed && alive,
                                 !newLiveLife && crashed,
                                 record.boot(),
                                 record.ep(),
                                 some(record.phase()),
                                 record.drainSeq(),
                                 !(departed || newLiveLife) && pushing,
                                 newLiveLife
                                 ? 0
                                 : expiredSeq,
                                 !releasesCopy(record, departed) && hasCopy);
        }
    }

    /// The variables `NodeApplyRingView` writes: `procRingEpoch`, `procWriteView`, `procReadView`.
    record AppliedRingView(long ringEpoch, Set<NodeId> writeView, Set<NodeId> readView) {
        public AppliedRingView {
            writeView = Set.copyOf(writeView);
            readView = Set.copyOf(readView);
        }

        public static AppliedRingView appliedRingView(long ringEpoch, Set<NodeId> writeView, Set<NodeId> readView) {
            return new AppliedRingView(ringEpoch, writeView, readView);
        }

        /// The model's `Init`: no ring view applied.
        public static AppliedRingView appliedRingView() {
            return appliedRingView(0, Set.of(), Set.of());
        }
    }

    /// Apply the latest committed record of this node. Latest-only: a record no newer than the applied one is refused,
    /// so an older record delivered after a newer one never rolls the node back. The apply never sets `procServing`
    /// (N-3: a `RecordUpdate` carries no quorum proof); it only clears it outside the serve phases.
    ///
    /// ```tla CommittedMembership:NodeApplyRecord
    /// \* SIDE: node
    /// NodeApplyRecord(n, m) ==
    ///     \* N-3: RecordUpdate carries NO quorum proof; NodeApplyRecord NEVER sets procServing := TRUE.
    ///     \* N-1(b): an active old life with m.boot > procBoot[n] must halt via NodeHaltSupersededLife first.
    ///     /\ ~procLinkCut[n]
    ///     /\ m \in msgs
    ///     /\ m.type = "RecordUpdate"
    ///     /\ m.to = n
    ///     /\ m.ep > procAppliedEp[n]
    ///     /\ ~(procAlive[n] /\ procBoot[n] > 0 /\ m.boot > procBoot[n])
    ///     /\ (~procCrashed[n] \/ (m.phase \in LivePhases /\ m.boot > procBoot[n]))
    ///     /\ LET livePhase == m.phase \in LivePhases
    ///            servePhase == m.phase \in {"ACTIVE", "DRAINING"}
    ///            departed == m.phase \in {"DEPARTED", "TERMINATED", "FREED"}
    ///            newLife == m.boot > procBoot[n]
    ///        IN
    ///        /\ procAppliedEp'  = [procAppliedEp EXCEPT ![n] = m.ep]
    ///        /\ procPhase'      = [procPhase EXCEPT ![n] = m.phase]
    ///        /\ procBoot'       = [procBoot EXCEPT ![n] = m.boot]
    ///        /\ procDrainSeq'   = [procDrainSeq EXCEPT ![n] = m.drainSeq]
    ///        /\ procCrashed'    = [procCrashed EXCEPT ![n] = IF newLife /\ livePhase THEN FALSE ELSE @]
    ///        \* M-1(ii): activate process on first applied live phase (even if already DRAINING)
    ///        /\ procAlive'      = [procAlive EXCEPT ![n] = IF livePhase THEN TRUE
    ///                                                      ELSE IF departed THEN FALSE ELSE @]
    ///        /\ procServing'    = [procServing EXCEPT ![n] = IF ~servePhase THEN FALSE ELSE @]
    ///        /\ procPushing'    = [procPushing EXCEPT ![n] = IF departed \/ (newLife /\ livePhase) THEN FALSE ELSE @]
    ///        /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = IF newLife /\ livePhase THEN 0 ELSE @]
    ///        \* Only SAFE_HALT authorizes releasing local volume; AT_RISK retains volume until crash/reap
    ///        /\ procHasCopy'    = [procHasCopy EXCEPT ![n] = IF departed /\ m.drainOutcome = "SAFE_HALT"
    ///                                                        THEN FALSE ELSE @]
    ///        /\ UNCHANGED <<genesisVotes, procLinkCut, procRingEpoch, procWriteView, procReadView,
    ///                       procAcceptedSeq, ringHadCopy, crashDroppedCopy,
    ///                       procLastBallotSlot, procObservedVoters, procObservedBallots,
    ///                       procNoProgressTicks, msgs>>
    ///        /\ UNCHANGED leaderVars
    /// ```
    static NodeSide applyRecord(NodeSide node, Effect.RecordUpdate update) {
        return accepts(node, update)
               ? applied(node, update.record())
               : node;
    }

    /// The guard of `NodeApplyRecord`: addressed to this node, newer than the applied record, not a newer life over a
    /// running one (that life halts first, `NodeHaltSupersededLife`), and on a crashed process only a new live life.
    static boolean accepts(NodeSide node, Effect.RecordUpdate update) {
        var applied = node.applied();
        var record = update.record();

        return update.node()
                     .equals(node.self())
               && isLatest(applied, record)
               && !supersedesRunningLife(applied, record)
               && (!applied.crashed() || isLive(record.phase()) && isNewLife(applied, record));
    }

    /// `m.ep > procAppliedEp[n]`: the ONE enforcer of latest-only apply.
    static boolean isLatest(AppliedRecord applied, NodeRecord record) {
        return record.ep() > applied.ep();
    }

    /// `procAlive[n] /\ procBoot[n] > 0 /\ m.boot > procBoot[n]` (N-1(b)).
    static boolean supersedesRunningLife(AppliedRecord applied, NodeRecord record) {
        return applied.alive()
               && applied.boot() > 0
               && isNewLife(applied, record);
    }

    static boolean isNewLife(AppliedRecord applied, NodeRecord record) {
        return record.boot() > applied.boot();
    }

    /// `LivePhases`.
    static boolean isLive(NodePhase phase) {
        return phase == NodePhase.ADMITTED || phase.isVoter();
    }

    /// `{"DEPARTED", "TERMINATED", "FREED"}`.
    static boolean isDeparted(NodePhase phase) {
        return phase == NodePhase.DEPARTED || phase == NodePhase.TERMINATED || phase == NodePhase.FREED;
    }

    /// `NodeApplyRecord` once enabled: the record-applied variables take the record ([AppliedRecord#applying]), and
    /// `procServing` is cleared outside the serve phases, never set.
    static NodeSide applied(NodeSide node, NodeRecord record) {
        return node.withApplied(node.applied().applying(record))
                   .withQuorum(node.quorum().haltedUnless(record.phase().isVoter()));
    }

    /// Only SAFE_HALT authorizes releasing the local volume; AT_RISK retains it until crash or reap.
    static boolean releasesCopy(NodeRecord record, boolean departed) {
        return departed && record.drainOutcome() == DrainOutcome.SAFE_HALT;
    }

    /// Apply the committed ring view of this node's ring, latest-only. The node keeps the read view exactly as committed,
    /// DRAINING copy holders included (M-4): the write view is the ACTIVE members only, and a read view narrowed to it
    /// would drop a draining node that still holds a copy.
    ///
    /// ```tla CommittedMembership:NodeApplyRingView
    /// \* SIDE: node
    /// NodeApplyRingView(n, m) ==
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]              \* L-1: partition guard on ring view apply
    ///     /\ m \in msgs
    ///     /\ m.type = "RingViewUpdate"
    ///     /\ m.ring = RingOf(n)
    ///     /\ m.ringEp > procRingEpoch[n]  \* Monotonic catch-up jump
    ///     /\ procRingEpoch' = [procRingEpoch EXCEPT ![n] = m.ringEp]
    ///     /\ procWriteView' = [procWriteView EXCEPT ![n] = m.writeView]
    ///     /\ procReadView'  = [procReadView EXCEPT ![n] = m.readView]
    ///     /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
    ///                    procAppliedEp, procPhase, procDrainSeq, procPushing, procExpiredSeq,
    ///                    procAcceptedSeq, procHasCopy, ringHadCopy, crashDroppedCopy,
    ///                    procLastBallotSlot, procObservedVoters, procObservedBallots,
    ///                    procNoProgressTicks, msgs>>
    ///     /\ UNCHANGED leaderVars
    /// ```
    static NodeSide ringView(NodeSide node, Effect.RingViewUpdate update) {
        return acceptsView(node, update)
               ? node.withView(committedView(update))
               : node;
    }

    /// The guard of `NodeApplyRingView`: a running node, its own ring, a ring epoch newer than the applied one.
    static boolean acceptsView(NodeSide node, Effect.RingViewUpdate update) {
        var view = node.view();

        return node.running()
               && update.ring()
                        .equals(node.ring())
               && update.ringEpoch() > view.ringEpoch();
    }

    /// The ONE enforcer of CopyHolderInCommittedReadView on the node: both views exactly as committed.
    static AppliedRingView committedView(Effect.RingViewUpdate update) {
        return AppliedRingView.appliedRingView(update.ringEpoch(), update.writeView(), update.readView());
    }

    /// The `NodeReady` an ADMITTED running node reports: its boot token and the record epoch it applied. The model's
    /// `req \notin msgs` deduplicates the send; the code may resend, and the leader consumes a duplicate as invalid once
    /// the record has moved on (`LeaderHandleNodeReady`).
    ///
    /// ```tla CommittedMembership:NodeSendNodeReady
    /// \* SIDE: node
    /// NodeSendNodeReady(n) ==
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]
    ///     /\ procPhase[n] = "ADMITTED"
    ///     /\ LET req == [type |-> "NodeReady", from |-> n, boot |-> procBoot[n], ep |-> procAppliedEp[n]]
    ///        IN
    ///        /\ req \notin msgs
    ///        /\ msgs' = msgs \cup {req}
    ///        /\ UNCHANGED nodeVars
    ///        /\ UNCHANGED leaderVars
    /// ```
    static Option<Input.NodeReady> nodeReady(NodeSide node) {
        var applied = node.applied();

        return applied.phase()
                      .filter(NodePhase.ADMITTED::equals)
                      .filter(_ -> applied.running())
                      .map(_ -> Input.NodeReady.nodeReady(node.self(),
                                                          applied.boot(),
                                                          applied.ep()));
    }

    record unused() implements NodeRecordApplier {}
}
