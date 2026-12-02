// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorized;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #3413 P5a, INV-L2 (r3 Enforcer 2): a ledger names a target at most once in `queue`, at most once in `ends`, and only `queue.get(0)` may be
/// `started`. The compact constructor refuses every violation, so no writer and no decoding replica can hold an invalid ledger.
/// Every refusal is paired with an accepted control in the same run, so a refusal is the check's and not a blanket rejection.
class DrainLedgerTest {
    private static final NodeId N = NodeId.nodeId("core-3").unwrap();
    private static final NodeId M = NodeId.nodeId("core-4").unwrap();

    private static OpenDrain open(NodeId target, boolean started) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   0L,
                                   Origin.OPERATOR,
                                   started,
                                   Option.none(),
                                   0L);
    }

    private static DrainEnd end(NodeId target) {
        return DrainEnd.drainEnd(target,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 0L,
                                 EndCause.COMPLETED,
                                 true,
                                 0L);
    }

    @Test
    void aLedgerNamingEachTargetOnce_isAccepted_withTheStartedHeadAtIndexZero() {
        var ledger = new DrainLedger(List.of(open(N, true), open(M, false)),
                                     List.of(end(N), end(M)),
                                     List.of(),
                                     List.of());

        assertThat(ledger.queue()).hasSize(2);
        assertThat(ledger.ends()).hasSize(2);
    }

    @Test
    void aTargetNamedTwiceInTheQueue_isRefused() {
        assertThatThrownBy(() -> new DrainLedger(List.of(open(N, false), open(N, false)),
                                                 List.of(),
                                                 List.of(),
                                                 List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aStartedEntryBehindTheHead_isRefused() {
        assertThatThrownBy(() -> new DrainLedger(List.of(open(N, false), open(M, true)), List.of(), List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTargetWithTwoEnds_isRefused() {
        assertThatThrownBy(() -> new DrainLedger(List.of(), List.of(end(N), end(N)), List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTargetWithTwoDeadLives_isRefused() {
        assertThatThrownBy(() -> new DrainLedger(List.of(),
                                                 List.of(),
                                                 List.of(),
                                                 List.of(DeadLife.deadLife(N, 1L), DeadLife.deadLife(N, 2L)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTargetWithTwoDifferentEndedAttempts_isAccepted_andOneAttemptTwice_isRefused() {
        var first = EndedAttempt.endedAttempt(N,
                                              AcceptId.acceptId(UUID.randomUUID()),
                                              0L);
        var second = EndedAttempt.endedAttempt(N,
                                               AcceptId.acceptId(UUID.randomUUID()),
                                               0L);

        assertThat(new DrainLedger(List.of(), List.of(), List.of(first, second), List.of()).endedAttempts()).containsExactly(first,
                                                                                                                             second);
        assertThatThrownBy(() -> new DrainLedger(List.of(), List.of(), List.of(first, first), List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theLedger_carriesTheLeaderMarker() {
        assertThat(new DrainLedger(List.of(), List.of(), List.of(), List.of())).isInstanceOf(LeaderAuthorized.class);
    }
}
