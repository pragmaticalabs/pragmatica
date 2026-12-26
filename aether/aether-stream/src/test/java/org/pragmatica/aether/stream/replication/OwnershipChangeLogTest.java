// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.replication;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.replication.ReplicaRegistry.replicaRegistry;
import static org.assertj.core.api.Assertions.assertThat;


/// The INFO line for a committed ownership change: its content, and silence when nothing changed or nothing committed.
class OwnershipChangeLogTest {
    private static final NodeId A = new NodeId("node-a");
    private static final NodeId B = new NodeId("node-b");
    private static final NodeId C = new NodeId("node-c");
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final Epoch GENERATION = Epoch.epoch(1L, 2L, 0L);
    private static final LeaderValue LEADER = new LeaderValue(C, 1L);
    private static final TimeSpan LAG_MAX = TimeSpan.timeSpan(30).seconds();
    private static final long HEAD = 10L;

    private LogCapture capture;

    @BeforeEach
    void captureTheLog() {
        capture = LogCapture.capture(OwnershipChangeLog.class, Level.INFO, false);
    }

    @AfterEach
    void releaseTheLog() {
        capture.close();
    }

    @Test
    void logged_leaderFailoverCommitted_namesTheChangeAndTheLeaderView() {
        var proposals = leaderWriter(Option.some(record(A, List.of(A, B), 4L))).proposeOwnershipChanges(partitions());

        apply(proposals, true);
        assertThat(capture.messages()).containsExactly("Stream ownership committed: stream=orders partition=0 owner=node-a->node-b "
                                                      + "isr=[node-a,node-b]->[node-b] fenced=[]->[node-a] isrVersion=5 reason=failover "
                                                      + "leader=node-c leaderView=[node-b,node-c]");
    }

    @Test
    void logged_firstRecordCommitted_hasNoPreviousValues() {
        var proposals = leaderWriter(Option.none()).proposeOwnershipChanges(partitions());

        apply(proposals, true);
        assertThat(capture.messages()).singleElement()
                  .asString()
                  .contains("owner=none->node-b isr=none->[node-b,node-c] fenced=none->[]", "reason=first record");
    }

    @Test
    void logged_leaderWriteRefused_logsNothing() {
        var proposals = leaderWriter(Option.some(record(A, List.of(A, B), 4L))).proposeOwnershipChanges(partitions());

        apply(proposals, false);
        assertThat(proposals).hasSize(1);
        assertThat(capture.messages()).isEmpty();
    }

    @Test
    void logged_settledRecord_proposesNothingAndLogsNothing() {
        var proposals = leaderWriter(Option.some(record(B, List.of(B, C), 4L))).proposeOwnershipChanges(partitions());

        apply(proposals, true);
        assertThat(proposals).isEmpty();
        assertThat(capture.messages()).isEmpty();
    }

    @Test
    void logged_acceptedWriteOfTheSameRecord_logsNothing() {
        var unchanged = record(B, List.of(B, C), 4L);
        KVCommand<AetherKey> write = IsrOwnershipWriter.guarded(LEADER,
                                                                STREAM,
                                                                PARTITION,
                                                                Option.some(unchanged),
                                                                unchanged);

        apply(OwnershipChangeLog.ownerComputed(List.of(write)),
              true);
        assertThat(capture.messages()).isEmpty();
    }

    @Test
    void tick_ownerShrinkCommitted_logsOnceAndSaysThereIsNoLeaderView() {
        shrink(true);
        assertThat(capture.messages()).containsExactly("Stream ownership committed: stream=orders partition=0 owner=node-a->node-a "
                                                      + "isr=[node-a,node-b]->[node-a] fenced=[]->[] isrVersion=2 reason=shrink "
                                                      + "leaderView=none (computed by the owner)");
    }

    @Test
    void tick_ownerShrinkRefused_logsNothing() {
        assertThat(shrink(false)).hasSize(1);
        assertThat(capture.messages()).isEmpty();
    }

    @Test
    void logged_loggerThrows_writeStillSucceeds() {
        var proposals = leaderWriter(Option.none()).proposeOwnershipChanges(partitions());
        var reached = new AtomicLong();

        try (var _ = LogCapture.captureRethrowing(OwnershipChangeLog.class.getName(),
                                                  Level.INFO,
                                                  false,
                                                  _ -> failLogging(reached))) {
            apply(proposals, true);
        }

        assertThat(reached).hasValue(1L);
    }

    @SuppressWarnings("JBCT-EX-01")  // The injected logger fault is the input under test.
    private static void failLogging(AtomicLong reached) {
        reached.incrementAndGet();

        throw new IllegalStateException("logger failure injected by the test");
    }

    /// Ticks an owner whose one follower stays behind for longer than `lagMax`; returns the shrink proposals.
    private static List<KVCommand<AetherKey>> shrink(boolean accepted) {
        var clock = new AtomicLong();
        var registry = replicaRegistry();
        var record = record(A, List.of(A, B), 1L);

        List.of(A, B).forEach(node -> registry.registerReplica(STREAM, PARTITION, node));
        var monitor = IsrMonitor.isrMonitor(A,
                                            () -> List.of(new IsrMonitor.Owned(STREAM, PARTITION, record, HEAD)),
                                            registry,
                                            () -> Option.some(LEADER),
                                            commands -> Promise.success(results(commands, accepted)),
                                            LAG_MAX,
                                            clock::get);

        assertThat(monitor.tick()).isEmpty();
        clock.addAndGet(LAG_MAX.nanos() + 1L);

        return monitor.tick();
    }

    private static void apply(List<OwnershipChangeLog.Proposal> proposals, boolean accepted) {
        var commands = proposals.stream().map(OwnershipChangeLog.Proposal::command).toList();

        assertThat(OwnershipChangeLog.logged(Promise.success(results(commands, accepted)),
                                             proposals)
                                     .await()
                                     .isSuccess()).isTrue();
    }

    private static List<Object> results(List<KVCommand<AetherKey>> commands, boolean accepted) {
        return commands.stream()
                       .map(command -> (KVCommand.LeaderTransaction<?, ?>) command)
                       .<Object> map(transaction -> new KVCommand.TransactionResult(transaction.transactionId(),
                                                                                    accepted))
                       .toList();
    }

    private static List<PartitionKey> partitions() {
        return List.of(new PartitionKey(STREAM, PARTITION));
    }

    private static StreamPartitionOwnershipWriter leaderWriter(Option<StreamPartitionOwnershipValue> committed) {
        return new IsrOwnershipWriter(() -> true,
                                      () -> GENERATION,
                                      HlcClock.hlcClock(C),
                                      (_, _) -> committed,
                                      (_, _) -> Option.some(B),
                                      new StreamPartitionOwnershipWriter.IsrInputs() {
                                          @Override
                                          public List<NodeId> liveMembers() {
                                              return List.of(B, C);
                                          }

                                          @Override
                                          public List<NodeId> initialIsr(String stream, int partition, NodeId owner) {
                                              return List.of(B, C);
                                          }
                                      },
                                      () -> Option.some(LEADER));
    }

    private static StreamPartitionOwnershipValue record(NodeId owner, List<NodeId> isr, long isrVersion) {
        return StreamPartitionOwnershipValue.streamPartitionOwnershipValue(owner,
                                                                           GENERATION.withCounter(3L),
                                                                           3L,
                                                                           HlcTimestamp.ZERO,
                                                                           isr,
                                                                           isrVersion);
    }
}
