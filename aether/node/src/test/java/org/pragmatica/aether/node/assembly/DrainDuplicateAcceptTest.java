// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.drain.OpenDrain;

import org.junit.jupiter.api.Test;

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
        var second = manager.request(A).await();

        assertThat(first.isSuccess()).as("the first ACCEPT commits").isTrue();
        assertThat(entryAfterFirst).as("control: the first ACCEPT opened exactly one entry").hasSize(1);
        assertThat(second.isFailure()).as("the second issuer's ACCEPT is refused, not joined to the first's result").isTrue();
        assertThat(openEntries(h)).as("still one open entry, the first's, untouched").isEqualTo(entryAfterFirst);
    }

    /// Marked deviation from G33's text ("the second ... is refused as a duplicate, whichever leader issued it"): the writer answers a repeated
    /// ACCEPT of the SAME origin and process token as held (`DrainLedgerWriter#replaysAccept`, the replay of G28), so the repeat succeeds with
    /// the first's entry, still one. This pins what the code does; the ruling decides whether a same-origin repeat is a refusal.
    @Test
    void twoAcceptsForOneTarget_ofOneIssuer_leaveOneOpenEntry_theRepeatHolds() {
        var h = new LedgerIssuerHarness();
        var port = h.port();

        h.admitted(A, 7L);
        var first = port.request(A).await();
        var entryAfterFirst = openEntries(h);
        var repeat = port.request(A).await();

        assertThat(first.isSuccess()).as("the first ACCEPT commits").isTrue();
        assertThat(entryAfterFirst).as("control: the first ACCEPT opened exactly one entry").hasSize(1);
        assertThat(repeat.isSuccess()).as("a repeat of the same origin and token holds, it is a replay").isTrue();
        assertThat(openEntries(h)).as("still one open entry, the first's, untouched").isEqualTo(entryAfterFirst);
    }

    private static List<OpenDrain> openEntries(LedgerIssuerHarness h) {
        return h.ledger().map(DrainLedger::queue).or(List.of());
    }
}
