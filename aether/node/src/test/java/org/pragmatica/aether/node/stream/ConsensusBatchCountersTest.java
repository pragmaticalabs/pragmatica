// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;

import org.pragmatica.aether.node.stream.ConsensusBatchCounters.KeyClass;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;


/// #2590 behaviour 20 (the P0.4 instrument, moved to P1): the cursor command writer's batches, counted by key class.
class ConsensusBatchCountersTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final AssignmentToken TOKEN = AssignmentToken.assignmentToken(SELF, Epoch.epoch(0L, 1L, 1L));
    private static final StreamCursorCheckpointKey KEY = StreamCursorCheckpointKey.streamCursorCheckpointKey("orders", 0, "g");

    /// A cursor checkpoint increments the cursor class only, and the batch passes to the writer unchanged.
    /// Mutation: classify by value type instead of by key (the rewind control below then goes red).
    @Test
    void batchCounters_cursorPut_incrementsCursorClassOnly() {
        var counters = ConsensusBatchCounters.consensusBatchCounters();
        var written = new ArrayList<List<KVCommand<AetherKey>>>();
        var writer = counters.counting(batch -> record(written, batch));
        List<KVCommand<AetherKey>> batch = List.of(new KVCommand.Put<>(KEY,
                                                                       StreamCursorCheckpointValue.streamCursorCheckpointValue(70L,
                                                                                                                               TOKEN)));

        writer.apply(batch)
              .await();

        assertThat(written).containsExactly(batch);
        assertThat(counters.batches()).isEqualTo(1L);
        assertThat(counters.commands(KeyClass.CURSOR_PUT)).isEqualTo(1L);
        assertOnlyOne(counters, KeyClass.CURSOR_PUT);
    }

    /// The positive control: a rewind record is a cursor-key put whose value is the rewind, and it increments the rewind
    /// class only.
    @Test
    void batchCounters_rewindRecord_incrementsRewindClassOnly() {
        var counters = ConsensusBatchCounters.consensusBatchCounters();
        var writer = counters.counting(_ -> Promise.unitPromise());

        writer.apply(List.of(new KVCommand.Put<>(KEY,
                                                 StreamCursorCheckpointValue.rewindRecord(5L,
                                                                                          TOKEN,
                                                                                          RewindEpoch.rewindEpoch(0L, 1L, 1L)))))
              .await();
        writer.apply(List.of(new KVCommand.Noop<>(KEY)))
              .await();

        assertThat(counters.batches()).isEqualTo(2L);
        assertThat(counters.commands(KeyClass.REWIND)).isEqualTo(1L);
        assertThat(counters.commands(KeyClass.CURSOR_NOOP)).isEqualTo(1L);
        assertThat(counters.commands(KeyClass.CURSOR_PUT)).as("a rewind is not a checkpoint").isZero();
    }

    private static void assertOnlyOne(ConsensusBatchCounters counters, KeyClass expected) {
        for (var keyClass : KeyClass.values()) {
            if (keyClass != expected) {
                assertThat(counters.commands(keyClass)).as(keyClass.name()).isZero();
            }
        }
    }

    private static Promise<Unit> record(List<List<KVCommand<AetherKey>>> written, List<KVCommand<AetherKey>> batch) {
        written.add(batch);

        return Promise.unitPromise();
    }

    // --- #3885 Fcount (M1b): the counter as a ClusterNode decorator --------------------------------------------------------
    //
    // `ConsensusBatchCounters.counting(ClusterNode<KVCommand<AetherKey>>)` does not exist before #3885 M1d, so the rows below reach it
    // through reflection. M1d replaces `counting(...)` below with the direct call and deletes the tripwire.

    /// Tripwire for today's behaviour: the decorator form is absent. It goes red when M1d adds it; then enable the `@Disabled` rows
    /// below, call the method directly, and delete this test.
    @Test
    void today_noClusterNodeDecoratorYet() {
        var decorators = Arrays.stream(ConsensusBatchCounters.class.getDeclaredMethods())
                               .filter(method -> method.getName().equals("counting"))
                               .filter(method -> Arrays.asList(method.getParameterTypes()).contains(ClusterNode.class))
                               .toList();

        assertThat(decorators).as("M1d added counting(ClusterNode): enable the Fcount rows, call it directly, delete this tripwire").isEmpty();
    }

    /// Fcount: a 2-partition rewind FencedWrite is ONE rewind command and a checkpoint FencedWrite is ONE cursor put, through the
    /// counted node; both batches pass to the delegate unchanged. Mutation: drop `case FencedWrite` in `cursorClass` (both read OTHER).
    @Test
    @Disabled("enable in #3885 M1d")
    void batchCounters_fencedWrites_countOneRewindAndOneCursorPut() throws Exception {
        var counters = ConsensusBatchCounters.consensusBatchCounters();
        var delegate = new RecordingNode();
        var node = counting(counters, delegate);
        var rewind = List.<KVCommand<AetherKey>>of(KVCommand.FencedWrite.fencedWrite(List.of(rewindPut(0), rewindPut(1))));
        var checkpoint = List.<KVCommand<AetherKey>>of(KVCommand.FencedWrite.fencedWrite(List.of(checkpointPut(0))));

        node.apply(rewind).await();
        node.apply(checkpoint).await();

        assertThat(delegate.applied).containsExactly(rewind, checkpoint);
        assertThat(counters.batches()).isEqualTo(2L);
        assertThat(counters.commands(KeyClass.REWIND)).as("one rewind command, not one per partition").isEqualTo(1L);
        assertThat(counters.commands(KeyClass.CURSOR_PUT)).isEqualTo(1L);
        assertThat(counters.commands(KeyClass.OTHER)).as("a FencedWrite is not OTHER").isZero();
    }

    /// Fcount: the decorator delegates `self`, `topologyManager`, `start` and `stop`. Mutation: a decorator that returns its own
    /// `self` or skips `start` goes red.
    @Test
    @Disabled("enable in #3885 M1d")
    void batchCounters_clusterNodeDecorator_delegatesSelfTopologyStartAndStop() throws Exception {
        var delegate = new RecordingNode();
        var node = counting(ConsensusBatchCounters.consensusBatchCounters(), delegate);

        node.start().await();
        node.stop().await();

        assertThat(node.self()).isEqualTo(SELF);
        assertThat(node.topologyManager()).isSameAs(delegate.topology);
        assertThat(delegate.started).isEqualTo(1);
        assertThat(delegate.stopped).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    private static ClusterNode<KVCommand<AetherKey>> counting(ConsensusBatchCounters counters, ClusterNode<KVCommand<AetherKey>> node) throws Exception {
        return (ClusterNode<KVCommand<AetherKey>>) ConsensusBatchCounters.class.getMethod("counting", ClusterNode.class).invoke(counters, node);
    }

    private static KVCommand.Put<AetherKey, AetherValue> rewindPut(int partition) {
        return new KVCommand.Put<>(StreamCursorCheckpointKey.streamCursorCheckpointKey("orders", partition, "g"),
                                   StreamCursorCheckpointValue.rewindRecord(5L, TOKEN, RewindEpoch.rewindEpoch(0L, 1L, 1L)));
    }

    private static KVCommand.Put<AetherKey, AetherValue> checkpointPut(int partition) {
        return new KVCommand.Put<>(StreamCursorCheckpointKey.streamCursorCheckpointKey("orders", partition, "g"),
                                   StreamCursorCheckpointValue.streamCursorCheckpointValue(70L, TOKEN));
    }

    /// A delegate that records what reaches it.
    private static final class RecordingNode implements ClusterNode<KVCommand<AetherKey>> {
        private final List<List<KVCommand<AetherKey>>> applied = new ArrayList<>();
        private final TopologyManager topology = mock(TopologyManager.class);
        private int started;
        private int stopped;

        @Override
        public NodeId self() {
            return SELF;
        }

        @Override
        public TopologyManager topologyManager() {
            return topology;
        }

        @Override
        public Promise<Unit> start() {
            started++;
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            stopped++;
            return Promise.unitPromise();
        }

        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            applied.add(commands);
            return Promise.success(List.of());
        }
    }
}
