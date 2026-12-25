// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.TerminationRetirement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Retry;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #3374: the slot of a worker declared Dead gets no new goal before the worker's stop bound has passed, and the rows of a departed
/// worker always have a remover. The bound at the defaults is 17 s: core absence 10 s, one ping 1 s, one detector tick 1 s, drain grace 5 s.
class DepartureHoldTest {
    private static final long JUST_BEFORE_THE_BOUND_MS = 16_000L;
    private static final long PAST_THE_BOUND_MS = 6_000L;
    private static final long A_PASS_MS = 1_500L;
    private static final String COMMUNITY = "c1";

    private static final Retry ONE_ATTEMPT = Retry.retry()
                                                  .attempts(1)
                                                  .strategy(BackoffStrategy.fixed().interval(TimeSpan.timeSpan(1).millis()));

    private final NodeId dead = node("worker-1");
    private final NodeId survivor = node("worker-2");
    private final SliceDesiredKey replacement = new SliceDesiredKey(survivor, ORDERS);
    private final SliceObservedKey row = new SliceObservedKey(dead, ORDERS);

    private MbWorld world() {
        return seeded(1, dead, survivor).activate()
                     .announce(COMMUNITY, survivor, survivor, dead);
    }

    /// One community of `members`, viable with one live member (below its floor it is DEGRADED and nothing is placed on it), and an ACTIVE
    /// instance on the worker that will die.
    private MbWorld seeded(int instances, NodeId... members) {
        return MbWorld.worldWithFloor(1, CORE_1)
                      .workers(COMMUNITY,
                               5,
                               Set.of(members),
                               members)
                      .target(ORDERS, instances, "WORKERS_ONLY")
                      .instance(dead,
                                ORDERS,
                                SliceGoal.ACTIVE,
                                SliceObservedState.ACTIVE,
                                gen(1L),
                                MbWorld.tokenOf(dead));
    }

    /// `ms` pass while the surviving worker's announcements keep flowing, so that it stays placeable.
    private void pass(MbWorld w, long ms) {
        pass(w, ms, survivor);
    }

    private void pass(MbWorld w, long ms, NodeId... alive) {
        w.h.drain();
        w.evolve(COMMUNITY, alive[0], Set.of(alive), List.of(alive), ms);
        w.h.drain();
    }

    /// Another leader takes over: the committed rows, the seams and the registry are all it has, and the dead worker is not in the registry.
    private void takeOver(MbWorld w) {
        w.h.mailbox.clear();
        w.h.timers.clear();
        w.h.admissions.remove(dead);
        w.h.state = w.h.fsm.step(ClusterState.initial(), new ClusterInput.Activate()).state();
        w.h.notifying = false;
        w.h.commitLeader(FsmHarness.SELF, 2L);
        w.h.notifying = true;
        w.h.deliver(new ClusterInput.Rebuild(w.h.snapshot()));
    }

    private static NodeDepartureValue departed(NodeId node, DepartureCause cause) {
        return new NodeDepartureValue(DepartureState.DEPARTED,
                                      1L,
                                      process(MbWorld.tokenOf(node)),
                                      Option.some(cause),
                                      FsmHarness.START_WALL);
    }

    // Red when: the slot of the dead worker is refilled before its stop bound has passed, or never.
    @Test
    void deadWorker_slotGetsNoGoalBeforeTheStopBound_andOneAfter() {
        var w = world();

        w.h.drain();
        assertThat(w.present(replacement)).as("one instance is wanted and one runs").isFalse();
        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, JUST_BEFORE_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("no new goal 16 s after the departure was taken").isFalse();
        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("one new goal once the stop bound has passed").isTrue();
    }

    // Red when: a retirement by another remover, landing after the departure and before C17b, leaves the ACTIVE row without a remover.
    @Test
    void retirementDuringTheHold_leavesNoRow() {
        var w = world();

        w.h.policy = FsmHarness.SettlePolicy.HOLD;
        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        w.h.applyHeld(w.h.submits(SubmitKind.DEPARTURE).getFirst().correlationId());
        w.h.drain();
        List.of(new NodeDepartureKey(dead), new ActivationDirectiveKey(dead), new DirectiveReceiptKey(dead)).forEach(w.h::seedRemove);
        w.h.submits(SubmitKind.CLEANUP).forEach(cleanup -> w.h.applyHeld(cleanup.correlationId()));
        w.h.policy = FsmHarness.SettlePolicy.APPLY;
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("the id is retired").isFalse();
        assertThat(w.present(row)).as("the row of the retired worker is removed").isFalse();
    }

    // Red when: a row the worker wrote after its record, directive and receipt were removed stays for ever.
    @Test
    void writeAfterTheRetirement_leavesNoRow() {
        var w = world();
        var late = w.stored(row).unwrap();

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("the id is retired").isFalse();
        assertThat(w.present(row)).as("its row went with it").isFalse();
        w.h.seed(row, late);
        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.present(row)).as("the late row is swept").isFalse();
    }

    // Red when: a worker that ended a commanded drain is held like a dead one, which delays every scale-down and every roll by the bound.
    @Test
    void commandedDrain_slotIsRefilledWithoutAWait() {
        var w = world();

        w.h.deliver(new ClusterInput.WorkerLeave(dead, true));
        pass(w, A_PASS_MS);
        assertThat(w.present(replacement)).as("the worker stopped its slices before it left").isTrue();
    }

    // Red when: the departure the backstop records is held: its own absence window is longer than the stop bound.
    @Test
    void staleRecordFoundAtRebuild_slotIsRefilledWithoutAWait() {
        var w = recordedBeforeRebuild(DepartureCause.STALE);

        pass(w, A_PASS_MS);
        assertThat(w.present(replacement)).as("a STALE departure holds nothing").isTrue();
    }

    // Red when: a new leader trusts the age of a recorded departure, or takes no hold for it.
    @Test
    void deadRecordFoundAtRebuild_slotWaitsTheFullBound() {
        assertHeldForTheBound(recordedBeforeRebuild(DepartureCause.WORKER_LEAVE));
    }

    private MbWorld recordedBeforeRebuild(DepartureCause cause) {
        var w = seeded(1, dead, survivor).record(dead, DepartureState.DEPARTED, 1L, MbWorld.tokenOf(dead), cause);

        w.h.admissions.remove(dead);

        return w.activate()
                .announce(COMMUNITY, survivor, survivor);
    }

    private void assertHeldForTheBound(MbWorld w) {
        pass(w, JUST_BEFORE_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("no new goal for 16 s").isFalse();
        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("one new goal once the stop bound has passed").isTrue();
    }

    // Red when: a leader change shortens the wait: the new leader cannot tell when the departure was taken.
    @Test
    void leaderChangeDuringTheHold_restartsTheFullWait() {
        var w = world();

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, 10_000L);
        assertThat(w.present(replacement)).as("control: held by the first leader").isFalse();
        takeOver(w);
        assertHeldForTheBound(w);
    }

    // Red when: a departure record that commits after the Rebuild, written by the predecessor, starts no hold.
    @Test
    void recordCommittedAfterTheRebuild_startsTheHold() {
        var w = seeded(1, dead, survivor);

        w.h.admissions.remove(dead);
        w.activate().announce(COMMUNITY, survivor, survivor, dead);
        w.h.seed(new NodeDepartureKey(dead), departed(dead, DepartureCause.WORKER_LEAVE));
        assertHeldForTheBound(w);
    }

    // Red when: the drain of another worker fills the held slot: its replacements are placed one per step up to the desired count.
    @Test
    void drainOfAnotherWorker_replacesItsOwnInstanceOnly_untilTheBound() {
        var draining = node("worker-3");
        var spare = node("worker-4");
        var w = seeded(2, dead, survivor, draining, spare).instance(draining,
                                                                    ORDERS,
                                                                    SliceGoal.ACTIVE,
                                                                    SliceObservedState.ACTIVE,
                                                                    gen(1L),
                                                                    MbWorld.tokenOf(draining))
                      .activate()
                      .announce(COMMUNITY, survivor, survivor, draining, spare, dead);

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        w.refreshSeams(seams -> seams.withDraining(Set.of(draining)));
        pass(w, JUST_BEFORE_THE_BOUND_MS, survivor, draining, spare);
        assertThat(goalsOn(w, survivor, spare)).as("the drained instance is replaced, the dead worker's is not")
                  .isEqualTo(1L);
        pass(w, PAST_THE_BOUND_MS, survivor, draining, spare);
        assertThat(goalsOn(w, survivor, spare)).as("both slots once the stop bound has passed").isEqualTo(2L);
    }

    private static long goalsOn(MbWorld w, NodeId... nodes) {
        return Stream.of(nodes)
                     .filter(node -> w.present(new SliceDesiredKey(node, ORDERS)))
                     .count();
    }

    // Red when: an instance without a goal is adopted into the held slot, or is stopped although it is wanted once the hold is over.
    @Test
    void strayDuringTheHold_isNeitherAdoptedNorStopped_andFillsTheSlotAfter() {
        var w = world();

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        w.h.seed(new SliceObservedKey(survivor, ORDERS),
                 row(SliceObservedState.ACTIVE, 1L, gen(7L), process(MbWorld.tokenOf(survivor))));
        pass(w, JUST_BEFORE_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("no goal, neither to run nor to stop").isFalse();
        assertThat(w.present(new SliceObservedKey(survivor, ORDERS))).as("the instance still runs").isTrue();
        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.stored(replacement)).as("the running instance is adopted at its own generation")
                  .satisfies(goal -> assertThat(goal.map(SliceDesiredValue.class::cast)
                                                    .filter(value -> value.goal() == SliceGoal.ACTIVE && value.generation()
                                                                                                              .equals(gen(7L)))
                                                    .isPresent()).isTrue());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TerminationRetirement forcedClearOver(FsmHarness h) {
        return TerminationRetirement.directiveAndRecord(h.store,
                                                        commands -> Promise.success(commands.stream()
                                                                                            .map(command -> h.applyCommand((KVCommand) command))
                                                                                            .toList()),
                                                        ONE_ATTEMPT,
                                                        () -> false);
    }

    // Red when: an operator's forced clear removes the unit of a held worker itself, or never ends once C17b has removed it.
    @Test
    void forcedClearDuringTheHold_leavesTheUnitToC17b_andEndsOnceItIsGone() {
        var w = world();
        var forcedClear = forcedClearOver(w.h);

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, A_PASS_MS);
        w.h.seed(new NodeDepartureKey(CORE_2), departed(CORE_2, DepartureCause.NODE_REMOVED));
        assertThat(w.recordOf(CORE_2).isPresent()).as("precondition: the departed core's record stands").isTrue();
        assertThat(forcedClear.retire(CORE_2).await().isSuccess()).as("control: a core's unit is removed by the clear")
                  .isTrue();
        assertThat(w.recordOf(CORE_2).isPresent()).as("control: its record is gone at once").isFalse();
        forcedClear.retire(dead)
                   .await()
                   .onSuccess(_ -> fail("the clear ended during the hold"))
                   .onFailure(cause -> assertThat(cause).isInstanceOf(TerminationRetirement.AwaitingDeparture.class));
        assertThat(w.recordOf(dead).isPresent()).as("the held worker's record stands").isTrue();
        assertThat(w.present(new ActivationDirectiveKey(dead))).as("and its directive").isTrue();
        assertThat(w.present(row)).as("and its row").isTrue();
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("C17b took the record").isFalse();
        assertThat(w.present(row)).as("with the row").isFalse();
        assertThat(forcedClear.retire(dead).await().isSuccess()).as("the clear ends: nothing is left").isTrue();
    }

    // Red when: the sweep of late slice rows takes the rows of a configured core that is merely away.
    @Test
    void rowOfACoreThatIsAway_isNotSwept_andOneOfAnUnknownNodeIs() {
        var unknown = new SliceObservedKey(node("worker-9"), ORDERS);
        var away = new SliceObservedKey(CORE_2, ORDERS);
        var w = MbWorld.worldWithSeedCores(Set.of(CORE_1, CORE_2),
                                           CORE_1)
                       .seams(seams -> seams.withCoreView(Option.some(Set.of(CORE_1))))
                       .activate();

        w.h.seed(unknown, row(SliceObservedState.ACTIVE, 1L, gen(1L), process(9L)));
        w.h.seed(away, row(SliceObservedState.ACTIVE, 1L, gen(1L), process(2L)));
        w.h.advanceBySeconds(6L);
        assertThat(w.present(unknown)).as("control: the sweep ran").isFalse();
        assertThat(w.present(away)).as("the core's row stays").isTrue();
    }
}
