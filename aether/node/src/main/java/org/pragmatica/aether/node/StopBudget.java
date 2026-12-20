// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;

import org.pragmatica.lang.io.TimeSpan;

/// The arithmetic of [AetherNode#STOP_BUDGET] (#4232): the declared worst case of a node's `stop()`.
///
/// Waits that run beside each other cost the longest of them; waits that run one after another (the stages of
/// `NodeStopSequence`) cost their sum. The budget is built from these two, so its shape is the stop's shape.
sealed interface StopBudget {
    /// The worst case of waits that start together: the longest of them.
    static TimeSpan besideEachOther(List<TimeSpan> bounds) {
        return TimeSpan.timeSpan(bounds.stream()
                                       .mapToLong(TimeSpan::millis)
                                       .max()
                                       .orElse(0L))
                       .millis();
    }

    /// The worst case of waits that each start when the one before it has settled: their sum.
    static TimeSpan oneAfterAnother(List<TimeSpan> bounds) {
        return TimeSpan.timeSpan(bounds.stream()
                                       .mapToLong(TimeSpan::millis)
                                       .sum())
                       .millis();
    }

    record unused() implements StopBudget {}
}
