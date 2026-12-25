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

import io.netty.channel.EventLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.StreamType;

import java.net.InetSocketAddress;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLPeerUnverifiedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.addressOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.clientSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.connected;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.holdsFor;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.serverSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.startedNetwork;

/// Certificate rotation of a serving node: what its peers keep, and what it never gives up.
///
/// D-01 (cluster T assessment, rc4 `7c786db0d3`; a tripwire pair): a rotation closes every connection the node ACCEPTED, and
/// their dialers re-dial. The new certificate is swapped in on the live socket by replacing the QUIC codec, and the old codec
/// closes the connections it carried. `tls-certificates.md` says they are "unaffected ... sub-second". Whether they should
/// survive is left to the overhaul; the real assertion states only the operator-visible claim.
///
/// D-02 (same assessment) is fixed: a rotation used to release the port and bind it again, and one that lost it left a node that
/// failed every later rotation. The port is never released now, and a failed rotation leaves the node serving.
@Timeout(120)
class CertificateRotationTripwireTest {
    private static final NodeId LOW = new NodeId("aaa-rot");
    private static final NodeId HIGH = new NodeId("zzz-rot");
    private static final TimeSpan WINDOW = TimeSpan.timeSpan(3).seconds();
    private static final TimeSpan FAST_PING = TimeSpan.timeSpan(30).seconds();

    private final List<QuicClusterNetwork> networks = new ArrayList<>();
    private final List<LaneProbe> deliveredToHigh = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop().await(AWAIT));
        networks.clear();
    }

    private record Pair(QuicClusterNetwork low, QuicClusterNetwork high) {}

    private Pair connectedPair() {
        var highRouter = MessageRouter.mutable();

        highRouter.addRoute(LaneProbe.class, deliveredToHigh::add);
        var low = startedNetwork(new TripwireTopology(LOW, false, FAST_PING), MessageRouter.mutable(), networks);
        var high = startedNetwork(new TripwireTopology(HIGH, false, FAST_PING), highRouter, networks);

        low.dialForTests(infoOf(HIGH, high), false);
        awaitTrue(() -> connected(low, HIGH) && connected(high, LOW), AWAIT, "both ends CONNECTED");

        return new Pair(low, high);
    }

    /// True when the acceptor kept the very same connection to the dialer for the whole window after a rotation.
    private boolean acceptedLinkSurvivesARotation() {
        var pair = connectedPair();
        var before = pair.high().activeConnectionForTests(LOW).or((QuicPeerConnection) null);

        assertThat(before).as("control: the acceptor holds a connection to the dialer before the rotation").isNotNull();
        pair.high()
            .rotateCertificate(serverSsl("rotated-server"), clientSsl("rotated-client"))
            .await(AWAIT)
            .onFailure(cause -> fail("control: the rotation itself must succeed: " + cause.message()));

        return holdsFor(() -> pair.high().activeConnectionForTests(LOW).or((QuicPeerConnection) null) == before, WINDOW);
    }

    @Test
    void rotateCertificate_dropsTheLinksTheNodeAccepted() {
        assertThat(acceptedLinkSurvivesARotation())
            .as("TRIPWIRE D-01: after rotating the acceptor's certificate, the connection it had accepted is gone within "
                + "3 s (the replaced QUIC codec closes the connections it carried). Accepted links now "
                + "survive a rotation. Delete this tripwire and enable "
                + "rotateCertificate_keepsTheLinksTheNodeAccepted.")
            .isFalse();
    }

    @Disabled("D-01: enable when certificate rotation no longer closes the accepted links (links accepted before the rotation survive it). "
              + "Today red: the accepted connection is closed.")
    @Test
    void rotateCertificate_keepsTheLinksTheNodeAccepted() {
        assertThat(acceptedLinkSurvivesARotation()).as("accepted link survives the rotation").isTrue();
    }

    /// The cluster port stays bound for the whole rotation: nothing else can take it, and SWIM, which rides the same socket
    /// (#3899), never loses it. Mutation that reddens it: stop the server and start a new one.
    @Test
    void rotateCertificate_neverReleasesThePort() {
        var high = startedNetwork(new TripwireTopology(HIGH, false, FAST_PING), MessageRouter.mutable(), networks);
        var port = high.boundPort().or(-1);
        var shared = high.sharedUdpPort().or(() -> fail("the QUIC network shares its port"));
        var loop = shared.eventLoop().or((EventLoop) null);

        assertThat(loop).as("control: the shared socket has a loop before the rotation").isNotNull();

        for (var round = 1; round <= 3; round++) {
            var rotation = high.rotateCertificate(serverSsl("rotated-server-" + round), clientSsl("rotated-client-" + round));

            do {
                assertThat(shared.boundPort().or(-1)).as("rotation %d: the shared socket is bound throughout", round).isEqualTo(port);
            } while (!rotation.isResolved());
            rotation.await(AWAIT).onFailure(cause -> fail("rotation failed: " + cause.message()));
            assertThat(high.boundPort().or(-1)).as("rotation %d keeps the port", round).isEqualTo(port);
            assertThat(shared.eventLoop().or((EventLoop) null)).as("rotation %d keeps the socket's loop", round).isSameAs(loop);
            assertThat(loop.isShuttingDown()).as("rotation %d leaves the loop running", round).isFalse();
        }
    }

    /// A rotation that fails changes nothing for the peers: the accepted link stays, a new one is accepted, and the next
    /// rotation succeeds. The failure is a CLIENT context in the server's place, which the QUIC codec refuses.
    @Test
    void rotateCertificate_thatFails_leavesTheNodeServing() {
        var pair = connectedPair();
        var high = pair.high();
        var port = high.boundPort().or(-1);
        var before = high.activeConnectionForTests(LOW).or((QuicPeerConnection) null);

        high.rotateCertificate(clientSsl("not-a-server"), clientSsl("rotated-client"))
            .await(AWAIT)
            .onSuccess(_ -> fail("control: the rotation was expected to fail"))
            .onFailure(cause -> assertThat(cause).isInstanceOf(QuicTransportError.CertificateRotationFailed.class));

        assertThat(high.boundPort().or(-1)).as("the port is still bound").isEqualTo(port);
        assertThat(holdsFor(() -> high.activeConnectionForTests(LOW).or((QuicPeerConnection) null) == before, WINDOW)).as("the accepted link stays").isTrue();
        assertAcceptsADialFrom(new NodeId("bbb-rot"), high, "after the failed rotation");

        high.rotateCertificate(serverSsl("rotated-server"), clientSsl("rotated-client"))
            .await(AWAIT)
            .onFailure(cause -> fail("the next rotation must succeed: " + cause.message()));
        assertAcceptsADialFrom(new NodeId("ccc-rot"), high, "after the next rotation");
    }

    private void assertAcceptsADialFrom(NodeId dialer, QuicClusterNetwork high, String when) {
        var network = startedNetwork(new TripwireTopology(dialer, false, FAST_PING), MessageRouter.mutable(), networks);

        network.dialForTests(infoOf(HIGH, high), false);
        awaitTrue(() -> connected(network, HIGH) && connected(high, dialer), AWAIT, "a new inbound link " + when);
    }

    /// The close that makes a dialer re-dial must not overtake the new certificate: a dialer that re-dials the moment its
    /// connection closes is served the NEW one. Mutation that reddens it: close the accepted connections before the new
    /// codec is installed.
    @Test
    void redialAtTheCloseOfTheAcceptedLink_getsTheNewCertificate() throws Exception {
        var high = startedNetwork(new TripwireTopology(HIGH, false, FAST_PING), MessageRouter.mutable(), networks);
        var client = QuicClusterClient.quicClusterClient(LOW,
                                                         addressOf("127.0.0.1", 19994),
                                                         Map.of(),
                                                         LaneProbe.codec(),
                                                         LaneProbe.codec(),
                                                         QuicTransportMetrics.quicTransportMetrics(),
                                                         clientSsl("redialer"),
                                                         Option.empty(),
                                                         (_, _) -> {});

        try {
            var target = new InetSocketAddress("127.0.0.1", high.boundPort().or(-1));
            var first = connect(client, target);
            var oldCertificate = certificateServedOn(first);
            var redial = new CompletableFuture<Promise<QuicPeerConnection>>();

            first.connection().closeFuture().addListener(_ -> redial.complete(client.connect(HIGH, target)));
            high.rotateCertificate(serverSsl("rotated-server"), clientSsl("rotated-client"))
                .await(AWAIT)
                .onFailure(cause -> fail("rotation failed: " + cause.message()));

            var second = redial.get(AWAIT.millis(), TimeUnit.MILLISECONDS)
                               .await(AWAIT)
                               .fold(cause -> fail("the re-dial failed: " + cause.message()), link -> link);

            assertThat(certificateServedOn(second)).as("the certificate served to the re-dial").isNotEqualTo(oldCertificate);
        } finally {
            client.close().await(AWAIT);
        }
    }

    private static QuicPeerConnection connect(QuicClusterClient client, InetSocketAddress target) {
        return client.connect(HIGH, target).await(AWAIT).fold(cause -> fail("dial failed: " + cause.message()), link -> link);
    }

    private static Certificate certificateServedOn(QuicPeerConnection link) throws SSLPeerUnverifiedException {
        return link.connection().sslEngine().getSession().getPeerCertificates()[0];
    }
}
