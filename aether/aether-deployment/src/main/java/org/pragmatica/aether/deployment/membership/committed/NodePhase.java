// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

/// The committed phase of a node record (membership.md §7.2.1; the model's `Phases` without `"NONE"`). A NodeId with no
/// record is the model's `"NONE"` (`EmptyRecord`); under amendment A-2 a record is never deleted (FREED is a tombstone),
/// so a NodeId that once had a record never reads as `"NONE"` again. Local to this package until lane L1 lands the wire
/// type.
public enum NodePhase {
    RESERVED,
    PROVISIONING,
    ADMITTED,
    ACTIVE,
    DRAINING,
    DEPARTED,
    TERMINATED,
    FREED;
    /// The model's `CommittedVoters` and `ReadViewOf` membership test: ACTIVE and DRAINING records vote and serve reads.
    public boolean isVoter() {
        return this == ACTIVE || this == DRAINING;
    }
}
