// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// The node's pure drain gate (lane L4, part a): `(DrainState, DrainInput) -> (DrainState, List<DrainEffect>)`, one
/// method per node-side drain action of the model `CommittedMembership`, each carrying that action's fragment verbatim.
/// It decides when a DRAINING node starts pushing its copy and which DrainReport it sends when the push ends. It is the
/// node half of NoLastCopyLoss: [#safeReport] reports SAFE_HALT only when the node holds no copy or a receiver
/// acknowledged one.
///
/// Representation (how the code keeps the node-side variables of node `n`; [DrainState]):
/// - `procBoot[n]`, `RingOf(n)`: `DrainState.boot`, `DrainState.ring`, fixed for the life of the process.
/// - `procAppliedEp[n]`, `procPhase[n]`, `procDrainSeq[n]`, `procRingEpoch[n]`, `procWriteView[n]`, `procHasCopy[n]`:
///   [NodeView], written by actions this gate does not code (record and ring-view apply, data movement) and handed in
///   with [DrainInput.ViewApplied].
/// - `procPushing[n]`, `procExpiredSeq[n]`: `DrainState.pushing`, `DrainState.expiredSeq`, written only here.
/// - the DrainCommands and PushAcks in `msgs` addressed to `n`: `DrainState.waiting`, `DrainState.acks`. A message stays
///   in `msgs` until an action consumes it; the code holds it in the state for that time, so a command that arrives
///   ahead of the record or ring view it needs waits for it (M-1(i)) instead of being lost.
///
/// What the code leaves out of each fragment, and why that removes no guarantee:
/// - `procAlive[n]`, `~procCrashed[n]`, `~procLinkCut[n]`: the gate runs only in the live process, and a cut link
///   delivers no input;
/// - config switches (`AllowAtRiskReport`, `AllowTimeout`) select which behaviours a config explores; the push timer
///   firing is [DrainInput.PushTimeout];
/// - `ringHadCopy` is the model's record of who held a copy, read only by its invariants, and has no code;
/// - `msgs \ {m}` (consuming the input) is the step itself; `cmd.to = n` and `m.to = n` are checked on receipt.
///
/// One step runs the action its input selects, then the actions the new state enables, in the order
/// [#startDrainPush], [#safeReport], [#dropStaleDrainCommands], [#dropStalePushAcks]: a run of model steps, each
/// enabled where it runs, so the code has a subset of the model's behaviours. The start and stale-drop guards are
/// disjoint, so their order decides no outcome. An input no action takes returns the state unchanged with no effects.
public sealed interface NodeDrainGate {
    /// One step: the input goes to the action that consumes it, then the enabled actions run.
    static DrainStep step(DrainState state, DrainInput input) {
        return switch (input) {
            case DrainInput.DrainCommand command -> receiveCommand(state, command);
            case DrainInput.PushAck ack -> receiveAck(state, ack);
            case DrainInput.PushTimeout _ -> settle(atRiskReport(state));
            case DrainInput.FenceRequest fence -> settle(expireDrainLease(state, fence));
            case DrainInput.ViewApplied applied -> settle(DrainStep.unchanged(state.withView(applied.view())));
        };
    }

    /// Starts the push for the waiting command that may start, if one does. The guard is the ONE enforcer of M-1(i) and
    /// of the command's life on this node (membership.md:283): the command is for the record epoch the node applied
    /// (`cmd.ep = procAppliedEp[n]`) and for this boot (`cmd.boot = procBoot[n]`), and the node applied the ring view
    /// the command was issued under (`procRingEpoch[n] >= cmd.ringEp`); a command ahead of that view waits for it.
    ///
    /// ```tla CommittedMembership:NodeStartDrainPush
    /// \* SIDE: node
    /// NodeStartDrainPush(n, cmd) ==
    ///     \* N-2: emits one addressed PushReq (with `to |-> dst`) per target in procWriteView[n] \ {n}
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]
    ///     /\ ~procPushing[n]
    ///     /\ procPhase[n] = "DRAINING"
    ///     /\ cmd \in msgs
    ///     /\ cmd.type = "DrainCommand"
    ///     /\ cmd.to = n
    ///     /\ cmd.boot = procBoot[n]
    ///     /\ cmd.ep = procAppliedEp[n]
    ///     /\ cmd.drainSeq = procDrainSeq[n]
    ///     /\ cmd.drainSeq > procExpiredSeq[n]         \* Local push-lease expiry fence
    ///     /\ procRingEpoch[n] >= cmd.ringEp           \* M-1(i): apply committed ring view first
    ///     /\ LET pushMsgs == IF procHasCopy[n]
    ///                        THEN {[type |-> "PushReq", from |-> n, to |-> dst, ring |-> RingOf(n),
    ///                               boot |-> procBoot[n], drainSeq |-> cmd.drainSeq,
    ///                               ringEp |-> procRingEpoch[n]] : dst \in (procWriteView[n] \ {n})}
    ///                        ELSE {}
    ///        IN
    ///        /\ procPushing' = [procPushing EXCEPT ![n] = TRUE]
    ///        /\ msgs'        = (msgs \ {cmd}) \cup pushMsgs
    ///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
    ///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
    ///                       procWriteView, procReadView, procExpiredSeq, procAcceptedSeq,
    ///                       procHasCopy, ringHadCopy, crashDroppedCopy, procLastBallotSlot,
    ///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
    ///        /\ UNCHANGED leaderVars
    /// ```
    static DrainStep startDrainPush(DrainState state) {
        return startableCommand(state).map(command -> pushStarted(state, command))
                               .or(() -> DrainStep.unchanged(state));
    }

    /// A waiting command [#isStartable] lets start; when several do, they differ only in `ringEp`, which the push
    /// does not read, so any one of them is the same model step.
    private static Option<DrainInput.DrainCommand> startableCommand(DrainState state) {
        return Option.from(state.waiting().stream().filter(command -> isStartable(state, command)).findFirst());
    }

    /// The guard of [#startDrainPush] for one waiting command (`cmd.to = n` was checked on receipt).
    static boolean isStartable(DrainState state, DrainInput.DrainCommand command) {
        return ! state.pushing()
               && state.isDraining()
               && isForAppliedLife(state, command)
               && isUnfencedDrain(state, command)
               && hasAppliedRingView(state, command);
    }

    /// `cmd.boot = procBoot[n] /\ cmd.ep = procAppliedEp[n]`: the command is for this boot and for the record epoch the
    /// node applied; a command from an older boot or for an older epoch never starts a push.
    static boolean isForAppliedLife(DrainState state, DrainInput.DrainCommand command) {
        return command.boot() == state.boot() && command.ep() == state.appliedEp();
    }

    /// `cmd.drainSeq = procDrainSeq[n] /\ cmd.drainSeq > procExpiredSeq[n]`: the node's current drain, not yet fenced
    /// by the local lease expiry.
    static boolean isUnfencedDrain(DrainState state, DrainInput.DrainCommand command) {
        return command.drainSeq() == state.drainSeq() && command.drainSeq() > state.expiredSeq();
    }

    /// `procRingEpoch[n] >= cmd.ringEp` (M-1(i)): the node applied the ring view the command was issued under.
    static boolean hasAppliedRingView(DrainState state, DrainInput.DrainCommand command) {
        return state.ringEpoch() >= command.ringEp();
    }

    /// Consumes every waiting command that can never start: one from an older boot, one the local lease expiry already
    /// fenced, or one for an older record epoch of a node no longer DRAINING.
    ///
    /// ```tla CommittedMembership:NodeDropStaleDrainCommand
    /// \* SIDE: node
    /// NodeDropStaleDrainCommand(n, cmd) ==
    ///     \* H-2: addressee consumes and drops stale DrainCommand on receipt (never recalled by sender)
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]
    ///     /\ cmd \in msgs
    ///     /\ cmd.type = "DrainCommand"
    ///     /\ cmd.to = n
    ///     /\ \/ cmd.boot < procBoot[n]
    ///        \/ cmd.drainSeq <= procExpiredSeq[n]
    ///        \/ (cmd.ep < procAppliedEp[n] /\ procPhase[n] # "DRAINING")
    ///     /\ msgs' = msgs \ {cmd}
    ///     /\ UNCHANGED nodeVars
    ///     /\ UNCHANGED leaderVars
    /// ```
    static DrainStep dropStaleDrainCommands(DrainState state) {
        return DrainStep.unchanged(state.withoutWaiting(command -> isStale(state, command)));
    }

    /// The guard of [#dropStaleDrainCommands] for one waiting command.
    static boolean isStale(DrainState state, DrainInput.DrainCommand command) {
        return command.boot() < state.boot() || command.drainSeq() <= state.expiredSeq() || (command.ep() < state.appliedEp() && !state.isDraining());
    }

    /// Ends the push with SAFE_HALT and consumes the acknowledgements it rests on. The guard's copy conjunct is the ONE
    /// enforcer of NoLastCopyLoss on the node: a node that holds a copy reports SAFE_HALT only after a PushAck addressed
    /// to it for its current drain arrived, so the leader never releases the last copy of the ring's data on its word.
    ///
    /// ```tla CommittedMembership:NodeSendDrainReportSafe
    /// \* SIDE: node
    /// NodeSendDrainReportSafe(n) ==
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]
    ///     /\ procPushing[n]
    ///     /\ procPhase[n] = "DRAINING"
    ///     /\ LET acks == {m \in msgs : m.type = "PushAck" /\ m.to = n /\ m.drainSeq = procDrainSeq[n]}
    ///        IN
    ///        /\ (~procHasCopy[n]) \/ (acks # {})
    ///        /\ LET rep == [type |-> "DrainReport", from |-> n, boot |-> procBoot[n],
    ///                       ep |-> procAppliedEp[n], drainSeq |-> procDrainSeq[n],
    ///                       outcome |-> "SAFE_HALT"]
    ///               newExp == IF procDrainSeq[n] > procExpiredSeq[n] THEN procDrainSeq[n] ELSE procExpiredSeq[n]
    ///           IN
    ///           \* Stop pushing BEFORE emitting DrainReport; consume ONLY PushAcks addressed to n.
    ///           \* M-3: remove <<n, boot>> from ringHadCopy ONLY when a receiver actually acked the copy!
    ///           /\ procPushing'    = [procPushing EXCEPT ![n] = FALSE]
    ///           /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = newExp]
    ///           /\ ringHadCopy'    = [ringHadCopy EXCEPT ![RingOf(n)] = IF acks # {} THEN @ \ {<<n, procBoot[n]>>} ELSE @]
    ///           /\ msgs'           = (msgs \ acks) \cup {rep}
    ///           /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
    ///                          procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
    ///                          procWriteView, procReadView, procAcceptedSeq, procHasCopy,
    ///                          crashDroppedCopy, procLastBallotSlot,
    ///                          procObservedVoters, procObservedBallots, procNoProgressTicks>>
    ///           /\ UNCHANGED leaderVars
    /// ```
    static DrainStep safeReport(DrainState state) {
        return isPushingDrain(state) && (!state.hasCopy() || hasCurrentAck(state))
               ? DrainStep.drainStep(state.pushEnded().withoutAcks(ack -> isCurrentAck(state, ack)),
                                     List.of(report(state, DrainOutcome.SAFE_HALT)))
               : DrainStep.unchanged(state);
    }

    /// Ends the push with AT_RISK when the push timer fires before any acknowledgement. It never recalls a PushReq
    /// already sent.
    ///
    /// ```tla CommittedMembership:NodeSendDrainReportAtRisk
    /// \* SIDE: node
    /// NodeSendDrainReportAtRisk(n) ==
    ///     \* H-2: NEVER recalls previously sent PushReq from msgs
    ///     /\ AllowAtRiskReport
    ///     /\ AllowTimeout
    ///     /\ procAlive[n]
    ///     /\ ~procCrashed[n]
    ///     /\ ~procLinkCut[n]
    ///     /\ procPushing[n]
    ///     /\ procPhase[n] = "DRAINING"
    ///     /\ procHasCopy[n]
    ///     /\ LET acks == {m \in msgs : m.type = "PushAck" /\ m.to = n /\ m.drainSeq = procDrainSeq[n]}
    ///        IN
    ///        /\ acks = {}
    ///        /\ LET rep == [type |-> "DrainReport", from |-> n, boot |-> procBoot[n],
    ///                       ep |-> procAppliedEp[n], drainSeq |-> procDrainSeq[n],
    ///                       outcome |-> "AT_RISK"]
    ///               newExp == IF procDrainSeq[n] > procExpiredSeq[n] THEN procDrainSeq[n] ELSE procExpiredSeq[n]
    ///           IN
    ///           /\ procPushing'    = [procPushing EXCEPT ![n] = FALSE]
    ///           /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = newExp]
    ///           /\ msgs'           = msgs \cup {rep}
    ///           /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
    ///                          procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
    ///                          procWriteView, procReadView, procAcceptedSeq, procHasCopy,
    ///                          ringHadCopy, crashDroppedCopy, procLastBallotSlot,
    ///                          procObservedVoters, procObservedBallots, procNoProgressTicks>>
    ///           /\ UNCHANGED leaderVars
    /// ```
    static DrainStep atRiskReport(DrainState state) {
        return isPushingDrain(state) && state.hasCopy() && !hasCurrentAck(state)
               ? DrainStep.drainStep(state.pushEnded(), List.of(report(state, DrainOutcome.AT_RISK)))
               : DrainStep.unchanged(state);
    }

    /// Consumes every received PushAck that no SAFE report can use: the push ended, or the ack is for another drain.
    ///
    /// ```tla CommittedMembership:NodeDropStalePushAck
    /// \* SIDE: node
    /// NodeDropStalePushAck(n, m) ==
    ///     \* H-2: addressee consumes stale PushAck on receipt (never recalled by sender)
    ///     /\ m \in msgs
    ///     /\ m.type = "PushAck"
    ///     /\ m.to = n
    ///     /\ (~procPushing[n] \/ m.drainSeq # procDrainSeq[n])
    ///     /\ msgs' = msgs \ {m}
    ///     /\ UNCHANGED nodeVars
    ///     /\ UNCHANGED leaderVars
    /// ```
    static DrainStep dropStalePushAcks(DrainState state) {
        return DrainStep.unchanged(state.withoutAcks(ack -> !state.pushing() || ack.drainSeq() != state.drainSeq()));
    }

    /// The local push lease expired: stop pushing, fence the drain (`procExpiredSeq`), and tell the leader the lease
    /// window elapsed. It consumes only the FenceRequest for this node; a FenceRequest for another node is refused.
    ///
    /// ```tla CommittedMembership:NodeExpireDrainLease
    /// \* SIDE: node
    /// NodeExpireDrainLease(n, m) ==
    ///     \* Local push-lease expiry (wall-clock expiry bound).
    ///     \* H-2: consumes ONLY FenceRequest m addressed to n; NEVER recalls DrainCommand/PushReq/PushAck!
    ///     /\ m \in msgs
    ///     /\ m.type = "FenceRequest"
    ///     /\ m.node = n
    ///     /\ LET newExp == IF m.drainSeq > procExpiredSeq[n] THEN m.drainSeq ELSE procExpiredSeq[n]
    ///            doneMsg == [type |-> "LeaseWindowElapsed", ring |-> m.ring,
    ///                        node |-> n, boot |-> m.boot, drainSeq |-> m.drainSeq]
    ///        IN
    ///        /\ procPushing'    = [procPushing EXCEPT ![n] = FALSE]
    ///        /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = newExp]
    ///        /\ msgs'           = (msgs \ {m}) \cup {doneMsg}
    ///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
    ///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
    ///                       procWriteView, procReadView, procAcceptedSeq, procHasCopy,
    ///                       ringHadCopy, crashDroppedCopy, procLastBallotSlot,
    ///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
    ///        /\ UNCHANGED leaderVars
    /// ```
    static DrainStep expireDrainLease(DrainState state, DrainInput.FenceRequest fence) {
        return fence.node()
                    .equals(state.node())
               ? DrainStep.drainStep(state.leaseExpired(fence.drainSeq()),
                                     List.of(DrainEffect.LeaseWindowElapsed.leaseWindowElapsed(fence.ring(),
                                                                                               fence.node(),
                                                                                               fence.boot(),
                                                                                               fence.drainSeq())))
               : DrainStep.unchanged(state);
    }

    /// `cmd.to = n`: a command for this node enters `waiting`; one for another node is refused.
    private static DrainStep receiveCommand(DrainState state, DrainInput.DrainCommand command) {
        return command.to()
                      .equals(state.node())
               ? settle(DrainStep.unchanged(state.withWaiting(command)))
               : DrainStep.unchanged(state);
    }

    /// `m.to = n`: an ack for this node enters `acks`; one for another node is refused.
    private static DrainStep receiveAck(DrainState state, DrainInput.PushAck ack) {
        return ack.to()
                  .equals(state.node())
               ? settle(DrainStep.unchanged(state.withAck(ack)))
               : DrainStep.unchanged(state);
    }

    /// The actions the state enables after an input, in the class's order.
    private static DrainStep settle(DrainStep step) {
        return step.then(NodeDrainGate::startDrainPush)
                   .then(NodeDrainGate::safeReport)
                   .then(NodeDrainGate::dropStaleDrainCommands)
                   .then(NodeDrainGate::dropStalePushAcks);
    }

    private static DrainStep pushStarted(DrainState state, DrainInput.DrainCommand command) {
        return DrainStep.drainStep(state.pushStarted(command), pushRequests(state, command));
    }

    /// `pushMsgs`: one PushReq per other node of the applied write view, none when the node holds no copy.
    private static List<DrainEffect> pushRequests(DrainState state, DrainInput.DrainCommand command) {
        return state.hasCopy()
               ? pushTargets(state).map(target -> pushRequest(state, target, command))
                            .toList()
               : List.of();
    }

    /// `procWriteView[n] \ {n}`.
    private static Stream<NodeId> pushTargets(DrainState state) {
        return state.writeView()
                    .stream()
                    .filter(target -> !target.equals(state.node()));
    }

    private static DrainEffect pushRequest(DrainState state, NodeId target, DrainInput.DrainCommand command) {
        return DrainEffect.PushReq.pushReq(state.node(),
                                           target,
                                           state.ring(),
                                           state.boot(),
                                           command.drainSeq(),
                                           state.ringEpoch());
    }

    /// `rep`: the DrainReport for the node's current drain, read from the state before the push ends.
    private static DrainEffect report(DrainState state, DrainOutcome outcome) {
        return DrainEffect.DrainReport.drainReport(state.node(),
                                                   state.boot(),
                                                   state.appliedEp(),
                                                   state.drainSeq(),
                                                   outcome);
    }

    /// `procPushing[n] /\ procPhase[n] = "DRAINING"`, shared by both reports.
    private static boolean isPushingDrain(DrainState state) {
        return state.pushing() && state.isDraining();
    }

    /// `acks # {}`: a PushAck addressed to this node for its current drain arrived.
    private static boolean hasCurrentAck(DrainState state) {
        return state.acks()
                    .stream()
                    .anyMatch(ack -> isCurrentAck(state, ack));
    }

    /// The model's `acks` comprehension: `m.to = n /\ m.drainSeq = procDrainSeq[n]`.
    private static boolean isCurrentAck(DrainState state, DrainInput.PushAck ack) {
        return ack.to()
                  .equals(state.node()) && ack.drainSeq() == state.drainSeq();
    }

    /// What the node's other actions wrote and the drain gate reads: the applied record (`procAppliedEp`, `procPhase`,
    /// `procDrainSeq`; `phase` is empty before the node applied a record), the applied ring view (`procRingEpoch`,
    /// `procWriteView`) and whether the node holds a copy of its ring's data (`procHasCopy`).
    record NodeView(long appliedEp,
                    Option<NodePhase> phase,
                    long drainSeq,
                    long ringEpoch,
                    Set<NodeId> writeView,
                    boolean hasCopy) {
        public NodeView {
            writeView = Set.copyOf(writeView);
        }

        public static NodeView nodeView(long appliedEp,
                                        Option<NodePhase> phase,
                                        long drainSeq,
                                        long ringEpoch,
                                        Set<NodeId> writeView,
                                        boolean hasCopy) {
            return new NodeView(appliedEp, phase, drainSeq, ringEpoch, writeView, hasCopy);
        }

        /// `procPhase[n] = "DRAINING"`.
        public boolean isDraining() {
            return phase.filter(NodePhase.DRAINING::equals)
                        .isPresent();
        }
    }

    /// The node-side drain state of node `node` (class javadoc, "Representation").
    record DrainState(NodeId node,
                      RingId ring,
                      long boot,
                      NodeView view,
                      boolean pushing,
                      long expiredSeq,
                      Set<DrainInput.DrainCommand> waiting,
                      Set<DrainInput.PushAck> acks) {
        public DrainState {
            waiting = Set.copyOf(waiting);
            acks = Set.copyOf(acks);
        }

        public static DrainState drainState(NodeId node,
                                            RingId ring,
                                            long boot,
                                            NodeView view,
                                            boolean pushing,
                                            long expiredSeq,
                                            Set<DrainInput.DrainCommand> waiting,
                                            Set<DrainInput.PushAck> acks) {
            return new DrainState(node, ring, boot, view, pushing, expiredSeq, waiting, acks);
        }

        DrainState withView(NodeView next) {
            return drainState(node, ring, boot, next, pushing, expiredSeq, waiting, acks);
        }

        DrainState withWaiting(DrainInput.DrainCommand command) {
            return drainState(node, ring, boot, view, pushing, expiredSeq, added(waiting, command), acks);
        }

        DrainState withAck(DrainInput.PushAck ack) {
            return drainState(node, ring, boot, view, pushing, expiredSeq, waiting, added(acks, ack));
        }

        DrainState withoutWaiting(Predicate<DrainInput.DrainCommand> consumed) {
            return drainState(node, ring, boot, view, pushing, expiredSeq, removed(waiting, consumed), acks);
        }

        DrainState withoutAcks(Predicate<DrainInput.PushAck> consumed) {
            return drainState(node, ring, boot, view, pushing, expiredSeq, waiting, removed(acks, consumed));
        }

        /// `procAppliedEp[n]`.
        long appliedEp() {
            return view.appliedEp();
        }

        /// `procPhase[n] = "DRAINING"`.
        boolean isDraining() {
            return view.isDraining();
        }

        /// `procDrainSeq[n]`.
        long drainSeq() {
            return view.drainSeq();
        }

        /// `procRingEpoch[n]`.
        long ringEpoch() {
            return view.ringEpoch();
        }

        /// `procWriteView[n]`.
        Set<NodeId> writeView() {
            return view.writeView();
        }

        /// `procHasCopy[n]`.
        boolean hasCopy() {
            return view.hasCopy();
        }

        /// `procPushing' = TRUE`, `msgs \ {cmd}`.
        DrainState pushStarted(DrainInput.DrainCommand command) {
            return drainState(node, ring, boot, view, true, expiredSeq, removed(waiting, command::equals), acks);
        }

        /// `procPushing' = FALSE`, `procExpiredSeq' = newExp` for the node's current drain.
        DrainState pushEnded() {
            return leaseExpired(drainSeq());
        }

        /// `procPushing' = FALSE`, `procExpiredSeq' = max(drainSeq, procExpiredSeq)`.
        DrainState leaseExpired(long drainSeq) {
            return drainState(node, ring, boot, view, false, Math.max(drainSeq, expiredSeq), waiting, acks);
        }

        private static <T> Set<T> added(Set<T> set, T element) {
            return Stream.concat(set.stream(),
                                 Stream.of(element))
                         .collect(Collectors.toUnmodifiableSet());
        }

        private static <T> Set<T> removed(Set<T> set, Predicate<T> consumed) {
            return set.stream()
                      .filter(consumed.negate())
                      .collect(Collectors.toUnmodifiableSet());
        }
    }

    /// What the drain gate reacts to: a model message addressed to this node, the push timer, or a new [NodeView].
    sealed interface DrainInput {
        /// The `DrainCommand` message `[to |-> n, boot, ep, drainSeq, ringEp]` the leader sent.
        record DrainCommand(NodeId to, long boot, long ep, long drainSeq, long ringEp) implements DrainInput {
            public static DrainCommand drainCommand(NodeId to, long boot, long ep, long drainSeq, long ringEp) {
                return new DrainCommand(to, boot, ep, drainSeq, ringEp);
            }
        }

        /// The `PushAck` message `[to |-> n, drainSeq]` a receiver sent for a PushReq.
        record PushAck(NodeId to, long drainSeq) implements DrainInput {
            public static PushAck pushAck(NodeId to, long drainSeq) {
                return new PushAck(to, drainSeq);
            }
        }

        /// The push timer fired with no acknowledgement (`AllowTimeout`): enables [NodeDrainGate#atRiskReport].
        record PushTimeout() implements DrainInput {
            public static PushTimeout pushTimeout() {
                return new PushTimeout();
            }
        }

        /// The `FenceRequest` message `[node |-> n, ring, boot, drainSeq]`: the node's push lease expired.
        record FenceRequest(NodeId node, RingId ring, long boot, long drainSeq) implements DrainInput {
            public static FenceRequest fenceRequest(NodeId node, RingId ring, long boot, long drainSeq) {
                return new FenceRequest(node, ring, boot, drainSeq);
            }
        }

        /// The node applied a newer record, ring view or copy state.
        record ViewApplied(NodeView view) implements DrainInput {
            public static ViewApplied viewApplied(NodeView view) {
                return new ViewApplied(view);
            }
        }
    }

    /// What a drain step asks of the outside world: the model's writes to `msgs`.
    sealed interface DrainEffect {
        /// The `PushReq` message `[from |-> n, to |-> dst, ring, boot, drainSeq, ringEp]`: push the copy to `to`.
        record PushReq(NodeId from, NodeId to, RingId ring, long boot, long drainSeq, long ringEp) implements DrainEffect {
            public static PushReq pushReq(NodeId from, NodeId to, RingId ring, long boot, long drainSeq, long ringEp) {
                return new PushReq(from, to, ring, boot, drainSeq, ringEp);
            }
        }

        /// The `DrainReport` message `[from |-> n, boot, ep, drainSeq, outcome]` to the leader.
        record DrainReport(NodeId from, long boot, long ep, long drainSeq, DrainOutcome outcome) implements DrainEffect {
            public static DrainReport drainReport(NodeId from,
                                                  long boot,
                                                  long ep,
                                                  long drainSeq,
                                                  DrainOutcome outcome) {
                return new DrainReport(from, boot, ep, drainSeq, outcome);
            }
        }

        /// The `LeaseWindowElapsed` message `[ring, node |-> n, boot, drainSeq]` to the leader.
        record LeaseWindowElapsed(RingId ring, NodeId node, long boot, long drainSeq) implements DrainEffect {
            public static LeaseWindowElapsed leaseWindowElapsed(RingId ring, NodeId node, long boot, long drainSeq) {
                return new LeaseWindowElapsed(ring, node, boot, drainSeq);
            }
        }
    }

    /// The result of one drain step: the next state and the effects it emits, in order.
    record DrainStep(DrainState state, List<DrainEffect> effects) {
        public DrainStep {
            effects = List.copyOf(effects);
        }

        public static DrainStep drainStep(DrainState state, List<DrainEffect> effects) {
            return new DrainStep(state, effects);
        }

        /// The step took no action.
        public static DrainStep unchanged(DrainState state) {
            return drainStep(state, List.of());
        }

        /// This step followed by `action` on its state: the effects of both, in order.
        DrainStep then(Function<DrainState, DrainStep> action) {
            return followedBy(action.apply(state));
        }

        private DrainStep followedBy(DrainStep next) {
            return drainStep(next.state(),
                             Stream.concat(effects.stream(),
                                           next.effects().stream()).toList());
        }
    }

    record unused() implements NodeDrainGate {}
}
