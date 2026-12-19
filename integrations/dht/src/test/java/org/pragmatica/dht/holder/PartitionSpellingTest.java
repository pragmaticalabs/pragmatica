// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.Partition;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// C10 (dht.md section 5, the anchor-name ruling): every durable name spells a partition one way, D9a's `p%03d`
/// ([GlobalBlockStore#partitionSegment]): `p000` to `p999`, then `p1000` to `p1023`. The highest partition's names round
/// trip through a compaction and a reopen; another spelling of a partition (`p0007`, `p7` for partition 7) is never read
/// as it, and never deleted. No partition parser exists: names are only formatted, and the generation listing matches the
/// one spelling.
class PartitionSpellingTest {
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();
    private static final Set<NodeId> ABC = Set.of(A, B, C);
    private static final Partition HIGHEST = Partition.partition(Partition.MAX_PARTITIONS - 1).unwrap();
    private static final Partition SEVEN = Partition.partition(7).unwrap();
    private static final long NEVER = Long.MAX_VALUE / 4;
    /// Later generations only: read as partition 7's, with no anchor, they would make the open refuse as damage.
    private static final Set<String> STRAYS = Set.of("p0007.1.stamps", "p7.1.stamps", "p0007.2.stamps", "p07.3.stamps");

    @TempDir
    Path dir;

    private GlobalBlockStore storeOf(Partition partition, Path journalDirectory, FakeTier tier) {
        return GlobalBlockStore.globalBlockStore(partition, journalDirectory, tier, CALL_TIMEOUT, StampJournal.forcing(), NEVER)
                               .unwrap();
    }

    @Test
    void partitionSegment_hasAtLeastThreeDigits_andOneSpellingPerPartition() {
        assertThat(GlobalBlockStore.partitionSegment(Partition.partition(0).unwrap())).isEqualTo("p000");
        assertThat(GlobalBlockStore.partitionSegment(SEVEN)).isEqualTo("p007");
        assertThat(GlobalBlockStore.partitionSegment(Partition.partition(999).unwrap())).isEqualTo("p999");
        assertThat(GlobalBlockStore.partitionSegment(Partition.partition(1000).unwrap())).isEqualTo("p1000");
        assertThat(GlobalBlockStore.partitionSegment(HIGHEST)).isEqualTo("p1023");
    }

    @Test
    void partition1023_anchorAndGenerationNames_roundTripThroughACompactionAndAReopen() {
        assertThat(GlobalBlockStore.anchorName(HIGHEST).unwrap().value()).isEqualTo("dht/global/p1023.ckpt");
        assertThat(GlobalBlockStore.generationName(HIGHEST, 1)).isEqualTo("p1023.1.stamps");

        var tier = fakeTier();
        var journal = dir.resolve("journal");
        var store = storeOf(HIGHEST, journal, tier);
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(store.compacted(holder.state()));
        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));

        var reopened = storeOf(HIGHEST, journal, tier);

        assertThat(tier.anchorVersions(GlobalBlockStore.anchorName(HIGHEST).unwrap())).containsExactly(1L);
        assertThat(Files.exists(journal.resolve("p1023.1.stamps"))).isTrue();
        assertThat(reopened.generation()).as("the reopen read anchor p1023 version 1").isEqualTo(1);
        assertThat(GlobalHolder.globalHolder(A, view(1, 3, ABC), reopened).unwrap().state()).isEqualTo(holder.state());
    }

    @Test
    void otherSpellingsOfAPartition_areNeitherReadNorDeleted() throws IOException {
        var source = dir.resolve("source");
        var writer = GlobalHolder.globalHolder(A, view(1, 3, ABC), storeOf(SEVEN, source, fakeTier())).unwrap();

        succeeded(writer.applyStorageMutation(putOf("x", 1, 1)));

        var journal = Files.createDirectories(dir.resolve("journal"));
        var content = Files.readAllBytes(source.resolve(GlobalBlockStore.generationName(SEVEN, 0)));

        for (var stray : STRAYS) {
            Files.write(journal.resolve(stray), content);
        }

        var store = storeOf(SEVEN, journal, fakeTier());

        assertThat(store.replayed()).as("no other spelling is read as partition 7").isEmpty();
        assertThat(store.checkpoint().isEmpty()).isTrue();
        assertThat(store.generation()).isZero();

        for (var stray : STRAYS) {
            assertThat(journal.resolve(stray)).as("%s is never deleted", stray).exists();
        }
    }
}
