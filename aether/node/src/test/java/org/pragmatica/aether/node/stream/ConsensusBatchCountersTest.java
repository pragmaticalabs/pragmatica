// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.ArrayList;
import java.util.List;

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
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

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

    // --- #3885 Fcount: the counter as a ClusterNode decorator --------------------------------------------------------

    /// Fcount: a 2-partition rewind FencedWrite is ONE rewind command and a checkpoint FencedWrite is ONE cursor put, through the
    /// counted node; both batches pass to the delegate unchanged. Mutation: drop `case FencedWrite` in `cursorClass` (both read OTHER).
    @Test
    void batchCounters_fencedWrites_countOneRewindAndOneCursorPut() {
        var counters = ConsensusBatchCounters.consensusBatchCounters();
        var delegate = new RecordingNode();
        var node = counters.counting(delegate);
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

    /// F1 (mutants cbc-anyMatch-noneMatch, cbc-isRewind-negated): the two classes are counted apart. 2 rewinds and 1 checkpoint read 2 and
    /// 1; a swap of REWIND and CURSOR_PUT reads 1 and 2.
    @Test
    void batchCounters_twoRewindsAndOneCheckpoint_countEachClassApart() {
        var counters = ConsensusBatchCounters.consensusBatchCounters();
        var node = counters.counting(new RecordingNode());

        node.apply(List.<KVCommand<AetherKey>>of(KVCommand.FencedWrite.fencedWrite(List.of(rewindPut(0))))).await();
        node.apply(List.<KVCommand<AetherKey>>of(KVCommand.FencedWrite.fencedWrite(List.of(rewindPut(1))))).await();
        node.apply(List.<KVCommand<AetherKey>>of(KVCommand.FencedWrite.fencedWrite(List.of(checkpointPut(0))))).await();

        assertThat(counters.commands(KeyClass.REWIND)).isEqualTo(2L);
        assertThat(counters.commands(KeyClass.CURSOR_PUT)).isEqualTo(1L);
    }

    /// F1 (mutant cbc-anyMatch-allMatch) and the contract of the class doc: a cursor-keyed write is a rewind when ANY put carries the
    /// rewind record, whichever position it holds. The first put a checkpoint and the second a rewind is REWIND; the reverse order too.
    @Test
    void batchCounters_mixedCursorWrite_isARewindWhenAnyPutIsOne() {
        assertClassOf(List.of(checkpointPut(0), rewindPut(1)), KeyClass.REWIND);
        assertClassOf(List.of(rewindPut(0), checkpointPut(1)), KeyClass.REWIND);
        assertClassOf(List.of(checkpointPut(0), checkpointPut(1)), KeyClass.CURSOR_PUT);
    }

    /// The class doc: the class follows the FIRST put's key. An entity checkpoint first is an entity pointer, whatever follows.
    @Test
    void batchCounters_writeLedByAnEntityKey_isAnEntityPointerWhateverFollows() {
        var entityPut = new KVCommand.Put<AetherKey, AetherValue>(AetherKey.EntityCheckpointKey.entityCheckpointKey("orders", 0),
                                                                  StreamCursorCheckpointValue.streamCursorCheckpointValue(70L, TOKEN));

        assertClassOf(List.of(entityPut, rewindPut(1)), KeyClass.ENTITY_POINTER);
    }

    private static void assertClassOf(List<KVCommand.Put<AetherKey, AetherValue>> puts, KeyClass expected) {
        var counters = ConsensusBatchCounters.consensusBatchCounters();

        counters.counting(new RecordingNode())
                .apply(List.<KVCommand<AetherKey>>of(KVCommand.FencedWrite.fencedWrite(puts)))
                .await();

        assertThat(counters.commands(expected)).as(expected.name()).isEqualTo(1L);
        assertOnlyOne(counters, expected);
    }

    /// Fcount: the decorator delegates `self`, `topologyManager`, `start` and `stop`. Mutation: a decorator that returns its own
    /// `self` or skips `start` goes red.
    @Test
    void batchCounters_clusterNodeDecorator_delegatesSelfTopologyStartAndStop() {
        var delegate = new RecordingNode();
        var node = ConsensusBatchCounters.consensusBatchCounters().counting(delegate);

        node.start().await();
        node.stop().await();

        assertThat(node.self()).isEqualTo(SELF);
        assertThat(node.topologyManager()).isSameAs(delegate.topology);
        assertThat(delegate.started).isEqualTo(1);
        assertThat(delegate.stopped).isEqualTo(1);
    }

    /// Invariant (#4333): one submission id takes at most one slot's effect, so the decorator hands on the caller's own id with the
    /// commands, and counts the submission.
    @Test
    void batchCounters_clusterNodeDecorator_passesTheSubmissionIdOn() {
        var delegate = new RecordingNode();
        var counters = ConsensusBatchCounters.consensusBatchCounters();
        var submission = CorrelationId.randomCorrelationId();
        var commands = List.<KVCommand<AetherKey>>of(checkpointPut(0));

        var answer = counters.counting(delegate).apply(submission, commands).await();

        assertThat(answer.isSuccess()).isTrue();
        assertThat(delegate.submissions).containsExactly(submission);
        assertThat(delegate.applied).containsExactly(commands);
        assertThat(counters.commands(KeyClass.CURSOR_PUT)).isEqualTo(1L);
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
        private final List<CorrelationId> submissions = new ArrayList<>();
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

        @Override
        public <R> Promise<List<R>> apply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
            submissions.add(submissionId);
            return apply(commands);
        }
    }
}
