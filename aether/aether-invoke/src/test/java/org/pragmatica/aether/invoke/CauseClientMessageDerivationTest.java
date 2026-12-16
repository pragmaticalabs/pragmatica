// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.update.DeploymentError;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108: a cause that embeds another cause's text derives its client text from that cause's `clientMessage()`, never
/// its `message()`. The inner cause carries a marker in `message()` and hides it in `clientMessage()`.
class CauseClientMessageDerivationTest {
    private static final String MARKER = "SECRET-MARKER";

    private record Hiding() implements Cause {
        static Hiding hiding() {
            return new Hiding();
        }

        @Override
        public String message() {
            return "inner " + MARKER;
        }

        @Override
        public String clientMessage() {
            return "inner redacted";
        }
    }

    private static final Artifact ARTIFACT = Artifact.artifact("org.test:my-slice:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("handle").unwrap();

    @TestFactory
    Stream<DynamicTest> embeddingTypes_clientMessageNeverCarriesInnerMessage() {
        var inner = Hiding.hiding();

        return stream(Stream.of(named("InvocationError", SliceInvokerError.InvocationError.invocationError(ARTIFACT, METHOD, inner)),
                                named("CompletionUnknown", SliceInvokerError.CompletionUnknown.completionUnknown(ARTIFACT, METHOD, inner)),
                                named("NoInstanceAccepted", SliceInvokerError.NoInstanceAccepted.noInstanceAccepted(ARTIFACT, METHOD, inner)),
                                named("ConsensusFailure", DeploymentError.ConsensusFailure.consensusFailure(inner))),
                      CauseClientMessageDerivationTest::assertHidesMarker);
    }

    private static void assertHidesMarker(Cause cause) {
        assertThat(cause.message()).contains(MARKER);
        assertThat(cause.clientMessage()).doesNotContain(MARKER);
    }
}
