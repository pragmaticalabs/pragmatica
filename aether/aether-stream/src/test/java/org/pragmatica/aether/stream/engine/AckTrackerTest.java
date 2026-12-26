// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.engine.AckResolution.OutcomeUnknown.outcomeUnknown;
import static org.pragmatica.aether.stream.engine.AckResolution.Published.published;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// The rules of `AckTracker` (streams spec 5.1): an append publishes only at `|isr| >= cf` with every required copy durable, and a replica
/// being added is never skipped. `SELF` is the owner; every set of replicas is the owner's applied in-sync set.
class AckTrackerTest {
    private static final StorageId SELF = storage(1);
    private static final StorageId B = storage(2);
    private static final StorageId C = storage(3);
    private static final StorageId ADDED = storage(4);
    private static final long NOW = 1_000L;
    private static final long DEADLINE = 5_000L;
    private static final long LEASE_END = 9_000L;
    private static final long MARGIN = 2_500L;
    private static final OwnerEpoch EPOCH = epoch(3);

    private static StorageId storage(int n) {
        return StorageId.storageId("00000000-0000-7000-8000-00000000000" + n).unwrap();
    }

    private static OwnerEpoch epoch(long seq) {
        return OwnerEpoch.ownerEpoch(1, seq).unwrap();
    }

    private static OwnerView view(int cf, long durable, StorageId... isr) {
        return viewAt(NOW, none(), cf, durable, isr);
    }

    private static OwnerView viewAt(long now, Option<OwnerEpoch> fencedAt, int cf, long durable, StorageId... isr) {
        return OwnerView.ownerView(SELF, EPOCH, fencedAt, Set.of(isr), cf, durable, LEASE_END, MARGIN, now);
    }

    private static AckTracker parked(OwnerView view, long... offsets) {
        var tracker = AckTracker.ackTracker();

        for (var offset : offsets) {
            tracker = tracker.register(offset, DEADLINE, view);
        }

        return tracker;
    }

    @Nested
    class ConfirmationFactor {
        /// The failing input of the rule: B is the only peer, it acknowledged, and then its removal is applied. Every copy that is still
        /// required holds the record, and the set has one member against a `cf` of two.
        @Test
        void reevaluate_endsUnknown_whenIsrDropsBelowCfAfterEveryRemainingMemberAcked() {
            var acked = parked(view(2, 0, SELF, B), 1).acked(B, 1);
            var result = acked.reevaluate(view(2, 1, SELF));

            assertThat(result.resolutions()).containsExactly(outcomeUnknown(1));
            assertThat(result.acks().waiters()).isEmpty();
            assertThat(result.highWatermark(0)).isZero();
        }

        @Test
        void reevaluate_endsUnknownAtOnce_whenIsrDropsBelowCfBeforeTheAck() {
            var result = parked(view(2, 0, SELF, B), 1, 2).reevaluate(view(2, 2, SELF));

            assertThat(result.resolutions()).containsExactly(outcomeUnknown(1), outcomeUnknown(2));
            assertThat(result.acks().waiters()).isEmpty();
        }

        @Test
        void reevaluate_publishes_whenARemovalLeavesCfMembersThatAcked() {
            var acked = parked(view(2, 0, SELF, B, C), 1).acked(B, 1);

            assertThat(acked.reevaluate(view(2, 1, SELF, B, C)).resolutions()).isEmpty();
            assertThat(acked.reevaluate(view(2, 1, SELF, B)).resolutions()).containsExactly(published(1));
        }
    }

    @Nested
    class RequiredPeers {
        @Test
        void requiredPeers_isEveryOtherIsrMemberAndEveryReplicaBeingAdded_forCfTwo() {
            var tracker = AckTracker.ackTracker().beginExpand(ADDED, 0);

            assertThat(tracker.requiredPeers(view(2, 0, SELF, B, C))).containsExactlyInAnyOrder(B, C, ADDED);
        }

        @Test
        void requiredPeers_isEveryOtherIsrMemberAndEveryReplicaBeingAdded_forCfOne() {
            var tracker = AckTracker.ackTracker().beginExpand(ADDED, 0);

            assertThat(tracker.requiredPeers(view(1, 0, SELF, B))).containsExactlyInAnyOrder(B, ADDED);
        }

        @Test
        void requiredPeers_isEmpty_whenTheOwnerIsAloneAndNothingIsBeingAdded() {
            assertThat(AckTracker.ackTracker().requiredPeers(view(1, 0, SELF))).isEmpty();
        }

        /// The failing input of the rule: at a factor of one the append published without B, a member of the in-sync set, and a raise to two then
        /// left a published record with one copy.
        @Test
        void reevaluate_neverPublishesWithoutAnIsrMember_whenCfIsRaisedFromOneToTwo() {
            var tracker = parked(view(1, 0, SELF, B), 1);
            var beforeTheRaise = tracker.reevaluate(view(1, 1, SELF, B));

            assertThat(beforeTheRaise.resolutions()).isEmpty();
            assertThat(beforeTheRaise.acks().reevaluate(view(2, 1, SELF, B)).resolutions()).isEmpty();
            assertThat(beforeTheRaise.acks().acked(B, 1).reevaluate(view(2, 1, SELF, B)).resolutions()).containsExactly(published(1));
        }

        @Test
        void reevaluate_publishesOnTheOwnersDurableCopyAlone_whenTheOwnerIsAlone() {
            var tracker = parked(view(1, 0, SELF), 1);

            assertThat(tracker.reevaluate(view(1, 0, SELF)).resolutions()).isEmpty();
            assertThat(tracker.reevaluate(view(1, 1, SELF)).resolutions()).containsExactly(published(1));
        }

        @Test
        void reevaluate_publishesTheAckedPrefixAndRaisesTheHighWatermark() {
            var acked = parked(view(2, 0, SELF, B, C), 1, 2, 3).acked(B, 3).acked(C, 2);
            var result = acked.reevaluate(view(2, 3, SELF, B, C));

            assertThat(result.resolutions()).containsExactly(published(1), published(2));
            assertThat(result.highWatermark(0)).isEqualTo(2);
            assertThat(result.highWatermark(7)).isEqualTo(7);
            assertThat(result.acks().waiters()).containsExactly(AckWaiter.ackWaiter(3, DEADLINE, Set.of(C)));
        }

        @Test
        void reevaluate_staysParked_whileTheOwnersOwnCopyIsNotDurable() {
            var acked = parked(view(2, 0, SELF, B), 1).acked(B, 1);

            assertThat(acked.reevaluate(view(2, 0, SELF, B)).resolutions()).isEmpty();
        }
    }

    @Nested
    class TwoPhaseExpand {
        /// Offsets 1 and 2 were parked before the expand began, so they do not wait for ADDED and may publish without it.
        @Test
        void mayFinishExpand_waitsForTheRecordsAppendedBeforeTheExpandBegan() {
            var tracker = parked(view(2, 0, SELF, B), 1, 2).beginExpand(ADDED, 2);

            assertThat(tracker.mayFinishExpand(ADDED, 1, 0)).isFalse();
            assertThat(tracker.mayFinishExpand(ADDED, 2, 0)).isTrue();
        }

        @Test
        void mayFinishExpand_waitsForTheHighWatermark() {
            var tracker = AckTracker.ackTracker().beginExpand(ADDED, 2);

            assertThat(tracker.mayFinishExpand(ADDED, 3, 4)).isFalse();
            assertThat(tracker.mayFinishExpand(ADDED, 4, 4)).isTrue();
        }

        /// An old-epoch tail of equal length: the candidate's log is as long as the owner's (3), but its last record is of an older epoch, so
        /// it is aligned only up to 2. This pins what the tracker does with the aligned offset it is given. It cannot detect a caller that
        /// passes the bare length.
        @Test
        void mayFinishExpand_refusesAnAlignedOffsetShortOfTheOwners_forAnOldEpochTailOfEqualLength() {
            var tracker = AckTracker.ackTracker().beginExpand(ADDED, 3);

            assertThat(tracker.mayFinishExpand(ADDED, 2, 3)).isFalse();
            assertThat(tracker.mayFinishExpand(ADDED, 3, 3)).isTrue();
        }

        @Test
        void mayFinishExpand_refusesAReplicaThatNeverBegan() {
            assertThat(AckTracker.ackTracker().mayFinishExpand(ADDED, 100, 0)).isFalse();
        }

        @Test
        void reevaluate_waitsForTheAddedReplica_beforeAndAfterItJoins() {
            var before = view(2, 0, SELF, B);
            var acked = parked(before, 1).beginExpand(ADDED, 1).register(2, DEADLINE, before).acked(B, 2);
            var pending = acked.reevaluate(view(2, 2, SELF, B));

            assertThat(pending.resolutions()).containsExactly(published(1));
            assertThat(pending.acks().pendingFrom()).isEqualTo(Map.of(ADDED, 1L));
            var joined = pending.acks().reevaluate(view(2, 2, SELF, B, ADDED));

            assertThat(joined.resolutions()).isEmpty();
            assertThat(joined.acks().pendingFrom()).isEmpty();
            assertThat(joined.acks().acked(ADDED, 2).reevaluate(view(2, 2, SELF, B, ADDED)).resolutions()).containsExactly(published(2));
        }
    }

    @Nested
    class OwnerAuthority {
        private final AckTracker acked = parked(view(2, 0, SELF, B), 1).acked(B, 1);

        @Test
        void reevaluate_staysParked_onceTheLeaseIsInsideItsMargin() {
            var tracker = AckTracker.ackTracker(List.of(AckWaiter.ackWaiter(1, LEASE_END, Set.of())),
                                                Map.of());

            assertThat(tracker.reevaluate(viewAt(LEASE_END - MARGIN, none(), 2, 1, SELF, B)).resolutions()).isEmpty();
            assertThat(tracker.reevaluate(viewAt(LEASE_END - MARGIN - 1, none(), 2, 1, SELF, B)).resolutions()).containsExactly(published(1));
        }

        @Test
        void reevaluate_staysParked_whenFencedAtAHigherEpoch() {
            assertThat(acked.reevaluate(viewAt(NOW, some(epoch(4)), 2, 1, SELF, B)).resolutions()).isEmpty();
            assertThat(acked.reevaluate(viewAt(NOW, some(EPOCH), 2, 1, SELF, B)).resolutions()).containsExactly(published(1));
        }

        @Test
        void reevaluate_endsUnknownAtTheDeadline_onlyWhenNotConfirmed() {
            var unacked = parked(view(2, 0, SELF, B), 1);

            assertThat(unacked.reevaluate(viewAt(DEADLINE - 1, none(), 2, 1, SELF, B)).resolutions()).isEmpty();
            assertThat(unacked.reevaluate(viewAt(DEADLINE, none(), 2, 1, SELF, B)).resolutions()).containsExactly(outcomeUnknown(1));
            assertThat(acked.reevaluate(viewAt(DEADLINE, none(), 2, 1, SELF, B)).resolutions()).containsExactly(published(1));
        }
    }
}
