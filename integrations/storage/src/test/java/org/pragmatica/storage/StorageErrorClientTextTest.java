// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #2108: a type that embeds another cause's text must keep what that cause hides out of its own client text. Each row
/// builds a type around a held cause whose `message()` carries the marker (a throwable's printed stack trace) and whose
/// `clientMessage()` hides it; the marker must reach `message()` (logs) and must not reach `clientMessage()` (clients).
/// The fail-stop and epoch-write rows are produced by the log itself, from a sidecar writer that fails with the held cause.
class StorageErrorClientTextTest {
    private static final String MARKER = "MARKER-2108-held-cause-detail";
    private static final Throwable THROWN = new RuntimeException(MARKER);
    private static final Cause HELD = Causes.fromThrowable(THROWN);
    private static final AppendLog.EpochOrder ANY_ORDER = (_, _) -> true;

    @TempDir
    Path dir;

    private Map<String, Cause> table() {
        var table = new LinkedHashMap<String, Cause>();

        table.put("CompressionError.CompressionFailed", new CompressionError.CompressionFailed(THROWN));
        table.put("CompressionError.DecompressionFailed", new CompressionError.DecompressionFailed(THROWN));
        table.put("ContentStoreError.ChunkStoreFailed", new ContentStoreError.ChunkStoreFailed(3, HELD));
        table.put("EncryptionError.EncryptionFailed", new EncryptionError.EncryptionFailed(THROWN));
        table.put("EncryptionError.DecryptionFailed", new EncryptionError.DecryptionFailed(THROWN));
        table.put("SnapshotError.DirectoryCreateFailed", new SnapshotError.DirectoryCreateFailed(THROWN));
        table.put("SnapshotError.WriteFailed", new SnapshotError.WriteFailed(THROWN));
        table.put("SnapshotError.ReadFailed", new SnapshotError.ReadFailed(THROWN));
        table.put("SnapshotError.ParseFailed", new SnapshotError.ParseFailed(THROWN));
        table.put("SnapshotError.RoundTripFailed", new SnapshotError.RoundTripFailed(HELD));
        table.put("SnapshotError.PruneFailed", new SnapshotError.PruneFailed(THROWN));
        table.put("AnchorError.AnchorCorrupt",
                  AnchorError.AnchorCorrupt.anchorCorrupt(TierLevel.LOCAL_DISK, anchorName(), 7L, HELD));
        table.put("DefaultStorageInstance.RequiredTierFailed",
                  DefaultStorageInstance.RequiredTierFailed.requiredTierFailed(List.of(), HELD));
        table.put("AppendLog.WalError.EpochWriteFailed", epochWriteFailed());
        table.put("AppendLog.WalError.FailStopped", failStopped());

        return table;
    }

    private static AnchorName anchorName() {
        return AnchorName.anchorName("main").unwrap();
    }

    private AppendLog failingLog() {
        Fn2<Result<Unit>, Path, byte[]> failing = (_, _) -> HELD.result();

        return AppendLog.open(dir.resolve("p.log"), AppendLog.TornTailSink.logOnly(), failing).unwrap();
    }

    private Cause epochWriteFailed() {
        var wal = failingLog();
        var failure = wal.recordEpochStart(epochKey(), 0L, ANY_ORDER);

        wal.close();

        return failure.fold(cause -> cause, _ -> fail("the sidecar write was injected to fail"));
    }

    private Cause failStopped() {
        var wal = failingLog();

        wal.write(0, "a".getBytes(StandardCharsets.UTF_8), 1L, epochKey(), ANY_ORDER);

        var refused = wal.write(1, "b".getBytes(StandardCharsets.UTF_8), 1L);

        wal.close();

        return refused.fold(cause -> cause, _ -> fail("the log must be fail-stopped"));
    }

    private static AppendLog.EpochKey epochKey() {
        return AppendLog.EpochKey.epochKey("1").unwrap();
    }

    @Test
    void heldCauseControl_carriesTheMarkerInItsMessageAndHidesItInItsClientMessage() {
        assertThat(HELD.message()).contains(MARKER);
        assertThat(HELD.clientMessage()).doesNotContain(MARKER);
    }

    @Test
    void logProducedRows_areTheTypesTheyClaimToBe() {
        var table = table();

        assertThat(table.get("AppendLog.WalError.EpochWriteFailed")).isInstanceOf(AppendLog.WalError.EpochWriteFailed.class);
        assertThat(table.get("AppendLog.WalError.FailStopped")).isInstanceOf(AppendLog.WalError.FailStopped.class);
    }

    @Test
    void everyFixedType_keepsTheHeldCausesMarkerOutOfItsClientMessage() {
        var table = table();

        assertThat(table).isNotEmpty();

        for (var row : table.entrySet()) {
            assertThat(row.getValue().message()).as(row.getKey() + " message()").contains(MARKER);
            assertThat(row.getValue().clientMessage()).as(row.getKey() + " clientMessage()").doesNotContain(MARKER);
        }
    }

    /// #4197: the volume-full refusal names the volume's byte counts in its log text only, and says it is worth retrying.
    @Test
    void storageFull_keepsVolumeSizesOutOfItsClientMessageAndIsRetryable() {
        var full = StorageError.StorageFull.storageFull(123_456L, 7_890L, 654_321L);

        assertThat(full.message()).contains("123456").contains("7890").contains("654321");
        assertThat(full.clientMessage()).doesNotContain("123456").doesNotContain("7890").doesNotContain("654321");
        assertThat(full.isTransient()).isTrue();
        assertThat(full.isTerminal()).isFalse();
    }
}
