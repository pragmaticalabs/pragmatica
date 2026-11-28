package org.pragmatica.dht;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTRebalancerTest.EventRecorder;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.lang.io.TimeSpan;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_B;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.DepartureDirectRuns.soleKey;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3345 reachability: can a stale drain-set entry that flaps strand the last copy, driven in the order production raises it?
///
/// The ring is {LOCAL, PEER_A, PEER_B}; LOCAL (the drainer) holds a key nobody else holds. The edges are the ones the membership
/// FSM raises on the drainer's listener (`MembershipAssembly` `onEnteredDeparting` / `onDepartingRecovery`):
///  1. the co-drainer PEER_A enters DEPARTING (an operator drain, `DrainAssembly.requestDrainThroughFsm`);
///  2. PEER_B, the only survivor, enters DEPARTING on the same path: the leader's drain command to it is undelivered, so the
///     leader's registry keeps naming it (`DrainAssembly.clearOperatorDrainOnDeath` clears it on DEAD only) and the drainer's drain
///     set, read from the leader's ping, names it too: a stale entry;
///  3. the drainer's departure push runs inside its drain window while PEER_B is still DEPARTING (the withdrawal of an
///     unacknowledged drain, `MembershipFsm.terminalizeIfStillDeparting`, fires only after the DEPARTING timeout);
///  4. the push resolves at its deadline; only then does PEER_B's DEPARTING end (the flap) and the drainer re-add it.
/// A flap that ends before the deadline is not this chain: the re-plan pages the recovered node (DepartureTopologyEdgeTest).
@Timeout(30)
class DHTDepartureStaleEntryFlapReachabilityTest {
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final String FIXED = "#3345 is fixed: the drainer no longer halts with the last copy while the survivor is "
                                        + "named in its drain set. Delete this tripwire and enable the @Disabled test beside it. ";

    /// TRIPWIRE, asserts TODAY's behaviour (#3345): the key is never sent to the survivor and the run resolves with it owed.
    @Test
    void staleEntryFlappingAcrossTheDeadline_drainerResolvesWithTheLastCopyOwed_today() {
        var flap = new Flap();

        flap.run();

        assertThat(flap.targets).as(FIXED + "targets of the push").doesNotContain(PEER_B);
        assertThat(flap.report.soleCopyAtRisk()).as(FIXED + "sole-copy keys at risk: %s", flap.report).isEqualTo(1);
        assertThat(flap.ringAfterRecovery).as("the flap ended: the survivor is back in the drainer's ring").contains(PEER_B);
    }

    @Disabled("#3345: enable when a drainer does not halt with the last copy while a named survivor flaps")
    @Test
    void staleEntryFlappingAcrossTheDeadline_survivorReceivesTheLastCopy() {
        var flap = new Flap();

        flap.run();

        assertThat(flap.targets).as("#3345: the survivor was sent the key. Report: %s", flap.report).contains(PEER_B);
        assertThat(flap.report.owed()).as("#3345: nothing is owed at the deadline. Report: %s", flap.report).isZero();
    }

    private static final class Flap {
        List<NodeId> targets = List.of();
        DeparturePushReport report = DeparturePushReport.COMPLETE;
        Set<NodeId> ringAfterRecovery = Set.of();

        void run() {
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            List.of(LOCAL, PEER_A, PEER_B).forEach(ring::addNode);

            var key = soleKey(ring, "t3345-flap");
            var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);

            node.putLocal(key, value("payload")).await();

            var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(PEER_B)
                                                                ? Reply.ACK
                                                                : Reply.DROP);
            var rebalancer = dhtRebalancer(node, network, RF1);
            var listener = DHTTopologyListener.dhtTopologyListener(node, rebalancer);

            network.ackVia(rebalancer::onMigrationDataAck);
            // the edges as production raises them, before the drain window opens
            listener.onNodeDeparting(PEER_A);
            listener.onNodeDeparting(PEER_B);

            var window = DepartureWindow.departureWindow(System.nanoTime() + ms(1_500).nanos());
            var tuning = new DeparturePushTuning(ms(100), ms(400), DeparturePushTuning.DEFAULT.reportAfter(), ms(200));

            report = rebalancer.pushOnDeparture(window, tuning, () -> Set.of(PEER_A, PEER_B), new EventRecorder(() -> {}))
                               .await()
                               .unwrap();
            targets = network.targets();
            // the flap ends after the drainer's push resolved
            listener.onNodeRecovered(PEER_B);
            ringAfterRecovery = Set.copyOf(node.ring().nodes());
        }
    }

    private static TimeSpan ms(long millis) {
        return timeSpan(millis).millis();
    }
}
