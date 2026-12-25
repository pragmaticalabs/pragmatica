// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import org.pragmatica.aether.slice.generation.HealthHint;


/// What the membership FSM knows about one counted core member's health at one moment ([`MembershipFsm#coreHealth`]).
///
/// - `hint`: the health hint, HEALTHY when there is none. A SUSPECT member's hint expires.
/// - `confirmedDead`: both death signals are in and the member's removal is scheduled. It does not expire: the removal or the member's
///   recovery ends it.
public record CoreHealth(HealthHint hint, boolean confirmedDead) {
    public static CoreHealth coreHealth(HealthHint hint, boolean confirmedDead) {
        return new CoreHealth(hint, confirmedDead);
    }

    /// Whether the member may be about to leave. An unreadable hint counts as a doubt, as everywhere else ([`HealthHint#UNKNOWN`]).
    public boolean inDoubt() {
        return confirmedDead || hint != HealthHint.HEALTHY;
    }
}
