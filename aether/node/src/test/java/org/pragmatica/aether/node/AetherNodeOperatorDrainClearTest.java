// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.MembershipTransitionRecord;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainPin;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.aether.node.assembly.DrainAssembly;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter;
import org.pragmatica.aether.node.assembly.LedgerIssuerHarness;
import org.pragmatica.aether.node.assembly.MirrorWriters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// #2063 — an operator drain entry ends with the departure it commanded. Before, only the drains the topology manager
/// started itself were ever cleared, so a drained node that rejoined under the same config-derived id was drained again.
///
/// #3980 D1 (INV-P'): the registry is a projection of the committed ledger head and membership, so these tests seed the LEDGER (the hand-built edges below) or
/// commit through the real writer (the nested suite), never the registry; the edge hooks re-project it. A node re-admitted under the same id before its
/// Gone commits is pinned again by the producer: the process-identity compare is the receiver's (`DrainHeadGateProcessIdentityTest`).
class AetherNodeOperatorDrainClearTest {
    private static final NodeId DRAINED = NodeId.nodeId("drained").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("other").unwrap();
    private static final long TOKEN = 7L;

    private static MembershipTransitionRecord transition(NodeId id, String from, String to) {
        return new MembershipTransitionRecord(id, from, to, "test", 1L, "core", 0L);
    }

    private static MembershipTransitionRecord transitionAt(NodeId id, String from, String to, long incarnation) {
        return new MembershipTransitionRecord(id, from, to, "test", incarnation, "core", 0L);
    }

    /// A writer over a store the test holds (the ledger the registry is projected from) and a membership state machine the test drives. The registry is
    /// pinned from the seeded ledger by the activation projection, as a leader that takes over would.
    private static final class Seeded {
        final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();
        final MembershipFsm fsm = MembershipFsm.membershipFsm();
        final DrainLedgerWriter writer;

        Seeded(long life, NodeId... queued) {
            var queue = Arrays.stream(queued).map(node -> entry(node, life)).toList();

            writer = MirrorWriters.over(registry, () -> Option.some(DrainLedger.drainLedger(queue, List.of())), () -> Option.some(fsm));
            writer.rederiveGone(writer.beginTenure(), Map::of);
        }

        private static OpenDrain entry(NodeId node, long life) {
            return OpenDrain.openDrain(node, AcceptId.acceptId(UUID.randomUUID()), TOKEN, Origin.OPERATOR, false, Option.none(), life);
        }

        Seeded memberAt(NodeId node, long incarnation) {
            fsm.onSwimHealthy(node, incarnation);
            return this;
        }

        Seeded deadAt(NodeId node, long incarnation) {
            fsm.onSwimHealthy(node, incarnation);
            fsm.onSwimDeparted(node, incarnation);
            return this;
        }
    }

    @Test
    void clearOperatorDrainOnDeath_clearsTheEntry_whenTheDrainedNodeReachesDead() {
        var seeded = new Seeded(1L, DRAINED).deadAt(DRAINED, 1L);

        assertThat(seeded.registry.isDrainRequested(DRAINED)).as("instrument: the head is pinned before the edge").isTrue();
        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transition(DRAINED, "Departing", "Dead"));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).isFalse();
        assertThat(seeded.registry.drainTargets()).isEmpty();
    }

    @Test
    void clearOperatorDrainOnDeath_keepsTheEntry_whileTheNodeIsOnlyDeparting() {
        var seeded = new Seeded(1L, DRAINED).memberAt(DRAINED, 1L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transition(DRAINED, "Member", "Departing"));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).isTrue();
    }

    @Test
    void clearOperatorDrainOnDeath_keepsTheEntry_whenDepartingRecoversToMember() {
        var seeded = new Seeded(1L, DRAINED).memberAt(DRAINED, 1L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transition(DRAINED, "Departing", "Member"));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).as("the command is still in flight; the leader must keep delivering it").isTrue();
    }

    /// #2315 F1: no edge into MEMBER clears an entry. The real `BootTokens` never replaces a recorded token (OperatorDrainRealTokensTest), so a restarted
    /// process cannot reach MEMBER under the drained id and its drain ends at DEAD; the producer never reads a token (INV-P': the receiver compares it).
    @Test
    void clearOperatorDrainOnDeath_keepsTheEntry_onAnEdgeIntoMember() {
        var seeded = new Seeded(1L, DRAINED).memberAt(DRAINED, 1L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transition(DRAINED, "Observed", "Member"));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).isTrue();
    }

    /// INV-P': one pin at most, the head's. The head's life ended (membership holds it Dead): nothing is pinned, and the entry QUEUED behind it is
    /// pinned in no slot until it is the head.
    @Test
    void clearOperatorDrainOnDeath_ofTheHead_pinsNothing_andTheQueuedEntryIsPinnedInNoSlot() {
        var seeded = new Seeded(1L, DRAINED, OTHER).deadAt(DRAINED, 1L).memberAt(OTHER, 1L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transition(DRAINED, "Departing", "Dead"));

        assertThat(seeded.registry.drainTargets()).isEmpty();
    }

    /// Failure input (c) at the edge: a DEAD edge of an old life arrives after a drain of a newer life was pinned. Membership holds the old life (2) Dead,
    /// which is below the head's life (9): the newer drain is not that life's.
    @Test
    void lateDeadEdgeOfAnOldLife_doesNotClearANewerLifesDrain() {
        var seeded = new Seeded(9L, DRAINED).deadAt(DRAINED, 2L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transition(DRAINED, "Departing", "Dead"));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).isTrue();
    }

    /// The edge out of DEAD re-projects; a head pinned at the re-admitted incarnation is the new life's and stays pinned.
    @Test
    void edgeOutOfDead_atTheHeadsOwnIncarnation_keepsTheEntry() {
        var seeded = new Seeded(5L, DRAINED).memberAt(DRAINED, 5L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transitionAt(DRAINED, "Dead", "Member", 5L));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).as("pinned at the re-admitted incarnation: the new life's drain").isTrue();
    }

    /// INV-P' replaces the "re-admitted at a later life than the pin => cleared" clause: the producer cannot tell the same process back from a new boot, so the
    /// head of an earlier life is pinned again after the re-admission, and the receiver (`processToken` against its boot token) refuses a different boot.
    @Test
    void edgeOutOfDead_atAHigherIncarnationThanThePin_pinsTheHead_theReceiverIsTheProcessGate() {
        var seeded = new Seeded(5L, DRAINED).memberAt(DRAINED, 6L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transitionAt(DRAINED, "Dead", "Member", 6L));

        assertThat(seeded.registry.pinOf(DRAINED).map(DrainPin::incarnation)).isEqualTo(Option.some(5L));
    }

    /// An edge that is neither into nor out of DEAD ends nothing, even at an incarnation above the pin's: the entry is ended by DEAD edges only.
    @Test
    void edgeBetweenLiveStates_atAnIncarnationAboveThePin_keepsTheEntry() {
        var seeded = new Seeded(1L, DRAINED).memberAt(DRAINED, 1L);

        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transitionAt(DRAINED, "Member", "Departing", 9L));
        DrainAssembly.clearOperatorDrainOnDeath(seeded.writer, transitionAt(DRAINED, "Departing", "Member", 9L));

        assertThat(seeded.registry.isDrainRequested(DRAINED)).isTrue();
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
    /// REAL [`MembershipFsm`] with the hook wired the way `AetherNode`'s `onTransition` listener wires it, over the real ledger writer
    /// ([`LedgerIssuerHarness`]): the drain enters through the writer's ACCEPT and then the FSM, as `DrainAssembly.drainPort` does.
    @Nested
    class DrivenThroughTheRealFsm {
        private static final TimeSpan FIRING_TIMEOUT = TimeSpan.timeSpan(80).millis();
        private static final TimeSpan LONG_TIMEOUT = TimeSpan.timeSpan(30).seconds();
        private static final TimeSpan BOUND = TimeSpan.timeSpan(30).seconds();

        private LedgerIssuerHarness h;
        private DrainCommandRegistry registry;

        private MembershipFsm fsmWithDepartureTimeout(TimeSpan departureTimeout) {
            var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                  System::currentTimeMillis,
                                                  Long.MAX_VALUE,
                                                  TimeSpan.timeSpan(40).millis(),
                                                  departureTimeout,
                                                  LONG_TIMEOUT);

            h = new LedgerIssuerHarness(fsm);
            registry = h.registry;
            fsm.onTransition(record -> DrainAssembly.clearOperatorDrainOnDeath(h.writer(), record));
            return fsm;
        }

        private void drain(MembershipFsm fsm, NodeId target) {
            h.operatorAccept(target).await(BOUND);
            fsm.onDrainRequested(target);
        }

        private void promoteCore(NodeId id) {
            h.admitted(id, TOKEN);
            h.labelled(id, "core");
        }

        @Test
        void drainedNode_whileDeparting_keepsTheEntry() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(DRAINED);
            drain(fsm, DRAINED);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Departing");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// The DEAD edge commits the Gone of the dead life (G45), which ends the entry: the re-admitted node is not told to drain again.
        @Test
        void drainedNode_thenDead_thenRejoined_isNotToldToDrainAgain() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(DRAINED);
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

            promoteCore(DRAINED);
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

            promoteCore(DRAINED);
            drain(fsm, DRAINED);
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();

            await().atMost(2, TimeUnit.SECONDS)
                   .untilAsserted(() -> assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member"));
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// A drain commanded on a node that is already DEAD is refused by the ledger (G45: the dead life is committed, the ACCEPT of it is `TargetGone`),
        /// so nothing is pinned, and the rejoin inherits nothing.
        @Test
        void drainCommandedOnDeadNode_isNotInheritedByTheRejoin() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(DRAINED);
            drain(fsm, DRAINED);
            fsm.onSwimDeparted(DRAINED, 2L);
            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Dead");

            assertThat(h.operatorAccept(DRAINED).await(BOUND).isFailure()).as("instrument: the ledger refuses a drain of the dead life").isTrue();
            assertThat(registry.isDrainRequested(DRAINED)).as("instrument: nothing leaked while DEAD").isFalse();

            fsm.onSwimHealthy(DRAINED, 9L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isFalse();
        }

        /// Failure input (b): the drain is refuted while in flight (a strictly newer incarnation of the SAME process) and the entry
        /// stays. A restarted process never reaches MEMBER under the drained id (real `BootTokens`, `OperatorDrainRealTokensTest`).
        @Test
        void drainedNode_refutedByTheSameProcess_keepsTheEntryWhileTheDrainIsInFlight() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(DRAINED);
            drain(fsm, DRAINED);

            fsm.onSwimHealthy(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Member");
            assertThat(registry.isDrainRequested(DRAINED)).isTrue();
        }

        /// The facts the registry is bound with are the ones production reads: the node's boot token from the token registry and
        /// the FSM's incarnation high-water mark for it; a node nobody knows is `0` on both.
        @Test
        void drainSubject_readsTheNodesBootTokenAndTheFsmIncarnation() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);
            var tokens = mock(BootTokens.class);
            var detector = mock(CoreSwimHealthDetector.class);

            when(tokens.tokenOf(DRAINED)).thenReturn(7L);
            when(detector.bootTokens()).thenReturn(Option.some(tokens));
            promoteCore(DRAINED);
            fsm.onSwimHealthy(DRAINED, 5L);
            var subject = DrainAssembly.drainSubject(detector, fsm);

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

        /// The head's DEAD edge ends the head (its Gone commits), and the entry queued behind it becomes the head and is the one pin.
        @Test
        void drainOfOneNode_neverClearsAnotherNodesEntry() {
            var fsm = fsmWithDepartureTimeout(LONG_TIMEOUT);

            promoteCore(DRAINED);
            promoteCore(OTHER);
            drain(fsm, DRAINED);
            drain(fsm, OTHER);
            assertThat(registry.drainTargets()).as("instrument: only the head is pinned").containsExactly(DRAINED);

            fsm.onSwimDeparted(DRAINED, 2L);

            assertThat(fsm.memberStates()).containsEntry(DRAINED, "Dead");
            assertThat(registry.drainTargets()).containsExactly(OTHER);
        }
    }
}
