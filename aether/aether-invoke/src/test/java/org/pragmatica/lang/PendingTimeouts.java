// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.lang;

/// Test access to the number of armed [Promise#timeout] tasks, which core keeps package-private. The count covers the
/// whole JVM: compare it with an earlier one, never with zero.
public final class PendingTimeouts {
    private PendingTimeouts() {}

    public static int count() {
        return AsyncExecutor.INSTANCE.pendingTimeoutCount();
    }
}
