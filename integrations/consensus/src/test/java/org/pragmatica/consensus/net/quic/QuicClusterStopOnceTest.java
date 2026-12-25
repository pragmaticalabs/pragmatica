package org.pragmatica.consensus.net.quic;

import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetCodecs;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4705: a second stop that arrives while the first waits for a channel to close must not take a shutdown path of its
/// own. It used to find the channel already taken and end the event loop at once; the first stop's listener was then
/// refused by the terminated loop and that stop only ended by its timeout.
///
/// **How the order is forced.** A seam runs after the close was requested and before its listener is attached. The test
/// calls stop again there and gives it [#WINDOW] to finish: a shared stop cannot, because it waits for the listener that
/// is not attached yet.
@Timeout(60)
class QuicClusterStopOnceTest {
    private static final TimeSpan AWAIT = TimeSpan.timeSpan(20).seconds();
    private static final TimeSpan WINDOW = TimeSpan.timeSpan(2).seconds();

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
    void clientClose_secondCallBeforeTheCloseIsObserved_sharesTheFirstClose() throws SocketException {
        var client = (QuicClusterClientInstance) client();
        var second = new AtomicReference<Promise<Unit>>();
        var endedEarly = new AtomicBoolean();
        // A bound socket that never answers: the dial stays pending and owns one datagram channel.
        try (var silent = HeldPort.udp()) {
            client.connect(NodeId.randomNodeId(), new InetSocketAddress("127.0.0.1", silent.getLocalPort()));
            awaitOneChannel(client);
            client.beforeCloseListenersForTest(() -> stopAgain(client::close, second, endedEarly));
            var first = client.close().await(AWAIT);

            assertShared(first.isSuccess(), endedEarly, second);
        }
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

        while (client.datagramChannelCount() != 1) {
            assertThat(System.nanoTime()).as("the dial never bound its datagram channel").isLessThan(deadline);
            Thread.onSpinWait();
        }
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
                                                                                                                                     (_, _, _) -> {},
                                                                                                                                     (_, _) -> {}));
    }

    private static QuicClusterClient client() {
        return QuicTlsProvider.clientContext(ClusterTestTls.clusterTls("stop-once")).fold(cause -> fail("client SSL: " + cause.message()),
                                                                                          ssl -> QuicClusterClient.quicClusterClient(NodeId.randomNodeId(),
                                                                                                                                     IDENTITY,
                                                                                                                                     Map.of(),
                                                                                                                                     CODEC,
                                                                                                                                     CODEC,
                                                                                                                                     QuicTransportMetrics.quicTransportMetrics(),
                                                                                                                                     ssl,
                                                                                                                                     Option.empty(),
                                                                                                                                     (_, _) -> {}));
    }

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
