// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.net.tcp.security.CertificateBundle;
import org.pragmatica.net.tcp.TlsConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #2418, through the real adapter: a certificate rotation that is overtaken by a quorum drop or by a stop must not leave
/// the listeners it bound alive. The rotation re-binds the CONFIGURED port, so a fixed port tells the new listener apart
/// from nothing: after stop() the port must be free again.
///
/// Ordering (#3952): every test FORCES the order it asserts. `beforeRotationReportForTest` is a gate inside the window the
/// race lives in, after the rotation bound its new listeners and before it reports them, and each test installs the
/// interfering call as that gate's body, so "the interference landed mid-rotation" holds by program order
/// (`Fsm.dispatch` runs the handler on the calling thread, so the interference has already moved the machine when the gate
/// returns). An earlier version read `rotation.isResolved()` before the interfering call and inferred the order from it; a
/// descheduled test thread between the read and the call let the rotation resolve first and the test then asserted the
/// wrong contract. The opposite order (the stop lands after the rotation applied) is pinned by
/// `AppHttpServerRotationStopOrderTest`, and the window between the report and its verdict by the last test here.
class AppHttpServerRotationRaceTest {
    private static final long CLOSE_BUDGET_MS = 10_000;

    @Test
    @Timeout(120)
    void rotate_overtakenByQuorumDrop_thenStop_closesTheRotatedListener() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-race-node");
        var gateRan = new AtomicBoolean();

        ((AppHttpServerAdapter) server).beforeRotationReportForTest(() -> quorumDropInsideTheRotation(server, gateRan));
        try {
            TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()),
                                    "app TLS listener");
            var outcome = server.rotateCertificate(rotated).await(timeSpan(60).seconds());

            assertThat(gateRan.get()).as("the quorum drop must have landed mid-rotation").isTrue();
            assertThat(outcome.isSuccess()).as("the rotation itself succeeds").isTrue();
            assertThat(TlsProbe.httpsStatus(port)).as("the rotated listener serves on the configured port").isPositive();
        } finally {
            server.stop().await(timeSpan(30).seconds());
        }

        assertThat(TlsProbe.eventually(() -> !servesCertificate(port, rotated),
                                       CLOSE_BUDGET_MS)).as("after stop(), the listener the rotation bound is closed")
                  .isTrue();
    }

    @Test
    @Timeout(120)
    void rotate_overtakenByStop_isReportedDiscardedAndClosesTheRotatedListener() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-race-node");
        var stopAtGate = new AtomicReference<Promise<Unit>>();

        ((AppHttpServerAdapter) server).beforeRotationReportForTest(() -> stopAtGate.set(server.stop()));
        TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()),
                                "app TLS listener");
        var outcome = server.rotateCertificate(rotated).await(timeSpan(60).seconds());

        assertThat(stopAtGate.get()).as("the stop must have landed mid-rotation").isNotNull();
        assertThat(outcome.isFailure()).as("a rotation whose new listeners were closed is not reported as applied")
                  .isTrue();
        outcome.onFailure(cause -> assertThat(cause).isSameAs(AppHttpRotationError.General.ROTATION_DISCARDED));
        assertThat(TlsProbe.eventually(() -> !servesCertificate(port, rotated),
                                       CLOSE_BUDGET_MS)).as("the listener the rotation bound after stop() is closed")
                  .isTrue();
    }

    /// The verdict of a rotation is the outcome of ITS report. A stop lands before the report (the pair is closed by the
    /// stopped state), and a restart completes between the report and the read of its verdict: the verdict must not follow
    /// the state the restart produced, or the rotation is reported applied with its listeners closed.
    @Test
    @Timeout(120)
    void rotate_stopThenRestartAroundTheReport_isStillReportedDiscarded() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-race-node");
        var stopAtGate = new AtomicReference<Promise<Unit>>();
        var restarted = new AtomicReference<Result<Unit>>();
        var adapter = (AppHttpServerAdapter) server;

        adapter.beforeRotationReportForTest(() -> stopAtGate.set(server.stop()));
        adapter.afterRotationReportForTest(() -> restartOnceTheRotatedListenerIsClosed(server, port, rotated, restarted));
        try {
            TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()),
                                    "app TLS listener");
            var outcome = server.rotateCertificate(rotated).await(timeSpan(60).seconds());

            assertThat(stopAtGate.get()).as("the stop must have landed before the report").isNotNull();
            assertThat(restarted.get()).as("the restart must have run between the report and its verdict").isNotNull();
            TlsProbe.requireStarted(restarted.get(), "restarted app TLS listener");
            assertThat(outcome.isFailure()).as("the rotation's listeners were closed by the stop: not applied").isTrue();
            outcome.onFailure(cause -> assertThat(cause).isSameAs(AppHttpRotationError.General.ROTATION_DISCARDED));
            assertThat(servesCertificate(port, rotated)).as("the rotated certificate is not served").isFalse();
        } finally {
            server.stop().await(timeSpan(30).seconds());
        }
    }

    private static void quorumDropInsideTheRotation(AppHttpServer server, AtomicBoolean gateRan) {
        gateRan.set(true);
        server.onQuorumStateChange(ClusterStateNotification.passive());
    }

    /// Runs on the rotation's own thread, off a separate thread for the bind: the rotated listener is closed by the
    /// report (asynchronously), so the port is polled free before the restart binds it again.
    private static void restartOnceTheRotatedListenerIsClosed(AppHttpServer server,
                                                              int port,
                                                              CertificateBundle rotated,
                                                              AtomicReference<Result<Unit>> restarted) {
        CompletableFuture.runAsync(() -> restarted.set(restartAfterClose(server, port, rotated))).join();
    }

    private static Result<Unit> restartAfterClose(AppHttpServer server, int port, CertificateBundle rotated) {
        try {
            TlsProbe.eventually(() -> nothingListens(port), CLOSE_BUDGET_MS);

            return server.start()
                         .await(timeSpan(30).seconds());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("interrupted while waiting for the rotated listener to close", e);
        }
    }

    /// The restart binds the same port, so it waits until nothing listens on it: a refused TLS handshake only says the
    /// listener stopped answering (it can be mid-close), a refused TCP connect says its socket is gone. A connect is not a
    /// bind, so the port-bind gate does not apply.
    private static boolean nothingListens(int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);

            return false;
        } catch (IOException refused) {
            return true;
        }
    }

    /// True only while the SUBJECT's rotated listener answers: it must complete a TLS handshake presenting the rotated
    /// certificate. A bare connect would also succeed against any other process that took the released port (#3321), and
    /// no such process can present this certificate, so a rival cannot turn the "closed" verdict red.
    private static boolean servesCertificate(int port, CertificateBundle bundle) {
        try {
            var expected = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(bundle.certificatePem()));

            return TlsProbe.sameCertificate(expected, TlsProbe.presentedCertificate(port));
        } catch (Exception notTheSubject) {
            return false;
        }
    }

    private static AppHttpServer appHttpServer(int port) {
        return AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(port),
                                           ForwardingTimeouts.forwardingTimeouts(),
                                           NodeId.nodeId("rotation-race-node").unwrap(),
                                           HttpRouteRegistry.httpRouteRegistry(),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.some(TlsConfig.selfSignedServer()),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.<DeploymentManager> none());
    }
}
