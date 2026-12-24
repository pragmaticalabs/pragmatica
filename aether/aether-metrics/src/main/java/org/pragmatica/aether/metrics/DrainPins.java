// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.Map;

import org.pragmatica.consensus.NodeId;


/// The drain pins the leader publishes (#3980 D1 round 3, I2 and I3): the nodes it commands to drain, each with the boot token of the process the
/// pin is bound to (`0` when unknown), and the leadership `term` the projection was made in. One immutable value, replaced whole by the registry, so
/// every reader takes one value and cannot observe a mix of two heads.
///
/// `term` is the drain ledger writer's tenure stamp ([#NO_TERM] when the projection ran outside a tenure). A value is shipped only while its term is
/// the node's CURRENT leadership term ([#shippedAt]): a pin projected in an earlier tenure, or outside any, is never commanded.
public record DrainPins(long term, Map<NodeId, Long> tokens) {
    /// No tenure: never the current term, so pins of it are never shipped.
    public static final long NO_TERM = 0L;

    public DrainPins {
        tokens = Map.copyOf(tokens);
    }

    public static DrainPins drainPins(long term, Map<NodeId, Long> tokens) {
        return new DrainPins(term, tokens);
    }

    /// Nothing pinned, in no term.
    public static DrainPins none() {
        return new DrainPins(NO_TERM, Map.of());
    }

    /// The (node -> boot token) map a ping carries when the node's current leadership term is `currentTerm`: this value's pins when it was
    /// projected in that very term, and none otherwise (a leader change leaves the previous tenure's pins unshipped until the activation projects).
    public Map<NodeId, Long> shippedAt(long currentTerm) {
        return currentTerm != NO_TERM && term == currentTerm
               ? tokens
               : Map.of();
    }
}
