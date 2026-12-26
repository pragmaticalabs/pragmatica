// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.lang;

import org.pragmatica.lang.io.TimeSpan;

/// Test access to the number of armed [Promise#timeout] tasks, which core keeps package-private. The count covers the
/// whole JVM: compare it with an earlier one, never with zero.
public final class PendingTimeouts {
    private static final long POLL_MILLIS = 10;

    private PendingTimeouts() {}

    public static int count() {
        return AsyncExecutor.INSTANCE.pendingTimeoutCount();
    }

    /// Whether the count is at most `limit` before `bound` has passed. Waits by sleeping, as a [Promise] timer would be
    /// counted itself.
    public static boolean fallsTo(int limit, TimeSpan bound) {
        var end = System.nanoTime() + bound.nanos();

        while (count() > limit && System.nanoTime() < end) {
            sleep();
        }

        return count() <= limit;
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
