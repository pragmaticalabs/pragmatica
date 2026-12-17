// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// Why a node is draining (membership §7.2, M-1). Every cause enters its ring's drain order.
@Codec
public enum DrainCause {
    /// An operator, an upgrade or a scale-down commanded it.
    COMMANDED,
    /// A make-before-break replacement (#1543), admitted only while the replacement is `ACTIVE`.
    REPLACE,
    /// A community placement move pushes the node's data away.
    MOVEMENT,
    /// Wire sentinel required of every `@Codec` enum; not a cause a record holds.
    UNKNOWN
}
