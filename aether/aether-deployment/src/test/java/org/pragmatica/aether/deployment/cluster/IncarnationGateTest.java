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

    /// 3.6 "join after issue", second case: N's departure was learned (forget) before the join: no count.
    @Test
    void joinAfterForget_isNotCounted() {
        gate.decide(NODE, Option.none()).issue(this::answered).await();

        gate.forget(NODE);
        gate.bump(NODE);

        assertThat(total(IncarnationGate.JOIN_AFTER_ISSUE_TOTAL)).isZero();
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
}
