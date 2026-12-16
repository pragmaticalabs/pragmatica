// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// The lifecycle phase of one node record (membership §7.2, authoritative transition table in §7.2.1). The ordinal IS the
/// encoding, so a phase is only ever appended before `UNKNOWN`.
@Codec
public enum NodePhase {
    /// A NodeId is allocated; the provider intent is not dispatched yet.
    RESERVED,
    /// The provider create intent is committed before its RPC.
    PROVISIONING,
    /// The directive is issued and the boot token bound; awaiting `NodeReady`.
    ADMITTED,
    /// A committed member, eligible for its ring's DHT, streams and placement.
    ACTIVE,
    /// Ordered by its ring's `drainSeq`; the lowest in the ring is the only active head.
    DRAINING,
    /// Removed from the active ring, its lease removed with it; awaiting termination.
    DEPARTED,
    /// Provider termination confirmed, or the operator attested it.
    TERMINATED,
    /// The terminal tombstone, compacted after 24 hours.
    FREED,
    /// Wire sentinel required of every `@Codec` enum; not a phase a record holds.
    UNKNOWN;

    /// Whether a node in this phase holds a live process life: the phases in which its boot token fences writes.
    public boolean holdsLife() {
        return this == ADMITTED || this == ACTIVE || this == DRAINING;
    }
}
