// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

/// How a node record left the live phases (the model's `DrainOutcomes`). Only `SAFE_HALT` authorizes releasing the
/// local volume. Local to this package until lane L1 lands the wire type.
public enum DrainOutcome {
    NONE,
    NONE_NEVER_JOINED,
    NONE_UNPLANNED_FAILURE,
    SAFE_HALT,
    AT_RISK
}
