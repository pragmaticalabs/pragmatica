// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.engine.PartitionState.Owner;
import org.pragmatica.aether.stream.storage.RawRecord;
import org.pragmatica.aether.stream.storage.StoredRecord;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart.partitionEpochStart;
import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue.partitionMetaValue;
import static org.pragmatica.aether.stream.engine.AckResolution.NotOwner.notOwner;
import static org.pragmatica.aether.stream.engine.AckResolution.OutcomeUnknown.outcomeUnknown;
import static org.pragmatica.aether.stream.engine.AckResolution.Published.published;
import static org.pragmatica.aether.stream.engine.PartitionEffect.AppendLocal.appendLocal;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ClosePartition.closePartition;
import static org.pragmatica.aether.stream.engine.PartitionEffect.CompleteAppends.completeAppends;
import static org.pragmatica.aether.stream.engine.PartitionEffect.EmitReplicateBatch.emitReplicateBatch;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ProposeMeta.proposeMeta;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RefuseAppend.refuseAppend;
import static org.pragmatica.aether.stream.engine.PartitionEvent.AppendRequested.appendRequested;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LeaseExpired.leaseExpired;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LeaseRenewed.leaseRenewed;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LocalSyncDone.localSyncDone;
import static org.pragmatica.aether.stream.engine.PartitionEvent.MetaCommitted.metaCommitted;
import static org.pragmatica.aether.stream.engine.PartitionEvent.ReplicaAck.replicaAck;
import static org.pragmatica.aether.stream.engine.PartitionEvent.StreamTombstoned.streamTombstoned;
import static org.pragmatica.aether.stream.engine.PartitionEvent.Ticked.ticked;
import static org.pragmatica.aether.stream.engine.PartitionState.Closed.closed;
import static org.pragmatica.aether.stream.engine.PartitionState.Unproven.unproven;
import static org.pragmatica.aether.stream.engine.ReplicaProgress.replicaProgress;
import static org.pragmatica.aether.stream.storage.RawRecord.rawRecord;
import static org.pragmatica.aether.stream.storage.StoredRecord.storedRecord;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// The owner's steps (streams spec 5.1). `SELF` owns the partition; every scenario starts from an empty log and is driven by events alone, in
/// the order the executor produces them: the append, then syncs and acks in either order.
class PartitionEngineTest {
    private static final StorageId SELF = storage(1);
    private static final StorageId B = storage(2);
    private static final StorageId C = storage(3);
    private static final StorageId STRANGER = storage(9);
    private static final StreamUid UID = StreamUid.streamUid(1, 1);
    private static final StreamUid OTHER_LIFE = StreamUid.streamUid(1, 2);
    private static final OwnerEpoch EPOCH = epoch(3);
    private static final int PARTITION = 7;
    private static final long NOW = 1_000L;
    private static final long DEADLINE = 50_000L;
    private static final long MARGIN = 2_500L;
    private static final long LEASE_END = 9_000L;
    private static final long LAPSED = LEASE_END - MARGIN;
    private static final long LAG_TIMEOUT = 30_000L;
    private static final long LAGGED = NOW + LAG_TIMEOUT;
    private static final long REVISION = 10L;
    private static final long REQUEST = 42L;
    private static final PartitionEngine ENGINE = PartitionEngine.partitionEngine(SELF, MARGIN, LAG_TIMEOUT).unwrap();

    private static StorageId storage(int n) {
        return StorageId.storageId("00000000-0000-7000-8000-00000000000" + n).unwrap();
    }

    private static OwnerEpoch epoch(long seq) {
        return OwnerEpoch.ownerEpoch(1, seq).unwrap();
    }

    private static PartitionMetaValue meta(StorageId owner, OwnerEpoch epoch, long revision, int cf, StorageId... isr) {
        return partitionMetaValue(owner, owner, epoch, Set.of(isr), Set.of(SELF, B, C), List.of(start(EPOCH, 0)), none(), cf, revision);
    }

    private static PartitionMetaValue meta(int cf, StorageId... isr) {
        return meta(SELF, EPOCH, REVISION, cf, isr);
    }

    private static PartitionMetaValue nextMeta(int cf, StorageId... isr) {
        return meta(SELF, EPOCH, REVISION + 1, cf, isr);
    }

    private static PartitionEpochStart start(OwnerEpoch epoch, long offset) {
        return partitionEpochStart(epoch, offset);
    }

    private static Owner owner(PartitionMetaValue meta) {
        return owner(meta, -1, none());
    }

    private static Owner owner(PartitionMetaValue meta, long highOffset, Option<OwnerEpoch> fencedAt) {
        return Owner.owner(UID, PARTITION, meta, Map.of(), highOffset, highOffset, highOffset, LEASE_END, fencedAt, AckTracker.ackTracker(), Map.of());
    }

    private static PartitionEvent append(int records) {
        return appendRequested(REQUEST, raw(records), DEADLINE, NOW);
    }

    private static List<RawRecord> raw(int records) {
        return IntStream.range(0, records).mapToObj(n -> rawRecord(n, new byte[]{(byte) n})).toList();
    }

    private static StoredRecord stored(long offset, int n) {
        return storedRecord(offset, EPOCH, n, new byte[]{(byte) n});
    }

    private static PartitionEvent synced(long offset) {
        return localSyncDone(EPOCH, offset, NOW);
    }

    private static PartitionEvent acked(StorageId from, long offset) {
        return replicaAck(UID, EPOCH, from, offset, NOW);
    }

    private static PartitionEvent committed(PartitionMetaValue meta) {
        return metaCommitted(meta, NOW);
    }

    private static StepResult run(PartitionState state, PartitionEvent... events) {
        var result = StepResult.stepResult(state, List.of());

        for (var event : events) {
            result = ENGINE.step(result.state(), event);
        }

        return result;
    }

    private static Owner ownerIn(StepResult result) {
        assertThat(result.state()).isInstanceOf(Owner.class);

        return (Owner) result.state();
    }

    private static PartitionEffect completed(AckResolution... resolutions) {
        return completeAppends(List.of(resolutions));
    }

    private static void assertParked(StepResult result, long... offsets) {
        assertThat(result.effects()).noneMatch(PartitionEffect.CompleteAppends.class::isInstance);
        assertThat(ownerIn(result).acks().waiters().stream().mapToLong(AckWaiter::offset)).containsExactly(box(offsets));
    }

    private static Long[] box(long... offsets) {
        return Arrays.stream(offsets).boxed().toArray(Long[]::new);
    }

    @Test
    void partitionEngine_refusesANegativeLeaseMargin() {
        assertThat(PartitionEngine.partitionEngine(SELF, -1, LAG_TIMEOUT).isFailure()).isTrue();
    }

    /// With no timeout every replica would be lagging at the first tick after an append.
    @Test
    void partitionEngine_refusesALagTimeoutThatIsNotPositive() {
        assertThat(PartitionEngine.partitionEngine(SELF, MARGIN, 0).isFailure()).isTrue();
        assertThat(PartitionEngine.partitionEngine(SELF, MARGIN, -1).isFailure()).isTrue();
        assertThat(PartitionEngine.partitionEngine(SELF, MARGIN, 1).isSuccess()).isTrue();
    }

    @Nested
    class Append {
        @Test
        void step_appendsAndReplicatesFromTheStartOfTheLog_whenTheLogIsEmpty() {
            var result = run(owner(meta(2, SELF, B)), append(2));

            assertThat(result.effects()).containsExactly(appendLocal(REQUEST, EPOCH, 0, raw(2)),
                                                         emitReplicateBatch(EPOCH, Set.of(B), -1, none(), List.of(stored(0, 0), stored(1, 1)), -1));
            assertParked(result, 0, 1);
            assertThat(ownerIn(result).highOffset()).isEqualTo(1);
            assertThat(ownerIn(result).durableOffset()).isEqualTo(-1);
        }

        /// The record before the batch was written by the epoch whose start is the last one at or below it, not by the owner's own epoch.
        @Test
        void step_namesTheEpochOfTheRecordBeforeTheBatch() {
            var lineage = List.of(start(epoch(1), 0), start(epoch(2), 5), start(EPOCH, 8));
            var meta = partitionMetaValue(SELF, SELF, EPOCH, Set.of(SELF, B), Set.of(SELF, B, C), lineage, none(), 2, REVISION);

            assertThat(prevEpochAfter(meta, 4)).isEqualTo(some(epoch(1)));
            assertThat(prevEpochAfter(meta, 5)).isEqualTo(some(epoch(2)));
            assertThat(prevEpochAfter(meta, 7)).isEqualTo(some(epoch(2)));
            assertThat(prevEpochAfter(meta, 8)).isEqualTo(some(EPOCH));
        }

        private static Option<OwnerEpoch> prevEpochAfter(PartitionMetaValue meta, long highOffset) {
            var effects = run(owner(meta, highOffset, none()), append(1)).effects();

            assertThat(effects).hasSize(2);
            assertThat(effects.getLast()).isInstanceOf(PartitionEffect.EmitReplicateBatch.class);

            return ((PartitionEffect.EmitReplicateBatch) effects.getLast()).prevEpoch();
        }

        @Test
        void step_replicatesToAReplicaBeingAdded_andWaitsForIt() {
            var state = owner(meta(1, SELF));
            var adding = Owner.owner(UID, PARTITION, state.meta(), Map.of(), -1, -1, -1, LEASE_END, none(), AckTracker.ackTracker().beginExpand(C, -1), Map.of());
            var result = run(adding, append(1));

            assertThat(result.effects()).contains(emitReplicateBatch(EPOCH, Set.of(C), -1, none(), List.of(stored(0, 0)), -1));
            assertParked(run(result.state(), synced(0)), 0);
            assertThat(run(result.state(), synced(0), acked(C, 0)).effects()).contains(completed(published(0)));
        }

        @Test
        void step_sendsNoBatch_whenTheOwnerIsAlone() {
            assertThat(run(owner(meta(1, SELF)), append(1)).effects()).containsExactly(appendLocal(REQUEST, EPOCH, 0, raw(1)));
        }

        @Test
        void step_refusesAndWritesNothing_whenNotAdmitted() {
            var held = owner(meta(2, SELF, B));

            assertRefused(held, append(0), AppendRefusal.NO_RECORDS);
            assertRefused(owner(meta(2, SELF, B), -1, some(epoch(4))), append(1), AppendRefusal.FENCED);
            assertRefused(held, appendRequested(REQUEST, raw(1), DEADLINE, LAPSED), AppendRefusal.LEASE_NOT_HELD);
            assertRefused(owner(meta(2, SELF)), append(1), AppendRefusal.ISR_BELOW_CF);
        }

        private static void assertRefused(Owner owner, PartitionEvent request, AppendRefusal reason) {
            var result = run(owner, request);

            assertThat(result.effects()).containsExactly(refuseAppend(REQUEST, reason));
            assertThat(result.state()).isEqualTo(owner);
        }
    }

    @Nested
    class Publish {
        @Test
        void step_publishes_onlyOnceTheOwnerAndEveryInSyncMemberHoldTheRecord() {
            var appended = run(owner(meta(2, SELF, B, C)), append(1)).state();

            assertParked(run(appended, synced(0), acked(B, 0)), 0);
            assertParked(run(appended, acked(B, 0), acked(C, 0)), 0);

            var syncedLast = run(appended, acked(B, 0), acked(C, 0), synced(0));
            var ackedLast = run(appended, synced(0), acked(B, 0), acked(C, 0));

            assertThat(syncedLast.effects()).containsExactly(completed(published(0)));
            assertThat(ackedLast.effects()).containsExactly(completed(published(0)));
            assertThat(ownerIn(ackedLast).highWatermark()).isZero();
        }

        @Test
        void step_publishesTheAckedPrefix() {
            var result = run(owner(meta(2, SELF, B)), append(3), synced(2), acked(B, 1));

            assertThat(result.effects()).containsExactly(completed(published(0), published(1)));
            assertThat(ownerIn(result).highWatermark()).isEqualTo(1);
            assertThat(ownerIn(result).acks().waiters()).hasSize(1);
        }

        /// At `cf` 1 the other in-sync member still counts: a later raise of `cf` relies on its copy.
        @Test
        void step_waitsForTheOtherInSyncMember_forCfOne() {
            var alone = run(owner(meta(1, SELF, B)), append(1), synced(0));

            assertParked(alone, 0);
            assertThat(run(alone.state(), acked(B, 0)).effects()).containsExactly(completed(published(0)));
        }

        /// An empty log reads -1. A sync that reports it must not make offset 0, the first record, durable.
        @Test
        void step_publishesNothing_whenTheSyncReportsAnEmptyLog() {
            var result = run(owner(meta(1, SELF)), synced(-1), append(1), synced(-1));

            assertParked(result, 0);
            assertThat(ownerIn(result).durableOffset()).isEqualTo(-1);
            assertThat(run(result.state(), synced(0)).effects()).containsExactly(completed(published(0)));
        }

        /// A report past the end of the log, or one that arrives late, never moves the durable offset past a record or back.
        @Test
        void step_keepsTheDurableOffsetWithinTheLog() {
            var tooHigh = run(owner(meta(1, SELF)), append(1), synced(5));

            assertThat(ownerIn(tooHigh).durableOffset()).isZero();
            assertParked(run(tooHigh.state(), append(1)), 1);
            assertThat(ownerIn(run(tooHigh.state(), synced(-1))).durableOffset()).isZero();
        }

        /// A sync of the last epoch that ends late names records the log held then. The same offsets may hold other records now, not durable yet.
        @Test
        void step_countsNoSyncOfAnotherEpoch() {
            var parked = run(owner(meta(1, SELF)), append(1)).state();

            assertThat(run(parked, localSyncDone(epoch(2), 0, NOW))).isEqualTo(StepResult.stepResult(parked, List.of()));
            assertThat(run(parked, localSyncDone(epoch(4), 0, NOW))).isEqualTo(StepResult.stepResult(parked, List.of()));
            assertThat(run(parked, synced(0)).effects()).containsExactly(completed(published(0)));
        }

        @Test
        void step_staysParked_whenTheLeaseLapsedBetweenTheLastAckAndTheSync() {
            var acked = run(owner(meta(2, SELF, B)), append(1), acked(B, 0)).state();
            var lapsed = run(acked, localSyncDone(EPOCH, 0, LAPSED));

            assertParked(lapsed, 0);
            assertThat(ownerIn(lapsed).highWatermark()).isEqualTo(-1);
        }

        @Test
        void step_staysParked_whenFencedAtAHigherEpoch() {
            var parked = ownerIn(run(owner(meta(2, SELF, B)), append(1), synced(0)));
            var fenced = Owner.owner(UID, PARTITION, parked.meta(), parked.followers(), 0, 0, -1, LEASE_END, some(epoch(4)), parked.acks(), Map.of());

            assertParked(run(fenced, acked(B, 0)), 0);
        }

        @Test
        void step_ignoresAnAckThatIsNotOfThisLogAndTenure() {
            var parked = run(owner(meta(2, SELF, B)), append(1), synced(0)).state();

            assertIgnored(parked, replicaAck(OTHER_LIFE, EPOCH, B, 0, NOW));
            assertIgnored(parked, replicaAck(UID, epoch(2), B, 0, NOW));
            assertIgnored(parked, replicaAck(UID, epoch(4), B, 0, NOW));
            assertIgnored(parked, acked(STRANGER, 0));
            assertIgnored(parked, acked(SELF, 0));
            assertIgnored(parked, acked(B, 1));
        }

        private static void assertIgnored(PartitionState state, PartitionEvent event) {
            var result = run(state, event);

            assertThat(result.effects()).isEmpty();
            assertThat(result.state()).isEqualTo(state);
        }

        @Test
        void step_recordsTheFurthestAckAndWhenItAdvanced() {
            var state = run(owner(meta(2, SELF, B, C)), append(2)).state();
            var result = run(state, acked(B, 1), replicaAck(UID, EPOCH, B, 0, NOW + 5), replicaAck(UID, EPOCH, B, 1, NOW + 6));

            assertThat(ownerIn(result).followers()).isEqualTo(Map.of(B, replicaProgress(1, NOW), C, replicaProgress(-1, NOW)));
        }
    }

    @Nested
    class AppliedMetadata {
        /// The acks are complete and only the owner's own sync is missing when the removal of B leaves one member against a `cf` of two.
        @Test
        void step_endsParkedAppendsUnknown_whenTheInSyncSetDropsBelowCf() {
            var acked = run(owner(meta(2, SELF, B)), append(1), acked(B, 0)).state();
            var dropped = run(acked, committed(nextMeta(2, SELF)));

            assertThat(dropped.effects()).containsExactly(completed(outcomeUnknown(0)));
            assertThat(ownerIn(dropped).highWatermark()).isEqualTo(-1);
            assertThat(run(dropped.state(), synced(0)).effects()).isEmpty();
        }

        @Test
        void step_publishesInTheSameStep_whenTheRemovedMemberWasTheOnlyOneMissing() {
            var waiting = run(owner(meta(2, SELF, B, C)), append(1), synced(0), acked(B, 0)).state();

            assertThat(run(waiting, committed(nextMeta(2, SELF, B))).effects()).containsExactly(completed(published(0)));
        }

        /// A raise finds the record parked on B, exactly as it was before: neither published by the raise nor counted without B.
        @Test
        void step_keepsAnAppendParkedOnTheOtherMember_whenCfIsRaised() {
            var raised = run(owner(meta(1, SELF, B)), append(1), synced(0), committed(nextMeta(2, SELF, B)));

            assertParked(raised, 0);
            assertThat(ownerIn(raised).meta().cf()).isEqualTo(2);
            assertThat(run(raised.state(), acked(B, 0)).effects()).containsExactly(completed(published(0)));
        }

        /// What was published before the raise is held by every member the raise counts.
        @Test
        void step_publishedNothingTheOtherMemberLacks_whenCfIsRaised() {
            var raised = ownerIn(run(owner(meta(1, SELF, B)), append(3), synced(2), acked(B, 1), committed(nextMeta(2, SELF, B))));

            assertThat(raised.highWatermark()).isEqualTo(1);
            assertThat(raised.followers().get(B).durableOffset()).isGreaterThanOrEqualTo(raised.highWatermark());
        }

        @Test
        void step_changesNothing_whenTheRevisionIsNotNewer() {
            var parked = run(owner(meta(2, SELF, B)), append(1), synced(0)).state();

            assertThat(run(parked, committed(meta(B, epoch(4), REVISION, 2, SELF, B)))).isEqualTo(StepResult.stepResult(parked, List.of()));
            assertThat(run(parked, committed(meta(SELF, EPOCH, REVISION - 1, 1, SELF)))).isEqualTo(StepResult.stepResult(parked, List.of()));
        }

        @Test
        void step_endsOwnership_whenAnotherOwnerIsCommitted() {
            var moved = meta(B, epoch(4), REVISION + 1, 2, SELF, B);
            var result = run(owner(meta(2, SELF, B)), append(2), synced(1), committed(moved));

            assertThat(result.state()).isEqualTo(unproven(UID, PARTITION, some(moved)));
            assertThat(result.effects()).containsExactly(completed(notOwner(0, B), notOwner(1, B)));
            assertThat(run(result.state(), acked(B, 1)).effects()).isEmpty();
        }

        /// This replica stays the appointed owner, so "not the owner" would be false: the client only learns that the outcome is unknown.
        @Test
        void step_endsOwnership_whenAHigherEpochIsCommittedForTheSameOwner() {
            var bumped = meta(SELF, epoch(4), REVISION + 1, 2, SELF, B);
            var result = run(owner(meta(2, SELF, B)), append(1), synced(0), committed(bumped));

            assertThat(result.state()).isEqualTo(unproven(UID, PARTITION, some(bumped)));
            assertThat(result.effects()).containsExactly(completed(outcomeUnknown(0)));
        }

        @Test
        void step_completesNothing_whenOwnershipEndsWithNoParkedAppend() {
            assertThat(run(owner(meta(2, SELF, B)), committed(meta(B, epoch(4), REVISION + 1, 2, SELF, B))).effects()).isEmpty();
        }

        /// A replica that cannot be reached is only silent. Until its lag clock runs out, whatever else happens to the owner, the applied metadata
        /// stays as it is and no change to it is proposed.
        @Test
        void step_neverRemovesASilentMember() {
            var before = owner(meta(1, SELF, B, C));
            PartitionState state = before;

            for (var event : List.of(append(2), synced(1), acked(C, 1), leaseExpired(NOW), leaseRenewed(LEASE_END, NOW), append(1), ticked(LAGGED - 1))) {
                var result = run(state, event);

                assertThat(result.effects()).noneMatch(PartitionEffect.ProposeMeta.class::isInstance);
                assertThat(ownerIn(result).meta()).isEqualTo(before.meta());
                state = result.state();
            }

            assertThat(((Owner) state).highOffset()).isEqualTo(2);
            assertThat(((Owner) state).highWatermark()).isEqualTo(-1);
        }
    }

    /// Time alone: no append, sync or ack comes any more.
    @Nested
    class Tick {
        private static final long LATE = 1_000_000L;

        private static StepResult lagged(PartitionState state) {
            return run(state, ticked(LAGGED));
        }

        private static void assertProposesNothing(StepResult result) {
            assertThat(result.effects()).noneMatch(PartitionEffect.ProposeMeta.class::isInstance);
        }

        private static PartitionMetaValue proposedIn(StepResult result) {
            return result.effects()
                         .stream()
                         .filter(PartitionEffect.ProposeMeta.class::isInstance)
                         .map(PartitionEffect.ProposeMeta.class::cast)
                         .map(PartitionEffect.ProposeMeta::proposed)
                         .findFirst()
                         .orElseThrow();
        }

        @Test
        void step_endsAParkedAppendAtItsDeadline_whenNothingElseHappens() {
            var parked = run(owner(meta(2, SELF, B)), append(1), synced(0)).state();

            assertParked(run(parked, ticked(DEADLINE - 1)), 0);
            assertThat(run(parked, ticked(DEADLINE)).effects()).containsExactly(completed(outcomeUnknown(0)));
        }

        @Test
        void step_proposesToRemoveASilentMember_onceItLaggedForTheTimeout() {
            var applied = meta(2, SELF, B, C);
            var parked = run(owner(applied), append(1), synced(0), acked(B, 0)).state();

            assertThat(run(parked, ticked(LAGGED - 1)).effects()).isEmpty();
            assertThat(lagged(parked).effects()).containsExactly(proposeMeta(nextMeta(2, SELF, B)));
            assertThat(proposedIn(lagged(parked)).admitsFrom(some(applied))).isTrue();
        }

        /// The set may shrink to `cf` members and never further, however long the others are silent.
        @Test
        void step_neverProposesFewerMembersThanCf() {
            assertProposesNothing(lagged(run(owner(meta(2, SELF, B)), append(1), synced(0)).state()));
            assertProposesNothing(lagged(run(owner(meta(3, SELF, B, C)), append(1), synced(0)).state()));
            assertProposesNothing(lagged(run(owner(meta(1, SELF)), append(1)).state()));
        }

        @Test
        void step_proposesOneRemovalAtATime_theMemberFurthestBehindFirst() {
            var appended = run(owner(meta(1, SELF, B, C)), append(2)).state();

            assertThat(lagged(run(appended, acked(B, 0)).state()).effects()).containsExactly(proposeMeta(nextMeta(1, SELF, B)));
            assertThat(lagged(run(appended, acked(C, 0)).state()).effects()).containsExactly(proposeMeta(nextMeta(1, SELF, C)));
            assertThat(lagged(appended).effects()).containsExactly(proposeMeta(nextMeta(1, SELF, C)));
        }

        /// The proposal is lost. The owner still counts the member: its append stays parked on it, the next tick proposes the same again, and the
        /// member's late ack publishes.
        @Test
        void step_stillWaitsForTheMember_whenItsRemovalIsNotCommitted() {
            var parked = run(owner(meta(2, SELF, B, C)), append(1), synced(0), acked(B, 0)).state();
            var proposed = lagged(parked);

            assertThat(proposed.effects()).containsExactly(proposeMeta(nextMeta(2, SELF, B)));
            assertThat(proposed.state()).isEqualTo(parked);
            assertThat(run(proposed.state(), ticked(LAGGED + 1)).effects()).isEqualTo(proposed.effects());

            var caughtUp = run(proposed.state(), leaseRenewed(2 * LATE, LAGGED + 1), replicaAck(UID, EPOCH, C, 0, LAGGED + 2));

            assertThat(caughtUp.effects()).containsExactly(completed(published(0)));
            assertThat(run(caughtUp.state(), ticked(LATE)).effects()).isEmpty();
        }

        /// A member that holds everything is never behind, however long the partition was idle; its clock starts at the append it then misses.
        @Test
        void step_neverProposesToRemoveACaughtUpMember_afterALongIdleTime() {
            var idle = run(owner(meta(2, SELF, B, C)), append(1), synced(0), acked(B, 0), acked(C, 0), ticked(LATE));

            assertThat(idle.effects()).isEmpty();

            var appended = run(idle.state(),
                               leaseRenewed(2 * LATE, LATE),
                               appendRequested(REQUEST, raw(1), 2 * LATE, LATE),
                               replicaAck(UID, EPOCH, B, 1, LATE)).state();

            assertThat(run(appended, ticked(LATE + LAG_TIMEOUT - 1)).effects()).isEmpty();
            assertThat(run(appended, ticked(LATE + LAG_TIMEOUT)).effects()).containsExactly(proposeMeta(nextMeta(2, SELF, B)));
        }

        /// The log has records from before this ownership, and no member has acked in it yet.
        @Test
        void step_givesAMemberNeverHeardOfTheWholeTimeout() {
            var first = run(owner(meta(2, SELF, B, C), 4, none()), ticked(NOW));

            assertThat(first.effects()).isEmpty();
            assertThat(run(first.state(), ticked(LAGGED - 1)).effects()).isEmpty();
            assertThat(lagged(first.state()).effects()).containsExactly(proposeMeta(nextMeta(2, SELF, C)));
        }

        /// Progress restarts the clock; repeating an old ack does not.
        @Test
        void step_restartsTheLagClock_onlyWhenTheMemberAdvances() {
            var advanced = run(owner(meta(2, SELF, B, C)),
                               append(2),
                               acked(B, 1),
                               replicaAck(UID, EPOCH, C, 0, LAGGED - 1),
                               replicaAck(UID, EPOCH, C, 0, LAGGED + 5)).state();

            assertThat(run(advanced, ticked(LAGGED + 6)).effects()).isEmpty();
            assertThat(run(advanced, ticked(LAGGED - 1 + LAG_TIMEOUT - 1)).effects()).noneMatch(PartitionEffect.ProposeMeta.class::isInstance);
            assertThat(proposedIn(run(advanced, ticked(LAGGED - 1 + LAG_TIMEOUT)))).isEqualTo(nextMeta(2, SELF, B));
        }

        /// The raise committed first. The removal was built on the revision before it, so it is no legal step any more, and none is proposed
        /// again: every member is needed now.
        @Test
        void step_dropsTheRemoval_whenACfRaiseCommitsBeforeIt() {
            var proposed = lagged(run(owner(meta(2, SELF, B, C)), append(1), synced(0), acked(B, 0)).state());
            var raise = nextMeta(3, SELF, B, C);
            var raised = run(proposed.state(), leaseRenewed(LATE, LAGGED), metaCommitted(raise, LAGGED));

            assertThat(proposedIn(proposed).admitsFrom(some(raise))).isFalse();
            assertThat(proposedIn(proposed).revision()).isEqualTo(raise.revision());
            assertParked(raised, 0);
            assertProposesNothing(lagged(raised.state()));
            assertThat(run(raised.state(), replicaAck(UID, EPOCH, C, 0, LAGGED + 1)).effects()).containsExactly(completed(published(0)));
        }

        /// The removal committed first, then the raise to what is left. The record published without the removed member is held by both members
        /// the raise counts, and neither of them can be removed after it.
        @Test
        void step_keepsEveryRemainingMember_whenACfRaiseCommitsAfterTheRemoval() {
            var proposed = lagged(run(owner(meta(1, SELF, B, C)), append(1), synced(0), acked(B, 0)).state());
            var removed = run(proposed.state(), leaseRenewed(LATE, LAGGED), metaCommitted(proposedIn(proposed), LAGGED));

            assertThat(removed.effects()).containsExactly(completed(published(0)));

            var raised = run(removed.state(),
                             metaCommitted(meta(SELF, EPOCH, REVISION + 2, 2, SELF, B), LAGGED),
                             appendRequested(REQUEST, raw(1), LATE, LAGGED),
                             localSyncDone(EPOCH, 1, LAGGED));

            assertParked(raised, 1);
            assertThat(ownerIn(raised).followers().get(B).durableOffset()).isGreaterThanOrEqualTo(ownerIn(raised).highWatermark());
            assertThat(run(raised.state(), ticked(LAGGED + LAG_TIMEOUT)).effects()).isEmpty();
        }
    }

    /// Adding a replica to the in-sync set: begin on its ack, finish as a proposal, or give it up.
    @Nested
    class Expand {
        private static final PartitionEvent LONG_LEASE = leaseRenewed(Tick.LATE, NOW);

        private static void assertAdding(StepResult result, StorageId... candidates) {
            assertThat(ownerIn(result).pendingIsrAdditions()).containsExactlyInAnyOrder(candidates);
        }

        @Test
        void step_beginsNoExpand_untilAnAckReachesTheHighWatermark() {
            var state = owner(meta(1, SELF), 4, none());

            assertAdding(run(state, acked(C, 3)));
            assertAdding(run(state, acked(C, 4)), C);
        }

        /// The first two records were parked before the expand began, so they do not wait for the candidate: it must hold them before it joins.
        @Test
        void step_proposesTheFinish_onlyOnceTheCandidateHoldsEveryRecordThatDoesNotWaitForIt() {
            var applied = meta(2, SELF, B);
            var begun = run(owner(applied), append(2), acked(C, -1));

            assertThat(begun.effects()).isEmpty();
            assertAdding(begun, C);
            assertThat(run(begun.state(), acked(C, 0)).effects()).isEmpty();

            var proposed = run(begun.state(), acked(C, 1));

            assertThat(proposed.effects()).containsExactly(proposeMeta(nextMeta(2, SELF, B, C)));
            assertThat(Tick.proposedIn(proposed).admitsFrom(some(applied))).isTrue();
            assertThat(ownerIn(proposed).meta()).isEqualTo(applied);
        }

        /// The owner is alone at `cf` 1, and still no later append publishes without the candidate: neither before nor after the finish is applied.
        @Test
        void step_waitsForTheCandidate_fromTheBeginOn_forCfOne() {
            var begun = run(owner(meta(1, SELF), 4, none()), acked(C, 4));
            var parked = run(begun.state(), append(1), synced(5));

            assertThat(begun.effects()).containsExactly(proposeMeta(nextMeta(1, SELF, C)));
            assertParked(parked, 5);
            assertThat(run(parked.state(), acked(C, 5)).effects()).containsExactly(completed(published(5)));

            var joined = run(parked.state(), committed(nextMeta(1, SELF, C)));

            assertAdding(joined);
            assertParked(joined, 5);
            assertParked(run(joined.state(), append(1), synced(6)), 5, 6);
            assertThat(run(joined.state(), acked(C, 5)).effects()).containsExactly(completed(published(5)));
        }

        /// A set that lost members admits no append until it has `cf` members again.
        @Test
        void step_addsAMember_whenTheInSyncSetIsBelowCf() {
            assertThat(run(owner(meta(2, SELF), 4, none()), acked(C, 4)).effects()).containsExactly(proposeMeta(nextMeta(2, SELF, C)));
        }

        @Test
        void step_beginsNoExpand_onAnAckThatIsNotOfThisLogAndTenure() {
            var state = run(owner(meta(2, SELF, B), 4, none()), ticked(NOW)).state();

            Publish.assertIgnored(state, replicaAck(OTHER_LIFE, EPOCH, C, 4, NOW));
            Publish.assertIgnored(state, replicaAck(UID, epoch(2), C, 4, NOW));
            Publish.assertIgnored(state, replicaAck(UID, epoch(4), C, 4, NOW));
            Publish.assertIgnored(state, acked(STRANGER, 4));
            Publish.assertIgnored(state, acked(C, 5));
        }

        /// The member had acknowledged records that were never published, was removed, and came back with an empty copy. What it held before
        /// counts neither for the finish nor for its lag clock.
        @Test
        void step_countsOnlyWhatTheCandidateHoldsNow_whenAMemberComesBack() {
            var removed = run(owner(meta(2, SELF, B, C)), LONG_LEASE, append(4), synced(3), acked(C, 3), committed(nextMeta(2, SELF, B)));
            var begun = run(removed.state(), replicaAck(UID, EPOCH, C, -1, LAGGED));

            assertThat(begun.effects()).isEmpty();
            assertAdding(begun, C);
            assertThat(ownerIn(begun).followers()).containsEntry(C, replicaProgress(-1, LAGGED));

            var ticked = run(begun.state(), ticked(LAGGED + 1));

            assertThat(ticked.effects()).isEmpty();
            assertAdding(ticked, C);
            assertThat(run(ticked.state(), replicaAck(UID, EPOCH, C, 3, LAGGED + 2)).effects())
                .containsExactly(proposeMeta(meta(SELF, EPOCH, REVISION + 2, 2, SELF, B, C)));
        }

        /// No finish was proposed, so nothing can still add the candidate.
        @Test
        void step_givesUpASilentCandidate_andPublishesWithoutIt() {
            var parked = run(owner(meta(1, SELF)), LONG_LEASE, append(2), acked(C, -1), synced(1), append(1), synced(2));

            assertParked(parked, 2);

            var early = run(parked.state(), ticked(LAGGED - 1));

            assertThat(early.effects()).isEmpty();
            assertAdding(early, C);

            var abandoned = run(early.state(), ticked(LAGGED));

            assertThat(abandoned.effects()).containsExactly(completed(published(2)));
            assertAdding(abandoned);
        }

        @Test
        void step_stillWaitsForTheInSyncMembers_whenACandidateIsGivenUp() {
            var parked = run(owner(meta(2, SELF, B)), LONG_LEASE, append(1), acked(C, -1), append(1), synced(1), acked(B, 0));

            assertAdding(parked, C);

            var abandoned = run(parked.state(), ticked(LAGGED));

            assertAdding(abandoned);
            assertParked(abandoned, 1);
            assertThat(run(abandoned.state(), acked(B, 1)).effects()).containsExactly(completed(published(1)));
        }

        /// The finish may commit at any time, so its candidate stays required however long it is silent; the same finish is proposed again. Once
        /// it commits, the dead member leaves as any lagging member does.
        @Test
        void step_neverGivesUpACandidate_whileItsFinishCanStillCommit() {
            var parked = run(owner(meta(1, SELF), 4, none()), LONG_LEASE, acked(C, 4), append(1), synced(5));
            var finish = nextMeta(1, SELF, C);
            var late = run(parked.state(), ticked(LAGGED), ticked(LAGGED + 1));

            assertThat(late.effects()).containsExactly(proposeMeta(finish));
            assertAdding(late, C);
            assertParked(late, 5);

            var joined = run(late.state(), metaCommitted(finish, LAGGED + 2));
            var removal = meta(SELF, EPOCH, REVISION + 2, 1, SELF);

            assertParked(joined, 5);
            assertThat(run(joined.state(), ticked(LAGGED + 3)).effects()).containsExactly(proposeMeta(removal));
            assertThat(run(joined.state(), metaCommitted(removal, LAGGED + 4)).effects()).containsExactly(completed(published(5)));
        }

        /// A raise of `cf` took the revision the finish was built for, so the finish can never commit. The append stays parked over the raise.
        @Test
        void step_givesUpASilentCandidate_onceAnotherStepOutdatedItsFinish() {
            var proposed = run(owner(meta(1, SELF, B), 4, none()), LONG_LEASE, acked(C, 4));
            var raise = nextMeta(2, SELF, B);
            var raised = run(proposed.state(), append(1), synced(5), acked(B, 5), committed(raise));

            assertThat(Tick.proposedIn(proposed).admitsFrom(some(raise))).isFalse();
            assertParked(raised, 5);

            var abandoned = run(raised.state(), ticked(LAGGED));

            assertThat(abandoned.effects()).containsExactly(completed(published(5)));
            assertAdding(abandoned);
            assertThat(run(abandoned.state(), replicaAck(UID, EPOCH, C, 5, LAGGED + 1)).effects())
                .containsExactly(proposeMeta(meta(SELF, EPOCH, REVISION + 2, 2, SELF, B, C)));
        }

        /// One proposal per revision on acks, however many arrive; a tick repeats it in case it was lost.
        @Test
        void step_repeatsTheFinish_onATickAndOnANewRevision_butNotOnEveryAck() {
            var proposed = run(owner(meta(1, SELF, B), 4, none()), acked(B, 4), acked(C, 4));
            var rebuilt = proposeMeta(meta(SELF, EPOCH, REVISION + 2, 2, SELF, B, C));

            assertThat(proposed.effects()).containsExactly(proposeMeta(nextMeta(1, SELF, B, C)));
            assertThat(run(proposed.state(), acked(C, 4)).effects()).isEmpty();
            assertThat(run(proposed.state(), ticked(NOW)).effects()).isEqualTo(proposed.effects());

            var raised = run(proposed.state(), committed(nextMeta(2, SELF, B)));

            assertThat(run(raised.state(), acked(C, 4)).effects()).containsExactly(rebuilt);
            assertThat(run(raised.state(), acked(C, 4), acked(C, 4)).effects()).isEmpty();
            assertThat(run(raised.state(), ticked(NOW)).effects()).containsExactly(rebuilt);
        }

        /// Two steps built on one revision cannot both commit. The removal goes first: the appends wait for the lagging member.
        @Test
        void step_proposesOneStepAtATime_theRemovalBeforeTheFinish() {
            var ready = run(owner(meta(1, SELF, B), 4, none()), acked(C, 4)).state();
            var removal = nextMeta(1, SELF);

            assertThat(run(ready, ticked(LAGGED)).effects()).containsExactly(proposeMeta(removal));
            assertThat(run(ready, metaCommitted(removal, LAGGED), ticked(LAGGED)).effects())
                .containsExactly(proposeMeta(meta(SELF, EPOCH, REVISION + 2, 1, SELF, C)));
        }

        @Test
        void step_finishesOneCandidateAtATime() {
            var ready = run(owner(meta(1, SELF), 4, none()), acked(C, 4), acked(B, 4)).state();
            var first = nextMeta(1, SELF, B);

            assertThat(run(ready, ticked(NOW)).effects()).containsExactly(proposeMeta(first));

            var joined = run(ready, committed(first));

            assertAdding(joined, C);
            assertThat(run(joined.state(), ticked(NOW)).effects()).containsExactly(proposeMeta(meta(SELF, EPOCH, REVISION + 2, 1, SELF, B, C)));
        }
    }

    @Nested
    class LeaseAndTombstone {
        @Test
        void step_stopsAdmittingAndPublishing_untilTheLeaseIsRenewed() {
            var expired = run(owner(meta(2, SELF, B)), append(1), synced(0), leaseExpired(NOW));

            assertParked(expired, 0);
            assertThat(run(expired.state(), append(1)).effects()).containsExactly(refuseAppend(REQUEST, AppendRefusal.LEASE_NOT_HELD));

            var acked = run(expired.state(), acked(B, 0));

            assertParked(acked, 0);

            var renewed = run(acked.state(), leaseRenewed(LEASE_END, NOW));

            assertThat(renewed.effects()).containsExactly(completed(published(0)));
            assertThat(ownerIn(renewed).leaseExpiresAtMs()).isEqualTo(LEASE_END);
        }

        @Test
        void step_neverExtendsTheLease_whenItExpires() {
            assertThat(ownerIn(run(owner(meta(1, SELF)), leaseExpired(LEASE_END + 1))).leaseExpiresAtMs()).isEqualTo(LEASE_END);
        }

        @Test
        void step_failsParkedAppendsThenCloses_whenTheStreamIsTombstoned() {
            var result = run(owner(meta(2, SELF, B)), append(2), streamTombstoned(NOW));

            assertThat(result.state()).isEqualTo(closed(UID, PARTITION));
            assertThat(result.effects()).containsExactly(completed(outcomeUnknown(0), outcomeUnknown(1)), closePartition());
            assertThat(run(owner(meta(2, SELF, B)), streamTombstoned(NOW)).effects()).containsExactly(closePartition());
        }
    }

    @Test
    void step_changesNothing_whileUnproven() {
        var unproven = unproven(UID, PARTITION, some(meta(1, SELF)));

        assertThat(run(unproven, append(1))).isEqualTo(StepResult.stepResult(unproven, List.of()));
    }
}
