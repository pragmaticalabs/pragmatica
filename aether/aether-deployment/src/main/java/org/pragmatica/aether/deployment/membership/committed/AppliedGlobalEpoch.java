// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

/// The one read the drain path makes of the GLOBAL ring (C-L5B-3.am2, membership.md A-6 GLOBAL clause): the ring epoch of
/// the GLOBAL view this process APPLIED, as `GlobalRingAuthority` publishes it. The drain path only reads it: it never
/// writes or derives a GLOBAL epoch, so the authority stays the epoch's one writer. Both halves of the core drain read it:
/// the leader stamps it on the `DrainCommand` it issues, and the node holds the push until its own read reaches the
/// command's epoch (M-1, [NodeDrainGate#hasAppliedRingView]).
///
/// No production binding (lane L6b, marked guess of mgr-mem3 12-19): `GlobalRingAuthority` does not exist yet, so DHT
/// Wave 2a binds this port and flips the check in `MembershipStepUnarmedTripwireTest` that nothing in production
/// implements or reads it.
@FunctionalInterface
public interface AppliedGlobalEpoch {
    /// The epoch of the GLOBAL ring view this process applied; `0` before it applied any.
    long appliedGlobalEpoch();
}
