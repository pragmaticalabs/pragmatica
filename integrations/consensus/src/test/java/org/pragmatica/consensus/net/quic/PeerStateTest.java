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

import io.netty.handler.codec.quic.QuicChannel;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.quic.PeerState.AttachResult;
import org.pragmatica.consensus.net.quic.PeerState.OfferOutcome;
import org.pragmatica.consensus.net.quic.PeerState.Phase;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.StreamType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Covers the phase transitions and offer/attach/evict/remove outcomes of [PeerState].
/// Pure unit tests — no QUIC, no networking.
class PeerStateTest {
    private static final NodeId PEER = new NodeId("peer-1");
    private static final long T0 = 1_000_000_000L;
    private static final NodeId LOWER = new NodeId("aaa");
    private static final NodeId HIGHER = new NodeId("zzz");

    private PeerState state() {
        return PeerState.peerState(PEER, T0);
    }

    private static Message.Wired out(byte tag) {
        return new TestMsg(tag);
    }

    private record TestMsg(byte tag) implements Message.Wired {
        @Override
        public StreamType streamType() {
            return StreamType.CONSENSUS;
        }
    }

    private QuicPeerConnection liveConnection() {
        var chan = mock(QuicChannel.class);
        when(chan.isActive()).thenReturn(true);
        return QuicPeerConnection.quicPeerConnection(PEER, chan);
    }

    @Test
    void initial_phase_is_INIT() {
        assertThat(state().phase()).isEqualTo(Phase.INIT);
    }

    @Test
    void beginConnecting_fromINIT_transitions_to_CONNECTING() {
        var s = state();
        assertThat(s.beginConnecting(T0 + 1)).isTrue();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTING);
    }

    @Test
    void beginConnecting_idempotent_when_already_CONNECTING() {
        var s = state();
        s.beginConnecting(T0 + 1);
        assertThat(s.beginConnecting(T0 + 2)).isFalse();
    }

    @Test
    void attach_fromCONNECTING_transitions_to_CONNECTED_and_returns_ACCEPTED() {
        var s = state();
        s.beginConnecting(T0 + 1);
        assertThat(s.attach(liveConnection(), T0 + 2).result()).isEqualTo(AttachResult.ACCEPTED);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
        assertThat(s.activeConnection().isPresent()).isTrue();
    }

    @Test
    void attach_duplicate_on_young_active_CONNECTED_returns_DUPLICATE() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        // Incumbent younger than SUPERSEDE_MIN_AGE (T0+3 is ~1ns after T0+2) — stays a duplicate.
        assertThat(s.attach(liveConnection(), T0 + 3).result()).isEqualTo(AttachResult.DUPLICATE);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_on_REMOVED_returns_REJECTED() {
        var s = state();
        s.authoritativeRemove(T0 + 1);
        assertThat(s.attach(liveConnection(), T0 + 2).result()).isEqualTo(AttachResult.REJECTED);
        assertThat(s.phase()).isEqualTo(Phase.REMOVED);
    }

    @Test
    void attach_fromEVICTED_returns_RECONNECTED_and_transitions_to_CONNECTED() {
        // Issue 1 regression: eviction-then-handshake must NOT signal a fresh ADD upstream.
        // The new RECONNECTED outcome lets QuicClusterNetwork.onPeerConnected suppress the
        // duplicate processViewChange(ADD) emission — peer never left the topology.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.evict(T0 + 3);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);

        var result = s.attach(liveConnection(), T0 + 4);
        assertThat(result.result()).as("attach from EVICTED is a reconnect, not a fresh accept")
                          .isEqualTo(AttachResult.RECONNECTED);
        assertThat(result.superseded().isEmpty()).isTrue();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_replacingStaleConnectedLink_returns_RECONNECTED() {
        // The other reconnect path: a CONNECTED peer whose live connection became inactive
        // (without an explicit evict). The replacement is also a transparent reconnect from
        // upstream's perspective — peer was already known.
        var s = state();
        s.beginConnecting(T0 + 1);
        var stale = mock(QuicChannel.class);
        when(stale.isActive()).thenReturn(false);
        var staleConn = QuicPeerConnection.quicPeerConnection(PEER, stale);
        s.attach(staleConn, T0 + 2);
        // Now the peer is CONNECTED but the held connection reports !isActive — replacing
        // it must return RECONNECTED, not a duplicate-rejection or fresh ACCEPTED.
        var result = s.attach(liveConnection(), T0 + 3);
        assertThat(result.result()).isEqualTo(AttachResult.RECONNECTED);
        assertThat(result.superseded().isEmpty()).as("a dead incumbent is not handed back to close").isTrue();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_freshHandshakeOverOldActiveIncumbent_supersedesAndReturnsOldForClose() {
        // Post-partition reconnect: incumbent still reports isActive() (idle timeout disabled,
        // never learned its peer died), but it is older than SUPERSEDE_MIN_AGE (3s). The fresh
        // inbound handshake is a current liveness proof and must adopt-newer, handing back the
        // stale OLD connection for the caller to close.
        var s = state();
        s.beginConnecting(T0 + 1);
        var oldActive = liveConnection();
        s.attach(oldActive, T0 + 2);
        var fresh = liveConnection();
        var threeSecondsOneNano = TimeUnit.SECONDS.toNanos(3) + 1L;
        var result = s.attach(fresh, T0 + 2 + threeSecondsOneNano);
        assertThat(result.result()).isEqualTo(AttachResult.RECONNECTED);
        assertThat(result.superseded().isPresent()).as("old active incumbent is handed back to close").isTrue();
        assertThat(result.superseded().or((QuicPeerConnection) null)).isSameAs(oldActive);
        assertThat(s.activeConnection().or((QuicPeerConnection) null))
            .as("bound connection is now the fresh one").isSameAs(fresh);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_freshHandshakeOverYoungActiveIncumbent_isDuplicate() {
        // Formation dual-dial race: incumbent is active AND younger than SUPERSEDE_MIN_AGE.
        // The fresh handshake must NOT supersede — it stays a duplicate and the incumbent is kept.
        var s = state();
        s.beginConnecting(T0 + 1);
        var young = liveConnection();
        s.attach(young, T0 + 2);
        var oneSecond = TimeUnit.SECONDS.toNanos(1);
        var result = s.attach(liveConnection(), T0 + 2 + oneSecond);
        assertThat(result.result()).isEqualTo(AttachResult.DUPLICATE);
        assertThat(result.superseded().isEmpty()).as("young incumbent is not displaced").isTrue();
        assertThat(s.activeConnection().or((QuicPeerConnection) null))
            .as("incumbent connection unchanged").isSameAs(young);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_lowerIdDialOverRecentlyHeardHigherIdIncumbent_isDuplicate() {
        // Ghost dial (recycled IP): the acceptor attached a handshake aimed at another peer. The
        // incumbent was initiated by the HIGHER id, is 1s old and was heard from 500ms ago, so the
        // lower-id link must not displace it (the #1390 convergence applies to silent incumbents only).
        var s = state();
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(HIGHER);
        s.attach(incumbent, T0 + 2);
        var oneSecond = TimeUnit.SECONDS.toNanos(1);
        s.markInbound(T0 + 2 + oneSecond / 2);
        var result = s.attach(initiatedBy(LOWER), T0 + 2 + oneSecond);
        assertThat(result.result()).isEqualTo(AttachResult.DUPLICATE);
        assertThat(result.superseded().isEmpty()).as("heard-from incumbent is not displaced").isTrue();
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).as("incumbent unchanged").isSameAs(incumbent);
    }

    @Test
    void attach_lowerIdDialInsideTheRaceWindow_supersedesEvenAfterTheIncumbentWasHeard() {
        // Formation dual-dial race: receipts are not symmetric across the two ends, so a heard-from
        // incumbent that is only 100ms old must still yield to the lower-id link (#1390 convergence).
        var s = state();
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(HIGHER);
        s.attach(incumbent, T0 + 2);
        var hundredMillis = TimeUnit.MILLISECONDS.toNanos(100);
        s.markInbound(T0 + 2 + hundredMillis / 2);
        var fresh = initiatedBy(LOWER);
        var result = s.attach(fresh, T0 + 2 + hundredMillis);
        assertThat(result.result()).isEqualTo(AttachResult.RECONNECTED);
        assertThat(result.superseded().or((QuicPeerConnection) null)).isSameAs(incumbent);
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(fresh);
    }

    @Test
    void attach_lowerIdDialOverReceiptSilentHigherIdIncumbent_supersedes() {
        // Control for the floor above: same shapes, but the incumbent has been silent for more than
        // SUPERSEDE_MIN_AGE, so the lower-id link is adopted and the old one handed back to close.
        var s = state();
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(HIGHER);
        s.attach(incumbent, T0 + 2);
        s.markInbound(T0 + 3);
        var silent = TimeUnit.SECONDS.toNanos(3) + 10L;
        var fresh = initiatedBy(LOWER);
        var result = s.attach(fresh, T0 + 3 + silent);
        assertThat(result.result()).isEqualTo(AttachResult.RECONNECTED);
        assertThat(result.superseded().or((QuicPeerConnection) null)).isSameAs(incumbent);
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(fresh);
    }

    @Test
    void attach_higherIdDialOverReceiptSilentLowerIdIncumbent_supersedes() {
        // M5: the lower-id incumbent's peer evicted its end and redials, but our end never saw the close.
        // 10s old, last heard 5s before the redial: the completed Hello proves the peer abandoned the
        // old link, so it is superseded and handed back to close (before, it answered DUPLICATE until
        // this end's own liveness sweep evicted it).
        var s = state();
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(LOWER);
        s.attach(incumbent, T0 + 2);
        var fiveSeconds = TimeUnit.SECONDS.toNanos(5);
        s.markInbound(T0 + 2 + fiveSeconds);
        var fresh = initiatedBy(HIGHER);
        var result = s.attach(fresh, T0 + 2 + 2 * fiveSeconds);
        assertThat(result.result()).isEqualTo(AttachResult.RECONNECTED);
        assertThat(result.superseded().or((QuicPeerConnection) null)).isSameAs(incumbent);
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(fresh);
    }

    @Test
    void attach_higherIdDialOverRecentlyHeardLowerIdIncumbent_isDuplicate() {
        // Companion: the same incumbent, heard 100ms before the handshake, is a working link.
        var s = state();
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(LOWER);
        s.attach(incumbent, T0 + 2);
        var tenSeconds = TimeUnit.SECONDS.toNanos(10);
        s.markInbound(T0 + 2 + tenSeconds - TimeUnit.MILLISECONDS.toNanos(100));
        var result = s.attach(initiatedBy(HIGHER), T0 + 2 + tenSeconds);
        assertThat(result.result()).isEqualTo(AttachResult.DUPLICATE);
        assertThat(result.superseded().isEmpty()).isTrue();
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(incumbent);
    }

    @Test
    void attach_higherIdDialInsideTheRaceWindow_keepsTheLowerIdIncumbentWithoutReceipts() {
        // Formation dual-dial race: the lower-id link that landed first keeps its place at both ends.
        var s = state();
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(LOWER);
        s.attach(incumbent, T0 + 2);
        var result = s.attach(initiatedBy(HIGHER), T0 + 2 + TimeUnit.MILLISECONDS.toNanos(100));
        assertThat(result.result()).isEqualTo(AttachResult.DUPLICATE);
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(incumbent);
    }

    @Test
    void attach_receiptFloorScalesWithTheKeepaliveInterval() {
        // A 9s floor (three 3s keepalive intervals): an incumbent heard 5s ago is still a working link,
        // though 5s exceeds the 3s minimum that would have superseded it.
        var s = PeerState.peerState(PEER, T0, ignored -> {}, TimeUnit.SECONDS.toNanos(9));
        s.beginConnecting(T0 + 1);
        var incumbent = initiatedBy(LOWER);
        s.attach(incumbent, T0 + 2);
        var fiveSeconds = TimeUnit.SECONDS.toNanos(5);
        s.markInbound(T0 + 2 + fiveSeconds);
        var result = s.attach(initiatedBy(HIGHER), T0 + 2 + 2 * fiveSeconds);
        assertThat(result.result()).isEqualTo(AttachResult.DUPLICATE);
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(incumbent);
    }

    @Test
    void attach_flippedArrivalOrderBothEndsSilent_bothEndsKeepTheLowerIdLink() {
        // N5: the two ends see the two dials in opposite order and one handshake is delayed past the 500ms
        // race window (600ms here), with no receipt at either end. Both must converge on the lower-id link;
        // before, the lower-id incumbent's end kept it but the higher-id incumbent's end yielded to the
        // lower-id link only by the window rule, so the ends could disagree and both links died.
        var atLowerFirst = state();
        atLowerFirst.beginConnecting(T0 + 1);
        var lowerLinkAtX = initiatedBy(LOWER);
        atLowerFirst.attach(lowerLinkAtX, T0 + 2);
        atLowerFirst.attach(initiatedBy(HIGHER), T0 + 2 + TimeUnit.MILLISECONDS.toNanos(600));
        var atHigherFirst = state();
        atHigherFirst.beginConnecting(T0 + 1);
        atHigherFirst.attach(initiatedBy(HIGHER), T0 + 2);
        var lowerLinkAtY = initiatedBy(LOWER);
        atHigherFirst.attach(lowerLinkAtY, T0 + 2 + TimeUnit.MILLISECONDS.toNanos(600));
        assertThat(atLowerFirst.activeConnection().or((QuicPeerConnection) null)).isSameAs(lowerLinkAtX);
        assertThat(atHigherFirst.activeConnection().or((QuicPeerConnection) null)).isSameAs(lowerLinkAtY);
    }

    private static QuicPeerConnection initiatedBy(NodeId initiator) {
        var chan = mock(QuicChannel.class);
        when(chan.isActive()).thenReturn(true);
        return QuicPeerConnection.quicPeerConnection(PEER, initiator, chan);
    }

    @Test
    void evict_from_CONNECTED_moves_to_EVICTED_and_returns_the_connection() {
        var s = state();
        s.beginConnecting(T0 + 1);
        var conn = liveConnection();
        s.attach(conn, T0 + 2);
        var evicted = s.evict(T0 + 3);
        assertThat(evicted.isPresent()).isTrue();
        assertThat(evicted.or((QuicPeerConnection) null)).isSameAs(conn);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
        assertThat(s.activeConnection().isEmpty()).isTrue();
    }

    /// #1578: an eviction that names a connection other than the bound one is a no-op — the caller
    /// learned "dead" from a stale reference, and the bound connection is its replacement.
    @Test
    void evictIfBound_withAReplacedConnection_leavesTheBoundOneConnected() {
        var s = state();
        s.beginConnecting(T0 + 1);
        var replaced = liveConnection();
        var bound = liveConnection();
        s.attach(bound, T0 + 2);
        assertThat(s.evictIfBound(replaced, T0 + 3).isEmpty()).isTrue();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
        assertThat(s.activeConnection().or((QuicPeerConnection) null)).isSameAs(bound);
        assertThat(s.evictIfBound(bound, T0 + 4).or((QuicPeerConnection) null)).isSameAs(bound);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
    }

    @Test
    void evict_from_EVICTED_is_noop() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.evict(T0 + 3);
        assertThat(s.evict(T0 + 4).isEmpty()).isTrue();
    }

    @Test
    void authoritativeRemove_drops_connection_and_clears_buffer() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.offerOutbound(out((byte) 1));
        s.offerOutbound(out((byte) 2));
        assertThat(s.offlineBufferSize()).isEqualTo(2);
        var conn = liveConnection();
        s.attach(conn, T0 + 2);
        var removed = s.authoritativeRemove(T0 + 3);
        assertThat(removed.isPresent()).isTrue();
        assertThat(removed.or((QuicPeerConnection) null)).isSameAs(conn);
        assertThat(s.phase()).isEqualTo(Phase.REMOVED);
        assertThat(s.offlineBufferSize()).isZero();
    }

    private record UnbufferedMsg(byte tag) implements Message.Wired, org.pragmatica.consensus.net.NoOfflineBuffering {
        @Override
        public StreamType streamType() {
            return StreamType.FORWARD;
        }
    }

    /// #1973: a NoOfflineBuffering message offered while the peer has no live connection is NOT buffered (it would be delivered on
    /// reattach, after its caller was told it was not sent); an ordinary message is still queued in the same phases.
    @Test
    void offerOutbound_noOfflineBufferingMessage_isNeverBuffered_inEveryNonConnectedPhase() {
        var init = state();
        var connecting = state();
        var evicted = state();

        connecting.beginConnecting(T0 + 1);
        evicted.attach(liveConnection(), T0 + 1);
        evicted.evict(T0 + 2);

        for (var s : List.of(init, connecting, evicted)) {
            var phase = s.phase();

            assertThat(s.offerOutbound(new UnbufferedMsg((byte) 1))).as(phase.toString()).isNotInstanceOf(OfferOutcome.Queued.class);
            assertThat(s.offlineBufferSize()).as(phase + ": nothing buffered").isZero();
            assertThat(s.offerOutbound(out((byte) 2))).as(phase + ": control, an ordinary message").isInstanceOf(OfferOutcome.Queued.class);
            assertThat(s.offlineBufferSize()).as(phase + ": the ordinary one is buffered").isEqualTo(1);
        }
    }

    /// #2011: a NewBatch left in the offline buffer would be re-delivered on reattach with no time limit, long after its
    /// slot decided and beyond the committed-batch window, re-queuing a committed batch. It must never be buffered.
    @Test
    void offerOutbound_rabiaNewBatch_isNeverBuffered_whileOtherConsensusFramesStillAre() {
        var evicted = state();

        evicted.attach(liveConnection(), T0 + 1);
        evicted.evict(T0 + 2);
        var newBatch = new org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch<org.pragmatica.consensus.Command>(
            NodeId.nodeId("sender").unwrap(), org.pragmatica.consensus.StateMachine.Batch.emptyBatch());
        var propose = new org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose<org.pragmatica.consensus.Command>(
            NodeId.nodeId("sender").unwrap(), org.pragmatica.consensus.rabia.Phase.ZERO, org.pragmatica.consensus.StateMachine.Batch.emptyBatch());

        assertThat(evicted.offerOutbound(newBatch)).isInstanceOf(OfferOutcome.NotBuffered.class);
        assertThat(evicted.offlineBufferSize()).isZero();
        assertThat(evicted.offerOutbound(propose)).as("control: a Propose is still buffered").isInstanceOf(OfferOutcome.Queued.class);
    }

    @Test
    void offerOutbound_INIT_queues() {
        var s = state();
        var outcome = s.offerOutbound(out((byte) 42));
        assertThat(outcome).isInstanceOf(OfferOutcome.Queued.class);
        assertThat(((OfferOutcome.Queued) outcome).oldestEvicted()).isFalse();
        assertThat(s.offlineBufferSize()).isEqualTo(1);
    }

    @Test
    void offerOutbound_CONNECTING_queues() {
        var s = state();
        s.beginConnecting(T0 + 1);
        assertThat(s.offerOutbound(out((byte) 1))).isInstanceOf(OfferOutcome.Queued.class);
        assertThat(s.offlineBufferSize()).isEqualTo(1);
    }

    @Test
    void offerOutbound_EVICTED_queues_preserving_buffer() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.offerOutbound(out((byte) 1)); // SEND_NOW (no queue)
        s.evict(T0 + 3);
        s.offerOutbound(out((byte) 2)); // queued
        assertThat(s.offlineBufferSize()).isEqualTo(1);
    }

    @Test
    void offerOutbound_CONNECTED_returns_SendNow_with_captured_connection() {
        var s = state();
        s.beginConnecting(T0 + 1);
        var conn = liveConnection();
        s.attach(conn, T0 + 2);
        var outcome = s.offerOutbound(out((byte) 1));
        assertThat(outcome).isInstanceOf(OfferOutcome.SendNow.class);
        assertThat(((OfferOutcome.SendNow) outcome).connection()).isSameAs(conn);
        assertThat(s.offlineBufferSize()).isZero();
    }

    @Test
    void offerOutbound_REMOVED_returns_Dropped() {
        var s = state();
        s.authoritativeRemove(T0 + 1);
        assertThat(s.offerOutbound(out((byte) 1))).isInstanceOf(OfferOutcome.Dropped.class);
        assertThat(s.offlineBufferSize()).isZero();
    }

    @Test
    void offerOutbound_offline_buffer_overflow_drops_oldest() {
        var s = state();
        s.beginConnecting(T0 + 1);
        for (var i = 0; i < PeerState.OFFLINE_BUFFER_MAX; i++) {
            s.offerOutbound(out((byte) (i & 0xff)));
        }
        assertThat(s.offlineBufferSize()).isEqualTo(PeerState.OFFLINE_BUFFER_MAX);
        var overflow = s.offerOutbound(out((byte) 0xAA));
        assertThat(overflow).isInstanceOf(OfferOutcome.Queued.class);
        assertThat(((OfferOutcome.Queued) overflow).oldestEvicted()).isTrue();
        assertThat(s.offlineBufferSize()).isEqualTo(PeerState.OFFLINE_BUFFER_MAX);
    }

    /// #4801: confirmation belongs to one connection. The drain an old link's late frame starts takes nothing and ends no hold.
    @Test
    void pollHeld_ofASupersededLink_takesNothing_andLeavesTheNewLinkHeld() {
        var s = state();
        var old = liveConnection();
        var current = liveConnection();

        s.attach(old, T0 + 1, () -> {}, PeerState.LinkUse.AWAITS_DIALER);
        s.offerOutbound(out((byte) 1));
        s.evict(T0 + 2);
        s.attach(current, T0 + 3, () -> {}, PeerState.LinkUse.AWAITS_DIALER);

        assertThat(s.pollHeld(old, _ -> true)).isInstanceOf(PeerState.HeldFrame.Finished.class);
        assertThat(s.offlineBufferSize()).as("frames after the old link's drain").isEqualTo(1);
        assertThat(s.offerOutbound(out((byte) 2))).as("the new link is still held").isInstanceOf(PeerState.OfferOutcome.Queued.class);

        assertThat(s.pollHeld(current, _ -> false)).as("a lane that takes nothing").isInstanceOf(PeerState.HeldFrame.Blocked.class);
        assertThat(s.offlineBufferSize()).isEqualTo(2);
        assertThat(drain(s, T0 + 4).live()).extracting(entry -> ((TestMsg) entry.message()).tag()).containsExactly((byte) 1, (byte) 2);
        assertThat(s.offerOutbound(out((byte) 3))).as("the hold ended with the empty buffer")
                  .isEqualTo(new PeerState.OfferOutcome.SendNow(current));
    }

    private static LaneProbe laneFrame(StreamType lane, String marker) {
        return LaneProbe.laneProbe(new NodeId("sender"), lane, marker);
    }

    private static String polledMarker(PeerState state, QuicPeerConnection link, Predicate<StreamType> takes) {
        return state.pollHeld(link, takes) instanceof PeerState.HeldFrame.Next(PeerState.Buffered frame)
               ? ((LaneProbe) frame.message()).marker()
               : "none";
    }

    /// #4801: until the dialer's first frame no lane takes a send, whatever is buffered.
    @Test
    void awaitsDialer_holdsEveryLane_alsoWithAnEmptyBuffer() {
        var s = state();

        s.attach(liveConnection(), T0 + 1, () -> {}, PeerState.LinkUse.AWAITS_DIALER);

        for (var lane : StreamType.values()) {
            assertThat(s.offerOutbound(laneFrame(lane, "m"))).as("a send on %s", lane).isInstanceOf(OfferOutcome.Queued.class);
        }
    }

    /// #4801: a lane that takes nothing holds its own sends only, and they stay in order.
    @Test
    void pollHeld_blockedLane_holdsItsOwnSendsInOrder_andNoOtherLane() {
        var s = state();
        var link = liveConnection();

        s.offerOutbound(laneFrame(StreamType.KV, "k0"));
        s.offerOutbound(laneFrame(StreamType.CONSENSUS, "c0"));
        s.attach(link, T0 + 1, () -> {}, PeerState.LinkUse.AFTER_BUFFER);
        assertThat(s.offerOutbound(laneFrame(StreamType.DHT, "d0"))).as("a lane with nothing buffered")
                  .isEqualTo(new OfferOutcome.SendNow(link));

        assertThat(polledMarker(s, link, lane -> lane != StreamType.KV)).as("passes the older KV frame").isEqualTo("c0");
        assertThat(s.pollHeld(link, lane -> lane != StreamType.KV)).isInstanceOf(PeerState.HeldFrame.Blocked.class);
        assertThat(s.offerOutbound(laneFrame(StreamType.CONSENSUS, "c1"))).isEqualTo(new OfferOutcome.SendNow(link));
        assertThat(s.offerOutbound(laneFrame(StreamType.KV, "k1"))).as("k0 still waits").isInstanceOf(OfferOutcome.Queued.class);

        assertThat(polledMarker(s, link, _ -> true)).isEqualTo("k0");
        assertThat(polledMarker(s, link, _ -> true)).isEqualTo("k1");
        assertThat(s.offlineBufferSize()).isZero();
    }

    /// #4801: the last frame of a lane is out of the buffer but not written yet, so a send on that lane still waits behind it.
    @Test
    void pollHeld_lastFrameTaken_laneStaysHeldUntilTheNextPoll() {
        var s = state();
        var link = liveConnection();

        s.offerOutbound(laneFrame(StreamType.KV, "k0"));
        s.attach(link, T0 + 1, () -> {}, PeerState.LinkUse.AFTER_BUFFER);

        assertThat(polledMarker(s, link, _ -> true)).isEqualTo("k0");
        assertThat(s.offerOutbound(laneFrame(StreamType.KV, "k1"))).as("k0 is being written").isInstanceOf(OfferOutcome.Queued.class);
        assertThat(polledMarker(s, link, _ -> true)).isEqualTo("k1");
        assertThat(s.pollHeld(link, _ -> true)).isInstanceOf(PeerState.HeldFrame.Finished.class);
        assertThat(s.offerOutbound(laneFrame(StreamType.KV, "k2"))).isEqualTo(new OfferOutcome.SendNow(link));
    }

    /// #4801: frames of several lanes leave oldest first, and an expired frame is taken out of the middle.
    @Test
    void offlineBuffer_severalLanes_oldestFirst_andExpiredFramesLeaveInOrder() {
        var s = state();
        var link = liveConnection();
        var expiry = PeerState.Expiry.after(TimeSpan.timeSpan(1).nanos(), T0);

        s.offerOutbound(laneFrame(StreamType.KV, "k0"));
        s.offerOutbound(laneFrame(StreamType.CONSENSUS, "x0"), expiry);
        s.offerOutbound(laneFrame(StreamType.DHT, "d0"));
        s.offerOutbound(laneFrame(StreamType.KV, "x1"), expiry);
        s.offerOutbound(laneFrame(StreamType.KV, "k1"));

        assertThat(s.removeExpired(T0 + 10)).extracting(message -> ((LaneProbe) message).marker()).containsExactly("x0", "x1");
        assertThat(s.offlineBufferSize()).isEqualTo(3);
        s.attach(link, T0 + 11, () -> {}, PeerState.LinkUse.AFTER_BUFFER);
        assertThat(IntStream.range(0, 4).mapToObj(_ -> polledMarker(s, link, _ -> true)).toList()).containsExactly("k0", "d0", "k1", "none");
    }

    private record DrainResult(List<PeerState.Buffered> live, List<Message.Wired> expired) {}

    /// What the network does at a reattach: report the expired frames, then take the others one by one.
    private DrainResult drain(PeerState state, long nowNanos) {
        if (state.activeConnection().isEmpty()) {
            state.attach(liveConnection(), nowNanos);
        }

        var link = state.activeConnection().unwrap();
        var expired = state.removeExpired(nowNanos);
        var live = new ArrayList<PeerState.Buffered>();

        while (state.pollHeld(link, _ -> true) instanceof PeerState.HeldFrame.Next(PeerState.Buffered frame)) {
            live.add(frame);
        }

        return new DrainResult(live, expired);
    }

    @Test
    void drain_returns_queued_messages_in_fifo_order_and_empties() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.offerOutbound(out((byte) 1));
        s.offerOutbound(out((byte) 2));
        s.offerOutbound(out((byte) 3));
        var drained = drain(s, T0 + 10).live();
        assertThat(drained).hasSize(3);
        assertThat(((TestMsg) drained.get(0).message()).tag()).isEqualTo((byte) 1);
        assertThat(((TestMsg) drained.get(1).message()).tag()).isEqualTo((byte) 2);
        assertThat(((TestMsg) drained.get(2).message()).tag()).isEqualTo((byte) 3);
        assertThat(s.offlineBufferSize()).isZero();
    }

    /// #1996: the expiry instant is a boundary. Flushed ONE nanosecond before it the frame is delivered; flushed AT it, the
    /// caller's own timer has fired at the same instant, so the frame is dropped. The pair pins `>=` against both `>` and
    /// an off-by-one in the other direction.
    @Test
    void drain_expiryBoundary_deliversBeforeTheInstant_dropsAtIt() {
        var life = org.pragmatica.lang.io.TimeSpan.timeSpan(500).nanos();
        var before = state();
        var at = state();

        before.beginConnecting(T0 + 1);
        at.beginConnecting(T0 + 1);
        before.offerOutbound(out((byte) 1), PeerState.Expiry.after(life, T0));
        at.offerOutbound(out((byte) 1), PeerState.Expiry.after(life, T0));

        var beforeInstant = drain(before, T0 + 499);
        var atInstant = drain(at, T0 + 500);

        assertThat(beforeInstant.live()).as("one nanosecond before the instant, still deliverable").hasSize(1);
        assertThat(beforeInstant.expired()).isEmpty();
        assertThat(atInstant.live()).as("at the instant the caller has given up").isEmpty();
        assertThat(atInstant.expired()).hasSize(1);
    }

    @Test
    void drain_neverExpiry_isDeliveredHoweverLateTheFlush() {
        var s = state();

        s.beginConnecting(T0 + 1);
        s.offerOutbound(out((byte) 1));
        var drained = drain(s, T0 + Long.MAX_VALUE / 2);

        assertThat(drained.live()).hasSize(1);
        assertThat(drained.expired()).isEmpty();
    }

    @Test
    void drain_splitsLiveFromExpired_keepingFifoOrderOfTheLive() {
        var s = state();

        s.beginConnecting(T0 + 1);
        s.offerOutbound(out((byte) 1), PeerState.Expiry.after(org.pragmatica.lang.io.TimeSpan.timeSpan(100).nanos(), T0));
        s.offerOutbound(out((byte) 2), PeerState.Expiry.after(org.pragmatica.lang.io.TimeSpan.timeSpan(1000).nanos(), T0));
        s.offerOutbound(out((byte) 3), PeerState.Expiry.NEVER);

        var drained = drain(s, T0 + 200);

        assertThat(drained.expired()).hasSize(1);
        assertThat(((TestMsg) drained.expired().getFirst()).tag()).isEqualTo((byte) 1);
        assertThat(drained.live()).extracting(entry -> ((TestMsg) entry.message()).tag()).containsExactly((byte) 2, (byte) 3);
        assertThat(s.offlineBufferSize()).isZero();
    }

    @Test
    void reconnect_flow_preserves_offline_buffer_across_evict_reattach() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.evict(T0 + 3);               // CONNECTED → EVICTED
        s.offerOutbound(out((byte) 7)); // queued during EVICTED
        s.beginConnecting(T0 + 4);      // EVICTED → CONNECTING
        assertThat(s.offlineBufferSize()).isEqualTo(1);
        s.attach(liveConnection(), T0 + 5); // CONNECTING → CONNECTED
        assertThat(drain(s, T0 + 10).live()).hasSize(1);
    }

    @Test
    void readmit_fromREMOVED_returnsTrue_andTransitions_to_INIT() {
        // Incarnation-gated resurrection: SWIM re-admitted the NodeId (strictly-higher
        // incarnation superseded the tombstone). REMOVED -> INIT makes the peer dial-eligible.
        var s = state();
        s.authoritativeRemove(T0 + 1);
        assertThat(s.phase()).isEqualTo(Phase.REMOVED);

        assertThat(s.readmit(T0 + 2)).as("readmit from REMOVED resets the peer").isTrue();
        assertThat(s.phase()).isEqualTo(Phase.INIT);
    }

    @Test
    void readmit_afterReset_allows_beginConnecting_to_succeed() {
        // The whole point of readmit: a transient-partition survivor must be able to re-dial.
        var s = state();
        s.authoritativeRemove(T0 + 1);
        s.readmit(T0 + 2);

        assertThat(s.beginConnecting(T0 + 3))
            .as("after readmit, INIT peer is dial-eligible again")
            .isTrue();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTING);
    }

    @Test
    void readmit_onINIT_isNoop_returnsFalse() {
        var s = state();
        assertThat(s.phase()).isEqualTo(Phase.INIT);
        assertThat(s.readmit(T0 + 1)).isFalse();
        assertThat(s.phase()).isEqualTo(Phase.INIT);
    }

    @Test
    void readmit_onCONNECTED_isNoop_returnsFalse() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
        assertThat(s.readmit(T0 + 3)).isFalse();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void readmit_onEVICTED_isNoop_returnsFalse() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.evict(T0 + 3);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
        assertThat(s.readmit(T0 + 4)).isFalse();
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
    }

    @Test
    void phaseAgeNanos_tracks_time_since_last_transition() {
        var s = state();
        assertThat(s.phaseAgeNanos(T0 + 500)).isEqualTo(500L);
        s.beginConnecting(T0 + 1_000);
        assertThat(s.phaseAgeNanos(T0 + 1_200)).isEqualTo(200L);
    }

    @Test
    void attach_ACCEPTED_doesNotRefreshInboundClock() {
        // Wave 5 receipt-evidence TTL: our OWN dial success is not evidence the peer is sending
        // to us. attach must leave the inbound clock untouched — only markInbound refreshes it.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.markInbound(T0 + 1);
        s.attach(liveConnection(), T0 + 500);
        assertThat(s.inboundAgeNanos(T0 + 600))
            .as("inbound age is still measured from markInbound, not from attach")
            .isEqualTo(599L);
    }

    @Test
    void attach_RECONNECTED_fromEVICTED_doesNotRefreshInboundClock() {
        // A late/re-dial attach (H10 interplay) must NOT refresh the receipt clock either:
        // the stale inbound age accumulated before eviction survives the re-attach. The sweep's
        // attach-grace comes from the restarted phase age, never from the receipt clock.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.markInbound(T0 + 10);
        s.evict(T0 + 20);
        var reattachAt = T0 + 1_000_000L;
        s.attach(liveConnection(), reattachAt);
        assertThat(s.inboundAgeNanos(reattachAt))
            .as("re-attach must not reset the receipt-evidence clock")
            .isEqualTo(reattachAt - (T0 + 10));
        assertThat(s.phaseAgeNanos(reattachAt))
            .as("the attach-grace anchor (phase age) restarts at the re-attach")
            .isEqualTo(0L);
    }

    @Test
    void markInbound_refreshes_inboundAgeNanos() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        // A fresh inbound frame resets the age to zero at that instant.
        s.markInbound(T0 + 2 + 5_000);
        assertThat(s.inboundAgeNanos(T0 + 2 + 5_000)).isEqualTo(0L);
        assertThat(s.inboundAgeNanos(T0 + 2 + 5_000 + 250)).isEqualTo(250L);
    }

    @Test
    void inboundAgeNanos_usesSuppliedClock() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.markInbound(T0 + 100);
        assertThat(s.inboundAgeNanos(T0 + 100)).isEqualTo(0L);
        assertThat(s.inboundAgeNanos(T0 + 100 + 42)).isEqualTo(42L);
    }

    @Test
    void evictStaleConnecting_fromCONNECTING_transitions_to_EVICTED_returnsTrue() {
        // A hung dial: beginConnecting moved the peer to CONNECTING but neither attach nor a
        // connect-failure ever resolved it. evictStaleConnecting must break the wedge so the
        // reconciler can re-dial (EVICTED is dial-eligible via beginConnecting).
        var s = state();
        s.beginConnecting(T0 + 1);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTING);

        assertThat(s.evictStaleConnecting(T0 + 2))
            .as("a CONNECTING peer must be force-evictable to clear a hung dial")
            .isTrue();
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
        assertThat(s.activeConnection().isEmpty()).isTrue();
    }

    @Test
    void evictStaleConnecting_afterEviction_peerIsDialEligibleAgain() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.evictStaleConnecting(T0 + 2);

        assertThat(s.beginConnecting(T0 + 3))
            .as("after force-evicting a hung dial, the peer can re-enter CONNECTING")
            .isTrue();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTING);
    }

    @Test
    void evictStaleConnecting_fromINIT_isNoop_returnsFalse() {
        var s = state();
        assertThat(s.evictStaleConnecting(T0 + 1)).isFalse();
        assertThat(s.phase()).isEqualTo(Phase.INIT);
    }

    @Test
    void evictStaleConnecting_fromCONNECTED_isNoop_returnsFalse() {
        // Distinct from evict(): the CONNECTED → EVICTED stale-link path is evict()'s job, not this.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        assertThat(s.evictStaleConnecting(T0 + 3)).isFalse();
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
        assertThat(s.activeConnection().isPresent()).isTrue();
    }

    @Test
    void evictStaleConnecting_fromREMOVED_isNoop_returnsFalse() {
        var s = state();
        s.authoritativeRemove(T0 + 1);
        assertThat(s.evictStaleConnecting(T0 + 2)).isFalse();
        assertThat(s.phase()).isEqualTo(Phase.REMOVED);
    }

    // --- Wave 5: reconnect provenance (C3 — no duplicate ADD on the re-dial path) ---

    @Test
    void attach_fromCONNECTING_afterEvictedRedial_returns_RECONNECTED() {
        // THE #245 in-code loop: CONNECTED → evict → beginConnecting (EVICTED → CONNECTING) →
        // re-dial completes → attach. Pre-Wave-5 this returned ACCEPTED and re-emitted a
        // duplicate PeerJoined every ~10s. Provenance (the peer was already announced upstream)
        // must yield RECONNECTED.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.evict(T0 + 3);
        s.beginConnecting(T0 + 4);
        var result = s.attach(liveConnection(), T0 + 5);
        assertThat(result.result())
            .as("re-dial attach of an announced peer is a reconnect, not a fresh accept")
            .isEqualTo(AttachResult.RECONNECTED);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_fromEVICTED_neverConnected_returns_ACCEPTED() {
        // A dial that failed/timed out (CONNECTING → EVICTED) on a peer that NEVER reached
        // CONNECTED: upstream never received an ADD, so the eventual (possibly late, H10)
        // attach must be ACCEPTED — RECONNECTED would suppress the ADD forever.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.evictStaleConnecting(T0 + 2);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
        var result = s.attach(liveConnection(), T0 + 3);
        assertThat(result.result())
            .as("late attach of a never-announced peer is a fresh accept")
            .isEqualTo(AttachResult.ACCEPTED);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
    }

    @Test
    void attach_afterReadmit_returns_ACCEPTED() {
        // readmit resets provenance: upstream saw the REMOVE, so the next attach is a fresh ADD.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.authoritativeRemove(T0 + 3);
        s.readmit(T0 + 4);
        var result = s.attach(liveConnection(), T0 + 5);
        assertThat(result.result())
            .as("attach after readmit is a fresh accept — upstream was told about the REMOVE")
            .isEqualTo(AttachResult.ACCEPTED);
    }

    // --- #491: hasEverConnected() — the grace-scope discriminator ---
    // previouslyConnectedNowEvicted in QuicClusterNetwork keys the missing-peer reconciler's
    // grace bypass off this flag: an EVICTED peer that EVER reached CONNECTED is a lost link to a
    // known-live member (force-dial now), whereas a hung CONNECTING → EVICTED cold-boot dial that
    // NEVER connected must still wait the full higher-id grace. These tests pin both arms.

    @Test
    void hasEverConnected_isFalse_beforeAnyCONNECTED() {
        var s = state();
        assertThat(s.hasEverConnected())
            .as("a fresh INIT peer has never connected")
            .isFalse();
        s.beginConnecting(T0 + 1);
        assertThat(s.hasEverConnected())
            .as("a peer still dialing (CONNECTING) has not yet completed a Hello handshake")
            .isFalse();
    }

    @Test
    void hasEverConnected_isTrue_afterAttachReachesCONNECTED() {
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        assertThat(s.phase()).isEqualTo(Phase.CONNECTED);
        assertThat(s.hasEverConnected())
            .as("a completed Hello handshake (CONNECTED) marks the peer as ever-connected")
            .isTrue();
    }

    @Test
    void hasEverConnected_staysTrue_afterEvictFromCONNECTED() {
        // The #491 positive arm: a member that CONNECTED then lost its link (CONNECTED → EVICTED)
        // stays ever-connected, so previouslyConnectedNowEvicted force-dials it within grace.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.evict(T0 + 3);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
        assertThat(s.hasEverConnected())
            .as("eviction of a previously-CONNECTED link preserves ever-connected provenance")
            .isTrue();
    }

    @Test
    void hasEverConnected_isFalse_afterEvictStaleConnectingNeverConnected() {
        // The #491 negative arm: a hung cold-boot dial (CONNECTING → EVICTED) that NEVER reached
        // CONNECTED must NOT be treated as a lost live link — it stays under the full higher-id
        // grace, so hasEverConnected must remain false.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.evictStaleConnecting(T0 + 2);
        assertThat(s.phase()).isEqualTo(Phase.EVICTED);
        assertThat(s.hasEverConnected())
            .as("a never-connected hung dial evicted from CONNECTING is not ever-connected")
            .isFalse();
    }

    @Test
    void hasEverConnected_resetsToFalse_afterReadmit() {
        // readmit clears upstream provenance (REMOVED → INIT): a re-admitted peer starts fresh and
        // must wait the cold-boot grace again, so ever-connected resets to false.
        var s = state();
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        s.authoritativeRemove(T0 + 3);
        s.readmit(T0 + 4);
        assertThat(s.phase()).isEqualTo(Phase.INIT);
        assertThat(s.hasEverConnected())
            .as("readmit resets provenance — a re-admitted peer is treated as never-connected")
            .isFalse();
    }

    // --- Wave 5: single emission source — exactly one transition record per phase mutation ---

    @Test
    void everyPhaseTransition_emitsExactlyOneRecord_inMutationOrder() {
        var records = new CopyOnWriteArrayList<PeerTransitionRecord>();
        var s = PeerState.peerState(PEER, T0, records::add);

        s.beginConnecting(T0 + 1);                  // INIT -> CONNECTING
        s.attach(liveConnection(), T0 + 2);         // CONNECTING -> CONNECTED (accepted)
        s.evict(T0 + 3);                            // CONNECTED -> EVICTED
        s.beginConnecting(T0 + 4);                  // EVICTED -> CONNECTING
        s.attach(liveConnection(), T0 + 5);         // CONNECTING -> CONNECTED (reconnected)
        s.authoritativeRemove(T0 + 6);              // CONNECTED -> REMOVED
        s.readmit(T0 + 7);                          // REMOVED -> INIT

        assertThat(records).hasSize(7);
        assertThat(records.stream().map(PeerTransitionRecord::cause).toList())
            .containsExactly("begin-connecting",
                             "attach-accepted",
                             "evict",
                             "begin-connecting",
                             "attach-reconnected",
                             "authoritative-remove",
                             "readmit");
    }

    /// #4716: the acceptor writes its Hello in `onBound`, so nothing the announcement sends on the link can precede it.
    /// Mutations that redden it: announce the transition before `onBound`; run `onBound` for a link that is not kept.
    @Test
    void attach_runsOnBoundBeforeTheAnnouncement_andOnlyForAKeptLink() {
        var steps = new CopyOnWriteArrayList<String>();
        var s = PeerState.peerState(PEER, T0, transition -> steps.add(transition.cause()));

        s.attach(liveConnection(), T0 + 1, () -> steps.add("bound"), PeerState.LinkUse.OPEN);
        assertThat(steps).as("accepted").containsExactly("bound", "attach-accepted");

        s.evict(T0 + 2);
        steps.clear();
        s.attach(liveConnection(), T0 + 3, () -> steps.add("bound"), PeerState.LinkUse.OPEN);
        assertThat(steps).as("reconnected").containsExactly("bound", "attach-reconnected");

        s.authoritativeRemove(T0 + 4);
        steps.clear();
        s.attach(liveConnection(), T0 + 5, () -> steps.add("bound"), PeerState.LinkUse.OPEN);
        assertThat(steps).as("refused by the tombstone").isEmpty();
    }

    @Test
    void noopMutations_emitNoRecords() {
        var records = new CopyOnWriteArrayList<PeerTransitionRecord>();
        var s = PeerState.peerState(PEER, T0, records::add);

        s.beginConnecting(T0 + 1);
        records.clear();

        // All of these are no-ops from CONNECTING and must record nothing.
        s.beginConnecting(T0 + 2);
        s.evict(T0 + 3);
        s.readmit(T0 + 4);

        assertThat(records).as("no-op mutations must not produce transition records").isEmpty();
    }

    @Test
    void repeatedAuthoritativeRemove_recordsSingleTransition_noRemovedToRemovedDuplicate() {
        // The Wave-1 journal caught duplicate `authoritative-remove` (REMOVED -> REMOVED)
        // entries — the live specimen of the scattered-emission disease. The chokepoint must
        // dedup: a repeated remove is a pure no-op with NO record.
        var records = new CopyOnWriteArrayList<PeerTransitionRecord>();
        var s = PeerState.peerState(PEER, T0, records::add);
        s.beginConnecting(T0 + 1);
        s.attach(liveConnection(), T0 + 2);
        records.clear();

        assertThat(s.authoritativeRemove(T0 + 3).isPresent()).isTrue();
        assertThat(s.authoritativeRemove(T0 + 4).isEmpty()).isTrue();
        assertThat(s.authoritativeRemove(T0 + 5).isEmpty()).isTrue();

        assertThat(records).hasSize(1);
        assertThat(records.getFirst().from()).isEqualTo(Phase.CONNECTED);
        assertThat(records.getFirst().to()).isEqualTo(Phase.REMOVED);
        assertThat(records.getFirst().cause()).isEqualTo("authoritative-remove");
    }
}
