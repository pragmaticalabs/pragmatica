// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.dht.CommittedPartitionOwnerSource.CommittedOwner;
import org.pragmatica.aether.dht.EntityPartitionArc;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// #2087 (B4): a durable-entity READ is a read, so it serves only what the log has committed. The single writer sequences new
/// mutations against its own pending entries (create, update, delete, timers keep seeing them); a client `get` of a key whose
/// newest record is not committed waits a bounded time for it and then refuses, transiently, rather than reveal a value a
/// failover could still replace. The log here is a fake whose committed position the test moves, standing in for the ring's
/// visible position.
class EntityCommittedReadTest {
    private static final String KEYSPACE = "orders";
    private static final NodeId SELF = new NodeId("self-node");
    private static final int RACE_KEYS = 2_000;
    private static final int RACE_ROUNDS = 30;
    private static final int RACE_BATCH = 500;

    private CommitGatedSubstrate substrate;
    private EntityFold fold;
    private DurableEntity<String, Integer, IntOp> entity;

    @BeforeEach
    void setUp() {
        substrate = new CommitGatedSubstrate();
        fold = EntityFold.entityFold(KEYSPACE, substrate);
        entity = PartitionFencedDurableEntity.<String, Integer, IntOp> partitionFencedDurableEntity(KEYSPACE,
                                                                                                    substrate,
                                                                                                    EntityPartitionArc.entityPartitionArc(KEYSPACE, 1),
                                                                                                    new IntSerializer(),
                                                                                                    new IntDeserializer(),
                                                                                                    SELF,
                                                                                                    (_, _) -> Option.some(new CommittedOwner(SELF, Epoch.ZERO)),
                                                                                                    Option.none(),
                                                                                                    Option.some((_, _) -> Promise.success(Unit.unit())));
    }

    @Test
    void get_ofAKeyWithAnUnacknowledgedWrite_isRefusedTransiently_andAnUntouchedKeyIsServed() {
        substrate.commitThrough(-1L);
        append("held", 5);
        substrate.commitThrough(0L);
        append("pending", 7);

        assertThat(entity.get("held").await().unwrap()).as("committed record").isEqualTo(Option.some(5));
        assertThat(entity.get("untouched").await().unwrap()).as("a key nothing wrote").isEqualTo(Option.none());

        var refused = entity.get("pending").await();

        assertThat(refused.isFailure()).as("the unacknowledged value must not be shown").isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(EntityLogError.NotYetCommitted.class)
                                                    .isInstanceOf(org.pragmatica.lang.Cause.Transient.class));
    }

    @Test
    void get_waitsForTheRecordToCommit_andThenAnswers() {
        append("k", 9);
        substrate.commitThrough(-1L);
        append("k", 10);

        var read = entity.get("k");

        assertThat(read.isResolved()).as("waiting for the acknowledgement of offset 1").isFalse();

        substrate.commitThrough(1L);

        assertThat(read.await().unwrap()).isEqualTo(Option.some(10));
    }

    @Test
    void get_whenTheCommitLandsBetweenTheCheckAndTheWaiterRegistration_stillAnswers() {
        append("k", 9);
        substrate.commitThrough(-1L);
        append("k", 10);
        substrate.betweenCheckAndRegistration = () -> substrate.commitThrough(1L);

        var read = entity.get("k").await();

        assertThat(read.unwrap()).as("answered at once, not after the commit wait expires").isEqualTo(Option.some(10));
    }

    @Test
    void ownerSequencing_seesThePendingState_whileTheReadDoesNot() {
        substrate.commitThrough(-1L);
        append("k", 3);

        var updated = entity.update("k", new IntOp.Add(4)).await();

        assertThat(updated.isSuccess()).as("the writer sequences against its own pending record").isTrue();
        int state = updated.fold(cause -> -1, value -> value);

        assertThat(state).isEqualTo(7);
        assertThat(entity.get("k").await().isFailure()).as("but a client read still waits for the commit").isTrue();
    }

    @Test
    void aCheckpointNeverClaimsAnUncommittedOffset() {
        append("a", 1);
        append("b", 2);
        substrate.commitThrough(0L);

        var candidate = fold.checkpointCandidate(0, -1L);

        assertThat(candidate.map(EntityFold.CheckpointCandidate::throughOffset).or(-2L)).as("applied through 1, committed through 0").isEqualTo(0L);
        assertThat(fold.checkpointableThrough(0)).isEqualTo(0L);
    }

    @Test
    void theOwnersOwnWrite_afterTheFoldIsBuilt_isHeldBackFromReadsUntilItCommits() {
        substrate.commitThrough(-1L);
        entity.get("warm").await();

        assertThat(entity.create("mine", 3).await().isSuccess()).as("the writer's own create completes (its barrier is met in this fixture)").isTrue();

        var refused = entity.get("mine").await();

        assertThat(refused.isFailure()).as("applied on the append path, not committed by the log").isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(EntityLogError.NotYetCommitted.class));

        substrate.commitThrough(0L);

        assertThat(entity.get("mine").await().unwrap()).isEqualTo(Option.some(3));
    }

    @Test
    void aRecordLandingBehindTheFoldsBack_isHeldBackUntilItCommits() {
        substrate.commitThrough(-1L);
        entity.get("warm").await();

        substrate.appendRaw(EntityLogRecord.upsert("late", "8".getBytes(StandardCharsets.UTF_8)).encode());

        var refused = entity.get("late").await();

        assertThat(refused.isFailure()).as("applied by catch-up, not yet committed").isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(EntityLogError.NotYetCommitted.class));

        substrate.commitThrough(0L);

        assertThat(entity.get("late").await().unwrap()).isEqualTo(Option.some(8));
    }

    /// Every write is applied BEFORE its acknowledgement, so every written key is tracked; without the sweep the map would grow with
    /// every key ever written and never read.
    @Test
    void pendingKeys_areSweptOnceTheyCommit_soTheMapTracksTheUnacknowledgedWindow() {
        substrate.commitThrough(-1L);
        fold.ready(0).await();
        for (var i = 0; i < 1500; i++) {
            append("k" + i, i);
        }
        assertThat(fold.pendingKeys(0)).as("control: all 1500 written keys are tracked while nothing commits").isEqualTo(1500);

        substrate.commitThrough(1499L);
        append("last", 1);

        assertThat(fold.pendingKeys(0)).as("the keys that committed left; only the unacknowledged one remains").isEqualTo(1);
    }

    @Test
    void aCut_dropsTheFold_soTheCutValueIsNeverServed_andTheSurvivingLogIsRebuilt() {
        append("k", 5);
        append("j", 9);
        assertThat(entity.get("k").await().unwrap()).as("control: served before the cut").isEqualTo(Option.some(5));

        substrate.cutTo(0L);

        assertThat(entity.get("k").await().unwrap()).as("k, at offset 0, survived the cut").isEqualTo(Option.some(5));
        assertThat(entity.get("j").await().unwrap()).as("j was cut: the rebuilt fold does not hold it").isEqualTo(Option.none());
    }

    @Test
    void aStaleFold_isNeverCheckpointed_afterACut() {
        append("k", 5);
        append("j", 9);
        assertThat(fold.checkpointableThrough(0)).as("control: before the cut the fold claims what the log committed").isEqualTo(1L);

        substrate.cutTo(0L);

        assertThat(fold.checkpointCandidate(0, -1L).isPresent()).as("the contents hold j, which the cut removed, although offset 0 is still committed").isFalse();
        assertThat(fold.checkpointableThrough(0)).isEqualTo(-1L);
    }

    /// The window between a successful `ready` and the read: a cut in it must not let the read answer from the old fold.
    @Test
    void getCommitted_ofAFoldBuiltBeforeACut_refusesInsteadOfAnswering() {
        append("k", 5);
        assertThat(fold.getCommitted(0, "k").await().unwrap().isPresent()).as("control: served before the cut").isTrue();

        substrate.cutTo(-1L);
        var refused = fold.getCommitted(0, "k").await();

        assertThat(refused.isFailure()).isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(EntityLogError.FoldInProgress.class));
    }

    /// A rebuild whose replay overlapped a cut holds records the cut removed: it is discarded, never published.
    @Test
    void aRebuildThatOverlappedACut_isDiscarded_andTheRetryPublishesTheSurvivingLog() {
        substrate.log.add(EntityLogRecord.upsert("k", "5".getBytes(StandardCharsets.UTF_8)).encode());
        substrate.cutDuringNextRead = true;

        var first = fold.ready(0).await();

        assertThat(first.isFailure()).as("the cut happened while the rebuild replayed").isTrue();
        assertThat(fold.ready(0).await().isSuccess()).as("the retry rebuilds from the surviving log").isTrue();
        assertThat(fold.get(0, "k").isPresent()).as("offset 0 survived the cut").isTrue();
    }

    /// R7: a catch-up still in flight when the log is cut belongs to the dropped fold. If its memo survived the cut, every later catch-up
    /// would join it and wait for a read that never completes.
    @Test
    void aCatchUpInFlightAtTheCut_doesNotBlockTheCatchUpsAfterIt() {
        append("k", 1);
        substrate.log.add(EntityLogRecord.upsert("a", "2".getBytes(StandardCharsets.UTF_8)).encode());
        substrate.blockNextRead = true;
        var stuck = fold.caughtUp(0);

        assertThat(stuck.isResolved()).as("control: the catch-up read is stuck, its memo is held").isFalse();
        substrate.cutTo(0L);
        assertThat(fold.ready(0).await().isSuccess()).as("the fold is rebuilt from the surviving log").isTrue();
        substrate.log.add(EntityLogRecord.upsert("b", "3".getBytes(StandardCharsets.UTF_8)).encode());

        var landed = fold.caughtUp(0).await(org.pragmatica.lang.io.TimeSpan.timeSpan(3).seconds());

        assertThat(landed.isSuccess()).as("a catch-up after the cut runs instead of joining the dropped one").isTrue();
        assertThat(fold.get(0, "b").isPresent()).isTrue();
    }

    /// A cut that has begun but not finished (the ring has not shrunk yet, or has just shrunk) makes no fold valid: a read is refused,
    /// and a rebuild that read the log in that window is not published.
    @Test
    void whileACutIsInProgress_noFoldIsServed_andARebuildInTheWindowIsNotPublished() {
        append("k", 5);
        assertThat(entity.get("k").await().isSuccess()).as("control").isTrue();

        substrate.cutGeneration++;

        var during = entity.get("k").await();

        assertThat(during.isFailure()).as("odd generation: a cut is between begun and done").isTrue();
        during.onFailure(cause -> assertThat(cause).isInstanceOf(EntityLogError.FoldInProgress.class));

        substrate.cutGeneration++;

        assertThat(entity.get("k").await().unwrap()).as("the cut is done: rebuilt from the log").isEqualTo(Option.some(5));
    }

    /// Checkpoint evidence (B4-cut): a checkpoint claims only committed offsets, and a cut of the uncommitted tail leaves the claim valid.
    @Test
    void aCutAboveTheCommittedPosition_leavesTheCheckpointClaimValid_andTheRebuiltFoldHoldsNoCutRecord() {
        append("k", 1);
        append("j", 2);
        append("z", 3);
        substrate.commitThrough(1L);
        assertThat(fold.checkpointableThrough(0)).as("control: the claim is the committed position, not the applied one").isEqualTo(1L);

        substrate.cutTo(1L);
        fold.ready(0).await();

        assertThat(fold.checkpointableThrough(0)).as("still 1: the cut removed only offset 2, above the claim").isEqualTo(1L);
        assertThat(fold.get(0, "z").isPresent()).as("the rebuilt fold holds nothing from the cut").isFalse();
        assertThat(fold.get(0, "j").isPresent()).isTrue();
    }

    /// A cut BELOW the committed position (outside the replication protocol: acknowledged records are on every in-sync copy) lowers the
    /// committed position with it, so a checkpoint taken afterwards never claims a removed offset.
    @Test
    void aCutBelowTheCommittedPosition_cannotBeFollowedByAClaimAboveTheCut() {
        append("k", 1);
        append("j", 2);
        substrate.commitThrough(1L);
        assertThat(fold.checkpointableThrough(0)).isEqualTo(1L);

        substrate.cutTo(0L);
        fold.ready(0).await();

        assertThat(fold.checkpointableThrough(0)).isEqualTo(0L);
        assertThat(fold.get(0, "j").isPresent()).isFalse();
    }

    /// The probe (#2080's bounded escape cuts acknowledged records): `k` and `j` are committed and checkpointed (claim 1); `j` is cut and a
    /// different record `z` lands at offset 1 and commits. The claim is within the log, but the checkpoint folded `j`.
    @Test
    void aCheckpointTakenOverACutRecord_isDiscarded_andTheRebuildFoldsTheNewLineage() {
        append("k", 1);
        append("j", 2);
        substrate.commitThrough(1L);
        var candidate = fold.checkpointCandidate(0, -1L).unwrap();

        assertThat(candidate.lineage().isPresent()).as("control: the lineage of the record at the claim is recorded").isTrue();
        substrate.saveCheckpoint(KEYSPACE, 0, candidate.throughOffset(), candidate.snapshot(), candidate.lineage(), candidate.generation()).await();

        substrate.cutTo(0L);
        substrate.appendRaw(EntityLogRecord.upsert("z", "9".getBytes(StandardCharsets.UTF_8)).encode());
        substrate.commitThrough(1L);

        assertThat(fold.ready(0).await().isSuccess()).isTrue();
        assertThat(fold.get(0, "j").isPresent()).as("j was cut: the rebuilt fold must not hold it").isFalse();
        assertThat(fold.get(0, "z").isPresent()).as("z is the new lineage's record at offset 1").isTrue();
    }

    /// A checkpoint written by code that recorded no lineage cannot be told from one taken over a removed lineage: it is discarded. The
    /// log below the claim is gone here, so a seeded fold would be the only way to serve; discarding it surfaces as a refused rebuild instead.
    @Test
    void aCheckpointWithNoRecordedLineage_isDiscarded_notSeeded() {
        append("k", 1);
        append("j", 2);
        append("z", 3);
        substrate.commitThrough(2L);
        var through = fold.checkpointCandidate(0, -1L).unwrap();

        substrate.saveCheckpoint(KEYSPACE, 0, 1L, through.snapshot()).await();
        substrate.earliestRetained = 2L;
        substrate.cutGeneration += 2;

        assertThat(fold.ready(0).await().isFailure()).as("the checkpoint was discarded and the log below 2 is gone: the rebuild refuses rather than seed").isTrue();
    }

    /// A cut between the contents read and the lineage read would pair contents folded from the removed records with the new lineage's identity;
    /// the candidate is refused when the fold is no longer the current one after the lineage was read.
    @Test
    void aCutDuringTheLineageRead_refusesTheCandidate() {
        append("k", 1);
        append("j", 2);
        substrate.commitThrough(1L);
        assertThat(fold.checkpointCandidate(0, -1L).isPresent()).as("control: no cut, a candidate").isTrue();

        substrate.duringLineageRead = () -> substrate.cutTo(0L);

        assertThat(fold.checkpointCandidate(0, -1L).isPresent()).as("the contents hold j, cut while the lineage was read").isFalse();
    }

    /// #3445, the owner path end to end: a create whose replication barrier was not met is applied by the owner, the checkpoint driver files the
    /// fold under the committed claim below it, and a successor that never received the record reuses its offset for another key. Replaying the
    /// successor's record cannot undo the replaced one, so the checkpoint itself must not hold it.
    @Test
    void aRecordAFailoverReplaced_isNotRestoredFromTheCheckpointItsOwnerWrote() {
        var driver = EntityCheckpointDriver.entityCheckpointDriver();

        driver.register(KEYSPACE, 1, ((PartitionFencedDurableEntity<String, Integer, IntOp>) entity).fold(), substrate, _ -> true);
        assertThat(entity.create("kept", 1).await().isSuccess()).isTrue();
        substrate.commitThrough(0L);
        substrate.barrierUnmet = true;
        assertThat(entity.create("replaced", 2).await().isFailure()).as("control: the caller learned the barrier was not met").isTrue();

        driver.tick();
        assertThat(substrate.saved.map(EntityLogSubstrate.EntityCheckpoint::throughOffset)).as("control: a checkpoint below the unmet record").isEqualTo(Option.some(0L));

        assertSuccessorHoldsOnlyItsOwnRecords();
    }

    /// The replica path: a record that replication landed and catch-up applied is above the committed position until the owner reports it.
    @Test
    void aRecordAppliedByCatchUp_andReplacedByAFailover_isNotRestoredFromTheCheckpoint() {
        append("kept", 1);
        substrate.commitThrough(0L);
        substrate.appendRaw(upsert("replaced", 2).encode());
        assertThat(fold.caughtUp(0).await().isSuccess()).isTrue();
        assertThat(fold.get(0, "replaced").isPresent()).as("control: catch-up applied it").isTrue();

        saveCandidate();

        assertSuccessorHoldsOnlyItsOwnRecords();
    }

    /// The rebuild path: a node that builds its fold over an inherited uncommitted tail replays that tail too.
    @Test
    void aRecordAppliedByTheRebuild_andReplacedByAFailover_isNotRestoredFromTheCheckpoint() {
        substrate.appendRaw(upsert("kept", 1).encode());
        substrate.appendRaw(upsert("replaced", 2).encode());
        substrate.commitThrough(0L);
        assertThat(fold.ready(0).await().isSuccess()).isTrue();
        assertThat(fold.get(0, "replaced").isPresent()).as("control: the rebuild applied it").isTrue();

        saveCandidate();

        assertSuccessorHoldsOnlyItsOwnRecords();
    }

    /// Several uncommitted records of one key, committed one at a time: each checkpoint holds the key exactly as of its own claim.
    @Test
    void aCheckpointHoldsEachKeyAsOfItsClaim_whenSeveralOfItsRecordsAreUncommitted() {
        append("k", 1);
        substrate.commitThrough(0L);
        append("k", 2);
        append("k", 3);
        applyRecord(EntityLogRecord.delete("k"));

        assertThat(checkpointedState("k")).as("claim 0").isEqualTo(Option.some("1"));
        substrate.commitThrough(1L);
        assertThat(checkpointedState("k")).as("claim 1").isEqualTo(Option.some("2"));
        substrate.commitThrough(2L);
        assertThat(checkpointedState("k")).as("claim 2").isEqualTo(Option.some("3"));
        substrate.commitThrough(3L);
        assertThat(checkpointedState("k")).as("claim 3: the delete is committed").isEqualTo(Option.none());
        assertThat(fold.get(0, "k").isPresent()).as("the live fold was never rolled back").isFalse();
    }

    /// Timers are part of the contents: an uncommitted schedule must not be restored, and an uncommitted fire must not consume a committed timer.
    @Test
    void aCheckpointHoldsTheTimersAsOfItsClaim_whenAScheduleAndAFireAreUncommitted() {
        append("k", 1);
        applyRecord(EntityLogRecord.timerSchedule("k", "committed", 10L, bytes("c")));
        substrate.commitThrough(1L);
        applyRecord(EntityLogRecord.timerFire("k", "committed", bytes("fired")));
        applyRecord(EntityLogRecord.timerSchedule("k", "uncommitted", 20L, bytes("u")));
        applyRecord(EntityLogRecord.timerSchedule("other", "uncommitted", 30L, bytes("o")));

        var contents = checkpointedContents();

        assertThat(contents.timers().keySet()).containsExactly("k");
        assertThat(contents.timers().get("k").keySet()).containsExactly("committed");
        assertThat(contents.state().get("k")).isEqualTo(bytes("1"));
    }

    /// A commit landing while a candidate is assembled raises the claim over a record whose before-image is still kept. The contents must hold that
    /// record: recovery resumes above the claim, so rolling it back would lose a committed write.
    @Test
    void aCommitLandingWhileTheCandidateIsAssembled_doesNotRollBackARecordTheClaimCovers() {
        append("k", 1);
        substrate.commitThrough(0L);
        append("k", 2);
        substrate.afterNextCommittedRead = () -> substrate.commitThrough(1L);

        var candidate = fold.checkpointCandidate(0, -1L).unwrap();

        assertThat(candidate.throughOffset()).as("control: the claim saw the later commit").isEqualTo(1L);
        assertThat(EntityFoldSnapshot.decode(candidate.snapshot()).unwrap().state().get("k")).isEqualTo(bytes("2"));
    }

    /// The rollback data is bounded by the unacknowledged window: it leaves when its offset commits, at the next apply or the next checkpoint tick.
    @Test
    void beforeImages_leaveOnceTheirOffsetCommits_soTheyTrackTheUnacknowledgedWindow() {
        append("k", 0);
        assertThat(fold.keptBeforeImages(0)).as("a record committed when applied needs none").isEqualTo(0);
        substrate.commitThrough(0L);
        append("k", 1);
        append("k", 2);
        append("k", 3);
        assertThat(fold.keptBeforeImages(0)).as("control: three uncommitted records").isEqualTo(3);

        substrate.commitThrough(2L);
        append("k", 4);
        assertThat(fold.keptBeforeImages(0)).as("an apply drops 1 and 2, keeps 3, adds 4").isEqualTo(2);

        substrate.commitThrough(4L);
        fold.checkpointCandidate(0, 4L);
        assertThat(fold.keptBeforeImages(0)).as("a checkpoint tick drops the rest, even when it offers no candidate").isEqualTo(0);
    }

    /// Records applied while a candidate is encoded must not reach its contents: the state is copied BEFORE the before-images are read, and an image
    /// is kept before its record is applied, so whatever the copy saw is rolled back. Everything applied after the preload is uncommitted, so every
    /// candidate must hold exactly the preload. Many keys widen the copy; each round encodes while the writer is inside a batch.
    @Test
    void appliesRunningWhileTheCandidateIsEncoded_leaveNoUncommittedRecordInItsContents() {
        fold.ready(0).await();
        IntStream.range(0, RACE_KEYS).forEach(key -> applyRecord(upsert("k" + key, 0)));
        substrate.commitThrough(RACE_KEYS - 1L);
        var released = new AtomicInteger();
        var writer = new Thread(() -> applyUncommitted(released));

        writer.start();
        try {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                releaseBatch(released, writer);
                assertHoldsExactlyThePreload(fold.checkpointCandidate(0, -1L).unwrap(),
                                             round);
            }

            while (writer.isAlive()) {
                Thread.onSpinWait();
            }
        } finally {
            writer.interrupt();
        }

        assertThat(substrate.headOffset(KEYSPACE, 0)).as("control: every batch was applied")
                  .isEqualTo(RACE_KEYS + RACE_ROUNDS * RACE_BATCH - 1L);
    }

    /// A copy that cannot vouch for the owner epoch of the claim record (it holds the record, keeps no epoch history) cannot validate a checkpoint
    /// recorded elsewhere: it is discarded, whatever the digest says. The snapshot lacks `j`, so a seeded fold is observably wrong.
    @Test
    void aCheckpointOverARecordWhoseEpochThisCopyCannotVouchFor_isDiscarded() {
        append("k", 1);
        var withoutJ = fold.checkpointCandidate(0, -1L).unwrap();

        append("j", 2);
        substrate.commitThrough(1L);
        substrate.saveCheckpoint(KEYSPACE, 0, 1L, withoutJ.snapshot(), substrate.lineageAt(KEYSPACE, 0, 1L), substrate.cutGeneration(KEYSPACE, 0)).await();
        substrate.unvouched = true;
        substrate.cutGeneration += 2;

        assertThat(fold.ready(0).await().isSuccess()).isTrue();
        assertThat(fold.get(0, "j").isPresent()).as("discarded and rebuilt from the log; seeded, j would be missing").isTrue();
    }

    /// Control: where the local record at the claim cannot be read (below the sealed floor, which a cut never crosses) the checkpoint is
    /// accepted and is what makes the unreadable prefix a non-event.
    @Test
    void aCheckpointWhoseClaimThisCopyCannotReadAnyMore_isStillUsed() {
        append("k", 1);
        append("j", 2);
        append("z", 3);
        substrate.commitThrough(2L);
        var through = fold.checkpointCandidate(0, -1L).unwrap();

        substrate.saveCheckpoint(KEYSPACE, 0, 1L, through.snapshot(), substrate.lineageAt(KEYSPACE, 0, 1L), substrate.cutGeneration(KEYSPACE, 0)).await();
        substrate.earliestRetained = 2L;
        substrate.sealedBelow = 2L;
        substrate.cutGeneration += 2;

        assertThat(fold.ready(0).await().isSuccess()).as("the log below 2 is gone; only the checkpoint can seed the fold").isTrue();
        assertThat(fold.get(0, "k").isPresent()).isTrue();
    }

    private void append(String key, int value) {
        var record = EntityLogRecord.upsert(key, String.valueOf(value).getBytes(StandardCharsets.UTF_8)).encode();
        var offset = substrate.appendRaw(record);

        fold.ready(0).await();
        fold.apply(0, offset, EntityLogRecord.decode(record).unwrap());
    }

    private void applyRecord(EntityLogRecord record) {
        fold.apply(0, substrate.appendRaw(record.encode()), record);
    }

    /// The writer of the race test: overwrites preloaded keys, only as far as `released` allows, until done or interrupted.
    private void applyUncommitted(AtomicInteger released) {
        for (int n = 0; n < RACE_ROUNDS * RACE_BATCH; n++) {
            while (n >= released.get() && !Thread.currentThread().isInterrupted()) {
                Thread.onSpinWait();
            }

            if (Thread.currentThread().isInterrupted()) {
                return;
            }

            applyRecord(upsert("k" + n * 7919L % RACE_KEYS, 1));
        }
    }

    /// Lets the writer apply one more batch and returns once its first record is in the log, so the rest of the batch runs beside the caller.
    private void releaseBatch(AtomicInteger released, Thread writer) {
        var head = substrate.headOffset(KEYSPACE, 0);

        released.addAndGet(RACE_BATCH);
        while (substrate.headOffset(KEYSPACE, 0) == head && writer.isAlive()) {
            Thread.onSpinWait();
        }
    }

    private static void assertHoldsExactlyThePreload(EntityFold.CheckpointCandidate candidate, int round) {
        var state = EntityFoldSnapshot.decode(candidate.snapshot()).unwrap().state();

        assertThat(candidate.throughOffset()).as("round %d: the claim", round).isEqualTo(RACE_KEYS - 1L);
        assertThat(state).as("round %d: the keys", round).hasSize(RACE_KEYS);
        assertThat(state.values().stream().filter(value -> !Arrays.equals(value,
                                                                          bytes("0"))).count()).as("round %d: uncommitted values",
                                                                                                   round)
                  .isZero();
    }

    private static EntityLogRecord upsert(String key, int value) {
        return EntityLogRecord.upsert(key, bytes(String.valueOf(value)));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private void saveCandidate() {
        var candidate = fold.checkpointCandidate(0, -1L).unwrap();

        assertThat(candidate.throughOffset()).as("control: the claim is below the uncommitted record").isEqualTo(0L);
        substrate.saveCheckpoint(KEYSPACE, 0, candidate.throughOffset(), candidate.snapshot(), candidate.lineage(), candidate.generation()).await();
    }

    /// The failover: the uncommitted record at offset 1 is gone, the successor's own record takes the offset and commits, and a fresh fold (another
    /// node's) restores from the saved checkpoint.
    private void assertSuccessorHoldsOnlyItsOwnRecords() {
        substrate.cutTo(0L);
        substrate.appendRaw(upsert("successor", 3).encode());
        substrate.commitThrough(1L);
        var successor = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(successor.ready(0).await().isSuccess()).isTrue();
        assertThat(successor.get(0, "kept").isPresent()).as("control: the committed record").isTrue();
        assertThat(successor.get(0, "successor").isPresent()).as("control: the record that took offset 1").isTrue();
        assertThat(successor.get(0, "replaced").isPresent()).as("the replaced record's effect must not survive in the restored state").isFalse();
    }

    private EntityFoldSnapshot.FoldedState checkpointedContents() {
        return EntityFoldSnapshot.decode(fold.checkpointCandidate(0, -1L).unwrap().snapshot()).unwrap();
    }

    private Option<String> checkpointedState(String key) {
        return Option.option(checkpointedContents().state().get(key)).map(value -> new String(value, StandardCharsets.UTF_8));
    }

    private static final class CommitGatedSubstrate implements EntityLogSubstrate {
        private final List<byte[]> log = new CopyOnWriteArrayList<>();
        private final List<Waiter> waiters = new CopyOnWriteArrayList<>();
        private volatile long committed = Long.MAX_VALUE;
        /// Runs inside `awaitCommitted` after the first position check: lets a test land a commit in that window.
        private volatile Runnable betweenCheckAndRegistration = () -> {};
        /// Runs once, after the next `committedOffset` has read its answer: lets a test land a commit between two reads of the position.
        private volatile Runnable afterNextCommittedRead = () -> {};

        private record Waiter(long offset, Promise<Unit> promise) {}

        private volatile long cutGeneration;

        /// Removes every record above `keepThrough` and counts a cut, as the divergent-tail repair does on the ring.
        void cutTo(long keepThrough) {
            while (log.size() - 1L > keepThrough) {
                log.remove(log.size() - 1);
            }
            cutGeneration += 2;
        }

        @Override
        public long cutGeneration(String keyspace, int partition) {
            return cutGeneration;
        }

        /// The record lands in the log and no peer acknowledges it, as the real substrate reports an owner whose peers are gone.
        volatile boolean barrierUnmet;
        volatile boolean cutDuringNextRead;
        volatile boolean blockNextRead;
        volatile long earliestRetained;
        volatile long sealedBelow;
        volatile Option<EntityCheckpoint> saved = Option.none();

        /// Read element by element: a `subList` view of the copy-on-write list fails when a writer appends while it is read.
        private List<byte[]> records(int from, int to) {
            return IntStream.range(from, to).mapToObj(log::get).toList();
        }

        long appendRaw(byte[] record) {
            log.add(record);

            return log.size() - 1L;
        }

        void commitThrough(long offset) {
            committed = offset;
            new ArrayList<>(waiters).stream()
                                    .filter(waiter -> waiter.offset() <= offset)
                                    .forEach(waiter -> {
                                        waiters.remove(waiter);
                                        waiter.promise().resolve(Result.unitResult());
                                    });
        }

        @Override
        public long committedOffset(String keyspace, int partition) {
            var position = Math.min(committed, log.size() - 1L);
            var hook = afterNextCommittedRead;

            afterNextCommittedRead = () -> {};
            hook.run();

            return position;
        }

        @Override
        public Promise<Unit> awaitCommitted(String keyspace, int partition, long offset, TimeSpan timeout) {
            if (committedOffset(keyspace, partition) >= offset) {
                return Promise.unitPromise();
            }

            betweenCheckAndRegistration.run();

            var promise = Promise.<Unit> promise();
            var waiter = new Waiter(offset, promise);

            waiters.add(waiter);
            // Registered BEFORE the position is re-read, as the ring's awaitVisible does: a commit landing between the first check and the
            // registration must not be missed (the read runs on its own thread, so the test's commitThrough can interleave there).
            if (committedOffset(keyspace, partition) >= offset && waiters.remove(waiter)) {
                promise.resolve(Result.unitResult());
            }

            return promise.timeout(timeout);
        }

        @Override
        public TimeSpan commitWait() {
            return TimeSpan.timeSpan(300).millis();
        }

        @Override
        public Result<Unit> ensureLog(String keyspace, int partitionCount, org.pragmatica.aether.slice.ReplicationFactors replication) {
            return Result.unitResult();
        }

        @Override
        public Promise<Long> append(String keyspace, int partition, byte[] record) {
            var offset = appendRaw(record);

            return barrierUnmet
                   ? new EntityLogError.ReplicationBarrierUnmet(keyspace, partition, offset, 2, Causes.cause("no peer acknowledged")).promise()
                   : Promise.success(offset);
        }

        @Override
        public Promise<List<byte[]>> read(String keyspace, int partition, long fromOffset, int maxRecords) {
            if (blockNextRead) {
                blockNextRead = false;

                return Promise.<List<byte[]>> promise();
            }
            if (cutDuringNextRead) {
                cutDuringNextRead = false;
                cutGeneration += 2;
            }
            if (fromOffset >= log.size()) {
                return Promise.success(List.of());
            }

            return Promise.success(records((int) fromOffset, (int) Math.min(log.size(), fromOffset + maxRecords)));
        }

        @Override
        public long headOffset(String keyspace, int partition) {
            return log.size() - 1L;
        }

        @Override
        public long earliestRetainedOffset(String keyspace, int partition) {
            return earliestRetained;
        }

        @Override
        public boolean localLogComplete(String keyspace, int partition) {
            return true;
        }

        @Override
        public boolean holdsPartition(String keyspace, int partition) {
            return true;
        }

        @Override
        public Promise<Unit> saveCheckpoint(String keyspace, int partition, long throughOffset, byte[] snapshot) {
            return saveCheckpoint(keyspace, partition, throughOffset, snapshot, Option.none(), cutGeneration(keyspace, partition));
        }

        @Override
        public Promise<Unit> saveCheckpoint(String keyspace, int partition, long throughOffset, byte[] snapshot, Option<byte[]> lineage, long generation) {
            saved = Option.some(EntityCheckpoint.entityCheckpoint(throughOffset, snapshot, lineage));

            return Promise.unitPromise();
        }

        @Override
        public Promise<Option<EntityCheckpoint>> loadCheckpoint(String keyspace, int partition) {
            return Promise.success(saved);
        }

        @Override
        public boolean recordsLineage() {
            return true;
        }

        /// Runs inside every `lineageAt`: a cut that lands while a checkpoint candidate is being assembled.
        volatile Runnable duringLineageRead = () -> {};
        /// A copy that holds the record but cannot vouch for its owner epoch.
        volatile boolean unvouched;

        /// The identity of the records ending at `offset` as this copy holds them (a digest of the last four), none below `sealedBelow`.
        @Override
        public Option<byte[]> lineageAt(String keyspace, int partition, long offset) {
            duringLineageRead.run();

            if (unvouched && offset >= sealedBelow && offset < log.size()) {
                return Option.some(UNVOUCHED);
            }

            if (offset < sealedBelow || offset >= log.size()) {
                return Option.none();
            }

            var window = records((int) Math.max(0, offset - 3), (int) offset + 1);

            return Option.some(java.nio.ByteBuffer.allocate(Integer.BYTES)
                                                  .putInt(window.stream().mapToInt(java.util.Arrays::hashCode).reduce(17, (h, e) -> 31 * h + e))
                                                  .array());
        }
    }

    private static final class IntSerializer implements Serializer {
        @Override
        public byte[] encode(Object value) {
            return switch (value) {
                case IntOp.Add add -> ("Add:" + add.delta()).getBytes(StandardCharsets.UTF_8);
                case null, default -> String.valueOf(value).getBytes(StandardCharsets.UTF_8);
            };
        }

        @Override
        public <T> void write(ByteBuf byteBuf, T object) {
            throw new UnsupportedOperationException("not used by this test");
        }
    }

    private static final class IntDeserializer implements Deserializer {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T decode(byte[] bytes) {
            var text = new String(bytes, StandardCharsets.UTF_8);

            return text.startsWith("Add:")
                   ? (T) new IntOp.Add(Integer.parseInt(text.substring(4)))
                   : (T) Integer.valueOf(text);
        }

        @Override
        public <T> T read(ByteBuf byteBuf) {
            throw new UnsupportedOperationException("not used by this test");
        }
    }
}
