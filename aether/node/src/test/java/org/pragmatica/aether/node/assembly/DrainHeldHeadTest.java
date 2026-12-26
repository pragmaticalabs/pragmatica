// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.SwimObservation;

import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER_ID;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// A node that fell silent left the leader's DHT ring, and only a sign of life brings it back. A drain ordered in that time would keep it out until its end,
/// while the other nodes take it back (#4457). So the leader commands no drain of a node it holds as departing without an order: it commands
/// it when the node is a member again, and a node declared dead ends its drain. The machine of a drain that was never commanded waits for nothing; the machine
/// of one that an earlier leader may have commanded waits from the first sight of it.
class DrainHeldHeadTest {
    private static final long TOKEN = 7L;
    /// Cannot fire during a test.
    private static final TimeSpan NEVER = TimeSpan.timeSpan(10).minutes();
    private static final TimeSpan DRAIN_GRACE = TimeSpan.timeSpan(30).seconds();

    /// The store and the process tokens all leaders of a test share; its own state machine and writer take no part.
    private final LedgerIssuerHarness h = new LedgerIssuerHarness();

    /// One leader: its own membership, registry, DHT ring and ledger writer over the shared store, connected as production connects them.
    private final class Leader {
        private final AtomicLong nanos = new AtomicLong();
        private final AtomicBoolean silencesAAtItsPin = new AtomicBoolean();
        private final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry(nanos::get);
        private final ConsistentHashRing<NodeId> ring = ConsistentHashRing.consistentHashRing();

        private final DHTTopologyListener dht = DHTTopologyListener.dhtTopologyListener(DHTNode.dhtNode(LEADER_ID,
                                                                                                        memoryStorageEngine(),
                                                                                                        ring,
                                                                                                        DHTConfig.DEFAULT));

        private final MembershipFsm fsm;
        private final DrainLedgerWriter writer;
        private final TopologyAssembly.RegistryOrderedDrains machines;

        Leader(TimeSpan departureTimeout) {
            fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                              System::currentTimeMillis,
                                              Long.MAX_VALUE,
                                              NEVER,
                                              departureTimeout,
                                              DRAIN_GRACE,
                                              NEVER);
            registry.bindSubject(DrainAssembly.drainSubject(fsm));
            writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         h.applier(),
                                                         h.tokens,
                                                         registry,
                                                         () -> Option.some(fsm),
                                                         this::leadership);
            TopologyDrains.topologyDrains(writer,
                                          DrainRoster.drainRoster(() -> h.voters,
                                                                  () -> Option.some(fsm),
                                                                  h.typedStore(),
                                                                  Option::none))
                          .sink(fsm::onDrainRequested);
            machines = TopologyAssembly.RegistryOrderedDrains.registryOrderedDrains(registry,
                                                                                    _ -> false,
                                                                                    writer::queuedTargets,
                                                                                    node -> !"Dead".equals(state(node)),
                                                                                    fsm::drainWindow);
            fsm.onEnteredDeparting((node, cause) -> MembershipAssembly.followDeparture(dht, node, cause));
            fsm.onDepartingRecovery(this::recovered);
            fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(writer, edge));
            ring.addNode(LEADER_ID);
            List.of(A, B).forEach(this::joined);
        }

        private void recovered(NodeId node) {
            MembershipAssembly.followRecovery(dht, writer, node);
        }

        private void joined(NodeId node) {
            h.tokens.admit(node, TOKEN);
            fsm.onSwimHealthy(node, 1L);
            fsm.onMemberDescriptor(NodeInfo.nodeInfo(node,
                                                     NodeAddress.nodeAddress("host-x", 6000).unwrap(),
                                                     Map.of(NodeInfo.LABEL_ROLE, "core")));
            ring.addNode(node);
            assertThat(state(node)).as("instrument: joined").isEqualTo("Member");
        }

        /// Read by the writer on every projection and command, and once, when asked for, the moment at which A falls silent: after its pin.
        private long leadership() {
            if (registry.isDrainRequested(A) && silencesAAtItsPin.compareAndSet(true, false)) {
                silent(A);
            }

            return 0L;
        }

        private Leader takesOver() {
            writer.rederiveGone(writer.beginTenure(), fsm::deadLives);

            return this;
        }

        private void accepted(NodeId node) {
            assertThat(writer.accept(node,
                                     Origin.OPERATOR,
                                     freshAttempt(),
                                     writer.lifeOf(node),
                                     TargetRole.WORKER,
                                     () -> Budget.budget(h.voters, h.counted),
                                     Floor::none)
                             .await(BOUND)
                             .isSuccess()).as("instrument: ACCEPT of %s", node)
                      .isTrue();
        }

        private void silent(NodeId node) {
            fsm.onSwimSuspect(node, 1L);
            fsm.onDownHysteresisMet(node);
            assertThat(state(node)).as("instrument: silent").isEqualTo("Departing");
            assertThat(ring.nodes()).as("instrument: silence prunes the ring").doesNotContain(node);
        }

        private void acknowledged(NodeId node) {
            awaitOrdered(node);
            DrainAssembly.drainReportListener(fsm,
                                              registry::commandAcknowledged,
                                              _ -> {}).accept(node);
            assertThat(fsm.holdsAcknowledgedDrain(node)).as("instrument: the drain was acknowledged").isTrue();
        }

        /// SWIM's death pair, through the production route.
        private void dead(NodeId node) {
            MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.FaultyObserved(node, 1L), fsm);
            MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.DepartedObserved(node, 1L), fsm);
            assertThat(state(node)).as("instrument: death evidence").isEqualTo("Dead");
        }

        private String state(NodeId node) {
            return fsm.memberStates()
                      .get(node);
        }

        private void awaitOrdered(NodeId node) {
            awaited(() -> assertThat(state(node)).as("%s is ordered to leave", node)
                                    .isEqualTo("Departing"));
        }

        private void awaitOnlyCommanded(NodeId node) {
            awaited(() -> assertThat(registry.drainTargets()).as("the drain commanded")
                                    .containsExactly(node));
        }

        private void pass(TimeSpan time) {
            nanos.addAndGet(time.nanos());
        }
    }

    @Test
    void silentNode_isNotCommanded_andIsCommandedInTheRing_whenItIsAMemberAgain() {
        var leader = new Leader(NEVER).takesOver();

        leader.silent(A);
        leader.accepted(A);
        settle();
        assertThat(leader.registry.drainTargets()).as("no command while the node is silent").isEmpty();
        leader.fsm.onSwimHealthy(A, 2L);
        assertThat(leader.ring.nodes()).as("back in the ring").contains(A);
        leader.awaitOnlyCommanded(A);
        leader.awaitOrdered(A);
        leader.acknowledged(A);
        assertThat(leader.ring.nodes()).as("in the ring while it drains").contains(A);
    }

    /// The departure timeout bounds the wait. The machine waits for no drain, because there was none.
    @Test
    void silentNode_declaredDead_endsItsDrain_theNextOneStarts_andTheMachineIsNotHeld() {
        var leader = new Leader(TimeSpan.timeSpan(2).seconds()).takesOver();

        leader.silent(A);
        leader.accepted(A);
        leader.accepted(B);
        awaited(() -> assertThat(leader.state(A)).isEqualTo("Dead"));
        awaited(() -> assertThat(queueTargets(h.ledger())).as("the queue")
                                .containsExactly(B));
        leader.awaitOnlyCommanded(B);
        assertThat(leader.machines.mayStillRun(A)).as("never commanded").isFalse();
        assertThat(leader.machines.mayStillRun(B)).as("control: commanded").isTrue();
    }

    @Test
    void newLeader_silentNodeThatAcknowledgedTheOldOne_comesBack_andStaysInTheRingToTheEndOfItsDrain() {
        commandedByAnEarlierLeader();
        var leader = new Leader(NEVER);

        leader.silent(A);
        leader.takesOver();
        settle();
        assertThat(leader.registry.drainTargets()).as("held, whoever commanded it before").isEmpty();
        leader.fsm.onSwimHealthy(A, 2L);
        leader.awaitOnlyCommanded(A);
        leader.acknowledged(A);
        leader.fsm.onSwimHealthy(A, 3L);
        assertThat(leader.ring.nodes()).as("in the ring while it drains").contains(A);
        leader.dead(A);
        leader.awaitOnlyCommanded(B);
    }

    /// Held as a drain, but its machine waits: the new leader cannot know that the node was not commanded before.
    @Test
    void newLeader_silentNode_declaredDead_startsTheNextDrain_andItsMachineWaitsFromTheFirstSight() {
        commandedByAnEarlierLeader();
        var leader = new Leader(NEVER);
        var passed = TimeSpan.timeSpan(20).seconds();

        leader.silent(A);
        leader.takesOver();
        leader.pass(passed);
        leader.dead(A);
        leader.awaitOnlyCommanded(B);
        assertMachineOfAIsHeldFor(leader,
                                  leader.fsm.drainWindow().nanos() - passed.nanos());
    }

    @Test
    void newLeader_thatFindsTheNodeDead_startsTheNextDrain_andItsMachineWaitsFromTheFirstSight() {
        commandedByAnEarlierLeader();
        var leader = new Leader(NEVER);

        leader.dead(A);
        leader.takesOver();
        leader.awaitOnlyCommanded(B);
        assertMachineOfAIsHeldFor(leader,
                                  leader.fsm.drainWindow().nanos());
    }

    /// Membership is told of a command a moment after the projection. A node that falls silent in between is not ordered to leave.
    @Test
    void nodeSilentBetweenItsPinAndTheOrder_isNotOrdered_andIsCommandedInTheRing_whenItIsAMemberAgain() {
        var leader = new Leader(NEVER).takesOver();

        leader.silencesAAtItsPin.set(true);
        leader.accepted(A);
        settle();
        assertThat(leader.silencesAAtItsPin).as("instrument: A fell silent after its pin").isFalse();
        assertThat(leader.registry.drainTargets()).as("no command while the node is silent").isEmpty();
        leader.fsm.onSwimHealthy(A, 2L);
        assertThat(leader.ring.nodes()).as("back in the ring").contains(A);
        leader.awaitOnlyCommanded(A);
        leader.acknowledged(A);
        assertThat(leader.ring.nodes()).as("in the ring while it drains").contains(A);
    }

    /// The ledger is left with [A, B], A commanded and acknowledged at a leader that is gone.
    private void commandedByAnEarlierLeader() {
        var earlier = new Leader(NEVER).takesOver();

        earlier.accepted(A);
        earlier.accepted(B);
        earlier.awaitOnlyCommanded(A);
        earlier.acknowledged(A);
        earlier.writer.cancelRederive();
        assertThat(queueTargets(h.ledger())).as("instrument: the queue").containsExactly(A, B);
    }

    private static void assertMachineOfAIsHeldFor(Leader leader, long nanos) {
        leader.nanos.addAndGet(nanos - 1);
        assertThat(leader.machines.mayStillRun(A)).as("1 ns before the window ends").isTrue();
        leader.nanos.incrementAndGet();
        assertThat(leader.machines.mayStillRun(A)).as("the window has ended").isFalse();
    }

    /// Long enough for a call handed to the scheduler with no delay.
    private static void settle() {
        await().pollDelay(300, TimeUnit.MILLISECONDS).atMost(BOUND.millis(), TimeUnit.MILLISECONDS).until(() -> true);
    }

    private static void awaited(ThrowingRunnable assertion) {
        await().pollInterval(10, TimeUnit.MILLISECONDS)
             .atMost(BOUND.millis(),
                     TimeUnit.MILLISECONDS)
             .untilAsserted(assertion);
    }
}
