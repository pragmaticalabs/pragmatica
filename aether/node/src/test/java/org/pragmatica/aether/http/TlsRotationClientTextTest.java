// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.http;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;

/// #2108 / ruling C-4075-3: the text a refused rotation raises as an operator warning is the refusal's client text, never
/// its `message()`, which may carry a caught throwable's stack trace.
class TlsRotationClientTextTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    private record Refusal(String message, String clientMessage) implements Cause {}

    private final CopyOnWriteArrayList<OperatorWarning> warnings = new CopyOnWriteArrayList<>();
    private final CountDownLatch raised = new CountDownLatch(1);
    private final TlsRotation rotation = rotationRaisingInto(warnings, raised);

    private static TlsRotation rotationRaisingInto(CopyOnWriteArrayList<OperatorWarning> warnings, CountDownLatch raised) {
        var rotation = TlsRotation.tlsRotation("sentinel");

        rotation.useSink(OperatorWarningSink.handingOffTo(warning -> {
            warnings.add(warning);
            raised.countDown();
        }));

        return rotation;
    }

    private String raisedText() throws InterruptedException {
        assertThat(raised.await(10, TimeUnit.SECONDS)).as("the warning was raised").isTrue();

        return warnings.getFirst().message();
    }

    @Test
    void refuse_raisesTheRefusalsClientText_neverItsMessage() throws InterruptedException {
        rotation.refuse(new Refusal(SENTINEL, "certificate does not build"));

        assertThat(raisedText()).contains("certificate does not build").doesNotContain(SENTINEL);
    }

    @Test
    void renewalRefused_raisesTheCausesClientText_neverItsMessage() throws InterruptedException {
        rotation.renewalRefused(new Refusal(SENTINEL, "certificate does not build"));

        assertThat(raisedText()).contains("certificate does not build").doesNotContain(SENTINEL);
    }
}
