// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/// The operator events a test received. The sink delivers on its own thread, in order, which the controlled clock does not wait for, so every
/// read puts a marker in behind the events handed over so far and awaits it in real time.
final class RecordedWarnings {
    private static final String DRAIN = "test-drain";
    private static final long DRAIN_LIMIT_SECONDS = 5;

    private final List<OperatorWarning> events = new CopyOnWriteArrayList<>();
    private final Semaphore drained = new Semaphore(0);
    private final OperatorWarningSink sink = OperatorWarningSink.handingOffTo(this::deliver);

    OperatorWarningSink sink() {
        return sink;
    }

    List<OperatorWarning> delivered() {
        sink.accept(OperatorWarning.operatorWarning(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED, DRAIN, DRAIN));

        try {
            assertThat(drained.tryAcquire(DRAIN_LIMIT_SECONDS, TimeUnit.SECONDS)).as("the event hand-off drained").isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError("interrupted while the event hand-off drained", e);
        }

        return events;
    }

    private void deliver(OperatorWarning warning) {
        if (warning.subject().equals(DRAIN)) {
            drained.release();
        } else {
            events.add(warning);
        }
    }
}
