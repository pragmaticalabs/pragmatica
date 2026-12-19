// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.HolderError.CheckpointDamaged;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.LocalDiskTier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// C1b (dht.md section 5, the anchor write sequence): the anchor of compaction 2 is written as a partial file that is
/// forced, renamed over the version's key with one rename(2), and the directory forced; the frame carries CRC32C and the
/// version. A crash at each step leaves the disk in one of the states below, built here on a real [LocalDiskTier] from
/// the files a real compaction wrote (C1's harness, on the real tier): (i) before the partial force, a torn partial and no
/// key; (ii) before the rename, a whole partial and no key; (iii) before the directory force, the rename either kept (the
/// key) or lost (the partial). Boot adopts the old anchor or the new one, both naming the acknowledged state, never a
/// mixture; a key whose frame is torn, fails its CRC or names another version is never adopted (boot refuses, with no
/// fallback, G9).
class AnchorWriteCrashWindowTest {
    private static final TimeSpan DISK_TIMEOUT = timeSpan(10).seconds();
    private static final Set<NodeId> ABC = Set.of(A, B, C);
    private static final Partition PARTITION = Partition.partition(7).unwrap();
    private static final long NEVER = Long.MAX_VALUE / 4;

    @TempDir
    Path dir;

    private record Booted(GlobalBlockStore store, GlobalHolder holder) {}

    private Result<Booted> boot() {
        return LocalDiskTier.localDiskTier(dir.resolve("disk"), 1L << 30)
                            .flatMap(LocalDiskTier::open)
                            .flatMap(disk -> GlobalBlockStore.globalBlockStore(PARTITION,
                                                                               dir.resolve("journal"),
                                                                               disk,
                                                                               DISK_TIMEOUT,
                                                                               StampJournal.forcing(),
                                                                               NEVER))
                            .flatMap(store -> GlobalHolder.globalHolder(A, view(1, 3, ABC), store)
                                                          .map(holder -> new Booted(store, holder)));
    }

    private Path anchorDirectory() {
        return dir.resolve("disk")
                  .resolve("anchors")
                  .resolve(GlobalBlockStore.anchorName(PARTITION)
                                           .unwrap()
                                           .value()
                                           .replace('/', '~'));
    }

    /// The tier's key of `version` (AnchorFrame.key: the version inverted, 19 digits, so the newest lists first).
    private Path key(long version) {
        return anchorDirectory().resolve("v" + String.format(Locale.ROOT, "%019d", Long.MAX_VALUE - version));
    }

    private Path partialOf(long version) {
        return key(version).resolveSibling(key(version).getFileName() + ".1.partial");
    }

    private Path gen(long generation) {
        return dir.resolve("journal")
                  .resolve(GlobalBlockStore.generationName(PARTITION, generation));
    }

    /// Two compactions with acknowledged records between them: the state S every crash window must replay to, and the
    /// frame of anchor 2 as the tier wrote it under its key.
    private record Written(HolderState state, byte[] secondFrame) {}

    private Written twoCompactions() throws IOException {
        var booted = boot().unwrap();
        var holder = booted.holder();

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));
        succeeded(booted.store().compacted(holder.state()));
        succeeded(holder.applyStorageMutation(putOf("z", 1, 1)));
        succeeded(booted.store().compacted(holder.state()));

        assertThat(Files.exists(key(1))).as("anchor 1 under its key").isTrue();
        assertThat(Files.exists(key(2))).as("anchor 2 under its key").isTrue();

        return new Written(holder.state(), Files.readAllBytes(key(2)));
    }

    private Unit secondAnchorAs(byte[] frame) throws IOException {
        Files.write(key(2), frame);

        return Unit.unit();
    }

    private Unit secondAnchorOnlyInPartial(byte[] partialContent) throws IOException {
        Files.delete(key(2));
        Files.write(partialOf(2), partialContent);

        return Unit.unit();
    }

    @Test
    void crashBeforeThePartialForce_tornPartial_bootAdoptsTheOldAnchor() throws IOException {
        var written = twoCompactions();

        secondAnchorOnlyInPartial(Arrays.copyOf(written.secondFrame(), written.secondFrame().length / 2));

        var booted = boot().unwrap();

        assertThat(booted.holder().state()).isEqualTo(written.state());
        assertThat(booted.store().generation()).as("the old anchor names generation 1").isEqualTo(1);
        assertThat(Files.exists(gen(2))).as("the generation no anchor names is deleted").isFalse();
    }

    @Test
    void crashBeforeTheRename_wholePartial_bootAdoptsTheOldAnchor() throws IOException {
        var written = twoCompactions();

        secondAnchorOnlyInPartial(written.secondFrame());

        var booted = boot().unwrap();

        assertThat(booted.holder().state()).isEqualTo(written.state());
        assertThat(booted.store().generation()).as("a partial is never a version").isEqualTo(1);
        assertThat(Files.exists(gen(2))).as("the generation no anchor names is deleted").isFalse();
    }

    @Test
    void crashBeforeTheDirectoryForce_renameKept_bootAdoptsTheNewAnchor() throws IOException {
        var written = twoCompactions();
        var booted = boot().unwrap();

        assertThat(booted.holder().state()).isEqualTo(written.state());
        assertThat(booted.store().generation()).as("the new anchor names generation 2").isEqualTo(2);
    }

    @Test
    void crashBeforeTheDirectoryForce_renameLost_bootAdoptsTheOldAnchor() throws IOException {
        var written = twoCompactions();

        Files.move(key(2), partialOf(2));

        var booted = boot().unwrap();

        assertThat(booted.holder().state()).isEqualTo(written.state());
        assertThat(booted.store().generation()).isEqualTo(1);
    }

    @Test
    void keyWithATornFrame_isNeverAdopted_andBootRefusesWithoutFallback() throws IOException {
        var written = twoCompactions();

        secondAnchorAs(Arrays.copyOf(written.secondFrame(), written.secondFrame().length - 3));

        assertThat(refusal(boot())).isInstanceOf(CheckpointDamaged.class);
        assertThat(Files.exists(key(1))).as("the older version is kept, not read").isTrue();
        assertThat(Files.exists(gen(2))).as("nothing is deleted by a refused boot").isTrue();
    }

    @Test
    void keyWithABadCrc_isNeverAdopted_andBootRefusesWithoutFallback() throws IOException {
        var written = twoCompactions();
        var corrupted = written.secondFrame().clone();

        corrupted[corrupted.length - 1] ^= 0x5A;
        secondAnchorAs(corrupted);

        assertThat(refusal(boot())).isInstanceOf(CheckpointDamaged.class);
        assertThat(Files.exists(key(1))).as("the older version is kept, not read").isTrue();
    }

    @Test
    void keyHoldingAnotherVersionsFrame_isNeverAdopted_andBootRefusesWithoutFallback() throws IOException {
        twoCompactions();

        secondAnchorAs(Files.readAllBytes(key(1)));

        assertThat(refusal(boot())).isInstanceOf(CheckpointDamaged.class);
    }
}
