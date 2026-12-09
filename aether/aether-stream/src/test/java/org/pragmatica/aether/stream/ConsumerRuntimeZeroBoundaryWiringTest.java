// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// r2c (s0 cursor-zero-epoch, round 4): the wiring of the consumer read boundary. [ConsumerReadEpochBoundaryTest] pins the
/// function [StreamConsumerRuntime#refusingZeroReadEpoch]; this pins that the runtime built the production way
/// (`StreamConsumerRuntime.streamConsumerRuntime(.., reader)`, the factory the node uses) keeps the reader it was handed
/// BEHIND that function. A consumer cannot send ZERO through its own code (`ConsumerState#readEpoch` maps it to UNKNOWN_LINEAGE),
/// so the only way to ask the runtime's reader for a ZERO read is the field itself, read reflectively: deleting the wrapping
/// at the constructor leaves the field holding the raw reader, which this test then sees.
class ConsumerRuntimeZeroBoundaryWiringTest {
    private final List<Epoch> reached = new CopyOnWriteArrayList<>();
    private StreamPartitionManager manager;
    private StreamConsumerRuntime runtime;

    @BeforeEach
    void setUp() {
        manager = streamPartitionManager();
        runtime = StreamConsumerRuntime.streamConsumerRuntime(manager,
                                                              DeadLetterHandler.deadLetterHandler(),
                                                              emptyStore(),
                                                              recordingReader());
    }

    @AfterEach
    void tearDown() {
        runtime.close();
        manager.close();
    }

    @Test
    void aRuntimeBuiltTheProductionWay_refusesAZeroConsumerRead_beforeItReachesTheReader() throws Exception {
        var wired = readerOf(runtime);

        var read = wired.readFrom("orders", 0, 5L, 10, Epoch.ZERO).await();

        assertThat(read.isFailure()).as("the runtime's own reader refuses a ZERO consumer epoch").isTrue();
        read.onFailure(cause -> assertThat(cause).isInstanceOf(StreamConsumerRuntime.ZeroConsumerReadEpoch.class));
        assertThat(reached).as("the reader handed to the factory was not asked").isEmpty();
    }

    @Test
    void aRuntimeBuiltTheProductionWay_stillPassesAKnownEpochThrough() throws Exception {
        var wired = readerOf(runtime);

        var read = wired.readFrom("orders", 0, 5L, 10, EpochValidation.UNKNOWN_LINEAGE).await();

        assertThat(read.isSuccess()).isTrue();
        assertThat(reached).containsExactly(EpochValidation.UNKNOWN_LINEAGE);
    }

    private static StreamConsumerRuntime.PartitionReader readerOf(StreamConsumerRuntime runtime) throws Exception {
        Field field = ConsumerRuntimeState.class.getDeclaredField("reader");

        field.setAccessible(true);

        return (StreamConsumerRuntime.PartitionReader) field.get(runtime);
    }

    private static ConsumerCursorStore emptyStore() {
        return new ConsumerCursorStore() {
            @Override
            public Promise<CommitOutcome> commit(String group, String stream, int partition, long offset) {
                return Promise.success(CommitOutcome.persisted());
            }

            @Override
            public Promise<Option<Long>> fetch(String group, String stream, int partition) {
                return Promise.success(Option.none());
            }
        };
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

                return Promise.success(new StreamPartitionManager.EpochRead(List.of(), Epoch.epoch(1L, 1L, 1L)));
            }
        };
    }
}
