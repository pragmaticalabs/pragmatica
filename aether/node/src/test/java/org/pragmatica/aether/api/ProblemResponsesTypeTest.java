// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.api.routes.ProblemResponses;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.http.forward.ForwardError;
import org.pragmatica.aether.http.handler.security.RoleEnforcer;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.management.route.ManagementRouteError;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #2791 part 2 (RULING C-2791-1), management plane: every `ProblemResponses.writeProblem` that has a Cause behind it
/// answers the problem `type` derived from that cause by `ProblemType.of` (a typed cause out of a sealed chain answers a
/// URN; an untyped cause and an unexpected exception stay `about:blank`, ruling condition 3). The two Cause-taking
/// overloads (status and detail resolved from the cause; status and detail owned by the caller) share that derivation, the
/// status-only overload and the cluster-forward renderer carry no cause and stay `about:blank`. No overload takes a
/// type string.
class ProblemResponsesTypeTest {
    private static final String BLANK = "\"type\":\"about:blank\"";

    private static final class Capture implements ResponseWriter {
        private final AtomicReference<String> body = new AtomicReference<>();

        @Override
        public void write(HttpStatus responseStatus, byte[] bytes, ContentType contentType) {
            body.set(new String(bytes, StandardCharsets.UTF_8));
        }

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }
    }

    private static String body(Cause failure) {
        var capture = new Capture();

        ProblemResponses.writeProblem(capture, failure, "/x", "req_1");

        return capture.body.get();
    }

    /// The caller-owned status and detail overload: the management forward failure, the `/health` serialization failure
    /// and the security denial answer through it.
    private static String body(Cause failure, HttpStatus status, String detail) {
        var capture = new Capture();

        ProblemResponses.writeProblem(capture, failure, status, detail, "/x", "req_1");

        return capture.body.get();
    }

    /// A typed HttpStatusAware cause out of a sealed hierarchy.
    @Test
    void typedCause_answersTheDerivedUrnType() {
        assertThat(body(SecurityError.MISSING_API_KEY)).contains("\"type\":\"urn:pragmatica:problem:security-error.missing-credentials\"");
    }

    /// A TypedRefusal keeps its `code` member and gains the derived `type` (CodedProblem copies it).
    @Test
    void typedRefusal_answersTheDerivedUrnType_andKeepsItsCode() {
        var body = body(new ClusterConfigError.InvalidClusterName("bad name"));

        assertThat(body).contains("\"type\":\"urn:pragmatica:problem:cluster-config-error.invalid-cluster-name\"");
        assertThat(body).contains("\"code\":");
    }

    /// Green guard, ruling condition (3): an untyped cause stays about:blank.
    @Test
    void untypedCause_staysAboutBlank() {
        assertThat(body(Causes.cause("plain"))).contains(BLANK);
    }

    /// Green guard, ruling condition (3): an unexpected exception (lifted throwable) stays about:blank.
    @Test
    void liftedThrowable_staysAboutBlank() {
        assertThat(body(Causes.fromThrowable(new IllegalStateException("boom")))).contains(BLANK);
    }

    /// Green guard: the cluster-forward renderer carries no cause (route miss 404) and stays about:blank.
    @Test
    void renderProblemBytes_withoutCause_staysAboutBlank() {
        var bytes = ProblemResponses.renderProblemBytes(HttpStatus.NOT_FOUND, "No route found", "/x", "req_1");

        assertThat(new String(bytes, StandardCharsets.UTF_8)).contains(BLANK);
    }

    /// Site ManagementServer.sendForwardError: the forwarder's own status and text, the type from the forward failure.
    @Test
    void forwardFailure_withItsOwnStatusAndText_answersTheDerivedType() {
        var body = body(ForwardError.NotSent.notSent(Causes.cause("no node")),
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Management forward failed: nothing was applied");

        assertThat(body).contains("\"type\":\"urn:pragmatica:problem:forward-error.not-sent\"")
                  .contains("\"status\":503")
                  .contains("\"detail\":\"Management forward failed: nothing was applied\"");
    }

    /// Site ManagementServer.sendForwardError, a management-route failure (target disconnected) through the same overload.
    @Test
    void managementRouteFailure_answersTheDerivedType() {
        var body = body(ManagementRouteError.targetDisconnected("n1"), HttpStatus.SERVICE_UNAVAILABLE, "gone");

        assertThat(body).contains("\"type\":\"urn:pragmatica:problem:management-route-error.target-disconnected\"");
    }

    /// Site ManagementServer.handleManagementSecurityFailure: the denial text names the plane, the type is the cause's own.
    @Test
    void securityDenial_withPlaneText_answersTheDerivedType() {
        var authentication = body(SecurityError.MISSING_API_KEY,
                                  HttpStatus.UNAUTHORIZED,
                                  ManagementServerImpl.denialDetail(SecurityError.MISSING_API_KEY));
        var authorization = body(new RoleEnforcer.AuthorizationError.AccessDenied("Access denied: role VIEWER cannot access ADMIN endpoint"),
                                 HttpStatus.FORBIDDEN,
                                 "denied");

        assertThat(authentication).contains("\"type\":\"urn:pragmatica:problem:security-error.missing-credentials\"")
                  .contains("Management API authentication refused: ");
        assertThat(authorization).contains("\"type\":\"urn:pragmatica:problem:authorization-error.access-denied\"");
    }

    /// Site ManagementServer.writeProbeJson (`/health` serialization failure): a lifted throwable, ruling condition 3.
    @Test
    void probeSerializationFailure_staysAboutBlank() {
        var body = body(Causes.fromThrowable(new IllegalStateException("boom")),
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Internal error");

        assertThat(body).contains(BLANK).contains("\"status\":500");
    }

    /// An untyped cause behind an explicit status and text stays about:blank.
    @Test
    void untypedCause_withItsOwnStatusAndText_staysAboutBlank() {
        assertThat(body(Causes.cause("plain"), HttpStatus.SERVICE_UNAVAILABLE, "x")).contains(BLANK);
    }

    /// The TypedRefusal `code` survives the caller-owned overload too, next to the derived type.
    @Test
    void typedRefusal_withItsOwnStatusAndText_keepsItsCode() {
        var body = body(new ClusterConfigError.InvalidClusterName("bad name"), HttpStatus.UNPROCESSABLE_ENTITY, "bad");

        assertThat(body).contains("\"type\":\"urn:pragmatica:problem:cluster-config-error.invalid-cluster-name\"")
                  .contains("\"code\":");
    }

    /// Sites ManagementServer 405 (method not allowed) and the 503 forwarder-unavailable: no cause, the status-only overload.
    @Test
    void statusOnlyOverload_withoutCause_staysAboutBlank() {
        var capture = new Capture();

        ProblemResponses.writeProblem(capture, HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", "/x", "req_1");
        assertThat(capture.body.get()).contains(BLANK).contains("\"status\":405");
    }
}
