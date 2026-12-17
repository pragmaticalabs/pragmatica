// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

/// A storage ring (the model's `Rings`; a node's ring is the model's constant `RingAssign[n]`, fixed at admission).
/// Local to this package until lane L1 lands the wire type.
public record RingId(int id) {
    public static RingId ringId(int id) {
        return new RingId(id);
    }
}
