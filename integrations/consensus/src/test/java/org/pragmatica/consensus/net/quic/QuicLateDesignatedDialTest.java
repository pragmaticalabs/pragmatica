/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.net.quic;

import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.testing.Pause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #1578 — the la-5 shape from #1554's skewed cold start. The designated dialer (the LOWER id) dials a peer
/// that is not listening yet; the peer starts and dials back, so the pair is CONNECTED on the peer's link;
/// then the designated dial, retransmitted until the peer listens, would complete LATE (H10: "a late completion
/// still attaches") and supersede the live lane at both ends — a RECONNECT, and a second full handshake per
/// pair (#1554 measured 28 handshakes where 20 were needed).
///
/// Wanted: a late dial to a peer already CONNECTED never supersedes the live lane, and every lane still carries
/// traffic both ways afterwards. Mechanism (#1578 B2): the attach abandons our own dial while its QUIC handshake
/// is incomplete, so it never completes. Armed: exactly one dial was abandoned at the lower id — its own dial
/// was still pending when the peer's link attached — and each end attached exactly one connection.
@Timeout(90)
class QuicLateDesignatedDialTest {
    /// The peers this file talks to, listed in the stub topology so that they are core members, as in a formed cluster:
    /// a node outside `topology()` is not core, and broadcast, absent-peer dispatch and inbound readmission skip it.
    private static final List<NodeId> PEERS = Stream.of("ld-a", "ld-b")
            .map(NodeId::new)
            .toList();

    private static final TimeSpan AWAIT = TimeSpan.timeSpan(30).seconds();
    private static final TimeSpan PING_INTERVAL = TimeSpan.timeSpan(30).seconds();
    /// How long the peer stays down after the designated dial starts; #1554's la-5 booted 3 s late.
    private static final long PEER_START_DELAY_MS = 2_000L;
    /// After the gate opens, a live attempt's retransmitted Initial (PTO backoff ≈ 1, 2, 4 s) must have time to land and
    /// complete, so that a missing abandon is SEEN (a supersede and a second handshake), not missed.
    private static final long SETTLE_MS = 8_000L;
    private static final long ARMING_WAIT_MS = 2_000L;
    private static final List<String> SUPERSEDING_CAUSES = List.of(PeerState.CAUSE_ATTACH_SUPERSEDE,
                                                                   PeerState.CAUSE_ATTACH_STALE_REPLACE);

    private final List<QuicClusterNetwork> networks = new ArrayList<>();

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop().await(AWAIT));
        networks.clear();
    }

    @Test
    void designatedDialCompletingAfterThePeerDialedBack_neverSupersedesTheLiveLane() {
        var low = new NodeId("ld-a");
        var high = new NodeId("ld-b");
        var lowJournal = new CopyOnWriteArrayList<PeerTransitionRecord>();
        var highJournal = new CopyOnWriteArrayList<PeerTransitionRecord>();
        var toLow = new CopyOnWriteArrayList<LaneProbe>();
        var toHigh = new CopyOnWriteArrayList<LaneProbe>();
        var lowNet = network(low, toLow, lowJournal);
        var highNet = network(high, toHigh, highJournal);

        // The lower id reaches the peer through a gate that drops everything until the peer's link has attached.
        // Without it, a retransmitted Initial can reach the peer FIRST under load: the lower id's dial then completes
        // (legitimately — the peer's own dial becomes a DUPLICATE) and there is nothing to abandon, so the arming would
        // be timing. The gate makes the shape exact; opening it afterwards lets a NOT-abandoned dial complete and show.
        // #3830: the peer binds port 0 itself when it starts and the gate is pointed at the port it reports (`boundPort()`), so no port
        // is probed, closed and handed over: the gate holds the address the lower id dials until the peer exists.
        try (var gate = UdpGate.udpGate(0)) {
            start(lowNet, 0);
            lowNet.dialForTests(nodeInfo(high, gate.port()), false);
            Pause.pause(Duration.ofMillis(PEER_START_DELAY_MS));
            assertThat(lowNet.peerPhaseForTests(high))
                .as("arming: the lower id's dial is still pending when the peer starts")
                .isEqualTo(Option.some(PeerState.Phase.CONNECTING));
            start(highNet, 0);
            gate.retarget(highNet.boundPort().unwrap());
            highNet.dialForTests(nodeInfo(low, lowNet.boundPort().unwrap()), true);

            awaitTrue(() -> connected(lowNet, high) && connected(highNet, low), "both ends CONNECTED");
            waitUpTo(() -> lowNet.quicMetrics().dialAbandonedCount() == 1, ARMING_WAIT_MS);
            gate.open();
            Pause.pause(Duration.ofMillis(SETTLE_MS));

            // Asserted while the gate is still open: a link that went through it (only if a dial was NOT abandoned)
            // must be judged by these, not killed by the gate's close first.
            assertThat(causes(lowJournal)).as("the late dial never supersedes the live lane at the lower id")
                                          .doesNotContainAnyElementsOf(SUPERSEDING_CAUSES);
            assertThat(causes(highJournal)).as("... nor at the peer")
                                           .doesNotContainAnyElementsOf(SUPERSEDING_CAUSES);
            assertThat(lowNet.quicMetrics().handshakeTotalCount()).as("one connection attached at the lower id").isEqualTo(1);
            assertThat(highNet.quicMetrics().handshakeTotalCount()).as("... and at the peer").isEqualTo(1);
            assertThat(lowNet.quicMetrics().dialAbandonedCount())
                .as("arming: the lower id's own dial was still pending when the peer's link attached, and was abandoned")
                .isEqualTo(1);
            assertThat(lowNet.quicMetrics().handshakeFailureCount())
                .as("the abandoned dial is never reported as a connect failure of the CONNECTED peer")
                .isZero();

            Arrays.stream(StreamType.values())
                  .forEach(lane -> sendProbes(lane, lowNet, low, highNet, high));
            awaitTrue(() -> missing(toHigh, "low-to-high-").isEmpty(), "low -> high on every lane: missing " + missing(toHigh, "low-to-high-"));
            awaitTrue(() -> missing(toLow, "high-to-low-").isEmpty(), "high -> low on every lane: missing " + missing(toLow, "high-to-low-"));
        }
    }

    private static void waitUpTo(BooleanSupplier condition, long millis) {
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);

        while (System.nanoTime() < deadline && !condition.getAsBoolean()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    private static void sendProbes(StreamType lane, QuicClusterNetwork lowNet, NodeId low, QuicClusterNetwork highNet, NodeId high) {
        lowNet.send(high, LaneProbe.laneProbe(low, lane, "low-to-high-" + lane));
        highNet.send(low, LaneProbe.laneProbe(high, lane, "high-to-low-" + lane));
    }

    private static List<StreamType> missing(List<LaneProbe> received, String prefix) {
        return Arrays.stream(StreamType.values())
                     .filter(Predicate.not(lane -> received.stream()
                                                           .anyMatch(probe -> probe.marker().equals(prefix + lane))))
                     .toList();
    }

    private static List<String> causes(List<PeerTransitionRecord> journal) {
        return journal.stream()
                      .map(PeerTransitionRecord::cause)
                      .toList();
    }

    private static boolean connected(QuicClusterNetwork network, NodeId peer) {
        return network.peerPhaseForTests(peer)
                      .filter(phase -> phase == PeerState.Phase.CONNECTED)
                      .isPresent();
    }

    private static NodeInfo nodeInfo(NodeId id, int port) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("127.0.0.1", port).fold(_ -> fail("bad address"), a -> a));
    }

    private static void start(QuicClusterNetwork network, int port) {
        network.startOnPort(port).await(AWAIT).onFailure(cause -> fail("start failed: " + cause.message()));
    }

    private QuicClusterNetwork network(NodeId id, List<LaneProbe> sink, List<PeerTransitionRecord> journal) {
        var codec = LaneProbe.codec();
        var self = NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("127.0.0.1", 19993).fold(_ -> fail("bad address"), a -> a));
        var router = MessageRouter.mutable();
        var serverSsl = QuicTlsProvider.serverContext(ClusterTestTls.clusterTls("test-server"))
                                       .fold(_ -> fail("server ssl"), ssl -> ssl);
        var clientSsl = QuicTlsProvider.clientContext(ClusterTestTls.clusterTls("test-client"))
                                       .fold(_ -> fail("client ssl"), ssl -> ssl);

        router.addRoute(LaneProbe.class, sink::add);
        var network = new QuicClusterNetwork(stubTopology(self), codec, codec, router, serverSsl, clientSsl);

        network.setPeerTransitionListener(journal::add);
        networks.add(network);

        return network;
    }

    private static void awaitTrue(BooleanSupplier condition, String what) {
        var deadline = System.nanoTime() + AWAIT.nanos();

        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        fail("Timed out waiting for: " + what);
    }

    private static TopologyObserver stubTopology(NodeInfo self) {
        return new TopologyObserver() {
            @Override public Unit setConsensusMembership(Predicate<NodeId> membership) {return Unit.unit();}
            @Override public NodeInfo self() {return self;}
            @Override public Option<NodeInfo> get(NodeId id) {return id.equals(self.id()) ? Option.some(self) : Option.empty();}
            @Override public int clusterSize() {return 2;}
            @Override public Option<NodeId> reverseLookup(SocketAddress socketAddress) {return Option.empty();}
            @Override public Promise<Unit> start() {return Promise.unitPromise();}
            @Override public Promise<Unit> stop() {return Promise.unitPromise();}
            @Override public TimeSpan pingInterval() {return PING_INTERVAL;}
            @Override public TimeSpan helloTimeout() {return TimeSpan.timeSpan(5).seconds();}
            @Override public Option<TlsConfig> tls() {return Option.empty();}
            @Override public Option<NodeState> getState(NodeId id) {return Option.empty();}
            @Override public List<NodeId> topology() {return Stream.concat(Stream.of(self.id()), PEERS.stream()).distinct().toList();}
            @Override public void reconcile(NetworkServiceMessage.ConnectedNodesList connectedNodesList) {}
            @Override public void handleDiscoverNodes(NetworkMessage.DiscoverNodes discoverNodes) {}
            @Override public void handleDiscoveredNodes(NetworkMessage.DiscoveredNodes discoveredNodes) {}
        };
    }
}
