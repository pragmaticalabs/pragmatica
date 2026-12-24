// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.function.ToLongFunction;

import org.pragmatica.consensus.NodeId;


/// The identity fact of a drain target the registry reads (#2315): `incarnation` is the membership view's incarnation high-water mark for the
/// node. `0` means unknown and is never taken as evidence of a difference. The boot token of the process a pin is bound to is NOT read here: the
/// ONE source of a pin's token is the ledger entry's `processToken`, carried by [DrainCommandRegistry.Head] (#3980 D1 round 3b, I1').
public record DrainSubject(ToLongFunction<NodeId> incarnation) {
    public static DrainSubject drainSubject(ToLongFunction<NodeId> incarnation) {
        return new DrainSubject(incarnation);
    }

    /// A subject that knows nothing: every incarnation is `0`.
    public static DrainSubject unknown() {
        return new DrainSubject(_ -> 0L);
    }
}
