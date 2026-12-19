// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.BlockId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.api.GcStamp.gcStamp;
import static org.pragmatica.dht.holder.Digest.LiveBlock.liveBlock;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.dht.holder.StorageMutation.Collect.collect;
import static org.pragmatica.dht.holder.StorageMutation.Delete.delete;
import static org.pragmatica.dht.holder.StorageMutation.IncarnationClose.incarnationClose;
import static org.pragmatica.dht.holder.StorageMutation.Put.put;
import static org.pragmatica.dht.holder.StorageMutation.Repair.repair;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// MF-7, the G11 enforcer (D9b architect rulings): over random sequences of regions (accepted, refused, crash and
/// restart), a holder reopened over the same journal and tier has exactly the in-memory state the live holder had after
/// its last successful region. That equality is what lets `restart()` replay from the disk at any point: every region
/// whose result is visible has its record in the journal before it returns. A journal with no-op forces: an in-process
/// reopen reads what was written whether or not it was forced, and this test pins the record order and the fold, not the
/// device (forcing is pinned per record kind elsewhere).
class HolderReplayPropertyTest {
    private static final int CASES = 500;
    private static final int MAX_REGIONS = 40;
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();
    private static final Set<NodeId> ABC = Set.of(A, B, C);
    private static final List<String> POOL = List.of("p", "q", "r", "s", "t", "u");
    private static final StampJournal.Forcer NO_FORCE = _ -> Result.unitResult();
    private static final int MAX_TAIL_FLOOR = 8;

    @TempDir
    Path dir;

    /// D9b-2: each case compacts with a random tail floor of 1 to [#MAX_TAIL_FLOOR], so compactions fall at random
    /// points of the sequence and reopening reads an anchor, a snapshot and a tail; the anchors written over all cases
    /// prove that compactions ran.
    @Test
    void reopenedHolder_equalsTheLiveHolder_afterAnyRegionSequence() {
        var anchors = 0;

        for (var seed = 0; seed < CASES; seed++) {
            anchors += checkCase(seed);
        }

        assertThat(anchors).as("compactions ran across the cases").isPositive();
    }

    private int checkCase(int seed) {
        var random = new Random(seed);
        var tier = fakeTier();
        var journal = dir.resolve("case-" + seed);
        var tailFloor = 1 + random.nextInt(MAX_TAIL_FLOOR);
        var holder = holderOver(tier, journal, tailFloor);
        var regions = 1 + random.nextInt(MAX_REGIONS);
        var trail = new StringBuilder();

        for (var i = 0; i < regions; i++) {
            trail.append(step(holder, random)).append(' ');
        }

        var reopened = holderOver(tier, journal, tailFloor);

        assertThat(reopened.state()).as("seed %d, tail floor %d, regions: %s", seed, tailFloor, trail)
                                    .isEqualTo(holder.state());

        return tier.anchorWrites();
    }

    private static GlobalHolder holderOver(FakeTier tier, Path journal, long tailFloor) {
        return GlobalHolder.globalHolder(A,
                                         view(1, 3, ABC),
                                         GlobalBlockStore.globalBlockStore(Partition.partition(1).unwrap(),
                                                                           journal,
                                                                           tier,
                                                                           CALL_TIMEOUT,
                                                                           NO_FORCE,
                                                                           tailFloor)
                                                         .unwrap())
                           .unwrap();
    }

    private static String step(GlobalHolder holder, Random random) {
        var state = holder.state();
        var applied = state.appliedDelPrefix();

        return switch (random.nextInt(9)) {
            case 0, 1 -> "put:" + putStep(holder, state, random);
            case 2 -> "delete:" + holder.applyStorageMutation(delete(delSeq(applied.authInc(),
                                                                            applied.delIdx() + (random.nextInt(8) == 0 ? 2 : 1)),
                                                                     block(pick(random)),
                                                                     gcStamp(1, 1 + random.nextInt(6))))
                                        .isSuccess();
            case 3 -> "close:" + holder.applyStorageMutation(incarnationClose(applied.authInc(),
                                                                              applied.delIdx(),
                                                                              applied.authInc() + 1))
                                       .isSuccess();
            case 4 -> "repair:" + holder.applyStorageMutation(repair(Digest.digest(random.nextBoolean() ? B : C,
                                                                                   state.ringVersion(),
                                                                                   delSeq(applied.authInc(),
                                                                                          random.nextInt((int) applied.delIdx() + 1)),
                                                                                   digestLive(random))))
                                        .isSuccess();
            case 5 -> "collect:" + holder.applyStorageMutation(collect(delSeq(applied.authInc(),
                                                                             1 + random.nextInt((int) applied.delIdx() + 1))))
                                         .isSuccess();
            case 6 -> "view:" + holder.applyRingView(view(state.view().ringEpoch() + random.nextInt(2),
                                                          state.view().gcEpoch() + 1,
                                                          ABC))
                                      .isSuccess();
            case 7 -> "crash+restart:" + holder.crash().flatMap(_ -> holder.restart()).isSuccess();
            default -> "digest:" + holder.sendDigest().isSuccess();
        };
    }

    /// The content of a block is its name, so a block always hashes to the id it is put under.
    private static boolean putStep(GlobalHolder holder, HolderState state, Random random) {
        var content = pick(random);

        return holder.applyStorageMutation(put(state.ringVersion(),
                                               gcStamp(1, 1 + random.nextInt(6)),
                                               block(content),
                                               bytes(content)))
                     .isSuccess();
    }

    private static String pick(Random random) {
        return POOL.get(random.nextInt(POOL.size()));
    }

    private static Map<BlockId, LiveBlock> digestLive(Random random) {
        var live = new HashMap<BlockId, LiveBlock>();

        POOL.stream()
            .filter(_ -> random.nextInt(3) == 0)
            .forEach(content -> live.put(block(content), liveBlock(gcStamp(1, 1 + random.nextInt(6)), bytes(content))));

        return live;
    }
}
