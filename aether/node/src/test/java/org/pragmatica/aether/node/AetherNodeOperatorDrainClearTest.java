// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.MembershipTransitionRecord;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainSubject;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.aether.node.assembly.DrainAssembly;
import org.pragmatica.aether.node.assembly.MirrorWriters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// #2063 — an operator drain entry ends with the departure it commanded. Before, only the drains the topology manager
/// started itself were ever cleared, so a drained node that rejoined under the same config-derived id was drained again.
class AetherNodeOperatorDrainClearTest {
    private static final NodeId DRAINED = NodeId.nodeId("drained").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("other").unwrap();

    private static MembershipTransitionRecord transition(NodeId id, String from, String to) {
        return new MembershipTransitionRecord(id, from, to, "test", 1L, "core", 0L);
    }

    @Test
    void clearOperatorDrainOnDeath_clearsTheEntry_whenTheDrainedNodeReachesDead() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.requestDrain(DRAINED);
        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transition(DRAINED, "Departing", "Dead"));

        assertThat(registry.isDrainRequested(DRAINED)).isFalse();
        assertThat(registry.drainTargets()).isEmpty();
    }

    @Test
    void clearOperatorDrainOnDeath_keepsTheEntry_whileTheNodeIsOnlyDeparting() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.requestDrain(DRAINED);
        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transition(DRAINED, "Member", "Departing"));

        assertThat(registry.isDrainRequested(DRAINED)).isTrue();
    }

    @Test
    void clearOperatorDrainOnDeath_keepsTheEntry_whenDepartingRecoversToMember() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.requestDrain(DRAINED);
        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transition(DRAINED, "Departing", "Member"));

        assertThat(registry.isDrainRequested(DRAINED)).as("the command is still in flight; the leader must keep delivering it").isTrue();
    }

    /// #2315 F1: no edge into MEMBER clears an entry, whatever the node's boot token reads afterwards. The real `BootTokens` never
    /// replaces a recorded token (OperatorDrainRealTokensTest), so a restarted process cannot reach MEMBER under the drained
    /// id and its drain ends at DEAD; a clear on a token change would be code only a substituted token can reach.
    @Test
    void clearOperatorDrainOnDeath_keepsTheEntry_onAnEdgeIntoMember_evenWhenTheBootTokenChanged() {
        var registry = DrainCommandRegistry.drainCommandRegistry();
        var token = new AtomicLong(1L);

        registry.bindSubject(DrainSubject.drainSubject(_ -> token.get(), _ -> 1L));
        registry.requestDrain(DRAINED);
        token.set(2L);
        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transition(DRAINED, "Observed", "Member"));

        assertThat(registry.isDrainRequested(DRAINED)).isTrue();
    }

    @Test
    void clearOperatorDrainOnDeath_clearsOnlyTheDeadNode() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.requestDrain(DRAINED);
        registry.requestDrain(OTHER);
        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transition(DRAINED, "Departing", "Dead"));

        assertThat(registry.drainTargets()).containsExactly(OTHER);
    }

    /// Failure input (c) at the edge: a DEAD edge of an old life arrives after a drain of a newer life was pinned. The edge
    /// names the life that ended (its incarnation), and the newer drain is not that life's.
    @Test
    void lateDeadEdgeOfAnOldLife_doesNotClearANewerLifesDrain() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> 9L));
        registry.requestDrain(DRAINED);

        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transition(DRAINED, "Departing", "Dead"));

        assertThat(registry.isDrainRequested(DRAINED)).isTrue();
    }

    private static MembershipTransitionRecord transitionAt(NodeId id, String from, String to, long incarnation) {
        return new MembershipTransitionRecord(id, from, to, "test", incarnation, "core", 0L);
    }

    /// The edge out of DEAD names the re-admitted incarnation, and a drain pinned at it or later is the new life's. Kills the
    /// edge passing an unbounded incarnation to the clear (which would end every drain on a re-admission).
    @Test
    void edgeOutOfDead_atAnIncarnationNotAbovePinnedOne_keepsTheEntry() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> 5L));
        registry.requestDrain(DRAINED);

        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transitionAt(DRAINED, "Dead", "Member", 5L));

        assertThat(registry.isDrainRequested(DRAINED)).as("pinned at the re-admitted incarnation: the new life's drain").isTrue();
    }

    /// The same edge at a later incarnation than the pin does clear it (the control for the test above: the edge reaches the clear).
    @Test
    void edgeOutOfDead_atAHigherIncarnationThanThePin_clearsTheEntry() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> 5L));
        registry.requestDrain(DRAINED);

        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transitionAt(DRAINED, "Dead", "Member", 6L));

        assertThat(registry.isDrainRequested(DRAINED)).isFalse();
    }

    /// An edge that is neither into nor out of DEAD ends nothing, even at an incarnation above the pin's: the entry is ended by
    /// DEAD edges only. Kills the out-of-DEAD branch applying to every other edge.
    @Test
    void edgeBetweenLiveStates_atAnIncarnationAboveThePin_keepsTheEntry() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> 1L));
        registry.requestDrain(DRAINED);

        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transitionAt(DRAINED, "Member", "Departing", 9L));
        DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), transitionAt(DRAINED, "Departing", "Member", 9L));

        assertThat(registry.isDrainRequested(DRAINED)).isTrue();
    }

    /// The transition listener is assembled inside `AetherNode.assemble`, which no unit test constructs; pin that the hook is
    /// called there with the node's own registry (same stripped-source approach as the death-edge wiring pins).
    @Test
    void transitionListener_callsTheClear_withTheNodesRegistry() {
        assertThat(NodeDepartureWiringTest.assemblyCode()).contains("clearOperatorDrainOnDeath(drainLedgerWriter,record);");
    }

    /// #2315: the identity facts are bound where the node is assembled, and the topology manager's drains go through the holder of
    /// their ids. No unit test builds the assembly, so pin the three seams: an unbound registry pins every drain at process and
    /// incarnation `0`, which no edge takes as evidence (the fix would be inert), a manager drain set by node id could not be
    /// cleared by id, and a drain observer without the untracked fact keeps tracking a node the FSM dropped without a DEAD edge, while one
    /// without the DEAD guard re-creates a mark for a node whose departure consumer already ran.
    @Test
    void assembly_bindsTheDrainSubject_wiresTheTopologyDrainIds_andEndsTrackingOnDead() {
        var code = NodeDepartureWiringTest.assemblyCode();

        assertThat(code).containsOnlyOnce("drainCommandRegistry.bindSubject(drainSubject(swimHealthDetector,membershipFsm));");
        assertThat(code).containsOnlyOnce("nodeReadyAgain(metricsCollector::reportedStates).or(nodeUntracked(membershipFsm))");
        assertThat(code).containsOnlyOnce("holdsDeadLife=nodeHoldsDeadLife(membershipFsm);");
        assertThat(code).containsOnlyOnce("setDrainSetObserver(drainSetObserver(alertManager,config.self(),drainEnded,holdsDeadLife))");
        // #3413 P10b: the leader's own-registry tick is gone; the observer is fed by the ping handler only (the line above is its one wiring).
        assertThat(code).doesNotContain("leaderOnlyDrainRecordTick");
        assertThat(code).doesNotContain("drainCommandRegistry::drainTargets,drainSetObserver(");
        assertThat(code).containsOnlyOnce("topologyDrains.sink(fsmDrainRequested(membershipFsmRef)),");
        assertThat(code).containsOnlyOnce("topologyDrains::clear,");
    }

    /// The tests above hand-build transition records, so they cannot see which edges a real FSM emits. These drive a
    /// REAL [`MembershipFsm`] with the hook wired the way `AetherNode`'s `onTransition` listener wires it, and enter the
    /// drain through `MirrorWriters.requestThroughFsm`, which stands for the production sink of `DrainAssembly.drainPort` (the ledger's ACCEPT first, then the FSM).
    @Nested
    class DrivenThroughTheRealFsm {
        private static final TimeSpan FIRING_TIMEOUT = TimeSpan.timeSpan(80).millis();
        private static final TimeSpan LONG_TIMEOUT = TimeSpan.timeSpan(30).seconds();

        private final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();
        private final AtomicLong process = new AtomicLong(1);

        private MembershipFsm fsmWithDepartureTimeout(TimeSpan departureTimeout) {
            var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                  System::currentTimeMillis,
                                                  Long.MAX_VALUE,
                                                  TimeSpan.timeSpan(40).millis(),
                                                  departureTimeout,
                                                  LONG_TIMEOUT);

            fsm.onTransition(record -> DrainAssembly.clearOperatorDrainOnDeath(MirrorWriters.over(registry), record));
            registry.bindSubject(DrainAssembly.drainSubject(detectorHoldingTokenOf(), fsm));
            return fsm;
        }

        /// The node's token registry as production reads it (`CoreSwimHealthDetector#bootTokens`); `process` stands for the
        /// boot token of the process the node id names now, and a test changes it to restart the node.
        private CoreSwimHealthDetector detectorHoldingTokenOf() {
            var tokens = mock(BootTokens.class);
            var detector = mock(CoreSwimHealthDetector.class);

            when(tokens.tokenOf(DRAINED)).thenAnswer(_ -> process.get());
            when(detector.bootTokens()).thenReturn(Option.some(tokens));
            return detector;
        }

        private void drain(MembershipFsm fsm, NodeId target) {
            MirrorWriters.requestThroughFsm(registry, new AtomicReference<>(fsm), target);
        }

        private static void promoteCore(MembershipFsm fsm, NodeId id) {
            fsm.onMemberDescriptor(NodeInfo.nodeInfo(id, new NodeAddress(id.id(), 6000), Map.of(NodeInfo.LABEL_ROLE, "core")));
            fsm.onSwimHealthy(id, 1L);
        }

        @Test
        void drainedNode_whileDeparting_keepsTheEntry() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Departing");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        @Test
        void drainedNode_thenDead_thenRejoined_isNotToldToDrainAgain() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            fsm.onSwimDeparted(DRAINED, 2L);
            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Dead");
            assertThat(registry.isDrainRequested(DRAINED)).isFalse();

            fsm.onSwimHealthy(DRAINED, 9L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isFalse();
        }

        /// The FSM's view refutes the drain (a strictly newer incarnation, as a live SWIM refutation produces) while the
        /// command is still in flight: the target has not necessarily received it yet. The entry must survive, or the
        /// leader stops pinging the DRAIN and the node never leaves (Ember `EmberPlannedDepartureAlertsTest`, the
        /// incarnation-refutation case, failed exactly so when the entry was cleared on this edge).
        @Test
        void drainedNode_recoveredByNewerIncarnation_keepsTheEntry() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();

            fsm.onSwimHealthy(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// #1054: a drain that never reached its target and has no death evidence is withdrawn from the membership view
        /// by the DEPARTING timeout, back to Member, through the timer rather than through a SWIM event. The command was
        /// never delivered, so the registry entry is exactly what lets the leader deliver it on a later ping.
        @Test
        void drainedNode_withdrawnUndeliveredByTheTimeout_keepsTheEntry() {
            var fsm = fsmWithDepartureTimeout(FIRING_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();

            await().atMost(2, TimeUnit.SECONDS)
                   .untilAsserted(() -> assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member"));
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// A drain commanded on a node that is already DEAD is ignored by the FSM, so no edge of its own ever ends it:
        /// the entry sits in the registry until the id rejoins. The rejoin edge (out of DEAD) must clear it.
        @Test
        void drainCommandedOnDeadNode_isNotInheritedByTheRejoin() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            fsm.onSwimDeparted(DRAINED, 2L);
            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Dead");

            drain(fsm, DRAINED);
            assertThat(fsm.memberStates()).as("instrument check: the FSM ignores a drain on a Dead node, leaving no edge")
                                          .containsEntry(DRAINED, "Dead");
            assertThat(registry.isDrainRequested(DRAINED)).as("instrument check: the leaked entry exists before the rejoin")
                                                          .isTrue();

            fsm.onSwimHealthy(DRAINED, 9L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isFalse();
        }

        /// Failure input (b): the drain is refuted while in flight (a strictly newer incarnation of the SAME process) and the entry
        /// stays. A restarted process never reaches MEMBER under the drained id (real `BootTokens`, `OperatorDrainRealTokensTest`).
        @Test
        void drainedNode_refutedByTheSameProcess_keepsTheEntryWhileTheDrainIsInFlight() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);

            fsm.onSwimHealthy(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// Control (e): the restart that does reach DEAD first. The DEAD edge ends the drain once, and the rejoin of the new
        /// process finds no entry.
        @Test
        void drainedNode_restartedAfterReachingDead_hasNoEntryForTheNewIncarnation() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            fsm.onSwimDeparted(DRAINED, 2L);
            process.set(2);
            fsm.onSwimHealthy(DRAINED, 9L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isFalse();
        }

        /// Failure input (h), the marked guess: process identity is the boot token, and an unknown token (`0`) is never evidence.
        /// A node with no known token that reaches DEAD and rejoins inherits no drain: the DEAD edges end it, token or not.
        @Test
        void unknownToken_drainedNodeRejoiningAfterDead_inheritsNoDrain() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            process.set(0);
            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            fsm.onSwimDeparted(DRAINED, 2L);
            fsm.onSwimHealthy(DRAINED, 9L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isFalse();
        }

        /// Failure input (h): no token on either side, MEMBER again before DEAD. A `0` event is no proof of a new process, so the
        /// live drain is not cleared.
        @Test
        void unknownToken_onBothSides_refutedBackToMember_keepsTheLiveDrain() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            process.set(0);
            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            fsm.onSwimHealthy(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// Failure input (h): the drain was pinned to a known token, and the token reads `0` when the node is MEMBER again (the
        /// registry lost it). `0` is not a different process; the live drain stays.
        @Test
        void tokenLostAfterThePin_backToMember_keepsTheLiveDrain() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            process.set(0);
            fsm.onSwimHealthy(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// Failure input (h): the drain was pinned while the token was still unknown (the boot window) and a token is known by the
        /// time the node is MEMBER again. An unknown pin is no proof of another process either.
        @Test
        void tokenFirstKnownAfterThePin_backToMember_keepsTheLiveDrain() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            process.set(0);
            promoteCore(fsm, DRAINED);
            drain(fsm, DRAINED);
            process.set(7);
            fsm.onSwimHealthy(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// The facts the registry is bound with are the ones production reads: the node's boot token from the token registry and
        /// the FSM's incarnation high-water mark for it; a node nobody knows is `0` on both.
        @Test
        void drainSubject_readsTheNodesBootTokenAndTheFsmIncarnation() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            fsm.onSwimHealthy(DRAINED, 5L);
            process.set(7);
            var subject = DrainAssembly.drainSubject(detectorHoldingTokenOf(), fsm);

            assertThat(subject.process().applyAsLong(DRAINED)).isEqualTo(7L);
            assertThat(subject.incarnation().applyAsLong(DRAINED)).isPositive().isEqualTo(fsm.memberIncarnations().get(DRAINED));
            assertThat(subject.incarnation().applyAsLong(OTHER)).isZero();
            assertThat(subject.process().applyAsLong(OTHER)).isZero();
        }

        @Test
        void drainSubject_withoutATokenRegistry_knowsNoProcess() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);
            var detector = mock(CoreSwimHealthDetector.class);

            when(detector.bootTokens()).thenReturn(Option.none());

            assertThat(DrainAssembly.drainSubject(detector, fsm).process().applyAsLong(DRAINED)).isZero();
        }

        @Test
        void drainOfOneNode_neverClearsAnotherNodesEntry() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(fsm, DRAINED);
            promoteCore(fsm, OTHER);
            drain(fsm, DRAINED);
            drain(fsm, OTHER);

            fsm.onSwimDeparted(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Dead");
            assertThat(registry.drainTargets()).containsExactly(OTHER);
        }
    }
}
