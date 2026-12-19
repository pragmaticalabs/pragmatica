// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.holder.StampJournal.Entry;
import org.pragmatica.dht.holder.StampJournal.Kind;
import org.pragmatica.dht.holder.HolderError.JournalDamaged;
import org.pragmatica.storage.BlockId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;

/// [StampJournal] on reopen: a tear (at most the one frame that was being appended) is cut; damage before the last frame
/// is refused and the file is left as it was, so no acknowledged record is dropped.
class StampJournalTest {
    private static final int FRAME = 53;
    private static final BlockId X = block("x");

    @TempDir
    Path dir;

    private Path journalFile() {
        return dir.resolve("j").resolve("p007.stamps");
    }

    private StampJournal journal() {
        return StampJournal.open(journalFile(), StampJournal.forcing()).unwrap();
    }

    private byte[] twoRecords() throws Exception {
        var first = journal();

        succeeded(first.append(Entry.entry(Kind.PUT, X, gs(1))));
        succeeded(first.append(Entry.entry(Kind.BUMP, X, gs(2))));

        return Files.readAllBytes(journalFile());
    }

    @Test
    void tornTail_halfRecord_isCutAndTheJournalStaysUsable() throws Exception {
        var clean = twoRecords();

        Files.write(journalFile(), Arrays.copyOf(clean, 26), StandardOpenOption.APPEND);

        var second = journal();

        assertThat(second.replayed()).isEqualTo(Map.of(X, gs(2)));
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
        succeeded(second.append(Entry.entry(Kind.BUMP, X, gs(3))));
        assertThat(journal().replayed()).isEqualTo(Map.of(X, gs(3)));
        assertThat(Files.size(journalFile())).isEqualTo(clean.length + (long) FRAME);
    }

    @Test
    void tornTail_fullLengthBadCrcAsTheLastFrame_isCut() throws Exception {
        var clean = twoRecords();
        var frame = Arrays.copyOfRange(clean, FRAME, 2 * FRAME);

        frame[FRAME - 1] ^= 0x5a;
        Files.write(journalFile(), frame, StandardOpenOption.APPEND);

        assertThat(journal().replayed()).isEqualTo(Map.of(X, gs(2)));
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
    }

    @Test
    void tail_ofExactlyOneFrameOfGarbage_isCut() throws Exception {
        var clean = twoRecords();

        appendGarbage(FRAME);

        assertThat(journal().replayed()).isEqualTo(Map.of(X, gs(2)));
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
    }

    @Test
    void tail_ofOneFramePlusOneByte_isRefusedAsDamaged_andTheFileIsNotTouched() throws Exception {
        twoRecords();
        appendGarbage(FRAME + 1);

        var before = Files.readAllBytes(journalFile());
        var refused = StampJournal.open(journalFile(), StampJournal.forcing());

        assertThat(refusal(refused)).as("more than one frame of unreadable tail is damage, not a tear")
                                    .isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).isEqualTo(before);
    }

    private void appendGarbage(int length) throws Exception {
        var garbage = new byte[length];

        Arrays.fill(garbage, (byte) 0x7f);
        Files.write(journalFile(), garbage, StandardOpenOption.APPEND);
    }

    @Test
    void midFileBadRecord_isRefusedAsDamaged_andTheFileIsNotTruncated() throws Exception {
        var first = journal();

        succeeded(first.append(Entry.entry(Kind.PUT, X, gs(1))));
        succeeded(first.append(Entry.entry(Kind.BUMP, X, gs(2))));
        succeeded(first.append(Entry.entry(Kind.BUMP, X, gs(3))));
        var content = Files.readAllBytes(journalFile());

        content[FRAME + FRAME - 1] ^= 0x5a;
        Files.write(journalFile(), content);

        var refused = StampJournal.open(journalFile(), StampJournal.forcing());

        assertThat(refusal(refused)).as("a journal damaged before its last frame must be refused").isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).as("the damaged file is left untouched").isEqualTo(content);
    }
}
