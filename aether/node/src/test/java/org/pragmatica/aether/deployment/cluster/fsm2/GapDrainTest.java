// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnresponsiveEntry;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.lang.Option;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.cluster.state.kvstore.KVCommand;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.SlFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// The drain loop's whole life (C18, step 4): start, replace, abandon when the drain is withdrawn, complete when the node holds
/// nothing.
class GapDrainTest {
    private static final NodeId CORE_4 = Fixtures.node("core-4");
    private static final NodeId CORE_5 = Fixtures.node("core-5");
    private static final NodeId WORKER_1 = Fixtures.node("worker-1");
    private static final NodeId WORKER_2 = Fixtures.node("worker-2");
    private static final NodeId WORKER_3 = Fixtures.node("worker-3");

    private FsmHarness draining() {
        var h = threeCores();

        seedTarget(h, ORDERS, 1, 1);
        seedGoal(h, CORE_1, ORDERS, SliceGoal.ACTIVE, G1);
        seedRow(h, CORE_1, ORDERS, SliceObservedState.ACTIVE, G1, 11L);
        h.seams = h.seams.withDraining(Set.of(CORE_1));

        return h;
    }

    /// Red when: a node that stops draining keeps its loop (the original is still unloaded once the replacement is active), or its
    /// step timer survives.
    @Test
    void withdrawnDrain_abandonsTheLoop() {
        var h = draining();

        h.activate();
        assertThat(h.model().drainLoops.contains(CORE_1)).as("the loop started with the reconcile").isTrue();
        assertThat(goalOf(h, CORE_2, ORDERS).isPresent() || goalOf(h, CORE_3, ORDERS).isPresent()).as("a replacement was placed")
                  .isTrue();
        h.clearLog();
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams.withDraining(Set.of())));
        assertThat(h.model().drainLoops.contains(CORE_1)).isFalse();
        assertThat(h.effects(ClusterEffect.Cancel.class)).extracting(ClusterEffect.Cancel::timer)
                  .contains(TimerId.timerId(TimerId.Kind.DRAIN_STEP,
                                            CORE_1.id()));
        h.clearLog();
        h.advanceBySeconds(10);
        assertThat(h.effects(ClusterEffect.Schedule.class)).as("no step of the abandoned loop is scheduled again")
                  .noneMatch(schedule -> schedule.timer()
                                                 .kind() == TimerId.Kind.DRAIN_STEP);
    }

    /// Red when: the loop does not unload the original once a replacement is ACTIVE, or does not end ("Drain complete") when the node
    /// holds nothing any more, or ends while it still holds something.
    @Test
    void drain_replacesThenCompletes() {
        var h = draining();

        h.activate();
        var replacement = goalOf(h, CORE_2, ORDERS).isPresent()
                          ? CORE_2
                          : CORE_3;

        node(h, replacement, 12L).follows(ORDERS);
        h.drain();
        node(h, replacement, 12L).follows(ORDERS);
        h.drain();
        h.advance(2_000L);
        assertThat(goalOf(h, CORE_1, ORDERS)).as("the replacement is ACTIVE: the original is unloaded")
                  .isEqualTo(Option.some(SliceGoal.UNLOADED));
        assertThat(h.model().drainLoops.contains(CORE_1)).as("still holding the unloading instance").isTrue();
        node(h, CORE_1, 11L).follows(ORDERS);
        h.drain();
        h.seedRemove(new SliceObservedKey(CORE_1, ORDERS));
        h.drain();
        h.advance(2_000L);
        h.advance(2_000L);
        assertThat(h.effects(ClusterEffect.Log.class)).anyMatch(log -> log.message()
                                                                          .startsWith("Drain complete for node core-1"));
        assertThat(h.model().drainLoops.contains(CORE_1)).isFalse();
    }

    /// `ORDERS` ACTIVE on the first three cores, three desired.
    private static FsmHarness threeActive(NodeId... cores) {
        var h = harness(cores);

        seedTarget(h, ORDERS, 3, 1);
        activeOn(h, CORE_1, 11L);
        activeOn(h, CORE_2, 12L);
        activeOn(h, CORE_3, 13L);

        return h;
    }

    private static void activeOn(FsmHarness h, NodeId node, long token) {
        seedGoal(h, node, ORDERS, SliceGoal.ACTIVE, G1);
        seedRow(h, node, ORDERS, SliceObservedState.ACTIVE, G1, token);
    }

    private static void drain(FsmHarness h, NodeId... nodes) {
        h.seams = h.seams.withDraining(Set.of(nodes));
        h.activate();
        steps(h);
    }

    private static void steps(FsmHarness h) {
        for (var i = 0; i < 4; i++) {
            h.advance(2_000L);
        }
    }

    private static void becomesActive(FsmHarness h, NodeId node, long token) {
        node(h, node, token).follows(ORDERS);
        h.drain();
        node(h, node, token).follows(ORDERS);
        h.drain();
        assertThat(stateOf(h, node, ORDERS)).as("control: %s is ACTIVE", node.id()).isEqualTo(SliceObservedState.ACTIVE);
    }

    private static void desire(FsmHarness h, int instances) {
        h.seed(new SliceTargetKey(ORDERS.base()), target(ORDERS, instances, 1, "CORE_ONLY"));
        h.drain();
        steps(h);
    }

    private static void assertGoal(FsmHarness h, NodeId node, SliceGoal goal, String why) {
        assertThat(goalOf(h, node, ORDERS)).as(why).isEqualTo(Option.some(goal));
    }

    /// Red when: any one ACTIVE instance elsewhere releases the original (three desired, two left running while the third is not placed).
    @Test
    void threeActiveOnFourNodes_theOriginalWaitsForTheThirdActive() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        drain(h, CORE_1);
        assertThat(goalOf(h, CORE_4, ORDERS).isPresent()).as("a replacement is placed").isTrue();
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "two ACTIVE elsewhere, three desired: the original stays");
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "three ACTIVE elsewhere: the original goes");
    }

    /// Red when: the drain waits for a desired count the remaining nodes cannot hold (it would never end).
    @Test
    void threeActiveOnThreeNodes_theDrainEndsWithTwo() {
        var h = threeActive(CORE_1, CORE_2, CORE_3);

        drain(h, CORE_1);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "both eligible nodes run it: the original goes");
        node(h, CORE_1, 11L).follows(ORDERS);
        h.drain();
        h.seedRemove(new SliceObservedKey(CORE_1, ORDERS));
        h.drain();
        steps(h);
        assertThat(h.model().drainLoops.contains(CORE_1)).as("the drain ended").isFalse();
        assertGoal(h, CORE_2, SliceGoal.ACTIVE, "core-2 keeps its instance");
        assertGoal(h, CORE_3, SliceGoal.ACTIVE, "core-3 keeps its instance");
    }

    /// Red when: an instance on the other draining node counts, or one ACTIVE elsewhere releases both originals.
    @Test
    void twoNodesDrainingAtOnce_neitherGoesBeforeBothEligibleNodesAreActive() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        drain(h, CORE_1, CORE_2);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "one ACTIVE elsewhere, two needed");
        assertGoal(h, CORE_2, SliceGoal.ACTIVE, "one ACTIVE elsewhere, two needed");
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "both eligible nodes are ACTIVE");
        assertGoal(h, CORE_2, SliceGoal.UNLOADED, "both eligible nodes are ACTIVE");
    }

    /// Red when: the count is taken once at the start of the drain instead of at every step.
    @Test
    void desiredCountRaisedDuringTheDrain_theOriginalWaitsForTheNewCount() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4, CORE_5);

        drain(h, CORE_1);
        desire(h, 4);
        assertThat(goalOf(h, CORE_5, ORDERS).isPresent()).as("the fourth is placed by the drain").isTrue();
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "three ACTIVE elsewhere, four desired");
        becomesActive(h, CORE_5, 15L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "four ACTIVE elsewhere");
    }

    /// Red when: the ready view narrows the count (#4049). A new leader has heard of itself only: one node ready would release the original.
    /// Once every core is seen, the drain goes on.
    @Test
    void newLeaderSeesOnlyItselfReady_theOriginalStays_untilTheReplacementIsActive() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        h.seams = h.seams.withReady(Set.of(CORE_2)).withDraining(Set.of(CORE_1));
        h.activate();
        assertGoal(h,
                   CORE_1,
                   SliceGoal.ACTIVE,
                   "two ACTIVE elsewhere, three desired, three counted cores left: the original stays");
        h.seams = h.seams.withReady(Set.of(CORE_1, CORE_2, CORE_3, CORE_4));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        steps(h);
        assertThat(goalOf(h, CORE_4, ORDERS).isPresent()).as("the replacement is placed once core-4 is ready").isTrue();
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "the replacement is not ACTIVE yet");
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "three ACTIVE elsewhere: the original goes");
    }

    /// Red when: the ready view narrows the count, and both draining nodes unload at once with one ACTIVE left (#4049).
    @Test
    void newLeaderSeesOnlyItselfReady_twoDraining_bothOriginalsStay() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        h.seams = h.seams.withReady(Set.of(CORE_3)).withDraining(Set.of(CORE_1, CORE_2));
        h.activate();
        assertThat(List.of(goalOf(h, CORE_1, ORDERS),
                           goalOf(h, CORE_2, ORDERS))).as("one ACTIVE elsewhere, two counted cores left")
                  .containsExactly(Option.some(SliceGoal.ACTIVE),
                                   Option.some(SliceGoal.ACTIVE));
    }

    /// Red when: an unwired ready view counts as no eligible node, and one ACTIVE elsewhere releases the original (#4049).
    @Test
    void readyViewUnwired_theOriginalStays() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        h.seams = h.seams.withReady(Option.<Set<NodeId>> none()).withDraining(Set.of(CORE_1));
        h.activate();
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "the ready view is unwired: the original stays");
    }

    /// Control of the three tests above: the same cluster with a complete ready view.
    @Test
    void everyCoreReady_theOriginalStays() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        h.seams = h.seams.withReady(Set.of(CORE_1, CORE_2, CORE_3, CORE_4)).withDraining(Set.of(CORE_1));
        h.activate();
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "control: every core ready");
    }

    /// Red when: a counted node that never becomes ready holds the drain for ever (C-4049-DRAIN am1): the replacement has no node to go to,
    /// and a voter-excluded core, which is commanded to drain only once it holds nothing, is never retired.
    @Test
    void nodeNeverReady_theOriginalGoesOnceTheDrainIsPastItsDeadline() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        h.seams = h.seams.withReady(Set.of(CORE_1, CORE_2, CORE_3));
        drain(h, CORE_1);
        advanceUntilTheDeadline(h);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "before the deadline: two ACTIVE elsewhere, three desired, the original stays");
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "past the deadline: two ACTIVE elsewhere are enough");
    }

    /// Red when: the deadline releases the last ACTIVE instance.
    @Test
    void nodeNeverReady_theLastActiveStaysPastTheDeadline() {
        var h = oneActiveOneFree();

        h.seams = h.seams.withReady(Set.of(CORE_1));
        drain(h, CORE_1);
        advanceUntilTheDeadline(h);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "nothing is ACTIVE elsewhere: the original stays");
    }

    /// From the end of [#drain] (8 s into it) to one step before the drain's deadline.
    private static void advanceUntilTheDeadline(FsmHarness h) {
        for (var elapsed = 8_000L; elapsed < Timing.DEFAULT.drainTimeout() - 2_000L; elapsed += 2_000L) {
            h.advance(2_000L);
        }
    }

    /// Red when: the ready view narrows the worker count (#4049).
    @Test
    void workerNotReady_theWorkerOriginalStays() {
        var h = harness(CORE_1, CORE_2, CORE_3);

        activeCommunity(h, WORKER_1, WORKER_2, WORKER_3);
        h.seedQuietly(new SliceTargetKey(ORDERS.base()), target(ORDERS, 2, 1, "WORKERS_ONLY"));
        activeOn(h, WORKER_1, 21L);
        activeOn(h, WORKER_2, 22L);
        h.seams = h.seams.withReady(Set.of(CORE_1, CORE_2, CORE_3, WORKER_2)).withDraining(Set.of(WORKER_1));
        h.activate();
        assertGoal(h,
                   WORKER_1,
                   SliceGoal.ACTIVE,
                   "one ACTIVE elsewhere, two desired, two counted workers left: the original stays");
    }

    /// Red when: one worker that is not ready stands for the whole audience of WORKERS_PREFERRED, while placement uses the cores (#4049).
    @Test
    void workersPreferredWithNoReadyWorker_theCoresAreCounted() {
        var h = harness(CORE_1, CORE_2, CORE_3, CORE_4);

        activeCommunity(h, WORKER_1);
        h.seedQuietly(new SliceTargetKey(ORDERS.base()), target(ORDERS, 3, 1, "WORKERS_PREFERRED"));
        activeOn(h, CORE_1, 11L);
        activeOn(h, CORE_2, 12L);
        activeOn(h, CORE_3, 13L);
        h.seams = h.seams.withDraining(Set.of(CORE_1));
        h.activate();
        assertGoal(h,
                   CORE_1,
                   SliceGoal.ACTIVE,
                   "two ACTIVE elsewhere, three desired, three cores left: the original stays");
    }

    private static void activeCommunity(FsmHarness h, NodeId... workers) {
        h.seedQuietly(new CommunityKey("east-w-0"), community("east", workers.length, CommunityState.ACTIVE));
        h.seedQuietly(new GovernorAnnouncementKey("east-w-0"), roster(workers[0], false, workers));
        List.of(workers).forEach(node -> h.seedQuietly(new ActivationDirectiveKey(node), worker("east-w-0")));
    }

    /// Red when: a lowered count is not read, and the original waits for an instance nobody wants any more.
    @Test
    void desiredCountLoweredDuringTheDrain_theOriginalGoesAtOnce() {
        var h = threeActive(CORE_1, CORE_2, CORE_3, CORE_4);

        drain(h, CORE_1);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "control: three desired, two ACTIVE elsewhere");
        desire(h, 2);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "two desired, two ACTIVE elsewhere");
    }

    /// Red when: the replacement goes to a node the target's placement excludes, or the last ACTIVE instance goes with no eligible node.
    @Test
    void noEligibleNode_theLastActiveStays_andNoCoreTakesAWorkerSlice() {
        var h = harness(CORE_1, CORE_2, CORE_3);

        h.seedQuietly(new SliceTargetKey(ORDERS.base()), target(ORDERS, 1, 1, "WORKERS_ONLY"));
        activeOn(h, CORE_1, 11L);
        drain(h, CORE_1);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "the last ACTIVE instance stays");
        assertThat(hosts(h, ORDERS)).as("no core is given a worker slice").containsExactly(CORE_1);
    }

    /// One ACTIVE instance on core-1, one desired, core-2 the only other core: the drain has exactly one place to go.
    private static FsmHarness oneActiveOneFree() {
        var h = harness(CORE_1, CORE_2);

        seedTarget(h, ORDERS, 1, 1);
        activeOn(h, CORE_1, 11L);

        return h;
    }

    private static void replacementFails(FsmHarness h, boolean fatal) {
        node(h, CORE_2, 12L).fails(ORDERS, fatal);
        h.drain();
        node(h, CORE_2, 12L).follows(ORDERS);
        h.drain();
    }

    private static boolean isWanted(FsmHarness h, NodeId node) {
        return goalOf(h, node, ORDERS).equals(Option.some(SliceGoal.LOADED));
    }

    private static long replacementsPlaced(FsmHarness h) {
        return h.mutations(SliceDesiredKey.class)
                .stream()
                .filter(GapDrainTest::placesAnInstance)
                .count();
    }

    private static boolean placesAnInstance(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return mutation.replacement()
                       .filter(SliceDesiredValue.class::isInstance)
                       .map(SliceDesiredValue.class::cast)
                       .map(desired -> desired.goal() == SliceGoal.LOADED)
                       .or(false);
    }

    /// Red when: the drain places an artifact marked permanently failed again at every later step (placement refuses it, #4049).
    @Test
    void replacementFailsFatally_theDrainPlacesNoOther_andTheOriginalStays() {
        var h = oneActiveOneFree();

        h.seams = h.seams.withDraining(Set.of(CORE_1));
        h.activate();
        assertThat(isWanted(h, CORE_2)).as("control: a replacement is placed").isTrue();
        for (var round = 0; round < 10; round++) {
            if (isWanted(h, CORE_2)) {
                replacementFails(h, true);
            }

            h.advance(2_000L);
        }

        assertThat(h.model().judgment(ORDERS).map(ArtifactJudgmentValue::permanentFailure)).as("control: the mark is committed")
                  .isEqualTo(Option.some(true));
        assertThat(replacementsPlaced(h)).as("one replacement in ten drain steps").isEqualTo(1L);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "nothing replaced it");
    }

    /// Red when: the drain chooses a node again inside its retry delay (R-3.3.7), or never again after it.
    @Test
    void replacementFailsTransiently_theDrainWaitsForTheRetryDelay() {
        var h = oneActiveOneFree();

        seedJudgment(h,
                     ORDERS,
                     new ArtifactJudgmentValue(false, Map.of(CORE_2, 4), Map.of(), Set.of()));
        h.seams = h.seams.withDraining(Set.of(CORE_1));
        h.activate();
        assertThat(isWanted(h, CORE_2)).as("control: a replacement is placed").isTrue();
        replacementFails(h, false);
        h.clearLog();
        h.advance(2_000L);
        h.advance(2_000L);
        assertThat(replacementsPlaced(h)).as("the fifth delay is 8 s or more").isZero();
        h.advanceBySeconds(30);
        assertThat(replacementsPlaced(h)).as("the delay is over").isEqualTo(1L);
    }

    /// Red when: the drain chooses a node excluded for this artifact because it did not answer (R-4.2.5).
    @Test
    void onlyOtherNodeIsUnresponsive_theDrainPlacesNothingOnIt() {
        var h = oneActiveOneFree();

        seedJudgment(h,
                     ORDERS,
                     new ArtifactJudgmentValue(false,
                                               Map.of(),
                                               Map.of(CORE_2,
                                                      new UnresponsiveEntry(G1, SliceGoal.LOADED, FsmHarness.START_WALL)),
                                               Set.of()));
        drain(h, CORE_1);
        assertThat(replacementsPlaced(h)).as("core-2 is excluded").isZero();
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "nothing replaced it");
    }

    // -- a drain during a rollout (#4049, C-4049-DRAIN am1, D2) ------------------------------------------------------
    /// A canary of `ORDERS_V2` is running on core-4 with one instance; `ORDERS` is the old version and still routed.
    private static void canary(FsmHarness h, String placement) {
        h.seedQuietly(new SliceTargetKey(ORDERS.base()), target(ORDERS_V2, 1, 1, placement));
        h.seedQuietly(new VersionRoutingKey(ORDERS.base()),
                      new VersionRoutingValue(ORDERS.version(), ORDERS_V2.version(), 1, 3, FsmHarness.START_WALL));
    }

    private static FsmHarness threeOldInACanary() {
        var h = harness(CORE_1, CORE_2, CORE_3, CORE_4, CORE_5);

        canary(h, "CORE_ONLY");
        activeOn(h, CORE_1, 11L);
        activeOn(h, CORE_2, 12L);
        activeOn(h, CORE_3, 13L);
        seedGoal(h, CORE_4, ORDERS_V2, SliceGoal.ACTIVE, G1);
        seedRow(h, CORE_4, ORDERS_V2, SliceObservedState.ACTIVE, G1, 14L);

        return h;
    }

    private static void leaves(FsmHarness h, NodeId node, long token) {
        node(h, node, token).follows(ORDERS);
        h.drain();
        h.seedRemove(new SliceObservedKey(node, ORDERS));
        h.drain();
        steps(h);
    }

    /// Red when: an old version still routed has no count of its own (one ACTIVE elsewhere releases each original: 3 -> 2 -> 1), or the
    /// replacement is counted as one more instance to hold (the count grows by one per drain).
    @Test
    void rollout_twoNodesDrainedInTurn_threeOldInstancesStayActive() {
        var h = threeOldInACanary();

        drain(h, CORE_1);
        assertThat(hosts(h, ORDERS)).as("one replacement, the original waits for it")
                  .containsExactly(CORE_1, CORE_2, CORE_3, CORE_5);
        becomesActive(h, CORE_5, 15L);
        steps(h);
        assertThat(hosts(h, ORDERS)).as("three old instances after the first drain")
                  .containsExactly(CORE_2, CORE_3, CORE_5);
        leaves(h, CORE_1, 11L);
        assertThat(h.model().drainLoops.contains(CORE_1)).as("the first drain ended").isFalse();
        h.seams = h.seams.withDraining(Set.of(CORE_1, CORE_2));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        steps(h);
        assertThat(hosts(h, ORDERS)).as("one replacement, the original waits for it")
                  .containsExactly(CORE_2, CORE_3, CORE_4, CORE_5);
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertThat(hosts(h, ORDERS)).as("three old instances after the second drain")
                  .containsExactly(CORE_3, CORE_4, CORE_5);
    }

    /// Red when: two originals on draining nodes share one replacement, or either goes before both replacements are ACTIVE.
    @Test
    void rollout_twoNodesDrainingAtOnce_eachOldInstanceGetsItsOwnReplacement() {
        var h = threeOldInACanary();

        drain(h, CORE_1, CORE_2);
        assertThat(hosts(h, ORDERS)).as("two replacements, both originals wait")
                  .containsExactly(CORE_1, CORE_2, CORE_3, CORE_4, CORE_5);
        becomesActive(h, CORE_5, 15L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "two ACTIVE elsewhere, three held");
        assertGoal(h, CORE_2, SliceGoal.ACTIVE, "two ACTIVE elsewhere, three held");
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertThat(hosts(h, ORDERS)).as("three old instances after both drains").containsExactly(CORE_3, CORE_4, CORE_5);
    }

    /// Red when: an old version still routed is placed by the default (the cores) and not by the target's placement.
    @Test
    void rollout_workersOnlyOldVersion_isReplacedOnAWorker_neverOnACore() {
        var h = harness(CORE_1, CORE_2, CORE_3);

        activeCommunity(h, WORKER_1, WORKER_2);
        canary(h, "WORKERS_ONLY");
        activeOn(h, WORKER_1, 21L);
        h.seams = h.seams.withReady(Set.of(CORE_1, CORE_2, CORE_3, WORKER_1, WORKER_2));
        drain(h, WORKER_1);
        assertThat(hosts(h, ORDERS)).as("the replacement is on the other worker").containsExactly(WORKER_1, WORKER_2);
    }

    /// Red when: with no worker left, a core takes the old version's instance, or its last ACTIVE instance goes.
    @Test
    void rollout_workersOnlyOldVersion_noOtherWorker_theOriginalStays() {
        var h = harness(CORE_1, CORE_2, CORE_3);

        activeCommunity(h, WORKER_1);
        canary(h, "WORKERS_ONLY");
        activeOn(h, WORKER_1, 21L);
        drain(h, WORKER_1);
        assertThat(hosts(h, ORDERS)).as("no core is given a worker slice").containsExactly(WORKER_1);
    }

    /// Red when: the hold outlives the rollout: an old instance, or the replacement still on its way, stays after the routing is gone.
    @Test
    void rollout_completesDuringTheDrain_noOldInstanceIsLeft() {
        var h = threeOldInACanary();

        drain(h, CORE_1);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "control: the drain waits for the replacement");
        assertGoal(h, CORE_5, SliceGoal.LOADED, "control: the replacement is on its way");
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        h.drain();
        steps(h);
        assertThat(hosts(h, ORDERS)).as("no old instance is left or placed again").isEmpty();
        assertThat(h.model().drainLoops.contains(CORE_1)).as("the drain ended").isFalse();
        assertThat(hosts(h, ORDERS_V2)).as("the new version is untouched").containsExactly(CORE_4);
    }

    // -- a stray of the old version during a rollout (#4049, C-4049-STRAY) ------------------------------------------
    private static void losesItsGoal(FsmHarness h, NodeId node) {
        h.seedRemove(new SliceDesiredKey(node, ORDERS));
        h.drain();
        steps(h);
    }

    private static void rowAppears(FsmHarness h, NodeId node, Artifact artifact, long token) {
        h.seed(new SliceObservedKey(node, artifact), Fixtures.row(SliceObservedState.ACTIVE, 1L, G1, process(token)));
        h.drain();
        steps(h);
    }

    private static void assertAdoptedOnCore3(FsmHarness h) {
        assertThat(h.model()
                    .desired(SlicePair.slicePair(CORE_3, ORDERS))
                    .map(value -> value.goal() + "@" + value.generation())).as("adopted at its own generation")
                  .isEqualTo(Option.some(SliceGoal.ACTIVE + "@" + G1));
        assertThat(hosts(h, ORDERS)).as("nothing is placed or unloaded beside it")
                  .containsExactly(CORE_1, CORE_2, CORE_3);
        assertThat(stateOf(h, CORE_3, ORDERS)).as("it still serves").isEqualTo(SliceObservedState.ACTIVE);
        assertThat(h.model().routings.containsKey(ORDERS.base())).as("control: the rollout is still routed").isTrue();
        assertThat(h.warns("stray-instance")).as("an adopted stray is no warning").isEmpty();
        assertThat(hosts(h, ORDERS_V2)).as("the new version is untouched").containsExactly(CORE_4);
    }

    /// Red when: an old instance that lost its goal is judged by the new version's count (canary 1, two old placed: condemned while it serves).
    @Test
    void rollout_oldInstanceLosesItsGoal_isAdoptedAtItsOwnGeneration() {
        var h = threeOldInACanary();

        h.activate();
        losesItsGoal(h, CORE_3);
        assertAdoptedOnCore3(h);
    }

    /// Red when: the old version is held only while its routing weight is above 0 (a rollback would find fewer instances).
    @Test
    void rollout_oldVersionAtWeightZero_strayIsAdopted() {
        var h = threeOldInACanary();

        h.seedQuietly(new VersionRoutingKey(ORDERS.base()),
                      new VersionRoutingValue(ORDERS.version(), ORDERS_V2.version(), 1, 0, FsmHarness.START_WALL));
        h.activate();
        losesItsGoal(h, CORE_3);
        assertAdoptedOnCore3(h);
    }

    /// Red when: a surplus stray of the NEW version is adopted: the target's count is its own.
    @Test
    void rollout_surplusStrayOfTheNewVersion_isCondemned() {
        var h = threeOldInACanary();

        h.activate();
        rowAppears(h, CORE_5, ORDERS_V2, 15L);
        assertThat(goalOf(h, CORE_5, ORDERS_V2)).as("one desired, one placed")
                  .isEqualTo(Option.some(SliceGoal.UNLOADED));
        assertThat(h.warns("stray-instance")).hasSize(1);
    }

    /// Red when: the exception outlives a rollback: the old version is the target's again, and the target's count decides.
    @Test
    void rollout_rolledBack_surplusStrayOfTheOldVersion_isCondemned() {
        var h = harness(CORE_1, CORE_2, CORE_3, CORE_4, CORE_5);

        canary(h, "CORE_ONLY");
        activeOn(h, CORE_1, 11L);
        activeOn(h, CORE_2, 12L);
        h.activate();
        h.seed(new SliceTargetKey(ORDERS.base()), target(ORDERS, 2, 1, "CORE_ONLY"));
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        h.drain();
        steps(h);
        assertThat(hosts(h, ORDERS)).as("control: the target's count is placed").containsExactly(CORE_1, CORE_2);
        rowAppears(h, CORE_3, ORDERS, 13L);
        assertGoal(h, CORE_3, SliceGoal.UNLOADED, "two desired, two placed");
        assertThat(h.warns("stray-instance")).hasSize(1);
    }

    /// Red when: a stray of the old version is adopted after the rollout has completed.
    @Test
    void rollout_completed_strayOfTheOldVersion_isCondemned() {
        var h = threeOldInACanary();

        h.activate();
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        h.drain();
        losesItsGoal(h, CORE_3);
        assertGoal(h, CORE_3, SliceGoal.UNLOADED, "no routing names the old version");
    }

    /// Red when: the routing alone lets a stray be adopted: with the blueprint deleted its target is gone and nothing is permitted.
    @Test
    void rollout_blueprintDeleted_strayOfTheOldVersion_isCondemned() {
        var h = threeOldInACanary();

        h.activate();
        h.seedRemove(new SliceTargetKey(ORDERS.base()));
        h.drain();
        losesItsGoal(h, CORE_3);
        assertThat(h.model().routings.containsKey(ORDERS.base())).as("control: the routing is still there").isTrue();
        assertGoal(h, CORE_3, SliceGoal.UNLOADED, "no target permits the version");
    }

    /// Red when: an adoption during a drain places a second replacement, or releases the original before its replacement is ACTIVE.
    @Test
    void rollout_strayAdoptedDuringADrain_theHeldCountIncludesIt() {
        var h = threeOldInACanary();

        drain(h, CORE_1);
        assertThat(hosts(h, ORDERS)).as("control: one replacement").containsExactly(CORE_1, CORE_2, CORE_3, CORE_5);
        losesItsGoal(h, CORE_3);
        // The loss requests no pass: the next periodic one (30 s) sweeps the stray, while the drain goes on.
        h.advanceBySeconds(30);
        assertThat(hosts(h, ORDERS)).as("still one replacement, the original waits for it")
                  .containsExactly(CORE_1, CORE_2, CORE_3, CORE_5);
        becomesActive(h, CORE_5, 15L);
        steps(h);
        assertThat(hosts(h, ORDERS)).as("three old instances after the drain").containsExactly(CORE_2, CORE_3, CORE_5);
        assertThat(h.warns("stray-instance")).isEmpty();
    }

    /// A leader with no memory of the drain takes over: the committed rows, the seams and the admissions are all it has.
    private static void takeOver(FsmHarness h) {
        h.mailbox.clear();
        h.timers.clear();
        h.state = h.fsm.step(ClusterState.initial(), new ClusterInput.Activate()).state();
        h.notifying = false;
        h.commitLeader(FsmHarness.SELF, 2L);
        h.notifying = true;
        h.deliver(new ClusterInput.Rebuild(h.snapshot()));
        steps(h);
    }

    /// The known limit of `drainReplacements` (leader memory): the new leader counts the replacement as one more instance to hold.
    /// Red when: a leader change in the middle of a drain leaves fewer old instances than the rollout had, releases the original before the
    /// held count is ACTIVE elsewhere, keeps more than one extra, or the extra one outlives the rollout.
    @Test
    void rollout_leaderChangesBeforeTheReplacementIsActive_oneMoreOldInstanceIsKept_untilTheRolloutEnds() {
        var h = threeOldInACanary();

        drain(h, CORE_1);
        assertThat(hosts(h, ORDERS)).as("control: one replacement is on its way")
                  .containsExactly(CORE_1, CORE_2, CORE_3, CORE_5);
        takeOver(h);
        assertThat(hosts(h, ORDERS)).as("the new leader places a second replacement")
                  .containsExactly(CORE_1, CORE_2, CORE_3, CORE_4, CORE_5);
        becomesActive(h, CORE_5, 15L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.ACTIVE, "three ACTIVE elsewhere, four held");
        becomesActive(h, CORE_4, 14L);
        steps(h);
        assertGoal(h, CORE_1, SliceGoal.UNLOADED, "four ACTIVE elsewhere: the original goes");
        leaves(h, CORE_1, 11L);
        assertThat(hosts(h, ORDERS)).as("one more than the three the rollout had")
                  .containsExactly(CORE_2, CORE_3, CORE_4, CORE_5);
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        h.drain();
        steps(h);
        assertThat(hosts(h, ORDERS)).as("the extra instance goes with the rollout").isEmpty();
    }

    private static NodeSim node(FsmHarness h, NodeId node, long token) {
        return new NodeSim(h, node, process(token));
    }
}
