// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.Partition;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Phase 1 exit (dht.md:322): a cold restart recovers the index. A holder over a real [LocalDiskTier] and a forced
/// journal stores [#BLOCKS] blocks; a new process (a new tier, store and holder over the same directories) boots and
/// lists exactly those blocks, each reached through its journal entry. The boot time is measured and printed as a
/// `COLD-RESTART` line for the report; no bound is asserted (the spec's figure is being removed, G6).
class HolderColdRestartTest {
    private static final int BLOCKS = 2_000;
    private static final TimeSpan DISK_TIMEOUT = timeSpan(10).seconds();
    private static final Set<NodeId> ABC = Set.of(A, B, C);
    private static final Partition PARTITION = Partition.partition(3).unwrap();

    @TempDir
    Path dir;

    private GlobalHolder bootOverDisk() {
        return GlobalHolder.globalHolder(A, view(1, 3, ABC), storeOverDisk(GlobalBlockStore.COMPACTION_TAIL_FLOOR)).unwrap();
    }

    private GlobalBlockStore storeOverDisk(long tailFloor) {
        var disk = LocalDiskTier.localDiskTier(dir.resolve("disk"), 1L << 30)
                                .flatMap(LocalDiskTier::open)
                                .unwrap();

        return GlobalBlockStore.globalBlockStore(PARTITION, dir.resolve("journal"), disk, DISK_TIMEOUT,
                                                 StampJournal.forcing(), tailFloor)
                               .unwrap();
    }

    /// C7 (D9b-2): the same exit with compactions in the history, the anchors on the real tier. A tail floor of 500 makes
    /// the 2,000 puts compact at least once and leave a tail after the last snapshot. Printed as `COLD-RESTART-COMPACTED`.
    @Test
    void coldRestart_withCompactionsInTheHistory_recoversTheIndex() {
        var contents = IntStream.range(0, BLOCKS).mapToObj(i -> "block-" + i).toList();
        var store = storeOverDisk(500);
        var writer = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        contents.forEach(content -> succeeded(writer.applyStorageMutation(putOf(content, 1, 1))));

        assertThat(store.generation()).as("at least one compaction in the history").isGreaterThanOrEqualTo(1L);

        var started = System.nanoTime();
        var restarted = bootOverDisk();
        var millis = (System.nanoTime() - started) / 1_000_000;

        System.out.println(String.format(Locale.ROOT,
                                         "COLD-RESTART-COMPACTED blocks=%d generation=%d millis=%d",
                                         BLOCKS,
                                         store.generation(),
                                         millis));
        Set<BlockId> expected = contents.stream().map(HolderFixtures::block).collect(Collectors.toSet());

        assertThat(restarted.state()).isEqualTo(writer.state());
        assertThat(restarted.state().live().keySet()).isEqualTo(expected);
    }

    @Test
    void coldRestart_recoversTheIndex() {
        var contents = IntStream.range(0, BLOCKS).mapToObj(i -> "block-" + i).toList();
        var writer = bootOverDisk();

        contents.forEach(content -> succeeded(writer.applyStorageMutation(putOf(content, 1, 1))));

        var started = System.nanoTime();
        var restarted = bootOverDisk();
        var millis = (System.nanoTime() - started) / 1_000_000;

        System.out.println(String.format(Locale.ROOT, "COLD-RESTART blocks=%d millis=%d", BLOCKS, millis));
        Set<BlockId> expected = contents.stream().map(HolderFixtures::block).collect(Collectors.toSet());

        assertThat(restarted.state().live().keySet()).isEqualTo(expected);
        assertThat(restarted.state().live().get(block("block-0"))).isEqualTo(writer.state().live().get(block("block-0")));
    }
}
