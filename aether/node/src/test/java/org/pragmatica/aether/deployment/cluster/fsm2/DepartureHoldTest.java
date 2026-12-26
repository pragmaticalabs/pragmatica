// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.TerminationRetirement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicPublisherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicTier;
import org.pragmatica.aether.slice.resource.ResourceAddress;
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

    private static final ResourceAddress ORDERS_TOPIC = ResourceAddress.resourceAddress("org.example", "orders", "1.0.0").unwrap();

    private static final MethodName ON_ORDER = MethodName.methodName("onOrder").unwrap();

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

    // Red when: the slot of a worker the backstop recorded (STALE) is refilled before its stop bound has passed, or never.
    @Test
    void staleRecordFoundAtRebuild_slotWaitsTheFullBound() {
        assertHeldForTheBound(recordedBeforeRebuild(DepartureCause.STALE));
    }

    // Red when: a STALE worker that was draining is refilled like one that acknowledged a commanded drain, before its stop bound has passed.
    @Test
    void staleRecordOfADrainingWorker_slotWaitsTheFullBound() {
        var w = recordedBeforeRebuild(DepartureCause.STALE);

        w.refreshSeams(seams -> seams.withDraining(Set.of(dead)));
        assertHeldForTheBound(w);
    }

    // Red when: the record of a STALE worker goes before its stop bound, so that the cores contact it again and its fence never fires (#4678); or
    // its directive does, which is what lets the leader probe it for admission.
    @Test
    void staleRecordAndDirective_standUntilTheStopBound() {
        var w = recordedBeforeRebuild(DepartureCause.STALE);

        pass(w, A_PASS_MS);
        assertRecordAndDirective(w, true);
        pass(w, JUST_BEFORE_THE_BOUND_MS - A_PASS_MS);
        assertRecordAndDirective(w, true);
        pass(w, A_PASS_MS);
        assertRecordAndDirective(w, false);
    }

    private void assertRecordAndDirective(MbWorld w, boolean present) {
        assertThat(w.recordOf(dead).isPresent()).as("the DEPARTED record").isEqualTo(present);
        assertThat(w.present(new ActivationDirectiveKey(dead))).as("the directive").isEqualTo(present);
    }

    // Red when: a worker restarted under the id of a STALE one, as a new process, waits longer than the stop bound: its refused join restarts the
    // hold, or the id is not free once the hold is over.
    @Test
    void staleWorkerRestartedAsANewProcess_isAdmittedOnceTheStopBoundHasPassed() {
        var w = recordedBeforeRebuild(DepartureCause.STALE);
        // Built here because the token registry keeps the first token it was told.
        var restarted = new Admission(process(MbWorld.tokenOf(dead) + 1));

        pass(w, JUST_BEFORE_THE_BOUND_MS);
        w.h.deliver(new ClusterInput.WorkerJoin(dead, restarted));
        w.h.drain();
        assertThat(w.h.warns("join-refused-process")).as("control: refused while the old process is on record").hasSize(1);
        pass(w, A_PASS_MS);
        assertThat(w.recordOf(dead).isPresent()).as("the id is free 17.5 s after the hold started").isFalse();
        w.h.deliver(new ClusterInput.WorkerJoin(dead, restarted));
        pass(w, A_PASS_MS, survivor, dead);
        assertThat(w.counts(dead)).as("the new process is admitted").isTrue();
        assertThat(w.stored(new ActivationDirectiveKey(dead)).map(value -> ((ActivationDirectiveValue) value).role())).as("and directed again")
                  .isEqualTo(Option.some(ActivationDirectiveValue.WORKER));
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

    // Red when: the hold counts from the decision, so a record that commits 12 s later goes 5 s after the cores fell silent (#4678).
    @Test
    void recordCommittedLate_standsForTheFullBoundAfterItsCommit() {
        assertHeldFromTheCommit(world(), 12_000L);
    }

    // Red when: a departure whose record commits only after the bound (every write is lost until then) frees the slot while the cores still contact the
    // worker, or its resubmissions keep the record for ever (#4678).
    @Test
    void recordCommittedAfterTheBound_slotStaysEmptyUntilTheBoundAfterItsCommit() {
        assertHeldFromTheCommit(world(), 40_000L);
    }

    private void assertHeldFromTheCommit(MbWorld w, long lostForMs) {
        w.h.loseKinds = Set.of(SubmitKind.DEPARTURE);
        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, lostForMs);
        assertThat(w.recordOf(dead).isPresent()).as("control: no departure has committed").isFalse();
        assertThat(w.present(replacement)).as("no new goal while the cores still contact the worker").isFalse();
        w.h.loseKinds = Set.of();
        for (var second = 0; second < 90 && w.recordOf(dead).isEmpty(); second++) {
            pass(w, 1_000L);
        }

        assertThat(w.recordOf(dead).isPresent()).as("a resubmission has committed and its record stands").isTrue();
        pass(w, 15_000L);
        assertThat(w.recordOf(dead).isPresent()).as("the record stands 15 s after its commit").isTrue();
        assertThat(w.present(replacement)).as("no new goal 15 s after the commit").isFalse();
        pass(w, 3_000L);
        assertThat(w.recordOf(dead).isPresent()).as("the record goes once the bound has passed since its commit").isFalse();
        assertThat(w.present(replacement)).as("and the slot is filled").isTrue();
    }

    // Red when: a committed departure written once more starts the hold again, so that repeated writes keep the record for ever.
    @Test
    void departureWrittenAgain_doesNotRestartTheHold() {
        var w = world();

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, 10_000L);
        w.h.seed(new NodeDepartureKey(dead), departed(dead, DepartureCause.WORKER_LEAVE));
        pass(w, 8_000L);
        assertThat(w.recordOf(dead).isPresent()).as("gone 18 s after the first commit").isFalse();
    }

    // Red when: a STALE worker with a receipt and no directive is admitted during the hold (#4678): the cores contact it again, and without a
    // directive it never counts, so its slot is filled beside it. Such a worker exists: a scale-down that completes without a departure record
    // removes the directive and leaves the receipt.
    @Test
    void staleWorkerWithoutADirective_isAdmittedOnlyOnceTheStopBoundHasPassed() {
        var w = seeded(1, dead, survivor).record(dead, DepartureState.DEPARTED, 1L, MbWorld.tokenOf(dead), DepartureCause.STALE);

        w.h.seedQuietly(new DirectiveReceiptKey(dead), DirectiveReceiptValue.directiveReceiptValue(ActivationDirectiveValue.WORKER));
        w.activate().announce(COMMUNITY, survivor, survivor);
        w.h.seedRemove(new ActivationDirectiveKey(dead));
        w.h.drain();
        w.h.deliver(new ClusterInput.WorkerJoin(dead, w.admissionOf(dead)));
        pass(w, 15_000L);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("not admitted during the hold")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        pass(w, PAST_THE_BOUND_MS, survivor, dead);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("no DEPARTED record after it")
                  .isNotEqualTo(Option.some(DepartureState.DEPARTED));
        pass(w, PAST_THE_BOUND_MS, survivor, dead);
        assertThat(w.counts(dead)).as("directed and counted again").isTrue();
    }

    // Red when: a join that does not prove the same process is admitted over a STALE record during the hold.
    @Test
    void joinOfAnUnknownProcess_isAdmittedOnlyOnceTheStopBoundHasPassed() {
        var w = recordedBeforeRebuild(DepartureCause.STALE);

        w.h.deliver(new ClusterInput.WorkerJoin(dead, Admission.UNKNOWN));
        pass(w, 15_000L);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("not admitted during the hold")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        pass(w, 2 * PAST_THE_BOUND_MS, survivor, dead);
        assertThat(w.counts(dead)).as("admitted after it").isTrue();
    }

    // Red when: the listing of a departed worker during its hold is kept as a join, so that a roster from before the worker stopped admits it after
    // the hold (#4678).
    @Test
    void listingDuringTheHold_isNotKeptForItsEnd() {
        var w = recordedBeforeRebuild(DepartureCause.WORKER_LEAVE);

        w.announce(COMMUNITY, survivor, survivor, dead);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("not admitted during the hold")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        // Asserted here: the record's removal at the end of the hold consumes a pending join, so the end state does not show one.
        assertThat(w.h.model().pendingJoins.containsKey(dead)).as("no join is kept for it").isFalse();
        assertThat(w.h.warns("worker-readmitted-on-evidence")).as("nor is a re-admission reported").isEmpty();
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("the record goes after it").isFalse();
        assertThat(w.present(new ActivationDirectiveKey(dead))).as("and nothing directs the worker again").isFalse();
    }

    // C-4678-J3: the leader keeps a join of unknown token during the hold, but the cleanup at the end of the hold takes it along with the record and the
    // directive. A new process comes back by the admission probe, not by this join, and only while the leader's membership does not hold the id
    // Dead: a Dead id is never admitted again (both in DepartedWorkerRejoinTest).
    // Red when: the join is admitted during the hold, or outlives the cleanup and directs the worker again.
    @Test
    void pendingJoinOfAnUnknownToken_isConsumedWhenTheHoldEnds() {
        var w = seeded(1, dead, survivor).record(dead, DepartureState.DEPARTED, 1L, 0L, DepartureCause.WORKER_LEAVE);

        w.h.admissions.remove(dead);
        w.activate().announce(COMMUNITY, survivor, survivor);
        w.h.deliver(new ClusterInput.WorkerJoin(dead, Admission.UNKNOWN));
        w.h.advance(JUST_BEFORE_THE_BOUND_MS);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("not admitted 16 s after the commit")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        assertThat(w.h.model().pendingJoins.containsKey(dead)).as("precondition: the join is pending").isTrue();
        w.h.advance(A_PASS_MS);
        assertThat(w.recordOf(dead).isPresent()).as("the record goes when the hold ends").isFalse();
        assertThat(w.present(new ActivationDirectiveKey(dead))).as("with the directive").isFalse();
        assertThat(w.h.model().pendingJoins.containsKey(dead)).as("and the pending join").isFalse();
    }

    // The control of the test above: the same listing, of a worker known to be the process that left, is evaluated at once.
    // Red when: the hold also keeps out the listed process that left (#4678).
    @Test
    void listingOfTheProcessThatLeft_duringTheHold_isAdmittedAtOnce() {
        var w = seeded(1, dead, survivor).record(dead,
                                                 DepartureState.DEPARTED,
                                                 1L,
                                                 MbWorld.tokenOf(dead),
                                                 DepartureCause.WORKER_LEAVE)
                      .activate()
                      .announce(COMMUNITY, survivor, survivor);

        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("precondition: departed until it is listed")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        w.announce(COMMUNITY, survivor, survivor, dead);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("admitted during the hold")
                  .isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(w.h.warns("worker-readmitted-on-evidence")).as("and reported once").hasSize(1);
    }

    // Red when: the directive of a held worker goes and the record goes with it, because the id's receipt names a core; or the record then stays for
    // ever (#4678).
    @Test
    void directiveRemovedDuringTheHold_underACoreReceipt_recordStandsUntilTheBound() {
        var w = seeded(1, dead, survivor).directive(dead, ActivationDirectiveValue.core());

        w.h.seedQuietly(new DirectiveReceiptKey(dead), DirectiveReceiptValue.directiveReceiptValue(ActivationDirectiveValue.CORE));
        w.activate().announce(COMMUNITY, survivor, survivor, dead);
        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, 10_000L);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("precondition: the departure is recorded")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        w.h.seedRemove(new ActivationDirectiveKey(dead));
        pass(w, 5_000L);
        assertThat(w.recordOf(dead).isPresent()).as("the record stands 15 s after its commit").isTrue();
        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("and goes once the bound has passed").isFalse();
        assertThat(w.present(new DirectiveReceiptKey(dead))).as("with the receipt").isFalse();
    }

    // Red when: the record of a predecessor's departure, landing over a worker this leader has joined, stays (the cores would fall silent towards a
    // running worker), or frees its slot. This admission does not wait for the bound: the worker was never replaced.
    @Test
    void recordOverAJoinedWorker_isRewrittenAtOnce_andFreesNoSlot() {
        var w = seeded(1, dead, survivor);

        w.h.admissions.remove(dead);
        w.activate().announce(COMMUNITY, survivor, survivor, dead);
        w.h.deliver(new ClusterInput.WorkerJoin(dead, Admission.UNKNOWN));
        pass(w, 1_000L, survivor, dead);
        w.h.seed(new NodeDepartureKey(dead), departed(dead, DepartureCause.STALE));
        pass(w, 1_000L, survivor, dead);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("rewritten")
                  .isEqualTo(Option.some(DepartureState.ADMITTED));
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS, survivor, dead);
        assertThat(w.counts(dead)).as("the worker counts").isTrue();
        assertThat(w.present(replacement)).as("its slot was not filled again").isFalse();
    }

    // Red when: an inferred departure holds nothing, or its hold ends before the departure is committed, with or without a removal taking it over.
    @Test
    void departureNotYetCommitted_isHeldPastTheBound_alsoOnceARemovalTakesItOver() {
        var w = world();
        var pastTheBound = later(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        var m = DepartureFlow.infer(w.h.model(), later(w, 0L), dead);

        assertThat(Holds.holds(m, pastTheBound, dead, ORDERS)).as("the inferred departure").isTrue();
        assertThat(Holds.holds(DepartureFlow.onDeparture(m, pastTheBound, dead, DepartureCause.WORKER_LEAVE),
                               later(w, 2 * (JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS)),
                               dead,
                               ORDERS)).as("the removal that took it over")
                  .isTrue();
    }

    // C-4678-J3 am1: row J0 (a join while the departure record is not committed yet) follows the hold like J3.
    // Red when: the hold is asked only after J0, so that a worker whose departure is still being written is admitted by a join that does not show
    // which process it is.
    @Test
    void joinOfAnUnknownToken_beforeTheDepartureCommits_isNotAdmittedDuringTheHold() {
        var w = world();

        w.h.loseKinds = Set.of(SubmitKind.DEPARTURE);
        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        assertThat(w.h.model().departing.containsKey(dead)).as("precondition: the departure is not committed").isTrue();
        w.h.deliver(new ClusterInput.WorkerJoin(dead, Admission.UNKNOWN));
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("no admission is written while the departure is not committed").isFalse();
        assertThat(w.h.model().pendingJoins.containsKey(dead)).as("the join waits").isTrue();
        w.h.loseKinds = Set.of();
        for (var second = 0; second < 90 && w.recordOf(dead).isEmpty(); second++) {
            pass(w, 1_000L);
        }

        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("the departure commits, not an admission")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
        pass(w, 15_000L);
        assertThat(w.recordOf(dead).map(NodeDepartureValue::state)).as("still not admitted 15 s after the commit")
                  .isEqualTo(Option.some(DepartureState.DEPARTED));
    }

    private static Ctx later(MbWorld w, long ms) {
        return new Ctx(w.h.settings, w.h.wallMs + ms, w.h.monoNs + ms * 1_000_000L);
    }

    /// Both kinds of hold at once: `w` has an instance on each of the workers `dying`, and `pending` are cores with an instance each that are
    /// recorded as departed, listed again and did not answer yet (#4509). Every node may host the slice; core-1 and the surviving worker are
    /// free. Core-1 is ready only once the workers are announced: before that their instances are not counted, and it would be given one.
    private MbWorld besidePendingCores(MbWorld w, int instances, List<NodeId> dying, NodeId... pending) {
        var cores = Stream.concat(Stream.of(CORE_1), Stream.of(pending)).collect(Collectors.toSet());
        var workers = Stream.concat(Stream.of(survivor), dying.stream()).toList();
        var ready = Stream.concat(cores.stream(), workers.stream()).collect(Collectors.toSet());

        w.target(ORDERS, instances, "ALL");
        Stream.of(pending).forEach(core -> seedPending(w, core));
        w.seams(seams -> seams.withCountedCores(cores)
                              .withCoreView(Option.some(cores))
                              .withReady(Set.of()))
         .activate()
         .announce(COMMUNITY,
                   survivor,
                   workers.toArray(NodeId[]::new))
         .refreshSeams(seams -> seams.withReady(ready));
        w.h.drain();
        assertThat(pending).as("precondition: their joins are open")
                  .allMatch(core -> Liveness.isPending(w.h.model(),
                                                       core));
        assertThat(goalsOn(w, CORE_1, survivor)).as("precondition: nothing is placed on the free nodes").isZero();

        return w;
    }

    private static void seedPending(MbWorld w, NodeId core) {
        w.record(core,
                 DepartureState.DEPARTED,
                 1L,
                 MbWorld.tokenOf(core),
                 DepartureCause.NODE_REMOVED)
         .admit(core,
                MbWorld.tokenOf(core));
        w.h.seedQuietly(new SliceObservedKey(core, ORDERS),
                        row(SliceObservedState.ACTIVE, 1L, gen(1L), process(MbWorld.tokenOf(core))));
    }

    private static long scaleUpReports(MbWorld w) {
        return w.h.effects(ClusterEffect.Audit.class)
                  .stream()
                  .filter(audit -> audit.action()
                                        .equals("reconciliation-scale-up"))
                  .count();
    }

    // Red when: the scale-up or its report leaves out one of the two holds: the slot of a dead worker or that of a pending core.
    @Test
    void deadWorkerAndPendingCore_bothSlotsAreHeld_andEachEndsWithItsOwnHold() {
        var w = besidePendingCores(seeded(2, dead, survivor), 2, List.of(dead), CORE_2);

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, JUST_BEFORE_THE_BOUND_MS);
        assertThat(goalsOn(w, CORE_1, survivor)).as("both missing instances are held").isZero();
        assertThat(scaleUpReports(w)).as("nothing is adjusted, so nothing is reported").isZero();
        pass(w, PAST_THE_BOUND_MS);
        assertThat(goalsOn(w, CORE_1, survivor)).as("control: the dead worker's slot only").isEqualTo(1L);
        assertThat(scaleUpReports(w)).as("control: that adjustment is reported").isPositive();
        assertThat(w.present(new SliceDesiredKey(CORE_2, ORDERS))).as("core-2 is still pending").isFalse();
        w.h.deliver(new ClusterInput.CoreAnswered(CORE_2,
                                                  MbWorld.tokenOf(CORE_2),
                                                  w.h.model().incarnation(),
                                                  w.h.seams));
        w.h.drain();
        assertThat(w.present(new SliceDesiredKey(CORE_2, ORDERS))).as("control: its instance is kept once it answers")
                  .isTrue();
        assertThat(goalsOn(w, CORE_1, survivor)).as("and no third one is placed").isEqualTo(1L);
    }

    // Red when: the pass goes on to scale up although more is held than is missing: neither kind of hold covers it alone, both exceed it.
    @Test
    void moreSlotsHeldThanMissing_placesNothing() {
        var alsoDead = node("worker-3");
        var workers = seeded(3, dead, alsoDead, survivor).instance(alsoDead,
                                                                   ORDERS,
                                                                   SliceGoal.ACTIVE,
                                                                   SliceObservedState.ACTIVE,
                                                                   gen(1L),
                                                                   MbWorld.tokenOf(alsoDead));
        var w = besidePendingCores(workers, 3, List.of(dead, alsoDead), CORE_2, CORE_3);

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        w.h.deliver(new ClusterInput.WorkerLeave(alsoDead));
        pass(w, JUST_BEFORE_THE_BOUND_MS);
        assertThat(goalsOn(w, CORE_1, survivor)).as("three are missing and four are held").isZero();
        assertThat(scaleUpReports(w)).as("nothing is reported").isZero();
        pass(w, PAST_THE_BOUND_MS);
        assertThat(goalsOn(w, CORE_1, survivor)).as("control: the cores hold two of the three").isEqualTo(1L);
    }

    // Red when: the slot of an id that died as a worker and is listed again as a core is counted by both holds, which leaves another slot empty.
    @Test
    void deadWorkerListedAsACore_holdsOneSlot() {
        var spare = node("worker-3");
        var another = node("worker-4");
        var w = seeded(3, dead, survivor, spare, another).instance(survivor,
                                                                   ORDERS,
                                                                   SliceGoal.ACTIVE,
                                                                   SliceObservedState.ACTIVE,
                                                                   gen(1L),
                                                                   MbWorld.tokenOf(survivor))
                      .seams(seams -> seams.withReady(Set.of(CORE_1, dead, survivor)))
                      .activate()
                      .announce(COMMUNITY, survivor, survivor, dead, spare, another);

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        w.refreshSeams(seams -> seams.withCountedCores(Set.of(CORE_1, dead))
                                     .withCoreView(Option.some(Set.of(CORE_1, dead))));
        w.h.drain();
        assertThat(Liveness.isPending(w.h.model(), dead)).as("precondition: a pending core").isTrue();
        assertThat(Holds.holds(w.h.model(),
                               new Ctx(w.h.settings, w.h.wallMs, w.h.monoNs),
                               dead,
                               ORDERS)).as("precondition: and a held worker")
                  .isTrue();
        assertThat(goalsOn(w, spare, another)).as("precondition: one more is wanted and nobody is ready for it")
                  .isZero();
        w.refreshSeams(seams -> seams.withReady(Set.of(CORE_1, survivor, spare, another)));
        pass(w, A_PASS_MS, survivor, spare, another);
        assertThat(goalsOn(w, spare, another)).as("the slot nobody holds is placed, the held one is not").isEqualTo(1L);
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS, survivor, spare, another);
        assertThat(goalsOn(w, spare, another)).as("the pending core holds its slot after the worker's hold")
                  .isEqualTo(1L);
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

    // Red when: the sweep takes the row of a live worker that has no directive and no record, and a drain of the only host of a slice then
    // finds no host to keep.
    @Test
    void rowOfALiveWorkerWithoutADirective_isNotSwept_untilTheWorkerIsNoLongerAlive() {
        var worker = node("worker-9");
        var observed = new SliceObservedKey(worker, ORDERS);
        var gone = new SliceObservedKey(node("worker-8"), ORDERS);
        var w = MbWorld.worldWithSeedCores(Set.of(CORE_1),
                                           CORE_1)
                       .seams(seams -> seams.withCoreView(Option.some(Set.of(CORE_1)))
                                            .withLocalAlive(Option.some(Set.of(CORE_1, worker))))
                       .activate();

        w.h.seed(observed, row(SliceObservedState.ACTIVE, 1L, gen(1L), process(9L)));
        w.h.seed(gone, row(SliceObservedState.ACTIVE, 1L, gen(1L), process(8L)));
        w.h.advanceBySeconds(6L);
        assertThat(w.present(gone)).as("control: the sweep ran").isFalse();
        assertThat(w.present(observed)).as("the live worker's row stays").isTrue();
        w.refreshSeams(seams -> seams.withLocalAlive(Option.some(Set.of(CORE_1))));
        // A change of the alive view requests no pass: the next one is the 30 s tick's.
        w.h.advanceBySeconds(30L);
        assertThat(w.present(observed)).as("swept once the worker is gone").isFalse();
    }

    // Red when: the sweep takes the topic rows of a live worker that has no directive and no record (its subscribers then get no message), or
    // leaves a topic or slice row behind once the worker is out of the alive view.
    @Test
    void topicAndSliceRowsOfALiveWorkerWithoutADirective_stay_andBothGoOnceItIsNoLongerAlive() {
        var worker = node("worker-9");
        var gone = node("worker-8");
        var observed = new SliceObservedKey(worker, ORDERS);
        var w = MbWorld.worldWithSeedCores(Set.of(CORE_1),
                                           CORE_1)
                       .seams(seams -> seams.withCoreView(Option.some(Set.of(CORE_1)))
                                            .withLocalAlive(Option.some(Set.of(CORE_1, worker))))
                       .activate();

        w.h.seed(observed, row(SliceObservedState.ACTIVE, 1L, gen(1L), process(9L)));
        seedTopicRows(w, worker);
        seedTopicRows(w, gone);
        w.h.advanceBySeconds(6L);
        assertThat(topicRowsPresent(w, gone)).as("control: the sweep ran").containsExactly(false, false);
        assertThat(topicRowsPresent(w, worker)).as("the live worker's subscription and publisher rows stay")
                  .containsExactly(true, true);
        assertThat(w.present(observed)).as("and its slice row").isTrue();
        w.refreshSeams(seams -> seams.withLocalAlive(Option.some(Set.of(CORE_1))));
        // No leader change and no pass requested: the 30 s tick's pass removes them.
        w.h.advanceBySeconds(30L);
        assertThat(topicRowsPresent(w, worker)).as("the topic rows go once the worker is gone")
                  .containsExactly(false, false);
        assertThat(w.present(observed)).as("and the slice row").isFalse();
    }

    private static void seedTopicRows(MbWorld w, NodeId node) {
        w.h.seed(subscriptionOf(node), TopicSubscriptionValue.topicSubscriptionValue(node, TopicTier.ANY));
        w.h.seed(publisherOf(node), TopicPublisherValue.topicPublisherValue(node, TopicTier.EPHEMERAL));
    }

    private static List<Boolean> topicRowsPresent(MbWorld w, NodeId node) {
        return List.of(w.present(subscriptionOf(node)), w.present(publisherOf(node)));
    }

    private static TopicSubscriptionKey subscriptionOf(NodeId node) {
        return TopicSubscriptionKey.topicSubscriptionKey(ORDERS_TOPIC, ORDERS, ON_ORDER, node);
    }

    private static TopicPublisherKey publisherOf(NodeId node) {
        return TopicPublisherKey.topicPublisherKey(ORDERS_TOPIC, ORDERS, node);
    }
}
