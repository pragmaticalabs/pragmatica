// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.swim;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.quic.SharedUdpPort;
import org.pragmatica.consensus.net.quic.UdpDemux;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #3899: the SWIM transport on the cluster's shared UDP socket. Real UDP in, real demux and real transport; the socket stands in for
/// the QUIC server's (see [SharedSocketFixture]), with a recorder where the QUIC codec would be.
///
/// Pins: SWIM starts only after the shared bind (invariant 2), SWIM decrypts off the socket's event loop (invariant 4), a SWIM-only
/// blackhole drops SWIM and leaves QUIC's datagrams flowing (invariant 3), and neither protocol ever sees the other's datagrams
/// (invariant 1).
class NettySwimTransportSharedPortTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final byte[] FRAME = {10, 20, 30};
    private static final int QUIC_LONG_HEADER_FIRST_BYTE = 0xC0;

    private final SharedUdpPort port = SharedUdpPort.sharedUdpPort();
    private final List<Thread> decryptThreads = new CopyOnWriteArrayList<>();
    private final AtomicInteger decrypted = new AtomicInteger();
    private final CountDownLatch firstDecrypt = new CountDownLatch(1);
    private final AtomicReference<SwimTransport> transport = new AtomicReference<>();
    /// When set, a decrypt parks on this latch (after being recorded), so the receive queue can be filled behind it.
    private final AtomicReference<CountDownLatch> blockDecryptOn = new AtomicReference<>();
    /// Runs inside every decrypt, on the receive thread, as the gossip-key divergence gate does.
    private final AtomicReference<Runnable> onDecrypt = new AtomicReference<>(() -> {});
    private SharedSocketFixture socket;

    @AfterEach
    void tearDown() {
        var running = transport.get();

        if (running != null) {
            running.stop().await();
        }
        if (socket != null) {
            socket.close();
        }
    }

    @Test
    void start_beforeTheSharedBind_failsNotStarted_andSucceedsOnceTheSocketIsPublished() throws Exception {
        var swim = newTransport();

        swim.start((_, _) -> {}).await()
            .onSuccess(_ -> fail("SWIM must not start before the shared socket is bound"))
            .onFailure(cause -> assertThat(cause).isEqualTo(SwimError.General.TRANSPORT_NOT_STARTED));
        assertThat(port.hasReceiver()).as("a refused start leaves nothing attached").isFalse();

        socket = SharedSocketFixture.boundAndPublished(port);

        swim.start((_, _) -> {}).await().onFailure(cause -> fail("start after the bind must succeed: " + cause.message()));
        assertThat(port.hasReceiver()).isTrue();
        assertThat(swim.boundPort()).as("SWIM reports the shared socket's port, not one of its own").isEqualTo(Option.some(socket.udpPort()));
    }

    @Test
    void decrypt_runsOffTheSocketEventLoop_onTheSwimReceiveThread() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        startSwim();

        try (var sender = HeldPort.udp()) {
            send(sender, UdpDemux.SWIM_TAG, FRAME);
            // control: a QUIC-looking datagram runs its read on the socket's event loop, so the loop thread is identifiable
            send(sender, QUIC_LONG_HEADER_FIRST_BYTE, FRAME);

            assertThat(firstDecrypt.await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("the SWIM frame must reach decrypt").isTrue();

            var quicRead = socket.quicReads().poll(WAIT.toSeconds(), TimeUnit.SECONDS);

            assertThat(quicRead).as("control: the QUIC-looking datagram must reach the QUIC side").isNotNull();
            var loop = port.eventLoop().or(() -> fail("the shared socket must be published"));

            assertThat(loop.inEventLoop(quicRead.thread())).as("control: the recorder ran on the socket's event loop").isTrue();
            assertThat(decryptThreads).hasSize(1);
            assertThat(loop.inEventLoop(decryptThreads.getFirst())).as("SWIM decryption must not run on the QUIC event loop").isFalse();
            assertThat(decryptThreads.getFirst().getName()).isEqualTo("swim-receive");
        }
    }

    @Test
    void quicDatagram_neverReachesSwim_andSwimFrame_neverReachesTheQuicSide() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        startSwim();

        try (var sender = HeldPort.udp()) {
            send(sender, QUIC_LONG_HEADER_FIRST_BYTE, FRAME);
            send(sender, UdpDemux.SWIM_TAG, FRAME);

            assertThat(firstDecrypt.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(socket.quicReads().poll(WAIT.toSeconds(), TimeUnit.SECONDS)).as("the QUIC datagram reached QUIC").isNotNull();
            // Both datagrams were handled by the one event loop in arrival order, so by now each has been routed.
            assertThat(decrypted.get()).as("SWIM saw exactly its own frame, not the QUIC packet").isEqualTo(1);
            assertThat(socket.quicReads()).as("QUIC's decoder saw no SWIM frame").isEmpty();
        }
    }

    @Test
    void blackhole_dropsSwimOnly_whileQuicDatagramsKeepFlowing() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        var swim = startSwim();

        swim.blackhole(true);

        try (var sender = HeldPort.udp()) {
            send(sender, UdpDemux.SWIM_TAG, FRAME);
            send(sender, QUIC_LONG_HEADER_FIRST_BYTE, FRAME);

            assertThat(socket.quicReads().poll(WAIT.toSeconds(), TimeUnit.SECONDS)).as("QUIC datagrams are not blackholed").isNotNull();
            assertThat(decrypted.get()).as("the SWIM frame sent before it was dropped before decrypt").isZero();

            swim.blackhole(false);
            send(sender, UdpDemux.SWIM_TAG, FRAME);

            assertThat(firstDecrypt.await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("control: SWIM flows again once cleared").isTrue();
        }
    }

    @Test
    void stop_detachesTheReceiver_soALateFrameIsCountedUnattached_notDecrypted() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        var swim = startSwim();

        swim.stop().await().onFailure(cause -> fail("stop must succeed: " + cause.message()));

        assertThat(port.hasReceiver()).isFalse();
        try (var sender = HeldPort.udp()) {
            send(sender, UdpDemux.SWIM_TAG, FRAME);

            pollUntil(port::unattachedCount, count -> count >= 1, WAIT).assertMet("a frame after stop is counted unattached");
            assertThat(decrypted.get()).isZero();
        }
    }

    /// A node stop can begin and run inline on the receive thread (the gossip-key divergence gate exits from a decrypt), and that
    /// thread goes on to stop the node's storage. An interrupt left on it would fail every later wait and close the files it writes.
    @Test
    void stop_onTheReceiveThread_doesNotLeaveThatThreadInterrupted() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        var swim = startSwim();
        var interruptedAfterStop = new CompletableFuture<Boolean>();

        onDecrypt.set(() -> {
            swim.stop();
            interruptedAfterStop.complete(Thread.currentThread().isInterrupted());
        });

        try (var sender = HeldPort.udp()) {
            send(sender, UdpDemux.SWIM_TAG, FRAME);

            assertThat(interruptedAfterStop.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .as("the stop must not interrupt the thread that runs it").isFalse();
            assertThat(decryptThreads.getFirst().getName()).as("control: the stop ran on the receive thread").isEqualTo("swim-receive");
            assertThat(port.hasReceiver()).as("control: the transport did stop").isFalse();
        }
    }

    @Test
    void send_writesFromTheSharedSocket_underTheSwimTag() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        var swim = startSwim();

        try (var peer = HeldPort.udp()) {
            var target = new InetSocketAddress(InetAddress.getLoopbackAddress(), peer.getLocalPort());

            peer.setSoTimeout((int) WAIT.toMillis());
            swim.send(target, SwimMessage.Ack.ack(NodeId.randomNodeId(), 1L, List.of())).await()
                .onFailure(cause -> fail("send must succeed: " + cause.message()));

            var received = new DatagramPacket(new byte[2048], 2048);

            peer.receive(received);

            assertThat(received.getPort()).as("the datagram leaves from the shared socket").isEqualTo(socket.udpPort());
            assertThat(received.getData()[0]).as("it carries the demux tag, so the peer's demux routes it to SWIM")
                                             .isEqualTo((byte) UdpDemux.SWIM_TAG);
        }
    }

    /// FER pin: a frame the receive executor has no room for is dropped and counted, and the socket's event loop is never held up by
    /// gossip that is behind (the point of the executor: a QUIC datagram arriving mid-backlog is still read at once).
    @Test
    void fullReceiveQueue_dropsAndCountsFrames_withoutDelayingTheQuicSide() throws Exception {
        socket = SharedSocketFixture.boundAndPublished(port);
        var swim = (NettySwimTransport) newTransport();
        var release = new CountDownLatch(1);

        swim.receiveQueueCapacityForTest(2);
        blockDecryptOn.set(release);
        swim.start((_, _) -> {}).await().onFailure(cause -> fail("start must succeed: " + cause.message()));

        try (var sender = HeldPort.udp()) {
            // one frame occupies the executor thread (parked in decrypt), two fill the queue, the rest must be dropped
            for (var i = 0; i < 8; i++) {
                send(sender, UdpDemux.SWIM_TAG, FRAME);
            }
            send(sender, QUIC_LONG_HEADER_FIRST_BYTE, FRAME);

            assertThat(socket.quicReads().poll(WAIT.toSeconds(), TimeUnit.SECONDS)).as("the QUIC datagram was read while gossip was backlogged").isNotNull();
            pollUntil(swim::receiveDroppedCount, count -> count >= 1, WAIT).assertMet("frames beyond the queue are counted dropped");
        } finally {
            release.countDown();
        }
    }

    private SwimTransport startSwim() {
        var swim = newTransport();

        swim.start((_, _) -> {}).await().onFailure(cause -> fail("start must succeed: " + cause.message()));

        return swim;
    }

    private SwimTransport newTransport() {
        var serializer = mock(Serializer.class);
        var deserializer = mock(Deserializer.class);

        when(serializer.encode(any())).thenReturn(FRAME);

        var swim = NettySwimTransport.nettySwimTransport(serializer, deserializer, recordingEncryptor(), port)
                                     .fold(cause -> fail("factory failed: " + cause.message()), built -> built);

        transport.set(swim);

        return swim;
    }

    /// Records the thread each decrypt runs on; the frame passes through unchanged.
    private GossipEncryptor recordingEncryptor() {
        return new GossipEncryptor() {
            @Override
            public Result<byte[]> encrypt(byte[] plaintext) {
                return Result.success(plaintext);
            }

            @Override
            public Result<byte[]> decrypt(byte[] ciphertext) {
                decryptThreads.add(Thread.currentThread());
                decrypted.incrementAndGet();
                firstDecrypt.countDown();
                parkWhileBlocked();
                onDecrypt.get().run();

                return Result.success(ciphertext);
            }
        };
    }

    private void parkWhileBlocked() {
        var latch = blockDecryptOn.get();

        if (latch == null) {
            return;
        }
        try {
            latch.await(WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void send(DatagramSocket sender, int firstByte, byte[] tail) throws Exception {
        var datagram = new byte[tail.length + 1];

        datagram[0] = (byte) firstByte;
        System.arraycopy(tail, 0, datagram, 1, tail.length);
        sender.send(new DatagramPacket(datagram, datagram.length, InetAddress.getLoopbackAddress(), socket.udpPort()));
    }
}
