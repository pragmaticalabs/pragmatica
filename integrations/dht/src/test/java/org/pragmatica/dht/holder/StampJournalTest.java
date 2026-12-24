// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.HolderError.CheckpointDamaged;
import org.pragmatica.dht.holder.HolderError.JournalDamaged;
import org.pragmatica.dht.holder.HolderError.JournalOlderFormat;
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
import static org.pragmatica.dht.holder.HolderFixtures.frameHeader;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.node;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;

/// [StampJournal] and its frames ([JournalCodec], C-D9B-MECH): every record kind survives a reopen in order; a torn tail
/// (an invalid frame ending at the end of the file within the largest frame) is cut; any other invalid frame is damage,
/// refused with the file left as it was, so no acknowledged record is dropped. A failed append ends the journal. Every record
/// after the snapshot that an open replays was written again and forced by that open (snapshot records are not
/// rewritten).
class StampJournalTest {
    /// A PUT or BUMP frame: header 8 (length and its CRC), kind 1, hash 32, stamp 16, CRC 4.
    private static final int FRAME = 61;
    private static final BlockId X = block("x");
    /// A modification time no write in a test can leave behind.
    private static final FileTime BACKDATED = FileTime.from(Instant.parse("2001-01-01T00:00:00Z"));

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

        Files.write(journalFile(), ByteBuffer.allocate(100).put(frameHeader(200)).array(), StandardOpenOption.APPEND);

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

    /// #4200: a forced last frame whose length is corrupted to run past the end of the file has no frame after it, so only the
    /// header's own checksum can tell it from a tear.
    @Test
    void corruptLengthOfTheForcedLastFrame_isDamage_andTheFileIsUnchanged() throws Exception {
        var content = threeIncCloses();
        var frame = content.length / 3;

        content[2 * frame + 2] ^= 0x01;
        Files.write(journalFile(), content);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing())))
            .as("an acknowledged record with a corrupted length read as a torn tail").isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).as("the damaged file is left untouched").isEqualTo(content);
    }

    /// The same for a corrupted header CRC with the length intact.
    @Test
    void corruptHeaderCrcOfTheForcedLastFrame_isDamage_andTheFileIsUnchanged() throws Exception {
        var content = threeIncCloses();
        var frame = content.length / 3;

        content[2 * frame + 5] ^= 0x01;
        assertRefusedAsDamaged(content);
    }

    @Test
    void corruptHeaderOfTheOnlyFrame_isDamage_notAnOlderFormat() throws Exception {
        var journal = journal();

        succeeded(journal.append(StateRecord.Put.put(X, gs(1)), true));
        var content = Files.readAllBytes(journalFile());

        content[3] ^= 0x01;
        assertRefusedAsDamaged(content);
    }

    /// A tear inside the first frame holds no record: before the header is whole, and after it.
    @Test
    void tornFirstFrame_isCut_andTheJournalOpensEmpty() throws Exception {
        var content = twoRecords();

        for (var written : new int[]{1, 7, 8, FRAME - 1}) {
            Files.write(journalFile(), Arrays.copyOf(content, written));

            assertThat(journal().replayed()).as("%s bytes of the first frame", written).isEmpty();
            assertThat(Files.size(journalFile())).isZero();
        }
    }

    @Test
    void emptyFile_opensEmpty() throws Exception {
        journal().closed();
        assertThat(Files.size(journalFile())).isZero();

        assertThat(journal().replayed()).isEmpty();
    }

    // --- #4200: a journal in the layout without header checksums is refused by name, never cut and never called damaged

    /// The frame of `record` as it was written without a header CRC: `length | body | CRC32 over both`.
    private static byte[] olderFrame(StateRecord record) {
        var current = JournalCodec.frame(record).unwrap();
        var older = ByteBuffer.allocate(current.length - 4);
        var crc = new CRC32();

        older.putInt(current.length - 12).put(current, 8, current.length - 12);
        crc.update(older.array(), 0, older.position());

        return older.putInt((int) crc.getValue())
                    .array();
    }

    private static byte[] olderJournal(int tornTail) {
        var first = olderFrame(StateRecord.Put.put(X, gs(1)));
        var second = olderFrame(StateRecord.Bump.bump(X, gs(2)));

        return ByteBuffer.allocate(first.length + second.length + tornTail)
                         .put(first)
                         .put(second)
                         .put(first, 0, tornTail)
                         .array();
    }

    @Test
    void olderFormatJournal_isRefusedByName_andTheFileIsUnchanged() throws Exception {
        for (var tornTail : new int[]{0, 9}) {
            var content = olderJournal(tornTail);

            Files.createDirectories(journalFile().getParent());
            Files.write(journalFile(), content);

            assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing()))).isInstanceOf(JournalOlderFormat.class);
            assertThat(Files.readAllBytes(journalFile())).as("the older file is left untouched").isEqualTo(content);
        }
    }

    /// The format is judged before the snapshot bound, so an older generation is not reported as a damaged checkpoint.
    @Test
    void olderFormatSnapshot_isRefusedByName_notAsADamagedCheckpoint() throws Exception {
        var content = olderJournal(0);
        var bound = StampJournal.SnapshotBound.snapshotBound(2, content.length);

        Files.createDirectories(journalFile().getParent());
        Files.write(journalFile(), content);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing(), bound))).isInstanceOf(JournalOlderFormat.class);
        assertThat(Files.readAllBytes(journalFile())).isEqualTo(content);
    }

    private Unit assertRefusedAsDamaged(byte[] content) throws Exception {
        Files.write(journalFile(), content);

        assertThat(refusal(StampJournal.open(journalFile(), StampJournal.forcing()))).isInstanceOf(JournalDamaged.class);
        assertThat(Files.readAllBytes(journalFile())).as("the damaged file is left untouched").isEqualTo(content);

        return Unit.unit();
    }

    /// An honest torn append: the file grew, part of the frame header reached the device, the rest reads as zeros. The header's
    /// checksum fails on non-zero bytes, and the zeros after the header are what says the body was never written.
    @Test
    void tornAppend_headerPartlyWritten_restZero_isCut() throws Exception {
        var content = threeIncCloses();
        var frame = content.length / 3;

        Arrays.fill(content, 2 * frame + 5, content.length, (byte) 0);
        Files.write(journalFile(), content);

        assertThat(journal().replayed()).hasSize(2);
        assertThat(Files.size(journalFile())).isEqualTo(2L * frame);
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

    /// Control: a length above the largest frame at the end of the file is damage, even under a sound header CRC.
    @Test
    void lengthAboveTheLargestFrame_atEof_isDamage() throws Exception {
        twoRecords();
        Files.write(journalFile(), frameHeader(JournalCodec.MAX_FRAME + 1), StandardOpenOption.APPEND);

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

    // --- an open makes every record it replays durable: the tail is written again, then forced

    /// The bytes written again equal the bytes in the file, so the content cannot show the write. The modification time can:
    /// it is set back before the open, a write moves it, and a force alone does not.
    private Unit backdated() {
        return Result.lift(Causes::fromThrowable, () -> Files.setLastModifiedTime(journalFile(), BACKDATED))
                     .mapToUnit()
                     .unwrap();
    }

    private boolean writtenSinceBackdated() {
        return Result.lift(Causes::fromThrowable, () -> Files.getLastModifiedTime(journalFile()))
                     .map(time -> !time.equals(BACKDATED))
                     .unwrap();
    }

    /// Notes, at each force, whether the file was written since [#backdated].
    private Result<Unit> noted(List<Boolean> writtenAtForce, FileChannel channel) {
        writtenAtForce.add(writtenSinceBackdated());

        return StampJournal.forcing().apply(channel);
    }

    /// A PUT forced and a BUMP whole in the file but never forced, as a process that died before the force leaves it.
    private byte[] unforcedLastRecord() throws Exception {
        var first = journal();

        succeeded(first.append(StateRecord.Put.put(X, gs(1)), true));
        succeeded(first.append(StateRecord.Bump.bump(X, gs(2)), false));
        first.closed();

        return Files.readAllBytes(journalFile());
    }

    @Test
    void wholeUnforcedLastRecord_isWrittenAgainAndForced_beforeOpenReturns() throws Exception {
        var before = unforcedLastRecord();
        var writtenAtForce = new ArrayList<Boolean>();

        backdated();
        var reopened = succeeded(StampJournal.open(journalFile(), channel -> noted(writtenAtForce, channel)));

        assertThat(writtenAtForce).as("one force, and the tail was written before it").containsExactly(true);
        assertThat(reopened.replayed()).isEqualTo(putThenBump());
        assertThat(Files.readAllBytes(journalFile())).as("the same bytes at the same offsets").isEqualTo(before);
    }

    @Test
    void openFails_whenTheForceOfTheTailFails() throws Exception {
        var before = unforcedLastRecord();
        var refused = StampJournal.open(journalFile(), _ -> Causes.cause("force failed").result());

        assertThat(refusal(refused).message()).isEqualTo("force failed");
        assertThat(Files.readAllBytes(journalFile())).isEqualTo(before);
    }

    @Test
    void recordWhoseForceFailed_isWrittenAgain_notOnlyForced_onReopen() {
        var fail = new AtomicBoolean(true);
        var writtenAtForce = new ArrayList<Boolean>();
        var journal = succeeded(StampJournal.open(journalFile(),
                                                  channel -> fail.getAndSet(false)
                                                             ? Causes.cause("force failed").result()
                                                             : noted(writtenAtForce, channel)));

        assertThat(journal.append(StateRecord.Put.put(X, gs(1)), true).isFailure()).isTrue();

        backdated();
        var reopened = succeeded(journal.reopened());

        assertThat(writtenAtForce).as("a failed force may leave the page marked clean, so a force alone saves nothing")
                                  .containsExactly(true);
        assertThat(reopened.replayed()).containsExactly(StateRecord.Put.put(X, gs(1)));
    }

    /// A PUT and two BUMPs, then half a frame. Opening it forces the cut first, so the forcer can act on the file between
    /// the scan and the rewrite of the tail.
    private byte[] threeRecordsAndATear() throws Exception {
        var first = journal();

        succeeded(first.append(StateRecord.Put.put(X, gs(1)), true));
        succeeded(first.append(StateRecord.Bump.bump(X, gs(2)), true));
        succeeded(first.append(StateRecord.Bump.bump(X, gs(3)), true));
        first.closed();
        var whole = Files.readAllBytes(journalFile());

        Files.write(journalFile(), Arrays.copyOf(whole, FRAME / 2), StandardOpenOption.APPEND);

        return whole;
    }

    private static Result<Unit> zeroed(FileChannel channel) {
        return Result.lift(Causes::fromThrowable, () -> channel.write(ByteBuffer.allocate((int) channel.size()), 0))
                     .mapToUnit();
    }

    /// The device lost every page between the scan and the rewrite: what comes back is exactly what the open wrote.
    @Test
    void tail_isWrittenFromTheScannedBytes_wholeAndOnlyAfterTheSnapshot() throws Exception {
        var whole = threeRecordsAndATear();
        var cutForced = new AtomicBoolean(false);
        var expected = whole.clone();

        Arrays.fill(expected, 0, FRAME, (byte) 0);
        succeeded(StampJournal.open(journalFile(),
                                    channel -> cutForced.getAndSet(true)
                                               ? StampJournal.forcing().apply(channel)
                                               : zeroed(channel),
                                    StampJournal.SnapshotBound.snapshotBound(1, FRAME)));

        assertThat(Files.readAllBytes(journalFile())).as("every record after the snapshot, and nothing before it")
                                                     .isEqualTo(expected);
    }

    @Test
    void openFails_whenTheTailCannotBeWritten() throws Exception {
        threeRecordsAndATear();

        var refused = StampJournal.open(journalFile(), channel -> Result.lift(Causes::fromThrowable, channel::close));

        assertThat(refused.isFailure()).as("the channel was closed before the tail was written").isTrue();
    }

    @Test
    void damagedJournal_isNeitherWrittenNorForced() throws Exception {
        var content = threeIncCloses();
        var forces = new AtomicInteger();

        content[content.length / 3 + 5] ^= 0x5a;
        Files.write(journalFile(), content);
        backdated();

        assertThat(refusal(StampJournal.open(journalFile(), channel -> counted(forces, channel))))
            .isInstanceOf(JournalDamaged.class);
        assertThat(writtenSinceBackdated()).isFalse();
        assertThat(forces.get()).isZero();
    }

    @Test
    void journalShorterThanItsSnapshot_isNeitherWrittenNorForced() throws Exception {
        twoRecords();
        var forces = new AtomicInteger();

        backdated();

        assertThat(refusal(StampJournal.open(journalFile(),
                                             channel -> counted(forces, channel),
                                             StampJournal.SnapshotBound.snapshotBound(3, 3L * FRAME))))
            .isInstanceOf(CheckpointDamaged.class);
        assertThat(writtenSinceBackdated()).isFalse();
        assertThat(forces.get()).isZero();
    }
}
