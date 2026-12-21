// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The leader's pure membership step: `(MembershipState, Input) -> (MembershipState, List<Effect>)`, one method per
/// leader action of the model `CommittedMembership`, each carrying that action's fragment verbatim. Join and departure
/// are lane L3a; the drain actions (request, replacement, cancel, report, head timeout, post-lease promotion, queued
/// failure, replica ready, and the replacement election) are lane L3b. `MembershipSlice` commits their records and
/// per-ring state (lane L5b2); no production path routes a drain input until lanes L6b/L7.
///
/// What the code leaves out of each fragment, and why that removes no guarantee:
/// - model bounds (`MaxEpoch`, `MaxTerm`, `MaxBoot`, `MaxSlot`, `MaxDrainSeq`) bound the state space only and have no
///   code; this includes the M-6 conjunct `IF nextH = 0 THEN TRUE ELSE ...ep < MaxEpoch`, which is a `MaxEpoch` bound;
/// - config switches (`AllowUnplanned`, `AllowLinkCut`, `AllowLeaderChange`, `AllowReplace`, `AllowDrain`,
///   `AllowCancel`, `AllowTimeout`, `GenesisMode`) select which behaviours a config explores and have no code;
/// - `msgs \ {m}` (consuming the input) is the step itself;
/// - `nextBoot` is replaced by the boot token the admitted process offers (see [Input.AdmitStatic]).
///
/// A refused input (a disabled action, or the model's `IF ~valid` branch) returns the state unchanged with no effects.
public sealed interface NodeLifecycle {
    /// One step: the input goes to the one action that consumes it.
    static Transition step(MembershipState state, Input input) {
        return switch (input) {
            case Input.GenesisAttempt attempt -> genesisAttempt(state, attempt);
            case Input.AdmitStatic admit -> admitStatic(state, admit);
            case Input.NodeReady ready -> handleNodeReady(state, ready);
            case Input.JoinTimeout timeout -> admittedJoinTimeout(state, timeout);
            case Input.UnplannedDepart depart -> commitUnplannedDepart(state, depart);
            case Input.PeerDead dead -> handlePeerDead(state, dead);
            case Input.Failover failover -> failover(state, failover);
            case Input.HeartbeatTick _ -> broadcastHeartbeat(state);
            case Input.RequestDrain request -> requestDrain(state, request);
            case Input.StartReplacementDrain replace -> startReplacementDrain(state, replace);
            case Input.CancelQueuedDrain cancel -> cancelQueuedDrain(state, cancel);
            case Input.DrainReport report -> handleDrainReport(state, report);
            case Input.DrainHeadTimeout timeout -> drainHeadTimeout(state, timeout);
            case Input.LeaseWindowElapsed elapsed -> promoteAfterLeaseExpiry(state, elapsed);
            case Input.QueuedDrainFail fail -> queuedDrainFail(state, fail);
            case Input.ReplicaReadyReport ready -> handleReplicaReady(state, ready);
            case Input.ElectReplacement elect -> electReplacement(state, elect);
        };
    }

    /// `∅ -> ACTIVE` for every member of the Rabia epoch-0 roster at once: `LeaderGenesisAttempt(agreeSet)` in
    /// `GenesisMode = "full"` (`agreeSet = Nodes`; C-W1-GENESIS, #4268). The fragment stays in the package documentation with
    /// `NodeVoteGenesis`, which is Rabia's own epoch-0 install and has no code here (no message, no KV write).
    ///
    /// The step is enabled by three gates, each false gate a stutter that a later attempt retries (`GenesisEventuallyCommits`:
    /// the caller attempts on every activation and every tick):
    /// - (a) [#holdsLeaderValue]: the attempting node holds the committed `LeaderValue`;
    /// - (c) [#isRabiaEpochZero]: the installed Rabia configuration the roster was read from is epoch 0;
    /// - (d) [#knowsEveryBootToken]: the attempting node knows a live boot token for every roster member.
    ///
    /// Gate (b), the committed slice has no `NodeRecordKey`, is the slice's (`MembershipSlice#step`): it reads the committed
    /// rows verbatim, an unprojectable one included. The model has no `~genesisCommitted` gate: a second or concurrent
    /// attempt is a stutter because the batch is one all-or-nothing transaction whose every record CAS expects no row, and
    /// whose `recordEpoch` 1 the `VersionFenced` arm refuses over any committed row; once only is earned by that fence, not
    /// by a flag.
    ///
    /// What the code changes from the fragment, and why no guarantee is lost:
    /// - `term`: the model's term-1 leader is `min(agreeSet)`; the code's is the committed `LeaderValue` holder, and it stamps
    ///   its own term. The refinement is the model's genesis followed by `LeaderFailover(holder)`, which is enabled right after
    ///   genesis (`LeaderReady`, the holder is a committed voter, the term only rises): argued, not model-checked;
    /// - `boot |-> 1`: the code writes each member's live boot token, the process the record names;
    /// - `ringEpoch' = [r \in Rings |-> 1]`: one ring (the core ring) SET to 1, never bumped, with its `RingViewUpdate`; GLOBAL's
    ///   committed epoch is `GlobalRingAuthority`'s (C-L5B-3 am.1), so nothing of the view is committed here. The slice keeps a
    ///   step's in-process ring epoch even when its batch is refused or lost, so a set (not `+ 1`) is what keeps an attempt
    ///   inside the commit window, or a retry of a refused or lost batch, at the model's single `ringEpoch' = 1`;
    /// - `genesisCommitted`, `genesisIncarnations` are ghosts, and the `Heartbeat(slot=1)` is lane L9's tick.
    static Transition genesisAttempt(MembershipState state, Input.GenesisAttempt attempt) {
        return holdsLeaderValue(state, attempt) && isRabiaEpochZero(attempt) && knowsEveryBootToken(attempt)
               ? genesis(state, attempt)
               : Transition.unchanged(state);
    }

    /// Gate (a): the attempting node is the committed `LeaderValue` holder. Also read by the slice's genesis alarms
    /// (`MembershipSlice`, C-W1-GENESIS F1b/F1d), which only the leader raises.
    static boolean holdsLeaderValue(MembershipState state, Input.GenesisAttempt attempt) {
        return state.leader()
                    .filter(attempt.self()::equals)
                    .isPresent();
    }

    /// Gate (c): the roster is the installed epoch-0 configuration. A later epoch is never a genesis roster: membership waits
    /// rather than pick one. Also read by the slice's refuse-and-alarm (C-W1-GENESIS F1b).
    static boolean isRabiaEpochZero(Input.GenesisAttempt attempt) {
        return attempt.rabiaEpoch() == 0L;
    }

    /// Gate (d): a live (non-zero) boot token is known for every roster member.
    private static boolean knowsEveryBootToken(Input.GenesisAttempt attempt) {
        return missingBootTokens(attempt).isEmpty();
    }

    /// The roster members gate (d) still waits for: those with no live (non-zero) boot token. The slice's liveness alarm
    /// names them (C-W1-GENESIS F1d).
    static Set<NodeId> missingBootTokens(Input.GenesisAttempt attempt) {
        return attempt.roster()
                      .stream()
                      .filter(node -> liveToken(attempt, node) == 0L)
                      .collect(Collectors.toUnmodifiableSet());
    }

    private static long liveToken(Input.GenesisAttempt attempt, NodeId node) {
        return attempt.bootTokens()
                      .getOrDefault(node, 0L);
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
    ///     \* Q-L5B-2: ringFenceHolder, nextDrainSeq and ringEpoch are committed per-ring state (membership.md
    ///     \* RingState(r), written in the same KV batch as the record change), so activation reads them back:
    ///     \* UNCHANGED below is a durable read, not leader memory. Mutants *LostOnFailover model in-memory loss.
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

    /// `ACTIVE -> DRAINING` for a COMMANDED or MOVEMENT drain: the node takes the ring's next drainSeq and joins the
    /// ring's drain queue, the ring epoch moves, and the commanded set is recomputed whole (INV-P). The node is commanded
    /// only when the recomputed set holds its life, so a node queued behind a head is not (#3980 D1).
    ///
    /// ```tla CommittedMembership:LeaderRequestDrain
    /// \* SIDE: leader
    /// LeaderRequestDrain(n) ==
    ///     \* Covers both COMMANDED and MOVEMENT drains entering per-ring INV-L1 order (spec §7.2.3)
    ///     /\ AllowDrain
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "ACTIVE"
    ///     /\ rec[n].replacedBy = 0
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET r == RingOf(n)
    ///        IN
    ///        /\ nextDrainSeq[r] <= MaxDrainSeq
    ///        \* Admission guard (M-B, L-3): ring retains >= 1 non-draining ACTIVE node
    ///        /\ \E other \in RingMembers(r) \ {n} : rec[other].phase = "ACTIVE"
    ///        /\ LET seq == nextDrainSeq[r]
    ///               newR == [rec[n] EXCEPT !.phase = "DRAINING", !.ep = @ + 1,
    ///                                      !.term = leaderTerm, !.drainSeq = seq]
    ///               newRec == [rec EXCEPT ![n] = newR]
    ///               newREp == ringEpoch[r] + 1
    ///               wV == WriteViewOf(newRec, r)
    ///               rV == ReadViewOf(newRec, r)
    ///               newPins == ProjectAllCommanded(newRec, deadLives, ringFenceHolder)
    ///               m1 == PutRecordUpdate(msgs, n, newR)
    ///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///               m3 == IF <<n, newR.boot>> \in newPins[r]
    ///                     THEN PutDrainCommand(m2, n, newR, newREp)
    ///                     ELSE m2
    ///           IN
    ///           /\ rec'           = newRec
    ///           /\ nextDrainSeq'  = [nextDrainSeq EXCEPT ![r] = seq + 1]
    ///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = newPins]
    ///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///           /\ msgs'          = m3
    ///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
    ///                          leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
    ///                          nextBoot, committedSlot,
    ///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///           /\ UNCHANGED nodeVars
    /// ```
    static Transition requestDrain(MembershipState state, Input.RequestDrain request) {
        return state.recordOf(request.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.ACTIVE)
                    .filter(record -> record.replacedBy()
                                            .isEmpty())
                    .filter(record -> keepsAnActiveMember(state,
                                                          request.node(),
                                                          record.ring()))
                    .map(record -> drainQueued(state,
                                               request.node(),
                                               record))
                    .or(() -> Transition.unchanged(state));
    }

    /// The admission guard (M-B, L-3) of `LeaderRequestDrain` and `LeaderStartReplacementDrain`, the ONE enforcer of the
    /// SafeDrainEventuallySafeHalt guard: the ring keeps at least one ACTIVE member other than `node`, so draining never
    /// empties a ring's write view. `\E other \in RingMembers(r) \ {n} : rec[other].phase = "ACTIVE"`.
    static boolean keepsAnActiveMember(MembershipState state, NodeId node, RingId ring) {
        return state.writeView(ring)
                    .stream()
                    .anyMatch(other -> !other.equals(node));
    }

    /// `ACTIVE -> DRAINING` for a REPLACE drain: as [#requestDrain], once the replacement is ACTIVE and has reported its
    /// copies.
    ///
    /// ```tla CommittedMembership:LeaderStartReplacementDrain
    /// \* SIDE: leader
    /// LeaderStartReplacementDrain(n) ==
    ///     /\ AllowReplace
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "ACTIVE"
    ///     /\ rec[n].replacedBy # 0
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET r == RingOf(n)
    ///            repN == rec[n].replacedBy
    ///        IN
    ///        /\ nextDrainSeq[r] <= MaxDrainSeq
    ///        /\ rec[repN].phase = "ACTIVE"
    ///        \* Make-before-break guard (H-1): learned strictly from ReplicaReadyReport message
    ///        /\ replicaReported[repN]
    ///        /\ \E other \in RingMembers(r) \ {n} : rec[other].phase = "ACTIVE"
    ///        /\ LET seq == nextDrainSeq[r]
    ///               newR == [rec[n] EXCEPT !.phase = "DRAINING", !.ep = @ + 1,
    ///                                      !.term = leaderTerm, !.drainSeq = seq]
    ///               newRec == [rec EXCEPT ![n] = newR]
    ///               newREp == ringEpoch[r] + 1
    ///               wV == WriteViewOf(newRec, r)
    ///               rV == ReadViewOf(newRec, r)
    ///               newPins == ProjectAllCommanded(newRec, deadLives, ringFenceHolder)
    ///               m1 == PutRecordUpdate(msgs, n, newR)
    ///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///               m3 == IF <<n, newR.boot>> \in newPins[r]
    ///                     THEN PutDrainCommand(m2, n, newR, newREp)
    ///                     ELSE m2
    ///           IN
    ///           /\ rec'           = newRec
    ///           /\ nextDrainSeq'  = [nextDrainSeq EXCEPT ![r] = seq + 1]
    ///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = newPins]
    ///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///           /\ msgs'          = m3
    ///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
    ///                          leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
    ///                          nextBoot, committedSlot,
    ///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///           /\ UNCHANGED nodeVars
    /// ```
    static Transition startReplacementDrain(MembershipState state, Input.StartReplacementDrain replace) {
        return state.recordOf(replace.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.ACTIVE)
                    .filter(record -> hasReadyReplacement(state, record))
                    .filter(record -> keepsAnActiveMember(state,
                                                          replace.node(),
                                                          record.ring()))
                    .map(record -> drainQueued(state,
                                               replace.node(),
                                               record))
                    .or(() -> Transition.unchanged(state));
    }

    /// The make-before-break guard (H-1) of `LeaderStartReplacementDrain`, the ONE enforcer of
    /// ReplacementHasCopyBeforeDrain: the record names a replacement (`replacedBy # 0`), the replacement's record is ACTIVE,
    /// and the leader learned from a `ReplicaReadyReport` of that life that it holds its copies (`replicaReported`).
    static boolean hasReadyReplacement(MembershipState state, NodeRecord record) {
        return record.replacedBy()
                     .filter(replacement -> isActive(state, replacement))
                     .filter(state.replicaReported()::contains)
                     .isPresent();
    }

    /// `DRAINING -> ACTIVE` for a queued drain that has not started: the record leaves the queue with drainSeq 0, the
    /// ring epoch moves, and the commanded set is recomputed whole. The ring's head is refused: its push may have started.
    ///
    /// ```tla CommittedMembership:LeaderCancelQueuedDrain
    /// \* SIDE: leader
    /// LeaderCancelQueuedDrain(n) ==
    ///     /\ AllowDrain
    ///     /\ AllowCancel
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "DRAINING"
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET r == RingOf(n)
    ///        IN
    ///        \* Active head rejects cancel; only queued non-head may cancel
    ///        /\ n # RingDrainHead(rec, r)
    ///        /\ LET newR == [rec[n] EXCEPT !.phase = "ACTIVE", !.ep = @ + 1,
    ///                                      !.term = leaderTerm, !.drainSeq = 0]
    ///               newRec == [rec EXCEPT ![n] = newR]
    ///               newREp == ringEpoch[r] + 1
    ///               wV == WriteViewOf(newRec, r)
    ///               rV == ReadViewOf(newRec, r)
    ///               m1 == PutRecordUpdate(msgs, n, newR)
    ///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///           IN
    ///           /\ rec'           = newRec
    ///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
    ///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///           /\ msgs'          = m2
    ///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
    ///                          leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
    ///                          nextBoot, nextDrainSeq, committedSlot,
    ///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///           /\ UNCHANGED nodeVars
    /// ```
    static Transition cancelQueuedDrain(MembershipState state, Input.CancelQueuedDrain cancel) {
        return state.recordOf(cancel.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.DRAINING)
                    .filter(record -> !isDrainHead(state,
                                                   cancel.node(),
                                                   record.ring()))
                    .map(record -> drainCancelled(state,
                                                  cancel.node(),
                                                  record))
                    .or(() -> Transition.unchanged(state));
    }

    /// `DRAINING -> DEPARTED(outcome)` on a valid `DrainReport` from the ring's head, with the lease removal and the
    /// owned-effect clear in the same commit; the next queued head (if any) is promoted (`ep + 1`) and commanded when the
    /// recomputed set holds it. An invalid report is consumed and changes nothing.
    ///
    /// ```tla CommittedMembership:LeaderHandleDrainReport
    /// \* SIDE: leader
    /// LeaderHandleDrainReport(m) ==
    ///     /\ LeaderReady
    ///     /\ m \in msgs
    ///     /\ m.type = "DrainReport"
    ///     /\ LET n == m.from
    ///            r == RingOf(n)
    ///            valid == /\ rec[n].phase = "DRAINING"
    ///                     /\ n = RingDrainHead(rec, r)
    ///                     /\ rec[n].boot = m.boot
    ///                     /\ rec[n].ep = m.ep
    ///                     /\ rec[n].drainSeq = m.drainSeq
    ///                     /\ rec[n].ep < MaxEpoch
    ///                     /\ m.outcome \in {"SAFE_HALT", "AT_RISK"}
    ///        IN
    ///        IF ~valid THEN
    ///            /\ msgs' = msgs \ {m}
    ///            /\ UNCHANGED leaderVars
    ///            /\ UNCHANGED nodeVars
    ///        ELSE
    ///            LET depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
    ///                                       !.term = leaderTerm, !.drainSeq = 0,
    ///                                       !.drainOutcome = m.outcome,
    ///                                       !.atRiskLives = IF m.outcome = "AT_RISK" THEN @ \cup {rec[n].boot} ELSE @]
    ///                baseRec == [rec EXCEPT ![n] = depR]
    ///                nextH == RingDrainHead(baseRec, r)
    ///            IN
    ///            \* M-6: never silently skip promotion at epoch bound
    ///            /\ IF nextH = 0 THEN TRUE ELSE baseRec[nextH].ep < MaxEpoch
    ///            /\ LET newDead == deadLives \cup {<<n, rec[n].boot>>}
    ///                   promR == IF nextH = 0 THEN EmptyRecord
    ///                            ELSE [baseRec[nextH] EXCEPT !.ep = @ + 1, !.term = leaderTerm]
    ///                   newRec == IF nextH = 0 THEN baseRec
    ///                             ELSE [baseRec EXCEPT ![nextH] = promR]
    ///                   newREp == ringEpoch[r] + 1
    ///                   wV == WriteViewOf(newRec, r)
    ///                   rV == ReadViewOf(newRec, r)
    ///                   \* Node stopped pushing before emitting DrainReport, so next head can promote immediately
    ///                   newPins == ProjectAllCommanded(newRec, newDead, ringFenceHolder)
    ///                   m1 == PutRecordUpdate(msgs \ {m}, n, depR)
    ///                   m2 == IF nextH = 0 THEN m1 ELSE PutRecordUpdate(m1, nextH, promR)
    ///                   m3 == PutRingViewUpdate(m2, r, newREp, wV, rV)
    ///                   m4 == IF nextH # 0 /\ <<nextH, promR.boot>> \in newPins[r]
    ///                         THEN PutDrainCommand(m3, nextH, promR, newREp)
    ///                         ELSE m3
    ///               IN
    ///               /\ rec'           = newRec
    ///               /\ deadLives'     = newDead
    ///               /\ nodeLease'     = [nodeLease EXCEPT ![n] = FALSE]
    ///               /\ kvOwned'       = [kvOwned EXCEPT ![n] = FALSE]
    ///               /\ leaderPins'    = [leaderPins EXCEPT ![leader] = newPins]
    ///               /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///               /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///               /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///               /\ msgs'          = m4
    ///               /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
    ///                              leader, leaderTerm, ringFenceHolder, stagedTx,
    ///                              nextBoot, nextDrainSeq, committedSlot,
    ///                              providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///               /\ UNCHANGED nodeVars
    /// ```
    static Transition handleDrainReport(MembershipState state, Input.DrainReport report) {
        return state.recordOf(report.from())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> isCurrentHeadReport(state, record, report))
                    .map(record -> drainReported(state,
                                                 report.from(),
                                                 record,
                                                 report.outcome()))
                    .or(() -> Transition.unchanged(state));
    }

    /// The model's `valid` of `LeaderHandleDrainReport`: the ONE enforcer of DepartedDrainOutcomeImmutable. A report ends
    /// only the drain it was sent for: the record is DRAINING and the ring's head, with the reporting life's boot token,
    /// the record epoch it applied and the drain's drainSeq; a report for a record that moved on (DEPARTED at a newer
    /// epoch, or a lower drainSeq) is refused, so a committed outcome is never overwritten. The outcome is a drain end.
    static boolean isCurrentHeadReport(MembershipState state, NodeRecord record, Input.DrainReport report) {
        return record.phase() == NodePhase.DRAINING
               && isDrainHead(state, report.from(), record.ring())
               && record.boot() == report.boot()
               && record.ep() == report.ep()
               && record.drainSeq() == report.drainSeq()
               && isDrainEnd(report.outcome());
    }

    /// `DRAINING -> DEPARTED(AT_RISK)` when the ring head's `drain_timeout` elapses or its failure is confirmed: the ONE
    /// enforcer of NoLastCopyLoss (leader half) and of AtMostOnePusherPerRing (leader half, the arming). The record is
    /// stamped AT_RISK with its life in `atRiskLives`, never SAFE_HALT (#3980 D2: an at-risk end is recorded, never
    /// completed), and the ring's push-lease fence is armed, so no next head is commanded until the deposed head's push
    /// lease window has elapsed ([#promoteAfterLeaseExpiry]).
    ///
    /// ```tla CommittedMembership:LeaderDrainHeadTimeout
    /// \* SIDE: leader
    /// LeaderDrainHeadTimeout(n) ==
    ///     /\ AllowDrain
    ///     /\ AllowTimeout
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "DRAINING"
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET r == RingOf(n)
    ///        IN
    ///        /\ n = RingDrainHead(rec, r)
    ///        /\ ringFenceHolder[r] = NoFence
    ///        /\ LET depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
    ///                                      !.term = leaderTerm, !.drainSeq = 0,
    ///                                      !.drainOutcome = "AT_RISK",
    ///                                      !.atRiskLives = @ \cup {rec[n].boot}]
    ///               newRec == [rec EXCEPT ![n] = depR]
    ///               newDead == deadLives \cup {<<n, rec[n].boot>>}
    ///               \* H-1 option (b): hold promotion until old head's push lease window expires
    ///               fenceRec == [node |-> n, boot |-> rec[n].boot, drainSeq |-> rec[n].drainSeq]
    ///               newFence == [ringFenceHolder EXCEPT ![r] = fenceRec]
    ///               newREp == ringEpoch[r] + 1
    ///               wV == WriteViewOf(newRec, r)
    ///               rV == ReadViewOf(newRec, r)
    ///               newPins == ProjectAllCommanded(newRec, newDead, newFence)
    ///               m1 == PutRecordUpdate(msgs, n, depR)
    ///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///               fenceMsg == [type |-> "FenceRequest", ring |-> r, node |-> n,
    ///                            boot |-> rec[n].boot, drainSeq |-> rec[n].drainSeq]
    ///           IN
    ///           /\ rec'             = newRec
    ///           /\ deadLives'       = newDead
    ///           /\ nodeLease'       = [nodeLease EXCEPT ![n] = FALSE]
    ///           /\ kvOwned'         = [kvOwned EXCEPT ![n] = FALSE]
    ///           /\ ringFenceHolder' = newFence
    ///           /\ leaderPins'      = [leaderPins EXCEPT ![leader] = newPins]
    ///           /\ ringEpoch'       = [ringEpoch EXCEPT ![r] = newREp]
    ///           /\ ringWriteHist'   = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///           /\ ringReadHist'    = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///           /\ msgs'            = m2 \cup {fenceMsg}
    ///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
    ///                          leader, leaderTerm, stagedTx, nextBoot, nextDrainSeq, committedSlot,
    ///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///           /\ UNCHANGED nodeVars
    /// ```
    static Transition drainHeadTimeout(MembershipState state, Input.DrainHeadTimeout timeout) {
        return state.recordOf(timeout.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.DRAINING)
                    .filter(record -> isDrainHead(state,
                                                  timeout.node(),
                                                  record.ring()))
                    .filter(record -> state.fenceOf(record.ring())
                                           .isEmpty())
                    .map(record -> headTimedOut(state,
                                                timeout.node(),
                                                record))
                    .or(() -> Transition.unchanged(state));
    }

    /// The deposed head's push-lease window elapsed: the fence clears, the ring's next head (if any) is promoted
    /// (`ep + 1`) and commanded when the recomputed set holds it. Only the `LeaseWindowElapsed` of the fenced life clears
    /// the fence.
    ///
    /// ```tla CommittedMembership:LeaderPromoteAfterLeaseExpiry
    /// \* SIDE: leader
    /// LeaderPromoteAfterLeaseExpiry(r, m) ==
    ///     /\ LeaderReady
    ///     /\ ringFenceHolder[r] # NoFence
    ///     /\ m \in msgs
    ///     /\ m.type = "LeaseWindowElapsed"
    ///     /\ m.ring = r
    ///     /\ m.node = ringFenceHolder[r].node
    ///     /\ m.boot = ringFenceHolder[r].boot
    ///     /\ m.drainSeq = ringFenceHolder[r].drainSeq
    ///     /\ LET nextH == RingDrainHead(rec, r)
    ///        IN
    ///        \* M-6: disable rather than silently skipping promotion at MaxEpoch
    ///        /\ IF nextH = 0 THEN TRUE ELSE rec[nextH].ep < MaxEpoch
    ///        /\ LET newFence == [ringFenceHolder EXCEPT ![r] = NoFence]
    ///               promR == IF nextH = 0 THEN EmptyRecord
    ///                        ELSE [rec[nextH] EXCEPT !.ep = @ + 1, !.term = leaderTerm]
    ///               newRec == IF nextH = 0 THEN rec
    ///                         ELSE [rec EXCEPT ![nextH] = promR]
    ///               newPins == ProjectAllCommanded(newRec, deadLives, newFence)
    ///               m1 == IF nextH = 0 THEN msgs \ {m}
    ///                     ELSE PutRecordUpdate(msgs \ {m}, nextH, promR)
    ///               m2 == IF nextH # 0 /\ <<nextH, promR.boot>> \in newPins[r]
    ///                     THEN PutDrainCommand(m1, nextH, promR, ringEpoch[r])
    ///                     ELSE m1
    ///           IN
    ///           /\ rec'             = newRec
    ///           /\ ringFenceHolder' = newFence
    ///           /\ leaderPins'      = [leaderPins EXCEPT ![leader] = newPins]
    ///           /\ msgs'            = m2
    ///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
    ///                          leader, leaderTerm, stagedTx, nodeLease, kvOwned,
    ///                          nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
    ///                          committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///           /\ UNCHANGED nodeVars
    /// ```
    static Transition promoteAfterLeaseExpiry(MembershipState state, Input.LeaseWindowElapsed elapsed) {
        return state.fenceOf(elapsed.ring())
                    .filter(_ -> state.leaderReady())
                    .filter(fence -> isFencedLife(fence, elapsed))
                    .map(_ -> leaseExpired(state,
                                           elapsed.ring()))
                    .or(() -> Transition.unchanged(state));
    }

    /// `m.node = ringFenceHolder[r].node /\ m.boot = ringFenceHolder[r].boot /\ m.drainSeq = ringFenceHolder[r].drainSeq`:
    /// the ONE enforcer of AtMostOnePusherPerRing (leader half, the release). The fence is released only by the elapsed
    /// window of the life it fences; a window of another node, life or drain does not end this one.
    static boolean isFencedLife(FenceRecord fence, Input.LeaseWindowElapsed elapsed) {
        return fence.node()
                    .equals(elapsed.node())
               && fence.boot() == elapsed.boot()
               && fence.drainSeq() == elapsed.drainSeq();
    }

    /// `DRAINING -> DEPARTED(NONE_UNPLANNED_FAILURE)` on a confirmed failure of a queued (non-head) drain: the record is
    /// written as [#commitUnplannedDepart] writes an ACTIVE one, its life added to the dead and the at-risk lives (#3980
    /// D2). The ring's head is refused here: its end is [#drainHeadTimeout].
    ///
    /// ```tla CommittedMembership:LeaderQueuedDrainFail
    /// \* SIDE: leader
    /// LeaderQueuedDrainFail(n) ==
    ///     /\ AllowDrain
    ///     /\ AllowUnplanned
    ///     /\ LeaderReady
    ///     /\ rec[n].phase = "DRAINING"
    ///     /\ rec[n].ep < MaxEpoch
    ///     /\ LET r == RingOf(n)
    ///        IN
    ///        /\ n # RingDrainHead(rec, r)
    ///        /\ LET depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
    ///                                      !.term = leaderTerm, !.drainSeq = 0,
    ///                                      !.drainOutcome = "NONE_UNPLANNED_FAILURE",
    ///                                      !.atRiskLives = @ \cup {rec[n].boot}]
    ///               newRec == [rec EXCEPT ![n] = depR]
    ///               newDead == deadLives \cup {<<n, rec[n].boot>>}
    ///               newREp == ringEpoch[r] + 1
    ///               wV == WriteViewOf(newRec, r)
    ///               rV == ReadViewOf(newRec, r)
    ///               m1 == PutRecordUpdate(msgs, n, depR)
    ///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
    ///           IN
    ///           /\ rec'           = newRec
    ///           /\ deadLives'     = newDead
    ///           /\ nodeLease'     = [nodeLease EXCEPT ![n] = FALSE]
    ///           /\ kvOwned'       = [kvOwned EXCEPT ![n] = FALSE]
    ///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, newDead, ringFenceHolder)]
    ///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
    ///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
    ///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
    ///           /\ msgs'          = m2
    ///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
    ///                          leader, leaderTerm, ringFenceHolder, stagedTx,
    ///                          nextBoot, nextDrainSeq, committedSlot,
    ///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
    ///           /\ UNCHANGED nodeVars
    /// ```
    static Transition queuedDrainFail(MembershipState state, Input.QueuedDrainFail fail) {
        return state.recordOf(fail.node())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.DRAINING)
                    .filter(record -> !isDrainHead(state,
                                                   fail.node(),
                                                   record.ring()))
                    .map(record -> departedUnplanned(state,
                                                     fail.node(),
                                                     record))
                    .or(() -> Transition.unchanged(state));
    }

    /// A replacement reports it holds its copies; the leader records it only for the ACTIVE life it was sent from. An
    /// invalid report is consumed and changes nothing.
    ///
    /// ```tla CommittedMembership:LeaderHandleReplicaReady
    /// \* SIDE: leader
    /// LeaderHandleReplicaReady(m) ==
    ///     /\ AllowReplace
    ///     /\ LeaderReady
    ///     /\ m \in msgs
    ///     /\ m.type = "ReplicaReadyReport"
    ///     /\ LET n == m.from
    ///            ok == rec[n].phase = "ACTIVE" /\ rec[n].boot = m.boot
    ///        IN
    ///        /\ replicaReported' = IF ok THEN [replicaReported EXCEPT ![n] = TRUE] ELSE replicaReported
    ///        /\ msgs'            = msgs \ {m}
    ///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
    ///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
    ///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
    ///                       ringWriteHist, ringReadHist, committedSlot,
    ///                       providerKeys, effectiveCreates, providerLive>>
    ///        /\ UNCHANGED nodeVars
    /// ```
    static Transition handleReplicaReady(MembershipState state, Input.ReplicaReadyReport report) {
        return state.recordOf(report.from())
                    .filter(_ -> state.leaderReady())
                    .filter(record -> record.phase() == NodePhase.ACTIVE && record.boot() == report.boot())
                    .map(_ -> Transition.transition(state.withReplicaReported(report.from()),
                                                    List.of()))
                    .or(() -> Transition.unchanged(state));
    }

    /// The leader is no longer a committed voter and `newLeader`, a committed voter, takes over; its commanded set is
    /// recomputed whole from the committed records, dead lives and fences (CTO INV-P F1), never inherited. The
    /// `genesisCommitted` conjunct is implied by `newL \in CommittedVoters(rec)` (see [MembershipState#leaderReady()]),
    /// and `leader \notin CommittedVoters(rec)` is `~LeaderReady` given it.
    ///
    /// ```tla CommittedMembership:LeaderElectReplacement
    /// \* --- Leader Election, Failover & Staged Transaction Fencing ---
    ///
    /// \* SIDE: leader
    /// LeaderElectReplacement(newL) ==
    ///     \* Q-L5B-2: ringFenceHolder, nextDrainSeq and ringEpoch are committed per-ring state (membership.md
    ///     \* RingState(r), written in the same KV batch as the record change), so activation reads them back:
    ///     \* UNCHANGED below is a durable read, not leader memory. Mutants *LostOnFailover model in-memory loss.
    ///     /\ genesisCommitted
    ///     /\ leader \notin CommittedVoters(rec)
    ///     /\ newL \in CommittedVoters(rec)
    ///     /\ leaderTerm < MaxTerm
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
    static Transition electReplacement(MembershipState state, Input.ElectReplacement elect) {
        return ! state.leaderReady() && state.committedVoters()
                                             .contains(elect.newLeader())
               ? Transition.transition(state.withLeader(elect.newLeader(), state.leaderTerm() + 1).withProjectedPins(),
                                       List.of())
               : Transition.unchanged(state);
    }

    private static Transition genesis(MembershipState state, Input.GenesisAttempt attempt) {
        var records = attempt.roster()
                             .stream()
                             .collect(Collectors.toUnmodifiableMap(node -> node,
                                                                   node -> NodeRecord.genesis(liveToken(attempt, node),
                                                                                              attempt.ring(),
                                                                                              state.leaderTerm())));
        var next = state.withRecords(records).withRingEpoch(attempt.ring(), 1L).withProjectedPins();

        return Transition.transition(next,
                                     effects(genesisRecordUpdates(records),
                                             List.of(some(ringView(next, attempt.ring())))));
    }

    /// One `RecordUpdate` per genesis record, in NodeId order: the slice commits them in one transaction, keyed by the first.
    private static List<Effect> genesisRecordUpdates(Map<NodeId, NodeRecord> records) {
        return records.entrySet()
                      .stream()
                      .sorted(Comparator.comparing(entry -> entry.getKey()
                                                                 .id()))
                      .map(entry -> recordUpdate(entry.getKey(),
                                                 entry.getValue()))
                      .toList();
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

    private static Transition drainQueued(MembershipState state, NodeId node, NodeRecord record) {
        var ring = record.ring();
        var draining = record.drainQueued(state.leaderTerm(), state.nextDrainSeqOf(ring));
        var next = state.withRecord(node, draining)
                        .withDrainSeqIssued(ring)
                        .withRingEpochBumped(ring)
                        .withProjectedPins();

        return Transition.transition(next,
                                     effects(List.of(Effect.RecordUpdate.recordUpdate(node, draining),
                                                     ringView(next, ring)),
                                             List.of(commandIfCommanded(next, node, draining, next.ringEpochOf(ring)))));
    }

    private static Transition drainCancelled(MembershipState state, NodeId node, NodeRecord record) {
        var active = record.drainCancelled(state.leaderTerm());
        var next = state.withRecord(node, active).withRingEpochBumped(record.ring()).withProjectedPins();

        return Transition.transition(next,
                                     List.of(Effect.RecordUpdate.recordUpdate(node, active),
                                             ringView(next, record.ring())));
    }

    private static Transition drainReported(MembershipState state,
                                            NodeId node,
                                            NodeRecord record,
                                            DrainOutcome outcome) {
        var ring = record.ring();
        var departed = record.drainEnded(state.leaderTerm(), outcome);
        var base = state.withRecord(node, departed).withDeadLife(Life.life(node, record.boot()));
        var next = withHeadPromoted(base, ring).withRingEpochBumped(ring).withProjectedPins();

        return Transition.transition(next,
                                     effects(List.of(Effect.RecordUpdate.recordUpdate(node, departed),
                                                     ringView(next, ring),
                                                     Effect.RemoveNodeLease.removeNodeLease(node),
                                                     Effect.ClearOwnedEffects.clearOwnedEffects(node)),
                                             List.of(headUpdate(next, ring),
                                                     headCommand(next, ring, next.ringEpochOf(ring)))));
    }

    private static Transition headTimedOut(MembershipState state, NodeId node, NodeRecord record) {
        var ring = record.ring();
        var departed = record.drainEnded(state.leaderTerm(), DrainOutcome.AT_RISK);
        var next = state.withRecord(node, departed)
                        .withDeadLife(Life.life(node,
                                                record.boot()))
                        .withFence(ring,
                                   FenceRecord.fenceRecord(node,
                                                           record.boot(),
                                                           record.drainSeq()))
                        .withRingEpochBumped(ring)
                        .withProjectedPins();

        return Transition.transition(next,
                                     List.of(Effect.RecordUpdate.recordUpdate(node, departed),
                                             ringView(next, ring),
                                             Effect.FenceRequest.fenceRequest(ring,
                                                                              node,
                                                                              record.boot(),
                                                                              record.drainSeq()),
                                             Effect.RemoveNodeLease.removeNodeLease(node),
                                             Effect.ClearOwnedEffects.clearOwnedEffects(node)));
    }

    /// The ring epoch is unchanged: the command carries the current `ringEpoch[r]`.
    private static Transition leaseExpired(MembershipState state, RingId ring) {
        var next = withHeadPromoted(state.withoutFence(ring), ring).withProjectedPins();

        return Transition.transition(next,
                                     effects(List.of(),
                                             List.of(headUpdate(next, ring),
                                                     headCommand(next, ring, next.ringEpochOf(ring)))));
    }

    /// `promR == [rState[nextH] EXCEPT !.ep = @ + 1, !.term = leaderTerm]` with `nextH == RingDrainHead(rState, r)`; the
    /// state unchanged when the ring has no head (`nextH = 0`).
    private static MembershipState withHeadPromoted(MembershipState state, RingId ring) {
        return state.drainHead(ring)
                    .flatMap(head -> promoted(state, head))
                    .or(state);
    }

    private static Option<MembershipState> promoted(MembershipState state, NodeId head) {
        return state.recordOf(head)
                    .map(record -> state.withRecord(head,
                                                    record.promoted(state.leaderTerm())));
    }

    /// `PutRecordUpdate(m, nextH, promR)` for the promoted head, read from the next state; none when `nextH = 0`.
    private static Option<Effect> headUpdate(MembershipState next, RingId ring) {
        return next.drainHead(ring)
                   .flatMap(head -> recordUpdateOf(next, head));
    }

    private static Option<Effect> recordUpdateOf(MembershipState next, NodeId node) {
        return next.recordOf(node)
                   .map(record -> recordUpdate(node, record));
    }

    /// `IF nextH # 0 /\ <<nextH, promR.boot>> \in newPins[r] THEN PutDrainCommand(m, nextH, promR, rEp) ELSE m`.
    private static Option<Effect> headCommand(MembershipState next, RingId ring, long ringEpoch) {
        return next.drainHead(ring)
                   .flatMap(head -> commandOf(next, head, ringEpoch));
    }

    private static Option<Effect> commandOf(MembershipState next, NodeId node, long ringEpoch) {
        return next.recordOf(node)
                   .flatMap(record -> commandIfCommanded(next, node, record, ringEpoch));
    }

    /// `IF <<n, rVal.boot>> \in newPins[r] THEN PutDrainCommand(m, n, rVal, rEp) ELSE m`, `newPins` being the commanded
    /// set of `next`: the one emitter of a DrainCommand, so only a commanded life is ever commanded (AtMostOneCommandedPerRing,
    /// NeverCommandDeadLife, the push-lease fence: all three are in `newPins`).
    private static Option<Effect> commandIfCommanded(MembershipState next,
                                                     NodeId node,
                                                     NodeRecord record,
                                                     long ringEpoch) {
        return next.isCommanded(record.ring(),
                                Life.life(node, record.boot()))
               ? some(drainCommandOf(node, record, ringEpoch))
               : none();
    }

    /// `PutDrainCommand(mSet, n, rVal, rEp)`.
    private static Effect drainCommandOf(NodeId node, NodeRecord record, long ringEpoch) {
        return Effect.DrainCommand.drainCommand(node, record.boot(), record.ep(), record.drainSeq(), ringEpoch);
    }

    private static Effect recordUpdate(NodeId node, NodeRecord record) {
        return Effect.RecordUpdate.recordUpdate(node, record);
    }

    /// The step's effects: every one of `always`, then each present one of `when`. The model's `msgs` is a set, so the
    /// order carries no meaning; the slice commits them in one transaction.
    private static List<Effect> effects(List<Effect> always, List<Option<Effect>> when) {
        return Stream.concat(always.stream(),
                             when.stream().flatMap(Option::stream))
                     .toList();
    }

    /// `n = RingDrainHead(rec, r)`.
    private static boolean isDrainHead(MembershipState state, NodeId node, RingId ring) {
        return state.drainHead(ring)
                    .filter(node::equals)
                    .isPresent();
    }

    /// `m.outcome \in {"SAFE_HALT", "AT_RISK"}`.
    private static boolean isDrainEnd(DrainOutcome outcome) {
        return outcome == DrainOutcome.SAFE_HALT || outcome == DrainOutcome.AT_RISK;
    }

    /// `rec[n].phase = "ACTIVE"`.
    private static boolean isActive(MembershipState state, NodeId node) {
        return state.recordOf(node)
                    .filter(record -> record.phase() == NodePhase.ACTIVE)
                    .isPresent();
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
