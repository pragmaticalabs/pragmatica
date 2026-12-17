// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;


/// The node's quorum monitor (lane L4, part b): the ONE writer that sets `procServing` (H-2, N-3). A node serves only
/// on a delivered heartbeat whose ballots are a majority of its voters, and stops after `QuorumTimeout` ticks without
/// one. One method per node action of the model `CommittedMembership`, each carrying that action's fragment verbatim.
///
/// What the code leaves out of each fragment, and why that removes no guarantee:
/// - `AllowLinkCut` is a config switch and has no code;
/// - `~procLinkCut[n]` and `m \in msgs` on a heartbeat are the network: a cut link delivers nothing;
/// - `procLinkCut[n]` on a tick: the model ticks only while cut, to bound its state space; the code ticks on its timer
///   whether or not the link is cut. A tick only counts up and only ever clears `procServing`, so an extra tick breaks
///   no safety invariant and halts a cut node no later (a delivered majority heartbeat resets the count);
/// - `UNCHANGED` is the record copy.
public sealed interface QuorumServingRule {
    /// The quorum-monitor variables: `procServing` (`serving`), `procLastBallotSlot`, `procObservedVoters`,
    /// `procObservedBallots`, `procNoProgressTicks`.
    record Quorum(boolean serving,
                  long lastBallotSlot,
                  Set<NodeId> observedVoters,
                  Set<NodeId> observedBallots,
                  int noProgressTicks) {
        public Quorum {
            observedVoters = Set.copyOf(observedVoters);
            observedBallots = Set.copyOf(observedBallots);
        }

        public static Quorum quorum(boolean serving,
                                    long lastBallotSlot,
                                    Set<NodeId> observedVoters,
                                    Set<NodeId> observedBallots,
                                    int noProgressTicks) {
            return new Quorum(serving, lastBallotSlot, observedVoters, observedBallots, noProgressTicks);
        }

        /// The model's `Init`: no heartbeat observed, not serving.
        public static Quorum quorum() {
            return quorum(false, 0, Set.of(), Set.of(), 0);
        }

        /// `NodeApplyRecord`'s `procServing' = IF ~servePhase THEN FALSE ELSE @`: clears serving outside the serve
        /// phases and never sets it.
        public Quorum haltedUnless(boolean servePhase) {
            return quorum(serving && servePhase, lastBallotSlot, observedVoters, observedBallots, noProgressTicks);
        }
    }

    /// A delivered `Heartbeat` or `MinorityHeartbeat` message: the slot, the committed voter set, and the voters whose
    /// ballots it carries. A leader's quorum heartbeat ([Effect.Heartbeat]) has `ballots = voters`.
    record DeliveredHeartbeat(long slot, Set<NodeId> voters, Set<NodeId> ballots) {
        public DeliveredHeartbeat {
            voters = Set.copyOf(voters);
            ballots = Set.copyOf(ballots);
        }

        public static DeliveredHeartbeat deliveredHeartbeat(long slot, Set<NodeId> voters, Set<NodeId> ballots) {
            return new DeliveredHeartbeat(slot, voters, ballots);
        }
    }

    /// The model constant `QuorumTimeout`: consecutive ticks without a majority heartbeat before the node halts. It is
    /// at least one: at zero `NodeQuorumTick` is never enabled, so a minority node would never halt
    /// (MinorityEventuallyHalts).
    record QuorumTimeout(int ticks) {
        public static Result<QuorumTimeout> quorumTimeout(int ticks) {
            return Verify.ensure(ticks, Verify.Is::positive, NonPositiveQuorumTimeout.FACTORY).map(QuorumTimeout::new);
        }
    }

    /// A `QuorumTimeout` below one tick.
    record NonPositiveQuorumTimeout(int ticks, String message) implements Cause {
        static final Fn1<NonPositiveQuorumTimeout, Integer> FACTORY = Causes.forOneValue("The quorum timeout must be at least one tick, was %s",
                                                                                         NonPositiveQuorumTimeout::new);

        public static NonPositiveQuorumTimeout nonPositiveQuorumTimeout(int ticks) {
            return FACTORY.apply(ticks);
        }
    }

    /// The class of a request a node is asked to serve (S4, a marked guess pending the CTO ruling). Only a DHT get of a
    /// global key whose value is immutable and verified against its content address can be answered correctly without a
    /// quorum: no write can have changed it.
    enum RequestClass {
        VERIFIED_IMMUTABLE_GLOBAL_GET,
        ORDINARY
    }

    /// Observe a heartbeat newer than the last observed slot. The ONE enforcer of NoServingWithoutQuorum: the node
    /// serves after this step exactly when the heartbeat's ballots are a majority of its voters and the node's applied
    /// phase is ACTIVE or DRAINING; a minority heartbeat halts a serving node at once. A majority heartbeat resets the
    /// no-progress count, so a node that serves again halts again after `QuorumTimeout` further ticks.
    ///
    /// ```tla CommittedMembership:NodeReceiveHeartbeat
    /// \* --- Node-Side Quorum Monitor (H-2 & N-3: SOLE writer setting procServing := TRUE) ---
    ///
    /// \* SIDE: node
    /// NodeReceiveHeartbeat(n, m) ==
    ///     /\ AllowLinkCut
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]
    ///     /\ m \in msgs
    ///     /\ m.type \in {"Heartbeat", "MinorityHeartbeat"}
    ///     /\ m.slot > procLastBallotSlot[n]
    ///     /\ LET majOk == IsMajority(m.ballots, m.voters)
    ///            servePhase == procPhase[n] \in {"ACTIVE", "DRAINING"}
    ///        IN
    ///        /\ procLastBallotSlot'  = [procLastBallotSlot EXCEPT ![n] = m.slot]
    ///        /\ procObservedVoters'  = [procObservedVoters EXCEPT ![n] = m.voters]
    ///        /\ procObservedBallots' = [procObservedBallots EXCEPT ![n] = m.ballots]
    ///        /\ procNoProgressTicks' = IF majOk THEN [procNoProgressTicks EXCEPT ![n] = 0] ELSE procNoProgressTicks
    ///        /\ procServing'         = [procServing EXCEPT ![n] = IF majOk /\ servePhase THEN TRUE ELSE FALSE]
    ///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procLinkCut, procBoot, procAppliedEp,
    ///                       procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
    ///                       procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
    ///                       ringHadCopy, crashDroppedCopy, msgs>>
    ///        /\ UNCHANGED leaderVars
    /// ```
    static NodeSide onHeartbeat(NodeSide node, DeliveredHeartbeat heartbeat) {
        var quorum = node.quorum();

        return node.running() && heartbeat.slot() > quorum.lastBallotSlot()
               ? node.withQuorum(observed(node, heartbeat))
               : node;
    }

    /// The `LET ... IN` of `NodeReceiveHeartbeat`.
    static Quorum observed(NodeSide node, DeliveredHeartbeat heartbeat) {
        var majority = isMajority(heartbeat.ballots(), heartbeat.voters());

        return Quorum.quorum(majority && node.applied().servePhase(),
                             heartbeat.slot(),
                             heartbeat.voters(),
                             heartbeat.ballots(),
                             majority
                             ? 0
                             : node.quorum().noProgressTicks());
    }

    /// `IsMajority(ballots, voters)`. Its conjunct `voters # {}` is implied by the other two: with no voters, the
    /// ballots are empty and `0 > 0` is false.
    static boolean isMajority(Set<NodeId> ballots, Set<NodeId> voters) {
        return voters.containsAll(ballots) && 2 * ballots.size() > voters.size();
    }

    /// One timer tick without progress. The ONE enforcer of MinorityEventuallyHalts: the tick that reaches
    /// `QuorumTimeout` clears serving.
    ///
    /// ```tla CommittedMembership:NodeQuorumTick
    /// \* SIDE: node
    /// NodeQuorumTick(n) ==
    ///     /\ AllowLinkCut
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ procLinkCut[n]
    ///     /\ procNoProgressTicks[n] < QuorumTimeout
    ///     /\ LET nextTicks == procNoProgressTicks[n] + 1
    ///        IN
    ///        /\ procNoProgressTicks' = [procNoProgressTicks EXCEPT ![n] = nextTicks]
    ///        /\ procServing'         = [procServing EXCEPT ![n] = IF nextTicks >= QuorumTimeout THEN FALSE ELSE @]
    ///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procLinkCut, procBoot, procAppliedEp,
    ///                       procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
    ///                       procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
    ///                       ringHadCopy, crashDroppedCopy, procLastBallotSlot,
    ///                       procObservedVoters, procObservedBallots, msgs>>
    ///        /\ UNCHANGED leaderVars
    /// ```
    static NodeSide tick(NodeSide node, QuorumTimeout timeout) {
        var quorum = node.quorum();

        return node.running() && quorum.noProgressTicks() < timeout.ticks()
               ? node.withQuorum(ticked(quorum, timeout))
               : node;
    }

    /// The `LET nextTicks ... IN` of `NodeQuorumTick`.
    static Quorum ticked(Quorum quorum, QuorumTimeout timeout) {
        var nextTicks = quorum.noProgressTicks() + 1;

        return Quorum.quorum(nextTicks < timeout.ticks() && quorum.serving(),
                             quorum.lastBallotSlot(),
                             quorum.observedVoters(),
                             quorum.observedBallots(),
                             nextTicks);
    }

    /// Whether the node answers a request of `requestClass` (S4, not wired; lane L9 wires it): every class while
    /// serving, and while halted only a verified immutable global DHT get. Every other class is refused while halted.
    static boolean serves(NodeSide node, RequestClass requestClass) {
        return node.quorum()
                   .serving() || requestClass == RequestClass.VERIFIED_IMMUTABLE_GLOBAL_GET;
    }

    record unused() implements QuorumServingRule {}
}
