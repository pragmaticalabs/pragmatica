// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.serialization.Codec;


/// Who asked for a drain: the route an entry entered the ledger by.
///
/// Top-level by design — see `HealthHintWire` for the tag-collision rationale.
@Codec
public enum Origin {
    OPERATOR,
    SHUTDOWN,
    REPLACEMENT,
    MANAGER,
    /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing.
    /// Must stay LAST — a new constant appended after it, or inserted before it, is read as UNKNOWN
    /// by an older node either way.
    UNKNOWN
}
