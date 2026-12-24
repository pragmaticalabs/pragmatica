// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.aether.http.fsm.AppHttpContext;
import org.pragmatica.aether.http.fsm.AppHttpEvents;
import org.pragmatica.http.server.HttpServer;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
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
    private static final int RESTARTED_PORT = 1;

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
    ///
    /// The restart is made over the FSM (`StartRequested`, then the listener's `H1Ready`) with a stand-in listener, not by a
    /// real `start()`: the gate runs on the rotated listener's own event loop, which has to stay free for the stop's close
    /// of that listener to run, and a real restart would bind the port that close has not released yet.
    @Test
    @Timeout(120)
    void rotate_stopThenRestartAroundTheReport_isStillReportedDiscarded() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-race-node");
        var stopAtGate = new AtomicReference<Promise<Unit>>();
        var restartedIn = new AtomicReference<AppHttpContext>();
        var adapter = (AppHttpServerAdapter) server;

        adapter.beforeRotationReportForTest(() -> stopAtGate.set(server.stop()));
        adapter.afterRotationReportForTest(context -> restartOverTheFsm(context, restartedIn));
        try {
            TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()),
                                    "app TLS listener");
            var outcome = server.rotateCertificate(rotated).await(timeSpan(60).seconds());

            assertThat(stopAtGate.get()).as("the stop must have landed before the report").isNotNull();
            assertThat(restartedIn.get()).as("the restart must have run between the report and its verdict").isNotNull();
            assertThat(restartedIn.get().boundPort().or(-1)).as("control: the machine serves again after the restart")
                      .isEqualTo(RESTARTED_PORT);
            assertThat(outcome.isFailure()).as("the rotation's listeners were closed by the stop: not applied").isTrue();
            outcome.onFailure(cause -> assertThat(cause).isSameAs(AppHttpRotationError.General.ROTATION_DISCARDED));
            assertThat(TlsProbe.eventually(() -> !servesCertificate(port, rotated),
                                           CLOSE_BUDGET_MS)).as("the listener the rotation bound is closed")
                      .isTrue();
        } finally {
            server.stop().await(timeSpan(30).seconds());
        }
    }

    private static void quorumDropInsideTheRotation(AppHttpServer server, AtomicBoolean gateRan) {
        gateRan.set(true);
        server.onQuorumStateChange(ClusterStateNotification.passive());
    }

    private static void restartOverTheFsm(AppHttpContext context, AtomicReference<AppHttpContext> restartedIn) {
        context.dispatch(new AppHttpEvents.StartRequested());
        context.dispatch(new AppHttpEvents.H1Ready(new StandInListener()));
        restartedIn.set(context);
    }

    /// The listener a restart would have bound: the machine only needs its port and a stop.
    private static final class StandInListener implements HttpServer {
        @Override
        public int port() {
            return RESTARTED_PORT;
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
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
