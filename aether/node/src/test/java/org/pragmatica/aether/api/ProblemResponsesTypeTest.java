// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.routes.ProblemResponses;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// #2791 part 2 (RULING C-2791-1), red-first, management plane: the Cause-taking funnel
/// `ProblemResponses.writeProblem(Cause, ...)` answers the problem `type` derived from the cause's declaring sealed
/// chain. The tests naming a derived URN are RED at the base (`type` is always `about:blank`); the `about:blank` tests
/// are the green guards for ruling condition (3) (untyped and unexpected causes) and for the status-only overload and the
/// cluster-forward renderer, which carry no cause.
class ProblemResponsesTypeTest {
    private static final String BLANK = "\"type\":\"about:blank\"";

    private static String body(Cause failure) {
        var body = new AtomicReference<String>();

        ProblemResponses.writeProblem(new ResponseWriter() {
            @Override
            public void write(HttpStatus responseStatus, byte[] bytes, ContentType contentType) {
                body.set(new String(bytes, StandardCharsets.UTF_8));
            }

            @Override
            public ResponseWriter header(String name, String value) {
                return this;
            }
        }, failure, "/x", "req_1");

        return body.get();
    }

    /// RED at base: a typed HttpStatusAware cause out of a sealed hierarchy.
    @Test
    void typedCause_answersTheDerivedUrnType() {
        assertThat(body(SecurityError.MISSING_API_KEY)).contains("\"type\":\"urn:pragmatica:problem:security-error.missing-credentials\"");
    }

    /// RED at base: a TypedRefusal keeps its `code` member and gains the derived `type` (CodedProblem copies it).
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
}
