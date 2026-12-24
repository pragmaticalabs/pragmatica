// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.projection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.stream.CommittedCursorRead;
import org.pragmatica.aether.resource.projection.ProjectionStore.PartitionRange;
import org.pragmatica.aether.resource.projection.ProjectionStore.ReplayRange;
import org.pragmatica.aether.resource.projection.ProjectionStore.RewindToken;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.EnsureWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.ULID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.Mockito.mock;

/// #3883: the multi-partition behaviour of [NodeReplayCursor] that the single-partition rebuild fixture cannot reach, over a fake applier
/// that accepts a cursor put only when its epoch is strictly newer than the committed one (the real applier's rule for a rewind record).
/// No put notification is routed to the witness unless a test does so, which is a worker's position (its replica filter cuts the
/// notification), so the read-back is the verdict.
class NodeReplayCursorPartitionsTest {
    private static final String STREAM = "topic-stream";
    private static final String GROUP = "group";
    private static final long INCARNATION = 1L;
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final ConsumerAssignmentValue ASSIGNMENT = ConsumerAssignmentValue.consumerAssignmentValue(SELF,
                                                                                                               Epoch.epoch(1L, 1L, 1L),
                                                                                                               2L,
                                                                                                               HlcTimestamp.ZERO,
                                                                                                               Option.none());
    private static final ReplayRange TWO_PARTITIONS = new ReplayRange(Map.of(0, new PartitionRange(0L, 5L), 1, new PartitionRange(2L, 9L)));
    private static final RewindToken FIRST_REWIND = NodeReplayCursor.tokenOf(RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L));

    private final Map<StreamCursorCheckpointKey, StreamCursorCheckpointValue> committed = new ConcurrentHashMap<>();
    private final CommitWitness witness = CommitWitness.commitWitness();
    private final AtomicInteger rewindSubmissions = new AtomicInteger();

    // ---- the mint (m1) ------------------------------------------------------------------------

    /// m1 / F2. The mint is strictly newer than the NEWEST epoch any partition holds: partitions at epochs 1/1/1 and 1/1/3 mint 1/1/4.
    /// Mutation: take the oldest (`.max` to `.min`) and the mint is 1/1/2, which the applier accepts for the first partition and
    /// refuses for the second (not strictly newer), splitting the rebuild across partitions.
    @Test
    void mintRewindToken_acrossPartitionsAtDifferentEpochs_isStrictlyNewerThanTheNewest() {
        seed(0, RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L));
        seed(1, RewindEpoch.rewindEpoch(INCARNATION, 1L, 3L));

        assertThat(mintOver(2)).isEqualTo(Result.success(NodeReplayCursor.tokenOf(RewindEpoch.rewindEpoch(INCARNATION, 1L, 4L))));
    }

    /// The same, with the newest epoch on the first partition: the mint does not depend on which partition holds the newest.
    @Test
    void mintRewindToken_whenTheNewestEpochIsOnTheFirstPartition_isStrictlyNewerThanTheNewest() {
        seed(0, RewindEpoch.rewindEpoch(INCARNATION, 1L, 3L));
        seed(1, RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L));

        assertThat(mintOver(2)).isEqualTo(Result.success(NodeReplayCursor.tokenOf(RewindEpoch.rewindEpoch(INCARNATION, 1L, 4L))));
    }

    // ---- the read-back (m5) -------------------------------------------------------------------

    /// m5. With no notification seen, each partition's rewind record is judged by ITS OWN partition's committed value: both records
    /// committed (distinct `fromOffset`s) completes. Mutation: read partition 0 for every partition's check and partition 1's record
    /// (offset 2) is compared with partition 0's (offset 0), so a committed rewind reads as not committed.
    @Test
    void rewind_overTwoPartitions_witnessesEachRecordByItsOwnPartitionsRead() {
        var outcome = cursor(2).rewind(TWO_PARTITIONS, FIRST_REWIND).await();

        assertThat(outcome.isSuccess()).as("both partitions committed their rewind record: %s", outcome).isTrue();
        assertThat(committed).as("control: the applier accepted a record on each partition").hasSize(2);
        assertThat(committed.get(key(1)).committedOffset()).as("control: partition 1's record is not partition 0's").isEqualTo(2L);
    }

    /// m5, the refusal side: partition 1 already holds the same epoch, so the applier refuses its record; the rewind fails and names
    /// partition 1, whatever partition 0 holds.
    @Test
    void rewind_whenOnePartitionsRecordIsRefused_failsNamingThatPartition() {
        seed(1, RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L));

        var outcome = cursor(2).rewind(TWO_PARTITIONS, FIRST_REWIND).await();

        assertThat(outcome.isFailure()).as("partition 1 refused its record: %s", outcome).isTrue();
        assertThat(outcome.fold(Cause::message, _ -> "")).contains("[1]").contains("not committed");
    }

    // ---- S4c, the mirror case (#3885) ---------------------------------------------------------

    /// #3883 TRIPWIRE for #3885 (the class: a plain Put returns no outcome for the write itself). The witness is keyed by VALUE
    /// EQUALITY, not by the write: another writer's accepted put of an equal value sets `seen` while this write is refused (the
    /// applier refuses an equal epoch). It asserts TODAY's behaviour (the rewind reads as committed). When #3885 gives the write its own
    /// outcome, this goes red: delete it and enable [#rewind_whenAnotherWritersEqualValueIsAcceptedAndThisWriteIsRefused_isReportedNotCommitted].
    @Test
    void rewind_whenAnotherWritersEqualValueIsAcceptedAndThisWriteIsRefused_tripwire_reportsCommittedToday() {
        var outcome = rewindRefusedAfterAnotherWritersEqualValue();

        assertThat(outcome.isSuccess()).as("#3885 tripwire: today another writer's equal value witnesses this refused write; if this is red, enable the twin and delete this: %s", outcome).isTrue();
    }

    /// #3883 / #3885: the assertion the tripwire above stands in for. A write the applier refused is not reported committed, whatever
    /// another writer's equal value did.
    @Disabled("#3885: the witness is keyed by value equality, not by the write; enable when the write's own outcome is the evidence")
    @Test
    void rewind_whenAnotherWritersEqualValueIsAcceptedAndThisWriteIsRefused_isReportedNotCommitted() {
        var outcome = rewindRefusedAfterAnotherWritersEqualValue();

        assertThat(outcome.isFailure()).as("the applier refused this write; another writer's equal value is not its commit: %s", outcome).isTrue();
    }

    /// One partition. Before this writer's batch is applied, another writer's put of the SAME record is accepted and notified (so the
    /// witness sees it) and then overtaken by a checkpoint at the same epoch (so the committed value is no longer the record, and a
    /// read-back alone would say "refused"); this writer's put then carries an equal epoch and is refused.
    private Result<Unit> rewindRefusedAfterAnotherWritersEqualValue() {
        var range = new ReplayRange(Map.of(0, new PartitionRange(0L, 5L)));
        var cursor = cursorWriting(1, commands -> {
            commands.forEach(this::anotherWriterPutsTheSameValue);

            return apply(commands);
        });
        var outcome = cursor.rewind(range, FIRST_REWIND).await();

        var held = committed.get(key(0));

        assertThat(held.rewind()).as("control: the committed value is the overtaking checkpoint, not a rewind record").isFalse();
        assertThat(held.rewindEpoch()).as("control: at this write's epoch, so this write was refused as not strictly newer")
                                      .isEqualTo(NodeReplayCursor.epochOf(FIRST_REWIND));

        return outcome;
    }

    private void anotherWriterPutsTheSameValue(KVCommand<AetherKey> command) {
        if (command instanceof KVCommand.Put<AetherKey, ?> put && put.key() instanceof StreamCursorCheckpointKey key && put.value() instanceof StreamCursorCheckpointValue value) {
            accept(key, value);
            witness.onPut(new ValuePut<>(new KVCommand.Put<AetherKey, AetherValue>(key, value), Option.none()));
            accept(key, StreamCursorCheckpointValue.streamCursorCheckpointValue(value.committedOffset() + 1L, ASSIGNMENT.token(), value.rewindEpoch()));
        }
    }

    // ---- a rewind refused as older (#4334) ----------------------------------------------------

    /// A newer write that left the rewind's epoch ahead does not decide the rewind: the same records are submitted again.
    @Test
    void rewind_refusedAsOlderThanACheckpointBelowItsEpoch_isSubmittedAgainAndCommits() {
        var outcome = cursorWriting(2, refusingAsOlder(1, () -> seed(1, RewindEpoch.NONE))).rewind(TWO_PARTITIONS, FIRST_REWIND)
                                                                                           .await();

        assertThat(outcome.isSuccess()).as("the second submission commits: %s", outcome).isTrue();
        assertThat(rewindSubmissions).hasValue(2);
        assertThat(committed.values()).allMatch(StreamCursorCheckpointValue::rewind)
                                      .allMatch(value -> value.rewindEpoch().equals(NodeReplayCursor.epochOf(FIRST_REWIND)))
                                      .hasSize(2);
    }

    /// Another rebuild's rewind on ONE partition decides this one: a repeat would be refused there and move the other partition alone.
    /// Mutation: decide "write again" and partition 0 is rewound under a rebuild that failed.
    @Test
    void rewind_refusedAsOlder_whenOnePartitionHoldsANewerRewind_givesUpAndMovesNoPartition() {
        var newer = RewindEpoch.rewindEpoch(INCARNATION, 1L, 2L);
        var outcome = cursorWriting(2, refusingAsOlder(1, () -> seed(1, newer))).rewind(TWO_PARTITIONS, FIRST_REWIND)
                                                                                .await();

        assertGaveUpOnPartitionOne(outcome);
        assertThat(rewindSubmissions).as("nothing is submitted after the decision").hasValue(1);
        assertThat(committed).as("only the other rebuild's record is there").containsOnlyKeys(key(1));
    }

    /// The same at the SAME epoch: the applier admits a rewind only when it is strictly newer.
    @Test
    void rewind_refusedAsOlder_whenOnePartitionHoldsAnotherRecordAtItsEpoch_givesUp() {
        var outcome = cursorWriting(2, refusingAsOlder(1, () -> seed(1, NodeReplayCursor.epochOf(FIRST_REWIND)))).rewind(TWO_PARTITIONS,
                                                                                                                          FIRST_REWIND)
                                                                                                                  .await();

        assertGaveUpOnPartitionOne(outcome);
        assertThat(rewindSubmissions).hasValue(1);
    }

    /// The give-up leaves nothing behind that refuses the next rebuild: its mint is past the record that decided this one.
    @Test
    void rewind_afterAGiveUp_theNextMintPassesTheNewerRewindAndCommitsOnEveryPartition() {
        var cursor = cursorWriting(2, refusingAsOlder(1, () -> seed(1, RewindEpoch.rewindEpoch(INCARNATION, 1L, 2L))));

        assertThat(cursor.rewind(TWO_PARTITIONS, FIRST_REWIND).await().isFailure()).isTrue();

        var next = cursor.mintRewindToken(1L).await().unwrap();
        var outcome = cursor.rewind(TWO_PARTITIONS, next).await();

        assertThat(outcome.isSuccess()).as("the next rewind commits: %s", outcome).isTrue();
        assertThat(committed.values()).extracting(StreamCursorCheckpointValue::rewindEpoch)
                                      .containsOnly(RewindEpoch.rewindEpoch(INCARNATION, 1L, 3L))
                                      .hasSize(2);
    }

    @Test
    void rewind_refusedAsOlderEveryTime_stopsAtTheBoundWithItsOwnCause() {
        var outcome = cursorWriting(2, refusingAsOlder(Integer.MAX_VALUE, () -> {})).rewind(TWO_PARTITIONS, FIRST_REWIND)
                                                                                    .await();

        outcome.onSuccess(_ -> fail("no submission was applied"))
               .onFailure(NodeReplayCursorPartitionsTest::assertNotSettled);
        assertThat(rewindSubmissions).hasValue(DecidedWrite.MAX_SUBMISSIONS);
        assertThat(committed).isEmpty();
    }

    private static void assertNotSettled(Cause cause) {
        assertThat(cause).isInstanceOf(NodeReplayCursor.RewindError.RewindNotSettled.class);
        assertThat(cause.source().unwrap()).isInstanceOf(EnsureWrite.NotSettled.class);
        assertThat(cause.message()).contains(GROUP)
                                   .contains(STREAM)
                                   .contains("already cleared")
                                   .contains("run the rebuild again");
    }

    private static void assertGaveUpOnPartitionOne(Result<Unit> outcome) {
        outcome.onSuccess(_ -> fail("another rebuild's rewind won"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(NodeReplayCursor.RewindError.RewindNotCommitted.class));
        assertThat(outcome.fold(Cause::message, _ -> "")).contains("[1]")
                                                         .contains("already cleared")
                                                         .contains("run the rebuild again");
    }

    /// Refuses the first `times` submissions that write, as the applier refuses a submission older than a write it already holds;
    /// `newerWrite` is that write. Reads and later submissions are answered from the committed state.
    private Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> refusingAsOlder(int times, Runnable newerWrite) {
        return commands -> commands.getFirst() instanceof KVCommand.Put<AetherKey, ?> && rewindSubmissions.incrementAndGet() <= times
                           ? refusedAfter(newerWrite)
                           : apply(commands);
    }

    private static Promise<List<Object>> refusedAfter(Runnable newerWrite) {
        newerWrite.run();

        return StaleSubmission.staleSubmission(key(0), ULID.ulid(), 1L).promise();
    }

    // ---- fixture ------------------------------------------------------------------------------

    private Result<RewindToken> mintOver(int partitions) {
        return cursor(partitions).mintRewindToken(1L).await();
    }

    private NodeReplayCursor cursor(int partitions) {
        return cursorWriting(partitions, this::apply);
    }

    private NodeReplayCursor cursorWriting(int partitions, Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> writer) {
        return new NodeReplayCursor(STREAM,
                                    () -> Result.success(GROUP),
                                    () -> Option.some(partitions),
                                    mock(PartitionBounds.class),
                                    writer,
                                    (CommittedCursorRead) key -> Promise.success(Option.option(committed.get(key))),
                                    (stream, partition, group) -> Option.some(ASSIGNMENT),
                                    () -> INCARNATION,
                                    witness);
    }

    private void seed(int partition, RewindEpoch epoch) {
        committed.put(key(partition), StreamCursorCheckpointValue.rewindRecord(0L, ASSIGNMENT.token(), epoch));
    }

    private static StreamCursorCheckpointKey key(int partition) {
        return StreamCursorCheckpointKey.streamCursorCheckpointKey(STREAM, partition, GROUP);
    }

    /// The applier's rule for a cursor put: accepted only when strictly newer than the committed epoch; a refusal is silent.
    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        commands.forEach(this::applyCursorPut);

        return Promise.success(commands.stream().map(this::answer).toList());
    }

    /// As the applier answers: a `Get` with the committed value, a `Put` with the stored one.
    private Object answer(KVCommand<AetherKey> command) {
        return command.key() instanceof StreamCursorCheckpointKey key
               ? Option.option(committed.get(key))
               : Option.none();
    }

    private void applyCursorPut(KVCommand<AetherKey> command) {
        if (command instanceof KVCommand.Put<AetherKey, ?> put && put.key() instanceof StreamCursorCheckpointKey key && put.value() instanceof StreamCursorCheckpointValue value
            && Option.option(committed.get(key)).filter(old -> !value.rewindEpoch().isStrictlyAfter(old.rewindEpoch())).isEmpty()) {
            accept(key, value);
        }
    }

    private void accept(StreamCursorCheckpointKey key, StreamCursorCheckpointValue value) {
        committed.put(key, value);
    }
}
