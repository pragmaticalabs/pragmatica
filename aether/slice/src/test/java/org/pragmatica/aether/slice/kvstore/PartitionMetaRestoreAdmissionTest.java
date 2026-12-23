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

/// Which transaction may install a backed-up `PartitionMetaValue` that is no legal first write (#2981): only one that witnesses the committed
/// restore decision while that decision admits restore writes, and only into an absent key. The value goes in unchanged. Every other writer keeps
/// the first-write rule. All cases run through a real `KVStore` applier.
class PartitionMetaRestoreAdmissionTest {
    private static final StorageId A = id(1);
    private static final StorageId B = id(2);
    private static final StorageId C = id(3);
    private static final OwnerEpoch E1 = epoch(1);
    private static final OwnerEpoch E2 = epoch(2);
    private static final OwnerEpoch E3 = epoch(3);
    private static final Set<StorageId> ABC = Set.of(A, B, C);
    private static final long BACKED_UP_REVISION = 7L;
    private static final BackupRestoreValue RESTORING = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS,
                                                                                              "lineage",
                                                                                              1L,
                                                                                              1L,
                                                                                              "commit");
    private static final BackupRestoreValue ABANDONING = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS,
                                                                                               "lineage",
                                                                                               1L,
                                                                                               1L,
                                                                                               "commit",
                                                                                               Option.none(),
                                                                                               true,
                                                                                               0L);

    /// Owner B, promoted from A at epoch 2 and restarted at 3: three committed starts, and the fence CommitEpochStart keeps.
    private static final PartitionMetaValue THREE_STARTS = meta(B,
                                                                E3,
                                                                Set.of(A, B),
                                                                List.of(start(E1, 0), start(E2, 5), start(E3, 9)),
                                                                Option.some(FenceTarget.fenceTarget(A)),
                                                                BACKED_UP_REVISION);

    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static StorageId id(int n) {
        return StorageId.storageId("00000000-0000-0000-0000-00000000000" + n).unwrap();
    }

    private static OwnerEpoch epoch(int seq) {
        return OwnerEpoch.ownerEpoch(1, seq).unwrap();
    }

    private static PartitionEpochStart start(OwnerEpoch epoch, long offset) {
        return PartitionEpochStart.partitionEpochStart(epoch, offset);
    }

    private static PartitionMetaValue meta(StorageId owner,
                                           OwnerEpoch epoch,
                                           Set<StorageId> isr,
                                           List<PartitionEpochStart> starts,
                                           Option<FenceTarget> pendingFence,
                                           long revision) {
        return PartitionMetaValue.partitionMetaValue(owner, owner, epoch, isr, ABC, starts, pendingFence, 2, revision);
    }

    private void committedMarker(BackupRestoreValue marker) {
        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision commits").isTrue();

        if (!marker.equals(RESTORING)) {
            assertThat(kv.mark(Option.some(RESTORING), marker)).as("setup: the decision moves on").isTrue();
        }
    }

    private void assertNothingInstalled() {
        assertThat(kv.stored()).as("nothing is installed").isNull();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
    }

    @Test
    void aPartitionMetaWithThreeEpochStartsAndAFence_isInstalledUnchangedByTheRestore() {
        committedMarker(RESTORING);

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), THREE_STARTS)).as("the restore installs the backed-up value").isTrue();
        assertThat(kv.stored()).isEqualTo(THREE_STARTS);
        assertThat(kv.sidePresent).isTrue();
    }

    /// The state a lost-copy removal leaves: one in-sync copy at `cf` 2. The restore must not lose it.
    @Test
    void aPartitionMetaWithAnIsrBelowItsCf_isInstalledUnchanged() {
        var belowCf = meta(A, E1, Set.of(A), List.of(start(E1, 0)), Option.none(), BACKED_UP_REVISION);

        committedMarker(RESTORING);

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), belowCf)).as("the restore installs an ISR below cf").isTrue();
        assertThat(kv.stored()).isEqualTo(belowCf);
    }

    @Test
    void aLeaderTransactionWithoutTheWitness_isRefusedDuringTheRestore() {
        committedMarker(RESTORING);

        assertThat(kv.step(Option.none(), THREE_STARTS)).as("no witness, so the first-write rule").isFalse();
        assertNothingInstalled();
    }

    @Test
    void aPlainPut_isDroppedDuringTheRestore() {
        committedMarker(RESTORING);
        kv.put(THREE_STARTS);

        assertThat(kv.stored()).isNull();
    }

    /// The replacement expects the committed value and carries its revision + 1, so only the absent-key condition can refuse it.
    @Test
    void theRestoreAdmission_doesNotReachAPresentKey() {
        var committed = meta(A, E1, ABC, List.of(start(E1, 0)), Option.none(), BACKED_UP_REVISION - 1);

        committedMarker(RESTORING);
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), committed)).as("setup: a legal first write").isTrue();

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.some(committed), THREE_STARTS)).as("a present key keeps the step rule").isFalse();
        assertThat(kv.stored()).isEqualTo(committed);
        assertThat(kv.sidePresent).isFalse();
    }

    @Test
    void theRestoreAdmission_endsWithTheTerminalDecision() {
        committedMarker(RESTORING.restored());

        assertThat(kv.restoreStep(Option.some(RESTORING.restored()), Option.none(), THREE_STARTS)).as("witnesses the terminal decision").isFalse();
        assertNothingInstalled();
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), THREE_STARTS)).as("witnesses the decision it replaced").isFalse();
        assertNothingInstalled();
    }

    @Test
    void theRestoreAdmission_isNotGivenWhileTheRestoreIsAbandoned() {
        committedMarker(ABANDONING);

        assertThat(kv.restoreStep(Option.some(ABANDONING), Option.none(), THREE_STARTS)).isFalse();
        assertNothingInstalled();
    }

    @Test
    void theRestoreAdmission_needsACommittedDecision() {
        assertThat(kv.restoreStep(Option.none(), Option.none(), THREE_STARTS)).as("witnesses that no decision exists").isFalse();
        assertNothingInstalled();
    }

    /// An in-progress decision that is not the committed one is refused before the admission is asked: the witness compares the whole decision.
    @Test
    void theRestoreAdmission_isNotGivenToAForeignAuthority() {
        var otherLineage = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS, "other-lineage", 1L, 1L, "commit");
        var otherCommit = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS, "lineage", 1L, 1L, "other-commit");

        committedMarker(RESTORING);

        assertThat(kv.restoreStep(Option.some(otherLineage), Option.none(), THREE_STARTS)).as("another lineage").isFalse();
        assertNothingInstalled();
        assertThat(kv.restoreStep(Option.some(otherCommit), Option.none(), THREE_STARTS)).as("another commit").isFalse();
        assertNothingInstalled();
    }
}
