// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import org.pragmatica.aether.metrics.DrainCommandRegistry.Head;
import org.pragmatica.aether.metrics.DrainCommandRegistry.Requester;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #2315 F3: an entry is identified by the life of the target and by who asked; a projection keeps the pin of the same life and replaces the pin of another.
class DrainCommandRegistryRequesterTest {
    private static final NodeId NODE = NodeId.nodeId("drained").unwrap();

    private final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();

    /// m01 (#3413 G44): a projection of the entry's life replaces a pin of ANOTHER life by a pin of the entry's life; only a pin of the same life stays.
    @Test
    void projectExactly_ofALaterLife_replacesThePinOfAnEarlierLife_andTheSameLifeKeepsIt() {
        registry.bindSubject(DrainSubject.drainSubject(_ -> 9L));
        registry.projectExactly(Option.some(Head.head(NODE, Requester.OPERATOR, 2L, 5L)), 1L);
        var first = registry.pinOf(NODE).unwrap();

        registry.projectExactly(Option.some(Head.head(NODE, Requester.OPERATOR, 2L, 5L)), 1L);
        assertThat(registry.pinOf(NODE).unwrap()).as("the same life keeps its pin and its id").isEqualTo(first);
        registry.projectExactly(Option.some(Head.head(NODE, Requester.OPERATOR, 3L, 5L)), 1L);
        assertThat(registry.pinOf(NODE).unwrap().incarnation()).as("the entry's life, not the held pin's and not the node's current one")
                  .isEqualTo(3L);
        assertThat(registry.pinOf(NODE).unwrap().id()).as("a pin of another life is a new drain").isNotEqualTo(first.id());
    }
}
