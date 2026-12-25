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
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.holdsFor;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.startedNetwork;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// Tripwire pair for A-05 / inventory row U-005 (cluster T assessment, rc4 `7c786db0d3`): the acceptor sends its Hello response
/// BEFORE it decides REJECTED (tombstone) or DUPLICATE and closes. By then the dialer has completed its handshake, attached,
/// and drained its offline buffer onto the connection the acceptor then closes: the frames were removed from the buffer and
/// reported `Sent`, and are gone. The cycle repeats at the reconcile cadence for as long as the tombstone stands.
///
/// Setup: the dialer buffers N frames for the acceptor (listed member, never connected), then dials an acceptor that holds it
/// as a REMOVED tombstone with no readmit authority (not in its `coreNodes()`, no liveness gate, tombstone younger than 30 s).
/// Observed after the rejection: whether the frames left the dialer's buffer. The acceptor drops every probe it receives
/// (`setInboundFaultFilter`), so a frame that left the buffer is a frame that is gone. Left to scheduling, the dialer's drain
/// and the rejection's close race, so the interleaving is forced: the acceptor's close is held until the dialer has drained
/// (see [#holdVerdictUntilTheDialerDrains]).
///
/// The fix the lane suggests (the verdict in the Hello response, or drain only after the first inbound frame) belongs to the
/// arbitration/handshake overhaul; the real assertion states only that no frame is lost to a rejected attach.
@Timeout(240)
class AcceptorVerdictTripwireTest {
    private static final int FRAMES = 20;
    private static final TimeSpan VERDICT_HOLD = TimeSpan.timeSpan(5).seconds();

    private final List<QuicClusterNetwork> networks = new ArrayList<>();

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop()
                                           .await(AWAIT));
        networks.clear();
    }

    /// Whether a rejected dial consumed the dialer's buffered frames: the acceptor holds the dialer as a tombstone and drops
    /// every probe it receives, so a frame that left the dialer's buffer is a frame that is gone.
    private boolean rejectedDialConsumedTheBuffer() {
        var dialer = new NodeId("aaa-verdict");
        var acceptor = new NodeId("zzz-verdict");
        var dialerTopology = new TripwireTopology(dialer,
                                                  false,
                                                  TimeSpan.timeSpan(30).seconds());
        var high = startedNetwork(new TripwireTopology(acceptor,
                                                       false,
                                                       TimeSpan.timeSpan(30).seconds()),
                                  MessageRouter.mutable(),
                                  networks);

        dialerTopology.addPeer(infoOf(acceptor, high));
        var low = startedNetwork(dialerTopology, MessageRouter.mutable(), networks);
        var tombstone = PeerState.peerState(dialer, System.nanoTime());

        tombstone.authoritativeRemove(System.nanoTime());
        high.seedPeerForTests(dialer, tombstone);
        high.setInboundFaultFilter((_, message) -> !(message instanceof LaneProbe));
        high.attachObserverForTests(observation -> holdVerdictUntilTheDialerDrains(observation, low, acceptor));
        IntStream.range(0, FRAMES).forEach(i -> low.send(acceptor,
                                                         LaneProbe.laneProbe(dialer,
                                                                             StreamType.CONSENSUS,
                                                                             "buffered-" + i)));
        assertThat(low.offlineBufferSizeForTests(acceptor)).as("control: the dialer holds the frames before it dials")
                  .isEqualTo(FRAMES);
        low.dialForTests(infoOf(acceptor, high), false);
        awaitTrue(() -> high.tombstoneRejectionCountForTests(dialer) >= 1,
                  AWAIT,
                  "the acceptor rejected the tombstoned dialer");
        awaitTrue(() -> !TransportTripwireFixtures.connected(low, acceptor),
                  AWAIT,
                  "the dialer's link was closed by the rejection");

        return low.offlineBufferSizeForTests(acceptor) < FRAMES;
    }

    /// Runs on the acceptor's event loop between its REJECTED decision and the close it sends, with the Hello response already on
    /// the wire. The dialer has its own loop, so it attaches and drains while the close waits. A dialer that waits for the
    /// verdict before draining leaves the buffer full: the hold then expires and the close goes out.
    private static void holdVerdictUntilTheDialerDrains(QuicClusterNetwork.AttachObservation observation,
                                                        QuicClusterNetwork low,
                                                        NodeId acceptor) {
        if (observation.result().equals(some(PeerState.AttachResult.REJECTED))) {
            holdsFor(() -> low.offlineBufferSizeForTests(acceptor) == FRAMES, VERDICT_HOLD);
        }
    }

    @Test
    void dialer_drainsItsBufferOntoALinkTheAcceptorThenRejects_losingTheFrames() {
        assertThat(rejectedDialConsumedTheBuffer()).as("TRIPWIRE A-05: the dialer is expected to drain its buffer onto a link the acceptor then rejects, losing the "
                                                      + "frames. It did not within %s of the held verdict: the drain now waits for the verdict. Delete this tripwire "
                                                      + "and enable dialer_keepsFramesBuffered_untilTheAcceptorHasAcceptedTheLink.",
                                                       VERDICT_HOLD)
                  .isTrue();
    }

    @Disabled("A-05/U-005: enable when the dialer drains only after the acceptor's verdict (verdict in the Hello response, or drain "
             + "after the first inbound frame). Today red: the frames drained onto the rejected link are gone.")
    @Test
    void dialer_keepsFramesBuffered_untilTheAcceptorHasAcceptedTheLink() {
        assertThat(rejectedDialConsumedTheBuffer()).as("buffered frames were consumed by a rejected dial").isFalse();
    }
}
