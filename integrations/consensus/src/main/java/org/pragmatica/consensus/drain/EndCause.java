// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.serialization.Codec;


/// Why an open drain entry left the ledger queue.
///
/// - `COMPLETED` — the target's own SETTLED report (E1); the only cause `plannedGone` reads.
/// - `CANCELLED` — the issuer withdrew the entry.
/// - `SUPERSEDED` — a newer entry of the same target replaced an unstarted one.
/// - `TERMINATED` — the provider reports the instance gone.
/// - `ATTESTED` — an operator attested that the process is gone (E5).
///
/// Top-level by design — see `HealthHintWire` for the tag-collision rationale.
@Codec
public enum EndCause {
    COMPLETED,
    CANCELLED,
    SUPERSEDED,
    TERMINATED,
    ATTESTED,
    /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing.
    /// Must stay LAST — a new constant appended after it, or inserted before it, is read as UNKNOWN
    /// by an older node either way.
    UNKNOWN
}
