// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.DeclaredLossValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A committed record of a declared loss is never replaced, and may be removed; judged by a real `KVStore`.
class StreamsDeclaredLossRecordTest {
    private static final StorageId A = StorageId.storageId("00000000-0000-0000-0000-000000000001").unwrap();
    private static final StorageId B = StorageId.storageId("00000000-0000-0000-0000-000000000002").unwrap();
    private static final DeclaredLossValue LOSS = DeclaredLossValue.declaredLossValue(5L, Set.of(A, B));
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

    @Test
    void committedMark_isNeverReplaced() {
        assertThat(kv.step(Option.none(), LOSS)).as("the first write").isTrue();
        assertThat(kv.step(Option.some(LOSS), DeclaredLossValue.declaredLossValue(5L, Set.of(A)))).as("other ids").isFalse();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
        assertThat(kv.step(Option.some(LOSS), DeclaredLossValue.declaredLossValue(6L, Set.of(A, B)))).as("another start").isFalse();
        assertThat(kv.step(Option.some(LOSS), LOSS)).as("the same record again").isFalse();
        assertThat(kv.stored()).isEqualTo(LOSS);
    }

    @Test
    void committedMark_mayBeRemoved() {
        assertThat(kv.step(Option.none(), LOSS)).isTrue();
        assertThat(kv.remove(LOSS)).isTrue();
        assertThat(kv.stored()).isNull();
    }

    @Test
    void restore_installsAMark_butReplacesNone() {
        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision").isTrue();
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), LOSS)).isTrue();
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.some(LOSS), DeclaredLossValue.declaredLossValue(6L, Set.of(A)))).isFalse();
        assertThat(kv.stored()).isEqualTo(LOSS);
    }
}
