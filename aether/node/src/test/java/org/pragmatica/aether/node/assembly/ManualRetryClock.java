// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import org.pragmatica.lang.io.TimeSpan;

/// The retry clock of [DrainLedgerWriter.Rederiving] under a test's control: a retry is queued, never timed, and runs when the test calls
/// [#runDue]. Every tick of the real clock is a full `REDERIVE_DELAY` away from the call that queued it, so the tick a test needs is the one it
/// runs, and the absence of a tick is the absence of a call: no outcome of a test using it depends on a wall-clock margin.
final class ManualRetryClock implements BiConsumer<Runnable, TimeSpan> {
    private final List<Runnable> queued = new ArrayList<>();

    @Override
    public synchronized void accept(Runnable task, TimeSpan delay) {
        queued.add(task);
    }

    /// Runs, on the calling thread, every retry queued before this call (a retry queued by one of them waits for the next call). Answers how many ran.
    int runDue() {
        var due = takeQueued();

        due.forEach(Runnable::run);

        return due.size();
    }

    /// How many retries are queued: a retry chain that is alive has exactly one.
    synchronized int queued() {
        return queued.size();
    }

    private synchronized List<Runnable> takeQueued() {
        var due = List.copyOf(queued);

        queued.clear();

        return due;
    }
}
