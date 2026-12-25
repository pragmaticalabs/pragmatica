// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.replica;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.cluster.replica.ReplicaApplier.Step;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaEntries;
import org.pragmatica.cluster.state.kvstore.CommitRing;
import org.pragmatica.cluster.state.kvstore.DispatcherFailureSink;
import org.pragmatica.cluster.state.kvstore.HeldDelivery;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.state.kvstore.NotificationDelivery;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.cluster.state.kvstore.ReplicaKeyFilter;
import org.pragmatica.cluster.state.kvstore.ReplicaSnapshot;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.consensus.rabia.SubmissionIds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.cluster.replica.ClientFixtures.CLIENT;
import static org.pragmatica.cluster.replica.ClientFixtures.incarnation;
import static org.pragmatica.cluster.replica.FeedFixtures.CORE;
import static org.pragmatica.cluster.replica.FeedFixtures.Key;
import static org.pragmatica.cluster.replica.FeedFixtures.LINEAGE;
import static org.pragmatica.cluster.replica.FeedFixtures.TAG;

/// I-W4 at the replica: tag, `from` chain, `subSeq`, the skip, the buffer and the install. Each test names the mutation of `ReplicaApplier` that
/// turns it red.
class ReplicaApplierTest {
    private KVStore<StructuredKey, Object> store;
    private ReplicaApplier<StructuredKey, Object> applier;

    @BeforeEach
    void installedAtSlot2() {
        var source = ClientFixtures.store();

        FeedFixtures.commit(source, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(source, 1, FeedFixtures.put("a", "1"));
        store = ClientFixtures.store();
        applier = ReplicaApplier.replicaApplier(store, 1 << 20, SubmissionIds.submissionIds());

        var snapshot = source.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();

        applier.beginBuffering();
        applier.install(snapshot.bytes(), snapshot.tag(), snapshot.revision(), snapshot.anchor(), snapshot.highestStamp()).unwrap();
        applier.beginLive();
    }

    private static ReplicaEntry entry(IncarnationTag tag, long from, long slot, String key, String value) {
        return new ReplicaEntry(tag, from, slot, "b" + slot, List.of(new KVCommand.Put<>(new Key(key), value)));
    }

    private static ReplicaEntries live(long subSeq, ReplicaEntry... entries) {
        return new ReplicaEntries(CORE, 1, subSeq, List.of(entries), 100);
    }

    private String valueOf(String key) {
        return store.get(new Key(key)).map(String::valueOf).or("<absent>");
    }

    @Test
    void accept_appliesInOrder_andMovesAppliedAndTheAnchor() {
        assertThat(applier.accept(live(1, entry(TAG, 2, 2, "b", "2"), entry(TAG, 3, 3, "c", "3")))).isEqualTo(Step.APPLIED);

        assertThat(valueOf("c")).isEqualTo("3");
        assertThat(applier.position().applied()).isEqualTo(4);
        assertThat(applier.position().anchor()).extracting("slot").containsExactly(1L, 2L, 3L);
    }

    /// Mutation: compare the tag by incarnation number only (`entry.tag().incarnation() == held.tag().incarnation()`).
    @Test
    void accept_anotherIncarnationId_discardsThePosition_andWritesNothing() {
        var other = IncarnationTag.incarnationTag(1, "B", LINEAGE);

        assertThat(applier.accept(live(1, entry(other, 2, 2, "b", "2")))).isEqualTo(Step.DISCARD_POSITION);

        assertThat(valueOf("b")).isEqualTo("<absent>");
    }

    /// Mutation: drop the `from > committedRevision` check.
    @Test
    void accept_aChainThatSkipsASlot_isAGap() {
        assertThat(applier.accept(live(1, entry(TAG, 5, 5, "e", "5")))).isEqualTo(Step.GAP);

        assertThat(valueOf("e")).isEqualTo("<absent>");
    }

    /// Mutation: drop the `subSeq` contiguity check in `sequence`.
    @Test
    void accept_aLiveSequenceThatSkips_isAGap() {
        assertThat(applier.accept(live(2, entry(TAG, 2, 2, "b", "2")))).isEqualTo(Step.GAP);
    }

    /// Mutation: let `sequence` move `applied` (a heartbeat advances the position).
    @Test
    void sequence_aHeartbeat_consumesTheSequence_butNeverMovesApplied() {
        var before = applier.position();

        assertThat(applier.sequence(1)).isEqualTo(Step.APPLIED);
        assertThat(applier.sequence(1)).as("the same number twice").isEqualTo(Step.GAP);

        assertThat(applier.position()).isEqualTo(before);
    }

    /// Mutation: record an anchor pair for a skipped (already applied) entry; or drop the skip in `KVStore.applyEffects`.
    @Test
    void accept_anAlreadyAppliedEntry_isSkipped_revisionAndAnchorStay() {
        applier.accept(live(1, entry(TAG, 2, 2, "b", "2"), entry(TAG, 3, 3, "c", "3")));

        var before = applier.position();

        assertThat(applier.accept(live(2, entry(TAG, 2, 2, "b", "OLD")))).isEqualTo(Step.APPLIED);

        assertThat(valueOf("b")).isEqualTo("2");
        assertThat(applier.position()).isEqualTo(before);
    }

    /// Mutation: a marker records an anchor pair (`entry.isMarker()` ignored in `record`).
    @Test
    void accept_aRangeMarker_movesApplied_andLeavesTheAnchor() {
        var anchor = applier.position().anchor();
        var marker = new ReplicaEntry(TAG, 2, 6, ReplicaEntry.NONE, List.of());

        assertThat(applier.accept(live(1, marker))).isEqualTo(Step.APPLIED);

        assertThat(applier.position().applied()).isEqualTo(7);
        assertThat(applier.position().anchor()).isEqualTo(anchor);
    }

    /// Mutation: skip the plain-effect check in `KVStore.applyEffects` (a network-decoded `Get` would be applied).
    @Test
    void accept_anEntryHoldingANonPlainCommand_isRejected() {
        var bad = new ReplicaEntry(TAG, 2, 2, "b2", List.of(new KVCommand.Get<>(new Key("a"))));

        assertThat(applier.accept(live(1, bad))).isEqualTo(Step.REJECTED);
    }

    /// Mutation: keep more than 8 pairs, or fewer (`ANCHOR_PAIRS`).
    @Test
    void accept_keepsTheLastEightAnchorPairs() {
        IntStream.range(2, 20).forEach(slot -> applier.accept(live(slot - 1, entry(TAG, slot, slot, "k" + slot, "v"))));

        assertThat(applier.position().anchor()).extracting("slot").containsExactly(12L, 13L, 14L, 15L, 16L, 17L, 18L, 19L);
    }

    /// Mutation: apply while buffering (`buffering` ignored in `accept`); or drop the drain in `install`.
    @Test
    void whileBuffering_liveEntriesWait_andDrainAfterTheInstall() {
        var fresh = ClientFixtures.store();
        var buffered = ReplicaApplier.replicaApplier(fresh, 1 << 20, SubmissionIds.submissionIds());
        var source = ClientFixtures.store();

        FeedFixtures.commit(source, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(source, 1, FeedFixtures.put("a", "1"));

        var snapshot = source.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();

        buffered.beginBuffering();

        assertThat(buffered.accept(live(1, entry(TAG, 2, 2, "b", "2")))).isEqualTo(Step.BUFFERED);
        assertThat(fresh.get(new Key("b")).isPresent()).isFalse();

        var drained = buffered.install(snapshot.bytes(), snapshot.tag(), snapshot.revision(), snapshot.anchor(), snapshot.highestStamp()).unwrap();

        assertThat(drained).isEqualTo(Step.APPLIED);
        assertThat(fresh.get(new Key("b")).map(String::valueOf).or("<absent>")).isEqualTo("2");
        assertThat(buffered.position().applied()).isEqualTo(3);
    }

    /// Mutation: drop the byte bound in `hold`.
    @Test
    void whileBuffering_pastTheByteBound_isAnOverflow() {
        var small = ReplicaApplier.replicaApplier(ClientFixtures.store(), 100, SubmissionIds.submissionIds());

        small.beginBuffering();

        assertThat(small.accept(live(1, entry(TAG, 2, 2, "b", "2")))).isEqualTo(Step.OVERFLOW);
        assertThat(small.bufferedBytes()).isZero();
    }

    /// TW-O16 / NT-O41, the real ring feeding the real applier: a heartbeat enqueued after a batch follows that batch's entry (the offer is inside
    /// the append), and a heartbeat never moves `applied`, so no entry is skipped. Mutation: let `sequence` move `applied` to a heartbeat's
    /// `nextSlot` (the withdrawn draft-2 rule), or offer after the store monitor is released (`CommitRing.append`).
    @Test
    void realRingAndApplier_aHeartbeatBetweenEntries_neverSkipsAnEntry() {
        var source = ClientFixtures.store();

        FeedFixtures.commit(source, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(source, 1, FeedFixtures.put("a", "1"));

        var snapshot = source.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();
        var replicaStore = ClientFixtures.store();
        var replica = ReplicaApplier.replicaApplier(replicaStore, 1 << 20, SubmissionIds.submissionIds());
        var subscription = CommitRing.subscription(1 << 20, _ -> {});

        replica.beginBuffering();
        replica.install(snapshot.bytes(), snapshot.tag(), snapshot.revision(), snapshot.anchor(), snapshot.highestStamp()).unwrap();
        replica.beginLive();
        source.replicaRing().subscribeLive(snapshot.tag(), subscription);
        FeedFixtures.commit(source, 2, FeedFixtures.put("b", "2"));
        source.replicaRing().flush();
        FeedFixtures.commit(source, 3, FeedFixtures.put("c", "3"));
        source.replicaRing().flush();

        var delivered = new java.util.ArrayList<String>();

        while (subscription.poll().fold(() -> false, message -> deliver(replica, message, delivered))) {
            // drain
        }

        assertThat(delivered).as("entry, heartbeat, entry, heartbeat: the heartbeat of a batch follows its entry").containsExactly("entry", "beat", "entry", "beat");
        assertThat(replicaStore.get(new Key("b")).map(String::valueOf).or("<absent>")).isEqualTo("2");
        assertThat(replicaStore.get(new Key("c")).map(String::valueOf).or("<absent>")).isEqualTo("3");
        assertThat(replica.position().applied()).isEqualTo(4);
    }

    private static boolean deliver(ReplicaApplier<StructuredKey, Object> replica, CommitRing.Message message, List<String> delivered) {
        switch (message) {
            case CommitRing.QueuedEntry queued -> {
                delivered.add("entry");
                assertThat(replica.accept(live(queued.subSeq(), queued.entry()))).isEqualTo(Step.APPLIED);
            }
            case CommitRing.QueuedHeartbeat beat -> {
                delivered.add("beat");
                assertThat(replica.sequence(beat.subSeq())).isEqualTo(Step.APPLIED);
            }
        }

        return true;
    }

    /// Spec 3.2 step 2: the installed state is replayed to the store's listeners as synthetic puts. Mutation: drop `store.replayNotifications()` in
    /// `ReplicaApplier.adopt`.
    @Test
    void install_replaysTheInstalledStateToTheListeners() {
        var router = org.pragmatica.messaging.MessageRouter.mutable();
        var seen = new java.util.ArrayList<Object>();
        var source = ClientFixtures.store();

        FeedFixtures.commit(source, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(source, 1, FeedFixtures.put("a", "1"));
        router.addRoute(org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut.class,
                        (java.util.function.Consumer<org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut<?, ?>>) put -> seen.add(put.cause().key()));

        var listened = ReplicaApplier.replicaApplier(ClientFixtures.store(router), 1 << 20, SubmissionIds.submissionIds());
        var snapshot = source.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();

        listened.beginBuffering();
        listened.install(snapshot.bytes(), snapshot.tag(), snapshot.revision(), snapshot.anchor(), snapshot.highestStamp()).unwrap();

        assertThat(seen).contains(new Key("a"));
    }

    /// KVStore dispatcher design §3.3: over a dispatched store, `install` returns only once every notification it enqueued is delivered, the
    /// drained buffer's included. The replay burst's handler arms the hold just past the replay item, so the dispatcher stops before the first
    /// drained batch (the replay itself is not held: its own wait is `replayNotifications`'). The install runs on its own thread and must not
    /// have returned while the hold stands. Mutation: complete at apply (skip the wait in `ReplicaApplier.afterDelivery`).
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void replicaInstall_completesOnlyAfterItsBurstIsDelivered() throws InterruptedException {
        var router = MessageRouter.mutable();
        var hold = HeldDelivery.heldDelivery();
        var dispatched = new KVStore<StructuredKey, Object>(router,
                                                            ClientFixtures.CODEC,
                                                            ClientFixtures.DECODE,
                                                            ReplicaKeyFilter.includeAll(),
                                                            FeedFixtures.SOURCE,
                                                            CommitRing.DEFAULT_BUDGET_BYTES,
                                                            NotificationDelivery.dispatched("replica-install",
                                                                                            DispatcherFailureSink.loggingOnly(),
                                                                                            hold));
        var delivered = new CopyOnWriteArrayList<Object>();
        var source = ClientFixtures.store();

        router.addRoute(KVStoreNotification.ValuePut.class,
                        (KVStoreNotification.ValuePut<StructuredKey, Object> put) -> recordAndArm(dispatched, hold, delivered, put));
        FeedFixtures.commit(source, 0, ClientFixtures.incarnation(1, "A"));
        FeedFixtures.commit(source, 1, FeedFixtures.put("a", "1"));

        var snapshot = source.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();
        var replica = ReplicaApplier.replicaApplier(dispatched, 1 << 20, SubmissionIds.submissionIds());

        replica.beginBuffering();
        assertThat(replica.accept(live(1, entry(TAG, 2, 2, "b", "2")))).isEqualTo(Step.BUFFERED);

        var outcome = new AtomicReference<Result<Step>>();
        var deliveredAtReturn = new AtomicReference<List<Object>>();
        var returned = new CountDownLatch(1);

        Thread.ofVirtual().start(() -> installAndRecord(replica, snapshot, delivered, outcome, deliveredAtReturn, returned));

        try {
            assertThat(hold.awaitHeld(10)).as("the first drained batch reached the hold").isTrue();
            assertThat(returned.await(300, TimeUnit.MILLISECONDS)).as("not returned while the drained batch is held").isFalse();
            hold.release();
            assertThat(returned.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(outcome.get().unwrap()).isEqualTo(Step.APPLIED);
            assertThat(deliveredAtReturn.get()).as("the drained entry was delivered at return").contains(new Key("b"));
        } finally {
            hold.release();
            dispatched.close();
        }
    }

    /// Records the key; during the replay burst, arms the hold just past the replay item, i.e. before the first drained batch.
    private static void recordAndArm(KVStore<StructuredKey, Object> store,
                                     HeldDelivery hold,
                                     List<Object> delivered,
                                     KVStoreNotification.ValuePut<StructuredKey, Object> put) {
        delivered.add(put.cause().key());
        if (store.isReplaying()) {
            hold.holdFrom(store.enqueuedSeq() + 1);
        }
    }

    private static void installAndRecord(ReplicaApplier<StructuredKey, Object> replica,
                                         ReplicaSnapshot snapshot,
                                         List<Object> delivered,
                                         AtomicReference<Result<Step>> outcome,
                                         AtomicReference<List<Object>> deliveredAtReturn,
                                         CountDownLatch returned) {
        outcome.set(replica.install(snapshot.bytes(), snapshot.tag(), snapshot.revision(), snapshot.anchor(), snapshot.highestStamp()));
        deliveredAtReturn.set(List.copyOf(delivered));
        returned.countDown();
    }

    @Test
    void discardPosition_forgetsTheHistory_butNotTheStore() {
        applier.discardPosition();

        assertThat(applier.position().isHeld()).isFalse();
        assertThat(valueOf("a")).isEqualTo("1");
        assertThat(applier.accept(live(1, entry(TAG, 2, 2, "b", "2")))).as("without a position nothing applies").isEqualTo(Step.DISCARD_POSITION);
    }

    /// #3359 (twin #2776), the order rule: within one lineage the content never moves down in `(incarnation, revision)`. The same incarnation
    /// below the applied revision is refused, also after the position was discarded (the `AHEAD` path), and the cause names both tags and what
    /// clears it; the applied revision itself is not below. Mutations: drop the revision check; forget the followed tag in `discardPosition`.
    @Test
    void admits_theSameIncarnationBelowTheApplied_isRefused_alsoAfterTheDiscard_andTheAppliedRevisionIsAdmitted() {
        var current = laggingSource(4).captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();
        var replica = following(current);

        replica.discardPosition();

        assertThat(verdict(replica.admits(TAG, current.revision() - 2)))
                .isEqualTo("snapshot of " + TAG + " at revision " + (current.revision() - 2) + " is below the held " + TAG + " at applied revision "
                           + current.revision() + " in the same lineage; refused until a source serves at or above it (the lagging core catches up)"
                           + " or the worker restarts");
        assertThat(verdict(replica.admits(TAG, current.revision()))).as("the applied revision is not below it").isEqualTo(ADMITTED);
    }

    /// An older incarnation of the same lineage is refused at ANY revision (the incarnation orders first); a newer one is admitted below the applied
    /// revision. Mutations: order by revision alone; invert the incarnation comparison.
    @Test
    void admits_anOlderIncarnationOfTheSameLineage_isRefused_atAnyRevision_andANewerOneIsAdmitted() {
        var replica = following(image(incarnation(1, "A"), incarnation(2, "B")));

        assertThat(verdict(replica.admits(tag(1, "A", LINEAGE), 100))).startsWith("snapshot of " + tag(1, "A", LINEAGE) + " at revision 100");
        assertThat(verdict(replica.admits(tag(3, "C", LINEAGE), 1))).isEqualTo(ADMITTED);
    }

    /// Between lineages there is no order: a fresh re-genesis counts from 1 again, so a LOWER number of another lineage is admitted, also below the
    /// applied revision. Mutations: order by number alone; ignore the lineage.
    @Test
    void admits_aLowerIncarnationOfAnotherLineage() {
        var replica = following(image(incarnation(1, "A"), incarnation(2, "B")));

        assertThat(verdict(replica.admits(tag(1, "X", "M"), 1))).isEqualTo(ADMITTED);
    }

    /// One number with two ids is unordered: admitted, also below the applied revision. Mutation: compare the number instead of the whole tag before
    /// comparing revisions.
    @Test
    void admits_theSameNumberWithAnotherId() {
        var replica = following(image(incarnation(1, "A"), incarnation(2, "B"), FeedFixtures.put("k", "v")));

        assertThat(verdict(replica.admits(tag(2, "C", LINEAGE), 1))).isEqualTo(ADMITTED);
    }

    /// Nothing followed yet ([IncarnationTag#NONE]): nothing to order against, so any snapshot is admitted. Dropping the `isNone` guard is an
    /// equivalent mutant while NONE's lineage is empty (no lineage of a real tag equals it); the guard states the rule, this test pins it.
    @Test
    void admits_anySnapshot_whileNothingIsFollowed() {
        var replica = ReplicaApplier.replicaApplier(laggingSource(4), 1 << 20, SubmissionIds.submissionIds());

        assertThat(verdict(replica.admits(TAG, 1))).isEqualTo(ADMITTED);
        assertThat(verdict(replica.admits(tag(0, "", ""), 0))).isEqualTo(ADMITTED);
    }

    private static final String ADMITTED = "admitted";

    private static String verdict(Result<Unit> admitted) {
        return admitted.fold(Cause::message, _ -> ADMITTED);
    }

    private static IncarnationTag tag(long incarnation, String id, String lineage) {
        return IncarnationTag.incarnationTag(incarnation, id, lineage);
    }

    private static ReplicaApplier<StructuredKey, Object> following(ReplicaSnapshot snapshot) {
        var replica = ReplicaApplier.replicaApplier(ClientFixtures.store(), 1 << 20, SubmissionIds.submissionIds());

        replica.beginBuffering();
        replica.install(snapshot.bytes(), snapshot.tag(), snapshot.revision(), snapshot.anchor(), snapshot.highestStamp()).unwrap();

        return replica;
    }

    @SafeVarargs
    private static ReplicaSnapshot image(KVCommand<StructuredKey>... commands) {
        var source = ClientFixtures.store();

        IntStream.range(0, commands.length).forEach(slot -> FeedFixtures.commit(source, slot, commands[slot]));

        return source.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap();
    }

    private static KVStore<StructuredKey, Object> laggingSource(int committedSlots) {
        var source = ClientFixtures.store();

        FeedFixtures.commit(source, 0, ClientFixtures.incarnation(1, "A"));
        IntStream.range(1, committedSlots).forEach(slot -> FeedFixtures.commit(source, slot, FeedFixtures.put("k" + slot, "v")));

        return source;
    }
}
