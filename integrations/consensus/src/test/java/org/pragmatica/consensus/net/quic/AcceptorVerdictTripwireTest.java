/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package org.pragmatica.consensus.net.quic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.addressOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.holdsFor;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.serverSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.startedNetwork;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// Tripwire pair for A-05 / inventory row U-005 (cluster T assessment, rc4 `7c786db0d3`): the acceptor sends its Hello response
/// BEFORE it decides REJECTED (tombstone) or DUPLICATE and closes. By then the dialer has completed its handshake, attached,
/// and drained its offline buffer onto the connection the acceptor then closes: the frames were removed from the buffer and
/// reported `Sent`, and are gone. The cycle repeats at the reconcile cadence for as long as the tombstone stands.
///
/// Setup: the dialer buffers N frames, then dials a stand-in acceptor: a [QuicClusterServer] (the real Hello exchange) that
/// drops every frame it receives and whose verdict the test gives itself, by closing the accepted connection as a rejected
/// attach does. The verdict is given only after the dialer has drained, so the order holds whatever the scheduling. A real
/// acceptor cannot be ordered like this: its Hello response and its close can reach the dialer together, and the dialer then
/// never attaches. Not exercised here: the real acceptor's tombstone rejection.
///
/// The fix the lane suggests (the verdict in the Hello response, or drain only after the first inbound frame) belongs to the
/// arbitration/handshake overhaul; the real assertion states only that no frame is lost to a rejected attach. A verdict
/// carried in the Hello response changes what the stand-in has to answer, so it changes these tests too.
@Timeout(240)
class AcceptorVerdictTripwireTest {
    private static final int FRAMES = 20;

    private final List<QuicClusterNetwork> networks = new ArrayList<>();
    private final List<QuicClusterServer> acceptors = new ArrayList<>();

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop()
                                           .await(AWAIT));
        networks.clear();
        acceptors.forEach(acceptor -> acceptor.stop()
                                              .await(AWAIT));
        acceptors.clear();
    }

    /// Whether a rejected dial consumed the dialer's buffered frames. The acceptor drops every frame it receives, so a frame
    /// that left the dialer's buffer is a frame that is gone.
    private boolean rejectedDialConsumedTheBuffer() {
        var dialer = new NodeId("aaa-verdict");
        var acceptor = new NodeId("zzz-verdict");
        var accepted = new AtomicReference<QuicPeerConnection>();
        var acceptorInfo = startedStandIn(acceptor, accepted);
        var dialerTopology = new TripwireTopology(dialer,
                                                  false,
                                                  TimeSpan.timeSpan(30).seconds());

        dialerTopology.addPeer(acceptorInfo);
        var low = startedNetwork(dialerTopology, MessageRouter.mutable(), networks);

        IntStream.range(0, FRAMES).forEach(i -> low.send(acceptor,
                                                         LaneProbe.laneProbe(dialer,
                                                                             StreamType.CONSENSUS,
                                                                             "buffered-" + i)));
        assertThat(low.offlineBufferSizeForTests(acceptor)).as("control: the dialer holds the frames before it dials")
                  .isEqualTo(FRAMES);
        low.dialForTests(acceptorInfo, false);
        awaitTrue(() -> accepted.get() != null, AWAIT, "the acceptor received the dial");
        // Ends as soon as the dialer drains; a dialer that waits for the verdict keeps the frames for the whole bound.
        var _ = holdsFor(() -> low.offlineBufferSizeForTests(acceptor) == FRAMES, AWAIT);

        accepted.get().close().await(AWAIT).onFailure(cause -> fail("reject: " + cause.message()));
        awaitTrue(() -> !TransportTripwireFixtures.connected(low, acceptor),
                  AWAIT,
                  "the dialer's link was closed by the rejection");

        return low.offlineBufferSizeForTests(acceptor) < FRAMES;
    }

    private NodeInfo startedStandIn(NodeId self, AtomicReference<QuicPeerConnection> accepted) {
        var server = QuicClusterServer.quicClusterServer(self,
                                                         addressOf("127.0.0.1", 9000),
                                                         Map.of(),
                                                         LaneProbe.codec(),
                                                         LaneProbe.codec(),
                                                         QuicTransportMetrics.quicTransportMetrics(),
                                                         serverSsl("tripwire-server"),
                                                         Option.empty(),
                                                         (connection, _, _) -> accepted.set(connection),
                                                         AcceptorVerdictTripwireTest::dropFrame);

        acceptors.add(server);
        server.start(0).await(AWAIT).onFailure(cause -> fail("acceptor start: " + cause.message()));

        return NodeInfo.nodeInfo(self,
                                 addressOf("127.0.0.1",
                                           server.boundPort().fold(() -> fail("acceptor not bound"), bound -> bound)));
    }

    /// The stand-in keeps nothing: what reaches it is as lost as what is closed away.
    @Contract
    private static void dropFrame(NodeId sender, Object message) {}

    @Test
    void dialer_drainsItsBufferOntoALinkTheAcceptorThenRejects_losingTheFrames() {
        assertThat(rejectedDialConsumedTheBuffer()).as("TRIPWIRE A-05: the dialer is expected to drain its buffer onto a link the acceptor then rejects, losing the "
                                                      + "frames. It kept them: the drain now waits for the verdict. Delete this tripwire and enable "
                                                      + "dialer_keepsFramesBuffered_untilTheAcceptorHasAcceptedTheLink.")
                  .isTrue();
    }

    @Disabled("A-05/U-005: enable when the dialer drains only after the acceptor's verdict (verdict in the Hello response, or drain "
             + "after the first inbound frame). Today red: the frames drained onto the rejected link are gone.")
    @Test
    void dialer_keepsFramesBuffered_untilTheAcceptorHasAcceptedTheLink() {
        assertThat(rejectedDialConsumedTheBuffer()).as("buffered frames were consumed by a rejected dial").isFalse();
    }
}
