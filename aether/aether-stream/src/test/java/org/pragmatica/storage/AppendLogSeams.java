// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.storage;

import java.util.concurrent.CountDownLatch;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

/// Test-only reach into the package-private probes of [AppendLog] (a split package, test classpath only), so a stream test can
/// hold a cut's odd generation open for as long as it needs.
public final class AppendLogSeams {
    private AppendLogSeams() {}

    /// The next suffix cut of `log` stays inside its odd generation for `millis`: `entered` is counted down when the cut reaches
    /// the window, and the cut does not go on until the time has passed.
    public static void holdCutOpen(AppendLog log, CountDownLatch entered, long millis) {
        log.cutWindowProbe(() -> held(entered, millis));
    }

    private static Result<Unit> held(CountDownLatch entered, long millis) {
        entered.countDown();
        sleepFor(millis);

        return Result.unitResult();
    }

    private static void sleepFor(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
