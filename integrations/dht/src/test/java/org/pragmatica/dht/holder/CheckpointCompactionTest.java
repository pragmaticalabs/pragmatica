// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.HolderError.CheckpointDamaged;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.BlockId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.ds;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.dht.holder.StorageMutation.Collect.collect;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// D9b-2 (C-D9B-2 G2, G6, G9; C-D9B-MECH G10; map section 3): a partition's journal is folded into numbered generations,
/// each committed by its `PartitionCheckpointAnchor`. "Reopen" is a new [GlobalBlockStore] and holder over the same journal
/// directory and tier, as a process restart builds them; a crash is modelled by the files it leaves.
class CheckpointCompactionTest {
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();
    private static final Set<NodeId> ABC = Set.of(A, B, C);
    private static final Partition PARTITION = Partition.partition(7).unwrap();
    /// A tail floor no test reaches: compaction runs only when a test asks for it.
    private static final long NEVER = Long.MAX_VALUE / 4;
    private static final Cause DIRECTORY_FORCE_FAILED = Causes.cause("anchor renamed, directory force failed");
    private static final Pattern GENERATION = Pattern.compile("p007\\.(\\d+)\\.stamps");

    @TempDir
    Path dir;

    private Path journalDir() {
        return dir.resolve("journal");
    }

    private Path gen(long generation) {
        return journalDir().resolve(GlobalBlockStore.generationName(PARTITION, generation));
    }

    private static AnchorName ckpt() {
        return GlobalBlockStore.anchorName(PARTITION).unwrap();
    }

    private Result<GlobalBlockStore> open(FakeTier tier, long tailFloor) {
        return GlobalBlockStore.globalBlockStore(PARTITION, journalDir(), tier, CALL_TIMEOUT, StampJournal.forcing(), tailFloor);
    }

    private Result<GlobalHolder> boot(FakeTier tier) {
        return open(tier, NEVER).flatMap(store -> GlobalHolder.globalHolder(A, view(1, 3, ABC), store));
    }

    /// Every kind of snapshot record: live blocks, a tombstone, an uncollected delete stamp after a collection floor,
    /// peer prefixes, and a view newer than the genesis.
    private static Unit populate(GlobalHolder holder) {
        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));
        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        succeeded(holder.applyStorageMutation(deleteOf(2, "z", 2)));
        succeeded(holder.applyStorageMutation(digestFrom(B, 1, 2, Map.of())));
        succeeded(holder.applyStorageMutation(digestFrom(C, 1, 2, Map.of())));
        succeeded(holder.applyStorageMutation(collect(ds(1))));
        succeeded(holder.applyRingView(view(1, 4, ABC)));

        return Unit.unit();
    }

    private record Live(FakeTier tier, GlobalBlockStore store, GlobalHolder holder) {}

    private Live populated() {
        var tier = fakeTier();
        var store = open(tier, NEVER).unwrap();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        populate(holder);

        return new Live(tier, store, holder);
    }

    /// One compaction of the live store over the holder's state: the commit wrote generation `generation` and its anchor.
    private Unit compacted(Live live, long generation) {
        succeeded(live.store().compacted(live.holder().state()));

        assertThat(live.tier().anchorVersions(ckpt())).as("compaction committed anchor %d", generation).contains(generation);
        assertThat(Files.exists(gen(generation))).as("compaction wrote generation %d", generation).isTrue();

        return Unit.unit();
    }

    private PartitionCheckpointAnchor newestAnchor(FakeTier tier) {
        var anchor = tier.latestAnchor(ckpt()).await().unwrap().unwrap();

        return PartitionCheckpointAnchor.decoded(anchor.version(), anchor.value()).unwrap();
    }

    private static Unit truncate(Path file, long size) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(size);
        }

        return Unit.unit();
    }

    private List<Long> generations() throws IOException {
        try (Stream<Path> files = Files.list(journalDir())) {
            return files.map(file -> GENERATION.matcher(file.getFileName().toString()))
                        .filter(Matcher::matches)
                        .map(matcher -> Long.parseLong(matcher.group(1)))
                        .sorted()
                        .toList();
        }
    }

    // --- C1: a crash in each window of map section 3 replays the pre-compaction state S

    @Test
    void crashWhileWritingTheSnapshot_replaysTheStateBefore_andDeletesThePartialGeneration() throws IOException {
        var live = populated();
        var before = live.holder().state();

        compacted(live, 1);
        live.tier().removeAnchor(ckpt(), 1);
        truncate(gen(1), Files.size(gen(1)) / 2);

        assertThat(boot(live.tier()).unwrap().state()).isEqualTo(before);
        assertThat(Files.exists(gen(1))).as("an uncommitted generation is deleted at boot").isFalse();
    }

    /// Map section 3, step order: the anchor is the commit point only if the snapshot it names was forced first. The
    /// forcer records the size of every channel it forces; the anchor write records what was forced by then.
    @Test
    void anchorIsWrittenOnlyAfterItsSnapshotWasForced() throws IOException {
        var forcedSizes = new CopyOnWriteArrayList<Long>();
        var forcedAtAnchor = new AtomicReference<List<Long>>(List.of());
        StampJournal.Forcer recording = channel -> Result.lift(Causes::fromThrowable, channel::size)
                                                         .onSuccess(forcedSizes::add)
                                                         .flatMap(_ -> StampJournal.forcing().apply(channel));
        var tier = fakeTier();
        var store = GlobalBlockStore.globalBlockStore(PARTITION, journalDir(), tier, CALL_TIMEOUT, recording, NEVER).unwrap();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        populate(holder);
        tier.whenPutAnchor((name, version, value) -> recordedThenStored(tier, forcedAtAnchor, forcedSizes, name, version, value));

        succeeded(store.compacted(holder.state()));

        var anchor = newestAnchor(tier);

        assertThat(Files.size(gen(0))).as("generation 0 is not the size of the snapshot").isNotEqualTo(anchor.snapshotEnd());
        assertThat(forcedAtAnchor.get()).as("the snapshot of %d bytes was forced before its anchor", anchor.snapshotEnd())
                                        .contains(anchor.snapshotEnd());
    }

    /// What was forced when the anchor write began, then the write.
    private static Promise<Unit> recordedThenStored(FakeTier tier,
                                                    AtomicReference<List<Long>> forcedAtAnchor,
                                                    List<Long> forcedSizes,
                                                    AnchorName name,
                                                    long version,
                                                    byte[] value) {
        forcedAtAnchor.set(List.copyOf(forcedSizes));

        return tier.storeAnchor(name, version, value);
    }

    @Test
    void crashAfterTheSnapshotBeforeTheAnchor_replaysTheStateBefore_andDeletesTheUncommittedGeneration() {
        var live = populated();
        var before = live.holder().state();

        compacted(live, 1);
        live.tier().removeAnchor(ckpt(), 1);

        assertThat(boot(live.tier()).unwrap().state()).isEqualTo(before);
        assertThat(Files.exists(gen(1))).as("an uncommitted generation is deleted at boot").isFalse();
    }

    @Test
    void anchorWriteOfUnknownOutcome_thatLanded_awaitsReplay_andReplayKeepsEveryAckedRecord() {
        anchorWriteOfUnknownOutcome(true);
    }

    @Test
    void anchorWriteOfUnknownOutcome_thatDidNotLand_awaitsReplay_andReplayKeepsEveryAckedRecord() {
        anchorWriteOfUnknownOutcome(false);
    }

    /// Window (3): the rename may have published the anchor before the directory force failed, so the outcome is unknown.
    /// The region that triggered the compaction keeps its success: its record was forced in the old generation first.
    private Unit anchorWriteOfUnknownOutcome(boolean landed) {
        var tier = fakeTier();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), open(tier, 1).unwrap()).unwrap();

        populate(holder);

        var writes = tier.anchorWrites();

        tier.whenPutAnchor(landed
                           ? (name, version, value) -> tier.storeAnchor(name, version, value)
                                                           .flatMap(_ -> DIRECTORY_FORCE_FAILED.<Unit> promise())
                           : (_, _, _) -> DIRECTORY_FORCE_FAILED.<Unit> promise());

        for (var i = 0; i < 200 && tier.anchorWrites() == writes; i++) {
            succeeded(holder.applyStorageMutation(putOf("w" + i, 1, 1)));
        }

        assertThat(tier.anchorWrites()).as("a compaction ran after a region").isGreaterThan(writes);
        assertThat(holder.isUp()).as("an anchor write of unknown outcome takes the holder to replay").isFalse();

        var acked = holder.state();

        tier.whenPutAnchor(tier::storeAnchor);
        succeeded(holder.restart());

        assertThat(holder.state()).isEqualTo(acked);

        return Unit.unit();
    }

    @Test
    void crashAfterTheAnchorBeforeAnyAppend_replaysTheStateBefore_andTheNextAckedRecordSurvives() {
        var live = populated();
        var before = live.holder().state();

        compacted(live, 1);

        var reopened = boot(live.tier()).unwrap();

        assertThat(reopened.state()).isEqualTo(before);

        succeeded(reopened.applyStorageMutation(putOf("r", 1, 1)));

        assertThat(boot(live.tier()).unwrap().state()).isEqualTo(reopened.state());
    }

    @Test
    void pruneThatFails_leavesSurplusVersions_replaysTheStateBefore_andTheNextCompactionPrunesThem() throws IOException {
        var live = populated();
        var before = live.holder().state();

        live.tier().whenPruneAnchors((_, _) -> DIRECTORY_FORCE_FAILED.<Unit> promise());

        for (var generation = 1; generation <= 9; generation++) {
            compacted(live, generation);
        }

        assertThat(live.tier().anchorVersions(ckpt())).as("no version pruned").hasSize(9);
        assertThat(boot(live.tier()).unwrap().state()).isEqualTo(before);

        live.tier().whenPruneAnchors(live.tier()::pruneBelow);
        compacted(live, 10);

        assertThat(live.tier().anchorVersions(ckpt())).containsExactly(3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        assertThat(generations()).containsExactly(3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
    }

    // --- C-D9B-2.F2: every open re-puts the newest anchor before it adopts that generation or appends to it. A rename
    // whose directory force failed is visible but may not be durable, and a retried directory force can report success
    // for a lost entry, so the anchor is written again: partial, force, rename, directory force (the tier's putAnchor).

    /// A compaction whose anchor write landed but whose directory force failed: the holder awaits replay, generation
    /// `generation` holds its snapshot only, and `acked` is every acknowledged change.
    private record Unknown(FakeTier tier, GlobalHolder holder, HolderState acked, long generation, long snapshotEnd) {}

    private Unknown compactionOfUnknownOutcome() {
        var tier = fakeTier();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), open(tier, 1).unwrap()).unwrap();

        populate(holder);
        tier.whenPutAnchor((name, version, value) -> tier.storeAnchor(name, version, value)
                                                         .flatMap(_ -> DIRECTORY_FORCE_FAILED.<Unit> promise()));

        for (var i = 0; i < 200 && holder.isUp(); i++) {
            succeeded(holder.applyStorageMutation(putOf("w" + i, 1, 1)));
        }

        assertThat(holder.isUp()).as("an anchor write of unknown outcome takes the holder to replay").isFalse();

        var anchor = newestAnchor(tier);

        assertThat(gen(anchor.generation()).toFile().length()).as("the unknown compaction's generation holds its snapshot only")
                                                              .isEqualTo(anchor.snapshotEnd());

        return new Unknown(tier, holder, holder.state(), anchor.generation(), anchor.snapshotEnd());
    }

    /// Each re-put as (version, size of that version's generation file when the write began), then the write.
    private Fn3<Promise<Unit>, AnchorName, Long, byte[]> recordingRePuts(FakeTier tier, List<List<Long>> rePuts) {
        return (name, version, value) -> sizeRecordedThenStored(tier, rePuts, name, version, value);
    }

    private Promise<Unit> sizeRecordedThenStored(FakeTier tier,
                                                 List<List<Long>> rePuts,
                                                 AnchorName name,
                                                 long version,
                                                 byte[] value) {
        rePuts.add(List.of(version, gen(version).toFile().length()));

        return tier.storeAnchor(name, version, value);
    }

    /// F2 must-fail (i), on the reopen from AWAITING_REPLAY.
    @Test
    void anchorDirectoryForceFailedOnce_reopenRePutsTheAnchor_beforeTheFirstAppendToItsGeneration() {
        var unknown = compactionOfUnknownOutcome();
        var rePuts = new CopyOnWriteArrayList<List<Long>>();

        unknown.tier().whenPutAnchor(recordingRePuts(unknown.tier(), rePuts));
        succeeded(unknown.holder().restart());

        assertThat(rePuts).as("the newest anchor re-put by the reopen, its generation still the snapshot alone")
                          .containsExactly(List.of(unknown.generation(), unknown.snapshotEnd()));
        assertThat(unknown.holder().state()).isEqualTo(unknown.acked());

        succeeded(unknown.holder().applyStorageMutation(putOf("after", 1, 1)));

        assertThat(gen(unknown.generation()).toFile().length()).as("the first append after the re-put lands in its generation")
                                                               .isGreaterThan(unknown.snapshotEnd());
    }

    /// F2 must-fail (i), on a cold boot: the process that saw the failed directory force may be gone, so every open re-puts.
    @Test
    void everyColdBoot_rePutsTheNewestAnchor_beforeTheFirstAppendToItsGeneration() {
        var live = populated();

        compacted(live, 1);

        var anchor = newestAnchor(live.tier());
        var rePuts = new CopyOnWriteArrayList<List<Long>>();

        live.tier().whenPutAnchor(recordingRePuts(live.tier(), rePuts));

        var booted = boot(live.tier()).unwrap();

        assertThat(rePuts).as("the newest anchor re-put at boot, its generation still the snapshot alone")
                          .containsExactly(List.of(1L, anchor.snapshotEnd()));

        succeeded(booted.applyStorageMutation(putOf("after", 1, 1)));

        assertThat(gen(1).toFile().length()).isGreaterThan(anchor.snapshotEnd());
    }

    /// F2 must-fail (ii): the re-put's force fails, so the holder stays AWAITING_REPLAY and nothing is appended; a cold boot
    /// whose re-put fails is refused the same way.
    @Test
    void rePutThatFails_keepsTheHolderAwaitingReplay_andNoAppendLands() {
        var unknown = compactionOfUnknownOutcome();

        unknown.tier().whenPutAnchor((_, _, _) -> DIRECTORY_FORCE_FAILED.<Unit> promise());

        refusal(unknown.holder().restart());

        assertThat(unknown.holder().isUp()).as("a failed re-put leaves the holder awaiting replay").isFalse();

        refusal(unknown.holder().applyStorageMutation(putOf("refused", 1, 1)));
        refusal(boot(unknown.tier()));

        assertThat(gen(unknown.generation()).toFile().length()).as("no append reached the unknown compaction's generation")
                                                               .isEqualTo(unknown.snapshotEnd());
    }

    /// F2 must-fail (iii): power loss after the failed force, the rename lost. Boot sees the anchor before it, and no
    /// acknowledged record is lost, because none was appended to the lost anchor's generation.
    @Test
    void powerLossAfterTheFailedForce_renameLost_bootSeesTheOlderAnchor_andLosesNoAckedRecord() {
        var unknown = compactionOfUnknownOutcome();

        unknown.tier().whenPutAnchor((_, _, _) -> DIRECTORY_FORCE_FAILED.<Unit> promise());
        refusal(unknown.holder().restart());
        unknown.tier().removeAnchor(ckpt(), unknown.generation());
        unknown.tier().whenPutAnchor(unknown.tier()::storeAnchor);

        var booted = boot(unknown.tier()).unwrap();

        assertThat(newestAnchor(unknown.tier()).generation()).isEqualTo(unknown.generation() - 1);
        assertThat(booted.state()).isEqualTo(unknown.acked());
        assertThat(gen(unknown.generation())).as("the generation no durable anchor names is deleted").doesNotExist();
    }

    // --- C2 [G2]: a snapshot shorter than the anchor says is damaged, never a torn tail

    @Test
    void snapshotCutAfterNMinusOneWholeRecords_isDamaged_andTheFileIsLeftAsItIs() throws IOException {
        var live = populated();

        compacted(live, 1);

        var anchor = newestAnchor(live.tier());
        var scan = JournalCodec.scan(Files.readAllBytes(gen(1)));
        var n = (int) anchor.snapshotRecords();

        assertThat(n).as("a snapshot of several records").isGreaterThan(2);
        assertThat(scan.ends().get(n - 1)).as("the anchor's snapshot end").isEqualTo(anchor.snapshotEnd());

        truncate(gen(1), scan.ends().get(n - 2));

        var size = Files.size(gen(1));

        assertThat(refusal(open(live.tier(), NEVER))).isInstanceOf(CheckpointDamaged.class);
        assertThat(Files.size(gen(1))).as("a damaged generation is never cut").isEqualTo(size);
    }

    @Test
    void snapshotCutInsideItsLastRecord_isDamaged_notATornTail_andTheFileIsLeftAsItIs() throws IOException {
        var live = populated();

        compacted(live, 1);

        var anchor = newestAnchor(live.tier());
        var scan = JournalCodec.scan(Files.readAllBytes(gen(1)));
        var n = (int) anchor.snapshotRecords();

        truncate(gen(1), scan.ends().get(n - 2) + 3);

        var size = Files.size(gen(1));

        assertThat(refusal(open(live.tier(), NEVER))).isInstanceOf(CheckpointDamaged.class);
        assertThat(Files.size(gen(1))).as("a damaged generation is never cut").isEqualTo(size);
    }

    @Test
    void tornTailAfterTheSnapshot_isCut_andTheSnapshotIsKept() throws IOException {
        var live = populated();

        compacted(live, 1);
        succeeded(live.holder().applyStorageMutation(putOf("t", 1, 1)));

        var before = live.holder().state();
        var withTail = Files.size(gen(1));

        Files.write(gen(1), new byte[]{0, 0, 0, 40, 7, 7}, StandardOpenOption.APPEND);

        assertThat(boot(live.tier()).unwrap().state()).isEqualTo(before);
        assertThat(Files.size(gen(1))).as("only the torn frame after the snapshot is cut").isEqualTo(withTail);
    }

    // --- C3 [G9]: an undecodable newest anchor is damaged, with no fallback to an older version

    @Test
    void undecodableNewestAnchor_isDamaged_withNoFallbackToTheOlderVersion() {
        var live = populated();

        compacted(live, 1);
        compacted(live, 2);
        live.tier().storeAnchor(ckpt(), 2L, new byte[]{1, 2, 3});

        assertThat(refusal(open(live.tier(), NEVER))).isInstanceOf(CheckpointDamaged.class);
        assertThat(live.tier().anchorVersions(ckpt())).as("nothing is deleted on damage").containsExactly(1L, 2L);
    }

    @Test
    void newestAnchorNamingAnotherGeneration_isDamaged() {
        var live = populated();

        compacted(live, 1);

        var value = live.tier().latestAnchor(ckpt()).await().unwrap().unwrap().value();

        live.tier().storeAnchor(ckpt(), 2L, value);

        assertThat(refusal(open(live.tier(), NEVER))).isInstanceOf(CheckpointDamaged.class);
    }

    @Test
    void anchorWithoutItsGenerationFile_isDamaged() throws IOException {
        var live = populated();

        compacted(live, 1);
        Files.delete(gen(1));

        assertThat(refusal(open(live.tier(), NEVER))).isInstanceOf(CheckpointDamaged.class);
    }

    @Test
    void noAnchorAndOnlyLaterGenerations_isDamaged() throws IOException {
        var live = populated();

        compacted(live, 1);
        live.tier().removeAnchor(ckpt(), 1);
        Files.delete(gen(0));

        assertThat(refusal(open(live.tier(), NEVER))).isInstanceOf(CheckpointDamaged.class);
    }

    // --- C4: a generation above the newest anchor is not replayed and is deleted at boot

    @Test
    void generationAboveTheNewestAnchor_isNotReplayed_andIsDeletedAtBoot() throws IOException {
        var live = populated();

        compacted(live, 1);

        var before = live.holder().state();
        var frame = JournalCodec.frame(StateRecord.Put.put(block("z"), gs(4))).unwrap();

        Files.write(gen(2), Files.readAllBytes(gen(1)));
        Files.write(gen(2), frame, StandardOpenOption.APPEND);

        var reopened = boot(live.tier()).unwrap();

        assertThat(reopened.state()).isEqualTo(before);
        assertThat(reopened.state().liveStamp(block("z")).isEmpty()).as("the uncommitted PUT is not replayed").isTrue();
        assertThat(Files.exists(gen(2))).as("the uncommitted generation is deleted").isFalse();
    }

    // --- C5: retention is 8 versions

    @Test
    void afterNineCompactions_exactlyEightAnchorVersionsAndEightGenerationsRemain() throws IOException {
        var live = populated();

        for (var generation = 1; generation <= 9; generation++) {
            compacted(live, generation);
        }

        assertThat(live.tier().anchorVersions(ckpt())).containsExactly(2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
        assertThat(generations()).containsExactly(2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
        assertThat(boot(live.tier()).unwrap().state()).isEqualTo(live.holder().state());
    }

    // --- C6: no anchor bytes are written per put (Phase 1 exit); the anchor is written only by a compaction

    @Test
    void putsBelowTheTrigger_writeNoAnchor_andTheTriggeringPutCompactsOnce() {
        var tier = fakeTier();
        var store = open(tier, 64).unwrap();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        for (var i = 0; i < 63; i++) {
            succeeded(holder.applyStorageMutation(putOf("b" + i, 1, 1)));
        }

        assertThat(tier.anchorWrites()).as("anchor writes after 63 puts below the trigger").isZero();

        succeeded(holder.applyStorageMutation(putOf("b63", 1, 1)));

        assertThat(tier.anchorWrites()).as("the 65th record exceeds the tail floor of 64: one compaction").isEqualTo(1);
        assertThat(store.generation()).isEqualTo(1L);
        assertThat(boot(tier).unwrap().state()).isEqualTo(holder.state());
    }

    /// F3: a compaction resets the tail, so the trigger is measured from the new generation's snapshot: up to
    /// `max(floor, 2 x snapshotRecords)` puts after it write no anchor, and the next put writes exactly one.
    @Test
    void afterACompaction_theTailStartsAtZero_andTheNextCompactionWaitsForAFullTail() {
        var tier = fakeTier();
        var store = open(tier, 64).unwrap();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        for (var i = 0; i < 64; i++) {
            succeeded(holder.applyStorageMutation(putOf("b" + i, 1, 1)));
        }

        assertThat(tier.anchorWrites()).as("the first compaction").isEqualTo(1);

        var threshold = Math.max(64, 2 * newestAnchor(tier).snapshotRecords());

        for (var i = 0; i < threshold; i++) {
            succeeded(holder.applyStorageMutation(putOf("c" + i, 1, 1)));
        }

        assertThat(tier.anchorWrites()).as("%d puts after the compaction, none above the trigger", threshold).isEqualTo(1);

        succeeded(holder.applyStorageMutation(putOf("next", 1, 1)));

        assertThat(tier.anchorWrites()).as("the put that exceeds the trigger compacts once").isEqualTo(2);
        assertThat(store.generation()).isEqualTo(2L);
    }

    // --- F4: a snapshot record kind is checked on both sides of the snapshot end

    /// Generation 1 rewritten with `snapshot` as its snapshot, CRC-valid, and anchor 1 naming exactly its extent.
    private Unit generationOneWithSnapshot(FakeTier tier, HolderState state, List<StateRecord> snapshot) throws IOException {
        Files.delete(gen(1));

        var journal = StampJournal.open(gen(1), StampJournal.forcing()).unwrap();

        snapshot.forEach(record -> succeeded(journal.append(record, true)));

        var anchor = PartitionCheckpointAnchor.partitionCheckpointAnchor(1, snapshot.size(), journal.end(), state);

        journal.closed();
        tier.storeAnchor(ckpt(), 1L, anchor.encoded().unwrap()).await().unwrap();

        return Unit.unit();
    }

    private static StateRecord bumpedFirstPut(StateRecord record, BlockId first) {
        return record instanceof StateRecord.Put put && put.blockId().equals(first)
               ? StateRecord.Bump.bump(put.blockId(), put.stamp())
               : record;
    }

    @Test
    void bumpInsideTheSnapshotExtent_ofACrcValidGeneration_isDamaged() throws IOException {
        var live = populated();

        compacted(live, 1);

        var state = live.holder().state();
        var first = state.live().keySet().iterator().next();
        var snapshot = state.snapshot()
                            .stream()
                            .map(record -> bumpedFirstPut(record, first))
                            .toList();

        assertThat(snapshot).as("one BUMP in the snapshot").anyMatch(StateRecord.Bump.class::isInstance);

        generationOneWithSnapshot(live.tier(), state, snapshot);

        assertThat(refusal(boot(live.tier()))).isInstanceOf(CheckpointDamaged.class);
    }

    @Test
    void tombAfterTheSnapshotEnd_isDamaged() throws IOException {
        var live = populated();

        compacted(live, 1);

        var anchor = newestAnchor(live.tier());
        var journal = StampJournal.open(gen(1),
                                        StampJournal.forcing(),
                                        StampJournal.SnapshotBound.snapshotBound(anchor.snapshotRecords(), anchor.snapshotEnd()))
                                  .unwrap();

        succeeded(journal.append(StateRecord.Tomb.tomb(block("t"), ds(9), gs(9)), true));
        journal.closed();

        assertThat(refusal(boot(live.tier()))).isInstanceOf(CheckpointDamaged.class);
    }

    // --- C8 [G10]: the trigger predicate at both thresholds, each side of each

    @Test
    void compactionTrigger_firesOnlyAboveTheLargerOfTheFloorAndTwiceTheSnapshot() {
        var floor = GlobalBlockStore.COMPACTION_TAIL_FLOOR;

        assertThat(floor).as("the default floor (a marked guess)").isEqualTo(4096L);
        assertThat(GlobalBlockStore.compactionDue(4096, 0, floor)).as("tail = N").isFalse();
        assertThat(GlobalBlockStore.compactionDue(4097, 0, floor)).as("tail = N + 1").isTrue();
        assertThat(GlobalBlockStore.compactionDue(4096, 2048, floor)).as("tail = N = 2 x snapshot").isFalse();
        assertThat(GlobalBlockStore.compactionDue(4097, 2048, floor)).as("tail = N + 1 = 2 x snapshot + 1").isTrue();
        assertThat(GlobalBlockStore.compactionDue(6000, 3000, floor)).as("tail = 2 x snapshot > N").isFalse();
        assertThat(GlobalBlockStore.compactionDue(6001, 3000, floor)).as("tail = 2 x snapshot + 1").isTrue();
        assertThat(GlobalBlockStore.compactionDue(4097, 3000, floor)).as("above N, below 2 x snapshot").isFalse();
    }
}
