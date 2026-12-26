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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectionFailed;
import org.pragmatica.consensus.net.quic.PeerState.AttachResult;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.quic.QuicChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.invocation.InvocationOnMock;

import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.clientSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.connected;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.observeAttaches;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.serverSsl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;


/// #4716 (A-05 / U-005): the acceptor decides whether it keeps a connection BEFORE it answers the Hello. The dialer drains its
/// offline buffer only after the Hello response, so a refused link never takes a frame out of that buffer.
///
/// Both ends are real [QuicClusterNetwork]s over real QUIC. "No Hello" is read from the acceptor's payload byte counter: these
/// acceptors have no other peer and send nothing else, so a zero count means the refused dialer got no answer. That does not
/// depend on whether a Hello and a close reach the dialer together.
///
/// Mutation that reddens it: answer the Hello before the attach (the refusal tests). Answering it after the transition is
/// announced does not: the acceptor's own buffer drains only once the attach has returned. That order is pinned by
/// `PeerStateTest.attach_runsOnBoundBeforeTheAnnouncement_andOnlyForAKeptLink`.
@Timeout(240)
class AcceptorVerdictTripwireTest {
    private static final NodeId LOW = new NodeId("aaa-verdict");
    private static final NodeId HIGH = new NodeId("zzz-verdict");
    private static final int FRAMES = 20;
    private static final TimeSpan SHORT_PING = TimeSpan.timeSpan(500).millis();
    private static final long PARKED_NANOS = 500_000_000L;

    private final List<QuicClusterNetwork> networks = new ArrayList<>();
    private final List<LaneProbe> received = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop()
                                           .await(AWAIT));
        networks.clear();
    }

    @Test
    void dialer_keepsFramesBuffered_whileATombstonedAcceptorRefuses_andTheyArriveInOrderAfterReadmission() {
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, recordingRouter());
        var dialerTopology = topologyOf(LOW);
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable());

        acceptor.seedPeerForTests(LOW, tombstoneOf(LOW));
        dialerTopology.addPeer(infoOf(HIGH, acceptor));
        bufferFrames(dialer, LOW, HIGH, StreamType.CONSENSUS, FRAMES);
        var attaches = observeAttaches(dialer);

        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> acceptor.tombstoneRejectionCountForTests(LOW) == 1, AWAIT, "the acceptor refused the dial");
        awaitTrue(() -> dialFailed(dialer, HIGH), AWAIT, "the refused dial failed at the dialer");

        assertNoHelloAndBufferWhole(acceptor, dialer, HIGH, attaches);

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the kept frames arrived after the readmission");

        assertThat(markers()).as("every kept frame, once, in send order").isEqualTo(markersUpTo(FRAMES));
    }

    /// The acceptor's own buffer drains onto the CONTROL lane, the lane of the Hello. A frame ahead of the Hello fails the
    /// dialer's handshake, so one successful dial plus the first buffered frame next proves the Hello was the first frame.
    @Test
    void acceptedDial_getsTheHelloFirst_whenTheAcceptorsOwnBufferIsFull() {
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter());

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        bufferFrames(acceptor, HIGH, LOW, StreamType.CONTROL, PeerState.OFFLINE_BUFFER_MAX);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> connected(dialer, HIGH) && !received.isEmpty(),
                  AWAIT,
                  "the dial succeeded and the acceptor's buffered frames followed");

        assertThat(dialFailures(dialer)).as("no dial failed on a frame that came before the Hello").isZero();
        assertThat(markers().getFirst()).as("the first frame after the Hello").isEqualTo("frame-0");
    }

    /// The dual-dial race at the acceptor: the link it dialed itself (lower dialer id, greater generation) is up when the
    /// other end's dial arrives and loses the arbitration.
    @Test
    void dialer_keepsFramesBuffered_whenItsDialLosesTheDualDialRace() {
        var acceptor = startedNetwork(topologyOf(LOW), MessageRouter.mutable());
        var dialerTopology = topologyOf(HIGH);
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable());
        var decisions = observeAttaches(acceptor);
        var attaches = observeAttaches(dialer);

        acceptor.seedPeerForTests(HIGH, connectedOverOwnDial(HIGH, LOW));
        dialerTopology.addPeer(infoOf(LOW, acceptor));
        bufferFrames(dialer, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        dialer.dialForTests(infoOf(LOW, acceptor), true);
        awaitTrue(() -> !decisions.isEmpty(), AWAIT, "the acceptor arbitrated the dial");
        assertThat(decisions.getFirst().result()).as("control: the dial lost to the incumbent")
                  .isEqualTo(Option.some(AttachResult.DUPLICATE));
        awaitTrue(() -> dialFailed(dialer, LOW), AWAIT, "the refused dial failed at the dialer");

        assertNoHelloAndBufferWhole(acceptor, dialer, LOW, attaches);
    }

    /// The dual-dial race with two real links. HIGH's Hello is parked in LOW's admission while LOW dials HIGH and wins; HIGH
    /// drains its buffer over the winner, and only then does LOW decide, and refuse, HIGH's own dial.
    @Test
    void dualDialLoser_isRefusedQuietly_andItsFramesGoOverTheWinnerInOrder() {
        var parked = new AtomicBoolean();
        var release = Promise.<Unit>promise();
        var failures = new CopyOnWriteArrayList<ConnectionFailed>();
        var highRouter = MessageRouter.mutable();
        var lowTopology = topologyOf(LOW);
        var highTopology = topologyOf(HIGH);
        var low = startedNetwork(lowTopology, recordingRouter(), parkingFirstHello(parked, release));

        highRouter.addRoute(ConnectionFailed.class, failures::add);
        var high = startedNetwork(highTopology, highRouter);

        lowTopology.addPeer(infoOf(HIGH, high));
        highTopology.addPeer(infoOf(LOW, low));
        // Only the tick this test runs itself.
        high.overrideReconcileTickOffsetForTests(() -> 3_600_000L);
        high.setDesiredConnections(() -> List.of(infoOf(LOW, low)));
        var decisions = observeAttaches(low);

        bufferFrames(high, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        high.dialForTests(infoOf(LOW, low), true);
        awaitTrue(parked::get, AWAIT, "HIGH's Hello is parked at LOW");
        low.dialForTests(infoOf(HIGH, high), false);
        awaitTrue(() -> connected(low, HIGH) && received.size() >= FRAMES, AWAIT, "LOW's dial won and carried HIGH's frames");
        var winner = high.activeConnectionForTests(LOW);

        release.succeed(Unit.unit());
        awaitTrue(() -> high.quicMetrics().dialAbandonedCount() == 1, AWAIT, "HIGH dropped its refused dial");
        high.reconcileMissingPeersTick();
        IntStream.range(FRAMES, 2 * FRAMES)
                 .forEach(i -> high.send(LOW, LaneProbe.laneProbe(HIGH, StreamType.CONSENSUS, "frame-" + i)));
        awaitTrue(() -> received.size() >= 2 * FRAMES, AWAIT, "the winner still carries frames after the refusal");

        assertThat(decisions.getLast().result()).as("control: HIGH's dial lost the arbitration at LOW")
                  .isEqualTo(Option.some(AttachResult.DUPLICATE));
        assertThat(markers()).as("every frame, once, in send order").isEqualTo(markersUpTo(2 * FRAMES));
        assertThat(high.activeConnectionForTests(LOW)).as("the winner is untouched").isEqualTo(winner);
        assertThat(connected(low, HIGH) && connected(high, LOW)).as("both ends keep the one link").isTrue();
        assertThat(dialFailures(high)).as("dial failures counted at the loser's dialer").isZero();
        assertThat(failures).as("peer failures reported by the loser's dialer").isEmpty();
        assertThat(high.reconcileLastAttemptMsForTests(LOW)).as("redials while the winner is up").isZero();
        assertThat(high.peerStateForTests(LOW).reconcileCurrentDelayMs()).as("reconcile backoff").isZero();
    }

    /// The acceptor still holds the dialer's previous link, dead but not yet noticed: the next dial outranks it and is kept at
    /// once, so the refusal cannot outlast the dead link.
    @Test
    void redial_isKeptAtOnce_whenTheAcceptorStillHoldsTheDialersDeadLink() {
        var acceptor = startedNetwork(topologyOf(LOW), recordingRouter());
        var dialerTopology = topologyOf(HIGH);
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable());

        dialerTopology.addPeer(infoOf(LOW, acceptor));
        acceptor.seedPeerForTests(HIGH, connectedOver(HIGH, HIGH, 1L));
        bufferFrames(dialer, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        assertThat(dialer.peerStateForTests(LOW).nextDialGeneration()).as("control: the generation of the dead link").isEqualTo(1L);

        dialer.dialForTests(infoOf(LOW, acceptor), true);
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the first redial carried the frames");

        assertThat(dialFailures(dialer)).as("refused redials").isZero();
        assertThat(markers()).as("every kept frame, once, in send order").isEqualTo(markersUpTo(FRAMES));
    }

    /// The worst case of a dead link: it was dialed by the acceptor and ties with the dialer's first generation. One dial is
    /// refused with the frames kept, the second outranks the incumbent.
    @Test
    void secondDial_isKept_whenTheFirstTiedWithTheAcceptorsOwnDeadLink() {
        var acceptor = startedNetwork(topologyOf(LOW), recordingRouter());
        var dialerTopology = topologyOf(HIGH);
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable());
        var attaches = observeAttaches(dialer);

        dialerTopology.addPeer(infoOf(LOW, acceptor));
        acceptor.seedPeerForTests(HIGH, connectedOver(HIGH, LOW, 1L));
        bufferFrames(dialer, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        dialer.dialForTests(infoOf(LOW, acceptor), true);
        awaitTrue(() -> dialFailed(dialer, LOW), AWAIT, "the tied dial was refused");
        assertNoHelloAndBufferWhole(acceptor, dialer, LOW, attaches);

        dialer.dialForTests(infoOf(LOW, acceptor), true);
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the second dial carried the frames");

        assertThat(markers()).as("every kept frame, once, in send order").isEqualTo(markersUpTo(FRAMES));
    }

    /// An identity retired between the admission of its Hello and the attach (the network's registry knows it as retired, the
    /// server's registry has just admitted it) is told so, and not just cut off.
    @Test
    void retiredIdentity_isToldWhyItIsRefused_whenItWasRetiredAfterItsHelloWasAdmitted() {
        var acceptor = startedNetwork(topologyOf(HIGH), MessageRouter.mutable());
        var reasons = new CopyOnWriteArrayList<String>();
        var dialerTokens = BootTokens.bootTokens(0x0011L);

        dialerTokens.onSelfRefused(reasons::add);
        var dialerTopology = topologyOf(LOW).addPeer(infoOf(HIGH, acceptor));
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable(), dialerTokens);
        var attaches = observeAttaches(dialer);

        acceptor.setBootTokens(registryRetiring(LOW));
        bufferFrames(dialer, LOW, HIGH, StreamType.CONSENSUS, FRAMES);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> dialFailed(dialer, HIGH) || !attaches.isEmpty(), AWAIT, "the dial was decided");

        assertThat(attaches).as("the retired dialer never attached").isEmpty();
        assertThat(reasons).as("the retired process is told why, once").singleElement().asString().contains("fresh identity");
        assertThat(dialer.offlineBufferSizeForTests(HIGH)).as("frames still held by the dialer").isEqualTo(FRAMES);
    }

    /// #4801: the dialer's own admission of the acceptor is still pending. The acceptor may not take a frame out of its buffer for
    /// a link the dialer has not taken.
    @Test
    void acceptor_keepsControlFramesBuffered_whileTheDialerIsStillAdmitting_andTheyArriveInOrder() {
        assertHeldWhileTheDialerIsAdmitting(StreamType.CONTROL);
    }

    @Test
    void acceptor_keepsConsensusFramesBuffered_whileTheDialerIsStillAdmitting_andTheyArriveInOrder() {
        assertHeldWhileTheDialerIsAdmitting(StreamType.CONSENSUS);
    }

    private void assertHeldWhileTheDialerIsAdmitting(StreamType lane) {
        var parked = new AtomicBoolean();
        var release = Promise.<Unit>promise();
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter(), parkingFirstHello(parked, release));

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        bufferFrames(acceptor, HIGH, LOW, lane, FRAMES);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(parked::get, AWAIT, "the acceptor's Hello is parked at the dialer");
        assertThat(connected(acceptor, LOW)).as("control: the acceptor bound the link").isTrue();
        LockSupport.parkNanos(PARKED_NANOS);
        assertThat(acceptor.offlineBufferSizeForTests(LOW)).as("frames the acceptor holds while the dialer decides").isEqualTo(FRAMES);

        release.succeed(Unit.unit());
        awaitTrue(() -> connected(dialer, HIGH), AWAIT, "control: the dial completed");
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the held frames arrived");

        assertThat(dialer.quicMetrics().framesDuringAdmissionCount()).as("frames the undecided dialer had to drop").isZero();
        assertThat(markers()).as("every held frame, once, in send order, on " + lane).isEqualTo(markersUpTo(FRAMES));
    }

    /// #4801: the dialer refuses the acceptor after the acceptor's Hello (its identity ledger answers UNAVAILABLE once).
    @Test
    void acceptor_keepsFramesBuffered_whenTheDialerRefusesAfterTheHello_andTheRedialCarriesThem() {
        var refused = new AtomicBoolean();
        var tokens = spy(BootTokens.bootTokens(0x0044L));

        doAnswer(invocation -> refused.compareAndSet(false, true)
                               ? Promise.success(BootTokens.Admission.UNAVAILABLE)
                               : invocation.callRealMethod()).when(tokens).admitOffered(any(), anyLong(), any());
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter(), tokens);

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        bufferFrames(acceptor, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> dialFailed(dialer, HIGH), AWAIT, "control: the dialer refused the link after the Hello");
        assertThat(acceptor.offlineBufferSizeForTests(LOW)).as("frames the acceptor holds after the refusal").isEqualTo(FRAMES);

        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the redial carried the held frames");

        assertThat(markers()).as("every held frame, once, in send order").isEqualTo(markersUpTo(FRAMES));
    }

    /// #4801: a send made while the acceptor waits for the dialer goes behind the frames already buffered.
    @Test
    void acceptor_sendsMadeDuringTheHold_arriveAfterTheBufferedOnes_andNoFrameReachesAnUndecidedDialer() {
        var parked = new AtomicBoolean();
        var release = Promise.<Unit>promise();
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter(), parkingFirstHello(parked, release));

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        bufferFrames(acceptor, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(parked::get, AWAIT, "the acceptor's Hello is parked at the dialer");
        sendFrames(acceptor, FRAMES, 2 * FRAMES);
        assertThat(acceptor.offlineBufferSizeForTests(LOW)).as("frames held during the hold").isEqualTo(2 * FRAMES);

        release.succeed(Unit.unit());
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the held frames arrive");
        sendFrames(acceptor, 2 * FRAMES, 3 * FRAMES);
        awaitTrue(() -> received.size() >= 3 * FRAMES, AWAIT, "all frames arrived");

        assertThat(markers()).as("every frame, once, in send order").isEqualTo(markersUpTo(3 * FRAMES));
        assertThat(dialer.quicMetrics().framesDuringAdmissionCount()).as("frames the undecided dialer had to drop").isZero();
    }

    /// The counter behind the zero above: a frame written past the hold, straight onto the CONTROL stream, is counted.
    @Test
    void undecidedDialer_countsTheFramesItDrops() {
        var parked = new AtomicBoolean();
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter(), parkingFirstHello(parked, Promise.promise()));

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(parked::get, AWAIT, "the acceptor's Hello is parked at the dialer");
        var control = acceptor.activeConnectionForTests(LOW).unwrap().stream(StreamType.CONTROL).unwrap();

        control.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{1}));
        control.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{2}));

        awaitTrue(() -> dialer.quicMetrics().framesDuringAdmissionCount() == 2, AWAIT, "both dropped frames are counted");
    }

    /// #4801: a dialer that took the link but never says so. The liveness sweep ends the link; the frames wait for the next one.
    @Test
    void acceptor_keepsFramesThroughTheSweepOfASilentDialer_andTheNextLinkCarriesThem() {
        var acceptorTopology = topologyOf(HIGH, SHORT_PING);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter());

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        bufferFrames(acceptor, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        dialer.blackhole(true);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> connected(dialer, HIGH) && connected(acceptor, LOW), AWAIT, "control: both ends bound the link");
        awaitTrue(() -> !connected(acceptor, LOW), AWAIT, "the sweep evicted the silent link");
        assertThat(acceptor.offlineBufferSizeForTests(LOW)).as("frames kept through the sweep").isEqualTo(FRAMES);

        awaitTrue(() -> !connected(dialer, HIGH), AWAIT, "the dialer saw the close");
        dialer.blackhole(false);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the next link carried the frames");

        assertThat(markers()).as("every held frame, once, in send order").isEqualTo(markersUpTo(FRAMES));
    }

    /// #4801: a dialer of an earlier build sends no KeepAlive at its attach; its first keepalive tick ends the hold.
    @Test
    void acceptor_releasesItsFrames_atTheFirstKeepaliveTick_ofADialerThatSendsNoneAtAttach() {
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW, SHORT_PING), recordingRouter());

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        bufferFrames(acceptor, HIGH, LOW, StreamType.CONSENSUS, FRAMES);
        dialer.blackhole(true);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> connected(dialer, HIGH) && connected(acceptor, LOW), AWAIT, "control: both ends bound the link");
        LockSupport.parkNanos(PARKED_NANOS);
        assertThat(acceptor.offlineBufferSizeForTests(LOW)).as("frames held without a signal").isEqualTo(FRAMES);

        dialer.blackhole(false);
        awaitTrue(() -> received.size() >= FRAMES, AWAIT, "the tick released the frames");

        assertThat(markers()).as("every held frame, once, in send order").isEqualTo(markersUpTo(FRAMES));
    }

    /// #4801: more bytes than the link takes at once, on a lane that refuses a write while it is not writable.
    @Test
    void acceptor_drainsABufferLargerThanTheLane_withoutLosingOrReorderingAFrame() {
        var padding = "x".repeat(4_096);
        var frames = 5_000;
        var acceptorTopology = topologyOf(HIGH);
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable());
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter());

        acceptorTopology.addPeer(infoOf(LOW, dialer));
        IntStream.range(0, frames)
                 .forEach(i -> acceptor.send(LOW, LaneProbe.laneProbe(HIGH, StreamType.KV, "frame-" + i + padding)));
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> received.size() >= frames, AWAIT.plus(AWAIT), () -> "all frames arrived, received " + received.size());

        assertThat(markers().stream().map(marker -> marker.replace(padding, "")).toList()).as("every frame, once, in send order")
                  .isEqualTo(markersUpTo(frames));
        assertThat(acceptor.quicMetrics().droppedAfterSentSnapshot()).as("frames lost after Sent").isEmpty();
    }

    private static void sendFrames(QuicClusterNetwork sender, int from, int to) {
        IntStream.range(from, to)
                 .forEach(i -> sender.send(LOW, LaneProbe.laneProbe(HIGH, StreamType.CONSENSUS, "frame-" + i)));
    }

    private static void assertNoHelloAndBufferWhole(QuicClusterNetwork acceptor,
                                                    QuicClusterNetwork dialer,
                                                    NodeId acceptorId,
                                                    List<QuicClusterNetwork.AttachObservation> dialerAttaches) {
        assertThat(acceptor.quicMetrics().bytesSentCount()).as("payload bytes the refusing acceptor sent: a Hello is the only candidate")
                  .isZero();
        assertThat(dialerAttaches).as("the refused dialer never attached").isEmpty();
        assertThat(dialer.offlineBufferSizeForTests(acceptorId)).as("frames still held by the dialer").isEqualTo(FRAMES);
    }

    private static TripwireTopology topologyOf(NodeId self) {
        return topologyOf(self, TimeSpan.timeSpan(30).seconds());
    }

    private static TripwireTopology topologyOf(NodeId self, TimeSpan pingInterval) {
        return new TripwireTopology(self, false, pingInterval);
    }

    private MessageRouter recordingRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(LaneProbe.class, received::add);

        return router;
    }

    private QuicClusterNetwork startedNetwork(TripwireTopology topology, MessageRouter router) {
        return TransportTripwireFixtures.startedNetwork(topology, router, networks);
    }

    private QuicClusterNetwork startedNetwork(TripwireTopology topology, MessageRouter router, BootTokens tokens) {
        var codec = LaneProbe.codec();
        var network = new QuicClusterNetwork(topology,
                                             codec,
                                             codec,
                                             router,
                                             serverSsl("tripwire-server"),
                                             clientSsl("tripwire-client"));

        networks.add(network);
        network.setBootTokens(tokens);
        network.startOnPort(0).await(AWAIT).onFailure(cause -> fail("start failed: " + cause.message()));

        return network;
    }

    private static void bufferFrames(QuicClusterNetwork sender, NodeId self, NodeId target, StreamType lane, int count) {
        IntStream.range(0, count).forEach(i -> sender.send(target, LaneProbe.laneProbe(self, lane, "frame-" + i)));
        assertThat(sender.offlineBufferSizeForTests(target)).as("control: the sender holds the frames before the dial")
                  .isEqualTo(count);
    }

    private static PeerState tombstoneOf(NodeId peer) {
        var state = PeerState.peerState(peer, System.nanoTime());

        state.authoritativeRemove(System.nanoTime());

        return state;
    }

    /// Passes every Hello to the real registry, but holds the first verdict back until `release`.
    private static BootTokens parkingFirstHello(AtomicBoolean parked, Promise<Unit> release) {
        var tokens = spy(BootTokens.bootTokens(0x0033L));

        doAnswer(invocation -> heldBack(invocation, parked, release)).when(tokens).admitOffered(any(), anyLong(), any());

        return tokens;
    }

    private static Object heldBack(InvocationOnMock invocation, AtomicBoolean parked, Promise<Unit> release) throws Throwable {
        var verdict = (Promise<?>) invocation.callRealMethod();

        return parked.compareAndSet(false, true)
               ? release.flatMap(_ -> verdict)
               : verdict;
    }

    private static PeerState connectedOverOwnDial(NodeId peer, NodeId self) {
        return connectedOver(peer, self, 5L);
    }

    private static PeerState connectedOver(NodeId peer, NodeId initiator, long generation) {
        var state = PeerState.peerState(peer, System.nanoTime());
        var channel = mock(QuicChannel.class);

        when(channel.isActive()).thenReturn(true);
        state.attach(QuicPeerConnection.quicPeerConnection(peer, initiator, generation, channel), System.nanoTime());

        return state;
    }

    private static BootTokens registryRetiring(NodeId peer) {
        var tokens = BootTokens.bootTokens(0x5E1FL);

        tokens.admit(peer, 0x0011L);
        tokens.admit(peer, 0x0022L);
        assertThat(tokens.isRetired(peer)).as("control: the identity is retired").isTrue();

        return tokens;
    }

    private static boolean dialFailed(QuicClusterNetwork dialer, NodeId peer) {
        return dialFailures(dialer) == 1 && dialer.peerPhaseForTests(peer)
                                                  .filter(phase -> phase == PeerState.Phase.EVICTED)
                                                  .isPresent();
    }

    private static long dialFailures(QuicClusterNetwork dialer) {
        return dialer.quicMetrics().snapshot().get("quic_dial_failures_total").longValue();
    }

    private List<String> markers() {
        return received.stream().map(LaneProbe::marker).toList();
    }

    private static List<String> markersUpTo(int count) {
        return IntStream.range(0, count).mapToObj(i -> "frame-" + i).toList();
    }
}
