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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.net.quic.QuicTransportMetrics.DropSite;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.StreamType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.PEER;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.SELF;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.connectedState;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.connection;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.network;
import static org.pragmatica.consensus.net.quic.LossAccountingFixtures.stream;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;

/// #2583 P0: every frame the transport reported `Sent` and then lost is counted at the site that lost it
/// (`droppedAfterSent.<lane>.<site>`, D1-D9), and a path that loses nothing moves no such counter. One case per site;
/// each asserts the exact lane and count, and that no other site moved, so a counter incremented at the wrong site, on
/// the wrong lane, or on success goes red.
@Timeout(30)
class QuicPostSentDropAccountingTest {
    private static final TimeSpan SHORT = TimeSpan.timeSpan(5).millis();

    private static LaneProbe probe(StreamType lane) {
        return probe(lane, "m");
    }

    private static LaneProbe probe(StreamType lane, String marker) {
        return LaneProbe.laneProbe(SELF, lane, marker);
    }

    private static void assertOnly(QuicClusterNetwork network, StreamType lane, DropSite site, long frames) {
        assertThat(network.quicMetrics().droppedAfterSentSnapshot())
            .as("the only post-Sent counter that moved is %s.%s", lane, site.token())
            .containsOnly(java.util.Map.entry("droppedAfterSent." + lane + "." + site.token(), frames));
    }

    /// A lane opener that holds the completion callback until the test releases it.
    private static final class HeldOpener implements QuicPeerConnection.LaneOpener {
        private final AtomicReference<Consumer<Option<io.netty.handler.codec.quic.QuicStreamChannel>>> held = new AtomicReference<>();

        @Override
        public void open(StreamType lane, Consumer<Option<io.netty.handler.codec.quic.QuicStreamChannel>> onResult) {
            held.compareAndSet(null, onResult);
        }

        void complete(Option<io.netty.handler.codec.quic.QuicStreamChannel> result) {
            held.get().accept(result);
        }
    }

    @Test
    void positiveControl_cleanDeliveryAndCleanDrain_moveNoPostSentCounter() {
        var network = network(SHORT);
        var connection = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var state = PeerState.peerState(PEER, System.nanoTime());

        connection.registerStream(StreamType.FORWARD, stream(true));
        var _ = state.offerOutbound(probe(StreamType.FORWARD));
        network.drainOfflineBufferForTests(state, connection);
        var outcome = network.writeToStreamForTests(PEER, probe(StreamType.FORWARD), connection);

        assertThat(outcome).isInstanceOf(WriteOutcome.Sent.class);
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).isEmpty();
    }

    /// #4801: a lane that does not take the frame now is not a loss. It used to be counted at DRAIN and dropped.
    @Test
    void drain_unwritableLane_keepsTheFrameBuffered_andLosesNothing() {
        var network = network(SHORT);
        var connection = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var state = PeerState.peerState(PEER, System.nanoTime());

        connection.registerStream(StreamType.FORWARD, stream(false));
        var _ = state.offerOutbound(probe(StreamType.FORWARD));
        network.drainOfflineBufferForTests(state, connection);

        assertThat(state.offlineBufferSize()).as("the frame waits for its lane").isEqualTo(1);
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).isEmpty();
        assertThat(network.quicMetrics().refusedCount(StreamType.FORWARD)).isZero();
    }

    /// #4801: the lane open failed on a replaced link while the bound one still waits for its dialer: its frames are dropped and
    /// counted, never written to a link the dialer has not taken.
    @Test
    void d7_laneOpenFailedOnReplacedConnection_boundAwaitsItsDialer_writesNothing_andCountsTheFrame() {
        var kv = stream(true);
        var network = laneOpenFailedOnReplacedLink(kv, PeerState.LinkUse.AWAITS_DIALER);

        verify(kv, never()).writeAndFlush(any());
        assertOnly(network, StreamType.KV, DropSite.REPLACED_CONNECTION, 1);
    }

    @Test
    void d7_laneOpenFailedOnReplacedConnection_boundIsOpen_writesTheFrame_control() {
        var kv = stream(true);
        var network = laneOpenFailedOnReplacedLink(kv, PeerState.LinkUse.OPEN);

        verify(kv, times(1)).writeAndFlush(any());
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).isEmpty();
    }

    private static QuicClusterNetwork laneOpenFailedOnReplacedLink(QuicStreamChannel kv, PeerState.LinkUse use) {
        var network = network(SHORT);
        var bound = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var replaced = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var state = PeerState.peerState(PEER, System.nanoTime());

        bound.registerStream(StreamType.KV, kv);

        if (use == PeerState.LinkUse.AWAITS_DIALER) {
            bound.onFirstPeerFrame(() -> {});
        }

        state.attach(bound, System.nanoTime(), () -> {}, use);
        network.seedPeerForTests(PEER, state);
        assertThat(network.activeConnectionForTests(PEER).isPresent()).as("precondition: the link is bound").isTrue();
        network.laneOpenFailedForTest(PEER, StreamType.KV, replaced, List.of(new byte[]{1}));

        return network;
    }

    /// #4801: one frame waits for the full KV lane; the CONSENSUS lane of the same link is writable.
    @Test
    void drain_fullLane_doesNotHoldAnotherLane() {
        var network = network(SHORT);
        var consensus = stream(true);
        var state = kvFrameDrainedInto(network, consensus, stream(false));

        network.offerOutboundForTest(state, probe(StreamType.CONSENSUS));

        verify(consensus, times(1)).writeAndFlush(any());
        assertThat(state.offlineBufferSize()).as("only the KV frame waits").isEqualTo(1);
    }

    @Test
    void drain_fullLane_moreSendsOnAnotherLaneThanTheBufferHolds_losesNothing() {
        assertEveryConsensusSendIsWritten(stream(false));
    }

    @Test
    void drain_writableLanes_moreSendsThanTheBufferHolds_losesNothing_control() {
        assertEveryConsensusSendIsWritten(stream(true));
    }

    private static void assertEveryConsensusSendIsWritten(QuicStreamChannel kv) {
        var sends = PeerState.OFFLINE_BUFFER_MAX + 50;
        var network = network(SHORT);
        var consensus = stream(true);
        var state = kvFrameDrainedInto(network, consensus, kv);
        var sent = IntStream.range(0, sends)
                            .mapToObj(_ -> network.offerOutboundForTest(state, probe(StreamType.CONSENSUS)))
                            .filter(WriteOutcome.Sent.class::isInstance)
                            .count();

        assertThat(sent).as("every caller was told Sent").isEqualTo(sends);
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).as("no frame told Sent was dropped").isEmpty();
        verify(consensus, times(sends)).writeAndFlush(any());
    }

    /// One KV frame offered before the link exists, then the drain into a link with a CONSENSUS and a KV lane.
    private static PeerState kvFrameDrainedInto(QuicClusterNetwork network, QuicStreamChannel consensus, QuicStreamChannel kv) {
        var connection = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var state = PeerState.peerState(PEER, System.nanoTime());

        connection.registerStream(StreamType.CONSENSUS, consensus);
        connection.registerStream(StreamType.KV, kv);
        network.seedPeerForTests(PEER, state);
        network.offerOutboundForTest(state, probe(StreamType.KV));
        assertThat(state.offlineBufferSize()).as("precondition: the KV frame is buffered").isEqualTo(1);
        network.drainOfflineBufferForTests(state, connection);

        return state;
    }

    /// #4801: the open fails and the backoff window keeps the link: the frames wait instead of being dropped one open at a time.
    @Test
    void drain_laneThatCannotBeOpened_keepsItsFramesBuffered_andLosesNothing() {
        var network = network(SHORT);
        var state = threeKvFramesBuffered(network);

        network.backoffAllowsReconnect(PEER);
        network.drainOfflineBufferForTests(state, connection(PEER, QuicPeerConnection.LaneOpener.noop()));

        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).as("nothing dropped").isEmpty();
        assertThat(markers(state)).as("frames still buffered, in order").containsExactly("k0", "k1", "k2");
    }

    /// #4801: nothing but the keepalive tick runs a drain again whose lane open failed.
    @Test
    void drain_laneOpenFailedOnce_theKeepaliveTickOpensItAgain_andTheFramesGoOut() {
        var network = network(SHORT);
        var state = threeKvFramesBuffered(network);
        var kv = stream(true);
        var opener = new AtomicReference<>(QuicPeerConnection.LaneOpener.noop());
        var connection = connection(PEER, (lane, onResult) -> opener.get().open(lane, onResult));

        connection.registerStream(StreamType.CONTROL, stream(true));
        network.backoffAllowsReconnect(PEER);
        network.drainOfflineBufferForTests(state, connection);
        assertThat(state.offlineBufferSize()).as("precondition: the open failed").isEqualTo(3);

        opener.set((lane, onResult) -> onResult.accept(Option.some(connection.registerStream(lane, kv))));
        network.sendKeepalivesForTests();

        verify(kv, times(3)).writeAndFlush(any());
        assertThat(state.offlineBufferSize()).isZero();
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).isEmpty();
    }

    /// #4801: a link that died before its drain takes nothing out of the buffer, so the next link gets the frames in order.
    @Test
    void drain_deadLink_keepsTheOrderOfTheBuffer() {
        var network = network(SHORT);
        var channel = mock(QuicChannel.class);
        when(channel.isActive()).thenReturn(false);
        var dead = QuicPeerConnection.quicPeerConnection(PEER, channel);
        var kv = stream(true);
        var state = threeKvFramesBuffered(network);

        dead.registerStream(StreamType.KV, kv);
        network.drainOfflineBufferForTests(state, dead);

        verify(kv, never()).writeAndFlush(any());
        assertThat(markers(state)).containsExactly("k0", "k1", "k2");
    }

    private static PeerState threeKvFramesBuffered(QuicClusterNetwork network) {
        var state = PeerState.peerState(PEER, System.nanoTime());

        network.seedPeerForTests(PEER, state);
        IntStream.range(0, 3).forEach(i -> network.offerOutboundForTest(state, probe(StreamType.KV, "k" + i)));

        return state;
    }

    /// Reads the buffer in order by taking every frame out, for the bound link or a fresh one.
    private static List<String> markers(PeerState state) {
        var markers = new ArrayList<String>();
        var bound = state.activeConnection().or(() -> attachFresh(state));

        while (state.pollHeld(bound, _ -> true) instanceof PeerState.HeldFrame.Next(PeerState.Buffered frame)) {
            markers.add(((LaneProbe) frame.message()).marker());
        }

        return markers;
    }

    private static QuicPeerConnection attachFresh(PeerState state) {
        var next = connection(PEER, QuicPeerConnection.LaneOpener.noop());

        state.attach(next, System.nanoTime(), () -> {}, PeerState.LinkUse.AFTER_BUFFER);

        return next;
    }

    @Test
    void d1_drain_dhtFrameOnInactiveStream_isALoss_notARefusal() {
        var network = network(SHORT);
        var connection = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var inactive = stream(false);

        when(inactive.isActive()).thenReturn(false);
        connection.registerStream(StreamType.DHT, inactive);
        network.writeHeldFrameForTests(PEER, probe(StreamType.DHT), connection);

        assertOnly(network, StreamType.DHT, DropSite.DRAIN, 1);
        assertThat(network.quicMetrics().refusedCount(StreamType.DHT)).isZero();
    }

    @Test
    void callerRefusal_isCountedAsRefused_control() {
        var network = network(SHORT);
        var connection = connection(PEER, QuicPeerConnection.LaneOpener.noop());

        connection.registerStream(StreamType.FORWARD, stream(false));
        var outcome = network.writeToStreamForTests(PEER, probe(StreamType.FORWARD), connection);

        assertThat(outcome).isInstanceOf(WriteOutcome.BackpressureRefused.class);
        assertThat(network.quicMetrics().refusedCount(StreamType.FORWARD)).isEqualTo(1L);
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).as("a refusal its caller sees is not a loss").isEmpty();
    }

    /// #3154: the map an operator reads (`GET /api/v1/metrics/transport`) carries the refusal under its lane, and 0 elsewhere.
    @Test
    void callerRefusal_isReadableInTheTransportMetrics_onItsLaneOnly() {
        var network = network(SHORT);
        var connection = connection(PEER, QuicPeerConnection.LaneOpener.noop());

        assertThat(network.transportMetrics()).as("exported before the first refusal").containsEntry("quic_refused_total.FORWARD", 0L);

        connection.registerStream(StreamType.FORWARD, stream(false));
        network.writeToStreamForTests(PEER, probe(StreamType.FORWARD), connection);

        assertThat(network.transportMetrics()).containsEntry("quic_refused_total.FORWARD", 1L)
                                              .containsEntry("quic_refused_total.KV", 0L);
    }

    /// #3154: the same map carries a post-`Sent` drop under its lane and site, and 0 elsewhere.
    @Test
    void d4_writeFailed_isReadableInTheTransportMetrics_onItsLaneAndSiteOnly() {
        var network = network(SHORT);
        @SuppressWarnings("unchecked")
        Future<Void> failed = mock(Future.class);

        when(failed.isSuccess()).thenReturn(false);
        when(failed.cause()).thenReturn(new IllegalStateException("simulated write failure"));

        assertThat(network.transportMetrics()).as("exported before the first drop")
                                              .containsEntry("quic_dropped_after_sent_total.KV.writeFailed", 0L);

        network.handleWriteResultForTest(failed, PEER, StreamType.KV);

        assertThat(network.transportMetrics()).containsEntry("quic_dropped_after_sent_total.KV.writeFailed", 1L)
                                              .containsEntry("quic_dropped_after_sent_total.KV.drain", 0L)
                                              .containsEntry("quic_dropped_after_sent_total.FORWARD.writeFailed", 0L);
    }

    @Test
    void d1_drain_connectionDeadWithNoPeerState_isCountedOnItsLane() {
        var network = network(SHORT);

        network.writeHeldFrameForTests(PEER, probe(StreamType.FORWARD), deadConnection());

        assertOnly(network, StreamType.FORWARD, DropSite.DRAIN, 1);
    }

    @Test
    void d1_drain_connectionDeadOnRemovedPeer_isCountedOnItsLane() {
        var network = network(SHORT);
        var removed = PeerState.peerState(PEER, System.nanoTime());
        var _ = removed.authoritativeRemove(System.nanoTime());

        network.seedPeerForTests(PEER, removed);
        network.writeHeldFrameForTests(PEER, probe(StreamType.KV), deadConnection());

        assertOnly(network, StreamType.KV, DropSite.DRAIN, 1);
    }

    @Test
    void d1_drain_connectionDeadAndRebuffered_isNotALoss_control() {
        var network = network(SHORT);
        network.seedPeerForTests(PEER, PeerState.peerState(PEER, System.nanoTime()));
        network.writeHeldFrameForTests(PEER, probe(StreamType.KV), deadConnection());

        assertThat(network.offlineBufferSizeForTests(PEER)).as("the frame went back into the offline buffer").isEqualTo(1);
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).isEmpty();
    }

    @Test
    void d1_drain_connectionDeadAndRebufferedIntoAFullBuffer_countsTheEvictedFrameOnItsLane() {
        var network = network(SHORT);
        var seeded = PeerState.peerState(PEER, System.nanoTime());

        network.seedPeerForTests(PEER, seeded);
        var _ = seeded.offerOutbound(probe(StreamType.METRICS));
        for (var i = 1; i < PeerState.OFFLINE_BUFFER_MAX; i++) {
            var _ = seeded.offerOutbound(probe(StreamType.CONSENSUS));
        }
        network.writeHeldFrameForTests(PEER, probe(StreamType.KV), deadConnection());

        assertOnly(network, StreamType.METRICS, DropSite.OFFLINE_OLDEST, 1);
        assertThat(network.quicMetrics().backpressureDropCount()).as("the re-buffer evicted one frame").isEqualTo(1L);
    }

    @Test
    void d1_drain_deadCaptureRedispatchedToALiveConnection_refusedThere_isALoss_notARefusal() {
        var network = network(SHORT);
        var live = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var drained = PeerState.peerState(PEER, System.nanoTime());

        live.registerStream(StreamType.FORWARD, stream(false));
        network.seedPeerForTests(PEER, connectedState(PEER, live));
        network.writeHeldFrameForTests(PEER, probe(StreamType.FORWARD), deadConnection());

        assertOnly(network, StreamType.FORWARD, DropSite.DRAIN, 1);
        assertThat(network.quicMetrics().refusedCount(StreamType.FORWARD))
            .as("the re-dispatched drained frame's caller was told Sent, never refused")
            .isZero();
    }

    private static QuicPeerConnection deadConnection() {
        var channel = mock(io.netty.handler.codec.quic.QuicChannel.class);

        when(channel.isActive()).thenReturn(false);

        return QuicPeerConnection.quicPeerConnection(PEER, channel);
    }

    @Test
    void d2_pendingLaneWrite_refusedOnceTheLaneOpens_isCountedOnItsLane() {
        var network = network(SHORT);
        var opener = new HeldOpener();
        var connection = connection(PEER, opener);
        var blocked = stream(false);

        network.seedPeerForTests(PEER, connectedState(PEER, connection));
        var _ = network.writeToStreamForTests(PEER, probe(StreamType.METRICS), connection);
        connection.registerStream(StreamType.METRICS, blocked);
        opener.complete(Option.some(blocked));

        assertOnly(network, StreamType.METRICS, DropSite.PENDING_LANE_WRITE, 1);
        assertThat(network.quicMetrics().refusedCount(StreamType.METRICS))
            .as("the pending frame's caller was told Sent, never refused")
            .isZero();
    }

    @Test
    void d3_retryGaveUp_isCountedOnTheConsensusLane() {
        var network = network(SHORT);

        var outcome = network.writeIfWritableForTest(stream(false), new byte[]{1}, PEER, StreamType.CONSENSUS);

        assertThat(outcome).isInstanceOf(WriteOutcome.Sent.class);
        awaitTrue(() -> network.quicMetrics().droppedAfterSentCount(StreamType.CONSENSUS, DropSite.RETRY_GAVE_UP) == 1,
                  AWAIT,
                  "the retry to give up");
        assertOnly(network, StreamType.CONSENSUS, DropSite.RETRY_GAVE_UP, 1);
    }

    @Test
    void d4_writeFailed_isCountedOnItsLane() {
        var network = network(SHORT);
        @SuppressWarnings("unchecked")
        Future<Void> failed = mock(Future.class);

        when(failed.isSuccess()).thenReturn(false);
        when(failed.cause()).thenReturn(new IllegalStateException("simulated write failure"));
        network.handleWriteResultForTest(failed, PEER, StreamType.KV);

        assertOnly(network, StreamType.KV, DropSite.WRITE_FAILED, 1);
    }

    @Test
    void d5_offlineBufferEvictsOldest_isCountedOnTheEvictedFramesLane() {
        var network = network(SHORT);
        var state = PeerState.peerState(PEER, System.nanoTime());

        // Three distinct lanes: the oldest frame (METRICS), its successor (CONSENSUS) and the displacing send (FORWARD),
        // so attributing to the successor, the displacer or a fixed lane each reads differently.
        var _ = state.offerOutbound(probe(StreamType.METRICS));

        for (var i = 1; i < PeerState.OFFLINE_BUFFER_MAX; i++) {
            var _ = state.offerOutbound(probe(StreamType.CONSENSUS));
        }

        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).as("control: filling the buffer drops nothing").isEmpty();

        var outcome = network.offerOutboundForTest(state, probe(StreamType.FORWARD));

        assertThat(outcome).as("a queued frame is reported Sent").isInstanceOf(WriteOutcome.Sent.class);
        assertOnly(network, StreamType.METRICS, DropSite.OFFLINE_OLDEST, 1);
        assertThat(network.quicMetrics().backpressureDropCount()).as("the eviction is also a backpressure drop").isEqualTo(1L);
    }

    @Test
    void d6_laneOpenPendingQueueEvictsOldest_isCountedOnItsLane() {
        var network = network(SHORT);
        var connection = connection(PEER, new HeldOpener());

        network.seedPeerForTests(PEER, connectedState(PEER, connection));
        for (var i = 0; i < QuicPeerConnection.PENDING_LANE_WRITES_MAX + 2; i++) {
            var _ = network.writeToStreamForTests(PEER, probe(StreamType.METRICS), connection);
        }

        assertOnly(network, StreamType.METRICS, DropSite.LANE_OPEN_OLDEST, 2);
    }

    @Test
    void d7_laneOpenFailedOnReplacedConnection_boundHasNoStream_countsEveryPendingFrame() {
        var network = network(SHORT);
        var survivor = connection(PEER, QuicPeerConnection.LaneOpener.noop());
        var loser = connection(PEER, QuicPeerConnection.LaneOpener.noop());

        network.seedPeerForTests(PEER, connectedState(PEER, survivor));
        network.laneOpenFailedForTest(PEER, StreamType.METRICS, loser, List.of(new byte[]{1}, new byte[]{2}, new byte[]{3}));

        assertOnly(network, StreamType.METRICS, DropSite.REPLACED_CONNECTION, 3);
    }

    @Test
    void d8_laneOpenFailedOnBoundConnection_backstopCountsEveryPendingFrame() {
        var network = network(SHORT);
        var bound = connection(PEER, QuicPeerConnection.LaneOpener.noop());

        network.seedPeerForTests(PEER, connectedState(PEER, bound));
        network.laneOpenFailedForTest(PEER, StreamType.METRICS, bound, List.of(new byte[]{1}, new byte[]{2}));

        assertOnly(network, StreamType.METRICS, DropSite.BACKSTOP_EVICTION, 2);
    }

    @Test
    void d9_retryEnteredForRemovedPeer_isCountedOnItsLane() {
        var network = network(SHORT);
        var removed = PeerState.peerState(PEER, System.nanoTime());
        var _ = removed.authoritativeRemove(System.nanoTime());

        network.seedPeerForTests(PEER, removed);
        var outcome = network.writeIfWritableForTest(stream(false), new byte[]{1}, PEER, StreamType.CONSENSUS);

        assertThat(outcome).isInstanceOf(WriteOutcome.Sent.class);
        assertOnly(network, StreamType.CONSENSUS, DropSite.REMOVED_AT_RETRY, 1);
    }

    @Test
    void d9_retryEnteredForRemovedPeer_isCountedOnTheDhtLane() {
        var network = network(SHORT);
        var removed = PeerState.peerState(PEER, System.nanoTime());
        var _ = removed.authoritativeRemove(System.nanoTime());

        network.seedPeerForTests(PEER, removed);
        var outcome = network.writeIfWritableForTest(stream(false), new byte[]{1}, PEER, StreamType.DHT);

        assertThat(outcome).isInstanceOf(WriteOutcome.Sent.class);
        assertOnly(network, StreamType.DHT, DropSite.REMOVED_AT_RETRY, 1);
    }

    @Test
    void dropAfterSentMode_reportsSent_notARefusal_andMovesNoCounter() {
        var network = network(SHORT);

        network.setOutboundRefusalFilter((_, _) -> true, QuicClusterNetwork.OutboundFaultMode.DROP_AFTER_SENT);
        var dropped = network.send(PEER, probe(StreamType.FORWARD)).await(AWAIT);
        network.setOutboundRefusalFilter((_, _) -> true, QuicClusterNetwork.OutboundFaultMode.REFUSE);
        var refused = network.send(PEER, probe(StreamType.FORWARD)).await(AWAIT);

        dropped.onSuccess(outcome -> assertThat(outcome).isInstanceOf(WriteOutcome.Sent.class))
               .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        refused.onSuccess(outcome -> assertThat(outcome).as("control: REFUSE still refuses")
                                                        .isInstanceOf(WriteOutcome.BackpressureRefused.class))
               .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        assertThat(network.quicMetrics().refusedCount(StreamType.FORWARD)).isZero();
        assertThat(network.quicMetrics().droppedAfterSentSnapshot()).isEmpty();
    }
}
