// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.engine.PartitionState.Follower;
import org.pragmatica.aether.stream.storage.StoredRecord;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart.partitionEpochStart;
import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue.partitionMetaValue;
import static org.pragmatica.aether.stream.engine.FollowerStep.followerStep;
import static org.pragmatica.aether.stream.engine.LocalLog.localLog;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ClosePartition.closePartition;
import static org.pragmatica.aether.stream.engine.PartitionEffect.FetchRange.fetchRange;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RefuseAppend.refuseAppend;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ReportCopyLost.reportCopyLost;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RestartLocal.restartLocal;
import static org.pragmatica.aether.stream.engine.PartitionEffect.SendReplicaAck.sendReplicaAck;
import static org.pragmatica.aether.stream.engine.PartitionEffect.StoreCopy.storeCopy;
import static org.pragmatica.aether.stream.engine.PartitionEffect.TruncateLocal.truncateLocal;
import static org.pragmatica.aether.stream.engine.PartitionEvent.AppendRequested.appendRequested;
import static org.pragmatica.aether.stream.engine.PartitionEvent.FenceProbed.fenceProbed;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LeaseExpired.leaseExpired;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LeaseRenewed.leaseRenewed;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LocalSyncDone.localSyncDone;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LogDamaged.logDamaged;
import static org.pragmatica.aether.stream.engine.PartitionEvent.MetaCommitted.metaCommitted;
import static org.pragmatica.aether.stream.engine.PartitionEvent.RangeFetched.rangeFetched;
import static org.pragmatica.aether.stream.engine.PartitionEvent.ReplicaAck.replicaAck;
import static org.pragmatica.aether.stream.engine.PartitionEvent.ReplicateAppend.replicateAppend;
import static org.pragmatica.aether.stream.engine.PartitionEvent.StreamTombstoned.streamTombstoned;
import static org.pragmatica.aether.stream.engine.PartitionEvent.Ticked.ticked;
import static org.pragmatica.aether.stream.engine.PartitionState.Closed.closed;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.Aligning.aligning;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.CatchingUp.catchingUp;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.InSync.inSync;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.Lost.lost;
import static org.pragmatica.aether.stream.engine.PartitionState.Unproven.unproven;
import static org.pragmatica.aether.stream.engine.StepResult.stepResult;
import static org.pragmatica.aether.stream.storage.StoredRecord.storedRecord;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// The follower's steps. `SELF` copies the log of `OWNER`. Epoch `OLD` wrote the offsets 0 to 3, `EPOCH` those from 4 on.
/// Every scenario begins with [FollowerStep#entered] and is driven by events in the order the executor and the owner produce them.
class FollowerStepTest {
    private static final StorageId SELF = storage(1);
    private static final StorageId OWNER = storage(2);
    private static final StorageId OTHER = storage(3);
    private static final StreamUid UID = StreamUid.streamUid(1, 1);
    private static final OwnerEpoch OLD = epoch(2);
    private static final OwnerEpoch EPOCH = epoch(3);
    private static final OwnerEpoch NEXT = epoch(4);
    private static final PartitionEpochStart OLD_START = partitionEpochStart(OLD, 0);
    private static final PartitionEpochStart START = partitionEpochStart(EPOCH, 4);
    private static final int PARTITION = 7;
    private static final long NOW = 1_000L;
    private static final long LAG_TIMEOUT = 30_000L;
    private static final long RETRY = LAG_TIMEOUT / 4;
    private static final long REVISION = 10L;
    private static final PartitionEngine ENGINE = PartitionEngine.partitionEngine(SELF, 0, LAG_TIMEOUT).unwrap();

    private static StorageId storage(int n) {
        return StorageId.storageId("00000000-0000-7000-8000-00000000000" + n).unwrap();
    }

    private static OwnerEpoch epoch(long seq) {
        return OwnerEpoch.ownerEpoch(1, seq).unwrap();
    }

    private static PartitionMetaValue meta(StorageId owner, OwnerEpoch epoch, long revision, List<PartitionEpochStart> starts, StorageId... isr) {
        return partitionMetaValue(owner, owner, epoch, Set.of(isr), Set.of(SELF, OWNER, OTHER), starts, none(), 2, revision);
    }

    private static PartitionMetaValue meta(long revision, StorageId... isr) {
        return meta(OWNER, EPOCH, revision, List.of(OLD_START, START), isr);
    }

    private static PartitionMetaValue member() {
        return meta(REVISION, OWNER, OTHER, SELF);
    }

    private static PartitionMetaValue outsider() {
        return meta(REVISION, OWNER, OTHER);
    }

    /// Written under `OLD` alone, durable and promised to its end.
    private static LocalLog oldLog(long high) {
        return localLog(0, high, high, high, List.of(OLD_START));
    }

    private static StepResult entered(PartitionMetaValue meta, LocalLog log) {
        return followerStep(SELF, RETRY).entered(UID, PARTITION, meta, log, NOW);
    }

    /// In-sync at the end of `OLD`: the owner answered the first fetch with nothing.
    private static PartitionState inSyncAtThree(PartitionMetaValue meta) {
        return run(entered(meta, oldLog(3)).state(), page(4, 3)).state();
    }

    private static StoredRecord record(long offset) {
        return storedRecord(offset, offset < 4 ? OLD : EPOCH, offset, new byte[]{(byte) offset});
    }

    private static List<StoredRecord> records(long first, long last) {
        return LongStream.rangeClosed(first, last).mapToObj(FollowerStepTest::record).toList();
    }

    private static Option<OwnerEpoch> epochAt(long offset) {
        return offset < 0 ? none() : some(record(offset).epoch());
    }

    private static PartitionEvent batch(long first, long last, long highWatermark) {
        return batchAt(first, last, highWatermark, NOW);
    }

    private static PartitionEvent batchAt(long first, long last, long highWatermark, long nowMs) {
        return replicateAppend(UID, EPOCH, OWNER, first - 1, epochAt(first - 1), records(first, last), highWatermark, nowMs);
    }

    /// The answer to the fetch from `from`, with no record.
    private static PartitionEvent page(long from, long highWatermark) {
        return rangeFetched(UID, EPOCH, OWNER, from, List.of(), highWatermark, NOW);
    }

    private static PartitionEvent page(long from, long first, long last, long highWatermark) {
        return rangeFetched(UID, EPOCH, OWNER, from, records(first, last), highWatermark, NOW);
    }

    private static PartitionEvent synced(long offset) {
        return localSyncDone(EPOCH, offset, NOW);
    }

    private static StepResult run(PartitionState state, PartitionEvent... events) {
        var result = stepResult(state, List.of());

        for (var event : events) {
            result = ENGINE.step(result.state(), event);
        }

        return result;
    }

    private static Follower followerIn(StepResult result) {
        assertThat(result.state()).isInstanceOf(Follower.class);

        return (Follower) result.state();
    }

    private static PartitionEffect ack(long offset) {
        return sendReplicaAck(EPOCH, OWNER, offset, offset);
    }

    private static PartitionEffect fetch(long from) {
        return fetchRange(EPOCH, OWNER, from);
    }

    private static PartitionEffect store(long first, long last) {
        return storeCopy(EPOCH, records(first, last));
    }

    private static void assertDropped(PartitionState state, PartitionEvent event) {
        assertThat(run(state, event)).isEqualTo(stepResult(state, List.of()));
    }

    @Nested
    class Align {
        /// The log is as long as the owner's, but its records 4 and 5 are of the old epoch. Its length must never be acked.
        @Test
        void entered_cutsTheOldTail_andAcksOnlyWhatReplacedIt() {
            var entered = entered(member(), oldLog(5));

            assertThat(entered.effects()).containsExactly(truncateLocal(4), fetch(4));
            assertThat(followerIn(entered).sync()).isEqualTo(catchingUp(3));

            var stored = run(entered.state(), page(4, 4, 5, 5));

            assertThat(stored.effects()).containsExactly(store(4, 5));
            assertThat(run(stored.state(), synced(5)).effects()).containsExactly(ack(5));
        }

        @Test
        void entered_cutsNothing_whenTheLogEndsWhereTheEpochBegan() {
            assertThat(entered(member(), oldLog(3)).effects()).containsExactly(fetch(4));
        }

        /// The storage reports records but not which epochs wrote them, so none of them may be acked.
        @Test
        void entered_cutsTheRecordsOfUnknownEpoch() {
            assertThat(entered(outsider(), localLog(0, 5, 5, 5, List.of())).effects()).containsExactly(truncateLocal(0), fetch(0));
        }

        @Test
        void entered_cutsTheRecordsNotYetDurable() {
            assertThat(entered(member(), localLog(0, 3, 1, 1, List.of(OLD_START))).effects()).containsExactly(truncateLocal(2), fetch(2));
        }

        @Test
        void step_storesFetchesAndAcksNothing_untilTheStartOfTheEpochIsApplied() {
            var early = entered(meta(OWNER, EPOCH, REVISION, List.of(OLD_START), OWNER, SELF), oldLog(5));

            assertThat(early.effects()).isEmpty();
            assertThat(followerIn(early).sync()).isEqualTo(aligning());

            for (var event : List.of(batch(6, 6, 5), batch(9, 9, 5), page(6, 6, 6, 5), page(6, 5), synced(5), ticked(NOW + RETRY))) {
                assertDropped(early.state(), event);
            }

            assertThat(run(early.state(), metaCommitted(meta(REVISION + 1, OWNER, SELF), NOW)).effects()).containsExactly(truncateLocal(4), fetch(4));
        }

        /// The new owner began at 5, so the acknowledged record 5 of `EPOCH` was never committed and goes.
        @Test
        void step_startsOver_whenAnotherOwnerIsCommitted() {
            var following = run(inSyncAtThree(member()), batch(4, 5, 5), synced(5)).state();
            var moved = meta(OTHER, NEXT, REVISION + 1, List.of(OLD_START, START, partitionEpochStart(NEXT, 5)), OTHER, SELF);
            var result = run(following, metaCommitted(moved, NOW));

            assertThat(result.effects()).containsExactly(truncateLocal(5), fetchRange(NEXT, OTHER, 5));
            assertThat(followerIn(result).leaderHighWatermark()).isEqualTo(-1);
            assertThat(followerIn(result).sync()).isEqualTo(catchingUp(4));
        }
    }

    @Nested
    class Append {
        @Test
        void step_storesTheBatch_andAcksItOnceDurable() {
            var stored = run(inSyncAtThree(member()), batch(4, 5, 3));

            assertThat(stored.effects()).containsExactly(store(4, 5));
            assertThat(run(stored.state(), synced(4)).effects()).containsExactly(ack(4));
            assertThat(run(stored.state(), synced(5)).effects()).containsExactly(ack(5));
        }

        @Test
        void step_storesOnlyTheRecordsItLacks() {
            var following = run(inSyncAtThree(member()), batch(4, 5, 3), synced(5)).state();

            assertThat(run(following, batch(4, 7, 3)).effects()).containsExactly(store(6, 7));
        }

        /// The owner repeats a batch when the ack did not arrive.
        @Test
        void step_repeatsTheAck_whenItHoldsTheWholeBatch() {
            var following = run(inSyncAtThree(member()), batch(4, 5, 3), synced(5)).state();

            assertThat(run(following, batch(4, 5, 3)).effects()).containsExactly(ack(5));
            assertThat(run(entered(member(), oldLog(3)).state(), batch(2, 3, 3)).effects()).isEmpty();
        }

        @Test
        void step_fetchesTheGapOnce_andAcksOnlyWhenItIsClosed() {
            var gap = run(inSyncAtThree(member()), batch(6, 6, 3));

            assertThat(gap.effects()).containsExactly(fetch(4));
            assertThat(followerIn(gap).sync()).isEqualTo(catchingUp(6));

            var wider = run(gap.state(), batch(7, 7, 3));

            assertThat(wider.effects()).isEmpty();
            assertThat(followerIn(wider).sync()).isEqualTo(catchingUp(7));

            var partly = run(wider.state(), page(4, 4, 6, 3), synced(6));

            assertThat(partly.effects()).containsExactly(fetch(7));
            assertThat(run(partly.state(), page(7, 7, 7, 3), synced(7)).effects()).containsExactly(ack(7));
        }

        /// The fetch asks for the record after the last durable one, so it waits for the sync of what is stored.
        @Test
        void step_fetchesTheGap_onlyAfterTheSyncOfTheRecordsBefore() {
            var gap = run(inSyncAtThree(member()), batch(4, 4, 3), batch(6, 6, 3));

            assertThat(gap.effects()).isEmpty();
            assertThat(run(gap.state(), synced(4)).effects()).containsExactly(fetch(5));
        }

        @Test
        void step_dropsABatch_thatIsNotOfThisLogEpochAndOwner() {
            var state = inSyncAtThree(member());

            assertDropped(state, replicateAppend(StreamUid.streamUid(1, 2), EPOCH, OWNER, 3, some(OLD), records(4, 4), 3, NOW));
            assertDropped(state, replicateAppend(UID, OLD, OWNER, 3, some(OLD), records(4, 4), 3, NOW));
            assertDropped(state, replicateAppend(UID, NEXT, OWNER, 3, some(OLD), records(4, 4), 3, NOW));
            assertDropped(state, replicateAppend(UID, EPOCH, OTHER, 3, some(OLD), records(4, 4), 3, NOW));
        }

        @Test
        void step_dropsABatch_thatDoesNotContinueTheLog() {
            var state = inSyncAtThree(member());

            assertDropped(state, replicateAppend(UID, EPOCH, OWNER, 3, some(EPOCH), records(4, 4), 3, NOW));
            assertDropped(state, replicateAppend(UID, EPOCH, OWNER, 3, none(), records(4, 4), 3, NOW));
            assertDropped(state, replicateAppend(UID, EPOCH, OWNER, 3, some(OLD), records(5, 5), 3, NOW));
            assertDropped(state, replicateAppend(UID, EPOCH, OWNER, 3, some(OLD), List.of(record(4), record(6)), 3, NOW));
            assertDropped(state, replicateAppend(UID, EPOCH, OWNER, 3, some(OLD), List.of(storedRecord(4, OLD, 4, new byte[]{4})), 3, NOW));
            assertDropped(state, replicateAppend(UID, EPOCH, OWNER, 3, some(OLD), List.of(), 3, NOW));
        }

        /// After a restart at 10 the log holds nothing, but knows the epoch of record 9: the batch that begins at 10 continues it.
        @Test
        void step_continuesARestartedLog_atItsLowEndOnly() {
            var restarted = run(entered(outsider(), oldLog(3)).state(), page(4, 10, 11, 9)).state();

            assertDropped(restarted, batch(9, 10, 9));
            assertThat(run(restarted, batch(10, 10, 9)).effects()).containsExactly(store(10, 10));
        }
    }

    @Nested
    class Sync {
        /// Records 4 and 5 of the old epoch were cut on entry. Their sync ends late, when other records have their offsets.
        @Test
        void step_countsNoSyncOfAnotherEpoch() {
            var stored = run(entered(member(), localLog(0, 5, 3, 3, List.of(OLD_START))).state(), page(4, 4, 5, 5)).state();

            assertDropped(stored, localSyncDone(OLD, 5, NOW));
            assertThat(run(stored, synced(5)).effects()).containsExactly(ack(5));
        }

        @Test
        void step_doesNotAck_belowTheHighWatermarkOfTheOwner() {
            var stored = run(entered(member(), oldLog(3)).state(), page(4, 4, 5, 8)).state();
            var next = run(stored, synced(5));

            assertThat(next.effects()).containsExactly(fetch(6));
            assertThat(run(next.state(), page(6, 6, 8, 8), synced(8)).effects()).containsExactly(ack(8));
        }

        /// The owner has not answered yet, so whether the log is complete is not known.
        @Test
        void step_doesNotAck_whileTheFirstFetchIsOpen() {
            assertThat(run(entered(member(), oldLog(3)).state(), synced(3)).effects()).isEmpty();
        }

        @Test
        void step_remembersWhatItAcked() {
            assertThat(followerIn(run(inSyncAtThree(member()), batch(4, 5, 3), synced(5))).log().promisedOffset()).isEqualTo(5);
        }
    }

    @Nested
    class Fetch {
        @Test
        void step_acks_whenTheOwnerHasNothingMore() {
            var result = run(entered(member(), oldLog(3)).state(), page(4, 3));

            assertThat(result.effects()).containsExactly(ack(3));
            assertThat(followerIn(result).sync()).isEqualTo(inSync());
            assertThat(followerIn(result).openFetch()).isEqualTo(none());
        }

        @Test
        void step_dropsAPage_itDidNotAskFor() {
            var state = entered(outsider(), oldLog(3)).state();

            assertDropped(state, page(5, 4, 5, 5));
            assertDropped(state, page(3, 4, 5, 5));
            assertDropped(state, rangeFetched(StreamUid.streamUid(1, 2), EPOCH, OWNER, 4, records(4, 4), 4, NOW));
            assertDropped(state, rangeFetched(UID, OLD, OWNER, 4, records(4, 4), 4, NOW));
            assertDropped(state, rangeFetched(UID, EPOCH, OTHER, 4, records(4, 4), 4, NOW));
            assertDropped(inSyncAtThree(outsider()), page(4, 4, 4, 4));
        }

        /// The page answers the open fetch but has a hole, or begins below it. The fetch stays open and the tick repeats it.
        @Test
        void step_dropsAPage_thatDoesNotContinueTheLog() {
            var state = entered(outsider(), oldLog(3)).state();

            assertDropped(state, rangeFetched(UID, EPOCH, OWNER, 4, List.of(record(4), record(6)), 6, NOW));
            assertDropped(state, page(4, 3, 4, 4));
            assertThat(run(state, ticked(NOW + RETRY)).effects()).containsExactly(fetch(4));
        }

        @Test
        void step_restartsAtTheFirstRecordTheOwnerHolds_whenTheRecordsBeforeAreReclaimed() {
            var result = run(entered(outsider(), oldLog(3)).state(), page(4, 10, 11, 9));

            assertThat(result.effects()).containsExactly(restartLocal(10, some(EPOCH)), fetch(10));
            assertThat(followerIn(result).log()).isEqualTo(localLog(10, 9, 9, 3, List.of(OLD_START, START)));
            assertThat(run(result.state(), page(10, 10, 11, 9), synced(11)).effects()).containsExactly(ack(11));
        }

        @Test
        void step_restartsAfterTheHighWatermark_whenTheOwnerReclaimedEveryRecord() {
            assertThat(run(entered(outsider(), oldLog(3)).state(), page(4, 12)).effects()).containsExactly(restartLocal(13, some(EPOCH)), fetch(13));
        }

        /// The first answer came twice, the second one after the copy went on. Read as an answer to the next fetch it would drop the log.
        @Test
        void step_neverRestarts_onALatePage() {
            var restarted = run(entered(outsider(), oldLog(3)).state(), page(4, 10, 11, 9)).state();
            var further = run(restarted, page(10, 10, 11, 9), synced(11)).state();

            assertDropped(restarted, page(4, 12));
            assertDropped(further, page(4, 20, 21, 20));
        }

        /// The owner answered while its log ended at 3, then appended 4 to 6. The empty page is older than the batch that named 5.
        @Test
        void step_readsAnEmptyPage_againstItsOwnHighWatermark() {
            var gap = run(entered(member(), oldLog(3)).state(), batch(6, 6, 5)).state();
            var result = run(gap, page(4, 3));

            assertThat(result.effects()).containsExactly(fetch(4));
            assertThat(followerIn(result).sync()).isEqualTo(catchingUp(6));
        }

        @Test
        void step_neverRestartsAMember_butReportsItLost() {
            var result = run(entered(member(), oldLog(3)).state(), page(4, 10, 11, 9));

            assertThat(result.effects()).containsExactly(reportCopyLost(SELF));
            assertThat(followerIn(result).sync()).isEqualTo(lost());
        }
    }

    @Nested
    class LostCopy {
        private static PartitionState lostMember() {
            return run(inSyncAtThree(member()), logDamaged(NOW)).state();
        }

        @Test
        void step_reportsADamagedMember_andStaysSilent() {
            assertThat(run(inSyncAtThree(member()), logDamaged(NOW)).effects()).containsExactly(reportCopyLost(SELF));

            for (var event : List.of(batch(4, 4, 3), batch(6, 6, 3), page(4, 3), synced(3), logDamaged(NOW), ticked(NOW + RETRY - 1))) {
                assertDropped(lostMember(), event);
            }

            assertThat(run(lostMember(), ticked(NOW + RETRY)).effects()).containsExactly(reportCopyLost(SELF));
        }

        /// The discard of a lost copy is not built: after its removal it still only reports itself, which can remove no one any more.
        @Test
        void step_keepsALostCopyLost_afterItsRemovalIsApplied() {
            var removal = meta(REVISION + 2, OWNER, OTHER);
            var stillMember = run(lostMember(), metaCommitted(meta(REVISION + 1, OWNER, SELF), NOW));
            var removed = run(stillMember.state(), metaCommitted(removal, NOW));

            assertThat(stillMember.effects()).isEmpty();
            assertThat(followerIn(stillMember).sync()).isEqualTo(lost());
            assertThat(removed.effects()).isEmpty();
            assertThat(followerIn(removed).sync()).isEqualTo(lost());
            assertThat(followerIn(removed).meta()).isEqualTo(removal);
            assertThat(followerIn(removed).log()).isEqualTo(followerIn(stillMember).log());
            assertThat(run(removed.state(), ticked(NOW + RETRY)).effects()).containsExactly(reportCopyLost(SELF));
        }

        /// Entered again under the new epoch it would copy and ack on top of a damaged log.
        @Test
        void step_staysLost_underALaterEpoch() {
            var starts = List.of(OLD_START, START, partitionEpochStart(NEXT, 4));

            for (var later : List.of(meta(OTHER, NEXT, REVISION + 1, starts, OTHER, SELF), meta(OTHER, NEXT, REVISION + 1, starts, OTHER, OWNER))) {
                var result = run(lostMember(), metaCommitted(later, NOW));

                assertThat(result.effects()).isEmpty();
                assertThat(followerIn(result).sync()).isEqualTo(lost());
            }
        }

        @Test
        void step_closesALostCopy_whenThePlacementNoLongerNamesIt() {
            var elsewhere = partitionMetaValue(OWNER, OWNER, EPOCH, Set.of(OWNER, OTHER), Set.of(OWNER, OTHER), List.of(OLD_START, START), none(), 2, REVISION + 1);

            assertThat(run(lostMember(), metaCommitted(elsewhere, NOW))).isEqualTo(stepResult(closed(UID, PARTITION), List.of(closePartition())));
        }

        @Test
        void step_staysLost_whenItIsAppointedOwner() {
            var appointed = meta(SELF, NEXT, REVISION + 1, List.of(OLD_START, START), SELF, OTHER);
            var result = run(lostMember(), metaCommitted(appointed, NOW));

            assertThat(result.effects()).isEmpty();
            assertThat(followerIn(result).sync()).isEqualTo(lost());
        }

        /// The applied metadata may be older than a committed expand that names this copy, so its log is kept.
        @Test
        void step_reportsADamagedCopy_outsideTheInSyncSet() {
            var before = inSyncAtThree(outsider());
            var result = run(before, logDamaged(NOW));

            assertThat(result.effects()).containsExactly(reportCopyLost(SELF));
            assertThat(followerIn(result).sync()).isEqualTo(lost());
            assertThat(followerIn(result).log()).isEqualTo(((Follower) before).log());
        }

        /// The copy promised 5 and was refilled to 3 from an owner that holds no more.
        private static StepResult refilledToThree(List<PartitionEpochStart> history) {
            return run(entered(outsider(), localLog(0, -1, -1, 5, history)).state(), page(0, 0, 3, 3), synced(3));
        }

        /// The executor stores the promise the ack carries. After a restart it is all that tells the copy that it lacks 4 and 5.
        @Test
        void step_acksWithItsWholePromise_andARestartFindsTheLoss() {
            var history = List.of(OLD_START, START);
            var refilled = refilledToThree(history);

            assertThat(refilled.effects()).containsExactly(sendReplicaAck(EPOCH, OWNER, 3, 5));

            var stored = ((PartitionEffect.SendReplicaAck) refilled.effects().getFirst()).promisedOffset();
            var restarted = entered(meta(REVISION + 1, OWNER, OTHER, SELF), localLog(0, 3, 3, stored, history));

            assertThat(restarted.effects()).containsExactly(reportCopyLost(SELF));
        }

        /// The promise on 4 and 5 was given under the old epoch, and the kept history says so.
        @Test
        void step_isNotLost_whenALaterEpochReplacedWhatItPromised() {
            var refilled = refilledToThree(List.of(OLD_START));
            var result = run(refilled.state(), metaCommitted(meta(REVISION + 1, OWNER, OTHER, SELF), NOW));

            assertThat(refilled.effects()).containsExactly(ack(3));
            assertThat(result.effects()).isEmpty();
            assertThat(followerIn(result).sync()).isEqualTo(inSync());
        }

        @Test
        void step_isLost_whenItIsAppointedOwnerBelowItsPromise() {
            var appointed = meta(SELF, NEXT, REVISION + 1, List.of(OLD_START, START), SELF, OTHER);
            var result = run(refilledToThree(List.of(OLD_START, START)).state(), metaCommitted(appointed, NOW));

            assertThat(result.effects()).containsExactly(reportCopyLost(SELF));
            assertThat(followerIn(result).sync()).isEqualTo(lost());
        }

        /// The promotion that commits the start of the epoch may wait until this copy is removed, so the report does not wait for the start.
        @Test
        void entered_reportsAMemberBelowItsPromise_whileTheStartOfTheEpochIsNotApplied() {
            var early = entered(meta(OWNER, EPOCH, REVISION, List.of(OLD_START), OWNER, SELF), localLog(0, 1, 1, 3, List.of(OLD_START)));

            assertThat(early.effects()).containsExactly(reportCopyLost(SELF));
            assertThat(followerIn(early).sync()).isEqualTo(lost());
        }

        @Test
        void entered_reportsAMemberWithRecordsOfUnknownEpoch() {
            assertThat(entered(member(), localLog(0, 5, 5, 5, List.of())).effects()).containsExactly(reportCopyLost(SELF));
        }

        /// The copy acked up to 5, was discarded, and the expand proposed on that ack commits before the copy is back at 5.
        @Test
        void step_isLost_whenItsExpandCommitsBelowItsPromise() {
            var rebuilt = entered(outsider(), localLog(0, -1, -1, 5, List.of())).state();
            var result = run(rebuilt, metaCommitted(meta(REVISION + 1, OWNER, OTHER, SELF), NOW));

            assertThat(result.effects()).containsExactly(reportCopyLost(SELF));
            assertThat(followerIn(result).sync()).isEqualTo(lost());
        }

        @Test
        void step_isNotLost_whenItsExpandCommitsAtItsPromise() {
            var result = run(inSyncAtThree(outsider()), metaCommitted(meta(REVISION + 1, OWNER, OTHER, SELF), NOW));

            assertThat(result.effects()).isEmpty();
            assertThat(followerIn(result).sync()).isEqualTo(inSync());
        }

        /// Nothing is cut: the log is what is left to look at until the removal is applied.
        @Test
        void entered_reportsAMemberBelowItsPromise() {
            assertThat(entered(member(), localLog(0, 2, 1, 3, List.of(OLD_START))).effects()).containsExactly(reportCopyLost(SELF));
        }

        /// The promise covered records 4 and 5 of the old epoch, which were never committed.
        @Test
        void entered_countsNoPromiseOnRecordsAnotherEpochReplaced() {
            assertThat(entered(member(), localLog(0, 3, 3, 5, List.of(OLD_START))).effects()).containsExactly(fetch(4));
        }
    }

    @Nested
    class Tick {
        @Test
        void step_repeatsAnUnansweredFetch() {
            var state = entered(member(), oldLog(3)).state();

            assertDropped(state, ticked(NOW + RETRY - 1));
            assertThat(run(state, ticked(NOW + RETRY)).effects()).containsExactly(fetch(4));
            assertThat(run(state, ticked(NOW + RETRY), ticked(NOW + RETRY + 1)).effects()).isEmpty();
        }

        /// The last batch was lost and no other follows it, so only a question finds it.
        @Test
        void step_asksWhileInSync_andGoesOnAcking() {
            var asked = run(inSyncAtThree(member()), ticked(NOW + RETRY));

            assertThat(asked.effects()).containsExactly(fetch(4));
            assertThat(run(asked.state(), page(4, 4, 4, 3), synced(4)).effects()).containsExactly(ack(4));
        }

        @Test
        void step_asksNothing_whileARecordIsNotDurable() {
            assertDropped(run(inSyncAtThree(member()), batch(4, 4, 3)).state(), ticked(NOW + RETRY));
        }

        /// The fetch was lost while the owner keeps sending. Batches that cannot be stored are no progress.
        @Test
        void step_isNotPutOffByBatchesBeyondTheGap() {
            var gap = run(inSyncAtThree(member()), batch(6, 6, 3), batchAt(7, 7, 3, NOW + RETRY - 1)).state();

            assertThat(run(gap, ticked(NOW + RETRY)).effects()).containsExactly(fetch(4));
        }
    }

    @Nested
    class Leaving {
        @Test
        void step_changesNothing_whenTheRevisionIsNotNewer() {
            var moved = meta(OTHER, NEXT, REVISION, List.of(OLD_START, START, partitionEpochStart(NEXT, 4)), OTHER, SELF);

            assertDropped(inSyncAtThree(member()), metaCommitted(moved, NOW));
        }

        @Test
        void step_becomesUnproven_whenItIsAppointedOwner() {
            var appointed = meta(SELF, NEXT, REVISION + 1, List.of(OLD_START, START), SELF, OTHER);

            assertThat(run(inSyncAtThree(member()), metaCommitted(appointed, NOW))).isEqualTo(stepResult(unproven(UID, PARTITION, some(appointed)),
                                                                                                       List.of()));
        }

        @Test
        void step_closes_whenThePlacementNoLongerNamesIt() {
            var elsewhere = partitionMetaValue(OWNER, OWNER, EPOCH, Set.of(OWNER, OTHER), Set.of(OWNER, OTHER), List.of(OLD_START, START), none(), 2, REVISION + 1);

            assertThat(run(inSyncAtThree(outsider()), metaCommitted(elsewhere, NOW))).isEqualTo(stepResult(closed(UID, PARTITION),
                                                                                                          List.of(closePartition())));
        }

        /// It left the replicas first and is a member until the in-sync set drops it: the owner still counts on its acks.
        @Test
        void step_staysAMember_whileTheInSyncSetNamesIt() {
            var leaving = partitionMetaValue(OWNER, OWNER, EPOCH, Set.of(OWNER, SELF), Set.of(OWNER, OTHER), List.of(OLD_START, START), none(), 2, REVISION + 1);
            var result = run(inSyncAtThree(member()), metaCommitted(leaving, NOW), batch(4, 4, 3), synced(4));

            assertThat(result.effects()).containsExactly(ack(4));
        }

        @Test
        void step_closes_whenTheStreamIsTombstoned() {
            assertThat(run(inSyncAtThree(member()), streamTombstoned(NOW))).isEqualTo(stepResult(closed(UID, PARTITION), List.of(closePartition())));
        }

        @Test
        void step_refusesAClientAppend() {
            var state = inSyncAtThree(member());

            assertThat(run(state, appendRequested(42L, List.of(), 50_000L, NOW))).isEqualTo(stepResult(state,
                                                                                                       List.of(refuseAppend(42L, AppendRefusal.NOT_OWNER))));
        }

        @Test
        void step_dropsWhatIsMeantForAnOwnerOrACandidate() {
            for (var event : List.of(replicaAck(UID, EPOCH, OTHER, 3, NOW), leaseRenewed(9_000L, NOW), leaseExpired(NOW), fenceProbed(UID, NEXT, OTHER, NOW))) {
                assertDropped(inSyncAtThree(member()), event);
            }
        }
    }
}
