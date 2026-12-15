// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import org.pragmatica.consensus.NodeId;


/// Names one drain of one node (#2315): the target and the registry's sequence number for the drain that set the entry.
///
/// A pin carries the id of the drain that set it: a new pin of the same node (the ledger head moved to another life) is a new drain with a
/// new id, so a completion that names an older id ends nothing.
public record DrainId(NodeId node, long sequence) {
    public static DrainId drainId(NodeId node, long sequence) {
        return new DrainId(node, sequence);
    }
}
