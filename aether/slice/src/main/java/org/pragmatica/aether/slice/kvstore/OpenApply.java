// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.lang.Option;


/// #4395: the one rule for "the apply of this blueprint is open", for every reader of the apply record.
public sealed interface OpenApply {
    /// Whether `apply` is open, given the blueprint and the outcome record committed under the same id: no terminal outcome of its attempt is
    /// committed.
    static boolean isOpen(Option<AppBlueprintValue> blueprint,
                          DeploymentApplyValue apply,
                          Option<DeploymentOutcomeValue> outcome) {
        return outcome.filter(value -> value.describesAttempt(apply.attemptId()))
                      .map(value -> value.status() == DeploymentOutcomeStatus.IN_PROGRESS)
                      .or(true);
    }

    record unused() implements OpenApply {}
}
