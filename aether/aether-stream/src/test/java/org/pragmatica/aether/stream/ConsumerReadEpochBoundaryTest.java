// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// r2a (s0 cursor-zero-epoch, round 2): the consumer read boundary refuses to send [Epoch#ZERO]. ZERO is the "no lineage claim"
/// value of a non-consumer reader ([EpochValidation#admit] admits it unchecked), so a consumer site that builds its epoch
/// elsewhere than `ConsumerState#readEpoch` would silently skip the lineage check; the boundary turns that into a failed read.
class ConsumerReadEpochBoundaryTest {
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);

    private final List<Epoch> reached = new CopyOnWriteArrayList<>();

    private final StreamConsumerRuntime.PartitionReader boundary = StreamConsumerRuntime.refusingZeroReadEpoch(recordingReader());

    @Test
    void aConsumerSiteThatSendsZeroDirectly_failsAtTheBoundary_andNeverReachesTheReader() {
        var read = boundary.readFrom("orders", 0, 5L, 10, Epoch.ZERO).await();

        assertThat(read.isFailure()).as("a ZERO read epoch of a consumer is refused").isTrue();
        read.onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(StreamConsumerRuntime.ZeroConsumerReadEpoch.class,
                                                                         refusal -> assertThat(refusal.message()).contains("orders[0]")));
        assertThat(reached).as("the reader behind the boundary was not asked").isEmpty();
    }

    @Test
    void theUnknownLineageSentinel_and_aKnownEpoch_passThroughToTheReader() {
        var unknown = boundary.readFrom("orders", 0, 5L, 10, EpochValidation.UNKNOWN_LINEAGE).await();
        var known = boundary.readFrom("orders", 0, 5L, 10, E1).await();

        assertThat(unknown.isSuccess()).isTrue();
        assertThat(known.isSuccess()).isTrue();
        assertThat(reached).as("both reads reached the reader, in order")
                  .containsExactly(EpochValidation.UNKNOWN_LINEAGE, E1);
    }

    @Test
    void theNoClaimPlainRead_isNotAConsumersLineageRead_andPassesThrough() {
        var plain = boundary.read("orders", 0, 5L, 10).await();

        assertThat(plain.isSuccess()).isTrue();
    }

    private StreamConsumerRuntime.PartitionReader recordingReader() {
        return new StreamConsumerRuntime.PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String stream, int partition, long from, int max) {
                return Promise.success(List.of());
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String stream,
                                                                      int partition,
                                                                      long from,
                                                                      int max,
                                                                      Epoch consumerEpoch) {
                reached.add(consumerEpoch);

                return Promise.success(new StreamPartitionManager.EpochRead(List.of(), E1));
            }
        };
    }
}
