// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.util.List;

import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.drain.OpenDrain;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;

/// #3413 P11a B7 (G33): the property the removed `DrainSink#inFlight` join used to stand for, restated against the ledger. Serialised
/// admission has one enforcer, `DrainLedgerTransitions#admit` in ledger order: a second request, of another issuer, for a target that
/// already has an open entry is not joined to the first's result, it is refused. Pre-GA behaviour change: the second caller sees a refusal.
class DrainDuplicateAcceptTest {
    @Test
    void twoAcceptsForOneTarget_ofDifferentIssuers_leaveOneOpenEntry_andRefuseTheSecond() {
        var h = new LedgerIssuerHarness();
        var operator = h.port();
        var manager = h.topologyDrains();

        h.admitted(A, 7L);
        var first = operator.request(A).await();
        var entryAfterFirst = openEntries(h);
        var second = manager.request(A, freshAttempt()).await(BOUND);

        assertThat(first.isSuccess()).as("the first ACCEPT commits").isTrue();
        assertThat(entryAfterFirst).as("control: the first ACCEPT opened exactly one entry").hasSize(1);
        assertThat(second.isFailure()).as("the second issuer's ACCEPT is refused, not joined to the first's result").isTrue();
        assertThat(openEntries(h)).as("still one open entry, the first's, untouched").isEqualTo(entryAfterFirst);
    }

    /// G37 (premise changed from G28's token-and-origin replay): a repeat of the SAME origin and token is a replay only as the SAME attempt,
    /// by an equal AcceptId through one gate; a second route request is another attempt and is refused with the first's entry untouched.
    @Test
    void twoAcceptsForOneTarget_ofOneIssuer_anotherAttemptIsRefused_theSameAttemptIsAReplay() {
        var h = new LedgerIssuerHarness();
        var port = h.port();
        var gate = DrainGate.always();

        h.admitted(A, 7L);
        var first = port.request(A).await();
        var entryAfterFirst = openEntries(h);
        var anotherAttempt = port.request(A).await(BOUND);

        assertThat(first.isSuccess()).as("the first ACCEPT commits").isTrue();
        assertThat(entryAfterFirst).as("control: the first ACCEPT opened exactly one entry").hasSize(1);
        assertThat(anotherAttempt.isFailure()).as("a second route request is another attempt: refused").isTrue();
        assertThat(openEntries(h)).as("still one open entry, the first's, untouched").isEqualTo(entryAfterFirst);
        var other = new LedgerIssuerHarness();

        other.admitted(A, 7L);
        var viaSink = other.topologyDrains().sink(_ -> {});

        assertThat(viaSink.request(A, gate).await(BOUND).isSuccess()).as("control: the attempt's first request commits")
                  .isTrue();
        assertThat(viaSink.request(A, gate).await(BOUND).isSuccess()).as("the same attempt's repeat is a replay").isTrue();
        assertThat(openEntries(other)).as("one entry").hasSize(1);
    }

    private static List<OpenDrain> openEntries(LedgerIssuerHarness h) {
        return h.ledger().map(DrainLedger::queue).or(List.of());
    }
}
