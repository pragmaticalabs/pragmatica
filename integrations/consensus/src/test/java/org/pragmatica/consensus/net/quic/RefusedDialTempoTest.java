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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateProvider;
import org.pragmatica.net.tcp.security.SelfSignedCertificateProvider;

import io.netty.handler.codec.quic.QuicSslContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.clientSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.serverSsl;

/// #4716: how soon a dialer tries again after an acceptor closed its link before the Hello. A refusal the dialer identifies by
/// the close code (the acceptor is alive and will keep a later link) is redialed at the 5 s tempo; a certificate refusal,
/// which looks the same up to the close itself, keeps the growing backoff.
///
/// The reconciler runs on a clock the test moves, against a real acceptor over real QUIC.
///
/// Mutations that redden it: reset the backoff for every failed dial (the certificate test); never reset it, or drop the close
/// code (the tombstone test).
@Timeout(240)
class RefusedDialTempoTest {
    private static final NodeId DIALER = new NodeId("aaa-tempo");
    private static final NodeId ACCEPTOR = new NodeId("zzz-tempo");
    private static final long INITIAL_MS = 5_000L;

    private final List<QuicClusterNetwork> networks = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong(1_000_000L);

    @AfterEach
    void tearDown() {
        networks.forEach(network -> network.stop()
                                           .await(AWAIT));
        networks.clear();
    }

    @Test
    void tombstoneRefusal_isRedialedEveryFiveSeconds() {
        var acceptor = started(ACCEPTOR, clientSsl("tempo-client"));
        var dialer = started(DIALER, clientSsl("tempo-client"));

        acceptor.seedPeerForTests(DIALER, tombstone());
        dialer.setDesiredConnections(() -> List.of(infoOf(ACCEPTOR, acceptor)));

        for (int dial = 1; dial <= 4; dial++) {
            tickAndAwaitFailure(dialer, dial);
            awaitTrue(() -> delayMs(dialer) == 0L, AWAIT, "the refusal reset the backoff");
            assertThat(acceptor.tombstoneRejectionCountForTests(DIALER)).as("control: refused by the tombstone").isEqualTo(dial);
            clock.addAndGet(INITIAL_MS);
        }
    }

    @Test
    void certificateRefusal_growsTheBackoff() {
        var acceptor = started(ACCEPTOR, clientSsl("tempo-client"));
        var dialer = started(DIALER, certificatelessClientSsl());

        dialer.setDesiredConnections(() -> List.of(infoOf(ACCEPTOR, acceptor)));

        tickAndAwaitFailure(dialer, 1);
        assertThat(delayMs(dialer)).as("delay after the first refusal").isEqualTo(INITIAL_MS);
        // Past the first delay with its widest jitter (1.2).
        clock.addAndGet(INITIAL_MS * 6 / 5);
        tickAndAwaitFailure(dialer, 2);
        assertThat(delayMs(dialer)).as("delay after the second refusal").isEqualTo(2 * INITIAL_MS);

        var secondDialAt = dialer.reconcileLastAttemptMsForTests(ACCEPTOR);

        clock.addAndGet(INITIAL_MS);
        dialer.reconcileMissingPeersTick();
        assertThat(dialer.reconcileLastAttemptMsForTests(ACCEPTOR)).as("no dial 5 s after the second refusal").isEqualTo(secondDialAt);
    }

    private static void tickAndAwaitFailure(QuicClusterNetwork dialer, int dial) {
        dialer.reconcileMissingPeersTick();
        awaitTrue(() -> evicted(dialer) && dialFailures(dialer) == dial, AWAIT, "dial " + dial + " was refused");
    }

    private static boolean evicted(QuicClusterNetwork dialer) {
        return dialer.peerPhaseForTests(ACCEPTOR)
                     .filter(phase -> phase == PeerState.Phase.EVICTED)
                     .isPresent();
    }

    private static long dialFailures(QuicClusterNetwork dialer) {
        return dialer.quicMetrics().snapshot().get("quic_dial_failures_total").longValue();
    }

    private static long delayMs(QuicClusterNetwork dialer) {
        return dialer.peerStateForTests(ACCEPTOR).reconcileCurrentDelayMs();
    }

    private static PeerState tombstone() {
        var state = PeerState.peerState(DIALER, System.nanoTime());

        state.authoritativeRemove(System.nanoTime());

        return state;
    }

    private QuicClusterNetwork started(NodeId self, QuicSslContext clientSsl) {
        var network = new QuicClusterNetwork(new TripwireTopology(self, false, TimeSpan.timeSpan(30).seconds()),
                                             LaneProbe.codec(),
                                             LaneProbe.codec(),
                                             MessageRouter.mutable(),
                                             serverSsl("tempo-server"),
                                             clientSsl);

        networks.add(network);
        network.overrideWallClockForTests(clock::get);
        // The scheduled ticks are moved out of the test, so every dial is one the test asked for.
        network.overrideReconcileTickOffsetForTests(() -> 3_600_000L);
        network.startOnPort(0).await(AWAIT).onFailure(cause -> fail("start failed: " + cause.message()));

        return network;
    }

    /// Trusts the cluster CA but presents no certificate: the acceptor refuses it after the dialer's side of the TLS handshake
    /// is complete (#1694).
    private static QuicSslContext certificatelessClientSsl() {
        var ca = SelfSignedCertificateProvider.selfSignedCertificateProvider(ClusterTestTls.DEFAULT_TEST_SECRET.getBytes(StandardCharsets.UTF_8))
                                              .flatMap(CertificateProvider::caCertificate)
                                              .unwrap();
        var config = new TlsConfig.Client(new TlsConfig.Trust.FromCaBytes(ca.caCertificatePem()), Option.empty());

        return QuicTlsProvider.clientContext(config).fold(_ -> fail("client ssl"), ssl -> ssl);
    }
}
