// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;

import org.pragmatica.consensus.NodeId;


/// The leader's pure membership step for join and departure (lane L3a): `(MembershipState, Input) -> (MembershipState,
/// List<Effect>)`, one method per leader action of the model `CommittedMembership`, each carrying that action's fragment
/// verbatim. The drain actions are lane L3b (package-info, `PENDING-CODE L3b`).
///
/// What the code leaves out of each fragment, and why that removes no guarantee:
/// - model bounds (`MaxEpoch`, `MaxTerm`, `MaxBoot`, `MaxSlot`) bound the state space only and have no code;
/// - config switches (`AllowUnplanned`, `AllowLinkCut`, `AllowLeaderChange`, `AllowReplace`, `GenesisMode`) select which
///   behaviours a config explores and have no code;
/// - `msgs \ {m}` (consuming the input) is the step itself;
/// - `nextBoot` is replaced by the boot token the admitted process offers (see [Input.AdmitStatic]).
///
/// A refused input (a disabled action, or the model's `IF ~valid` branch) returns the state unchanged with no effects.
public sealed interface NodeLifecycle {
    /// One step: the input goes to the one action that consumes it.
    static Transition step(MembershipState state, Input input) {
        return switch (input) {
            case Input.AdmitStatic admit -> admitStatic(state, admit);
            case Input.NodeReady ready -> handleNodeReady(state, ready);
            case Input.JoinTimeout timeout -> admittedJoinTimeout(state, timeout);
            case Input.UnplannedDepart depart -> commitUnplannedDepart(state, depart);
            case Input.PeerDead dead -> handlePeerDead(state, dead);
            case Input.Failover failover -> failover(state, failover);
            case Input.HeartbeatTick _ -> broadcastHeartbeat(state);
        };
    }

    /// `∅ -> ADMITTED` for a static seed. The guard is the ONE enforcer of amendment A-2 (a NodeId is never reused): a
    /// NodeId with a committed record in ANY phase, FREED included, is refused. FREED is a tombstone and is never deleted,
    /// so this is the model's `rec[n].phase = "NONE"` exactly, and `LeaderRejoinFreed` has no code.
    ///
    /// ```tla CommittedMembership:LeaderAdmitStatic
    /// \* SIDE: leader
    /// LeaderAdmitStatic(n) ==
    ///     /\ GenesisMode = "any"
    ///     /\ ~AllowReplace
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "NONE"
    ///     /\ nextBoot[n] <= MaxBoot
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET b == nextBoot[n]
    ///            newR == [rec[n] EXCEPT !.phase = "ADMITTED", !.ep = @ + 1, !.term = leaderTerm, !.boot = b]
    ///            newRec == [rec EXCEPT ![n] = newR]
    ///        IN
    ///        /\ rec'        = newRec
    ///        /\ nextBoot'   = [nextBoot EXCEPT ![n] = b + 1]
    ///        /\ leaderPins' = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
    ///        /\ msgs'       = PutRecordUpdate(msgs, n, newR)
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
    ///                       leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
    ///                       nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist, committedSlot,
    ///                       providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition admitStatic(MembershipState state, Input.AdmitStatic admit) {
        return state.leaderReady() && state.recordOf(admit.node())
                                           .isEmpty()
               ? admitted(state, admit)
               : Transition.unchanged(state);
    }

    /// `ADMITTED -> ACTIVE` on a valid `NodeReady`; an invalid one is consumed and changes nothing.
    ///
    /// ```tla CommittedMembership:LeaderHandleNodeReady
    /// \* SIDE: leader
    /// LeaderHandleNodeReady(m) ==
    ///     /\ LeaderReady
    ///     /\ m \in msgs
    ///     /\ m.type = "NodeReady"
    ///     /\ LET n == m.from
    ///            r == RingOf(n)
    ///            valid == /\ rec[n].phase = "ADMITTED"
    ///                     /\ rec[n].boot = m.boot
    ///                     /\ rec[n].ep = m.ep
    ///                     /\ rec[n].ep < MaxEpoch
    ///        IN
    ///        IF ~valid THEN
    ///            /\ msgs' = msgs \ {m}
    ///            /\ UNCHANGED leaderVars
    ///            /\ UNCHANGED nodeVars
    ///        ELSE
    ///            LET newR == [rec[n] EXCEPT !.phase = "ACTIVE", !.ep = @ + 1, !.term = leaderTerm]
    ///                newRec == [rec EXCEPT ![n] = newR]
    ///                newREp == ringEpoch[r] + 1
    ///                wV == WriteViewOf(newRec, r)
    ///                rV == ReadViewOf(newRec, r)
    ///                m1 == PutRecordUpdate(msgs \ {m}, n, newR)
    ///                m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///            IN
    ///            /\ rec'           = newRec
    ///            /\ leaderPins'    = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
    ///            /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///            /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///            /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///            /\ msgs'          = m2
    ///            /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
    ///                           leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
    ///                           nextBoot, nextDrainSeq, committedSlot,
    ///                           providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///            /\ UNCHANGED nodeVars
    /// ```
    static Transition handleNodeReady(MembershipState state, Input.NodeReady ready) {
        return state.recordOf(ready.from())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> isCurrentAdmittedLife(record, ready))
                    .map(record -> activated(state,
                                             ready.from(),
                                             record))
                    .or(() -> Transition.unchanged(state));
    }

    /// The model's `valid` of `LeaderHandleNodeReady`: the ONE enforcer of DepartedNeverResurrects on this path. A
    /// `NodeReady` activates only the admitted life it was sent for: phase ADMITTED, the record's boot token and the
    /// record epoch the node applied. A report sent before the record moved on (a DEPARTED record, a newer epoch) is
    /// refused.
    static boolean isCurrentAdmittedLife(NodeRecord record, Input.NodeReady ready) {
        return record.phase() == NodePhase.ADMITTED
               && record.boot() == ready.boot()
               && record.ep() == ready.ep();
    }

    /// `ADMITTED -> DEPARTED(NONE_NEVER_JOINED)` when `join_timeout` elapses, with the lease removal and the owned-effect
    /// clear in the same commit.
    ///
    /// ```tla CommittedMembership:LeaderAdmittedJoinTimeout
    /// \* SIDE: leader
    /// LeaderAdmittedJoinTimeout(n) ==
    ///     /\ AllowUnplanned
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "ADMITTED"
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET newR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1, !.term = leaderTerm,
    ///                                   !.drainOutcome = "NONE_NEVER_JOINED"]
    ///            newRec == [rec EXCEPT ![n] = newR]
    ///            newDead == deadLives \cup {<<n, rec[n].boot>>}
    ///        IN
    ///        /\ rec'        = newRec
    ///        /\ deadLives'  = newDead
    ///        /\ nodeLease'  = [nodeLease EXCEPT ![n] = FALSE]
    ///        /\ kvOwned'    = [kvOwned EXCEPT ![n] = FALSE]
    ///        /\ leaderPins' = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, newDead, ringFenceHolder)]
    ///        /\ msgs'       = PutRecordUpdate(msgs, n, newR)
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
    ///                       leader, leaderTerm, ringFenceHolder, stagedTx,
    ///                       nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
    ///                       committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition admittedJoinTimeout(MembershipState state, Input.JoinTimeout timeout) {
        return state.recordOf(timeout.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.ADMITTED)
                    .map(record -> neverJoined(state,
                                               timeout.node(),
                                               record))
                    .or(() -> Transition.unchanged(state));
    }

    /// `ACTIVE -> DEPARTED(NONE_UNPLANNED_FAILURE)` on a confirmed failure or a forced eviction: the life joins the dead
    /// lives and the at-risk lives, the ring epoch moves, and the lease and owned effects go in the same commit.
    ///
    /// ```tla CommittedMembership:LeaderCommitUnplannedDepart
    /// \* SIDE: leader
    /// LeaderCommitUnplannedDepart(n) ==
    ///     /\ AllowUnplanned
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "ACTIVE"
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET r == RingOf(n)
    ///            depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
    ///                                   !.term = leaderTerm, !.drainSeq = 0,
    ///                                   !.drainOutcome = "NONE_UNPLANNED_FAILURE",
    ///                                   !.atRiskLives = @ \cup {rec[n].boot}]
    ///            newRec == [rec EXCEPT ![n] = depR]
    ///            newDead == deadLives \cup {<<n, rec[n].boot>>}
    ///            newREp == ringEpoch[r] + 1
    ///            wV == WriteViewOf(newRec, r)
    ///            rV == ReadViewOf(newRec, r)
    ///            m1 == PutRecordUpdate(msgs, n, depR)
    ///            m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///        IN
    ///        /\ rec'           = newRec
    ///        /\ deadLives'     = newDead
    ///        /\ nodeLease'     = [nodeLease EXCEPT ![n] = FALSE]
    ///        /\ kvOwned'       = [kvOwned EXCEPT ![n] = FALSE]
    ///        /\ leaderPins'    = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, newDead, ringFenceHolder)]
    ///        /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///        /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///        /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///        /\ msgs'          = m2
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
    ///                       leader, leaderTerm, ringFenceHolder, stagedTx,
    ///                       nextBoot, nextDrainSeq, committedSlot,
    ///                       providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition commitUnplannedDepart(MembershipState state, Input.UnplannedDepart depart) {
        return state.recordOf(depart.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.ACTIVE)
                    .map(record -> departedUnplanned(state,
                                                     depart.node(),
                                                     record))
                    .or(() -> Transition.unchanged(state));
    }

    /// A dead life clears its command at once (CTO INV-P F2): the commanded set is recomputed whole with the life dead.
    ///
    /// ```tla CommittedMembership:LeaderHandlePeerDead
    /// \* SIDE: leader
    /// LeaderHandlePeerDead(m) ==
    ///     /\ LeaderReady
    ///     /\ m \in msgs
    ///     /\ m.type = "PeerDeadNotice"
    ///     \* CTO INV-P F2: DEAD edge clears dead life immediately via whole-set projection
    ///     /\ LET newDead == deadLives \cup {<<m.node, m.boot>>}
    ///        IN
    ///        /\ deadLives'  = newDead
    ///        /\ leaderPins' = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(rec, newDead, ringFenceHolder)]
    ///        /\ msgs'       = msgs \ {m}
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec,
    ///                       leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
    ///                       nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
    ///                       committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition handlePeerDead(MembershipState state, Input.PeerDead dead) {
        return state.leaderReady()
               ? Transition.transition(state.withDeadLife(Life.life(dead.node(), dead.boot())).withProjectedPins(),
                                       List.of())
               : Transition.unchanged(state);
    }

    /// Leadership moves to another voter; the new leader's commanded set is recomputed whole from the committed records
    /// and dead lives (CTO INV-P F1), never inherited.
    ///
    /// ```tla CommittedMembership:LeaderFailover
    /// \* SIDE: leader
    /// LeaderFailover(newL) ==
    ///     /\ AllowLeaderChange
    ///     /\ LeaderReady
    ///     /\ newL \in CommittedVoters(rec)
    ///     /\ newL # leader
    ///     /\ leaderTerm < MaxTerm
    ///     \* CTO INV-P F1: activation recomputes whole pin set for newL from (rec, deadLives)
    ///     /\ LET newPins == ProjectAllCommanded(rec, deadLives, ringFenceHolder)
    ///        IN
    ///        /\ leader'     = newL
    ///        /\ leaderTerm' = leaderTerm + 1
    ///        /\ leaderPins' = [leaderPins EXCEPT ![newL] = newPins]
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
    ///                       ringFenceHolder, stagedTx, nodeLease, kvOwned, nextBoot, nextDrainSeq,
    ///                       ringEpoch, ringWriteHist, ringReadHist, committedSlot,
    ///                       providerKeys, effectiveCreates, providerLive, replicaReported, msgs>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition failover(MembershipState state, Input.Failover failover) {
        return state.leaderReady() && isOtherVoter(state, failover.newLeader())
               ? Transition.transition(state.withLeader(failover.newLeader(),
                                                        state.leaderTerm() + 1)
                                            .withProjectedPins(),
                                       List.of())
               : Transition.unchanged(state);
    }

    /// A heartbeat for the next slot, whose ballots are the committed voters.
    ///
    /// ```tla CommittedMembership:LeaderBroadcastHeartbeat
    /// \* SIDE: leader
    /// LeaderBroadcastHeartbeat ==
    ///     /\ AllowLinkCut
    ///     /\ LeaderReady
    ///     /\ committedSlot < MaxSlot
    ///     /\ LET voters == CommittedVoters(rec)
    ///            newSlot == committedSlot + 1
    ///        IN
    ///        /\ committedSlot' = newSlot
    ///        /\ msgs'          = PutHeartbeat(msgs, newSlot, voters, voters, FALSE)
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
    ///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
    ///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
    ///                       ringWriteHist, ringReadHist,
    ///                       providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition broadcastHeartbeat(MembershipState state) {
        return state.leaderReady()
               ? heartbeat(state, state.committedSlot() + 1)
               : Transition.unchanged(state);
    }

    private static Transition admitted(MembershipState state, Input.AdmitStatic admit) {
        var record = NodeRecord.admitted(admit.boot(), admit.ring(), state.leaderTerm());

        return Transition.transition(state.withRecord(admit.node(), record).withProjectedPins(),
                                     List.of(Effect.RecordUpdate.recordUpdate(admit.node(), record)));
    }

    private static Transition activated(MembershipState state, NodeId node, NodeRecord record) {
        var active = record.activated(state.leaderTerm());
        var next = state.withRecord(node, active).withRingEpochBumped(record.ring()).withProjectedPins();

        return Transition.transition(next,
                                     List.of(Effect.RecordUpdate.recordUpdate(node, active),
                                             ringView(next, record.ring())));
    }

    private static Transition neverJoined(MembershipState state, NodeId node, NodeRecord record) {
        var departed = record.neverJoined(state.leaderTerm());
        var next = state.withRecord(node, departed).withDeadLife(Life.life(node, record.boot())).withProjectedPins();

        return Transition.transition(next,
                                     List.of(Effect.RecordUpdate.recordUpdate(node, departed),
                                             Effect.RemoveNodeLease.removeNodeLease(node),
                                             Effect.ClearOwnedEffects.clearOwnedEffects(node)));
    }

    private static Transition departedUnplanned(MembershipState state, NodeId node, NodeRecord record) {
        var departed = record.departedUnplanned(state.leaderTerm());
        var next = state.withRecord(node, departed)
                        .withDeadLife(Life.life(node,
                                                record.boot()))
                        .withRingEpochBumped(record.ring())
                        .withProjectedPins();

        return Transition.transition(next,
                                     List.of(Effect.RecordUpdate.recordUpdate(node, departed),
                                             ringView(next, record.ring()),
                                             Effect.RemoveNodeLease.removeNodeLease(node),
                                             Effect.ClearOwnedEffects.clearOwnedEffects(node)));
    }

    private static Transition heartbeat(MembershipState state, long slot) {
        return Transition.transition(state.withCommittedSlot(slot),
                                     List.of(Effect.Heartbeat.heartbeat(slot, state.committedVoters())));
    }

    /// `PutRingViewUpdate(m1, r, newREp, WriteViewOf(newRec, r), ReadViewOf(newRec, r))`, read from the next state.
    private static Effect ringView(MembershipState next, RingId ring) {
        return Effect.RingViewUpdate.ringViewUpdate(ring,
                                                    next.ringEpochOf(ring),
                                                    next.writeView(ring),
                                                    next.readView(ring));
    }

    /// `newL \in CommittedVoters(rec) /\ newL # leader`.
    private static boolean isOtherVoter(MembershipState state, NodeId candidate) {
        return state.committedVoters()
                    .contains(candidate) && state.leader()
                                                 .filter(candidate::equals)
                                                 .isEmpty();
    }

    record unused() implements NodeLifecycle {}
}
