// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.replica;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.replica.FeedFixtures.Key;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.cluster.state.kvstore.ReplicaSnapshot;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.ULID;

import static org.assertj.core.api.Assertions.assertThat;

/// #4334: after a worker received a stamp from its replica feed, in an entry or in a snapshot, every id it mints is above that stamp. The
/// worker's clock stands near the epoch in every test, so its clock never helps.
class ReplicaFeedMintFloorTest {
    private static final String FILTERED = "filtered";

    private final KVStore<StructuredKey, Object> core = ClientFixtures.store();

    @BeforeEach
    void coreHoldsAValue() {
        FeedFixtures.commit(core, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(core, 1, FeedFixtures.put("a", "1"));
    }

    /// A worker with its own clock, ids and store.
    private static final class Worker {
        final MessageRouter.MutableRouter router = MessageRouter.mutable();
        final SubmissionIds ids = SubmissionIds.submissionIds(() -> 1L);
        final KVStore<StructuredKey, Object> store = ClientFixtures.store(router);
        final ReplicaApplier<StructuredKey, Object> applier = ReplicaApplier.replicaApplier(store, 1 << 20, ids);

        void install(ReplicaSnapshot image) {
            applier.beginBuffering();
            applier.install(image.bytes(), image.tag(), image.revision(), image.anchor(), image.highestStamp()).unwrap();
            applier.beginLive();
        }

        ReplicaApplier.Step receive(ReplicaEntry entry) {
            return applier.accept(new ReplicaFeedMessage.ReplicaEntries(FeedFixtures.CORE, 1, 0, List.of(entry), 100));
        }

        ULID mint() {
            return ids.next().stamp().unwrap();
        }
    }

    private static ReplicaSnapshot imageOf(KVStore<StructuredKey, Object> store) {
        return store.captureReplicaSnapshot(key -> key.equals(new Key(FILTERED))).unwrap();
    }

    private ReplicaEntry lastEntry() {
        return core.replicaRing().entries().getLast();
    }

    private ULID lastStamp() {
        return lastEntry().stamp().unwrap();
    }

    @Test
    void entry_putsTheNextIdAboveItsStamp() {
        var worker = new Worker();
        worker.install(imageOf(core));
        FeedFixtures.commit(core, 2, FeedFixtures.put("b", "2"));

        assertThat(worker.receive(lastEntry())).isEqualTo(ReplicaApplier.Step.APPLIED);

        assertThat(worker.mint()).isGreaterThan(lastStamp());
    }

    /// A handler that answers a value with a write must not mint below the value's stamp.
    @Test
    void entry_raisesTheFloorBeforeItsHandlersRun() {
        var worker = new Worker();
        var minted = new ArrayList<ULID>();
        worker.install(imageOf(core));
        worker.router.addRoute(ValuePut.class, (Consumer<ValuePut<?, ?>>) _ -> minted.add(worker.mint()));
        FeedFixtures.commit(core, 2, FeedFixtures.put("b", "2"));

        worker.receive(lastEntry());

        assertThat(minted).hasSize(1).allSatisfy(id -> assertThat(id).isGreaterThan(lastStamp()));
    }

    /// The whole path: capture, chunk, assembly, install.
    @Test
    void snapshotOverTheFeed_putsTheNextIdAboveItsHighestStamp() {
        var net = new ClientFixtures.Net(1);
        FeedFixtures.commit(net.core(0).store, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(net.core(0).store, 1, FeedFixtures.put("a", "1"));
        var newest = net.core(0).store.replicaRing().entries().getLast().stamp().unwrap();

        for (var i = 0; i < 5; i++) {
            net.step();
        }

        assertThat(net.installs.get()).isEqualTo(1);
        assertThat(net.clientIds.next().stamp().unwrap()).isGreaterThan(newest);
    }

    @Test
    void snapshot_raisesTheFloorBeforeItsHandlersRun() {
        var worker = new Worker();
        var minted = new ArrayList<ULID>();
        worker.router.addRoute(ValuePut.class, (Consumer<ValuePut<?, ?>>) _ -> minted.add(worker.mint()));

        worker.install(imageOf(core));

        assertThat(minted).isNotEmpty().allSatisfy(id -> assertThat(id).isGreaterThan(lastStamp()));
    }

    @Test
    void snapshot_whoseHighestStampIsOnAFilteredKey_putsTheNextIdAboveIt() {
        FeedFixtures.commit(core, 2, FeedFixtures.put(FILTERED, "x"));
        var worker = new Worker();

        worker.install(imageOf(core));

        assertThat(worker.store.get(new Key(FILTERED)).isEmpty()).isTrue();
        assertThat(worker.mint()).isGreaterThan(lastStamp());
    }

    /// The governor's store holds neither the key nor its stamp: only what it received can tell its members.
    @Test
    void snapshotServedByAWorker_carriesTheHighestStampItsOwnSnapshotBrought() {
        FeedFixtures.commit(core, 2, FeedFixtures.put(FILTERED, "x"));
        var governor = new Worker();
        var member = new Worker();
        governor.install(imageOf(core));

        member.install(imageOf(governor.store));

        assertThat(member.mint()).isGreaterThan(lastStamp());
    }

    @Test
    void snapshotServedByAWorker_carriesTheStampOfAnEntryItReceived() {
        var governor = new Worker();
        var member = new Worker();
        governor.install(imageOf(core));
        FeedFixtures.commit(core, 2, FeedFixtures.put("b", "2"));
        governor.receive(lastEntry());

        member.install(imageOf(governor.store));

        assertThat(member.mint()).isGreaterThan(lastStamp());
    }

    /// A core that was itself restored applied none of the writes its content came from: their stamps came with the image.
    @Test
    void snapshotServedByARestoredCore_carriesTheHighestStampOfItsImage() {
        var restored = ClientFixtures.store();
        restored.restoreCommittedSnapshot(core.makeSnapshot().unwrap(), 2).unwrap();
        var worker = new Worker();

        worker.install(imageOf(restored));

        assertThat(worker.mint()).isGreaterThan(lastStamp());
    }

    /// The newest write of the image removed its key: the stamp stands on the marker, not on a value.
    @Test
    void snapshotServedByARestoredCore_carriesTheStampOfARemoval() {
        FeedFixtures.commit(core, 2, ClientFixtures.remove("a"));
        var restored = ClientFixtures.store();
        restored.restoreCommittedSnapshot(core.makeSnapshot().unwrap(), 3).unwrap();
        var worker = new Worker();

        worker.install(imageOf(restored));

        assertThat(worker.mint()).isGreaterThan(lastStamp());
    }
}
