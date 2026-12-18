package org.pragmatica.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// Ruling C-A2-2, the enforcer in isolation: the tail index writes a staged entry only through the synced position it is handed,
/// whatever was staged. Staging alone never reaches the sidecar.
class AppendLogTailIndexPublishGateTest {
    private static final long SPAN = 1L << TailIndex.SPAN_SHIFT;
    private static final long UNSYNCED_FRAME = 3 * SPAN + 100;
    private static final long SYNCED_FRAME = SPAN + 100;

    @TempDir
    Path dir;

    @Test
    void stagedEntries_doNotReachTheSidecarBeforeAForce() {
        var index = emptyIndex();

        index.stage(1, SYNCED_FRAME);

        assertThat(sidecarBytes()).isZero();
    }

    @Test
    void publishThrough_writesOnlyTheEntriesBelowTheSyncedPosition() {
        var index = emptyIndex();

        index.stage(1, SYNCED_FRAME);
        index.stage(2, UNSYNCED_FRAME);
        index.publishThrough(SYNCED_FRAME + 1);

        assertThat(sidecarBytes()).as("the entry above the synced position stays staged").isEqualTo(TailIndex.ENTRY_BYTES);
    }

    @Test
    void publishThrough_laterForceWritesTheEntryItHeldBack() {
        var index = emptyIndex();

        index.stage(1, SYNCED_FRAME);
        index.stage(2, UNSYNCED_FRAME);
        index.publishThrough(SYNCED_FRAME + 1);
        index.publishThrough(UNSYNCED_FRAME + 1);

        assertThat(sidecarBytes()).isEqualTo(2L * TailIndex.ENTRY_BYTES);
    }

    @Test
    void dropFrom_discardsStagedEntriesAtOrAboveTheCut() {
        var index = emptyIndex();

        index.stage(1, SYNCED_FRAME);
        index.stage(2, UNSYNCED_FRAME);
        index.dropFrom(UNSYNCED_FRAME);
        index.publishThrough(Long.MAX_VALUE);

        assertThat(sidecarBytes()).isEqualTo(TailIndex.ENTRY_BYTES);
    }

    private TailIndex emptyIndex() {
        return TailIndex.open(dir.resolve("g.wal"), TailIndex.Loaded.loaded(new byte[0]), 0, false);
    }

    private long sidecarBytes() {
        var sidecar = TailIndex.sidecarOf(dir.resolve("g.wal"));

        try {
            return Files.exists(sidecar)
                   ? Files.size(sidecar)
                   : 0;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
