// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The ONE table of legal steps of a partition's committed metadata (`PartitionMetaValue.admitsFrom`, streams W1 V): I-6 (`epochStarts` never
/// decreases: a lower start removes those above it), the first start of a term, the P-1 CommitEpochStart compare-and-set, a strictly increasing `OwnerEpoch`, and `|isr| >= cf` with a `cf` that only rises
/// (A-STR-1 Q8). Every refusal goes through a real `KVStore` leader transaction that also carries a second mutation, and each asserts BOTH that the
/// step is refused and that the companion mutation was not applied. Every committed state is built by legal steps from a first write, so no
/// fixture holds a state the table would refuse; each refusal is paired with the legal twin that differs from it in one component.
/// Every step of the table's tests carries the committed revision + 1; the revision itself is attacked in the last section.
class StreamsPartitionMetaValueGuardTest {
    private static final StorageId A = id(1);
    private static final StorageId B = id(2);
    private static final StorageId C = id(3);
    private static final StorageId D = id(4);
    private static final OwnerEpoch E1 = epoch(1);
    private static final OwnerEpoch E2 = epoch(2);
    private static final OwnerEpoch E3 = epoch(3);
    private static final OwnerEpoch E4 = epoch(4);
    /// Two epochs of the term after the one of E1-E4.
    private static final OwnerEpoch T2 = epoch(2, 1);
    private static final OwnerEpoch T2_NEXT = epoch(2, 2);
    private static final Set<StorageId> ABC = Set.of(A, B, C);
    private static final Set<StorageId> AB = Set.of(A, B);
    private static final long FIRST_REVISION = 1L;
    private static final BackupRestoreValue RESTORING = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS,
                                                                                              "lineage",
                                                                                              1L,
                                                                                              1L,
                                                                                              "commit");

    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static StorageId id(int n) {
        return StorageId.storageId("00000000-0000-0000-0000-00000000000" + n).unwrap();
    }

    private static OwnerEpoch epoch(int seq) {
        return epoch(1, seq);
    }

    private static OwnerEpoch epoch(int term, int seq) {
        return OwnerEpoch.ownerEpoch(term, seq).unwrap();
    }

    private static PartitionEpochStart start(OwnerEpoch epoch, long offset) {
        return PartitionEpochStart.partitionEpochStart(epoch, offset);
    }

    private static Option<FenceTarget> fence(StorageId node) {
        return Option.some(FenceTarget.fenceTarget(node));
    }

    private static PartitionMetaValue meta(StorageId owner,
                                           StorageId activeOwner,
                                           OwnerEpoch epoch,
                                           Set<StorageId> isr,
                                           List<PartitionEpochStart> starts,
                                           Option<FenceTarget> pendingFence,
                                           int cf) {
        return PartitionMetaValue.partitionMetaValue(owner, activeOwner, epoch, isr, ABC, starts, pendingFence, cf, FIRST_REVISION);
    }

    private static PartitionMetaValue at(PartitionMetaValue value, long revision) {
        return PartitionMetaValue.partitionMetaValue(value.owner(),
                                                     value.activeOwner(),
                                                     value.epoch(),
                                                     value.isr(),
                                                     value.replicas(),
                                                     value.epochStarts(),
                                                     value.pendingFence(),
                                                     value.cf(),
                                                     revision);
    }

    /// `to` at the revision a step from `from` must carry, so that a refusal below is the table's and never the revision's.
    private static PartitionMetaValue next(PartitionMetaValue from, PartitionMetaValue to) {
        return at(to, from.revision() + 1);
    }

    private boolean admits(PartitionMetaValue from, PartitionMetaValue to) {
        return kv.step(Option.some(from), next(from, to));
    }

    //----- the committed chain: first write, move, CommitEpochStart, RestartEpochBump (every step is legal)
    private PartitionMetaValue first() {
        return begun(meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 2));
    }

    private PartitionMetaValue moved() {
        return advance(first(), meta(B, A, E2, ABC, List.of(start(E1, 0)), fence(A), 2));
    }

    private PartitionMetaValue started() {
        return advance(moved(), meta(B, B, E2, ABC, List.of(start(E1, 0), start(E2, 5)), fence(A), 2));
    }

    /// Epoch 3, owner B, committed starts `[(e1,0),(e2,5)]` and none for e3: the state of the I-6 and P-1 attacks.
    private PartitionMetaValue restarted() {
        return advance(started(), meta(B, B, E3, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2));
    }

    private PartitionMetaValue committed(PartitionMetaValue value) {
        assertThat(kv.step(Option.none(), value)).as("setup: a legal first write commits").isTrue();

        return value;
    }

    /// `value`, whose epoch has its first start, reached the only legal way: a first write without a start, then CommitFirstStartOfTerm.
    private PartitionMetaValue begun(PartitionMetaValue value) {
        var written = committed(at(withStarts(value, List.of()), value.revision() - 1));

        return advance(written, value);
    }

    private static PartitionMetaValue withStarts(PartitionMetaValue value, List<PartitionEpochStart> starts) {
        return PartitionMetaValue.partitionMetaValue(value.owner(),
                                                     value.activeOwner(),
                                                     value.epoch(),
                                                     value.isr(),
                                                     value.replicas(),
                                                     starts,
                                                     value.pendingFence(),
                                                     value.cf(),
                                                     value.revision());
    }

    private PartitionMetaValue advance(PartitionMetaValue from, PartitionMetaValue to) {
        assertThat(admits(from, to)).as("setup: a legal step commits").isTrue();

        return next(from, to);
    }

    private void assertRefused(PartitionMetaValue from, PartitionMetaValue to, String why) {
        assertThat(admits(from, to)).as(why).isFalse();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
        assertThat(kv.stored()).as("the committed value is untouched").isEqualTo(from);
    }

    //----- I-6 and the P-1 CAS
    @Test
    void commitEpochStart_belowTheLastStart_removesTheStartsAboveIt() {
        var from = restarted();
        var kept = meta(B, B, E3, ABC, List.of(start(E1, 0), start(E2, 5), start(E3, 4)), Option.none(), 2);
        var tooMuch = meta(B, B, E3, ABC, List.of(start(E3, 4)), Option.none(), 2);

        assertRefused(from, kept, "(e2,5) lies above (e3,4) and must go");
        assertRefused(from, tooMuch, "(e1,0) does not lie above (e3,4) and must stay");
        assertThat(admits(from, meta(B, B, E3, ABC, List.of(start(E1, 0), start(E3, 4)), Option.none(), 2)))
                  .as("the legal twin: only the start above the new one is removed").isTrue();
    }

    @Test
    void commitEpochStart_thatRemovesAStartAtOrBelowTheNewOne_isRefused() {
        assertRefused(restarted(),
                      meta(B, B, E3, ABC, List.of(start(E1, 0), start(E3, 5)), Option.none(), 2),
                      "(e2,5) is at the new offset, not above it");
    }

    @Test
    void commitEpochStart_belowOffsetZero_isRefused() {
        assertRefused(restarted(), meta(B, B, E3, ABC, List.of(start(E3, -1)), Option.none(), 2), "no start is below 0");
    }

    @Test
    void commitEpochStart_withAnotherNewStart_isRefused() {
        var from = advance(restarted(), meta(C, B, E4, ABC, List.of(start(E1, 0), start(E2, 5)), fence(B), 2));

        assertRefused(from,
                      meta(C, C, E4, ABC, List.of(start(E1, 0), start(E2, 5), start(E3, 5), start(E4, 5)), fence(B), 2),
                      "e3 was never started, and it is of the epoch's own term");
    }

    @Test
    void commitEpochStart_atTheLastOffsetAndAbove_isAdmitted() {
        var from = restarted();

        assertThat(admits(from, meta(B, B, E3, ABC, List.of(start(E1, 0), start(E2, 5), start(E3, 5)), Option.none(), 2)))
                  .as("the control of the I-6 attack: (e3,5) does not decrease").isTrue();
    }

    @Test
    void commitEpochStart_ofAnotherOwner_isRefused() {
        var from = restarted();
        var other = meta(C, C, E3, ABC, List.of(start(E1, 0), start(E2, 5), start(E3, 9)), Option.none(), 2);

        assertRefused(from, other, "P-1: the start names an owner that is not the committed one");
        assertRefused(from,
                      meta(C, B, E3, ABC, List.of(start(E1, 0), start(E2, 5), start(E3, 9)), Option.none(), 2),
                      "a start changes no owner, whichever node is the active one");
    }

    @Test
    void commitEpochStart_ofAnotherEpoch_isRefused() {
        var from = restarted();
        var other = meta(B, B, E4, ABC, List.of(start(E1, 0), start(E2, 5), start(E4, 9)), Option.none(), 2);

        assertRefused(from, other, "P-1: the start names an epoch that is not the committed one");
        assertRefused(from,
                      meta(B, B, E4, ABC, List.of(start(E1, 0), start(E2, 5), start(E3, 9)), Option.none(), 2),
                      "a start raises no epoch, although the added start is of the committed one");
    }

    @Test
    void commitEpochStart_forAnEpochThatAlreadyHasAStart_isRefused() {
        var from = started();
        var again = meta(B, B, E2, ABC, List.of(start(E1, 0), start(E2, 5), start(E2, 9)), fence(A), 2);

        assertRefused(from, again, "P-1: e2 already has a committed start");
    }

    //----- the strictly increasing OwnerEpoch
    @Test
    void epochRegression_isRefused() {
        var from = restarted();
        var back = meta(C, B, E2, ABC, List.of(start(E1, 0), start(E2, 5)), fence(B), 2);

        assertRefused(from, back, "e3 -> e2 regresses");
    }

    @Test
    void ownerChange_withoutAnEpochBump_isRefused() {
        var from = restarted();
        var sameEpoch = meta(C, B, E3, ABC, List.of(start(E1, 0), start(E2, 5)), fence(B), 2);

        assertRefused(from, sameEpoch, "a new owner at the committed epoch");
    }

    @Test
    void ownerChange_withAnEpochBumpAndTheFenceOfTheActiveOwner_isAdmitted() {
        var from = restarted();

        assertThat(admits(from, meta(C, B, E4, ABC, List.of(start(E1, 0), start(E2, 5)), fence(B), 2)))
                  .as("the legal twin: epoch rises, fence target = activeOwner").isTrue();
    }

    @Test
    void ownerChange_withoutTheFenceOfTheActiveOwner_isRefused() {
        var from = restarted();
        var unfenced = meta(C, B, E4, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2);

        assertRefused(from, unfenced, "a move must fence the committed activeOwner (I-4)");
    }

    @Test
    void restartEpochBump_withNoCommittedStartForTheEpoch_isRefused() {
        var from = moved();
        var bump = meta(B, A, E3, ABC, List.of(start(E1, 0)), fence(A), 2);

        assertRefused(from, bump, "RestartEpochBump while e2 has no committed start");
    }

    @Test
    void restartEpochBump_afterTheStartIsCommitted_isAdmitted() {
        var from = started();

        assertThat(admits(from, meta(B, B, E3, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2)))
                  .as("the legal twin: e2 has a start").isTrue();
    }

    //----- |isr| >= cf, and cf only rises (A-STR-1 Q8)
    @Test
    void isrShrink_atTheCf_isRefused() {
        var from = begun(meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2));

        assertRefused(from, meta(A, A, E1, Set.of(A), List.of(start(E1, 0)), Option.none(), 2), "|isr| == cf == 2");
    }

    @Test
    void isrShrink_aboveTheCf_isAdmitted() {
        var from = first();

        assertThat(admits(from, meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2)))
                  .as("the legal twin: |isr| == 3 > cf == 2").isTrue();
    }

    @Test
    void isrShrink_ofTheOwner_isRefused() {
        var from = first();

        assertRefused(from, meta(A, A, E1, Set.of(B, C), List.of(start(E1, 0)), Option.none(), 2), "the shrunk member is the owner");
    }

    @Test
    void isrShrink_byTwoMembers_isRefused() {
        var from = begun(meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 1));

        assertRefused(from, meta(A, A, E1, Set.of(A), List.of(start(E1, 0)), Option.none(), 1), "a shrink is one member");
    }

    @Test
    void isrExpand_byOneMember_isAdmitted() {
        var from = begun(meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2));

        assertThat(admits(from, meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 2))).as("FinishIsrExpand").isTrue();
    }

    @Test
    void cfRaise_beyondTheCommittedIsr_isRefused() {
        var from = begun(meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2));

        assertRefused(from, meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 3), "cf 2 -> 3 with |isr| == 2");
    }

    @Test
    void cfRaise_withinTheCommittedIsr_isAdmitted() {
        var from = first();

        assertThat(admits(from, meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 3)))
                  .as("the legal twin: cf 2 -> 3 with |isr| == 3").isTrue();
    }

    //----- CfRaise changes `cf` and nothing else: each other component, changed alongside a legal raise, makes the step illegal
    @Test
    void cfRaise_withAChangedActiveOwner_isRefused() {
        var from = first();

        assertRefused(from, meta(A, B, E1, ABC, List.of(start(E1, 0)), Option.none(), 3), "cf 2 -> 3 and activeOwner A -> B");
    }

    @Test
    void cfRaise_withAChangedEpochStarts_isRefused() {
        var from = first();

        assertRefused(from, meta(A, A, E1, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 3), "cf 2 -> 3 and a second epoch start");
    }

    @Test
    void cfRaise_withChangedReplicas_isRefused() {
        var from = first();
        var to = PartitionMetaValue.partitionMetaValue(A, A, E1, ABC, Set.of(A, B, C, D), List.of(start(E1, 0)), Option.none(), 3, FIRST_REVISION);

        assertRefused(from, to, "cf 2 -> 3 and replicas ABC -> ABCD");
    }

    @Test
    void cfRaise_withAChangedPendingFence_isRefused() {
        var from = first();

        assertRefused(from, meta(A, A, E1, ABC, List.of(start(E1, 0)), fence(B), 3), "cf 2 -> 3 and a pending fence appears");
    }

    //----- every node a step names must be one of the committed `replicas`: the placement is fixed, so a step cannot add a node to the group
    @Test
    void isrExpand_byANodeOutsideTheReplicas_isRefused() {
        var from = begun(meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2));

        assertRefused(from, meta(A, A, E1, Set.of(A, B, D), List.of(start(E1, 0)), Option.none(), 2), "FinishIsrExpand naming D, which is not in replicas ABC");
    }

    @Test
    void ownerMove_toANodeOutsideTheReplicas_isRefused() {
        var from = first();

        assertRefused(from, meta(D, A, E2, ABC, List.of(start(E1, 0)), fence(A), 2), "an owner move to D, which is not in replicas ABC");
    }

    @Test
    void ownerMove_withAChangedIsr_isRefused() {
        var from = first();

        assertRefused(from, meta(B, A, E2, AB, List.of(start(E1, 0)), fence(A), 2), "a move keeps the in-sync set");
    }

    @Test
    void restartEpochBump_withAChangedIsr_isRefused() {
        var from = started();

        assertRefused(from, meta(B, B, E3, AB, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2), "a restart bump keeps the in-sync set");
    }

    @Test
    void isrExpand_thatDropsACurrentMember_isRefused() {
        var from = begun(meta(A, A, E1, Set.of(A), List.of(start(E1, 0)), Option.none(), 1));

        assertRefused(from, meta(A, A, E1, Set.of(B, C), List.of(start(E1, 0)), Option.none(), 1), "an expand keeps every current member");
    }

    @Test
    void cfDecrease_isRefused() {
        var from = first();

        assertRefused(from, meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 1), "the effective cf only rises");
    }

    @Test
    void commitEpochStart_atCfOne_addsTheOwnerToTheIsr() {
        var cfOne = begun(meta(A, A, E1, Set.of(A), List.of(start(E1, 0)), Option.none(), 1));
        var movedOne = advance(cfOne, meta(B, A, E2, Set.of(A), List.of(start(E1, 0)), fence(A), 1));
        var dropsOld = meta(B, B, E2, Set.of(B), List.of(start(E1, 0), start(E2, 0)), fence(A), 1);

        assertRefused(movedOne, dropsOld, "the old owner leaves by a shrink, not by the start");
        assertRefused(movedOne, meta(B, B, E2, ABC, List.of(start(E1, 0), start(E2, 0)), fence(A), 1), "C joins by an expand, not by the start");
        assertThat(admits(movedOne, meta(B, B, E2, AB, List.of(start(E1, 0), start(E2, 0)), fence(A), 1)))
                  .as("the legal twin").isTrue();
    }

    @Test
    void commitEpochStart_thatReplacesTheIsr_isRefused() {
        assertRefused(moved(),
                      meta(B, B, E2, AB, List.of(start(E1, 0), start(E2, 5)), fence(A), 2),
                      "e1 started this term, so the ISR only gains the owner");
    }

    //----- the first start of a term: CommitFirstStartOfTerm
    /// Term 1 started at e1 and e2; the owner then took the first epoch of term 2, which has no start.
    private PartitionMetaValue inANewTerm() {
        return advance(started(), meta(B, B, T2, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2));
    }

    /// `value` installed by a restore: a state no first write can produce.
    private PartitionMetaValue restored(PartitionMetaValue value) {
        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision commits").isTrue();
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), value)).as("setup: the restore installs the value").isTrue();

        return value;
    }

    private static PartitionMetaValue firstStart(Set<StorageId> isr, PartitionEpochStart... starts) {
        return meta(B, B, T2, isr, List.of(starts), Option.none(), 2);
    }

    @Test
    void firstStartOfTerm_ofANewStream_isAdmitted() {
        var from = committed(meta(A, A, E1, ABC, List.of(), Option.none(), 2));

        assertThat(admits(from, meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2))).as("the start names the copies that hold the log").isTrue();
    }

    @Test
    void firstStartOfTerm_addsTheNewerStartsOfOlderTerms() {
        assertThat(admits(inANewTerm(), firstStart(AB, start(E1, 0), start(E2, 5), start(E3, 7), start(E4, 9), start(T2, 12)))).isTrue();
    }

    @Test
    void firstStartOfTerm_removesTheCommittedStartsAboveTheLowestAddedOne() {
        var from = inANewTerm();

        assertRefused(from, firstStart(AB, start(E1, 0), start(E2, 5), start(E3, 3), start(T2, 12)), "(e2,5) lies above (e3,3)");
        assertRefused(from, firstStart(AB, start(E1, 0), start(E3, 7), start(T2, 12)), "(e2,5) lies above none of the added starts");
        assertThat(admits(from, firstStart(AB, start(E1, 0), start(E3, 3), start(T2, 12)))).as("the legal twin").isTrue();
    }

    @Test
    void firstStartOfTerm_withAddedStartsOutOfOrder_isRefused() {
        var from = inANewTerm();

        assertRefused(from, firstStart(AB, start(E1, 0), start(E2, 5), start(E4, 7), start(E3, 9), start(T2, 12)), "e4 before e3");
        assertRefused(from, firstStart(AB, start(E1, 0), start(E2, 5), start(E3, 9), start(E4, 7), start(T2, 12)), "(e3,9) lies above (e4,7)");
    }

    @Test
    void firstStartOfTerm_belowOffsetZero_isRefused() {
        assertRefused(inANewTerm(), firstStart(AB, start(T2, -1)), "no start is below 0");
    }

    @Test
    void firstStartOfTerm_withoutTheStartOfTheEpoch_isRefused() {
        var from = inANewTerm();

        assertRefused(from, firstStart(AB, start(E1, 0), start(E2, 5), start(E3, 7)), "the last start is the epoch's");
        assertRefused(from, firstStart(AB, start(E1, 0), start(E2, 5)), "no start is added");
    }

    /// The committed epoch is the second one of its term and the first has no start: no record can be of it.
    @Test
    void firstStartOfTerm_withAnotherStartOfTheSameTerm_isRefused() {
        var from = advance(inANewTerm(), meta(C, B, T2_NEXT, ABC, List.of(start(E1, 0), start(E2, 5)), fence(B), 2));

        assertRefused(from,
                      meta(C, C, T2_NEXT, ABC, List.of(start(E1, 0), start(E2, 5), start(T2, 7), start(T2_NEXT, 9)), fence(B), 2),
                      "an added start is of an older term");
        assertThat(admits(from, meta(C, C, T2_NEXT, ABC, List.of(start(E1, 0), start(E2, 5), start(T2_NEXT, 9)), fence(B), 2)))
                  .as("the legal twin").isTrue();
    }

    @Test
    void firstStartOfTerm_withoutTheOwnerInTheIsr_isRefused() {
        assertRefused(inANewTerm(), firstStart(Set.of(A, C), start(E1, 0), start(E2, 5), start(T2, 5)), "the owner holds the log");
    }

    @Test
    void firstStartOfTerm_withANodeOutsideTheReplicas_isRefused() {
        assertRefused(inANewTerm(), firstStart(Set.of(B, D), start(E1, 0), start(E2, 5), start(T2, 5)), "D is not in replicas ABC");
    }

    @Test
    void firstStartOfTerm_withAnIsrBelowTheCf_isRefused() {
        assertRefused(inANewTerm(), firstStart(Set.of(B), start(E1, 0), start(E2, 5), start(T2, 5)), "|isr| 1 < min(cf 2, |committed isr| 3)");
    }

    /// The restored value has fewer in-sync copies than its cf: the start needs no more than there were, in any of the replicas.
    @Test
    void firstStartOfTerm_afterARestoreBelowTheCf_needsAsManyCopiesAsWereInSync() {
        var from = restored(meta(B, B, T2, Set.of(A), List.of(start(E1, 0)), Option.none(), 2));

        assertThat(admits(from, firstStart(Set.of(B), start(E1, 0), start(T2, 5)))).as("|isr| 1 = min(cf 2, |committed isr| 1)").isTrue();
    }

    @Test
    void firstStartOfTerm_afterARestoreWithoutAnyInSyncCopy_isRefused() {
        var from = restored(meta(B, B, T2, Set.of(), List.of(start(E1, 0)), Option.none(), 2));

        assertRefused(from, firstStart(Set.of(B), start(E1, 0), start(T2, 5)), "no in-sync copy can have answered");
    }

    @Test
    void firstStartOfTerm_thatChangesAnotherComponent_isRefused() {
        var starts = List.of(start(E1, 0), start(E2, 5), start(T2, 5));
        var from = advance(started(), meta(C, B, T2, ABC, List.of(start(E1, 0), start(E2, 5)), fence(B), 2));

        assertRefused(from, meta(C, B, T2, ABC, starts, fence(B), 2), "activeOwner becomes the owner");
        assertRefused(from, meta(A, A, T2, ABC, starts, fence(B), 2), "the owner is the committed one");
        assertRefused(from, meta(A, C, T2, ABC, starts, fence(B), 2), "the owner stays, whichever node is the active one");
        assertRefused(from, meta(C, C, T2_NEXT, ABC, List.of(start(E1, 0), start(E2, 5), start(T2_NEXT, 5)), fence(B), 2), "the epoch is the committed one");
        assertRefused(from, meta(C, C, T2_NEXT, ABC, starts, fence(B), 2), "the epoch stays, although the added start is of the committed one");
        assertRefused(from, meta(C, C, T2, ABC, starts, Option.none(), 2), "the fence stays");
        assertRefused(from, meta(C, C, T2, ABC, starts, fence(B), 3), "cf stays");
        assertRefused(from,
                      PartitionMetaValue.partitionMetaValue(C, C, T2, ABC, Set.of(A, B, C, D), starts, fence(B), 2, FIRST_REVISION),
                      "the replicas stay");
        assertThat(admits(from, meta(C, C, T2, ABC, starts, fence(B), 2))).as("the legal twin").isTrue();
    }

    //----- a term without a start: only a move, a bump into a later term and the first start leave it
    @Test
    void restartEpochBump_intoALaterTerm_needsNoCommittedStart() {
        assertThat(admits(moved(), meta(B, A, T2, ABC, List.of(start(E1, 0)), fence(A), 2))).as("e2 has no start and never gets one").isTrue();
    }

    @Test
    void isrShrink_beforeTheFirstStartOfTheTerm_isRefused() {
        assertRefused(inANewTerm(), meta(B, B, T2, AB, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2), "term 2 has no start");
    }

    @Test
    void isrExpand_beforeTheFirstStartOfTheTerm_isRefused() {
        var starts = List.of(start(E1, 0));
        var from = advance(begun(meta(A, A, E1, AB, starts, Option.none(), 2)), meta(A, A, T2, AB, starts, Option.none(), 2));

        assertRefused(from, meta(A, A, T2, ABC, starts, Option.none(), 2), "term 2 has no start");
    }

    @Test
    void cfRaise_beforeTheFirstStartOfTheTerm_isRefused() {
        assertRefused(inANewTerm(), meta(B, B, T2, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 3), "term 2 has no start");
    }

    @Test
    void isrShrink_atALaterEpochOfAStartedTerm_isAdmitted() {
        assertThat(admits(moved(), meta(B, A, E2, Set.of(A, B), List.of(start(E1, 0)), fence(A), 2))).as("e1 started the term of e2").isTrue();
    }

    @Test
    void isrExpand_atAnEpochWithoutItsStart_isRefusedAlthoughTheTermIsStarted() {
        var starts = List.of(start(E1, 0));
        var from = advance(begun(meta(A, A, E1, AB, starts, Option.none(), 1)), meta(B, A, E2, AB, starts, fence(A), 1));

        assertRefused(from, meta(B, A, E2, ABC, starts, fence(A), 1), "e1 started the term, but e2 has no start");
        assertThat(admits(from, meta(B, A, E2, Set.of(B), starts, fence(A), 1))).as("a shrink needs only the term's start").isTrue();
    }

    //----- the first write and the no-op
    @Test
    void firstWrite_ofAnActiveOwnerAlone_isAdmitted() {
        assertThat(kv.step(Option.none(), meta(A, A, E1, ABC, List.of(), Option.none(), 2))).as("a stream's first partition write").isTrue();
    }

    @Test
    void firstWrite_whoseIsrIsSmallerThanTheCf_isRefused() {
        assertThat(kv.step(Option.none(), meta(A, A, E1, Set.of(A), List.of(), Option.none(), 2))).as("|isr| 1 < cf 2").isFalse();
        assertThat(kv.sidePresent).isFalse();
    }

    /// Each refused value differs in one thing from the admitted one asserted last.
    @Test
    void firstWrite_outsideItsOwnRow_isRefused() {
        assertThat(kv.step(Option.none(), meta(A, A, E1, ABC, List.of(), Option.none(), 0))).as("cf 0").isFalse();
        assertThat(kv.step(Option.none(), meta(A, A, E1, Set.of(B, C), List.of(), Option.none(), 2))).as("owner A not in isr").isFalse();
        assertThat(kv.step(Option.none(), meta(A, A, E1, Set.of(A, B, D), List.of(), Option.none(), 2))).as("isr holds D, no replica").isFalse();
        assertThat(kv.step(Option.none(), meta(A, B, E1, ABC, List.of(), Option.none(), 2))).as("activeOwner B, owner A").isFalse();
        assertThat(kv.step(Option.none(), meta(A, A, E1, ABC, List.of(), fence(B), 2))).as("a pending fence").isFalse();
        assertThat(kv.sidePresent).isFalse();
        assertThat(kv.step(Option.none(), meta(A, A, E1, ABC, List.of(), Option.none(), 2))).as("the admitted value").isTrue();
    }

    @Test
    void firstWrite_withAStart_isRefused() {
        assertThat(kv.step(Option.none(), meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 2))).as("a start is a step of its own").isFalse();
        assertThat(kv.step(Option.none(), meta(A, A, E1, ABC, List.of(start(E1, 7)), Option.none(), 2))).as("at any offset").isFalse();
    }

    @Test
    void writeEqualToTheCommittedValue_isNotAStep() {
        var from = first();

        assertRefused(from, from, "no row of the table is a no-op");
    }

    //----- the revision: a step is admitted only at the committed revision + 1, whatever the other components say
    /// In-sync set {A}, the expand to {A,B} commits, B is shrunk away, back to {A}: every component but the revision has returned to the value
    /// the finish was built on. The leader stamps the late duplicate with a fresh read of the committed value, so the transaction's own
    /// comparison passes and only the revision tells the two states apart. Admitted, B would be in the in-sync set without the records written
    /// while it was out.
    @Test
    void duplicateIsrExpand_afterTheInSyncSetReturnedToItsOldValue_isRefused() {
        var alone = begun(meta(A, A, E1, Set.of(A), List.of(start(E1, 0)), Option.none(), 1));
        var finish = next(alone, meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 1));

        assertThat(kv.step(Option.some(alone), finish)).as("the expand commits once").isTrue();

        var shrunk = advance(finish, alone);

        assertThat(at(shrunk, alone.revision())).as("precondition: only the revision differs from the state the finish was built on").isEqualTo(alone);
        assertThat(kv.step(Option.some(shrunk), finish)).as("the late duplicate, compared with a fresh read of the committed value").isFalse();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
        assertThat(kv.step(Option.some(alone), finish)).as("the late duplicate, compared with the value it was built on").isFalse();
        assertThat(kv.stored()).as("the in-sync set is still {A}").isEqualTo(shrunk);
        assertThat(admits(shrunk, finish)).as("the legal twin: a new expand, built on the committed revision").isTrue();
    }

    /// One legal step per row of the table, each offered at the committed revision, at a jump of two, and one below: refused; then at the
    /// committed revision + 1: admitted. The revision is judged for every row, not only for the expand.
    @Test
    void everyRow_isAdmittedOnlyAtTheCommittedRevisionPlusOne() {
        var starts = List.of(start(E1, 0));

        assertOnlyTheNextRevision(first(), meta(B, A, E2, ABC, starts, fence(A), 2), "owner move");
        assertOnlyTheNextRevision(started(), meta(B, B, E3, ABC, List.of(start(E1, 0), start(E2, 5)), Option.none(), 2), "RestartEpochBump");
        assertOnlyTheNextRevision(first(), meta(A, A, E1, AB, starts, Option.none(), 2), "IsrShrink");
        assertOnlyTheNextRevision(begun(meta(A, A, E1, AB, starts, Option.none(), 2)), meta(A, A, E1, ABC, starts, Option.none(), 2), "FinishIsrExpand");
        assertOnlyTheNextRevision(moved(), meta(B, B, E2, ABC, List.of(start(E1, 0), start(E2, 5)), fence(A), 2), "CommitEpochStart");
        assertOnlyTheNextRevision(first(), meta(A, A, E1, ABC, starts, Option.none(), 3), "CfRaise");
        assertOnlyTheNextRevision(committed(meta(A, A, E1, ABC, List.of(), Option.none(), 2)), meta(A, A, E1, ABC, starts, Option.none(), 2), "CommitFirstStartOfTerm");
    }

    private void assertOnlyTheNextRevision(PartitionMetaValue from, PartitionMetaValue to, String row) {
        for (var wrong : List.of(from.revision() - 1, from.revision(), from.revision() + 2)) {
            assertThat(kv.step(Option.some(from), at(to, wrong))).as("%s at revision %d over %d", row, wrong, from.revision()).isFalse();
            assertThat(kv.stored()).as("%s: the committed value is untouched", row).isEqualTo(from);
        }

        assertThat(admits(from, to)).as("%s at the committed revision + 1", row).isTrue();
        kv = new StreamsKvHarness();
    }

    /// There is no committed revision to follow, so a first write is judged by its row alone. A restore relies on it: it installs a backed-up
    /// value, whose revision is whatever the old cluster had reached, as a first write.
    @Test
    void firstWrite_atAnyRevision_isAdmitted_andTheNextStepFollowsIt() {
        var restored = at(meta(A, A, E1, ABC, List.of(start(E1, 0)), Option.none(), 2), 41L);

        begun(restored);
        assertOnlyTheNextRevision(restored, meta(A, A, E1, AB, List.of(start(E1, 0)), Option.none(), 2), "IsrShrink after a restore");
    }
}
