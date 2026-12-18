// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// The process fence of one node record (membership F-3): a token bound when the record enters `ADMITTED` and carried by
/// the node's `NodeReady`, so a directive or a report written for one process life is never taken for another's. A
/// NodeId is fresh on every boot and never reused (#1715, #3923), so a token pairs one-to-one with a NodeId.
///
/// A plain `long` wrapper: minting and uniqueness are the admitter's, not this type's, so it carries no invariant.
@Codec
public record BootToken(long value) {
    public static BootToken bootToken(long value) {
        return new BootToken(value);
    }

    /// The text of this token as the holder token of a [org.pragmatica.cluster.state.kvstore.HolderFenced] row: one
    /// acquisition, never a counter that restarts.
    public String asHolderToken() {
        return Long.toString(value);
    }
}
