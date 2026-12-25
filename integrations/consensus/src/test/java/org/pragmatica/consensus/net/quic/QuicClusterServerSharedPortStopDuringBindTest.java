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

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.NetCodecs;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #3899 invariant 2: SWIM sees the shared socket only after the QUIC server's bind has settled, and a stop that wins the race
/// against the bind leaves no channel visible to SWIM and no orphan port (the #1456 ordering, now with a second reader of the
/// channel).
///
/// The interleaving is forced exactly as in [QuicClusterServerStopDuringBindTest]: `beforePublishForTest` parks the start in the
/// bound-but-not-published window on a latch, `stop()` runs to completion on the test thread, and only then does the gate open.
/// No sleep and no guessed ordering; the race is repeated, each round on a fresh server and a fresh port.
@Timeout(120)
class QuicClusterServerSharedPortStopDuringBindTest {
    private static final NodeId SERVER_NODE = NodeId.randomNodeId();
    private static final TimeSpan AWAIT_TIMEOUT = TimeSpan.timeSpan(30).seconds();
    private static final Duration RECLAIM_WAIT = Duration.ofSeconds(10);
    private static final long LATCH_WAIT_SECONDS = 30;
    private static final InetSocketAddress SWIM_TARGET = new InetSocketAddress("127.0.0.1", 9);
    private static final NodeAddress IDENTITY_ADDRESS = NodeAddress.nodeAddress("127.0.0.1", 19995)
                                                                   .fold(_ -> fail("bad address"), address -> address);

    private EventLoopGroup sharedGroup;

    @BeforeEach
    void setUp() {
        sharedGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        sharedGroup.shutdownGracefully().await(AWAIT_TIMEOUT.millis(), TimeUnit.MILLISECONDS);
    }

    @RepeatedTest(5)
    void stopRacingTheBind_leavesTheSharedPortEmpty_andTheUdpPortReclaimable() throws Exception {
        var sharedPort = SharedUdpPort.sharedUdpPort();
        var server = quicClusterServer(sharedPort);
        var reachedGate = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var gatePort = new AtomicInteger();
        var visibleAtGate = new AtomicReference<Boolean>();

        ((QuicClusterServerInstance) server).beforePublishForTest(port -> holdAtGate(port,
                                                                                     sharedPort,
                                                                                     gatePort,
                                                                                     visibleAtGate,
                                                                                     reachedGate,
                                                                                     release));

        var start = CompletableFuture.supplyAsync(() -> server.start(0).await(AWAIT_TIMEOUT));

        assertThat(reachedGate.await(LATCH_WAIT_SECONDS, TimeUnit.SECONDS)).as("start() must reach the bound-not-published gate").isTrue();
        assertThat(visibleAtGate.get()).as("SWIM must not see the channel before the bind is published").isFalse();
        assertThat(bindable(gatePort.get())).as("control: UDP %d is genuinely held at the gate", gatePort.get()).isFalse();

        server.stop().await(AWAIT_TIMEOUT).onFailure(cause -> fail("stop() failed: " + cause.message()));
        release.countDown();

        var started = start.get(LATCH_WAIT_SECONDS, TimeUnit.SECONDS);

        started.onSuccess(_ -> fail("start() must fail when stop() won the race"))
               .onFailure(cause -> assertThat(cause).isEqualTo(QuicTransportError.General.STOPPED_DURING_START));
        assertThat(sharedPort.boundPort().isEmpty()).as("a stopped server leaves nothing published").isTrue();
        assertThat(sharedPort.send(SWIM_TARGET, new byte[]{1}).isFailure()).as("SWIM cannot send through a stopped server").isTrue();
        pollUntil(() -> bindable(gatePort.get()), reclaimed -> reclaimed, RECLAIM_WAIT)
            .assertMet("UDP port %d reclaimable after stop-during-bind".formatted(gatePort.get()));
    }

    /// The ordinary lifecycle, as the control for the race above: published after the bind, cleared by stop.
    @Test
    void start_publishesTheBoundPort_andStopClearsIt() {
        var sharedPort = SharedUdpPort.sharedUdpPort();
        var server = quicClusterServer(sharedPort);

        assertThat(sharedPort.boundPort().isEmpty()).as("nothing is published before start").isTrue();

        server.start(0).await(AWAIT_TIMEOUT).onFailure(cause -> fail("start failed: " + cause.message()));

        assertThat(sharedPort.boundPort()).as("the shared port exposes the port the server bound").isEqualTo(server.boundPort());
        assertThat(sharedPort.boundPort().isPresent()).isTrue();

        server.stop().await(AWAIT_TIMEOUT).onFailure(cause -> fail("stop failed: " + cause.message()));

        assertThat(sharedPort.boundPort().isEmpty()).as("stop releases the channel from the shared port").isTrue();
    }

    /// The window the gate above cannot reach: the slot has accepted the channel, `stop()` runs, and only then does the publish to the
    /// shared port happen. The start succeeded (it was accepted before the stop), but the stopped server must leave nothing visible.
    @Test
    void stopBetweenAcceptAndSharedPublish_leavesTheSharedPortEmpty() {
        var sharedPort = SharedUdpPort.sharedUdpPort();
        var server = quicClusterServer(sharedPort);

        ((QuicClusterServerInstance) server).beforeSharedPublishForTest(() -> stopAndAwaitClosedSlot(server));

        server.start(0).await(AWAIT_TIMEOUT);

        pollUntil(() -> sharedPort.boundPort().isEmpty(), empty -> empty, RECLAIM_WAIT)
            .assertMet("a server stopped before its publish leaves nothing published");
        assertThat(sharedPort.send(SWIM_TARGET, new byte[]{1}).isFailure()).as("SWIM cannot send through it").isTrue();
    }

    /// `stop()` runs on its own thread: wait until it has closed the slot, so the publish that follows is deterministically the late one.
    private static void stopAndAwaitClosedSlot(QuicClusterServer server) {
        server.stop();
        pollUntil(server::boundPort, port -> port.isEmpty(), RECLAIM_WAIT).assertMet("stop() closed the server's slot");
    }

    /// The pipeline wiring, on the server's own socket: a SWIM frame sent to the port the QUIC server bound reaches the attached receiver
    /// (tag removed, sender kept) instead of the QUIC codec. This is what pins `QuicClusterServer` putting the demux ahead of the codec.
    @Test
    void swimFrame_sentToTheServersSocket_reachesTheAttachedReceiver_notTheQuicCodec() throws Exception {
        var sharedPort = SharedUdpPort.sharedUdpPort();
        var server = quicClusterServer(sharedPort);
        var received = new CompletableFuture<byte[]>();
        var from = new AtomicReference<InetSocketAddress>();
        var frame = new byte[]{4, 5, 6};

        sharedPort.attach((sender, bytes) -> {
            from.set(sender);
            received.complete(bytes);
        });
        server.start(0).await(AWAIT_TIMEOUT).onFailure(cause -> fail("start failed: " + cause.message()));

        try (var sender = HeldPort.udp()) {
            var datagram = new byte[]{(byte) UdpDemux.SWIM_TAG, 4, 5, 6};

            sender.send(new DatagramPacket(datagram, datagram.length, InetAddress.getLoopbackAddress(), server.boundPort().unwrap()));

            assertThat(received.get(LATCH_WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(frame);
            assertThat(from.get().getPort()).isEqualTo(sender.getLocalPort());
        } finally {
            server.stop().await(AWAIT_TIMEOUT);
        }
    }

    private static void holdAtGate(int port,
                                   SharedUdpPort sharedPort,
                                   AtomicInteger boundPort,
                                   AtomicReference<Boolean> visible,
                                   CountDownLatch reached,
                                   CountDownLatch release) {
        boundPort.set(port);
        visible.set(sharedPort.boundPort().isPresent());
        reached.countDown();

        try {
            release.await(LATCH_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private QuicClusterServer quicClusterServer(SharedUdpPort sharedPort) {
        var codec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), combinedCodecs());

        return QuicTlsProvider.serverContext(ClusterTestTls.clusterTls("shared-port-stop-during-bind"))
                              .fold(cause -> fail("Server SSL context creation failed: " + cause.message()),
                                    ssl -> QuicClusterServer.quicClusterServer(SERVER_NODE,
                                                                               IDENTITY_ADDRESS,
                                                                               Map.of(),
                                                                               codec,
                                                                               codec,
                                                                               QuicTransportMetrics.quicTransportMetrics(),
                                                                               ssl,
                                                                               Option.some(sharedGroup),
                                                                               (_, _, _) -> {},
                                                                               (_, _) -> {},
                                                                               BootTokens.bootTokens(0L),
                                                                               QuicLaneDataHandler.BackpressureSettler.NONE,
                                                                               sharedPort));
    }

    private static List<SliceCodec.TypeCodec<?>> combinedCodecs() {
        var all = new ArrayList<SliceCodec.TypeCodec<?>>();

        all.addAll(ConsensusCodecs.CODECS);
        all.addAll(NetCodecs.CODECS);

        return all;
    }

    private static boolean bindable(int port) {
        try (var socket = new DatagramSocket(port)) {
            return socket.isBound();
        } catch (SocketException taken) {
            return false;
        }
    }
}
