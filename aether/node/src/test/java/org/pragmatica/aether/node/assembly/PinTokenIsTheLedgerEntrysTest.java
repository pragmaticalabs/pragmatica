// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Map;

import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.PinProbes.NEW_BOOT;
import static org.pragmatica.aether.node.assembly.PinProbes.TOKEN;
import static org.pragmatica.aether.node.assembly.PinProbes.drainsOf;
import static org.pragmatica.aether.node.assembly.PinProbes.headAccepted;
import static org.pragmatica.aether.node.assembly.PinProbes.leaderPingsTo;
import static org.assertj.core.api.Assertions.assertThat;

/// #3980 D1 round 3b, I1' (INV-P'): a pin's boot token is the ledger entry's `processToken`, whatever the projecting node's own boot-token memory holds.
/// Enforcer: `DrainCommandRegistry.Head` carries the entry's token and `newPin` reads nothing else, so these cases (a successor that has not seen A, one
/// that saw A's NEW boot first, a pin made before the token was known) cannot name any other token.
class PinTokenIsTheLedgerEntrysTest {
    private static PinProbes.Successor activated(LedgerIssuerHarness h, BootTokens tokens) {
        var s = PinProbes.successor(h, tokens, h.membership(), () -> 0L);
        var stamp = s.writer().beginTenure();

        s.writer().rederiveGone(stamp, Map::of);
        assertThat(s.registry().drainTargets()).as("instrument: the successor's activation pins the head A").containsExactly(A);

        return s;
    }

    /// A successor leader whose boot-token memory has not seen A pins the LEDGER's token, not 0.
    @Test
    void successorNotYetSeenA_pinsTheEntrysProcessToken() {
        var h = headAccepted();
        var s = activated(h, BootTokens.bootTokens(98L));
        var pings = leaderPingsTo(h, s.registry(), A, false);

        assertThat(pings).as("instrument: viewless pings naming A").isNotEmpty()
                         .allMatch(p -> p.drainNodes().containsKey(A) && p.drainView().isEmpty());
        assertThat(pings.getFirst().drainNodes().get(A)).as("the command names the ENTRY's processToken (ledger 7)").isEqualTo(TOKEN);
    }

    /// The viewless ping of such a successor must not drain a NEW boot of A (the entry is bound to the old one).
    @Test
    void successorNotYetSeenA_viewlessPing_doesNotDrainANewBoot() {
        var h = headAccepted();
        var s = activated(h, BootTokens.bootTokens(98L));
        var pings = leaderPingsTo(h, s.registry(), A, false);

        assertThat(pings).as("instrument: viewless pings naming A").isNotEmpty()
                         .allMatch(p -> p.drainNodes().containsKey(A) && p.drainView().isEmpty());
        assertThat(drainsOf(A, NEW_BOOT, pings)).as("a new boot does not drain on a head bound to token 7").isZero();
        assertThat(drainsOf(A, TOKEN, pings)).as("positive control: the bound boot drains").isPositive();
    }

    /// Control: with a view the receiver's own compare already refuses the new boot and drains the bound one.
    @Test
    void successorNotYetSeenA_withView_newBootRefused_boundBootDrains() {
        var h = headAccepted();
        var s = activated(h, BootTokens.bootTokens(98L));
        var pings = leaderPingsTo(h, s.registry(), A, true);

        assertThat(pings).as("instrument: pings with a view naming A").isNotEmpty()
                         .allMatch(p -> p.drainNodes().containsKey(A) && p.drainView().isPresent());
        assertThat(drainsOf(A, NEW_BOOT, pings)).as("the view's processToken refuses the new boot").isZero();
        assertThat(drainsOf(A, TOKEN, pings)).as("positive control: the bound boot drains").isPositive();
    }

    /// A successor that saw A's NEW boot (token 8) first still pins the ledger's token 7: its own memory is not a source.
    @Test
    void successorSawTheNewBootFirst_pinsTheLedgerToken_andTheNewBootDoesNotDrain() {
        var h = headAccepted();
        var tokens = BootTokens.bootTokens(98L);

        tokens.admit(A, NEW_BOOT);
        var s = activated(h, tokens);
        var pings = leaderPingsTo(h, s.registry(), A, false);

        assertThat(s.registry().pins().tokens()).as("the pin names the entry's token, not the new boot's").isEqualTo(Map.of(A, TOKEN));
        assertThat(drainsOf(A, NEW_BOOT, pings)).as("the new boot (8) does not drain on an entry bound to 7").isZero();
    }

    /// A pin made while this node's memory did not know A (as a follower, outside any tenure) does not keep a stale token after the memory learns A and
    /// the node activates: the token is the entry's at every projection.
    @Test
    void pinMadeBeforeTheTokenWasKnown_namesTheEntrysTokenAfterActivation() {
        var h = headAccepted();
        var tokens = BootTokens.bootTokens(98L);
        var s = PinProbes.successor(h, tokens, h.membership(), () -> 0L);

        s.writer().clearPriorLives(A, 0L);
        assertThat(s.registry().pins().tokens()).as("the follower-time pin names the entry's token already").isEqualTo(Map.of(A, TOKEN));
        tokens.admit(A, TOKEN + 1);
        var stamp = s.writer().beginTenure();

        s.writer().rederiveGone(stamp, Map::of);
        assertThat(s.registry().pins().tokens()).as("after activation the pin still names the entry's token").isEqualTo(Map.of(A, TOKEN));
    }

    /// A held pin of the same life is not reused when the head's token differs (a head re-bound to another process): the pin follows the entry.
    @Test
    void headWithAnotherToken_replacesTheHeldPin() {
        var registry = org.pragmatica.aether.metrics.DrainCommandRegistry.drainCommandRegistry();
        var head = org.pragmatica.aether.metrics.DrainCommandRegistry.Head.head(A,
                                                                                 org.pragmatica.aether.metrics.DrainCommandRegistry.Requester.OPERATOR,
                                                                                 3L,
                                                                                 TOKEN);

        registry.projectExactly(Option.some(head), 1L);
        var first = registry.pinOf(A).unwrap();

        registry.projectExactly(Option.some(head), 1L);
        assertThat(registry.pinOf(A).unwrap()).as("the same life and token keeps its pin and its id").isEqualTo(first);
        registry.projectExactly(Option.some(org.pragmatica.aether.metrics.DrainCommandRegistry.Head.head(A,
                                                                                                          org.pragmatica.aether.metrics.DrainCommandRegistry.Requester.OPERATOR,
                                                                                                          3L,
                                                                                                          NEW_BOOT)),
                                1L);
        assertThat(registry.pinOf(A).unwrap().process()).as("another token is another pin").isEqualTo(NEW_BOOT);
        assertThat(registry.pinOf(A).unwrap().id()).isNotEqualTo(first.id());
    }

    /// A pin is never 0: ACCEPT refuses a target with no recorded boot token, so no ledger head carries 0, and nothing is pinned for it.
    @Test
    void accept_ofATargetWithNoBootToken_isRefused_andNothingIsPinned() {
        var h = new LedgerIssuerHarness();

        var result = PinProbes.accept(h.writer(), A, Origin.OPERATOR).await(BOUND);

        assertThat(result.isFailure()).as("ACCEPT with no recorded boot token is refused").isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(DrainLedgerWriter.Failure.NoBootToken.class));
        assertThat(h.ledger().map(l -> l.queue().size()).or(0)).as("nothing is committed").isZero();
        assertThat(h.registry.pins().tokens()).as("no pin, so no pin of token 0").isEmpty();
    }

    /// Every pin the projection makes of an accepted head has a non-zero token.
    @Test
    void everyPinOfAnAcceptedHead_hasANonZeroToken() {
        var h = headAccepted();

        assertThat(h.registry.pins().tokens().values()).as("the pins of an accepted head").isNotEmpty().allMatch(token -> token != 0L);
    }
}
