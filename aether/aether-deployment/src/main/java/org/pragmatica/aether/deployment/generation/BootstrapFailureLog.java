// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.generation;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.TimeSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;


/// What an operator sees of the core-partition write of [BootstrapModule] (#4585). The write is retried without limit, so a lasting
/// failure must stay visible without a line per attempt at INFO or above: the first failure of a run is a WARN, later ones are at
/// most one WARN per [#WARN_INTERVAL], an attempt made during the run is logged at DEBUG ([#attemptLevel]), and the success that ends
/// the run is one INFO. A new leadership starts a new run.
final class BootstrapFailureLog {
    static final TimeSpan WARN_INTERVAL = TimeSpan.timeSpan(1L).minutes();
    private static final Logger log = LoggerFactory.getLogger(BootstrapFailureLog.class);

    private final TimeSource clock;
    private int failures;
    private long lastWarnNanos;

    private BootstrapFailureLog(TimeSource clock) {
        this.clock = clock;
    }

    static BootstrapFailureLog bootstrapFailureLog(TimeSource clock) {
        return new BootstrapFailureLog(clock);
    }

    @Contract
    synchronized void failed(Cause cause) {
        var now = clock.nanoTime();

        failures++;
        if (failures > 1 && now - lastWarnNanos < WARN_INTERVAL.nanos()) {
            return;
        }

        lastWarnNanos = now;
        log.warn("Core partition ownership write failed, {} failed attempts so far, retrying while this node leads: {}",
                 failures,
                 cause.message());
    }

    /// The level of the line that announces a write attempt: INFO, and DEBUG while a run of failures lasts.
    synchronized Level attemptLevel() {
        return failures > 0
               ? Level.DEBUG
               : Level.INFO;
    }

    @Contract
    synchronized void succeeded() {
        if (failures > 0) {
            log.info("Core partition ownership written after {} failed attempts", failures);
        }

        reset();
    }

    @Contract
    synchronized void reset() {
        failures = 0;
    }
}
