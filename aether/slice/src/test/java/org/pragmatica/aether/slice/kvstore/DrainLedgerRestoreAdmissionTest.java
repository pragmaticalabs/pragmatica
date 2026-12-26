// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The restore admission gives a drain ledger nothing (#2981): it is no part of a backup, so a ledger that is no legal first write is refused by
/// name under the committed restore decision too, and a legal first write stays one.
class DrainLedgerRestoreAdmissionTest {
    private static final BackupRestoreValue RESTORING = BackupRestoreValue.backupRestoreValue(BackupRestoreOutcome.IN_PROGRESS,
                                                                                              "lineage",
                                                                                              1L,
                                                                                              1L,
                                                                                              "commit");
    private static final DrainEnd END = DrainEnd.drainEnd(NodeId.nodeId("core-3").unwrap(),
                                                          AcceptId.acceptId(UUID.randomUUID()),
                                                          11L,
                                                          EndCause.CANCELLED,
                                                          false,
                                                          11L);
    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
        assertThat(kv.mark(Option.none(), RESTORING)).as("setup: the restore decision commits").isTrue();
    }

    @Test
    void aLedgerThatIsNoFirstWrite_isRefusedByNameDuringTheRestore() {
        var ledger = DrainLedger.drainLedger(List.of(), List.of(END));

        assertThat(ledger.restoreRefusal()).isEqualTo(Option.some(DrainLedger.NOT_BACKED_UP));
        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), ledger)).as("a first ledger carries no ends").isFalse();
        assertThat(kv.stored()).isNull();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
    }

    @Test
    void aLegalFirstLedger_staysAdmittedDuringTheRestore() {
        var ledger = DrainLedger.drainLedger(List.of(), List.of());

        assertThat(kv.restoreStep(Option.some(RESTORING), Option.none(), ledger)).as("the first-write rule still holds").isTrue();
        assertThat(kv.stored()).isEqualTo(ledger);
    }
}
