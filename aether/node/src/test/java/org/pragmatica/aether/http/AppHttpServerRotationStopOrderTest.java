// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateBundle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3952, the opposite order to `AppHttpServerRotationRaceTest#rotate_overtakenByStop_isReportedDiscardedAndClosesTheRotatedListener`:
/// the stop lands AFTER the rotation resolved. The product's contract in this order is "applied": the rotation succeeded and
/// its listener served until the stop closed it. The race test used to read `rotation.isResolved()` before `stop()` and infer
/// "the stop lands mid-rotation" from it; a stall between the read and `stop()` let this order happen and the race test then
/// asserted the discarded contract here (the flake). The race test now forces its order with a gate, so this order can no
/// longer reach it; this test pins what the product does when it does happen.
class AppHttpServerRotationStopOrderTest {
    private static final long CLOSE_BUDGET_MS = 10_000;

    @Test
    @Timeout(120)
    void stopLandingAfterTheRotationResolved_rotationIsAppliedAndTheStopClosesItsListener() throws Exception {
        int port = TlsProbe.freeTcpPort();
        var server = appHttpServer(port);
        var rotated = TlsProbe.validBundle("rotation-order-node");

        TlsProbe.requireStarted(server.start().await(timeSpan(30).seconds()),
                                "app TLS listener");
        var outcome = server.rotateCertificate(rotated).await(timeSpan(60).seconds());

        assertThat(outcome.isSuccess()).as("a rotation that finished before the stop is applied").isTrue();
        assertThat(TlsProbe.httpsStatus(port)).as("the rotated listener serves until the stop").isPositive();
        server.stop().await(timeSpan(30).seconds());
        assertThat(TlsProbe.eventually(() -> !servesCertificate(port, rotated),
                                       CLOSE_BUDGET_MS)).as("after stop(), the listener the rotation bound is closed")
                  .isTrue();
    }

    /// Same predicate as `AppHttpServerRotationRaceTest`: true only while the SUBJECT's rotated listener answers.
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
