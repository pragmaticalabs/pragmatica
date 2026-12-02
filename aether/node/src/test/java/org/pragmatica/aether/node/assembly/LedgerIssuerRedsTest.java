// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.ledgerOf;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.open;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;

/// #3413 P11a lane A wrote the issuer-path reds as tripwire pairs; lane B turned them green and deleted the tripwires (B3+B6 the writer,
/// B4 the "already accepted" answer and G28's refusal of an ACCEPT that leaves a started head unchanged). The one seam is
/// [LedgerIssuerHarness#port()] and [LedgerIssuerHarness#topologyDrains()].
///
/// Scope, a marked guess: "end to end" here is issuer port -> writer -> committed `KVStore`, with the leader's reads (token, `Budget`)
/// supplied by the harness. The HTTP route (readiness, slice floor) is not driven: `NodeLifecycleRoutes*Test` own it, and the route's ACCEPT
/// is the same `DrainPort.request` this test calls. What would settle it: a route-level red in lane B if the writer changes the route's error mapping.
///
/// A refused ACCEPT is a FAILED `Promise` from the port: also a marked guess (G24 fixes the refusal, not its carrier); the `isFailure`
/// assertions change if another carrier is chosen.
class LedgerIssuerRedsTest {
    private static final long T_LEADER_VIEW = 7L;
    private static final long T_COMMITTED = 9L;

    // ---- B5: the role check lives with the writer's ACCEPT, the same rule NLR applied before (voter -> CORE; else the committed activation role,
    // then the descriptor label, in {worker, spot} -> WORKER; else CORE) ----

    private static final NodeId PROVISIONED = NodeId.nodeId("core-9").unwrap();

    /// A provisioned core: neither an installed voter nor a counted member, labelled `core`. With only A counted of three voters, draining it
    /// leaves one counted voter of the majority two, so the Budget refuses it. Pre-B5 the roster read it as a WORKER (not voter, not counted)
    /// and the budget never applied.
    @Test
    void b5_provisionedCoreTarget_isHeldToTheBudget() {
        var h = new LedgerIssuerHarness();

        h.counted = Set.of(A);
        h.admitted(PROVISIONED, T_LEADER_VIEW);
        h.labelled(PROVISIONED, "core");

        assertThat(h.port().request(PROVISIONED).await().isFailure()).as("the budget applies to a core target").isTrue();
        assertThat(queueTargets(h.ledger())).isEmpty();
    }

    /// The committed activation role wins over the descriptor label (NLR's `directiveRoleOverride(nodeId).orElse(label)`): a node labelled
    /// worker whose directive says CORE is a core.
    @Test
    void b5_directiveCoreOverridesAWorkerLabel_andIsHeldToTheBudget() {
        var h = new LedgerIssuerHarness();

        h.counted = Set.of(A);
        h.admitted(PROVISIONED, T_LEADER_VIEW);
        h.labelled(PROVISIONED, "worker");
        h.directed(PROVISIONED, "CORE");

        assertThat(h.port().request(PROVISIONED).await().isFailure()).as("the directive says core").isTrue();
    }

    /// The control: a worker target bypasses the budget entirely (a worker has no consensus weight), also when no voter is counted.
    @Test
    void b5_control_workerTarget_bypassesTheBudget() {
        var h = new LedgerIssuerHarness();

        h.counted = Set.of();
        h.admitted(PROVISIONED, T_LEADER_VIEW);
        h.labelled(PROVISIONED, "worker");

        assertThat(h.port().request(PROVISIONED).await().isSuccess()).as("a worker target is not budgeted").isTrue();
        assertThat(queueTargets(h.ledger())).containsExactly(PROVISIONED);
    }

    /// The control: a voter is a core whatever its label says (installed voters are never exempted, NLR:933-934).
    @Test
    void b5_control_voterLabelledWorker_isHeldToTheBudget() {
        var h = new LedgerIssuerHarness();

        h.counted = Set.of(B);
        h.admitted(A, T_LEADER_VIEW);
        h.labelled(A, "worker");

        assertThat(h.port().request(A).await().isFailure()).as("a voter is never exempted").isTrue();
    }

    // ---- R7: an ACCEPT with a stale token against a started head (memo r5 section 5 R7) ----

    /// `[A*(T1), B]`, the leader's registry knows T0: KNOWN_DIFFERENT and A started -> Unchanged, the issuer sees the refusal, the head stays.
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

    /// The control of R7: the same ACCEPT against an UNSTARTED `A(T1)` alone in the queue replaces it (with `B` queued too the budget of three
    /// cores refuses it: two drains leave one counted voter of the majority two), with `DrainEnd(A, SUPERSEDED, authorized=false)`.
    @Test
    void r7_control_staleTokenAcceptAgainstUnstartedHead_supersedesIt() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);
        h.commit(Option.none(), ledgerOf(open(A, T_COMMITTED, false)));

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

    /// `[A, B]` unstarted, A opened by the manager's own attempt (the one its clear names, G35 E1) and B an operator's.
    private static DrainLedger managersAThenB(LedgerIssuerHarness h, TopologyDrains topology) {
        h.admitted(A, T_LEADER_VIEW);
        assertThat(topology.request(A,
                                    freshAttempt()).await(BOUND).isSuccess()).as("instrument: the manager's ACCEPT of A committed")
                  .isTrue();
        var onlyA = h.ledger().unwrap();
        var both = ledgerOf(onlyA.queue().getFirst(), open(B, 8L, false));

        assertThat(h.commit(Option.option(onlyA), both)).as("instrument: B is queued behind A").isTrue();
        return both;
    }

    private static OpenDrain started(OpenDrain entry) {
        return OpenDrain.openDrain(entry.target(), entry.acceptId(), entry.processToken(), entry.origin(), true, entry.reported(), entry.incarnation());
    }

    // ---- r3 section 4 (6): a cancel racing an authorize ----

    /// `[A, B]` unstarted. The CTM's clear (END CLEARED) and AUTHORIZE(A) both read it; AUTHORIZE commits between the clear's read and its commit.
    /// The clear is refused EXPECTED, re-reads `[A*, B]`, re-runs `apply`: END on a started head is `Unchanged`. A never pushes after a committed
    /// cancel, because it starts only on reading `started`; here the authorize won, so the entry stays, started.
    @Test
    void r3Section4_6_clearRacingAnAuthorize_leavesTheStartedHead() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();
        var unstarted = managersAThenB(h, topology);
        var authorized = ledgerOf(started(unstarted.queue().getFirst()), unstarted.queue().get(1));

        h.beforeNextLedgerCommit(() -> assertThat(h.commit(Option.option(unstarted), authorized)).as("the competing AUTHORIZE commits first").isTrue());

        topology.clear(A);

        assertThat(h.ledger().unwrap()).as("the refused clear changed nothing: A is still the started head").isEqualTo(authorized);
        assertThat(h.ledgerTransactions()).as("the clear was submitted (and refused), not skipped").isPositive();
    }

    /// The other arm: the clear commits first, so a later AUTHORIZE built on `[A, B]` is refused EXPECTED and A never starts.
    @Test
    void r3Section4_6_authorizeAfterACommittedClear_isRefused_andTheTargetNeverStarts() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();
        var unstarted = managersAThenB(h, topology);

        topology.clear(A);

        assertThat(queueTargets(h.ledger())).as("A left the queue").containsExactly(B);
        assertThat(h.commit(Option.option(unstarted), ledgerOf(started(unstarted.queue().getFirst()), unstarted.queue().get(1))))
                .as("an AUTHORIZE built on the pre-clear ledger is refused EXPECTED").isFalse();
        assertThat(h.ledger().unwrap().ends()).as("the clear is recorded as CANCELLED, not authorized")
                                              .anySatisfy(end -> {
                                                  assertThat(end.target()).isEqualTo(A);
                                                  assertThat(end.cause()).isEqualTo(EndCause.CANCELLED);
                                                  assertThat(end.authorized()).isFalse();
                                              });
    }

    // ---- "already accepted" (D1 section 1.3 step 3) ----
    /// An open row for the same target: a repeat route request is another attempt (G37: one route request is one attempt, premise changed from
    /// the G28 "already accepted" success), so it is refused and the queue names the target once, with the FIRST accept's id, never appended.
    @Test
    void alreadyAccepted_aRepeatRouteRequest_isAnotherAttempt_refusedWithoutASecondEntry() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);
        assertThat(h.port().request(A).await().isSuccess()).isTrue();

        var first = h.ledger().unwrap().queue().getFirst();

        assertThat(h.port().request(A).await(BOUND).isFailure()).as("another attempt's request is refused").isTrue();
        assertThat(queueTargets(h.ledger())).as("A is named once").containsExactly(A);
        assertThat(h.ledger().unwrap().queue().getFirst().acceptId()).as("the first accept's id stays").isEqualTo(first.acceptId());
    }

    /// G27 r2 (1): an entry has ONE origin. The operator's ACCEPT against the manager's open entry is refused, never answered as its own, and the
    /// entry stays the manager's (reversible marked guess: the alternative transfers the entry to OPERATOR).
    @Test
    void anOperatorAccept_againstTheManagersOpenEntry_isRefused_andTheEntryStaysTheManagers() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, T_LEADER_VIEW);
        assertThat(h.topologyDrains().request(A, freshAttempt()).await(BOUND).isSuccess()).isTrue();
        var first = h.ledger().unwrap().queue().getFirst();

        assertThat(h.port().request(A).await().isFailure()).as("the operator never believes the manager's entry is its own").isTrue();
        assertThat(h.ledger().unwrap().queue()).singleElement().isEqualTo(first);
    }

    // ---- the two-accept budget race (r3:119-121) ----

    /// Voters `{A,B,C}`, all counted, empty queue: the budget needs 2 left after the target and the queue. ACCEPT(A) reads the empty ledger; before
    /// it commits, ACCEPT(B) runs to completion. A's commit is refused EXPECTED, the writer re-reads `[B]` and re-runs `apply`, budget included:
    /// `|{A,B,C} - {B} - {A}| = 1 < 2`, so A is refused. Exactly one of the two commits, and the commit does that work (no intent map).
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

    /// G24.4: the writer resolves `BootTokens.tokenOf(target)` once, at ACCEPT; a target with no known token is REFUSED, never written with a
    /// zero or empty token, and not mirrored into the registry either.
    @Test
    void noToken_anAcceptForATargetWithoutAToken_isRefused_andNothingIsWritten() {
        var h = new LedgerIssuerHarness();

        assertThat(h.tokens.tokenOf(C)).as("instrument: no token is recorded for the target").isZero();
        assertThat(h.port().request(C).await().isFailure()).as("the ACCEPT is refused").isTrue();
        assertThat(queueTargets(h.ledger())).as("no entry with a zero token is written").doesNotContain(C);
        assertThat(h.registry.isDrainRequested(C)).as("the derived mirror shows nothing the ledger does not").isFalse();
    }
}
