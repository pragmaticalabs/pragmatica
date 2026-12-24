// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.swim;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.handler.codec.quic.QuicSslContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.quic.QuicClusterNetwork;
import org.pragmatica.consensus.net.quic.QuicTlsProvider;
import org.pragmatica.consensus.net.quic.SharedUdpPort;
import org.pragmatica.consensus.net.quic.UdpDemux;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.SelfSignedCertificateProvider;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #3899: SWIM's socket, event loop and probing survive a rotation of the cluster certificate, whether the rotation succeeds or
/// fails. A real [QuicClusterNetwork] owns the socket and a real SWIM transport rides it; the peer is a plain UDP socket.
///
/// Mutation that reddens every test here: make the rotation stop the QUIC server and start a new one (the port is released and
/// the event loop SWIM's resolver runs on is shut down).
@Timeout(120)
class SwimCertificateRotationTest {
    private static final TimeSpan AWAIT = TimeSpan.timeSpan(20).seconds();
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final int RECEIVE_TIMEOUT_MS = 5_000;
    private static final byte[] FRAME = {10, 20, 30};

    private final AtomicInteger received = new AtomicInteger();
    private QuicClusterNetwork network;
    private SharedUdpPort port;
    private SwimTransport swim;
    private DatagramSocket peer;

    @BeforeEach
    void setUp() throws Exception {
        network = new QuicClusterNetwork(topology(),
                                         mock(Serializer.class),
                                         mock(Deserializer.class),
                                         MessageRouter.mutable(),
                                         serverSsl("rotation-server"),
                                         clientSsl("rotation-client"));
        network.start().await(AWAIT).onFailure(cause -> fail("network start failed: " + cause.message()));
        port = network.sharedUdpPort().or(() -> fail("the QUIC network shares its port"));
        swim = newTransport();
        peer = HeldPort.udp();
        peer.setSoTimeout(RECEIVE_TIMEOUT_MS);
    }

    @AfterEach
    void tearDown() {
        swim.stop().await(AWAIT);
        network.stop().await(AWAIT);
        peer.close();
    }

    /// The SWIM resolver runs on the socket's event loop: a probe to a member known only by host name needs that loop alive.
    @Test
    void probeToAnUnresolvedAddress_isStillSent_afterARotation() throws Exception {
        startSwim();
        assertProbeArrives("control: before the rotation");

        rotate("rotated").await(AWAIT).onFailure(cause -> fail("rotation failed: " + cause.message()));

        assertProbeArrives("after the rotation");
    }

    /// SWIM must not fall silent while a rotation is in flight: a peer suspects a node that answers no probe within its timeout.
    @Test
    void datagrams_flowBothWays_duringAndAfterEveryRotation() throws Exception {
        startSwim();

        for (var round = 1; round <= 3; round++) {
            var rotation = rotate("rotated-" + round);

            do {
                assertFlowsBothWays("rotation " + round);
            } while (!rotation.isResolved());
            rotation.await(AWAIT).onFailure(cause -> fail("rotation failed: " + cause.message()));
            assertFlowsBothWays("after rotation " + round);
        }
    }

    /// The rotation is made to fail by a CLIENT context in the server's place, which the QUIC codec refuses.
    @Test
    void failedRotation_leavesSwimSendingAndReceiving_andTheNextRotationSucceeds() throws Exception {
        startSwim();

        var failed = network.rotateCertificate(clientSsl("not-a-server"), clientSsl("rotated-client")).await(AWAIT);

        assertThat(failed.isFailure()).as("control: the rotation failed: %s", failed).isTrue();
        assertFlowsBothWays("after the failed rotation");
        assertProbeArrives("after the failed rotation");

        rotate("rotated-again").await(AWAIT).onFailure(cause -> fail("the next rotation must succeed: " + cause.message()));
        assertFlowsBothWays("after the next rotation");
    }

    /// A SWIM start that falls into a rotation finds the socket bound: were it refused, a healthy node would be failed.
    @Test
    void swimStart_duringARotation_attaches() throws Exception {
        var rotation = rotate("rotated");

        startSwim();
        rotation.await(AWAIT).onFailure(cause -> fail("rotation failed: " + cause.message()));

        assertFlowsBothWays("SWIM started during the rotation");
        assertProbeArrives("SWIM started during the rotation");
    }

    private void startSwim() {
        swim.start((_, _) -> received.incrementAndGet()).await(AWAIT).onFailure(cause -> fail("SWIM start failed: " + cause.message()));
    }

    private Promise<Unit> rotate(String name) {
        return network.rotateCertificate(serverSsl(name + "-server"), clientSsl(name + "-client"));
    }

    private void assertProbeArrives(String when) throws Exception {
        var target = InetSocketAddress.createUnresolved("localhost", peer.getLocalPort());

        swim.send(target, SwimMessage.Ping.ping(NodeId.randomNodeId(), 1L, List.of()))
            .await(AWAIT)
            .onFailure(cause -> fail(when + ": probe to an unresolved address failed: " + cause.message()));
        receiveAtPeer();
    }

    private void assertFlowsBothWays(String when) throws Exception {
        port.send(new InetSocketAddress(InetAddress.getLoopbackAddress(), peer.getLocalPort()), FRAME)
            .onFailure(cause -> fail(when + ": SWIM cannot send: " + cause.message()));
        receiveAtPeer();

        var before = received.get();

        peer.send(taggedFrame(port.boundPort().or(() -> fail(when + ": the shared port is not bound"))));
        pollUntil(received::get, count -> count > before, WAIT).assertMet(when + ": SWIM receives the peer's datagram");
    }

    /// Fails with a `SocketTimeoutException` when nothing arrives.
    private void receiveAtPeer() throws Exception {
        var datagram = new DatagramPacket(new byte[64], 64);

        peer.receive(datagram);
        assertThat(datagram.getData()[0]).as("the datagram carries the SWIM tag").isEqualTo((byte) UdpDemux.SWIM_TAG);
    }

    private static DatagramPacket taggedFrame(int targetPort) {
        var bytes = new byte[]{(byte) UdpDemux.SWIM_TAG, 1, 2, 3};

        return new DatagramPacket(bytes, bytes.length, InetAddress.getLoopbackAddress(), targetPort);
    }

    private SwimTransport newTransport() {
        var serializer = mock(Serializer.class);
        var deserializer = mock(Deserializer.class);

        when(serializer.encode(any())).thenReturn(FRAME);
        when(deserializer.decode(any(byte[].class))).thenReturn(SwimMessage.Ping.ping(NodeId.randomNodeId(), 1L, List.of()));

        return NettySwimTransport.nettySwimTransport(serializer, deserializer, GossipEncryptor.none(), port)
                                 .fold(cause -> fail("factory failed: " + cause.message()), built -> built);
    }

    /// Port 0 (the OS assigns one) is not a valid cluster address, so the factory refuses it; the test binds it to need no fixed port.
    private static TopologyObserver topology() {
        var self = NodeInfo.nodeInfo(new NodeId("swim-rotation"), new NodeAddress("127.0.0.1", 0));
        var topology = mock(TopologyObserver.class);

        when(topology.self()).thenReturn(self);
        when(topology.get(any())).thenReturn(Option.empty());
        when(topology.getState(any())).thenReturn(Option.empty());
        when(topology.reverseLookup(any())).thenReturn(Option.empty());
        when(topology.tls()).thenReturn(Option.empty());
        when(topology.clusterSize()).thenReturn(1);
        when(topology.pingInterval()).thenReturn(TimeSpan.timeSpan(30).seconds());
        when(topology.helloTimeout()).thenReturn(TimeSpan.timeSpan(5).seconds());

        return topology;
    }

    private static QuicSslContext serverSsl(String name) {
        return QuicTlsProvider.serverContext(tls(name)).fold(cause -> fail("server ssl: " + cause.message()), ssl -> ssl);
    }

    private static QuicSslContext clientSsl(String name) {
        return QuicTlsProvider.clientContext(tls(name)).fold(cause -> fail("client ssl: " + cause.message()), ssl -> ssl);
    }

    private static TlsConfig tls(String nodeId) {
        return SelfSignedCertificateProvider.selfSignedCertificateProvider("swim-rotation-secret".getBytes(StandardCharsets.UTF_8))
                                            .flatMap(provider -> TlsConfig.fromProvider(provider, nodeId, "localhost"))
                                            .fold(cause -> fail("tls: " + cause.message()), config -> config);
    }
}
