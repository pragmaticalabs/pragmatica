// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.node.stream.PartitionMetaPlan.Decision;
import org.pragmatica.aether.node.stream.PartitionMetaPlan.Reason;
import org.pragmatica.aether.node.stream.StorageView.Eligibility;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.kvstore.StreamCatalog;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.pragmatica.aether.node.stream.StorageView.Eligibility.ELIGIBLE;
import static org.pragmatica.aether.node.stream.StorageView.Eligibility.NOT_ELIGIBLE;
import static org.pragmatica.aether.node.stream.StorageView.Eligibility.UNKNOWN;


/// The decision on one partition's metadata, for every combination of inputs [PartitionMetaPlan#decide] distinguishes.
///
/// Invariant: a step is proposed only when the table of legal steps admits it. Enforcer: the check in [PartitionMetaPlan] before every write; the
/// failing input is a definition whose `cf` is above its `rf`.
class PartitionMetaPlanTest {
    private static final StorageId A = storage(1);
    private static final StorageId B = storage(2);
    private static final StorageId C = storage(3);
    private static final StorageId D = storage(4);
    private static final long TERM = 7L;
    private static final OwnerEpoch EPOCH = epoch(TERM, 4L);

    private static final PartitionMetaValue UNSTARTED = PartitionMetaValue.partitionMetaValue(A, A, EPOCH, Set.of(A, B), Set.of(A, B, C), List.of(), Option.none(), 1, 9L);
    private static final PartitionMetaValue STARTED = PartitionMetaValue.partitionMetaValue(A,
                                                                                           A,
                                                                                           EPOCH,
                                                                                           Set.of(A, B),
                                                                                           Set.of(A, B, C),
                                                                                           List.of(PartitionEpochStart.partitionEpochStart(EPOCH, 3L)),
                                                                                           Option.none(),
                                                                                           1,
                                                                                           9L);

    /// Term (none, below, equal, above) by the owner's verdict by the verdict on the only other ISR member. C is an eligible replica outside the
    /// ISR and D an eligible candidate that is no replica: neither may ever be appointed.
    private static Stream<Arguments> decisions() {
        return Stream.of(arguments(Option.none(), ELIGIBLE, ELIGIBLE, blocked(Reason.NO_PRESENT_TERM)),
                         arguments(Option.none(), NOT_ELIGIBLE, ELIGIBLE, blocked(Reason.NO_PRESENT_TERM)),
                         arguments(Option.none(), UNKNOWN, ELIGIBLE, blocked(Reason.NO_PRESENT_TERM)),
                         arguments(Option.some(TERM - 1), ELIGIBLE, ELIGIBLE, blocked(Reason.TERM_BEHIND_EPOCH)),
                         arguments(Option.some(TERM - 1), NOT_ELIGIBLE, ELIGIBLE, blocked(Reason.TERM_BEHIND_EPOCH)),
                         arguments(Option.some(TERM - 1), UNKNOWN, ELIGIBLE, blocked(Reason.TERM_BEHIND_EPOCH)),
                         arguments(Option.some(TERM), ELIGIBLE, ELIGIBLE, Decision.Settled.SETTLED),
                         arguments(Option.some(TERM), ELIGIBLE, NOT_ELIGIBLE, Decision.Settled.SETTLED),
                         arguments(Option.some(TERM), ELIGIBLE, UNKNOWN, Decision.Settled.SETTLED),
                         arguments(Option.some(TERM), UNKNOWN, ELIGIBLE, blocked(Reason.OWNER_UNKNOWN)),
                         arguments(Option.some(TERM), UNKNOWN, NOT_ELIGIBLE, blocked(Reason.OWNER_UNKNOWN)),
                         arguments(Option.some(TERM), UNKNOWN, UNKNOWN, blocked(Reason.OWNER_UNKNOWN)),
                         arguments(Option.some(TERM), NOT_ELIGIBLE, ELIGIBLE, new Appointed(B, epoch(TERM, 5L))),
                         arguments(Option.some(TERM), NOT_ELIGIBLE, NOT_ELIGIBLE, blocked(Reason.NO_ELIGIBLE_ISR_MEMBER)),
                         arguments(Option.some(TERM), NOT_ELIGIBLE, UNKNOWN, blocked(Reason.NO_ELIGIBLE_ISR_MEMBER)),
                         arguments(Option.some(TERM + 1), ELIGIBLE, ELIGIBLE, new Appointed(A, epoch(TERM + 1, 1L))),
                         arguments(Option.some(TERM + 1), ELIGIBLE, NOT_ELIGIBLE, new Appointed(A, epoch(TERM + 1, 1L))),
                         arguments(Option.some(TERM + 1), ELIGIBLE, UNKNOWN, new Appointed(A, epoch(TERM + 1, 1L))),
                         arguments(Option.some(TERM + 1), UNKNOWN, ELIGIBLE, blocked(Reason.OWNER_UNKNOWN)),
                         arguments(Option.some(TERM + 1), UNKNOWN, NOT_ELIGIBLE, blocked(Reason.OWNER_UNKNOWN)),
                         arguments(Option.some(TERM + 1), UNKNOWN, UNKNOWN, blocked(Reason.OWNER_UNKNOWN)),
                         arguments(Option.some(TERM + 1), NOT_ELIGIBLE, ELIGIBLE, new Appointed(B, epoch(TERM + 1, 1L))),
                         arguments(Option.some(TERM + 1), NOT_ELIGIBLE, NOT_ELIGIBLE, blocked(Reason.NO_ELIGIBLE_ISR_MEMBER)),
                         arguments(Option.some(TERM + 1), NOT_ELIGIBLE, UNKNOWN, blocked(Reason.NO_ELIGIBLE_ISR_MEMBER)));
    }

    @ParameterizedTest
    @MethodSource("decisions")
    void decide_overACommittedRow_followsTheTable(Option<Long> term, Eligibility owner, Eligibility other, Object expected) {
        var view = view(Map.of(A, owner, B, other, C, ELIGIBLE, D, ELIGIBLE), D, C, B, A);

        Stream.of(STARTED, UNSTARTED).forEach(row -> assertDecision(row, decide(Option.some(row), definition(3, 1), term, view), expected));
    }

    @Test
    void firstRow_atACfAboveOne_beginsWithEveryReplicaInSync() {
        var decision = decide(Option.none(), definition(3, 2), Option.some(TERM), view(allEligible(), B, C, A, D));

        assertThat(written(decision)).isEqualTo(PartitionMetaValue.partitionMetaValue(B,
                                                                                      B,
                                                                                      epoch(TERM, 1L),
                                                                                      Set.of(A, B, C),
                                                                                      Set.of(A, B, C),
                                                                                      List.of(),
                                                                                      Option.none(),
                                                                                      2,
                                                                                      1L));
    }

    @Test
    void firstRow_atACfOfOne_beginsWithTheOwnerAloneInSync() {
        var row = written(decide(Option.none(), definition(3, 1), Option.some(TERM), view(allEligible(), B, C, A, D)));

        assertThat(row.isr()).containsExactly(B);
        assertThat(row.replicas()).containsExactlyInAnyOrder(A, B, C);
    }

    @Test
    void firstRow_takesOnlyEligibleCandidates_eachOnce() {
        var view = view(Map.of(A, NOT_ELIGIBLE, B, ELIGIBLE, C, UNKNOWN, D, ELIGIBLE), A, B, B, C, D);
        var row = written(decide(Option.none(), definition(2, 2), Option.some(TERM), view));

        assertThat(row.owner()).isEqualTo(B);
        assertThat(row.replicas()).containsExactlyInAnyOrder(B, D);
    }

    @Test
    void firstRow_withFewerEligibleCandidatesThanRf_isNotWritten() {
        var view = view(Map.of(A, ELIGIBLE, B, ELIGIBLE, C, UNKNOWN), A, B, B, C);

        assertThat(decide(Option.none(), definition(3, 1), Option.some(TERM), view)).isEqualTo(blocked(Reason.TOO_FEW_ELIGIBLE_STORAGES));
    }

    @Test
    void firstRow_withoutATerm_isNotWritten() {
        assertThat(decide(Option.none(), definition(3, 1), Option.none(), view(allEligible(), A, B, C))).isEqualTo(blocked(Reason.NO_PRESENT_TERM));
    }

    @Test
    void aStepTheTableRefuses_isNotProposed() {
        assertThat(decide(Option.none(), definition(2, 3), Option.some(TERM), view(allEligible(), A, B, C))).isEqualTo(blocked(Reason.NO_LEGAL_STEP));
    }

    @Test
    void move_backToTheActiveOwner_fencesNobody() {
        var movedToB = written(decide(Option.some(STARTED), definition(3, 1), Option.some(TERM), view(Map.of(A, NOT_ELIGIBLE, B, ELIGIBLE), A, B)));
        var back = written(decide(Option.some(movedToB), definition(3, 1), Option.some(TERM), view(Map.of(A, ELIGIBLE, B, NOT_ELIGIBLE), A, B)));

        assertThat(movedToB.pendingFence()).isEqualTo(Option.some(FenceTarget.fenceTarget(A)));
        assertThat(back.owner()).isEqualTo(A);
        assertThat(back.epoch()).isEqualTo(epoch(TERM, 6L));
        assertThat(back.pendingFence()).isEqualTo(Option.none());
    }

    @Test
    void move_prefersTheCandidateOrder_andFindsAMemberThatIsNoCandidate() {
        var row = PartitionMetaValue.partitionMetaValue(A, A, EPOCH, Set.of(A, B, C), Set.of(A, B, C), List.of(), Option.none(), 1, 9L);
        var ineligibleOwner = Map.of(A, NOT_ELIGIBLE, B, ELIGIBLE, C, ELIGIBLE, D, ELIGIBLE);

        assertThat(written(decide(Option.some(row), definition(3, 1), Option.some(TERM), view(ineligibleOwner, D, C, B))).owner()).isEqualTo(C);
        assertThat(written(decide(Option.some(row), definition(3, 1), Option.some(TERM), view(ineligibleOwner, D))).owner()).isEqualTo(B);
    }

    /// The expected owner and epoch of a bump; the rest of the row is compared with the committed one.
    private record Appointed(StorageId owner, OwnerEpoch epoch) {}

    private static void assertDecision(PartitionMetaValue from, Decision actual, Object expected) {
        if (expected instanceof Appointed(StorageId owner, OwnerEpoch epoch)) {
            assertAppointed(from, written(actual), owner, epoch);
        } else {
            assertThat(actual).isEqualTo(expected);
        }
    }

    private static void assertAppointed(PartitionMetaValue from, PartitionMetaValue next, StorageId owner, OwnerEpoch epoch) {
        var fence = owner.equals(from.activeOwner())
                    ? Option.<FenceTarget>none()
                    : Option.some(FenceTarget.fenceTarget(from.activeOwner()));

        assertThat(next).isEqualTo(PartitionMetaValue.partitionMetaValue(owner,
                                                                         from.activeOwner(),
                                                                         epoch,
                                                                         from.isr(),
                                                                         from.replicas(),
                                                                         from.epochStarts(),
                                                                         fence,
                                                                         from.cf(),
                                                                         from.revision() + 1));
        assertThat(next.admitsFrom(Option.some(from))).as("the table admits the step").isTrue();
    }

    private static PartitionMetaValue written(Decision decision) {
        assertThat(decision).isInstanceOf(Decision.Write.class);

        return ((Decision.Write) decision).next();
    }

    private static Decision blocked(Reason reason) {
        return Decision.Blocked.blocked(reason);
    }

    private static Decision decide(Option<PartitionMetaValue> committed, StreamDefValue definition, Option<Long> term, View view) {
        return PartitionMetaPlan.decide(committed, definition, term, view.order(), view);
    }

    private static Map<StorageId, Eligibility> allEligible() {
        return Map.of(A, ELIGIBLE, B, ELIGIBLE, C, ELIGIBLE, D, ELIGIBLE);
    }

    private static View view(Map<StorageId, Eligibility> verdicts, StorageId... order) {
        return new View(verdicts, List.of(order));
    }

    private record View(Map<StorageId, Eligibility> verdicts, List<StorageId> order) implements StorageView {
        @Override
        public Eligibility eligibility(StorageId storage) {
            return verdicts.getOrDefault(storage, UNKNOWN);
        }

        @Override
        public List<StorageId> candidates(PartitionMetaKey partition) {
            return order;
        }
    }

    private static StreamDefValue definition(int rf, int cf) {
        var address = StreamAddress.streamAddress("shop:orders:1.0.0").unwrap();
        var base = StreamCatalog.activeDefinition(address, StreamConfig.streamConfig("shop:orders:1.0.0").withIncarnation(11L), "streams", 77L);

        return StreamDefValue.streamDefValue(address, 1, rf, cf, base.storageInstance(), base.retention(), base.state(), 77L, 11L, base.settings());
    }

    private static StorageId storage(int number) {
        return StorageId.storageId("00000000-0000-0000-0000-00000000000" + number).unwrap();
    }

    private static OwnerEpoch epoch(long term, long seq) {
        return OwnerEpoch.ownerEpoch(term, seq).unwrap();
    }
}
