// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P11a G37 (lane-2 survivors d01, d04): the guards of [DrainSink#acknowledging], the sink every writer of a ledger-backed DRAIN passes
/// through. A gate holding the owner monitor is refused with [FenceFailure.CalledUnderOwnerMonitor] before the ACCEPT is submitted; a gate that
/// does not own the target gives [FenceFailure.AttemptCancelled] and never submits the ACCEPT or calls the FSM; the FSM is called only once the
/// ACCEPT is committed. Each pin is red when its guard is replaced: the monitor check ignored (d01), the cancelled attempt answered success (d04).
@Timeout(20)
class DrainSinkAcknowledgingTest {
    private static final NodeId TARGET = new NodeId("drained-node");
    private static final TimeSpan BOUND = TimeSpan.timeSpan(10).seconds();

    private final List<NodeId> accepts = new ArrayList<>();
    private final List<NodeId> fsmCalls = new ArrayList<>();

    private static final class ScriptedGate implements DrainGate {
        private final boolean monitorHeld;
        private final boolean owned;
        final AtomicInteger runIfOwnedCalls = new AtomicInteger();

        ScriptedGate(boolean monitorHeld, boolean owned) {
            this.monitorHeld = monitorHeld;
            this.owned = owned;
        }

        @Override
        public AcceptId attempt() {
            return AcceptId.acceptId(new UUID(0L, 0L));
        }

        @Override
        public boolean runIfOwned(Runnable write) {
            runIfOwnedCalls.incrementAndGet();
            if (owned) {
                write.run();
            }
            return owned;
        }

        @Override
        public boolean ownerMonitorHeld() {
            return monitorHeld;
        }
    }

    private DrainSink committedAccept() {
        return DrainSink.acknowledging((target, _) -> {
                                           accepts.add(target);
                                           return Promise.unitPromise();
                                       },
                                       fsmCalls::add);
    }

    @Test
    void d01_request_gateHoldingOwnerMonitor_failsWithCalledUnderOwnerMonitorAndSubmitsNoAccept() {
        var gate = new ScriptedGate(true, true);

        var outcome = committedAccept().request(TARGET, gate).await(BOUND);

        assertThat(outcome.isFailure()).as("d01: a request made under the owner monitor is refused").isTrue();
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.CalledUnderOwnerMonitor.calledUnderOwnerMonitor(TARGET)));
        assertThat(gate.runIfOwnedCalls).as("d01: the gate is never asked").hasValue(0);
        assertThat(accepts).as("d01: no ACCEPT is submitted").isEmpty();
        assertThat(fsmCalls).as("d01: the FSM is not called").isEmpty();
    }

    @Test
    void d04_request_gateNotOwning_failsWithAttemptCancelledAndSubmitsNoAcceptAndCallsNoFsm() {
        var gate = new ScriptedGate(false, false);

        var outcome = committedAccept().request(TARGET, gate).await(BOUND);

        assertThat(outcome.isFailure()).as("d04: a cancelled attempt does not answer success").isTrue();
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.AttemptCancelled.attemptCancelled()));
        assertThat(accepts).as("d04: no ACCEPT is submitted").isEmpty();
        assertThat(fsmCalls).as("d04: the FSM is not called").isEmpty();
    }

    @Test
    void request_committedAccept_callsTheFsmOnceAfterTheAccept() {
        var outcome = committedAccept().request(TARGET, DrainGate.always()).await(BOUND);

        assertThat(outcome.isSuccess()).isTrue();
        assertThat(accepts).containsExactly(TARGET);
        assertThat(fsmCalls).containsExactly(TARGET);
    }

    @Test
    void request_refusedAccept_failsAndNeverReachesTheFsm() {
        var refusal = Causes.cause("ledger refused");
        var sink = DrainSink.acknowledging((_, _) -> refusal.<Unit> promise(), fsmCalls::add);
        var outcome = sink.request(TARGET, DrainGate.always()).await(BOUND);

        assertThat(outcome.isFailure()).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isSameAs(refusal));
        assertThat(fsmCalls).as("ledger first, then the FSM: a refused ACCEPT never reaches the FSM").isEmpty();
    }
}
