// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.StorageFactory.StorageSetup;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.MetadataSnapshot;
import org.pragmatica.storage.SnapshotManager;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4419: the volume of an instance is given up by the end of its final snapshot, so a start of the snapshots that throws must not keep the
/// volume of an instance it did not reach. A missing setup stands in for whatever throws there.
class FinalSnapshotsTest {
    private static final String STREAMS = StorageFactory.STREAMS_NAME;

    private final List<String> ended = new CopyOnWriteArrayList<>();
    private final CountDownLatch held = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        held.countDown();
    }

    @Test
    void aStartThatThrows_endsTheInstanceItDidNotReach() {
        assertThatThrownBy(() -> start(setups("broken", STREAMS))).isInstanceOf(NullPointerException.class);

        assertThat(ended).contains(STREAMS);
    }

    @Test
    void aStartThatThrows_leavesTheInstanceBeingWritten_toItsOwnWrite() {
        assertThatThrownBy(() -> start(setups(STREAMS, "broken"))).isInstanceOf(NullPointerException.class);

        assertThat(ended).as("the write still runs").doesNotContain(STREAMS);

        held.countDown();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(ended).containsOnlyOnce(STREAMS));
    }

    /// The stop cannot tell a write that did not happen from one it did not hear of in time, so it claims neither.
    @Test
    @Timeout(value = 30, unit = SECONDS)
    void anOverrun_isReportedAsNotConfirmed_notAsNotWritten() {
        var snapshots = FinalSnapshots.started(Map.of(STREAMS, streams()), timeSpan(50).millis(), this::awaitRelease, ended::add);
        var said = snapshots.settled().await().fold(Cause::message, _ -> "no failure");

        assertThat(said).contains("final metadata snapshot of storage '" + STREAMS + "' was not confirmed written within 50 ms",
                                  "may still have been written")
                        .doesNotContain("is not written");
    }

    private void start(Map<String, StorageSetup> setups) {
        FinalSnapshots.started(setups, AetherNode.FINAL_SNAPSHOT_STOP_BOUND, this::awaitRelease, ended::add);
    }

    private void awaitRelease() {
        try {
            held.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Map<String, StorageSetup> setups(String first, String second) {
        var setups = new LinkedHashMap<String, StorageSetup>();

        List.of(first, second).forEach(name -> setups.put(name, STREAMS.equals(name) ? streams() : null));

        return setups;
    }

    private static StorageSetup streams() {
        return StorageSetup.storageSetup(STREAMS, null, new UnsupportedManager(), null, null, null, null);
    }

    /// Its `snapshotNow` is the interface's own refusal: the write ends with a failure.
    private static final class UnsupportedManager implements SnapshotManager {
        @Override
        public void maybeSnapshot() {}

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
