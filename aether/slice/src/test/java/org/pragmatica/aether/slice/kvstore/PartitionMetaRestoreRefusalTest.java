// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.PartitionMetaTransitions.RestoreRefusal;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// What a restore refuses to install (#2981, `PartitionMetaValue.restoreRefusal`). Two sides: every refusal class is hit by a value that differs from
/// an installable twin in that one rule, both judged through the real applier under the witnessed restore decision; and no value the committed
/// steps can reach is refused, shown by walking the table itself, not by picked values.
class PartitionMetaRestoreRefusalTest {
    private static final StorageId A = id(1);
    private static final StorageId B = id(2);
    private static final StorageId C = id(3);
    private static final StorageId D = id(4);
    private static final OwnerEpoch E1 = epoch(1);
    private static final OwnerEpoch E2 = epoch(2);
    private static final OwnerEpoch E3 = epoch(3);
    /// The first epoch of the term after the one of E1-E3.
    private static final OwnerEpoch T2 = epoch(2, 1);
    private static final Set<StorageId> AB = Set.of(A, B);
    private static final Set<StorageId> ABC = Set.of(A, B, C);
    private static final Option<FenceTarget> NO_FENCE = Option.none();
    private static final List<PartitionEpochStart> TWO_STARTS = List.of(start(E1, 0), start(E2, 5));
    private static final long REVISION = 7L;
    private static final BackupRestoreValue RESTORING = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS,
                                                                                              "lineage",
                                                                                              1L,
                                                                                              1L,
                                                                                              "commit");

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
        return PartitionMetaValue.partitionMetaValue(owner, activeOwner, epoch, isr, ABC, starts, pendingFence, cf, REVISION);
    }

    /// A value of its own store: the restore's transaction into an absent key.
    private static boolean restores(PartitionMetaValue value) {
        var kv = new StreamsKvHarness();

        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision commits").isTrue();

        var accepted = kv.restoreStep(Option.some(RESTORING), Option.none(), value);

        assertThat(kv.stored()).as("installed unchanged or not at all").isEqualTo(accepted ? value : null);

        return accepted;
    }

    private static void assertRefusedOnlyAs(RestoreRefusal reason, PartitionMetaValue refused, PartitionMetaValue twin) {
        assertThat(refused.restoreRefusal()).isEqualTo(Option.some(reason));
        assertThat(restores(refused)).as("the applier refuses: " + reason.message()).isFalse();
        assertThat(twin.restoreRefusal()).as("the twin").isEqualTo(Option.none());
        assertThat(restores(twin)).as("the applier installs the twin").isTrue();
    }

    private static void assertInstalled(PartitionMetaValue value) {
        assertThat(value.restoreRefusal()).isEqualTo(Option.none());
        assertThat(restores(value)).as("the applier installs it").isTrue();
    }

    //----- one test per refusal class
    @Test
    void aCfBelowOne_isRefused() {
        assertRefusedOnlyAs(RestoreRefusal.CF_BELOW_ONE,
                            meta(B, B, E2, AB, TWO_STARTS, NO_FENCE, 0),
                            meta(B, B, E2, AB, TWO_STARTS, NO_FENCE, 1));
    }

    @Test
    void anIsrMemberOutsideTheReplicas_isRefused() {
        assertRefusedOnlyAs(RestoreRefusal.ISR_OUTSIDE_REPLICAS,
                            meta(B, B, E2, Set.of(B, D), TWO_STARTS, NO_FENCE, 2),
                            meta(B, B, E2, Set.of(B, C), TWO_STARTS, NO_FENCE, 2));
    }

    @Test
    void anOwnerOutsideTheReplicas_isRefused() {
        assertRefusedOnlyAs(RestoreRefusal.OWNER_NOT_A_REPLICA,
                            meta(D, B, E3, AB, TWO_STARTS, fence(B), 2),
                            meta(C, B, E3, AB, TWO_STARTS, fence(B), 2));
    }

    @Test
    void anActiveOwnerOutsideTheReplicas_isRefused() {
        assertRefusedOnlyAs(RestoreRefusal.ACTIVE_OWNER_NOT_A_REPLICA,
                            meta(B, D, E3, AB, TWO_STARTS, fence(D), 2),
                            meta(B, C, E3, AB, TWO_STARTS, fence(C), 2));
    }

    @Test
    void aStartedEpochUnderAnotherActiveOwner_isRefused() {
        assertRefusedOnlyAs(RestoreRefusal.STARTED_UNDER_ANOTHER_OWNER,
                            meta(B, A, E2, AB, TWO_STARTS, fence(A), 2),
                            meta(B, B, E2, AB, TWO_STARTS, fence(A), 2));
    }

    /// A lost copy takes a member out of `isr`, the owner included and down to none, and leaves the epoch started: such a value is legal.
    @Test
    void aStartedEpochWithItsOwnerOutsideTheIsr_isInstalled() {
        assertInstalled(meta(B, B, E2, Set.of(), TWO_STARTS, NO_FENCE, 2));
        assertInstalled(meta(B, B, E2, Set.of(A, C), TWO_STARTS, NO_FENCE, 2));
    }

    @Test
    void startEpochsThatDoNotStrictlyRise_areRefused() {
        assertRefusedOnlyAs(RestoreRefusal.START_EPOCHS_NOT_RISING,
                            meta(B, B, E3, AB, List.of(start(E2, 0), start(E1, 5)), NO_FENCE, 2),
                            meta(B, B, E3, AB, List.of(start(E1, 0), start(E2, 5)), NO_FENCE, 2));
        assertRefusedOnlyAs(RestoreRefusal.START_EPOCHS_NOT_RISING,
                            meta(B, B, E2, AB, List.of(start(E2, 0), start(E2, 5)), NO_FENCE, 2),
                            meta(B, B, E2, AB, List.of(start(E1, 0), start(E2, 5)), NO_FENCE, 2));
    }

    @Test
    void startOffsetsThatDecrease_areRefused() {
        assertRefusedOnlyAs(RestoreRefusal.START_OFFSETS_DECREASE,
                            meta(B, B, E2, AB, List.of(start(E1, 5), start(E2, 4)), NO_FENCE, 2),
                            meta(B, B, E2, AB, List.of(start(E1, 5), start(E2, 5)), NO_FENCE, 2));
        assertRefusedOnlyAs(RestoreRefusal.START_OFFSETS_DECREASE,
                            meta(B, B, E2, AB, List.of(start(E2, -1)), NO_FENCE, 2),
                            meta(B, B, E2, AB, List.of(start(E2, 0)), NO_FENCE, 2));
    }

    @Test
    void aStartAboveTheCommittedEpoch_isRefused() {
        assertRefusedOnlyAs(RestoreRefusal.START_AFTER_EPOCH,
                            meta(B, B, E1, AB, List.of(start(E2, 5)), NO_FENCE, 2),
                            meta(B, B, E2, AB, List.of(start(E2, 5)), NO_FENCE, 2));
    }

    @Test
    void aPendingFenceNoStepLeaves_isRefused() {
        // Not started: the fence is the active owner, exactly when that is another node.
        assertRefusedOnlyAs(RestoreRefusal.PENDING_FENCE_MISMATCH,
                            meta(B, A, E3, AB, TWO_STARTS, NO_FENCE, 2),
                            meta(B, A, E3, AB, TWO_STARTS, fence(A), 2));
        assertRefusedOnlyAs(RestoreRefusal.PENDING_FENCE_MISMATCH,
                            meta(B, B, E3, AB, TWO_STARTS, fence(A), 2),
                            meta(B, B, E3, AB, TWO_STARTS, NO_FENCE, 2));
        // Started: the kept fence names another replica, never the owner itself or a stranger.
        assertRefusedOnlyAs(RestoreRefusal.PENDING_FENCE_MISMATCH,
                            meta(B, B, E2, AB, TWO_STARTS, fence(B), 2),
                            meta(B, B, E2, AB, TWO_STARTS, fence(C), 2));
        assertRefusedOnlyAs(RestoreRefusal.PENDING_FENCE_MISMATCH,
                            meta(B, B, E2, AB, TWO_STARTS, fence(D), 2),
                            meta(B, B, E2, AB, TWO_STARTS, fence(A), 2));
    }

    //----- no reachable value is refused
    /// Breadth-first from every legal first write over a universe of 3 replicas, 3 epochs in 2 terms, offsets 0-1 and cf 1-3. A step is whatever the
    /// production table admits among ALL shapes of the universe, under every lineage with rising epochs. The revision takes no part in the table
    /// and stays fixed.
    @Test
    void noValueTheCommittedStepsReach_isRefused() {
        var universe = new Universe();
        var reached = reachable(universe);

        assertThat(reached).as("reachable values a restore would refuse").allMatch(value -> value.restoreRefusal().isEmpty());

        // The walk is only worth something if it reached the states the rules had to be careful about.
        assertReached(reached, "owner outside isr", value -> !value.isr().contains(value.owner()));
        assertReached(reached, "active owner outside isr", value -> !value.isr().contains(value.activeOwner()));
        assertReached(reached,
                      "the same node owner and active owner, outside isr",
                      value -> value.owner().equals(value.activeOwner()) && !value.isr().contains(value.owner()));
        assertReached(reached, "a fence kept after CommitEpochStart", value -> isStarted(value) && value.pendingFence().isPresent());
        assertReached(reached, "three starts", value -> value.epochStarts().size() == 3);
        assertReached(reached, "cf 3", value -> value.cf() == 3);
        assertReached(reached, "a later term without a start", value -> value.epoch().equals(T2) && value.epochStarts().size() == 2);
        assertReached(reached, "a first start of a term that adds an older one", value -> value.epochStarts().equals(List.of(start(E2, 1), start(T2, 1))));
    }

    private static void assertReached(Collection<PartitionMetaValue> reached, String what, Predicate<PartitionMetaValue> state) {
        assertThat(reached.stream().anyMatch(state)).as("the walk reaches " + what).isTrue();
    }

    private static boolean isStarted(PartitionMetaValue value) {
        return value.epochStarts()
                    .stream()
                    .anyMatch(start -> start.epoch()
                                            .equals(value.epoch()));
    }

    private static Set<PartitionMetaValue> reachable(Universe universe) {
        var reached = new HashSet<PartitionMetaValue>();
        var frontier = new ArrayDeque<PartitionMetaValue>();

        universe.lineages()
                .flatMap(lineage -> universe.shapes(lineage).stream())
                .filter(value -> PartitionMetaTransitions.admits(Option.none(), value))
                .filter(reached::add)
                .forEach(frontier::add);

        while (!frontier.isEmpty()) {
            var from = Option.some(frontier.remove());

            universe.lineages()
                    .flatMap(lineage -> universe.shapes(lineage).stream())
                    .filter(to -> PartitionMetaTransitions.admits(from, to))
                    .filter(reached::add)
                    .forEach(frontier::add);
        }

        return reached;
    }

    /// Every combination of the components other than the lineage, built once per lineage.
    private static final class Universe {
        private static final List<StorageId> NODES = List.of(A, B, C);
        private static final List<OwnerEpoch> EPOCHS = List.of(E1, E2, T2);
        private static final List<Set<StorageId>> ISRS = IntStream.range(0, 8).mapToObj(Universe::subset).toList();
        private static final List<Option<FenceTarget>> FENCES = Stream.concat(Stream.of(NO_FENCE),
                                                                              NODES.stream().map(PartitionMetaRestoreRefusalTest::fence))
                                                                      .toList();
        private static final List<List<PartitionEpochStart>> LINEAGES = EPOCHS.stream()
                                                                              .reduce(List.of(List.of()), Universe::extended, (_, later) -> later);

        private final Map<List<PartitionEpochStart>, List<PartitionMetaValue>> shapes = new HashMap<>();

        private static Set<StorageId> subset(int bits) {
            return Set.copyOf(IntStream.range(0, 3).filter(at -> (bits >> at & 1) == 1).mapToObj(NODES::get).toList());
        }

        Stream<List<PartitionEpochStart>> lineages() {
            return LINEAGES.stream();
        }

        /// Every lineage so far, without a start of `epoch` and with one at each offset.
        private static List<List<PartitionEpochStart>> extended(List<List<PartitionEpochStart>> lineages, OwnerEpoch epoch) {
            return lineages.stream()
                           .flatMap(lineage -> Stream.of(lineage, append(lineage, start(epoch, 0)), append(lineage, start(epoch, 1))))
                           .toList();
        }

        private static List<PartitionEpochStart> append(List<PartitionEpochStart> committed, PartitionEpochStart start) {
            return Stream.concat(committed.stream(), Stream.of(start)).toList();
        }

        List<PartitionMetaValue> shapes(List<PartitionEpochStart> lineage) {
            return shapes.computeIfAbsent(lineage, Universe::build);
        }

        private static List<PartitionMetaValue> build(List<PartitionEpochStart> lineage) {
            var values = new ArrayList<PartitionMetaValue>();

            for (var owner : NODES) {
                for (var activeOwner : NODES) {
                    for (var epoch : EPOCHS) {
                        for (var isr : ISRS) {
                            for (var fence : FENCES) {
                                IntStream.rangeClosed(1, 3)
                                         .mapToObj(cf -> meta(owner, activeOwner, epoch, isr, lineage, fence, cf))
                                         .forEach(values::add);
                            }
                        }
                    }
                }
            }

            return values;
        }
    }
}
