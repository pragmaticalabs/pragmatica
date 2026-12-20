// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.HolderError.JournalDamaged;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.ds;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.node;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;

/// [StampJournal] and its frames ([JournalCodec], C-D9B-MECH): every record kind survives a reopen in order; a torn tail
/// (an invalid frame ending at the end of the file within the largest frame) is cut; any other invalid frame is damage,
/// refused with the file left as it was, so no acknowledged record is dropped. A failed append ends the journal.
class StampJournalTest {
    /// A PUT or BUMP frame: length 4, kind 1, hash 32, stamp 16, CRC 4.
    private static final int FRAME = 57;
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

        succeeded(first.append(StateRecord.Put.put(X, gs(1)), true));
        succeeded(first.append(StateRecord.Bump.bump(X, gs(2)), true));

        return Files.readAllBytes(journalFile());
    }

    private static List<StateRecord> putThenBump() {
        return List.of(StateRecord.Put.put(X, gs(1)), StateRecord.Bump.bump(X, gs(2)));
    }

    @Test
    void everyRecordKind_survivesReopen_inOrder() {
        var community = RingView.ringView(RingId.Community.community(CommunityId.communityId("c-1")), 2, 3, 4, 3, 2,
                                          Set.of(A, B), Set.of(A, B, C));
        var records = List.<StateRecord> of(StateRecord.View.view(view(1, 3, Set.of(A, B, C))),
                                            StateRecord.Put.put(X, gs(1)),
                                            StateRecord.Bump.bump(X, gs(2)),
                                            StateRecord.Drop.drop(X),
                                            StateRecord.Delete.delete(X, ds(1), gs(2)),
                                            StateRecord.IncarnationClose.incarnationClose(2),
                                            StateRecord.Collect.collect(delSeq(2, 0)),
                                            StateRecord.View.view(community),
                                            StateRecord.Peer.peer(B, ds(1)));
        var first = journal();

        records.forEach(record -> succeeded(first.append(record, true)));

        assertThat(journal().replayed()).isEqualTo(records);
    }

    @Test
    void peerRecord_isAppendedWithoutAForce() {
        var forces = new AtomicInteger();
        var journal = StampJournal.open(journalFile(), channel -> counted(forces, channel)).unwrap();

        succeeded(journal.append(StateRecord.Peer.peer(B, ds(1)), false));
        assertThat(forces.get()).isZero();
        succeeded(journal.append(StateRecord.Put.put(X, gs(1)), true));

        assertThat(forces.get()).isEqualTo(1);
        assertThat(journal().replayed()).hasSize(2);
    }

    private static Result<Unit> counted(AtomicInteger forces, FileChannel channel) {
        forces.incrementAndGet();

        return StampJournal.forcing().apply(channel);
    }

    @Test
    void failedForce_endsTheJournal_andAReopenSeesTheLandedRecord() {
        var fail = new AtomicBoolean(true);
        var journal = StampJournal.open(journalFile(),
                                        channel -> fail.getAndSet(false)
                                                   ? Causes.cause("force failed").result()
                                                   : StampJournal.forcing().apply(channel))
                                  .unwrap();

        assertThat(journal.append(StateRecord.Put.put(X, gs(1)), true).isFailure()).isTrue();
        assertThat(journal.append(StateRecord.Bump.bump(X, gs(2)), true).isFailure())
            .as("an ended journal refuses every later append").isTrue();

        var reopened = succeeded(journal.reopened());

        assertThat(reopened.replayed()).containsExactly(StateRecord.Put.put(X, gs(1)));
        succeeded(reopened.append(StateRecord.Bump.bump(X, gs(2)), true));
        assertThat(journal().replayed()).isEqualTo(putThenBump());
    }

    @Test
    void recordLargerThanTheLargestFrame_isRefused() {
        var nodes = IntStream.range(0, 20_000).mapToObj(i -> node("node-" + i)).collect(Collectors.toSet());

        assertThat(journal().append(StateRecord.View.view(view(1, 1, nodes)), true).isFailure()).isTrue();
    }

    @Test
    void tornTail_halfFrame_isCutAndTheJournalStaysUsable() throws Exception {
        var clean = twoRecords();

        Files.write(journalFile(), Arrays.copyOf(clean, 26), StandardOpenOption.APPEND);

        var second = journal();

        assertThat(second.replayed()).isEqualTo(putThenBump());
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
        succeeded(second.append(StateRecord.Bump.bump(X, gs(3)), true));
        assertThat(journal().replayed()).hasSize(3);
        assertThat(Files.size(journalFile())).isEqualTo(clean.length + (long) FRAME);
    }

    @Test
    void tornTail_fullLengthBadCrcAsTheLastFrame_isCut() throws Exception {
        var clean = twoRecords();
        var frame = Arrays.copyOfRange(clean, FRAME, 2 * FRAME);

        frame[FRAME - 1] ^= 0x5a;
        Files.write(journalFile(), frame, StandardOpenOption.APPEND);

        assertThat(journal().replayed()).isEqualTo(putThenBump());
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
    }

    /// F-2: a long frame cut short at the end of the file (a VIEW frame is longer than any D9a frame).
    @Test
    void tornTail_longFrameCutShortAtEof_isCut() throws Exception {
        var clean = twoRecords();

        Files.write(journalFile(), ByteBuffer.allocate(100).putInt(200).array(), StandardOpenOption.APPEND);

        assertThat(journal().replayed()).isEqualTo(putThenBump());
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
    }

    @Test
    void tail_ofZeros_isCut() throws Exception {
        var clean = twoRecords();

        Files.write(journalFile(), new byte[300], StandardOpenOption.APPEND);

        assertThat(journal().replayed()).isEqualTo(putThenBump());
        assertThat(Files.size(journalFile())).isEqualTo(clean.length);
    }

    @Test
    void tail_ofZerosLongerThanTheLargestFrame_isRefusedAsDamaged() throws Exception {
        twoRecords();
        Files.write(journalFile(), new byte[JournalCodec.MAX_FRAME + 1], StandardOpenOption.APPEND);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing()))).isInstanceOf(JournalDamaged.class);
    }

    @Test
    void tail_ofGarbageWithAnImpossibleLength_isRefusedAsDamaged_andTheFileIsNotTouched() throws Exception {
        twoRecords();
        var garbage = new byte[FRAME];

        Arrays.fill(garbage, (byte) 0x7f);
        Files.write(journalFile(), garbage, StandardOpenOption.APPEND);

        var before = Files.readAllBytes(journalFile());

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing())))
            .as("an impossible length that is not a zero tail cannot be shown to end at the end of the file")
            .isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).isEqualTo(before);
    }

    /// F-1: a corrupt frame followed by a valid one is damage, never a tear.
    @Test
    void midFileBadFrame_isRefusedAsDamaged_andTheFileIsNotTruncated() throws Exception {
        var first = journal();

        succeeded(first.append(StateRecord.Put.put(X, gs(1)), true));
        succeeded(first.append(StateRecord.Bump.bump(X, gs(2)), true));
        succeeded(first.append(StateRecord.Bump.bump(X, gs(3)), true));
        var content = Files.readAllBytes(journalFile());

        content[FRAME + FRAME - 1] ^= 0x5a;
        Files.write(journalFile(), content);

        var refused = StampJournal.open(journalFile(), StampJournal.forcing());

        assertThat(refusal(refused)).as("a journal damaged before its last frame must be refused").isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).as("the damaged file is left untouched").isEqualTo(content);
    }

    // --- B2 (C-D9B-MECH): only a frame at the very end may be cut; damage anywhere else is corruption

    private byte[] threeIncCloses() throws Exception {
        var journal = journal();

        succeeded(journal.append(StateRecord.IncarnationClose.incarnationClose(2), true));
        succeeded(journal.append(StateRecord.IncarnationClose.incarnationClose(3), true));
        succeeded(journal.append(StateRecord.IncarnationClose.incarnationClose(4), true));

        return Files.readAllBytes(journalFile());
    }

    /// A corrupt LENGTH in the middle frame runs past the end of the file, and the bytes after it hold a valid frame: damage,
    /// never a tear, and nothing is truncated.
    @Test
    void corruptLengthRunningPastEof_followedByAValidFrame_isDamage_andTheFileIsUnchanged() throws Exception {
        var content = threeIncCloses();
        var frame = content.length / 3;

        ByteBuffer.wrap(content).putInt(frame, frame + 1000);
        Files.write(journalFile(), content);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing())))
            .as("a corrupt length followed by a valid frame read as a torn tail").isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).as("the damaged file is left untouched").isEqualTo(content);
    }

    /// Control: a zero length followed by a valid frame is damage.
    @Test
    void zeroLength_followedByAValidFrame_isDamage() throws Exception {
        var content = threeIncCloses();

        ByteBuffer.wrap(content).putInt(content.length / 3, 0);
        Files.write(journalFile(), content);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing()))).isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).isEqualTo(content);
    }

    /// Control: a length above the largest frame at the end of the file is damage.
    @Test
    void lengthAboveTheLargestFrame_atEof_isDamage() throws Exception {
        twoRecords();
        Files.write(journalFile(), ByteBuffer.allocate(8).putInt(JournalCodec.MAX_FRAME + 1).array(), StandardOpenOption.APPEND);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing()))).isInstanceOf(JournalDamaged.class);
    }

    /// A genuine torn last frame: a valid length, the body short at the end of the file, nothing after it. Cut.
    @Test
    void genuineTornLastFrame_validLengthBodyShortAtEof_isCut() throws Exception {
        var content = threeIncCloses();
        var frame = content.length / 3;

        Files.write(journalFile(), Arrays.copyOf(content, 2 * frame + 7));

        assertThat(journal().replayed()).hasSize(2);
        assertThat(Files.size(journalFile())).isEqualTo(2L * frame);
    }
}
