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
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.quic.PeerState.AttachResult;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;

import io.netty.handler.codec.quic.QuicChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.clientSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.connected;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.observeAttaches;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.serverSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.startedNetwork;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #4716 (A-05 / U-005): the acceptor decides whether it keeps a connection BEFORE it answers the Hello. The dialer drains its
/// offline buffer only after the Hello response, so a refused link never takes a frame out of that buffer.
///
/// Both ends are real [QuicClusterNetwork]s over real QUIC. "No Hello" is read from the acceptor's payload byte counter: these
/// acceptors have no other peer and send nothing else, so a zero count means the refused dialer got no answer. That does not
/// depend on whether a Hello and a close reach the dialer together.
///
/// Mutations that redden it: answer the Hello before the attach (the refusal tests); answer it after the attach has returned
/// and the acceptor's own buffer has drained (the full-buffer test).
@Timeout(240)
class AcceptorVerdictTripwireTest {
    private static final NodeId LOW = new NodeId("aaa-verdict");
    private static final NodeId HIGH = new NodeId("zzz-verdict");
    private static final int FRAMES = 20;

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
        var acceptor = startedNetwork(acceptorTopology, recordingRouter(), networks);
        var dialerTopology = topologyOf(LOW);
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable(), networks);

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
        var acceptor = startedNetwork(acceptorTopology, MessageRouter.mutable(), networks);
        var dialer = startedNetwork(topologyOf(LOW), recordingRouter(), networks);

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
        var acceptor = startedNetwork(topologyOf(LOW), MessageRouter.mutable(), networks);
        var dialerTopology = topologyOf(HIGH);
        var dialer = startedNetwork(dialerTopology, MessageRouter.mutable(), networks);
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

    /// An identity retired between the admission of its Hello and the attach (the network's registry knows it as retired, the
    /// server's registry has just admitted it) is told so, and not just cut off.
    @Test
    void retiredIdentity_isToldWhyItIsRefused_whenItWasRetiredAfterItsHelloWasAdmitted() {
        var acceptor = startedNetwork(topologyOf(HIGH), MessageRouter.mutable(), networks);
        var reasons = new CopyOnWriteArrayList<String>();
        var dialerTokens = BootTokens.bootTokens(0x0011L);

        dialerTokens.onSelfRefused(reasons::add);
        var dialerTopology = topologyOf(LOW).addPeer(infoOf(HIGH, acceptor));
        var dialer = startedDialer(dialerTopology, dialerTokens);
        var attaches = observeAttaches(dialer);

        acceptor.setBootTokens(registryRetiring(LOW));
        bufferFrames(dialer, LOW, HIGH, StreamType.CONSENSUS, FRAMES);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(() -> dialFailed(dialer, HIGH) || !attaches.isEmpty(), AWAIT, "the dial was decided");

        assertThat(attaches).as("the retired dialer never attached").isEmpty();
        assertThat(reasons).as("the retired process is told why, once").singleElement().asString().contains("fresh identity");
        assertThat(dialer.offlineBufferSizeForTests(HIGH)).as("frames still held by the dialer").isEqualTo(FRAMES);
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
        return new TripwireTopology(self, false, TimeSpan.timeSpan(30).seconds());
    }

    private MessageRouter recordingRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(LaneProbe.class, received::add);

        return router;
    }

    private QuicClusterNetwork startedDialer(TripwireTopology topology, BootTokens tokens) {
        var codec = LaneProbe.codec();
        var network = new QuicClusterNetwork(topology,
                                             codec,
                                             codec,
                                             MessageRouter.mutable(),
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

    private static PeerState connectedOverOwnDial(NodeId peer, NodeId self) {
        var state = PeerState.peerState(peer, System.nanoTime());
        var channel = mock(QuicChannel.class);

        when(channel.isActive()).thenReturn(true);
        state.attach(QuicPeerConnection.quicPeerConnection(peer, self, 5L, channel), System.nanoTime());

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
