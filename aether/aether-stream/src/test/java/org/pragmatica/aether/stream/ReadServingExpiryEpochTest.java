// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;

import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// r2c (s0 cursor-zero-epoch, round 4): the colocated, tier-less consumer read
/// (`StreamPartitionManager#readServing(..., consumerEpoch)`, the 5-argument form) attaches the owner epoch it ADMITTED the read
/// under to an expiry, the way `readServingTiered` does, so a consumer moved by that expiry adopts the lineage of its new
/// position in the same step. The ring holds 20..29 (tail 20). The consumer sends E1 and the committed owner is E2, so the
/// admitted epoch (E2) differs from the one the consumer sent and from [Epoch#ZERO]: a label taken from the wrong place is seen.
class ReadServingExpiryEpochTest {
    private static final String STREAM = "orders";
    private static final NodeId SELF = new NodeId("self");
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final Epoch E2 = Epoch.epoch(1L, 1L, 2L);

    private StreamPartitionManager manager;

    @BeforeEach
    void setUp() {
        manager = streamPartitionManager();
        manager.createStream(HotWindowFixture.declaredHot(StreamConfig.streamConfig(STREAM,
                                                                                    1,
                                                                                    RetentionPolicy.retentionPolicy(10, 1_048_576L, 600_000L),
                                                                                    "earliest",
                                                                                    256 * 1024L),
                                                          10,
                                                          1_048_576L))
               .onFailure(cause -> fail(cause.message()));
        manager.ownerLease(OwnerLease.TEST_VALID);
        manager.ownershipRecords((_, _) -> Option.none());
        for (var offset = 0; offset < 30; offset++) {
            manager.publishLocal(STREAM, 0, ("r" + offset).getBytes(UTF_8), offset)
                   .onFailure(cause -> fail("publish: " + cause.message()));
        }
        assertThat(manager.partitionBuffer(STREAM, 0).map(OffHeapRingBuffer::tailOffset).or(-1L)).as("control: ring tail").isEqualTo(20L);
        // publishLocal leaves every event unacknowledged (visible = -1); a read answers from the VISIBLE head, so expose the ring.
        manager.partitionBuffer(STREAM, 0).onPresent(ring -> ring.advanceVisible(29L));
        assertThat(manager.partitionBuffer(STREAM, 0).map(OffHeapRingBuffer::visibleOffset).or(-1L)).as("control: the whole ring is visible").isEqualTo(29L);
        assertThat(manager.partitionBuffer(STREAM, 0).map(ring -> ring.read(3L, 5).isFailure()).or(false)).as("control: the ring itself refuses a read below its tail").isTrue();
    }

    @AfterEach
    void tearDown() {
        manager.close();
    }

    @Test
    void anExpiryOfTheFiveArgumentRead_carriesTheEpochTheReadWasAdmittedUnder() {
        manager.ownershipRecords((_, _) -> Option.some(owned(E2,
                                                              List.of(EpochStart.epochStart(E1, 0L, Option.none()),
                                                                      EpochStart.epochStart(E2, 25L, Option.none())))));

        var read = manager.readServing(STREAM, 0, 3L, 5, E1);

        assertThat(read.isFailure()).as("a read below the ring tail with no tier is refused, got %s", read).isTrue();
        read.onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(StreamError.CursorExpired.class,
                                                                         expired -> {
                                                                             assertThat(expired.tailOffset()).as("moved to the ring tail").isEqualTo(20L);
                                                                             assertThat(expired.ownerEpoch()).as("the epoch admission produced, not the consumer's own")
                                                                                                             .isEqualTo(E2);
                                                                         }));
    }

    private static StreamPartitionOwnershipValue owned(Epoch epoch, List<EpochStart> starts) {
        return StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, epoch, 2L, HlcTimestamp.ZERO, List.of(SELF), 3L, List.of(), starts);
    }
}
