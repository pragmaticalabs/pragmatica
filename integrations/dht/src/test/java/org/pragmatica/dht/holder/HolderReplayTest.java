// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.api.RingViewError.StaleView;
import org.pragmatica.dht.holder.HolderError.BlockFileMissing;
import org.pragmatica.dht.holder.HolderError.JournalDamaged;
import org.pragmatica.dht.holder.HolderError.OutcomeUnknown;
import org.pragmatica.dht.holder.HolderError.PutStaleGcEpoch;
import org.pragmatica.dht.holder.HolderError.RepairChangedNothing;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_DOWN;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.assertRefused;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.ds;
import static org.pragmatica.dht.holder.HolderFixtures.frameHeader;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.liveOf;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.dht.holder.StorageMutation.Collect.collect;
import static org.pragmatica.dht.holder.StorageMutation.IncarnationClose.incarnationClose;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// D9b-1 replay (map section 2, rulings G1, G3, G5, G11, C-D9-LAYOUT-1): every holder field lives in one ordered journal
/// per partition, and a boot or a restart re-derives the holder state from that journal and nothing else. "Kill" is
/// dropping the holder and its store without closing anything; "reopen" is a new [GlobalBlockStore] over the same journal
/// directory and tier, and a new holder over it, as a process restart builds them.
class HolderReplayTest {
    /// 10 s because a real forced journal write has taken over 300 ms on a loaded runner.
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();

    /// Only for a tier put that answers late, on a store reopened over a written journal: the late put forces no record
    /// (the reopen writes the genesis record again and forces it while opening, outside the call timeout).
    private static final TimeSpan LATE_PUT_TIMEOUT = timeSpan(300).millis();
    private static final Set<NodeId> ABC = Set.of(A, B, C);
    private static final Partition PARTITION = Partition.partition(7).unwrap();

    @TempDir
    Path dir;

    private GlobalBlockStore storeOver(StorageTier tier, StampJournal.Forcer forcer) {
        return storeOver(tier, forcer, CALL_TIMEOUT);
    }

    private GlobalBlockStore storeOver(StorageTier tier, StampJournal.Forcer forcer, TimeSpan bound) {
        return GlobalBlockStore.globalBlockStore(PARTITION, dir.resolve("journal"), tier, bound, forcer)
                               .unwrap();
    }

    private Result<GlobalHolder> boot(StorageTier tier) {
        return GlobalHolder.globalHolder(A, view(1, 3, ABC), storeOver(tier, StampJournal.forcing()));
    }

    private GlobalHolder booted(StorageTier tier) {
        return boot(tier).unwrap();
    }

    /// B and C report applied prefix `(1, delIdx)` through digests that carry no blocks.
    /// The first boot forces the genesis record under [#CALL_TIMEOUT]; the reopen replays it, writes it again and
    /// forces it while opening, outside the call timeout.
    private GlobalHolder latePutBooted(StorageTier tier) {
        booted(tier);
        var store = storeOver(tier, StampJournal.forcing(), LATE_PUT_TIMEOUT);

        return GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();
    }

    private static Unit peersReport(GlobalHolder holder, long delIdx) {
        succeeded(holder.applyStorageMutation(digestFrom(B, 1, delIdx, Map.of())));
        succeeded(holder.applyStorageMutation(digestFrom(C, 1, delIdx, Map.of())));

        return Unit.unit();
    }

    private Path journalFile() {
        return dir.resolve("journal").resolve("p007.0.stamps");
    }

    // --- MF-1 (C-D9-PORT-1 FI-1): a tier put that completes after its timeout

    @Test
    void latePut_awaitsReplay_andAfterReplayTheBlockIsNotLiveAndReadRefusesIt() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier().whenPut((_, _) -> late);
        var holder = latePutBooted(tier);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);
        succeeded(tier.applyPut(block("x"), bytes("x")).await());
        late.resolve(Result.success(Unit.unit()));
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);

        tier.whenPut(tier::applyPut);
        succeeded(holder.restart());

        assertThat(holder.isUp()).as("restart from AWAITING_REPLAY replays the journal").isTrue();
        assertThat(holder.state().live()).as("the PUT record was never appended").isEmpty();
        assertThat(succeeded(holder.sendDigest()).live()).isEmpty();
        assertRefused(storeOver(tier, StampJournal.forcing()).read(block("x")), HolderError.BlockMissing.class);
        assertThat(tier.holds(block("x")).await().unwrap()).as("the late file is an orphan").isTrue();
    }

    // --- MF-1b: an append whose force fails, but whose bytes landed

    @Test
    void forceFailedAppend_isOutcomeUnknown_thenReplayShowsTheBlockLive_andTheNextAppendKeepsIt() {
        var failNext = new AtomicBoolean(false);
        StampJournal.Forcer forcer = channel -> failNext.getAndSet(false)
                                                ? Causes.cause("force failed after the write").result()
                                                : StampJournal.forcing().apply(channel);
        var tier = fakeTier();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), storeOver(tier, forcer)).unwrap();

        failNext.set(true);
        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);
        assertThat(holder.isUp()).isFalse();

        succeeded(holder.restart());
        assertThat(holder.state().live().keySet()).as("the record landed, so replay lists the block")
                                                  .isEqualTo(Set.of(block("x")));

        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));
        var reopened = booted(tier);

        assertThat(reopened.state().live().keySet()).as("the append after replay did not overwrite the landed record")
                                                    .isEqualTo(Set.of(block("x"), block("y")));
    }

    // --- MF-2 (C-D9-LAYOUT-1): a block file with no journal entry is never adopted

    @Test
    void plantedBlockFile_withNoJournalEntry_isNotLive_notInTheDigest_andReadRefusesIt() {
        var tier = fakeTier();

        succeeded(tier.applyPut(block("planted"), bytes("planted")).await());
        var holder = booted(tier);

        assertThat(holder.state().live()).isEmpty();
        assertThat(succeeded(holder.sendDigest()).live()).isEmpty();
        assertRefused(storeOver(tier, StampJournal.forcing()).read(block("planted")), HolderError.BlockMissing.class);
    }

    // --- MF-3 (C-D9-LAYOUT-1): a journal entry whose block file is missing is damage

    @Test
    void putEntryWhoseFileWasRemoved_isBlockFileMissing_atBoot() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(tier.delete(block("x")).await());

        assertThat(refusal(boot(tier))).isInstanceOf(BlockFileMissing.class);
    }

    @Test
    void putEntryWhoseFileWasRemoved_isBlockFileMissing_atRestart_andTheHolderStaysDown() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(holder.crash());
        succeeded(tier.delete(block("x")).await());

        assertThat(refusal(holder.restart())).isInstanceOf(BlockFileMissing.class);
        assertThat(holder.isUp()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);
    }

    // --- MF-4 (#4188, C-D9B-G3): journal-first drop; a crash between the forced record and the unlink

    @Test
    void delete_whoseUnlinkNeverHappened_isAppliedAndBootsWithTheBlockAbsent_andTheFileAnOrphan() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> new FileError.DeleteFailed(Path.of("x"), "crash before the unlink").promise());

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 3)));
        var reopened = booted(tier);

        assertThat(reopened.state().live()).isEmpty();
        assertThat(reopened.state().tombstone(block("x")).isPresent()).isTrue();
        assertThat(tier.holds(block("x")).await().unwrap()).as("the file is an orphan").isTrue();
    }

    @Test
    void repairUndo_whoseUnlinkNeverHappened_bootsWithTheAdoptedBlockAbsent_andTheFileAnOrphan() {
        var tier = fakeTier();

        tier.whenPut((id, content) -> id.equals(block("y"))
                                      ? new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise()
                                      : tier.applyPut(id, content));
        tier.whenDelete(_ -> new FileError.DeleteFailed(Path.of("x"), "crash before the unlink").promise());
        var holder = booted(tier);
        var digest = new HashMap<>(liveOf("x", 1));

        digest.putAll(liveOf("y", 1));
        refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, digest)));

        assertThat(holder.isUp()).as("an unlink failure is not a failed region").isTrue();
        var reopened = booted(tier);

        assertThat(reopened.state().live()).isEmpty();
        assertRefused(storeOver(tier, StampJournal.forcing()).read(block("x")), HolderError.BlockMissing.class);
        assertThat(tier.holds(block("x")).await().unwrap()).as("the file is an orphan").isTrue();
    }

    // --- MF-5: ack, kill, reopen, one field at a time

    @Test
    void put_survivesReopen_asLive() {
        var tier = fakeTier();

        succeeded(booted(tier).applyStorageMutation(putOf("x", 1, 1)));

        assertThat(booted(tier).state().live()).isEqualTo(Map.of(block("x"), gs(3)));
    }

    @Test
    void delete_survivesReopen_asTombstonePrefixAndStamp() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 3)));
        var reopened = booted(tier).state();

        assertThat(reopened.live()).isEmpty();
        assertThat(reopened.tombstone(block("x")).unwrap()).isEqualTo(Tombstone.tombstone(ds(1), gs(3)));
        assertThat(reopened.appliedDelPrefix()).isEqualTo(ds(1));
        assertThat(reopened.peerPrefix(A)).isEqualTo(ds(1));
        assertThat(reopened.delLogStamps()).containsExactly(gs(3));
    }

    @Test
    void incarnationCrossing_survivesReopen_asTheNextIncarnationAtIndexZero_withEmptyStamps() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        succeeded(holder.applyStorageMutation(incarnationClose(1, 1, 2)));
        var reopened = booted(tier).state();

        assertThat(reopened.appliedDelPrefix()).isEqualTo(delSeq(2, 0));
        assertThat(reopened.peerPrefix(A)).isEqualTo(delSeq(2, 0));
        assertThat(reopened.delLogStamps()).isEmpty();
    }

    @Test
    void collection_survivesReopen_asFloorCollectedStampAndDroppedTombstones() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        succeeded(holder.applyStorageMutation(deleteOf(2, "y", 2)));
        peersReport(holder, 2);
        succeeded(holder.applyStorageMutation(collect(ds(1))));
        var reopened = booted(tier).state();

        assertThat(reopened.gcFloor()).isEqualTo(ds(1));
        assertThat(reopened.collectedGcStamp().unwrap()).isEqualTo(gs(1));
        assertThat(reopened.tombstone(block("x")).isEmpty()).isTrue();
        assertThat(reopened.tombstone(block("y")).isPresent()).isTrue();
    }

    @Test
    void view_survivesReopen_andTheRebuiltFenceRefusesAnOlderView() {
        var tier = fakeTier();

        succeeded(booted(tier).applyRingView(view(3, 4, ABC)));
        var reopened = booted(tier);

        assertThat(reopened.state().view()).isEqualTo(view(3, 4, ABC));
        assertRefused(reopened.applyRingView(view(2, 4, ABC)), StaleView.class);
    }

    @Test
    void peerDigest_followedByAForcedRecord_survivesReopen_asThePeerPrefix() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        succeeded(holder.applyStorageMutation(digestFrom(B, 1, 1, Map.of())));
        succeeded(holder.applyStorageMutation(putOf("z", 1, 1)));

        assertThat(booted(tier).state().peerPrefix(B)).isEqualTo(ds(1));
    }

    // --- MF-6 (G11): restart replays from the disk, never resumes the memory

    @Test
    void restart_afterCrash_reflectsARecordAppendedOutOfBand() {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(holder.crash());
        succeeded(storeOver(tier, StampJournal.forcing()).put(block("w"), bytes("w"), gs(3)));
        succeeded(holder.restart());

        assertThat(holder.state().live().keySet()).as("restart replayed the journal, not the memory")
                                                  .isEqualTo(Set.of(block("x"), block("w")));
    }

    // --- MF-8 (C-D9-LAYOUT-1): the partition comes only from the journal name

    @Test
    void partition_comesOnlyFromTheJournalName() {
        var tier = fakeTier();
        var five = Partition.partition(5).unwrap();
        var contents = List.of("a", "b", "c", "d", "e", "f", "g", "h");
        var store = GlobalBlockStore.globalBlockStore(five, dir.resolve("journal"), tier, CALL_TIMEOUT,
                                                      StampJournal.forcing()).unwrap();
        var holder = GlobalHolder.globalHolder(A, view(1, 3, ABC), store).unwrap();

        contents.forEach(content -> succeeded(holder.applyStorageMutation(putOf(content, 1, 1))));

        assertThat(Files.exists(dir.resolve("journal").resolve("p005.0.stamps"))).isTrue();
        var reopened = GlobalHolder.globalHolder(A, view(1, 3, ABC),
                                                 GlobalBlockStore.globalBlockStore(five, dir.resolve("journal"), tier,
                                                                                   CALL_TIMEOUT, StampJournal.forcing())
                                                                 .unwrap()).unwrap();
        var other = GlobalHolder.globalHolder(A, view(1, 3, ABC),
                                              GlobalBlockStore.globalBlockStore(Partition.partition(6).unwrap(),
                                                                                dir.resolve("journal"), tier,
                                                                                CALL_TIMEOUT, StampJournal.forcing())
                                                              .unwrap()).unwrap();

        assertThat(reopened.state().live().keySet()).as("every block of p005 replays into partition 5, whatever its shard")
                                                    .isEqualTo(contents.stream().map(HolderFixtures::block)
                                                                       .collect(Collectors.toSet()));
        assertThat(other.state().live()).as("no block is placed by its path").isEmpty();
    }

    // --- F-1 / F-2 (C-D9B-MECH): frames

    @Test
    void corruptFrame_followedByAValidOne_isDamage() throws Exception {
        var tier = fakeTier();
        var holder = booted(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        var afterX = Files.size(journalFile());

        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));
        var content = Files.readAllBytes(journalFile());

        content[(int) afterX - 10] ^= 0x5A;
        Files.write(journalFile(), content);

        assertThat(refusal(GlobalBlockStore.globalBlockStore(PARTITION,
                                                             dir.resolve("journal"),
                                                             tier,
                                                             CALL_TIMEOUT,
                                                             StampJournal.forcing())))
            .as("the store refuses to open a damaged journal, so no holder boots over it")
            .isInstanceOf(JournalDamaged.class);
    }

    @Test
    void partialLastFrame_atEof_isCut_andTheHolderBoots() throws Exception {
        var tier = fakeTier();

        succeeded(booted(tier).applyStorageMutation(putOf("x", 1, 1)));
        var partial = ByteBuffer.allocate(100).put(frameHeader(200)).array();

        Files.write(journalFile(), partial, StandardOpenOption.APPEND);
        var reopened = boot(tier);

        assertThat(reopened.isSuccess()).as("a frame of 200 declared bytes, 100 present at EOF, is a torn tail: "
                                            + reopened).isTrue();
        assertThat(reopened.unwrap().state().live().keySet()).isEqualTo(Set.of(block("x")));
    }

    // --- B1 (G11): a region is acknowledged only after its record is forced; counted like GlobalBlockStoreTest's bump

    private GlobalHolder bootedCounting(FakeTier tier, AtomicInteger forces) {
        return GlobalHolder.globalHolder(A, view(1, 3, ABC), storeOver(tier, channel -> counted(forces, channel))).unwrap();
    }

    private static Result<Unit> counted(AtomicInteger forces, FileChannel channel) {
        forces.incrementAndGet();

        return StampJournal.forcing().apply(channel);
    }

    @Test
    void incarnationClose_isAcknowledgedOnlyAfterItsRecordIsForced() {
        var forces = new AtomicInteger();
        var holder = bootedCounting(fakeTier(), forces);

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        var before = forces.get();

        succeeded(holder.applyStorageMutation(incarnationClose(1, 1, 2)));

        assertThat(forces.get()).as("INC_CLOSE acknowledged without a forced record").isGreaterThan(before);
    }

    @Test
    void collect_isAcknowledgedOnlyAfterItsRecordIsForced() {
        var forces = new AtomicInteger();
        var holder = bootedCounting(fakeTier(), forces);

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        succeeded(holder.applyStorageMutation(deleteOf(2, "y", 2)));
        peersReport(holder, 2);
        var before = forces.get();

        succeeded(holder.applyStorageMutation(collect(ds(1))));

        assertThat(forces.get()).as("COLLECT acknowledged without a forced record").isGreaterThan(before);
    }

    @Test
    void delete_isAcknowledgedOnlyAfterItsRecordIsForced() {
        var forces = new AtomicInteger();
        var holder = bootedCounting(fakeTier(), forces);
        var before = forces.get();

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));

        assertThat(forces.get()).as("DELETE acknowledged without a forced record").isGreaterThan(before);
    }

    // --- the D-I2b enforcers read the REPLAYED floor (DP:451) and collected stamp (DP:377); adopted from v4193c

    /// x deleted at sweep 1, every write-view peer at (1,1), then collected to (1,1): floor (1,1), collected stamp gs(1),
    /// x's tombstone dropped. Then crash and restart, so the state comes from the journal replay.
    private GlobalHolder collectedThenReplayed() {
        var holder = booted(fakeTier());

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));
        succeeded(holder.applyStorageMutation(digestFrom(B, 1, 1, Map.of())));
        succeeded(holder.applyStorageMutation(digestFrom(C, 1, 1, Map.of())));
        succeeded(holder.applyStorageMutation(collect(ds(1))));
        succeeded(holder.crash());
        succeeded(holder.restart());
        assertThat(holder.isUp()).as("restart replayed").isTrue();
        assertThat(holder.state().tombstone(block("x")).isEmpty()).as("x's tombstone was collected").isTrue();

        return holder;
    }

    /// DP:451 after replay: a digest whose block is at or below the replayed floor adopts nothing.
    @Test
    void afterReplay_digestBelowFloor_adoptsNothing() {
        var holder = collectedThenReplayed();

        assertRefused(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOf("x", 1))), RepairChangedNothing.class);
        assertThat(holder.state().live()).doesNotContainKey(block("x"));
    }

    /// DP:377 after replay: a put at the replayed collected stamp, of a block with no tombstone, is answered stale; a put
    /// above it is stored. Reached through a view of a higher ring version at a lower sweep (accepted by the D-I9 fence).
    @Test
    void afterReplay_putAtCollectedStamp_isAnsweredStale() {
        var holder = collectedThenReplayed();

        succeeded(holder.applyRingView(view(2, 1, ABC)));

        assertRefused(holder.applyStorageMutation(putOf("y", 2, 1)), PutStaleGcEpoch.class);
        assertThat(holder.state().live()).doesNotContainKey(block("y"));
        succeeded(holder.applyStorageMutation(putOf("z", 2, 2)));
        assertThat(holder.state().live()).containsKey(block("z"));
    }
}
