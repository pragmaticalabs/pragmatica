// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateBundle;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3952: the order the flaky `AppHttpServerRotationRaceTest#rotate_overtakenByStop_closesTheRotatedListener` hits under
/// load, forced here without timing. That test reads `rotation.isResolved()` BEFORE it calls `stop()` and treats the value
/// as "the stop lands mid-rotation". Between the read and `stop()`'s dispatch of `StopRequested` the rotation may resolve
/// (a descheduled test thread is enough), and then the stop lands AFTER the rotation was applied. `rotation.await` stands in
/// for that stall: the rotation is resolved before `stop()` is called, while the witness read before it still says
/// "unresolved".
///
/// Two tests, two claims:
/// - the contract the flaky test asserts (a failed rotation) is red in this order, with the flake's own message;
/// - the control shows the product is correct in this order (applied, then the stop closes the listener), so the red is the
///   test's contract and not a product race.
class AppHttpServerRotationStopOrderTest {
    private static final long CLOSE_BUDGET_MS = 10_000;

    @Test
    @Timeout(120)
    void stopLandingAfterTheRotationResolved_flakyTestContractIsRedInThisOrder() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-order-node");

        TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()), "app TLS listener");
        var rotation = server.rotateCertificate(rotated);
        var unresolved = !rotation.isResolved();
        var outcome = rotation.await(timeSpan(60).seconds());

        server.stop().await(timeSpan(30).seconds());
        assertThat(unresolved).as("the witness read before the stall says the stop lands mid-rotation").isTrue();

        // The flaky test's own assertion (AppHttpServerRotationRaceTest.java:81), unchanged.
        assertThat(outcome.isFailure()).as("a rotation whose new listeners were closed is not reported as applied").isTrue();
    }

    @Test
    @Timeout(120)
    void stopLandingAfterTheRotationResolved_rotationIsAppliedAndTheStopClosesItsListener() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-order-node");

        TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()), "app TLS listener");
        var outcome = server.rotateCertificate(rotated).await(timeSpan(60).seconds());

        assertThat(outcome.isSuccess()).as("a rotation that finished before the stop is applied").isTrue();
        assertThat(TlsProbe.httpsStatus(port)).as("the rotated listener serves until the stop").isPositive();

        server.stop().await(timeSpan(30).seconds());

        assertThat(TlsProbe.eventually(() -> !servesCertificate(port, rotated), CLOSE_BUDGET_MS))
            .as("after stop(), the listener the rotation bound is closed").isTrue();
    }

    /// Same predicate as `AppHttpServerRotationRaceTest`: true only while the SUBJECT's rotated listener answers.
    private static boolean servesCertificate(int port, CertificateBundle bundle) {
        try {
            var expected = (X509Certificate) CertificateFactory.getInstance("X.509")
                                                               .generateCertificate(new ByteArrayInputStream(bundle.certificatePem()));

            return TlsProbe.sameCertificate(expected, TlsProbe.presentedCertificate(port));
        } catch (Exception notTheSubject) {
            return false;
        }
    }

    private static AppHttpServer appHttpServer(int port) {
        return AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(port),
                                           ForwardingTimeouts.forwardingTimeouts(),
                                           NodeId.nodeId("rotation-order-node").unwrap(),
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
