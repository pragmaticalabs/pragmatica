// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;


/// The result of one membership step: the next state and the effects to commit with it.
public record Transition(MembershipState state, List<Effect> effects) {
    public Transition {
        effects = List.copyOf(effects);
    }

    public static Transition transition(MembershipState state, List<Effect> effects) {
        return new Transition(state, effects);
    }

    /// The step took no action: a disabled action, or the model's `IF ~valid` branch that consumes the message and
    /// leaves every leader-side variable unchanged.
    public static Transition unchanged(MembershipState state) {
        return transition(state, List.of());
    }
}
