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

import java.util.stream.Stream;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetCodecs;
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
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import io.netty.handler.codec.quic.QuicSslContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.Pause.pause;
import static org.junit.jupiter.api.Assertions.fail;

/// The two silent-node test hooks of the transport, against real QUIC links between two nodes that redial each other (#4798).
/// `sever` is a cut cable: the link is evicted and stays down, because dials and Hellos meet silence. `blackhole` discards
/// messages only: its evicted link is back while the hook is still on. Every wait is a ceiling far above liveness TTL plus
/// reconcile tick (8 s + 5 s) and, for the way back, above the redial backoff cap (60 s).
@Timeout(300)
class QuicClusterNetworkSeverTest {
    private static final NodeId LOWER = new NodeId("aaa-sever");
    private static final NodeId HIGHER = new NodeId("zzz-sever");
    private static final List<NodeId> PEERS = List.of(LOWER, HIGHER);

    private static final TimeSpan AWAIT_TIMEOUT = TimeSpan.timeSpan(5).seconds();
    private static final TimeSpan PING_INTERVAL = TimeSpan.timeSpan(1).seconds();
    private static final TimeSpan HELLO_TIMEOUT = TimeSpan.timeSpan(2).seconds();
    private static final TimeSpan CONNECT_BOUND = TimeSpan.timeSpan(30).seconds();
    private static final TimeSpan EVICTION_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan RETURN_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STAYS_DOWN = TimeSpan.timeSpan(20).seconds();
    private static final Duration DIAL_SILENT = Duration.ofSeconds(3);

    private SliceCodec codec;
    private QuicSslContext serverSsl;
    private QuicSslContext clientSsl;
    private final Map<NodeId, NodeInfo> addresses = new ConcurrentHashMap<>();
    private final List<QuicClusterNetwork> networks = new ArrayList<>();

    @BeforeEach
    void setUp() {
        codec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), combinedCodecs());
        serverSsl = QuicTlsProvider.serverContext(ClusterTestTls.clusterTls("test-server"))
                                    .fold(_ -> fail("Server SSL failed"), ssl -> ssl);
        clientSsl = QuicTlsProvider.clientContext(ClusterTestTls.clusterTls("test-client"))
                                    .fold(_ -> fail("Client SSL failed"), ssl -> ssl);
    }

    @AfterEach
    void tearDown() {
        for (var network : networks) {
            network.stop().await(AWAIT_TIMEOUT);
        }
        networks.clear();
    }

    /// The lower id dials and the higher id accepts, so the two runs cut a dialing and an accepting node.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sever_evictedLinkStaysDown_untilTheCutIsTakenOff(boolean cutTheDialer) {
        var lower = createNetwork(LOWER);
        var higher = createNetwork(HIGHER);
        var victim = cutTheDialer ? lower : higher;

        link(lower, higher);
        victim.sever(true);
        awaitTrue(() -> !linked(lower, HIGHER) && !linked(higher, LOWER), EVICTION_BOUND, "both ends evict the cut link");
        var end = System.nanoTime() + STAYS_DOWN.nanos();

        while (System.nanoTime() < end) {
            assertThat(linked(lower, HIGHER) || linked(higher, LOWER)).as("no end holds a link while the cable is cut").isFalse();
            LockSupport.parkNanos(TimeSpan.timeSpan(5).millis().nanos());
        }

        victim.sever(false);
        awaitTrue(() -> linked(lower, HIGHER) && linked(higher, LOWER), RETURN_BOUND, "the link returns once the cut is off");
    }

    /// A refusal would be a signal of its own. The dial of the severed node and the dial towards it both stay unanswered.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sever_dialMeetsSilence_neverARefusal(boolean cutTheDialer) {
        var dialer = createNetwork(LOWER);
        var acceptor = createNetwork(HIGHER);
        var target = new InetSocketAddress("127.0.0.1", port(acceptor));

        (cutTheDialer ? dialer : acceptor).sever(true);
        var dial = dialer.clientForTests().connect(HIGHER, target, 1L);

        pause(DIAL_SILENT);
        assertThat(dial.isResolved()).as("the dial is neither answered nor refused").isFalse();
        assertThat(linked(acceptor, LOWER)).as("no Hello reached the acceptor").isFalse();
    }

    @Test
    void blackhole_evictedLinkComesBack_whileTheHookIsStillOn() {
        var lower = createNetwork(LOWER);
        var higher = createNetwork(HIGHER);

        link(lower, higher);
        var first = lower.activeConnectionForTests(HIGHER).fold(() -> fail("no link"), c -> c);

        higher.blackhole(true);
        awaitTrue(() -> lower.activeConnectionForTests(HIGHER).map(c -> c != first).or(false),
                  RETURN_BOUND,
                  "the evicted link is replaced while the node is still blackholed");
        assertThat(higher.isBlackholed()).isTrue();
    }

    private void link(QuicClusterNetwork lower, QuicClusterNetwork higher) {
        addresses.put(LOWER, nodeInfo(LOWER, port(lower)));
        addresses.put(HIGHER, nodeInfo(HIGHER, port(higher)));
        lower.connect(addresses.get(HIGHER));
        awaitTrue(() -> linked(lower, HIGHER) && linked(higher, LOWER), CONNECT_BOUND, "both ends hold the link");
    }

    private static boolean linked(QuicClusterNetwork network, NodeId peer) {
        return network.connectedPeers().contains(peer);
    }

    private static int port(QuicClusterNetwork network) {
        return network.boundPort().fold(() -> fail("not bound"), port -> port);
    }

    private static NodeInfo nodeInfo(NodeId id, int port) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("127.0.0.1", port).fold(_ -> fail("bad address"), a -> a));
    }

    private static void awaitTrue(BooleanSupplier condition, TimeSpan timeout, String what) {
        var deadline = System.nanoTime() + timeout.nanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(TimeSpan.timeSpan(50).millis().nanos());
        }
        fail("Timed out waiting for: " + what);
    }

    private QuicClusterNetwork createNetwork(NodeId nodeId) {
        var address = NodeAddress.nodeAddress("127.0.0.1", 19999).fold(_ -> fail("bad address"), a -> a);
        var selfInfo = NodeInfo.nodeInfo(nodeId, address);
        var topology = stubTopologyManager(selfInfo, HELLO_TIMEOUT);
        var network = new QuicClusterNetwork(topology, codec, codec, MessageRouter.mutable(), serverSsl, clientSsl);
        networks.add(network);
        network.startOnPort(0).await(AWAIT_TIMEOUT).onFailure(cause -> fail("start failed: " + cause.message()));
        return network;
    }

    private TopologyObserver stubTopologyManager(NodeInfo self, TimeSpan helloTimeout) {
        return new TopologyObserver() {
            @Override
            public org.pragmatica.lang.Unit setConsensusMembership(java.util.function.Predicate<NodeId> membership) { return org.pragmatica.lang.Unit.unit(); }

            @Override public NodeInfo self() {return self;}
            @Override public Option<NodeInfo> get(NodeId id) {
                return id.equals(self.id()) ? Option.some(self) : Option.option(addresses.get(id));
            }
            @Override public int clusterSize() {return 1;}
            @Override public Option<NodeId> reverseLookup(SocketAddress socketAddress) {return Option.empty();}
            @Override public Promise<Unit> start() {return Promise.unitPromise();}
            @Override public Promise<Unit> stop() {return Promise.unitPromise();}
            @Override public TimeSpan pingInterval() {return PING_INTERVAL;}
            @Override public TimeSpan helloTimeout() {return helloTimeout;}
            @Override public Option<TlsConfig> tls() {return Option.empty();}
            @Override public Option<NodeState> getState(NodeId id) {return Option.empty();}
            @Override public List<NodeId> topology() {return Stream.concat(Stream.of(self.id()), PEERS.stream()).distinct().toList();}
            @Override public void reconcile(NetworkServiceMessage.ConnectedNodesList connectedNodesList) {}
            @Override public void handleDiscoverNodes(NetworkMessage.DiscoverNodes discoverNodes) {}
            @Override public void handleDiscoveredNodes(NetworkMessage.DiscoveredNodes discoveredNodes) {}
        };
    }

    private static List<SliceCodec.TypeCodec<?>> combinedCodecs() {
        var all = new ArrayList<SliceCodec.TypeCodec<?>>();
        all.addAll(ConsensusCodecs.CODECS);
        all.addAll(NetCodecs.CODECS);
        return all;
    }
}
