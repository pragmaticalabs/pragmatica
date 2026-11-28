// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.DepartureOutcome;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.node.assembly.DrainAssembly;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTMessage;
import org.pragmatica.dht.DHTNetwork;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.dht.DeparturePushObserver;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3345, driven in PRODUCTION order: a node that halts after its departure push while the only copy of a key has no holder that
/// outlives it. The existing twin (`DHTDepartureStaleEntryFlapReachabilityTest`) calls the topology listener by hand; here every
/// edge comes from the production component that raises it:
///
///  1. two operator drains enter through `DrainAssembly.requestDrainThroughFsm` (registry first, then the FSM): the draining node
///     `SELF` and the survivor `PEER`, whose DRAIN is never delivered, so it is never acknowledged;
///  2. the FSM's own `onEnteredDeparting` / `onDepartingRecovery` hooks drive `DHTTopologyListener`, wired as `MembershipAssembly`
///     wires them;
///  3. `SELF`'s `DrainProcedure` (the production class) runs `DhtDeparturePush` over the leader's drain set (the registry's
///     targets, as the ping carries them), inside its own drain window, and halts through its `jvmExit` seam
///     (`AetherNode`'s `Runtime.halt(EXIT_DRAINED)` is that seam in production);
///  4. the FSM's own DEPARTING timeout then withdraws the never-acknowledged drain of `PEER` (`terminalizeIfStillDeparting`,
///     `isWithdrawableDrain`): `PEER` is back as MEMBER, alive, serving, and `SELF` is gone.
///
/// Clock: `SharedScheduler`, `System.nanoTime` and `System.currentTimeMillis` are the production sources and have no seam, so the
/// run waits on events (latches), never on a sleep, and scales the two production windows: drain 30 s -> [#DRAIN_WINDOW],
/// DEPARTING timeout 15 s -> [#DEPARTURE_TIMEOUT]. Production's straddle needs `PEER` to enter DEPARTING in the LAST 15 s of the
/// 30 s window (t0 + 15 s >= start + 30 s); here the timeout exceeds the window, so the straddle holds for any entry time.
/// [taste, marked: the scale; settle by an Ember drain run at production timings]
@Timeout(60)
class DhtSoleCopyHaltProductionOrderTest {
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();
    private static final NodeId PEER = NodeId.nodeId("peer").unwrap();
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final TimeSpan DRAIN_WINDOW = timeSpan(6).seconds();
    private static final TimeSpan DEPARTURE_TIMEOUT = timeSpan(8).seconds();
    private static final TimeSpan JOIN_GRACE = timeSpan(30).seconds();
    private static final long AWAIT_SECONDS = 25;
    private static final String FIXED = "#3345 is fixed: a drained node no longer halts holding the last copy while a survivor is "
                                        + "named in the drain set. Delete this tripwire and enable the @Disabled test beside it. ";

    /// TRIPWIRE, asserts TODAY's behaviour (#3345): SELF halts, reports data at risk, and the survivor never received the key.
    @Test
    void drainerHaltsWithTheLastCopyWhileTheNamedSurvivorIsAlive_today() {
        var run = new Run();

        run.run();

        assertThat(run.halted).as(FIXED + "the drainer halted. Trace: %s", run.trace).isTrue();
        assertThat(run.deliveredAtHalt).as(FIXED + "keys the survivor held when the drainer halted. Trace: %s", run.trace).isEmpty();
        assertThat(run.outcome).as(FIXED + "the departure outcome").isEqualTo(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
        assertThat(run.survivorBackInRing).as("the survivor's drain was withdrawn: it is alive and back in the ring").isTrue();
    }

    /// INV-3345: a node never halts after a departure push while a key it holds sole-copy has no holder that outlives it.
    @Disabled("#3345: enable when a drainer does not halt holding the last copy while a named survivor is alive")
    @Test
    void drainerDoesNotHaltWhileTheLastCopyHasNoHolderThatOutlivesIt() {
        var run = new Run();

        run.run();

        assertThat(run.halted && !run.deliveredAtHalt.contains(run.keyText))
                .as("#3345: the drainer halted at its drain's end holding the only copy; survivor held %s; outcome %s; survivor alive "
                    + "and back in the ring: %s. Trace: %s",
                    run.deliveredAtHalt,
                    run.outcome,
                    run.survivorBackInRing,
                    run.trace)
                .isFalse();
    }

    private static final class Run {
        final List<String> trace = new ArrayList<>();
        final CountDownLatch haltLatch = new CountDownLatch(1);
        final CountDownLatch recoveredLatch = new CountDownLatch(1);
        final Survivor survivor = new Survivor();
        String keyText = "";
        boolean halted;
        Set<String> deliveredAtHalt = Set.of();
        DepartureOutcome outcome;
        boolean survivorBackInRing;

        void run() {
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            ring.addNode(SELF);
            ring.addNode(PEER);

            var key = soleKeyOf(ring);

            keyText = new String(key, StandardCharsets.UTF_8);

            var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, RF1);

            node.putLocal(key, "payload".getBytes(StandardCharsets.UTF_8)).await();

            var rebalancer = DHTRebalancer.dhtRebalancer(node, survivor, RF1);
            var listener = DHTTopologyListener.dhtTopologyListener(node, rebalancer);

            survivor.ackVia(rebalancer::onMigrationDataAck);

            var registry = DrainCommandRegistry.drainCommandRegistry();
            var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                  System::currentTimeMillis,
                                                  Long.MAX_VALUE,
                                                  timeSpan(40).millis(),
                                                  DEPARTURE_TIMEOUT,
                                                  JOIN_GRACE);

            fsm.onTransition(record -> DrainAssembly.clearOperatorDrainOnDeath(registry, record));
            // as MembershipAssembly wires the FSM edges to the DHT ring
            fsm.onEnteredDeparting(listener::onNodeDeparting);
            fsm.onDepartingRecovery(recovered -> recover(listener, recovered));

            var collector = mock(ClusterSyncCollector.class);

            when(collector.commandedDrainNodes()).thenAnswer(_ -> registry.drainTargets());

            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          _ -> {},
                                                          DhtDeparturePush.dhtDeparturePush(rebalancer,
                                                                                            collector,
                                                                                            SELF,
                                                                                            () -> _ -> DeparturePushObserver.noop()),
                                                          () -> halt(procedureRef.get()),
                                                          DRAIN_WINDOW);

            procedureRef.set(procedure);
            promoteCore(fsm, SELF);
            promoteCore(fsm, PEER);

            var ref = new AtomicReference<>(fsm);

            // the operator drains both nodes; the drain command reaches SELF (the ping), never PEER
            DrainAssembly.requestDrainThroughFsm(registry, ref, SELF);
            DrainAssembly.requestDrainThroughFsm(registry, ref, PEER);
            trace.add("states after the two drains: " + fsm.memberStates());
            procedure.initiate(DrainReason.COMMANDED);
            await(haltLatch, "SELF's halt");
            await(recoveredLatch, "PEER's withdrawn drain");
            survivorBackInRing = node.ring().nodes().contains(PEER);
            trace.add("final states: " + fsm.memberStates() + ", survivor in SELF's ring: " + survivorBackInRing);
        }

        private final AtomicReference<DrainProcedure> procedureRef = new AtomicReference<>();

        private void halt(DrainProcedure procedure) {
            halted = true;
            deliveredAtHalt = Set.copyOf(survivor.delivered.keySet());
            outcome = procedure.departureOutcome().or((DepartureOutcome) null);
            trace.add("SELF halted: survivor held " + deliveredAtHalt + ", outcome " + outcome);
            haltLatch.countDown();
        }

        private void recover(DHTTopologyListener listener, NodeId recovered) {
            listener.onNodeRecovered(recovered);
            trace.add("DEPARTING -> MEMBER (withdrawn) for " + recovered.id());
            if (recovered.equals(PEER)) {
                recoveredLatch.countDown();
            }
        }

        private void await(CountDownLatch latch, String what) {
            try {
                assertThat(latch.await(AWAIT_SECONDS, TimeUnit.SECONDS)).as("%s within %ss. Trace: %s", what, AWAIT_SECONDS, trace).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, e);
            }
        }

        private static void promoteCore(MembershipFsm fsm, NodeId id) {
            fsm.onMemberDescriptor(NodeInfo.nodeInfo(id, new NodeAddress(id.id(), 6000), Map.of(NodeInfo.LABEL_ROLE, "core")));
            fsm.onSwimHealthy(id, 1L);
        }

        private static byte[] soleKeyOf(ConsistentHashRing<NodeId> ring) {
            for (int i = 0; i < 20_000; i++) {
                var candidate = ("t3345-prod-" + i).getBytes(StandardCharsets.UTF_8);

                if (ring.nodesFor(candidate, 1).equals(List.of(SELF))) {
                    return candidate;
                }
            }
            throw new AssertionError("no RF-1 key held by SELF");
        }
    }

    /// The survivor PEER as the drainer's transport sees it: every acknowledged data page is applied and acked at once, and the
    /// keys it applied are recorded. The survivor is alive and not draining (its DRAIN never arrived), so its ack is a real one.
    private static final class Survivor implements DHTNetwork {
        final Map<String, Boolean> delivered = new ConcurrentHashMap<>();
        private final AtomicReference<java.util.function.Consumer<DHTMessage.MigrationDataAck>> ackSink = new AtomicReference<>(_ -> {});

        void ackVia(java.util.function.Consumer<DHTMessage.MigrationDataAck> sink) {
            ackSink.set(sink);
        }

        @Override
        public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message) {
            if (message instanceof DHTMessage.MigrationDataResponse response && response.ackRequested() && target.equals(PEER)) {
                response.entries().forEach(entry -> delivered.put(new String(entry.key(), StandardCharsets.UTF_8), true));
                ackSink.get().accept(new DHTMessage.MigrationDataAck(response.requestId(), target, true, 0L, 0L, false));
            }

            return Promise.success(new WriteOutcome.Sent(target));
        }
    }
}
