// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Seams;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.deployment.membership.fsm.WorkerLeaveDecision;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Option;
import org.pragmatica.hlc.HlcTimestamp;

import static org.assertj.core.api.Assertions.assertThat;

/// W-14 (`SeamPoller`) and W-23 (the membership attachment, core arms) of the phase-3 design 9.2; MT-13a. The sink is a recording double; the
/// production sink (`ClusterFsmInterpreter`) and its coalescing are pinned in `aether-deployment` (W-12, W-33).
class SeamPollerTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId PEER = NodeId.nodeId("core-2").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("core-3").unwrap();

    private final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private final List<Seams> refreshed = Collections.synchronizedList(new ArrayList<>());
    private final Map<NodeId, Long> tokens = new HashMap<>();
    private final AtomicReference<Set<NodeId>> counted = new AtomicReference<>(Set.of(SELF, PEER));
    private final AtomicReference<Option<Set<NodeId>>> coreView = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<Set<NodeId>>> localAlive = new AtomicReference<>(Option.none());
    private final AtomicReference<Map<NodeId, String>> memberSources = new AtomicReference<>(Map.of());
    private final AtomicLong activeIncarnation = new AtomicLong();
    private final AtomicReference<Set<NodeId>> awaited = new AtomicReference<>(Set.of());
    private final AtomicBoolean takesAnswers = new AtomicBoolean(true);
    private final List<Seams> answered = Collections.synchronizedList(new ArrayList<>());
    private final ManualClock clock = new ManualClock();
    private final SeamPoller.Sink sink = new SeamPoller.Sink() {
        @Override
        public boolean seamsRefreshed(Seams seams) {
            refreshed.add(seams);
            log.add("SeamsRefreshed");

            return true;
        }

        @Override
        public boolean processKnown(NodeId node, long token) {
            log.add("ProcessKnown:" + node.id() + ":" + token);

            return true;
        }

        @Override
        public boolean awaitsAnswer(NodeId node) {
            return awaited.get().contains(node);
        }

        @Override
        public boolean coreAnswered(NodeId node, long token, Seams seams) {
            log.add("CoreAnswered:" + node.id() + ":" + token);
            answered.add(seams);

            return takesAnswers.get();
        }

        @Override
        public long activeIncarnation() {
            return activeIncarnation.get();
        }
    };

    private SeamPoller poller() {
        return SeamPoller.seamPoller(new SeamPoller.Sources(counted::get,
                                                            () -> Option.some(counted.get()),
                                                            Set::of,
                                                            coreView::get,
                                                            localAlive::get,
                                                            Set::of,
                                                            memberSources::get,
                                                            Set::of,
                                                            counted::get,
                                                            node -> tokens.getOrDefault(node, 0L)),
                                     sink,
                                     clock);
    }

    // -- #3172 ------------------------------------------------------------------------------------------------------
    /// Red when: the per-node read returns another node's label (for example the first one in the map) instead of the label keyed by the node asked about.
    @Test
    void memberSource_readsTheLabelKeyedByTheNodeAskedAbout() {
        memberSources.set(Map.of(SELF, "us", PEER, "eu"));
        var poller = poller();

        assertThat(poller.memberSource(SELF)).isEqualTo(Option.some("us"));
        assertThat(poller.memberSource(PEER)).isEqualTo(Option.some("eu"));
    }

    /// Red when: a node with no label is given another node's label.
    @Test
    void memberSource_isAbsent_forANodeWithoutALabel() {
        memberSources.set(Map.of(SELF, "us"));

        assertThat(poller().memberSource(OTHER)).isEqualTo(Option.none());
    }

    // -- W-14, MT-13a ---------------------------------------------------------------------------------------------------
    @Test
    void poll_unchangedSample_enqueuesNothingMore() {
        var poller = poller();

        poller.poll();
        poller.poll();
        poller.poll();

        assertThat(refreshed).as("MT-13a: a sample without a diff is not delivered").hasSize(1);
    }

    @Test
    void poll_aChange_enqueuesExactlyOne() {
        var poller = poller();

        poller.poll();
        counted.set(Set.of(SELF, PEER, OTHER));
        poller.poll();
        poller.poll();

        assertThat(refreshed).hasSize(2);
        assertThat(refreshed.get(1).countedCores()).containsExactlyInAnyOrder(SELF, PEER, OTHER);
    }

    /// #4509. Red when: an unchanged view is not delivered to a new incarnation, first or later, or is delivered to the same one twice.
    @Test
    void poll_anUnchangedSample_isDeliveredOncePerActiveIncarnation() {
        var poller = poller();

        poller.poll();
        activeIncarnation.set(1L);
        poller.poll();
        poller.poll();
        assertThat(refreshed).as("dropped by the Dormant FSM, then delivered to incarnation 1").hasSize(2);

        activeIncarnation.set(2L);
        poller.poll();
        poller.poll();
        assertThat(refreshed).as("and to the incarnation that replaced it").hasSize(3);
    }

    /// #4509. Red when: the incarnation is read after the enqueue, so a sample an activation overtook counts as delivered to that activation.
    @Test
    void poll_aSampleOvertakenByAnActivation_isDeliveredAgain() {
        var poller = SeamPoller.seamPoller(new SeamPoller.Sources(() -> Set.of(SELF), Option::none, Set::of, coreView::get, localAlive::get, Set::of, Map::of, Set::of, Set::of, node -> 0L), activatingOnDelivery(), clock);

        poller.poll();
        poller.poll();
        poller.poll();

        assertThat(refreshed).hasSize(2);
    }

    /// The FSM becomes active while the sample is being enqueued.
    private SeamPoller.Sink activatingOnDelivery() {
        return new SeamPoller.Sink() {
            @Override
            public boolean seamsRefreshed(Seams seams) {
                activeIncarnation.set(1L);

                return sink.seamsRefreshed(seams);
            }

            @Override
            public boolean processKnown(NodeId node, long token) {
                return sink.processKnown(node, token);
            }

            @Override
            public boolean awaitsAnswer(NodeId node) {
                return sink.awaitsAnswer(node);
            }

            @Override
            public boolean coreAnswered(NodeId node, long token, Seams seams) {
                return sink.coreAnswered(node, token, seams);
            }

            @Override
            public long activeIncarnation() {
                return sink.activeIncarnation();
            }
        };
    }

    @Test
    void poll_anUnwiredCoreViewAndLocalAlive_stayNone_notEmptySets() {
        poller().poll();

        assertThat(refreshed.get(0).coreView()).as("an unwired coreView is none, not an empty set (L-18 fail-safe)").isEqualTo(Option.none());
        assertThat(refreshed.get(0).localAlive()).isEqualTo(Option.none());
    }

    @Test
    void poll_aWiredCoreView_reachesTheSeams() {
        coreView.set(Option.some(Set.of(SELF, PEER)));

        poller().poll();

        assertThat(refreshed.get(0).coreView()).isEqualTo(Option.some(Set.of(SELF, PEER)));
    }

    /// Every field of the sample comes from its OWN source (v-2204 V04): eight distinct suppliers, eight distinct values, each read back from its field.
    @Test
    void sample_readsEachFieldFromItsOwnSource() {
        var countedSet = Set.of(SELF);
        var readySet = Set.of(PEER);
        var drainingSet = Set.of(OTHER);
        var supersededSet = Set.of(SELF, OTHER);
        var sources = Map.of(PEER, "source-of-peer");
        var poller = SeamPoller.seamPoller(new SeamPoller.Sources(() -> countedSet,
                                                                  () -> Option.some(readySet),
                                                                  () -> drainingSet,
                                                                  () -> Option.some(Set.of(SELF, PEER)),
                                                                  () -> Option.some(Set.of(PEER, OTHER)),
                                                                  () -> supersededSet,
                                                                  () -> sources,
                                                                  () -> Set.of(PEER),
                                                                  () -> Set.of(SELF),
                                                                  node -> 0L),
                                           sink,
                                           clock);
        var seams = poller.sample();

        assertThat(seams.countedCores()).isEqualTo(countedSet);
        assertThat(seams.ready()).isEqualTo(Option.some(readySet));
        assertThat(seams.draining()).isEqualTo(drainingSet);
        assertThat(seams.coreView()).isEqualTo(Option.some(Set.of(SELF, PEER)));
        assertThat(seams.localAlive()).isEqualTo(Option.some(Set.of(PEER, OTHER)));
        assertThat(seams.superseded()).isEqualTo(supersededSet);
        assertThat(seams.memberSource()).isEqualTo(sources);
        assertThat(seams.coreRoleMembers()).isEqualTo(Set.of(PEER));
    }

    /// `MembershipInputs` delivers the input FIRST and samples behind it (review M1; v-2204 V06): a sample that already lacks a node must never be
    /// queued ahead of that node's removal.
    @Test
    void aMembershipInput_isDeliveredBeforeTheSampleBehindIt() {
        var order = Collections.synchronizedList(new ArrayList<String>());
        var poller = SeamPoller.seamPoller(new SeamPoller.Sources(() -> {
            order.add("sample");

            return Set.of(SELF);
        }, Option::none, Set::of, coreView::get, localAlive::get, Set::of, Map::of, Set::of, Set::of, node -> 0L), sink, clock);
        var inputs = MembershipInputs.membershipInputs(input -> order.add("deliver:" + input.getClass().getSimpleName()),
                                                       AdmissionSeam.admissionSeam(node -> 0L, node -> 0L),
                                                       poller);

        inputs.onNodeJoined(new MembershipDecision.NodeJoined(PEER, List.of(SELF, PEER), 1L, HlcTimestamp.ZERO));
        inputs.onNodeRemoved(new MembershipDecision.NodeRemoved(PEER, List.of(SELF), 2L, HlcTimestamp.ZERO));

        assertThat(order).containsExactly("deliver:NodeJoined", "sample", "deliver:NodeRemoved", "sample");
    }

    /// #4509. Red when: the answer of a core does not carry the sample taken for it, that sample is enqueued on its own, or it is not recorded as
    /// delivered: the next poll then repeats it, or keeps back a view that is what it was before the answer.
    @Test
    void aCoreAnswer_carriesTheSampleTakenForIt() {
        var poller = poller();

        poller.poll();
        awaited.set(Set.of(PEER));
        counted.set(Set.of(SELF, PEER, OTHER));
        poller.coreAnswered(PEER, 7L);

        assertThat(log).containsExactly("SeamsRefreshed", "CoreAnswered:core-2:7");
        assertThat(answered.getFirst().countedCores()).as("sampled at the answer").contains(OTHER);

        poller.poll();
        assertThat(refreshed).as("the FSM holds this view").hasSize(1);
        counted.set(Set.of(SELF, PEER));
        poller.poll();
        assertThat(refreshed).as("the view changed back").hasSize(2);
    }

    /// #4509. Red when: the sample of an answer the FSM did not take counts as delivered.
    @Test
    void theSampleOfAnAnswerThatIsNotTaken_isDeliveredByTheNextPoll() {
        var poller = poller();

        poller.poll();
        awaited.set(Set.of(PEER));
        takesAnswers.set(false);
        counted.set(Set.of(SELF, PEER, OTHER));
        poller.coreAnswered(PEER, 7L);
        poller.poll();

        assertThat(refreshed).hasSize(2);
        assertThat(refreshed.getLast().countedCores()).contains(OTHER);
    }

    /// #4509. Red when: every pong of a core that is already joined samples the views.
    @Test
    void aCoreAnswer_nobodyWaitsFor_samplesNothing() {
        var poller = poller();

        poller.poll();
        counted.set(Set.of(SELF, PEER, OTHER));
        poller.coreAnswered(PEER, 7L);

        assertThat(log).containsExactly("SeamsRefreshed");
    }

    /// A sample and its delivery are one step: a slow sample cannot be delivered behind the newer one taken while it was running.
    @Test
    void poll_isAtomic_aSlowSampleIsNotDeliveredBehindANewerOne() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        Supplier<Set<NodeId>> slowFirst = () -> sampleSlowFirst(calls, entered, release);
        var poller = SeamPoller.seamPoller(new SeamPoller.Sources(slowFirst, Option::none, Set::of, coreView::get, localAlive::get, Set::of, Map::of, Set::of, Set::of, node -> 0L), sink, clock);
        var older = Thread.ofPlatform().start(poller::poll);

        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var newer = Thread.ofPlatform().start(poller::poll);

        Thread.sleep(300);
        release.countDown();
        older.join(5_000);
        newer.join(5_000);

        assertThat(refreshed).hasSize(2);
        assertThat(refreshed.getLast().countedCores()).as("the newest sample is the last delivered").containsExactlyInAnyOrder(SELF, PEER);
    }

    private static Set<NodeId> sampleSlowFirst(AtomicInteger calls, CountDownLatch entered, CountDownLatch release) {
        if (calls.getAndIncrement() > 0) {
            return Set.of(SELF, PEER);
        }

        entered.countDown();
        awaitQuietly(release);

        return Set.of(SELF);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void sample_isAFreshReadEveryTime_forTheRebuildSnapshot() {
        var poller = poller();

        assertThat(poller.sample().countedCores()).containsExactlyInAnyOrder(SELF, PEER);
        counted.set(Set.of(SELF));
        assertThat(poller.sample().countedCores()).containsExactly(SELF);
        assertThat(refreshed).as("sample() delivers nothing").isEmpty();
    }

    @Test
    void afterMembershipInput_samplesBehindTheInput_notBefore() {
        var poller = poller();
        var inputs = MembershipInputs.membershipInputs(input -> log.add(input.getClass().getSimpleName()),
                                                       AdmissionSeam.admissionSeam(_ -> 7L, _ -> 1L),
                                                       poller);

        poller.poll();
        log.clear();
        counted.set(Set.of(SELF));
        inputs.onNodeRemoved(new MembershipDecision.NodeRemoved(PEER, List.of(SELF), 1L, HlcTimestamp.ZERO));

        assertThat(log).as("M1: the sample that lacks the removed node is appended behind NodeRemoved").containsExactly("NodeRemoved", "SeamsRefreshed");
    }

    // -- ProcessKnown (CI-15b) -------------------------------------------------------------------------------------------
    @Test
    void poll_aTokenGoingFromZeroToT_isReportedOnce() {
        var poller = poller();

        poller.poll();
        tokens.put(PEER, 42L);
        poller.poll();
        poller.poll();

        assertThat(log).filteredOn(line -> line.startsWith("ProcessKnown")).containsExactly("ProcessKnown:core-2:42");
    }

    @Test
    void poll_aTokenKnownAtTheFirstSample_isNotReported_andAChangeOfToken_isNotAZeroToT() {
        tokens.put(PEER, 42L);
        var poller = poller();

        poller.poll();
        tokens.put(PEER, 43L);
        poller.poll();

        assertThat(log).as("known at the first sample is not learned later; t to t' is not 0 to t").noneMatch(line -> line.startsWith("ProcessKnown"));
    }

    // -- the cadence ------------------------------------------------------------------------------------------------------
    @Test
    void start_samplesAtOnce_thenEveryInterval_untilStopped() {
        var poller = poller();

        poller.start();
        assertThat(refreshed).as("the first sample is immediate").hasSize(1);
        assertThat(clock.armedDelays()).containsExactly(SeamPoller.INTERVAL_MS);

        counted.set(Set.of(SELF));
        clock.fire();
        assertThat(refreshed).as("the tick sampled").hasSize(2);
        assertThat(clock.armedDelays()).as("and re-armed").containsExactly(SeamPoller.INTERVAL_MS);

        poller.stop();
        counted.set(Set.of(SELF, OTHER));
        clock.fire();
        assertThat(refreshed).as("a stopped poller samples no more").hasSize(2);
    }

    /// P1 (v-2643 finding 1): the node's stop reached `Fsm2System.stop()` before its start chain reached `armPeriodicTasks`; the late `start()`
    /// must not resurrect the cadence on a stopped node (zombie timer).
    @Test
    void seamPoller_stopThenStart_armsNoTimer() {
        var poller = poller();

        poller.stop();
        poller.start();

        assertThat(clock.armedDelays()).as("a poller stopped before it started arms nothing when start() arrives late").isEmpty();
        assertThat(refreshed).as("and samples nothing").isEmpty();
    }

    // -- W-23 (core arms) ---------------------------------------------------------------------------------------------------
    @Test
    void nodeJoined_carriesTheAdmission_withTheTokenTheRegistryHasNow() {
        tokens.put(PEER, 99L);
        var inputs = new ArrayList<ClusterInput>();
        var membership = MembershipInputs.membershipInputs(inputs::add, AdmissionSeam.admissionSeam(node -> tokens.getOrDefault(node, 0L), _ -> 5L), poller());

        membership.onNodeJoined(new MembershipDecision.NodeJoined(PEER, List.of(SELF, PEER), 1L, HlcTimestamp.ZERO));

        assertThat(inputs).hasSize(1);
        var joined = (ClusterInput.NodeJoined) inputs.get(0);

        assertThat(joined.node()).isEqualTo(PEER);
        assertThat(joined.admission().token()).as("W-23: admission(n) is attached").isEqualTo(99L);
        assertThat(joined.admission().process().bootIncarnation()).isEqualTo(5L);
    }

    @Test
    void nodeRemoved_isDelivered_andAnUnknownTokenIsAdmissionUnknownTokenZero() {
        var inputs = new ArrayList<ClusterInput>();
        var membership = MembershipInputs.membershipInputs(inputs::add, AdmissionSeam.admissionSeam(_ -> 0L, _ -> 0L), poller());

        membership.onNodeRemoved(new MembershipDecision.NodeRemoved(PEER, List.of(SELF), 2L, HlcTimestamp.ZERO));
        membership.onNodeJoined(new MembershipDecision.NodeJoined(OTHER, List.of(SELF, OTHER), 3L, HlcTimestamp.ZERO));

        assertThat(inputs.get(0)).isEqualTo(new ClusterInput.NodeRemoved(PEER));
        assertThat(((ClusterInput.NodeJoined) inputs.get(1)).admission().tokenKnown()).as("0 carries no process identity (C8)").isFalse();
    }

    // -- W-23 (worker arms, B9/B10, #2762) ------------------------------------------------------------------------------------
    @Test
    void workerJoin_carriesTheAdmission_withTheTokenTheRegistryHasNow() {
        tokens.put(PEER, 42L);
        var inputs = new ArrayList<ClusterInput>();
        var membership = MembershipInputs.membershipInputs(inputs::add, AdmissionSeam.admissionSeam(node -> tokens.getOrDefault(node, 0L), _ -> 6L), poller());

        membership.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(PEER, "worker", HlcTimestamp.ZERO));

        assertThat(inputs).hasSize(1);
        var joined = (ClusterInput.WorkerJoin) inputs.get(0);

        assertThat(joined.node()).isEqualTo(PEER);
        assertThat(joined.admission().token()).as("W-23: admission(n) is attached to a worker's join").isEqualTo(42L);
        assertThat(joined.admission().process().bootIncarnation()).isEqualTo(6L);
    }

    @Test
    void workerLeave_isDeliveredAsTheClusterFsmsWorkerLeave() {
        var inputs = new ArrayList<ClusterInput>();
        var membership = MembershipInputs.membershipInputs(inputs::add, AdmissionSeam.admissionSeam(_ -> 0L, _ -> 0L), poller());

        membership.onWorkerLeave(WorkerLeaveDecision.workerLeaveDecision(PEER, HlcTimestamp.ZERO));

        assertThat(inputs).containsExactly(new ClusterInput.WorkerLeave(PEER));
    }

    @Test
    void admissions_forTheSnapshot_coverEveryNodeGiven() {
        tokens.put(PEER, 7L);
        var seam = AdmissionSeam.admissionSeam(node -> tokens.getOrDefault(node, 0L), _ -> 0L);

        var admissions = seam.admissions(Set.of(SELF, PEER));

        assertThat(admissions).containsOnlyKeys(SELF, PEER);
        assertThat(admissions.get(PEER).token()).isEqualTo(7L);
        assertThat(admissions.get(SELF).tokenKnown()).isFalse();
    }
}
