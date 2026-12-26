package org.pragmatica.consensus.net.quic;

import java.util.ArrayList;
import java.util.List;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.connected;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.startedNetwork;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #4645: a stopping node ends its event loops without a quiet period, and its peers are still told at once. The ping
/// interval is 30 s, so no liveness sweep can account for a peer noticing within [#NOTICE_BOUND]: only the close that
/// the stopping end sends can.
@Timeout(60)
class QuicClusterStopNoticeTest {
    private static final NodeId DIALER = new NodeId("aaa-dialer");
    private static final NodeId ACCEPTOR = new NodeId("zzz-acceptor");
    private static final TimeSpan PING_INTERVAL = TimeSpan.timeSpan(30).seconds();
    private static final TimeSpan NOTICE_BOUND = TimeSpan.timeSpan(1).seconds();
    /// Below the 2 s quiet period Netty applies when none is given.
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(1500).millis();

    private final List<QuicClusterNetwork> networks = new ArrayList<>();

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop()
                                           .await(AWAIT));
        networks.clear();
    }

    @Test
    void stop_ofTheDialingEnd_isSeenByTheAcceptorAtOnce_andDoesNotWaitForAQuietLoop() {
        var dialer = network(DIALER);
        var acceptor = network(ACCEPTOR);

        connect(dialer, acceptor);
        assertStopNoticed(dialer, DIALER, acceptor);
    }

    @Test
    void stop_ofTheAcceptingEnd_isSeenByTheDialerAtOnce_andDoesNotWaitForAQuietLoop() {
        var dialer = network(DIALER);
        var acceptor = network(ACCEPTOR);

        connect(dialer, acceptor);
        assertStopNoticed(acceptor, ACCEPTOR, dialer);
    }

    private QuicClusterNetwork network(NodeId id) {
        return startedNetwork(new TransportTripwireFixtures.TripwireTopology(id, false, PING_INTERVAL),
                              MessageRouter.mutable(),
                              networks);
    }

    private void connect(QuicClusterNetwork dialer, QuicClusterNetwork acceptor) {
        dialer.dialForTests(infoOf(ACCEPTOR, acceptor), false);
        awaitTrue(() -> connected(dialer, ACCEPTOR) && connected(acceptor, DIALER), AWAIT, "both ends CONNECTED");
    }

    private static void assertStopNoticed(QuicClusterNetwork stopping, NodeId stoppingId, QuicClusterNetwork peer) {
        var began = System.nanoTime();
        var stopped = stopping.stop();

        awaitTrue(() -> !connected(peer, stoppingId), NOTICE_BOUND, "the peer saw the stopping end close its link");
        stopped.await(AWAIT).onFailure(cause -> fail("stop failed: " + cause.message()));
        assertThat(System.nanoTime() - began).as("stop took under 1.5 s").isLessThan(STOP_BOUND.nanos());
    }
}
