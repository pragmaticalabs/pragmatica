package org.pragmatica.statemachine;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.statemachine.Transition.transition;
import static org.pragmatica.statemachine.Transition.transitionGuarded;

/// Audit ruling T1 for the table-driven [StateMachine]: an instance changes only by compare-and-swap from the
/// [StateInfo] the step read; a lost swap fails the step with a typed cause and records nothing; `create` is
/// `putIfAbsent`; a transition is the first `(from, event)` candidate whose guard holds, none holding = `EventNotHandled`.
///
/// Each input is a pair:
/// - an ENABLED tripwire that asserts today's (defective) behaviour, whose failure message names the twin to enable;
/// - the real assertion beside it, `@Disabled("T1 lane B")` until lane B's fix lands.
///
/// Interleavings are forced, never timed. A send race gates each transition action on a [Promise] the test resolves, so
/// both steps have read the instance before either writes. The create race has no user code between its read and its
/// write, so it swaps in an `instances` map whose `get` holds both absent-readers at a barrier (reflection: the seam
/// proposed to lane B is a package-private factory taking the map). Every wait is bounded by [#BOUND_SECONDS], which
/// turns a wrong interleaving into a failure rather than a hang; no outcome depends on it.
class StateMachineRaceTest {
    private static final String ENABLE = "ENABLE the @Disabled twin %s and DELETE this tripwire when the T1 fix lands (lane B, branch audit/statemachine-cas).";
    private static final String ID = "order-1";
    private static final long BOUND_SECONDS = 10;

    enum State {CREATED, PAID, SHIPPED, CANCELLED}

    enum Event {PAY, CANCEL}

    // -- (a) two-thread send race on one instance ------------------------------------------------------------------------------------

    @Test
    void tripwire_sendRace_bothSendsSucceedAndTheLaterWriteWins() throws Exception {
        var race = sendRace();

        assertThat(race.cancel().isSuccess()).as(ENABLE.formatted("sendRace_loserFailsTyped_winnerRecordedOnce")).isTrue();
        assertThat(race.last().map(StateInfo::currentState)).as(ENABLE.formatted("sendRace_loserFailsTyped_winnerRecordedOnce"))
                                                            .isEqualTo(Option.some(State.CANCELLED));
    }

    @Disabled("T1 lane B")
    @Test
    void sendRace_loserFailsTyped_winnerRecordedOnce() throws Exception {
        var race = sendRace();

        assertThat(race.pay().map(StateInfo::currentState)).as("the first swap wins").isEqualTo(Result.success(State.PAID));
        assertThat(race.cancel().isFailure()).as("the second swap read a stale StateInfo, so its step fails").isTrue();
        race.cancel().onFailure(cause -> assertThat(cause).as("the loser's cause is typed").isInstanceOf(StateMachineError.class));
        assertThat(race.last().map(StateInfo::currentState)).as("the loser records nothing").isEqualTo(Option.some(State.PAID));
        assertThat(race.last().map(StateInfo::transitionCount)).as("exactly one transition is recorded").isEqualTo(Option.some(1L));
    }

    // -- (b) send vs delete ----------------------------------------------------------------------------------------------------------

    @Test
    void tripwire_sendDuringDelete_resurrectsTheInstance() throws Exception {
        var outcome = sendDuringDelete();

        assertThat(outcome.deleted()).as("precondition: delete removed the instance").isTrue();
        assertThat(outcome.send().isSuccess()).as(ENABLE.formatted("sendDuringDelete_failsTyped_noResurrection")).isTrue();
        assertThat(outcome.existsAfter()).as(ENABLE.formatted("sendDuringDelete_failsTyped_noResurrection")).isTrue();
    }

    @Disabled("T1 lane B")
    @Test
    void sendDuringDelete_failsTyped_noResurrection() throws Exception {
        var outcome = sendDuringDelete();

        assertThat(outcome.deleted()).as("precondition: delete removed the instance").isTrue();
        assertThat(outcome.send().isFailure()).as("the swap finds the instance gone, so the send fails").isTrue();
        outcome.send().onFailure(cause -> assertThat(cause).as("the cause is typed").isInstanceOf(StateMachineError.class));
        assertThat(outcome.existsAfter()).as("no resurrection").isFalse();
        assertThat(outcome.last()).as("no transition recorded after the delete").isEqualTo(Option.none());
    }

    // -- (b') send vs reset: the same lost update, through reset (defect 2) -----------------------------------------------------------

    @Test
    void tripwire_sendDuringReset_overwritesTheReset() throws Exception {
        var outcome = sendDuringReset();

        assertThat(outcome.send().isSuccess()).as(ENABLE.formatted("sendDuringReset_failsTyped_resetStands")).isTrue();
        assertThat(outcome.last().map(StateInfo::currentState)).as(ENABLE.formatted("sendDuringReset_failsTyped_resetStands"))
                                                               .isEqualTo(Option.some(State.PAID));
    }

    @Disabled("T1 lane B")
    @Test
    void sendDuringReset_failsTyped_resetStands() throws Exception {
        var outcome = sendDuringReset();

        assertThat(outcome.send().isFailure()).as("the send read the pre-reset StateInfo, so its swap is lost").isTrue();
        outcome.send().onFailure(cause -> assertThat(cause).as("the cause is typed").isInstanceOf(StateMachineError.class));
        assertThat(outcome.last().map(StateInfo::currentState)).as("the reset stands").isEqualTo(Option.some(State.CREATED));
        assertThat(outcome.last().map(StateInfo::transitionCount)).as("the reset stands").isEqualTo(Option.some(0L));
    }

    // -- (c) two concurrent creates on one id ----------------------------------------------------------------------------------------

    @Test
    void tripwire_createRace_bothCreatesSucceed() throws Exception {
        var creates = createRace();

        assertThat(creates).as(ENABLE.formatted("createRace_exactlyOneSucceeds")).allMatch(Result::isSuccess);
    }

    @Disabled("T1 lane B")
    @Test
    void createRace_exactlyOneSucceeds() throws Exception {
        var creates = createRace();

        assertThat(creates).as("create is putIfAbsent: exactly one wins").filteredOn(Result::isSuccess).hasSize(1);
        creates.stream()
               .filter(Result::isFailure)
               .forEach(loser -> loser.onFailure(cause -> assertThat(cause).as("the loser sees the winner")
                                                                           .isInstanceOf(StateMachineError.AlreadyStarted.class)));
    }

    // -- (d) two guarded candidates on one (from, event) -----------------------------------------------------------------------------

    @Test
    void tripwire_guardedCandidates_firstFalseSecondTrue_isVetoed() {
        var result = payWithGuards(false, true);

        assertThat(result.isFailure()).as(ENABLE.formatted("guardedCandidates_firstFalseSecondTrue_takesSecond")).isTrue();
        result.onFailure(cause -> assertThat(cause).as(ENABLE.formatted("guardedCandidates_firstFalseSecondTrue_takesSecond"))
                                                   .isInstanceOf(StateMachineError.InvalidTransition.class));
    }

    @Disabled("T1 lane B")
    @Test
    void guardedCandidates_firstFalseSecondTrue_takesSecond() {
        assertThat(payWithGuards(false, true).map(StateInfo::currentState)).as("the first candidate whose guard holds")
                                                                          .isEqualTo(Result.success(State.SHIPPED));
    }

    @Test
    void tripwire_guardedCandidates_bothFalse_isInvalidTransition() {
        var result = payWithGuards(false, false);

        assertThat(result.isFailure()).as(ENABLE.formatted("guardedCandidates_bothFalse_isEventNotHandled")).isTrue();
        result.onFailure(cause -> assertThat(cause).as(ENABLE.formatted("guardedCandidates_bothFalse_isEventNotHandled"))
                                                   .isInstanceOf(StateMachineError.InvalidTransition.class));
    }

    @Disabled("T1 lane B")
    @Test
    void guardedCandidates_bothFalse_isEventNotHandled() {
        var result = payWithGuards(false, false);

        assertThat(result.isFailure()).as("no candidate's guard holds").isTrue();
        result.onFailure(cause -> assertThat(cause).as("none holding = EventNotHandled").isInstanceOf(StateMachineError.EventNotHandled.class));
    }

    /// Passes today and after the fix: pins "FIRST candidate whose guard holds" against a chooser that picks any other.
    @Test
    void guardedCandidates_bothTrue_takesFirst() {
        assertThat(payWithGuards(true, true).map(StateInfo::currentState)).as("candidates are tried in declaration order")
                                                                         .isEqualTo(Result.success(State.PAID));
    }

    // -- scenarios -------------------------------------------------------------------------------------------------------------------

    private record SendRace(Result<StateInfo<State>> pay, Result<StateInfo<State>> cancel, Option<StateInfo<State>> last) {
        static SendRace sendRace(Result<StateInfo<State>> pay, Result<StateInfo<State>> cancel, Option<StateInfo<State>> last) {
            return new SendRace(pay, cancel, last);
        }
    }

    /// PAY and CANCEL are sent from two threads; both read CREATED and enter their gated actions before either writes.
    /// PAY is released and completes first, then CANCEL.
    private static SendRace sendRace() throws Exception {
        var pay = Gate.gate();
        var cancel = Gate.gate();
        var machine = gatedMachine(pay, cancel);

        assertThat(machine.create(ID, "user").await().isSuccess()).as("precondition: created").isTrue();

        try (var threads = Executors.newFixedThreadPool(2)) {
            var paySend = threads.submit(() -> machine.send(ID, Event.PAY));
            var cancelSend = threads.submit(() -> machine.send(ID, Event.CANCEL));

            assertThat(pay.awaitEntered()).as("precondition: PAY read CREATED and entered its action").isTrue();
            assertThat(cancel.awaitEntered()).as("precondition: CANCEL read CREATED and entered its action").isTrue();

            pay.open();
            var payResult = paySend.get(BOUND_SECONDS, SECONDS).await();
            cancel.open();
            var cancelResult = cancelSend.get(BOUND_SECONDS, SECONDS).await();

            return SendRace.sendRace(payResult, cancelResult, current(machine));
        }
    }

    private record SendDuring(boolean deleted, Result<StateInfo<State>> send, boolean existsAfter, Option<StateInfo<State>> last) {
        static SendDuring sendDuring(boolean deleted, Result<StateInfo<State>> send, boolean existsAfter, Option<StateInfo<State>> last) {
            return new SendDuring(deleted, send, existsAfter, last);
        }
    }

    /// PAY reads CREATED and parks in its action; the instance is deleted; then PAY is released.
    private static SendDuring sendDuringDelete() throws Exception {
        var pay = Gate.gate();
        var machine = gatedMachine(pay, Gate.gate());

        assertThat(machine.create(ID, "user").await().isSuccess()).as("precondition: created").isTrue();

        var send = machine.send(ID, Event.PAY);

        assertThat(pay.awaitEntered()).as("precondition: PAY read CREATED and entered its action").isTrue();

        var deleted = machine.delete(ID).await().unwrap();

        pay.open();

        var sendResult = send.await();

        return SendDuring.sendDuring(deleted, sendResult, machine.exists(ID).await().unwrap(), current(machine));
    }

    /// PAY reads CREATED and parks in its action; the instance is reset; then PAY is released.
    private static SendDuring sendDuringReset() throws Exception {
        var pay = Gate.gate();
        var machine = gatedMachine(pay, Gate.gate());

        assertThat(machine.create(ID, "user").await().isSuccess()).as("precondition: created").isTrue();

        var send = machine.send(ID, Event.PAY);

        assertThat(pay.awaitEntered()).as("precondition: PAY read CREATED and entered its action").isTrue();
        assertThat(machine.reset(ID).await().isSuccess()).as("precondition: reset").isTrue();

        pay.open();

        var sendResult = send.await();

        return SendDuring.sendDuring(false, sendResult, machine.exists(ID).await().unwrap(), current(machine));
    }

    /// Two threads create the same id; both read it absent (held at a barrier) before either writes.
    private static List<Result<StateInfo<State>>> createRace() throws Exception {
        var machine = InMemoryStateMachine.inMemoryStateMachine(definition(gatelessPay()));

        installInstances(machine, BarrierOnAbsentRead.barrierOnAbsentRead(2));

        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> machine.create(ID, "first").await());
            var second = threads.submit(() -> machine.create(ID, "second").await());

            return List.of(first.get(BOUND_SECONDS, SECONDS), second.get(BOUND_SECONDS, SECONDS));
        }
    }

    /// CREATED --PAY--> PAID guarded by `first`, then CREATED --PAY--> SHIPPED guarded by `second`, in that order.
    private static Result<StateInfo<State>> payWithGuards(boolean first, boolean second) {
        var machine = StateMachine.stateMachine(definition(transitionGuarded(State.CREATED, Event.PAY, State.PAID, _ -> first),
                                                           transitionGuarded(State.CREATED, Event.PAY, State.SHIPPED, _ -> second)));

        return machine.create(ID, "user")
                      .flatMap(_ -> machine.send(ID, Event.PAY))
                      .await();
    }

    // -- fixtures --------------------------------------------------------------------------------------------------------------------

    private static StateMachine<State, Event, String> gatedMachine(Gate pay, Gate cancel) {
        return StateMachine.stateMachine(definition(transition(State.CREATED, Event.PAY, State.PAID, pay::enter),
                                                    transition(State.CREATED, Event.CANCEL, State.CANCELLED, cancel::enter)));
    }

    private static Transition<State, Event, String> gatelessPay() {
        return transition(State.CREATED, Event.PAY, State.PAID);
    }

    @SafeVarargs
    private static StateMachineDefinition<State, Event, String> definition(Transition<State, Event, String>... transitions) {
        var builder = StateMachineDefinition.<State, Event, String>builder("t1-race").initialState(State.CREATED);

        List.of(transitions).forEach(builder::transition);

        return builder.build().unwrap();
    }

    private static Option<StateInfo<State>> current(StateMachine<State, Event, String> machine) {
        return machine.getState(ID).await().unwrap();
    }

    /// A transition action that signals entry, then completes only when the test opens it.
    private record Gate(CountDownLatch entered, Promise<Unit> release) {
        static Gate gate() {
            return new Gate(new CountDownLatch(1), Promise.promise());
        }

        Promise<Unit> enter(TransitionContext<State, Event, String> context) {
            entered.countDown();
            return release;
        }

        boolean awaitEntered() throws InterruptedException {
            return entered.await(BOUND_SECONDS, SECONDS);
        }

        void open() {
            release.succeed(unit());
        }
    }

    /// The `instances` map for the create race: the first `parties` reads that find their key absent wait at a barrier,
    /// so every check-then-act reader has seen "absent" before any of them writes. A `putIfAbsent`-based create never
    /// calls `get` on an absent key and is unaffected; reads after the race find the key present and never wait.
    @SuppressWarnings("serial")
    private static final class BarrierOnAbsentRead extends ConcurrentHashMap<Object, Object> {
        private final CyclicBarrier readers;
        private final AtomicInteger armed;

        private BarrierOnAbsentRead(int parties) {
            this.readers = new CyclicBarrier(parties);
            this.armed = new AtomicInteger(parties);
        }

        static BarrierOnAbsentRead barrierOnAbsentRead(int parties) {
            return new BarrierOnAbsentRead(parties);
        }

        @Override
        @NullReturn
        public Object get(Object key) {
            var value = super.get(key);

            if (value == null && armed.getAndDecrement() > 0) {
                awaitPeers();
            }
            return value;
        }

        private void awaitPeers() {
            try {
                readers.await(BOUND_SECONDS, SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("create race precondition: every create must read the id absent before any writes", e);
            }
        }
    }

    /// Reflection stands in for the seam proposed to lane B (a package-private factory that takes the map); main code is untouched.
    private static void installInstances(InMemoryStateMachine<?, ?, ?> machine, ConcurrentHashMap<Object, Object> map) throws Exception {
        var field = InMemoryStateMachine.class.getDeclaredField("instances");

        field.setAccessible(true);
        field.set(machine, map);
    }
}
