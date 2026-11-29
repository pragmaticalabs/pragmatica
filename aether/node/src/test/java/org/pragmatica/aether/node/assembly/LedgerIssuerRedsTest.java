// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.ledgerOf;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.open;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;

/// #3413 P11a lane A: the issuer-path reds, each a TRIPWIRE PAIR. The enabled test asserts what the issuers do at the base (the port and the
/// topology wiring pin a registry entry and never reach the ledger); the `@Disabled` test beside it asserts what lane B (the writer, G24) must make
/// true. Lane B's wiring turns the tripwire red; the failure message names the pair to enable. The one seam is [LedgerIssuerHarness#port()] and
/// [LedgerIssuerHarness#topologyDrains()].
///
/// Scope, a marked guess: "end to end" here is issuer port -> writer -> committed `KVStore`, with the leader's reads (token, `Budget`)
/// supplied by the harness. The HTTP route (readiness, slice floor) is not driven: `NodeLifecycleRoutes*Test` own it, and the route's ACCEPT
/// is the same `DrainPort.request` this test calls. What would settle it: a route-level red in lane B if the writer changes the route's error mapping.
///
/// A refused ACCEPT is a FAILED `Promise` from the port: also a marked guess (G24 fixes the refusal, not its carrier); lane B adjusts the
/// `isFailure` assertions if it chooses another carrier.
///
/// Tripwire-validity control: every tripwire states a fact the real assertion contradicts (the request SUCCEEDS where the real one refuses, or the
/// ledger transaction count is ZERO where the real one needs it), so a writer that is wired turns the tripwire red and the `@Disabled` one green.
class LedgerIssuerRedsTest {
    private static final long T_LEADER_VIEW = 7L;
    private static final long T_COMMITTED = 9L;

    // ---- R7: an ACCEPT with a stale token against a started head (memo r5 section 5 R7) ----

    @Test
    void r7_today_staleTokenAcceptAgainstStartedHead_isPinnedInTheRegistry_andNoLedgerTransactionIsSubmitted() {
        var h = new LedgerIssuerHarness();
        var committed = ledgerOf(open(A, T_COMMITTED, true), open(B, 8L, false));

        h.admitted(A, T_LEADER_VIEW);
        assertThat(h.commit(Option.none(), committed)).as("instrument: the ledger is committed").isTrue();

        var answer = h.port().request(A).await();

        assertThat(answer.isSuccess()).as("TRIPWIRE (#3413 P11a): the port accepts at the base. Lane B wired the writer: ENABLE r7_staleTokenAcceptAgainstStartedHead_isRefused_andTheHeadStays and delete this test").isTrue();
        assertThat(h.registry.pinOf(A).unwrap().process()).as("the registry pins the leader's token, not the ledger's").isEqualTo(T_LEADER_VIEW);
        assertThat(h.ledgerTransactions()).as("no ledger transaction is submitted").isZero();
        assertThat(h.ledger().or((DrainLedger) null)).isEqualTo(committed);
    }

    /// `[A*(T1), B]`, the leader's registry knows T0: KNOWN_DIFFERENT and A started -> Unchanged, the issuer sees the refusal, the head stays.
    @Disabled("#3413 P11a lane B: enable with the DrainLedgerWriter wiring in LedgerIssuerHarness.port(); delete r7_today_*")
    @Test
    void r7_staleTokenAcceptAgainstStartedHead_isRefused_andTheHeadStays() {
        var h = new LedgerIssuerHarness();
        var committed = ledgerOf(open(A, T_COMMITTED, true), open(B, 8L, false));

        h.admitted(A, T_LEADER_VIEW);
        h.commit(Option.none(), committed);

        Result<Unit> answer = h.port().request(A).await();

        assertThat(answer.isFailure()).as("the ACCEPT is refused").isTrue();
        assertThat(h.ledger().unwrap()).as("the head is still A*(T1) and B is not started").isEqualTo(committed);
        assertThat(h.ledger().unwrap().queue().getFirst().started()).isTrue();
    }

    /// The control of R7: the same ACCEPT against an UNSTARTED `A(T1)` replaces it, with `DrainEnd(A, SUPERSEDED, authorized=false)`.
    @Disabled("#3413 P11a lane B: enable with r7_staleTokenAcceptAgainstStartedHead_isRefused_andTheHeadStays")
    @Test
    void r7_control_staleTokenAcceptAgainstUnstartedHead_supersedesIt() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);
        h.commit(Option.none(), ledgerOf(open(A, T_COMMITTED, false), open(B, 8L, false)));

        assertThat(h.port().request(A).await().isSuccess()).isTrue();

        var after = h.ledger().unwrap();

        assertThat(after.queue().getFirst().processToken()).as("the new accept carries the leader's token").isEqualTo(T_LEADER_VIEW);
        assertThat(after.ends()).as("the superseded entry is ended, not authorized")
                               .anySatisfy(end -> {
                                   assertThat(end.target()).isEqualTo(A);
                                   assertThat(end.cause()).isEqualTo(EndCause.SUPERSEDED);
                                   assertThat(end.authorized()).isFalse();
                               });
    }

    // ---- r3 section 4 (6): a cancel racing an authorize ----

    @Test
    void r3Section4_6_today_clearOfAnUnstartedHead_isRegistryOnly_andNoLedgerTransactionIsSubmitted() {
        var h = new LedgerIssuerHarness();
        var committed = ledgerOf(open(A, T_LEADER_VIEW, false), open(B, 8L, false));
        var topology = h.topologyDrains();

        h.admitted(A, T_LEADER_VIEW);
        h.commit(Option.none(), committed);
        topology.request(A);
        topology.clear(A);

        assertThat(h.registry.isDrainRequested(A)).as("the registry took and released the pin").isFalse();
        assertThat(h.ledgerTransactions()).as("TRIPWIRE (#3413 P11a): the CTM's clear never reaches the ledger at the base. Lane B wired the writer: ENABLE r3Section4_6_clearRacingAnAuthorize_leavesTheStartedHead and delete this test").isZero();
        assertThat(h.ledger().unwrap()).as("the committed ledger still names A: nothing ended it").isEqualTo(committed);
    }

    /// `[A, B]` unstarted. The CTM's clear (END CLEARED) and AUTHORIZE(A) both read it; AUTHORIZE commits between the clear's read and its commit.
    /// The clear is refused EXPECTED, re-reads `[A*, B]`, re-runs `apply`: END on a started head is `Unchanged`. A never pushes after a committed
    /// cancel, because it starts only on reading `started`; here the authorize won, so the entry stays, started.
    @Disabled("#3413 P11a lane B: enable with the DrainLedgerWriter wiring in LedgerIssuerHarness.topologyDrains(); delete r3Section4_6_today_*")
    @Test
    void r3Section4_6_clearRacingAnAuthorize_leavesTheStartedHead() {
        var h = new LedgerIssuerHarness();
        var unstarted = ledgerOf(open(A, T_LEADER_VIEW, false), open(B, 8L, false));
        var authorized = ledgerOf(open(A, T_LEADER_VIEW, true), open(B, 8L, false));

        h.admitted(A, T_LEADER_VIEW);
        h.commit(Option.none(), unstarted);
        h.beforeNextLedgerCommit(() -> assertThat(h.commit(Option.option(unstarted), authorized)).as("the competing AUTHORIZE commits first").isTrue());

        h.topologyDrains().clear(A);

        assertThat(h.ledger().unwrap()).as("the refused clear changed nothing: A is still the started head").isEqualTo(authorized);
        assertThat(h.ledgerTransactions()).as("the clear was submitted (and refused), not skipped").isPositive();
    }

    /// The other arm: the clear commits first, so a later AUTHORIZE built on `[A, B]` is refused EXPECTED and A never starts.
    @Disabled("#3413 P11a lane B: enable with r3Section4_6_clearRacingAnAuthorize_leavesTheStartedHead")
    @Test
    void r3Section4_6_authorizeAfterACommittedClear_isRefused_andTheTargetNeverStarts() {
        var h = new LedgerIssuerHarness();
        var unstarted = ledgerOf(open(A, T_LEADER_VIEW, false), open(B, 8L, false));

        h.admitted(A, T_LEADER_VIEW);
        h.commit(Option.none(), unstarted);
        h.topologyDrains().clear(A);

        assertThat(queueTargets(h.ledger())).as("A left the queue").containsExactly(B);
        assertThat(h.commit(Option.option(unstarted), ledgerOf(open(A, T_LEADER_VIEW, true), open(B, 8L, false))))
                .as("an AUTHORIZE built on the pre-clear ledger is refused EXPECTED").isFalse();
        assertThat(h.ledger().unwrap().ends()).as("the clear is recorded as CANCELLED, not authorized")
                                              .anySatisfy(end -> {
                                                  assertThat(end.target()).isEqualTo(A);
                                                  assertThat(end.cause()).isEqualTo(EndCause.CANCELLED);
                                                  assertThat(end.authorized()).isFalse();
                                              });
    }

    // ---- "already accepted" (D1 section 1.3 step 3) ----

    @Test
    void alreadyAccepted_today_aRepeatRequest_isAnsweredFromTheRegistry_andTheLedgerIsNeverWritten() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);

        assertThat(h.port().request(A).await().isSuccess()).isTrue();
        assertThat(h.port().request(A).await().isSuccess()).as("the repeat is answered, not refused").isTrue();
        assertThat(h.registry.drainTargets()).containsExactly(A);
        assertThat(h.ledger().isEmpty()).as("TRIPWIRE (#3413 P11a): no ledger exists at the base. Lane B wired the writer: ENABLE alreadyAccepted_aRepeatRequest_isAnswered_withoutASecondEntry and delete this test").isTrue();
        assertThat(h.ledgerTransactions()).isZero();
    }

    /// An open row for the same target with the same (or an UNKNOWN) process: the repeat is answered "already accepted" (success) and the queue
    /// names the target once, with the FIRST accept's id: the second is refused EXPECTED or `Unchanged`, never appended.
    @Disabled("#3413 P11a lane B: enable with the DrainLedgerWriter wiring in LedgerIssuerHarness.port(); delete alreadyAccepted_today_*")
    @Test
    void alreadyAccepted_aRepeatRequest_isAnswered_withoutASecondEntry() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);
        assertThat(h.port().request(A).await().isSuccess()).isTrue();

        var first = h.ledger().unwrap().queue().getFirst();

        assertThat(h.port().request(A).await().isSuccess()).as("answered already accepted").isTrue();
        assertThat(queueTargets(h.ledger())).as("A is named once").containsExactly(A);
        assertThat(h.ledger().unwrap().queue().getFirst().acceptId()).as("the first accept's id stays").isEqualTo(first.acceptId());
    }

    // ---- the two-accept budget race (r3:119-121) ----

    @Test
    void budgetRace_today_twoAcceptsOfDifferentTargets_bothPass_becauseTheCommitHoldsNoBudget() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);
        h.admitted(B, 8L);

        assertThat(h.port().request(A).await().isSuccess()).isTrue();
        assertThat(h.port().request(B).await().isSuccess())
                .as("TRIPWIRE (#3413 P11a): the port holds no budget at the base (the route's read is not atomic with the enqueue). Lane B wired the writer: ENABLE budgetRace_twoConcurrentAccepts_exactlyOneCommits and delete this test")
                .isTrue();
        assertThat(h.registry.drainTargets()).containsExactlyInAnyOrder(A, B);
        assertThat(h.ledgerTransactions()).isZero();
    }

    /// Voters `{A,B,C}`, all counted, empty queue: the budget needs 2 left after the target and the queue. ACCEPT(A) reads the empty ledger; before
    /// it commits, ACCEPT(B) runs to completion. A's commit is refused EXPECTED, the writer re-reads `[B]` and re-runs `apply`, budget included:
    /// `|{A,B,C} - {B} - {A}| = 1 < 2`, so A is refused. Exactly one of the two commits, and the commit does that work (no intent map).
    @Disabled("#3413 P11a lane B: enable with the DrainLedgerWriter wiring in LedgerIssuerHarness.port() (voters and counted from the harness); delete budgetRace_today_*")
    @Test
    void budgetRace_twoConcurrentAccepts_exactlyOneCommits() {
        var h = new LedgerIssuerHarness();
        var inner = new AtomicReference<Result<Unit>>();

        h.admitted(A, T_LEADER_VIEW);
        h.admitted(B, 8L);
        h.beforeNextLedgerCommit(() -> inner.set(h.port().request(B).await()));

        var outer = h.port().request(A).await();

        assertThat(inner.get()).as("the inner ACCEPT(B) ran inside A's read-to-commit window").isNotNull();
        assertThat(inner.get().isSuccess()).as("B commits first").isTrue();
        assertThat(outer.isFailure()).as("A is refused by the budget re-run on the re-read ledger").isTrue();
        assertThat(queueTargets(h.ledger())).as("exactly one of the two is queued").containsExactly(B);
        assertThat(h.ledgerTransactions()).as("A's refused commit and B's commit, plus A's re-run only if it commits").isGreaterThanOrEqualTo(2);
    }

    // ---- G24.4: an ACCEPT for a target with no known process token ----

    @Test
    void noToken_today_anAcceptForATargetWithoutAToken_isPinnedWithAZeroToken() {
        var h = new LedgerIssuerHarness();

        assertThat(h.tokens.tokenOf(C)).as("instrument: no token is recorded for the target").isZero();

        var answer = h.port().request(C).await();

        assertThat(answer.isSuccess()).as("TRIPWIRE (#3413 P11a): the port accepts a token-less target at the base. Lane B wired the writer: ENABLE noToken_anAcceptForATargetWithoutAToken_isRefused_andNothingIsWritten and delete this test").isTrue();
        assertThat(h.registry.pinOf(C).unwrap().process()).as("the pin carries token 0").isZero();
        assertThat(h.ledger().isEmpty()).isTrue();
    }

    /// G24.4: the writer resolves `BootTokens.tokenOf(target)` once, at ACCEPT; a target with no known token is REFUSED, never written with a
    /// zero or empty token, and not mirrored into the registry either.
    @Disabled("#3413 P11a lane B: enable with the DrainLedgerWriter wiring in LedgerIssuerHarness.port(); delete noToken_today_*")
    @Test
    void noToken_anAcceptForATargetWithoutAToken_isRefused_andNothingIsWritten() {
        var h = new LedgerIssuerHarness();

        assertThat(h.tokens.tokenOf(C)).as("instrument: no token is recorded for the target").isZero();
        assertThat(h.port().request(C).await().isFailure()).as("the ACCEPT is refused").isTrue();
        assertThat(queueTargets(h.ledger())).as("no entry with a zero token is written").doesNotContain(C);
        assertThat(h.registry.isDrainRequested(C)).as("the derived mirror shows nothing the ledger does not").isFalse();
    }
}
