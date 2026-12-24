// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.ConsumerGroupValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CursorValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupAssignment;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupKind;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamHolderValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A-STR-1 Q6 and Q14: the tokens the stream values bear. Lane K's `AssignmentGuarded` key compares the cursor's token with the group's, by
/// `equals`; here only what each value bears is pinned. The group's fence is the strict successor of `generation`, and the holder's removal is
/// witnessed.
class StreamsValueTokensTest {
    private static final NodeId NODE = NodeId.nodeId("core-3").unwrap();
    private static final OwnerEpoch EPOCH = OwnerEpoch.ownerEpoch(1, 1).unwrap();
    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static ConsumerGroupValue group(long generation) {
        return ConsumerGroupValue.consumerGroupValue(generation, Map.of(0, GroupAssignment.groupAssignment(NODE)), GroupKind.DECLARATIVE);
    }

    @Test
    void cursorToken_isTheGroupGeneration_andTheGroupsIsItsGeneration() {
        var cursor = CursorValue.cursorValue(10, EPOCH, 1, 1_000L, 7L);

        assertThat(cursor.guardToken()).as("the cursor bears groupGeneration").isEqualTo(7L);
        assertThat(group(7L).guardToken()).as("the group bears generation").isEqualTo(7L);
        assertThat(cursor.guardToken()).as("the guard compares by equals").isEqualTo(group(7L).guardToken());
        assertThat(cursor.guardToken()).isNotEqualTo(group(8L).guardToken());
    }

    @Test
    void consumerGroup_generationAdvancesByExactlyOne() {
        var committed = group(1);

        assertThat(kv.step(Option.none(), committed)).as("a first write").isTrue();
        assertThat(kv.step(Option.some(committed), group(3))).as("a jump of two").isFalse();
        assertThat(kv.step(Option.some(committed), group(2))).as("the successor").isTrue();
    }

    @Test
    void streamHolder_removalNeedsTheCommittedValueAsWitness() {
        var committed = StreamHolderValue.streamHolderValue(1_000L, 1L, Option.none());
        var stale = StreamHolderValue.streamHolderValue(1_000L, 2L, Option.none());

        kv.put(committed);
        kv.removeWitnessed(stale);

        assertThat(kv.stored()).as("a witness that is not the committed value").isEqualTo(committed);

        kv.removeWitnessed(committed);

        assertThat(kv.stored()).as("the committed value as witness").isNull();
    }
}
