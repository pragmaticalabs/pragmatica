package org.pragmatica.consensus.net.quic;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetCodecs;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4705: a second stop that arrives while the first waits for a channel to close must not take a shutdown path of its
/// own. It used to find the channel already taken and end the event loop at once; the first stop's listener was then
/// refused by the terminated loop and that stop only ended by its timeout.
///
/// **How the order is forced.** A seam runs after the close was requested and before its listener is attached. The test
/// calls stop again there and gives it [#WINDOW] to finish: a shared stop cannot, because it waits for the listener that
/// is not attached yet.
///
/// The same class pins the rest of the once-only lifecycle: the close comes before the end of the loops, no start after
/// a stop, and a close that cannot finish fails at its bound.
@Timeout(60)
class QuicClusterStopOnceTest {
    private static final TimeSpan AWAIT = TimeSpan.timeSpan(20).seconds();
    private static final TimeSpan WINDOW = TimeSpan.timeSpan(2).seconds();
    private static final TimeSpan BOUND = TimeSpan.timeSpan(200).millis();

    private static final NodeAddress IDENTITY = NodeAddress.nodeAddress("127.0.0.1", 19995).fold(_ -> fail("bad address"),
                                                                                                 address -> address);

    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), combinedCodecs());

    @Test
    void serverStop_secondCallBeforeTheCloseIsObserved_sharesTheFirstStop() {
        var server = (QuicClusterServerInstance) server();
        var second = new AtomicReference<Promise<Unit>>();
        var endedEarly = new AtomicBoolean();

        server.start(0).await(AWAIT).onFailure(cause -> fail("start: " + cause.message()));
        server.beforeCloseListenerForTest(() -> stopAgain(server::stop, second, endedEarly));
        var first = server.stop().await(AWAIT);

        assertShared(first.isSuccess(), endedEarly, second);
    }

    @Test
    void clientClose_secondCallBeforeTheCloseIsObserved_sharesTheFirstClose() {
        var client = (QuicClusterClientInstance) client(Option.empty());
        var second = new AtomicReference<Promise<Unit>>();
        var endedEarly = new AtomicBoolean();

        try (var silent = silentSocket()) {
            dial(client, silent);
            client.beforeCloseListenersForTest(() -> stopAgain(client::close, second, endedEarly));
            var first = client.close().await(AWAIT);

            assertShared(first.isSuccess(), endedEarly, second);
        }
    }

    /// The event loops are held, so the channel's close cannot happen. A stop that waits for it has not told the loops
    /// to end; one that does not wait has.
    @Test
    void serverStop_channelNotYetClosed_doesNotEndTheEventLoop() {
        var server = (QuicClusterServerInstance) server();
        var requested = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        server.start(0).await(AWAIT).onFailure(cause -> fail("start: " + cause.message()));
        var group = server.eventLoopGroupForTest().fold(() -> fail("no event loop group"), loops -> loops);

        server.beforeCloseListenerForTest(requested::countDown);
        hold(group, release);
        var stop = server.stop();

        try {
            assertStopWaitsForTheClose(requested, stop, group);
        } finally {
            release.countDown();
        }

        assertThat(stop.await(AWAIT).isSuccess()).as("the stop completes once the loops are free").isTrue();
        assertThat(group.isShuttingDown()).isTrue();
    }

    @Test
    void serverStart_afterStop_isRefusedAndOpensNothing() {
        var server = (QuicClusterServerInstance) server();

        server.start(0).await(AWAIT).onFailure(cause -> fail("start: " + cause.message()));
        var group = server.eventLoopGroupForTest();

        server.stop().await(AWAIT).onFailure(cause -> fail("stop: " + cause.message()));
        server.start(0)
              .await(AWAIT)
              .onSuccess(_ -> fail("a stopped server started again"))
              .onFailure(cause -> assertThat(cause).isEqualTo(QuicTransportError.General.START_AFTER_STOP));
        assertThat(server.boundPort()).isEqualTo(Option.empty());
        assertThat(server.eventLoopGroupForTest()).as("no new event loop group").isEqualTo(group);
    }

    /// The group is the test's own and is held, so the channel's close never happens and only the bound can end the close.
    @Test
    void clientClose_channelNeverCloses_failsAtItsBound() {
        var group = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
        var client = (QuicClusterClientInstance) client(some(group));
        var release = new CountDownLatch(1);

        try (var silent = silentSocket()) {
            dial(client, silent);
            assertCloseEndsAtItsBound(client, group, release);
        } finally {
            release.countDown();
            group.shutdownGracefully(0, AWAIT.millis(), TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    private static void assertStopWaitsForTheClose(CountDownLatch requested, Promise<Unit> stop, EventLoopGroup group) {
        assertThat(opened(requested)).as("control: the close must have been requested").isTrue();
        assertThat(stop.await(WINDOW).isSuccess()).as("control: no stop while the loops are held").isFalse();
        assertThat(group.isShuttingDown()).as("the loops must not be told to end before the channel is closed")
                  .isFalse();
    }

    private static void assertCloseEndsAtItsBound(QuicClusterClientInstance client,
                                                  EventLoopGroup group,
                                                  CountDownLatch release) {
        client.closeBoundForTest(BOUND);
        hold(group, release);
        var close = client.close();
        var outcome = close.await(WINDOW);

        assertThat(close.isResolved()).as("the close must end by its own bound").isTrue();
        assertThat(outcome.isFailure()).isTrue();
    }

    private static void hold(EventLoopGroup group, CountDownLatch release) {
        group.forEach(loop -> loop.execute(() -> opened(release)));
    }

    private static boolean opened(CountDownLatch latch) {
        return Result.lift(() -> latch.await(AWAIT.millis(), TimeUnit.MILLISECONDS)).fold(cause -> fail(cause.message()),
                                                                                          done -> done);
    }

    private static DatagramSocket silentSocket() {
        Functions.ThrowingFn0<DatagramSocket> bind = HeldPort::udp;

        return Result.lift(bind).fold(cause -> fail("bind: " + cause.message()),
                                      socket -> socket);
    }

    /// A bound socket that never answers: the dial stays pending and owns one datagram channel.
    private static void dial(QuicClusterClient client, DatagramSocket silent) {
        client.connect(NodeId.randomNodeId(), new InetSocketAddress("127.0.0.1", silent.getLocalPort()));
        awaitOneChannel(client);
    }

    private static void stopAgain(Stop stop, AtomicReference<Promise<Unit>> second, AtomicBoolean endedEarly) {
        var promise = stop.stop();

        second.set(promise);
        endedEarly.set(promise.await(WINDOW).isSuccess());
    }

    private static void assertShared(boolean firstSucceeded,
                                     AtomicBoolean endedEarly,
                                     AtomicReference<Promise<Unit>> second) {
        assertThat(second.get()).as("control: the second stop must have run inside the window").isNotNull();
        assertThat(endedEarly.get()).as("the second stop must not finish before the first observed the close").isFalse();
        assertThat(firstSucceeded).as("the first stop must end by itself, not by its timeout").isTrue();
        assertThat(second.get().await(AWAIT).isSuccess()).as("the second stop must complete too").isTrue();
    }

    private static void awaitOneChannel(QuicClusterClient client) {
        var deadline = System.nanoTime() + AWAIT.nanos();
        var count = Stream.generate(client::datagramChannelCount)
                          .peek(_ -> Thread.onSpinWait())
                          .filter(channels -> channels == 1 || System.nanoTime() > deadline)
                          .findFirst();

        assertThat(count).as("the dial never bound its datagram channel").contains(1);
    }

    private static QuicClusterServer server() {
        return QuicTlsProvider.serverContext(ClusterTestTls.clusterTls("stop-once")).fold(cause -> fail("server SSL: " + cause.message()),
                                                                                          ssl -> QuicClusterServer.quicClusterServer(NodeId.randomNodeId(),
                                                                                                                                     IDENTITY,
                                                                                                                                     Map.of(),
                                                                                                                                     CODEC,
                                                                                                                                     CODEC,
                                                                                                                                     QuicTransportMetrics.quicTransportMetrics(),
                                                                                                                                     ssl,
                                                                                                                                     Option.empty(),
                                                                                                                                     QuicClusterStopOnceTest::ignorePeer,
                                                                                                                                     QuicClusterStopOnceTest::ignoreMessage));
    }

    private static QuicClusterClient client(Option<EventLoopGroup> sharedEventLoop) {
        return QuicTlsProvider.clientContext(ClusterTestTls.clusterTls("stop-once")).fold(cause -> fail("client SSL: " + cause.message()),
                                                                                          ssl -> QuicClusterClient.quicClusterClient(NodeId.randomNodeId(),
                                                                                                                                     IDENTITY,
                                                                                                                                     Map.of(),
                                                                                                                                     CODEC,
                                                                                                                                     CODEC,
                                                                                                                                     QuicTransportMetrics.quicTransportMetrics(),
                                                                                                                                     ssl,
                                                                                                                                     sharedEventLoop,
                                                                                                                                     QuicClusterStopOnceTest::ignoreMessage));
    }

    @Contract
    private static void ignorePeer(QuicPeerConnection connection, NodeAddress address, Map<String, String> labels) {}

    @Contract
    private static void ignoreMessage(NodeId sender, Object message) {}

    private static List<SliceCodec.TypeCodec<?>> combinedCodecs() {
        var all = new ArrayList<SliceCodec.TypeCodec<?>>();

        all.addAll(ConsensusCodecs.CODECS);
        all.addAll(NetCodecs.CODECS);

        return all;
    }

    private interface Stop {
        Promise<Unit> stop();
    }
}
