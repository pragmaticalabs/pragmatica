// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.StorageFactory.StorageSetup;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.MetadataSnapshot;
import org.pragmatica.storage.SnapshotManager;

import static org.assertj.core.api.Assertions.assertThat;

/// #4419: a periodic snapshot tick already running when the node stops
/// takes no further instance; the stop writes the final snapshots itself.
class StorageAssemblySnapshotTickTest {
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final List<String> ticked = new ArrayList<>();

    @Test
    void snapshotTick_takesEveryInstance_whileTheNodeRuns() {
        StorageAssembly.snapshotAllSetups(setups(() -> {}), stopping::get);

        assertThat(ticked).containsExactly("artifacts", "content", "streams");
    }

    @Test
    void snapshotTick_takesNoFurtherInstance_onceTheNodeStops() {
        StorageAssembly.snapshotAllSetups(setups(() -> stopping.set(true)), stopping::get);

        assertThat(ticked).containsExactly("artifacts");
    }

    private Map<String, StorageSetup> setups(Runnable duringSnapshot) {
        var setups = new LinkedHashMap<String, StorageSetup>();

        List.of("artifacts", "content", "streams").forEach(name -> setups.put(name, setup(name, duringSnapshot)));

        return setups;
    }

    private StorageSetup setup(String name, Runnable duringSnapshot) {
        return StorageSetup.storageSetup(name, null, new RecordingManager(name, duringSnapshot), null, null, null, null);
    }

    private final class RecordingManager implements SnapshotManager {
        private final String name;
        private final Runnable duringSnapshot;

        private RecordingManager(String name, Runnable duringSnapshot) {
            this.name = name;
            this.duringSnapshot = duringSnapshot;
        }

        @Override
        public void maybeSnapshot() {
            ticked.add(name);
            duringSnapshot.run();
        }

        @Override
        public void forceSnapshot() {}

        @Override
        public Result<Option<MetadataSnapshot>> restoreFromLatest() {
            return Result.success(Option.none());
        }

        @Override
        public long lastSnapshotEpoch() {
            return 0L;
        }

        @Override
        public long lastSnapshotTimestamp() {
            return 0L;
        }
    }
}
