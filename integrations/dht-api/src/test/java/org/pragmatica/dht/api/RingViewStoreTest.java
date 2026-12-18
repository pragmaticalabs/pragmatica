// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingViewError.NonQuorumGlobalView;
import org.pragmatica.dht.api.RingViewError.StaleView;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.api.CommunityId.communityId;
import static org.pragmatica.dht.api.RingId.Community.community;
import static org.pragmatica.dht.api.RingId.Global.global;
import static org.pragmatica.dht.api.RingView.ringView;
import static org.pragmatica.dht.api.RingViewStore.ringViewStore;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// D-I9 (DHT spec, as amended by A-DHT-1 Q2): a ring's view is accepted strictly in increasing
/// `(authInc, ringEpoch, gcEpoch)` order, and a GLOBAL view needs `2 * cf > rf`. The enforcer is
/// [RingViewStore#applyView]; every refusal here would otherwise corrupt placement silently.
class RingViewStoreTest {
    private static final RingId GLOBAL = global();
    private static final RingId COMMUNITY = community(communityId("community-1"));

    private static final Set<NodeId> NODES = Set.of(NodeId.randomNodeId(), NodeId.randomNodeId(), NodeId.randomNodeId());

    @Nested
    class GlobalQuorum {
        @Test
        void applyView_refuses_globalViewWithHalfQuorum() {
            assertRefused(ringViewStore().applyView(view(GLOBAL, 1, 1, 0, 2, 1)), NonQuorumGlobalView.class);
        }

        @Test
        void applyView_refuses_globalViewWithMinorityQuorum() {
            assertRefused(ringViewStore().applyView(view(GLOBAL, 1, 1, 0, 3, 1)), NonQuorumGlobalView.class);
        }

        @Test
        void applyView_accepts_globalViewWithMajorityQuorum() {
            assertAccepted(ringViewStore(), view(GLOBAL, 1, 1, 0, 3, 2));
        }

        /// Q-7: a transitional view is checked by the same rule, `rf = max(3, 5)` and `cf = W_t`.
        @Test
        void applyView_accepts_transitionalGlobalViewWithMajorityQuorum() {
            assertAccepted(ringViewStore(), view(GLOBAL, 1, 1, 0, 5, 3));
        }

        /// The refused view leaves the current one in place.
        @Test
        void applyView_keepsCurrent_whenGlobalViewRefused() {
            var store = ringViewStore();
            var current = view(GLOBAL, 1, 1, 0, 3, 2);

            assertAccepted(store, current);
            assertRefused(store.applyView(view(GLOBAL, 1, 2, 0, 3, 1)), NonQuorumGlobalView.class);
            assertThat(store.current(GLOBAL)).isEqualTo(some(current));
        }

        /// The quorum rule is GLOBAL-only.
        @Test
        void applyView_accepts_communityViewWithHalfQuorum() {
            assertAccepted(ringViewStore(), view(COMMUNITY, 1, 1, 0, 2, 1));
        }
    }

    @Nested
    class Order {
        @Test
        void applyView_refuses_sameVersionAndSweep() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 1, 3, 1, 3, 2));
            assertRefused(store.applyView(view(GLOBAL, 1, 3, 1, 3, 2)), StaleView.class);
        }

        @Test
        void applyView_refuses_lowerRingEpoch() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 1, 3, 0, 3, 2));
            assertRefused(store.applyView(view(GLOBAL, 1, 2, 0, 3, 2)), StaleView.class);
            assertRefused(store.applyView(view(GLOBAL, 1, 2, 9, 3, 2)), StaleView.class);
        }

        /// A-DHT-1 Q2: a sweep start republishes the same ring version at a higher `gcEpoch`.
        @Test
        void applyView_accepts_sameVersionAtHigherSweep() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 1, 3, 1, 3, 2));
            assertAccepted(store, view(GLOBAL, 1, 3, 2, 3, 2));
        }

        @Test
        void applyView_refuses_sameVersionAtLowerSweep() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 1, 3, 2, 3, 2));
            assertRefused(store.applyView(view(GLOBAL, 1, 3, 1, 3, 2)), StaleView.class);
        }

        @Test
        void applyView_accepts_higherAuthIncOverHigherEpochs() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 1, 5, 3, 3, 2));
            assertAccepted(store, view(GLOBAL, 2, 1, 0, 3, 2));
        }

        @Test
        void applyView_refuses_lowerAuthIncWithHigherEpochs() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 2, 1, 0, 3, 2));
            assertRefused(store.applyView(view(GLOBAL, 1, 5, 3, 3, 2)), StaleView.class);
        }

        @Test
        void applyView_ordersCommunityRingByTheSameRule() {
            var store = ringViewStore();

            assertAccepted(store, view(COMMUNITY, 1, 3, 1, 2, 1));
            assertRefused(store.applyView(view(COMMUNITY, 1, 3, 1, 2, 1)), StaleView.class);
            assertRefused(store.applyView(view(COMMUNITY, 1, 2, 5, 2, 1)), StaleView.class);
            assertAccepted(store, view(COMMUNITY, 1, 3, 2, 2, 1));
            assertAccepted(store, view(COMMUNITY, 2, 1, 0, 2, 1));
        }

        @Test
        void applyView_ordersEachRingOnItsOwn() {
            var store = ringViewStore();

            assertAccepted(store, view(GLOBAL, 5, 5, 5, 3, 2));
            assertAccepted(store, view(COMMUNITY, 1, 1, 0, 2, 1));
            assertAccepted(store, view(GLOBAL, 5, 6, 0, 3, 2));
        }
    }

    @Nested
    class Concurrency {
        private static final int APPLIERS = 16;

        /// Every applier reads the same current view before any of them writes, so a read-then-write
        /// store accepts all of them; only one compare-and-set per ring can win.
        @Test
        void applyView_acceptsExactlyOne_whenAppliersRaceOnTheNextView() {
            var views = new ReadBarrierMap(APPLIERS);

            views.put(GLOBAL, view(GLOBAL, 1, 1, 0, 3, 2));
            var accepted = race(ringViewStore(views), view(GLOBAL, 1, 2, 0, 3, 2));

            assertThat(accepted).isEqualTo(1);
            assertThat(views.get(GLOBAL)).isEqualTo(view(GLOBAL, 1, 2, 0, 3, 2));
        }

        @Test
        void applyView_acceptsExactlyOne_whenAppliersRaceOnTheFirstView() {
            var views = new ReadBarrierMap(APPLIERS);
            var accepted = race(ringViewStore(views), view(GLOBAL, 1, 1, 0, 3, 2));

            assertThat(accepted).isEqualTo(1);
        }

        /// The first read of the ring finds it empty, and a rival installs a higher view before the first claim is made:
        /// the claim must not overwrite the rival, so the offered view is refused as stale and the rival stays current.
        /// Deterministic, unlike the race above, which only exposes an overwriting claim when the appliers overlap.
        @Test
        void applyView_refusesAndKeepsRival_whenRivalInstallsBeforeTheFirstClaim() {
            var rival = view(GLOBAL, 1, 2, 0, 3, 2);
            var views = new RivalAfterFirstReadMap(rival);
            var store = ringViewStore(views);

            assertRefused(store.applyView(view(GLOBAL, 1, 1, 0, 3, 2)), StaleView.class);
            assertThat(store.current(GLOBAL)).isEqualTo(some(rival));
        }

        @Test
        void applyView_neverRefusesAcrossRings_whenRingsApplyConcurrently() {
            var store = ringViewStore();
            var rings = IntStream.range(0, APPLIERS)
                                 .mapToObj(index -> (RingId) community(communityId("community-" + index)))
                                 .toList();
            var appliers = rings.stream()
                                .<Supplier<Result<RingView>>> map(ring -> () -> store.applyView(view(ring, 1, 1, 0, 2, 1)))
                                .toList();

            assertThat(acceptedCount(appliers)).isEqualTo(APPLIERS);
            assertThat(rings).allMatch(ring -> store.current(ring)
                                                    .isPresent());
        }

        private int race(RingViewStore store, RingView next) {
            return acceptedCount(IntStream.range(0, APPLIERS)
                                          .<Supplier<Result<RingView>>> mapToObj(_ -> () -> store.applyView(next))
                                          .toList());
        }

        private int acceptedCount(List<Supplier<Result<RingView>>> appliers) {
            var outcomes = Promise.allOf(appliers.stream().map(Promise::promise).toList()).await().unwrap();

            return (int) outcomes.stream()
                                 .filter(Result::isSuccess)
                                 .count();
        }
    }

    /// Holds every reader of the map until `parties` reads have happened, then lets all reads through. The wait is bounded
    /// only so that a store which stops reading cannot hang the suite; the race it sets up does not depend on the bound.
    private static final class ReadBarrierMap extends ConcurrentHashMap<RingId, RingView> {
        private static final long READ_WAIT_SECONDS = 30;

        private final transient CountDownLatch reads;

        ReadBarrierMap(int parties) {
            reads = new CountDownLatch(parties);
        }

        @Override
        public RingView get(Object key) {
            reads.countDown();
            awaitAllReads();

            return super.get(key);
        }

        private void awaitAllReads() {
            try {
                reads.await(READ_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting for the other appliers to read");
            }
        }
    }

    /// Answers the first read of its ring as empty and installs `rival` right after, so a claim made on that read has lost
    /// to the rival before it is made.
    private static final class RivalAfterFirstReadMap extends ConcurrentHashMap<RingId, RingView> {
        private final transient RingView rival;
        private final transient AtomicBoolean firstRead = new AtomicBoolean(true);

        RivalAfterFirstReadMap(RingView rival) {
            this.rival = rival;
        }

        @Override
        public RingView get(Object key) {
            return firstRead.compareAndSet(true, false)
                   ? installRival()
                   : super.get(key);
        }

        /// `Map#get` answers an absent key with null; this read must look absent.
        @NullReturn
        private RingView installRival() {
            super.put(rival.ringId(), rival);
            return null;
        }
    }

    private static RingView view(RingId ring, long authInc, long ringEpoch, long gcEpoch, int rf, int cf) {
        return ringView(ring, authInc, ringEpoch, gcEpoch, rf, cf, NODES, NODES);
    }

    private static void assertAccepted(RingViewStore store, RingView view) {
        store.applyView(view)
             .onFailure(cause -> fail("Expected %s to be accepted, refused: %s".formatted(view,
                                                                                          cause.message())))
             .onSuccess(applied -> assertThat(applied).isEqualTo(view));
        assertThat(store.current(view.ringId())).isEqualTo(some(view));
    }

    private static void assertRefused(Result<RingView> outcome, Class<? extends RingViewError> refusal) {
        outcome.onSuccess(view -> fail("Expected a %s refusal, accepted: %s".formatted(refusal.getSimpleName(),
                                                                                       view)))
               .onFailure(cause -> assertThat(cause).isInstanceOf(refusal));
    }
}
