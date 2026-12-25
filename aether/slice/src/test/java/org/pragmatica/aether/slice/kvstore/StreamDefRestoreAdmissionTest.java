// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamSettings;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A restore installs every legal STATE of a stream definition, not only a legal beginning (#2981): a tombstoned definition goes in as it was
/// backed up, because it keeps an old stream identity from coming back. Only the committed restore decision gives that admission, and only while
/// it admits restore writes. All cases run through a real `KVStore` applier.
class StreamDefRestoreAdmissionTest {
    private static final StreamAddress ADDRESS = StreamAddress.streamAddress("orders:events:1.0.0").unwrap();
    private static final BackupRestoreValue RESTORING = decision("lineage", "commit");
    private static final StreamDefValue TOMBSTONED = def(4, 3, 2, StreamLifecycleState.TOMBSTONED);

    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static BackupRestoreValue decision(String lineage, String commit) {
        return BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS, lineage, 1L, 1L, commit);
    }

    private static StreamDefValue def(int partitions, int rf, int cf, StreamLifecycleState state) {
        var retention = RetentionPolicy.retentionPolicy(Option.none(), Option.none(), Option.some(100L), false, RetentionCombinator.ANY);

        var settings = StreamSettings.streamSettings(1_048_576L, ConsistencyMode.EVENTUAL, StreamCompression.NONE, Option.none(), Option.none());

        return StreamDefValue.streamDefValue(ADDRESS, partitions, rf, cf, "streams", retention, state, 1_700_000_000_000L, 7L, settings);
    }

    private void restoreStarts() {
        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision commits").isTrue();
    }

    private void assertNothingInstalled() {
        assertThat(kv.stored()).as("nothing is installed").isNull();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
    }

    @Test
    void aTombstonedDefinition_isInstalledUnchangedByTheRestore() {
        restoreStarts();

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), TOMBSTONED)).as("the restore installs the tombstone").isTrue();
        assertThat(kv.stored()).isEqualTo(TOMBSTONED);
        assertThat(kv.sidePresent).isTrue();
    }

    @Test
    void aTombstonedDefinition_isRefusedOutsideARestore() {
        assertThat(kv.step(Option.none(), TOMBSTONED)).as("no restore").isFalse();
        assertNothingInstalled();

        restoreStarts();
        assertThat(kv.step(Option.none(), TOMBSTONED)).as("a restore runs, but the transaction does not witness it").isFalse();
        assertNothingInstalled();
    }

    @Test
    void aTombstonedDefinition_isRefusedAfterTheRestoreEnded() {
        restoreStarts();
        assertThat(kv.mark(Option.some(RESTORING), RESTORING.restored())).as("setup: the restore ends").isTrue();

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), TOMBSTONED)).as("a late transaction of the ended restore").isFalse();
        assertNothingInstalled();
        assertThat(kv.restoreStep(Option.some(RESTORING.restored()), Option.none(), TOMBSTONED)).as("witnesses the terminal decision").isFalse();
        assertNothingInstalled();
    }

    @Test
    void aTombstonedDefinition_isRefusedUnderAForeignAuthority() {
        restoreStarts();

        assertThat(kv.restoreStep(Option.some(decision("other-lineage", "commit")), Option.none(), TOMBSTONED)).as("another lineage").isFalse();
        assertNothingInstalled();
        assertThat(kv.restoreStep(Option.some(decision("lineage", "other-commit")), Option.none(), TOMBSTONED)).as("another commit").isFalse();
        assertNothingInstalled();
    }

    /// The tombstone expects the committed definition, so only the step rule can judge it: `rf` falls.
    @Test
    void aPresentDefinition_keepsTheStepRuleDuringTheRestore() {
        var live = def(4, 3, 2, StreamLifecycleState.ACTIVE);

        restoreStarts();
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), live)).as("setup: an active definition is restored").isTrue();

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.some(live), def(4, 2, 2, StreamLifecycleState.TOMBSTONED))).as("rf 3 -> 2").isFalse();
        assertThat(kv.stored()).isEqualTo(live);
        assertThat(kv.sidePresent).isFalse();
    }

    //----- one test per refusal, each with the legal twin that differs in one component
    private static void assertRefusedOnlyAs(StreamDefRestoreRefusal reason, StreamDefValue refused, StreamDefValue twin) {
        assertThat(refused.restoreRefusal()).isEqualTo(Option.some(reason));
        assertThat(restores(refused)).as("the applier refuses: " + reason.message()).isFalse();
        assertThat(twin.restoreRefusal()).as("the twin").isEqualTo(Option.none());
        assertThat(restores(twin)).as("the applier installs the twin").isTrue();
    }

    /// Whether a restore installs `value` in a store of its own.
    private static boolean restores(StreamDefValue value) {
        var kv = new StreamsKvHarness();

        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision commits").isTrue();

        var accepted = kv.restoreStep(Option.some(RESTORING), Option.none(), value);

        assertThat(kv.stored()).as("installed unchanged or not at all").isEqualTo(accepted ? value : null);

        return accepted;
    }

    @Test
    void anUnknownState_isRefused() {
        assertRefusedOnlyAs(StreamDefRestoreRefusal.STATE_UNKNOWN,
                            def(4, 3, 2, StreamLifecycleState.UNKNOWN),
                            def(4, 3, 2, StreamLifecycleState.ACTIVE));
    }

    @Test
    void aTombstoneWithoutPartitions_isRefused() {
        assertRefusedOnlyAs(StreamDefRestoreRefusal.PARTITIONS_BELOW_ONE,
                            def(0, 3, 2, StreamLifecycleState.TOMBSTONED),
                            def(1, 3, 2, StreamLifecycleState.TOMBSTONED));
    }

    @Test
    void aTombstoneWithAnRfBelowOne_isRefused() {
        assertRefusedOnlyAs(StreamDefRestoreRefusal.RF_BELOW_ONE,
                            def(4, 0, 1, StreamLifecycleState.TOMBSTONED),
                            def(4, 1, 1, StreamLifecycleState.TOMBSTONED));
    }

    @Test
    void aTombstoneWithACfBelowOne_isRefused() {
        assertRefusedOnlyAs(StreamDefRestoreRefusal.CF_BELOW_ONE,
                            def(4, 3, 0, StreamLifecycleState.TOMBSTONED),
                            def(4, 3, 1, StreamLifecycleState.TOMBSTONED));
    }
}
