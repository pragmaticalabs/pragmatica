// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4284 P1b: the incarnation gate at unit level (design-4226 2.1 I-T, 2.3 the in-flight event, 3.6 rows "join after issue" and "gate hold").
@Timeout(30)
class IncarnationGateTest {
    private static final NodeId NODE = new NodeId("node-1");
    private static final NodeId OTHER = new NodeId("node-2");
    private static final long HOLD_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final TimeSpan RACE_WINDOW = TimeSpan.timeSpan(300).millis();
    private static final TimeSpan BOUND = TimeSpan.timeSpan(5).seconds();

    private record Sample(String name, double value) {}

    private final AtomicLong clock = new AtomicLong(1_000_000_000L);
    private final List<Sample> samples = new CopyOnWriteArrayList<>();
    private final List<OperatorWarning> raised = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final OperatorWarningSink sink = OperatorWarningSink.handingOffTo(raised::add);
    private final IncarnationGate gate = IncarnationGate.incarnationGate(clock::get,
                                                                         (name, value) -> samples.add(new Sample(name, value)),
                                                                         () -> sink);

    private Promise<Unit> answered() {
        calls.incrementAndGet();
        return Promise.unitPromise();
    }

    /// The provider double of the gate-hold row: its terminate blocks 200 ms (on the gate's clock) before it returns its promise.
    private Promise<Unit> blockingFor200ms() {
        calls.incrementAndGet();
        clock.addAndGet(HOLD_NANOS);
        return Promise.unitPromise();
    }

    /// One mutator of the gate run on its own thread from inside `issue`: `entered` resolves just before it is called, `done` once it returned.
    private final class Racer {
        private final Runnable mutator;
        private final Promise<Unit> entered = Promise.promise();
        private final Promise<Unit> done = Promise.promise();
        private boolean ranInsideIssue;

        private Racer(Runnable mutator) {
            this.mutator = mutator;
        }

        private void run() {
            entered.succeed(Unit.unit());
            mutator.run();
            done.succeed(Unit.unit());
        }

        /// The provider call of the race: starts the mutator, gives it the race window to finish, then returns the unanswered `pending`.
        private Promise<Unit> call(Promise<Unit> pending) {
            Thread.ofPlatform().daemon().start(this::run);
            assertThat(entered.await(BOUND).isSuccess()).as("control: the mutator's thread runs").isTrue();
            ranInsideIssue = done.await(RACE_WINDOW).isSuccess();
            return pending;
        }

        /// Issues `NODE`'s ticket with this race as its call: the mutator waits for the monitor and completes once `issue` returned.
        private void assertWaitsForIssue(Promise<Unit> pending) {
            gate.decide(NODE, Option.none()).issue(() -> call(pending));

            assertThat(ranInsideIssue).as("I-T: the mutator ran while issue was inside the provider call").isFalse();
            assertThat(done.await(BOUND).isSuccess()).as("the mutator completes once issue returned").isTrue();
        }
    }

    private double total(String name) {
        return samples.stream().filter(sample -> sample.name().equals(name)).mapToDouble(Sample::value).sum();
    }

    private List<Sample> named(String name) {
        return samples.stream().filter(sample -> sample.name().equals(name)).toList();
    }

    private List<OperatorWarning> inFlightRejoins(NodeId node) {
        return raised.stream()
                     .filter(warning -> warning.code() == OperatorWarningCode.TERMINATE_IN_FLIGHT_REJOIN && warning.subject().equals(node.id()))
                     .toList();
    }

    /// The sink hands warnings off in order on its own thread: a later in-flight rejoin of `OTHER` that arrived proves every earlier warning
    /// arrived too, so an absence asserted after it is not a race.
    private void awaitSentinel() {
        gate.decide(OTHER, Option.none()).issue(Promise::promise);
        gate.bump(OTHER);
        pollUntil(() -> inFlightRejoins(OTHER).size(), size -> size == 1, Duration.ofSeconds(5));
    }

    @Test
    void currentTicket_isIssued_andCallsTheProviderOnce() {
        var ticket = gate.decide(NODE, Option.none());

        assertThat(ticket.issue(this::answered).await().isSuccess()).isTrue();
        assertThat(calls.get()).as("control: a current ticket reaches the provider").isEqualTo(1);
    }

    @Test
    void staleTenure_isRefusedWithTenureReplaced_andNoCall() {
        var ticket = gate.decide(NODE, Option.none());

        gate.endTenure();
        var result = ticket.issue(this::answered).await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationGate.Refusal.TenureReplaced.class));
        assertThat(calls.get()).isZero();
    }

    @Test
    void ticketOfAnEarlierActivation_isRefusedWithTenureReplaced_andNoCall() {
        var ticket = gate.decide(NODE, Option.none());

        gate.clear();
        var result = ticket.issue(this::answered).await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationGate.Refusal.TenureReplaced.class));
        assertThat(calls.get()).isZero();
    }

    @Test
    void bumpedIncarnation_isRefusedWithRejoined_andNoCall() {
        var ticket = gate.decide(NODE, Option.none());

        gate.bump(NODE);
        var result = ticket.issue(this::answered).await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationGate.Refusal.Rejoined.class));
        assertThat(calls.get()).isZero();
    }

    @Test
    void baselineTicket_ofABumpedNode_isRefusedWithRejoined() {
        gate.bump(NODE);
        var result = gate.baseline(NODE, Option.none()).issue(this::answered).await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationGate.Refusal.Rejoined.class));
        assertThat(calls.get()).isZero();
    }

    /// 3.6 "join after issue", first case: the ticket of N was issued and answered, then N joins again: one count.
    @Test
    void joinAfterIssue_isCountedOnce() {
        gate.decide(NODE, Option.none()).issue(this::answered).await();

        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isEqualTo(1.0);
    }

    /// C-4305-P1B Q2: the metric counts every terminate that answered, success or failure: a call that answered with a timeout still raced the
    /// join, and the provider may have stopped the instance.
    @Test
    void joinAfterATerminateThatAnsweredWithATimeout_isCountedOnce() {
        var timeout = new CoreError.Timeout("provider terminate timed out");
        var result = gate.decide(NODE, Option.none()).issue(timeout::promise).await(BOUND);

        assertThat(result.isFailure()).as("control: the terminate answered with a failure").isTrue();
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isEqualTo(1.0);
    }

    /// C-4305-P1B Q2, the exclusion: a call the gate refused never reached the provider, so a later join is no join after issue.
    @Test
    void joinAfterARefusedTerminate_isNotCounted() {
        var ticket = gate.decide(NODE, Option.none());

        gate.bump(NODE);
        assertThat(ticket.issue(this::answered).await(BOUND).isFailure()).as("control: the gate refused the call").isTrue();
        gate.bump(NODE);

        assertThat(calls.get()).isZero();
        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// 3.6 "join after issue", second case: N's departure was learned (forget) before the join: no count.
    @Test
    void joinAfterForget_isNotCounted() {
        gate.decide(NODE, Option.none()).issue(this::answered).await();

        gate.forget(NODE);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// Design 5 "answered in this tenure": a call issued before the tenure ended that answers after it is not kept, so a later join is no join
    /// after issue.
    @Test
    void joinAfterATerminateThatAnsweredAfterItsTenureEnded_isNotCounted() {
        var pending = Promise.<Unit>promise();
        var issued = gate.decide(NODE, Option.none()).issue(() -> pending);

        gate.endTenure();
        pending.succeed(Unit.unit());

        assertThat(issued.await(BOUND).isSuccess()).as("control: the call was issued and answered").isTrue();
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// #4284: the departure is newer than the call, so the late answer is of the departed node: a later join is a new node.
    @Test
    void joinAfterALateAnswer_ofACallIssuedBeforeTheDeparture_isNotCounted() {
        var late = Promise.<Unit>promise();
        var issued = issuePending(late);

        gate.forget(NODE);
        answer(late, issued);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// #4284: the departure is older than the call (NodeRemoved, then the reap), so the answer counts.
    @Test
    void joinAfterACallIssuedAfterTheDeparture_isCountedOnce() {
        var pending = Promise.<Unit>promise();

        gate.forget(NODE);
        answer(pending, issuePending(pending));
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isEqualTo(1.0);
    }

    /// #4284: two calls in flight across the departure: the answer of the one issued before it adds nothing while the other is still pending.
    @Test
    void joinAfterTheOlderOfTwoCallsAnswered_isNotCounted() {
        var older = Promise.<Unit>promise();
        var issuedOlder = issuePending(older);

        gate.forget(NODE);
        issuePending(Promise.promise());
        answer(older, issuedOlder);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// #4284: the same two calls, both answered: the one issued after the departure counts.
    @Test
    void joinAfterBothCallsAcrossADepartureAnswered_isCountedOnce() {
        var older = Promise.<Unit>promise();
        var newer = Promise.<Unit>promise();
        var issuedOlder = issuePending(older);

        gate.forget(NODE);
        var issuedNewer = issuePending(newer);
        answer(older, issuedOlder);
        answer(newer, issuedNewer);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isEqualTo(1.0);
    }

    /// #4284: both calls are older than the departure: the first answer must not use the departure up for the second.
    @Test
    void joinAfterTwoCallsIssuedBeforeTheDepartureAnswered_isNotCounted() {
        var first = Promise.<Unit>promise();
        var second = Promise.<Unit>promise();
        var issuedFirst = issuePending(first);
        var issuedSecond = issuePending(second);

        gate.forget(NODE);
        answer(first, issuedFirst);
        answer(second, issuedSecond);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// #4284: a join between the departure and the late answer does not make the departure older than the call.
    @Test
    void joinAfterALateAnswer_withADepartureAndAJoinInBetween_isNotCounted() {
        var late = Promise.<Unit>promise();
        var issued = issuePending(late);

        gate.forget(NODE);
        gate.bump(NODE);
        answer(late, issued);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
    }

    /// #4284: with no departure learned, a join while the call is in flight leaves its answer counting for the next join.
    @Test
    void joinAfterAnAnswer_withOnlyAJoinInBetween_isCountedOnce() {
        var pending = Promise.<Unit>promise();
        var issued = issuePending(pending);

        gate.bump(NODE);
        answer(pending, issued);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isEqualTo(1.0);
    }

    @Test
    void clearBetweenIssueAndAnswer_dropsTheOldCall_andKeepsTheNewTenuresCall() {
        assertOnlyTheNewTenuresCallCounts(gate::clear);
    }

    @Test
    void endTenureBetweenIssueAndAnswer_dropsTheOldCall_andKeepsTheNewTenuresCall() {
        assertOnlyTheNewTenuresCallCounts(gate::endTenure);
    }

    /// #4284: a call and a departure of the old tenure decide nothing about a call of the new one, which answers while the old is still counted
    /// as in flight or after it.
    private void assertOnlyTheNewTenuresCallCounts(Runnable tenureChange) {
        var old = Promise.<Unit>promise();
        var current = Promise.<Unit>promise();
        var issuedOld = issuePending(old);

        gate.forget(NODE);
        tenureChange.run();
        var issuedCurrent = issuePending(current);
        answer(old, issuedOld);
        gate.bump(NODE);
        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).as("the old tenure's answer").isZero();

        answer(current, issuedCurrent);
        gate.bump(NODE);
        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).as("the new tenure's answer").isEqualTo(1.0);
    }

    /// #4284: the departure is remembered only while a call of the node is in flight.
    @Test
    void departure_isRememberedOnlyWhileACallIsInFlight() {
        var first = Promise.<Unit>promise();
        var second = Promise.<Unit>promise();

        gate.forget(NODE);
        assertThat(gate.departuresOf(NODE)).as("no call in flight").isZero();

        var issuedFirst = issuePending(first);
        var issuedSecond = issuePending(second);
        gate.forget(NODE);
        answer(first, issuedFirst);
        assertThat(gate.departuresOf(NODE)).as("one call still in flight").isEqualTo(1);

        answer(second, issuedSecond);
        assertThat(gate.departuresOf(NODE)).as("the last call answered").isZero();
    }

    private Promise<Unit> issuePending(Promise<Unit> pending) {
        return gate.decide(NODE, Option.none()).issue(() -> pending);
    }

    private static void answer(Promise<Unit> pending, Promise<Unit> issued) {
        pending.succeed(Unit.unit());
        assertThat(issued.await(BOUND).isSuccess()).as("control: the call was issued and answered").isTrue();
    }

    /// 3.6 "gate hold": the synchronous part of the provider call is timed inside the monitor.
    @Test
    void gateHold_recordsOneSampleCoveringTheBlockingCall() {
        gate.decide(NODE, Option.none()).issue(this::blockingFor200ms).await();

        assertThat(named(IncarnationGate.GATE_HOLD_SECONDS)).hasSize(1);
        assertThat(named(IncarnationGate.GATE_HOLD_SECONDS).getFirst().value()).isGreaterThanOrEqualTo(0.2);
    }

    /// 2.3: a bump of N between `issue` and the call's answer raises one `terminate-in-flight-rejoin`; once answered, a bump raises none.
    @Test
    void bumpWhileTheCallIsInFlight_raisesOneInFlightRejoin() {
        var pending = Promise.<Unit>promise();
        var issued = gate.decide(NODE, Option.none()).issue(() -> pending);

        gate.bump(NODE);
        pollUntil(() -> inFlightRejoins(NODE).size(), size -> size >= 1, Duration.ofSeconds(5));

        pending.succeed(Unit.unit());
        issued.await();
        gate.bump(NODE);
        awaitSentinel();

        assertThat(inFlightRejoins(NODE)).as("one event while in flight; answered, no longer in flight").hasSize(1);
    }

    @Test
    void bumpWithNothingInFlight_raisesNoInFlightRejoin() {
        var ticket = gate.decide(NODE, Option.none());

        gate.bump(NODE);
        ticket.issue(this::answered).await();
        gate.bump(NODE);
        awaitSentinel();

        assertThat(inFlightRejoins(NODE)).isEmpty();
    }

    /// I-T race: a join on another thread while `issue` is inside the provider call waits for the monitor; it then finds the call unanswered
    /// and raises the in-flight event. Red when `bump` does not take the monitor.
    @Test
    void bumpDuringTheProviderCall_waitsForIssue_thenRaisesTheInFlightRejoin() {
        var pending = Promise.<Unit>promise();

        new Racer(() -> gate.bump(NODE)).assertWaitsForIssue(pending);
        pollUntil(() -> inFlightRejoins(NODE).size(), size -> size == 1, Duration.ofSeconds(5));

        pending.succeed(Unit.unit());
    }

    /// I-T race, a new activation: `clear` waits for the monitor, then replaces the tenure.
    @Test
    void clearDuringTheProviderCall_waitsForIssue_thenReplacesTheTenure() {
        var ticket = gate.decide(NODE, Option.none());

        new Racer(gate::clear).assertWaitsForIssue(Promise.promise());

        assertRefusedByTenure(ticket);
    }

    /// I-T race, a deactivation: `endTenure` waits for the monitor, then replaces the tenure.
    @Test
    void endTenureDuringTheProviderCall_waitsForIssue_thenReplacesTheTenure() {
        var ticket = gate.decide(NODE, Option.none());

        new Racer(gate::endTenure).assertWaitsForIssue(Promise.promise());

        assertRefusedByTenure(ticket);
    }

    private void assertRefusedByTenure(ReapTicket ticket) {
        var result = ticket.issue(this::answered).await(BOUND);

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationGate.Refusal.TenureReplaced.class));
        assertThat(calls.get()).isZero();
    }
}
