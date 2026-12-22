// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.forward;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart;
import org.pragmatica.aether.stream.CommittedStreamOwnerSource;
import org.pragmatica.aether.stream.CommittedStreamOwnerSource.CommittedOwner;
import org.pragmatica.aether.stream.LastSealedOffsetSource;
import org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.forward.StreamForwardMessage.ReadForward;
import org.pragmatica.aether.stream.forward.StreamForwardMessage.ReadForwardResponse;
import org.pragmatica.aether.stream.replication.AcceptingReplicationTransport;
import org.pragmatica.aether.stream.replication.CatchupTransport;
import org.pragmatica.aether.stream.replication.PartitionBackfill;
import org.pragmatica.aether.stream.replication.ReplicaRegistry;
import org.pragmatica.aether.stream.replication.ReplicaSetController.Role;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.replication.ReplicationMessage;
import org.pragmatica.aether.stream.replication.ReplicationMessage.ReplicateAck;
import org.pragmatica.aether.stream.replication.ReplicationReceiveHandler;
import org.pragmatica.aether.stream.replication.ReplicationState;
import org.pragmatica.aether.stream.replication.ReplicationTransport;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;
import static org.pragmatica.aether.stream.forward.StreamForwardClient.streamForwardClient;
import static org.pragmatica.aether.stream.forward.StreamForwardHandler.streamForwardHandler;
import static org.pragmatica.aether.stream.replication.ForwardCatchupTransport.forwardCatchupTransport;
import static org.pragmatica.aether.stream.replication.PartitionBackfill.partitionBackfill;
import static org.pragmatica.aether.stream.replication.ReplicaRegistry.replicaRegistry;
import static org.pragmatica.aether.stream.replication.ReplicationManager.replicationManager;
import static org.pragmatica.aether.stream.replication.ReplicationMessage.ReplicateEvents.replicateEvents;
import static org.pragmatica.aether.stream.replication.ReplicationReceiveHandler.replicationReceiveHandler;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// #2981: the owner counts a copy only up to the offset at which the copy's records are the owner's own. The old owner crashed
/// holding a record at [#E2_START] that a copy received; the new owner writes a different record at that offset under [#E2].
///
/// Real: three [StreamPartitionManager]s, each over its own WAL; the copy's [ReplicationReceiveHandler] and [PartitionBackfill]
/// in the production wiring (`StreamAssembly`: ack gate, verified listener, backfill ack sink); the catch-up path
/// (`ForwardCatchupTransport` over the forward client and handler); the new owner's [ReplicationManager], which counts the acks.
/// Stubbed: the network (in process) and the committed record as each node sees it. An epoch's start is no log record in this
/// engine: it is an entry of the committed record's `epochStarts`, which the copy's gate reads through
/// `StreamPartitionManager#epochStarts`. A gap repair is not run on its own: a test runs [#backfillRound] where production would.
class CopyAlignmentAckTest {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final NodeId OLD_OWNER = NodeId.nodeId("node-a").unwrap();
    private static final NodeId COPY = NodeId.nodeId("node-b").unwrap();
    private static final NodeId NEW_OWNER = NodeId.nodeId("node-c").unwrap();
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final Epoch E2 = Epoch.epoch(1L, 1L, 2L);
    private static final int E2_START = 3;
    private static final EpochStart START_1 = EpochStart.epochStart(E1, 0L, Option.none());
    private static final EpochStart START_2 = EpochStart.epochStart(E2, E2_START, Option.none());
    private static final TimeSpan BOUND = TimeSpan.timeSpan(10).seconds();

    /// An ack as it left the copy: whether every record it covers was, at that moment, the new owner's own.
    private record SentAck(NodeId target, long through, Epoch epoch, boolean aligned) {}

    @TempDir
    Path oldOwnerWal;

    @TempDir
    Path copyWal;

    @TempDir
    Path newOwnerWal;

    /// The committed record as the COPY sees it: the owner and epoch, and separately the epoch starts it has applied.
    private final AtomicReference<CommittedOwner> view = new AtomicReference<>(new CommittedOwner(OLD_OWNER, E1));

    private final AtomicReference<List<EpochStart>> starts = new AtomicReference<>(List.of(START_1));
    private final ConcurrentLinkedQueue<SentAck> acks = new ConcurrentLinkedQueue<>();
    private final ReplicaRegistry copyRegistry = replicaRegistry();
    private final ReplicaRegistry oldOwnerRegistry = replicaRegistry();
    private final ReplicaRegistry ownerRegistry = replicaRegistry();
    private final ReplicationManager ownerReplication = replicationManager(NEW_OWNER, ownerRegistry);
    private StreamPartitionManager oldOwner;
    private StreamPartitionManager copy;
    private StreamPartitionManager newOwner;
    private ReplicationReceiveHandler handler;
    private PartitionBackfill backfill;
    private CatchupTransport fromOldOwner;
    private CatchupTransport fromNewOwner;

    @BeforeEach
    void setUp() {
        List.of(OLD_OWNER, COPY, NEW_OWNER).forEach(node -> copyRegistry.registerReplica(STREAM, PARTITION, node));
        List.of(NEW_OWNER, COPY).forEach(node -> ownerRegistry.registerReplica(STREAM, PARTITION, node));
        List.of(OLD_OWNER, COPY).forEach(node -> oldOwnerRegistry.registerReplica(STREAM, PARTITION, node));
        oldOwner = sourceLog(oldOwnerWal, replicationManager(OLD_OWNER, oldOwnerRegistry));
        newOwner = sourceLog(newOwnerWal, ownerReplication);
        ownerReplication.ownerEpochs((_, _) -> E2);
        append(oldOwner, "shared", 0, E2_START, E1);
        append(newOwner, "shared", 0, E2_START, E1);
        fromOldOwner = catchupFrom(OLD_OWNER, oldOwner);
        fromNewOwner = catchupFrom(NEW_OWNER, newOwner);
        openCopy();
        append(copy, "shared", 0, E2_START, E1);
    }

    @AfterEach
    void tearDown() {
        oldOwner.close();
        copy.close();
        newOwner.close();
    }

    /// Case 1, live batches: equal length, different record. Neither the owner's record at the disputed offset nor a later one
    /// is acknowledged until a compare replaced the old record.
    @Test
    void liveBatch_overAnOldEpochRecord_isNotCounted_untilTheCopyHoldsTheNewRecord() {
        copyHoldsTheOldRecord();
        failOver();
        append(newOwner, "new", E2_START, 2, E2);
        handler.onReplicateEvents(liveBatch(E2_START, 1));
        assertNothingCounted("the owner's record at the disputed offset");
        handler.onReplicateEvents(liveBatch(E2_START + 1, 1));
        assertNothingCounted("a later record, above the old one");
        backfillUntilCounted(E2_START + 1L);
        assertEveryAckIsAligned();
    }

    /// Case 1, catch-up: the owner's head equals the copy's, so only the records tell them apart.
    @Test
    void backfill_ofAnEqualLengthCopy_isNotCounted_untilItHoldsTheNewRecord() {
        copyHoldsTheOldRecord();
        failOver();
        append(newOwner, "new", E2_START, 1, E2);
        backfillUntilCounted(E2_START);
        assertEveryAckIsAligned();
    }

    /// Case 1, the periodic re-verify of a copy already CAUGHT_UP: equal heads take no shortcut in an epoch the copy was not
    /// verified for.
    @Test
    void reverify_ofACaughtUpEqualLengthCopy_isNotCounted_untilItHoldsTheNewRecord() {
        copyHoldsTheOldRecord();
        copyRegistry.updateWatermark(STREAM, PARTITION, COPY, E2_START, ReplicationState.CAUGHT_UP);
        failOver();
        append(newOwner, "new", E2_START, 1, E2);
        backfillUntilCounted(E2_START);
        assertEveryAckIsAligned();
    }

    /// Case 1, restart: the old record comes back by WAL replay, and the reopened copy has no memory of any verification.
    @Test
    void walReplay_ofAnOldEpochRecord_isNotCounted_untilTheCopyHoldsTheNewRecord() {
        copyHoldsTheOldRecord();
        copy.syncReplicated(STREAM, PARTITION).await(BOUND).unwrap();
        copy.close();
        failOver();
        openCopy();
        assertThat(copy.nextExpectedOffset(STREAM, PARTITION)).as("fixture: the old record was replayed")
                  .isEqualTo(E2_START + 1L);
        append(newOwner, "new", E2_START, 2, E2);
        handler.onReplicateEvents(liveBatch(E2_START + 1, 1));
        assertNothingCounted("a record above the replayed old one");
        backfillUntilCounted(E2_START + 1L);
        assertEveryAckIsAligned();
    }

    /// Case 1, a pull that straddles the failover: the old owner's page, asked for under E1, is applied after the copy's view
    /// moved to the new owner and E2. What it brought was compared with nobody of E2, so it is not acknowledged under E2.
    @Test
    void backfill_fromTheOldOwner_finishingAfterTheFailover_isNotCountedUnderTheNewEpoch() {
        append(oldOwner, "old", E2_START, 1, E1);
        append(newOwner, "new", E2_START, 1, E2);
        var held = Promise.<Unit> promise();
        var live = fromOldOwner;

        fromOldOwner = (source, request) -> live.requestCatchup(source, request)
                                                .flatMap(page -> held.map(_ -> page));
        var run = backfill.backfill(STREAM, PARTITION);

        failOver();
        held.succeed(Unit.unit());
        run.await(BOUND);
        assertThat(copy.nextExpectedOffset(STREAM, PARTITION)).as("fixture: the old owner's page was applied")
                  .isEqualTo(E2_START + 1L);
        assertThat(eventually(() -> counted() >= E2_START)).as("the owner counts no offset at or above the old record; acks = %s",
                                                               acks)
                  .isFalse();
        assertEveryAckIsAligned();
    }

    /// Case 1, a compare that ran before the new owner wrote its first record: it covers the shared prefix only, so it says
    /// nothing of the old record above the owner's head. The owner's first batch is lost; the next one lands above the old record.
    @Test
    void liveBatch_aboveAnOldRecordTheCompareDidNotCover_isNotCounted() {
        copyHoldsTheOldRecord();
        failOver();
        backfillRound();
        append(newOwner, "new", E2_START, 2, E2);
        handler.onReplicateEvents(liveBatch(E2_START + 1, 1));
        assertEveryAckIsAligned();
        assertThat(eventually(() -> counted() >= E2_START)).as("the owner counts no offset at or above the old record; acks = %s",
                                                               acks)
                  .isFalse();
    }

    /// Case 2, live: the copy sees E2 but not yet its start. It acknowledges nothing under E2; once the start is applied, the next
    /// backfill round acknowledges what it holds, with no new append.
    @Test
    void liveBatch_beforeTheEpochStartIsApplied_isNotAcked_andIsAckedAfterItWithoutANewAppend() {
        view.set(new CommittedOwner(NEW_OWNER, E2));
        append(newOwner, "new", E2_START, 1, E2);
        handler.onReplicateEvents(liveBatch(E2_START, 1));
        assertThat(copy.nextExpectedOffset(STREAM, PARTITION)).as("the batch was applied").isEqualTo(E2_START + 1L);
        assertNothingCounted("E2's start is not applied");
        starts.set(List.of(START_1, START_2));
        backfillUntilCounted(E2_START);
        assertThat(copy.nextExpectedOffset(STREAM, PARTITION)).as("no new append").isEqualTo(E2_START + 1L);
        assertEveryAckIsAligned();
    }

    /// Case 2, catch-up: a backfill round that finishes before E2's start is applied acknowledges nothing under E2; the round
    /// after it does, with no new append.
    @Test
    void backfill_beforeTheEpochStartIsApplied_isNotAcked_andIsAckedAfterItWithoutANewAppend() {
        view.set(new CommittedOwner(NEW_OWNER, E2));
        backfillRound();
        assertNothingCounted("E2's start is not applied");
        starts.set(List.of(START_1, START_2));
        backfillUntilCounted(E2_START - 1L);
        assertThat(copy.nextExpectedOffset(STREAM, PARTITION)).as("no new append").isEqualTo(E2_START);
        assertEveryAckIsAligned();
    }

    private void copyHoldsTheOldRecord() {
        append(oldOwner, "old", E2_START, 1, E1);
        append(copy, "old", E2_START, 1, E1);
    }

    /// The copy applies the whole committed record of the failover: the new owner, its epoch and the epoch's start.
    private void failOver() {
        starts.set(List.of(START_1, START_2));
        view.set(new CommittedOwner(NEW_OWNER, E2));
    }

    /// A live ack leaves after the batch's fsync, on another thread: the assertion waits for the ack that must not come.
    private void assertNothingCounted(String why) {
        assertThat(eventually(this::ackedUnderE2)).as("no ack under E2: %s; the owner counts through %s; acks = %s",
                                                      why,
                                                      counted(),
                                                      acks)
                  .isFalse();
        assertThat(counted()).as("the owner counts nothing: %s", why).isEqualTo(-1L);
    }

    private boolean ackedUnderE2() {
        return acks.stream()
                   .anyMatch(ack -> ack.epoch()
                                       .equals(E2));
    }

    private void assertEveryAckIsAligned() {
        assertThat(acks.stream().filter(ack -> ack.epoch()
                                                  .equals(E2))).as("acks under E2 cover the new owner's own records")
                  .allMatch(SentAck::aligned);
    }

    /// What the new owner counts the copy for: the reading behind its confirmation barrier.
    private long counted() {
        return ownerReplication.replicatedThrough(STREAM, PARTITION, 1);
    }

    /// Backfill rounds, as the redrive runs them (a round may only find the divergence, and the next one repair it), until the
    /// owner counts the copy through `offset`.
    private void backfillUntilCounted(long offset) {
        for (var round = 0; round < 4 && counted() < offset; round++) {
            backfillRound();
        }

        assertThat(eventually(() -> counted() == offset)).as("the owner counts the copy through %s; acks = %s",
                                                             offset,
                                                             acks)
                  .isTrue();
        assertThat(holdsTheOwnersRecords(offset)).as("the copy holds the owner's records through %s", offset).isTrue();
    }

    private void backfillRound() {
        backfill.backfill(STREAM, PARTITION).await(BOUND);
    }

    /// The role is wired before the stream is opened, as in production: a REPLICA keeps a replayed tail invisible, and a visible
    /// record is never cut.
    private void openCopy() {
        copy = streamPartitionManager(Long.MAX_VALUE, some(copyWal));
        copy.ownerEpochSource((_, _) -> view.get()
                                            .ownerEpoch());
        copy.epochStarts((_, _) -> starts.get());
        copy.placementRoleSupplier((_, _) -> Role.REPLICA);
        withStream(copy);
        CommittedStreamOwnerSource committed = (_, _) -> some(view.get());
        ReplicationTransport toOwner = AcceptingReplicationTransport.accepting(this::ackSent);

        handler = replicationReceiveHandler(COPY,
                                            copy::appendRecovered,
                                            copy::nextExpectedOffset,
                                            toOwner,
                                            (_, _) -> {},
                                            copy::syncReplicated,
                                            committed);
        handler.ackGate(copy::replicaVerified);
        copy.onEpochVerified(handler::releaseDeferredAck);
        backfill = partitionBackfill(copyRegistry,
                                     copy.alignedRecovery(),
                                     (source, request) -> sourceOf(source).requestCatchup(source, request),
                                     toOwner,
                                     (source, _, _) -> Promise.success(head(source.equals(OLD_OWNER)
                                                                            ? oldOwner
                                                                            : newOwner)),
                                     (_, _) -> head(copy),
                                     COPY,
                                     TimeSpan.timeSpan(0).millis(),
                                     () -> List.of(OLD_OWNER, COPY, NEW_OWNER),
                                     committed,
                                     copy::syncReplicated,
                                     copy.quarantineView());
        backfill.ownerResolver((_, _) -> some(view.get().owner()));
        backfill.backfillAckSink(handler::ackBackfill);
    }

    private CatchupTransport sourceOf(NodeId source) {
        return source.equals(OLD_OWNER)
               ? fromOldOwner
               : fromNewOwner;
    }

    private void ackSent(NodeId target, ReplicationMessage message) {
        if (message instanceof ReplicateAck ack) {
            acks.add(new SentAck(target,
                                 ack.confirmedOffset(),
                                 ack.ownerEpoch(),
                                 holdsTheOwnersRecords(ack.confirmedOffset())));
            if (target.equals(NEW_OWNER)) {
                ownerReplication.handleAck(ack);
            }
        }
    }

    private boolean holdsTheOwnersRecords(long through) {
        var held = records(copy, through);
        var owned = records(newOwner, through);

        return held.size() == through + 1
               && held.size() == owned.size()
               && IntStream.range(0,
                                  held.size())
                           .allMatch(i -> Arrays.equals(held.get(i).data(),
                                                        owned.get(i).data()));
    }

    private static List<RawEvent> records(StreamPartitionManager log, long through) {
        return log.readAppended(STREAM,
                                PARTITION,
                                0L,
                                (int) through + 1)
                  .unwrap();
    }

    private static CatchupTransport catchupFrom(NodeId source, StreamPartitionManager log) {
        var client = new AtomicReference<StreamForwardClient>();
        var server = streamForwardHandler(source,
                                          log,
                                          AcceptingStreamForwardTransport.accepting((_, message) -> client.get()
                                                                                                          .onReadForwardResponse((ReadForwardResponse) message)));

        client.set(streamForwardClient(COPY,
                                       AcceptingStreamForwardTransport.accepting((_, message) -> server.onReadForward((ReadForward) message))));

        return forwardCatchupTransport(client.get(), 100);
    }

    /// The log of a node that serves catch-up. Its replication manager lists the copy: a source that does not list the asking
    /// node answers its catch-up as a consumer read, and no compare runs.
    private static StreamPartitionManager sourceLog(Path wal, ReplicationManager replication) {
        return withStream(streamPartitionManager(Long.MAX_VALUE,
                                                 (_, _, _) -> Result.unitResult(),
                                                 replication,
                                                 some(wal),
                                                 LastSealedOffsetSource.none()));
    }

    private static StreamPartitionManager withStream(StreamPartitionManager log) {
        log.createStream(StreamConfig.streamConfig(STREAM)).unwrap();

        return log;
    }

    private static void append(StreamPartitionManager log, String tag, int from, int count, Epoch epoch) {
        IntStream.range(from, from + count).forEach(i -> log.appendRecovered(STREAM,
                                                                             PARTITION,
                                                                             i,
                                                                             payload(tag, i),
                                                                             1000L + i,
                                                                             epoch)
                                                            .unwrap());
    }

    private static ReplicationMessage.ReplicateEvents liveBatch(int from, int count) {
        return replicateEvents(NEW_OWNER,
                               STREAM,
                               PARTITION,
                               from,
                               IntStream.range(from, from + count).mapToObj(i -> payload("new", i)).toList(),
                               IntStream.range(from, from + count).mapToObj(i -> 1000L + i).toList(),
                               E2);
    }

    private static long head(StreamPartitionManager log) {
        return log.nextExpectedOffset(STREAM, PARTITION) - 1;
    }

    private static byte[] payload(String tag, int i) {
        return (tag + "-" + i).getBytes(UTF_8);
    }

    private static boolean eventually(BooleanSupplier condition) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }

        return condition.getAsBoolean();
    }
}
