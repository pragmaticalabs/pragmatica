// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Hosting;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.BudgetNotHeld;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.FloorNotHeld;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P11a B5 (G30): the slice floor of #1720 is judged by the ledger's one pure admission, against the ledger's OPEN entries, so two
/// concurrent ACCEPTs can never both pass one snapshot. Every refusal is paired with an admitted control in the same test.
class DrainLedgerTransitionsFloorTest {
    private static final NodeId A = NodeId.nodeId("node-1").unwrap();
    private static final NodeId B = NodeId.nodeId("node-2").unwrap();
    private static final NodeId C = NodeId.nodeId("node-3").unwrap();
    private static final Set<NodeId> VOTERS = Set.of(A, B, C);
    private static final Budget BUDGET_HOLDS = Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    private static final Artifact SLICE_A = Artifact.artifact("org.example:slice-a:1.0.0").unwrap();
    private static final Artifact SLICE_B = Artifact.artifact("org.example:slice-b:1.0.0").unwrap();

    private static Hosting hosting(Artifact artifact, int floor, Set<NodeId> hosts, Set<NodeId> active) {
        return Hosting.hosting(artifact, floor, hosts, active);
    }

    private static Floor floor(Hosting... hostings) {
        return Floor.floor(VOTERS, List.of(hostings));
    }

    private static Input.Accept accept(NodeId target, long token, TargetRole role, Floor floor) {
        return Input.Accept.accept(target,
                                   token,
                                   Origin.OPERATOR,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   role,
                                   BUDGET_HOLDS,
                                   floor, 0L);
    }

    private static Result<Transition> run(Option<DrainLedger> expected, Input input) {
        return DrainLedgerTransitions.apply(expected, input);
    }

    private static Option<DrainLedger> after(Result<Transition> result) {
        return result.fold(cause -> Option.none(),
                           transition -> transition instanceof Transition.Next next
                                         ? Option.some(next.next())
                                         : Option.none());
    }

    private static Cause refusalOf(Result<Transition> result) {
        return result.fold(cause -> cause, _ -> Causes.cause("admitted"));
    }

    /// The breaking input of G30: the last two instances of a slice with floor 1, two ACCEPTs of different targets. Whichever leader issued
    /// them, the second in ledger order is refused: the first is an open entry when the second is judged.
    @Test
    void floor_twoAcceptsOfTheLastTwoInstancesOfAFloorOneSlice_theSecondIsRefusedInLedgerOrder() {
        var lastTwo = floor(hosting(SLICE_A, 1, Set.of(A, B), Set.of(A, B)));
        var first = run(Option.none(), accept(A, 11L, TargetRole.WORKER, lastTwo));
        var second = run(after(first), accept(B, 22L, TargetRole.WORKER, lastTwo));

        assertThat(first.isSuccess()).as("the first drain leaves one instance on B").isTrue();
        assertThat(refusalOf(second)).isInstanceOf(FloorNotHeld.class);
        var refusal = (FloorNotHeld) refusalOf(second);

        assertThat(refusal.target()).isEqualTo(B);
        assertThat(refusal.breaches()).singleElement()
                  .satisfies(breach -> {
                                 assertThat(breach.artifact()).isEqualTo(SLICE_A);
                                 assertThat(breach.remainingActive()).isZero();
                                 assertThat(breach.minAvailable()).isEqualTo(1);
                             });
    }

    /// The control of the test above: a third instance on C keeps the floor for both drains, so the refusal is the floor's and not a blanket one.
    @Test
    void floor_control_aThirdInstanceKeepsTheFloorForBothAccepts() {
        var three = floor(hosting(SLICE_A, 1, Set.of(A, B, C), Set.of(A, B, C)));
        var first = run(Option.none(), accept(A, 11L, TargetRole.WORKER, three));
        var second = run(after(first), accept(B, 22L, TargetRole.WORKER, three));

        assertThat(second.isSuccess()).isTrue();
        assertThat(after(second).map(DrainLedger::queue).or(List.of())).hasSize(2);
    }

    /// A started head is an open entry too: the entry leaves the queue only when it settles, until then its node is not capacity.
    @Test
    void floor_countsAStartedHeadAsOpen() {
        var lastTwo = floor(hosting(SLICE_A, 1, Set.of(A, B), Set.of(A, B)));
        var started = DrainLedger.drainLedger(List.of(OpenDrain.openDrain(A,
                                                                          AcceptId.acceptId(UUID.randomUUID()),
                                                                          11L,
                                                                          Origin.OPERATOR,
                                                                          true,
                                                                          Option.none(), 0L)),
                                              List.of());

        assertThat(refusalOf(run(Option.some(started), accept(B, 22L, TargetRole.WORKER, lastTwo)))).isInstanceOf(FloorNotHeld.class);
    }

    /// Only ACTIVE instances on a node that is not being drained count: an instance still loading on the survivor is not availability.
    @Test
    void floor_aLoadingInstanceOnTheSurvivor_isNotAvailability() {
        var loading = floor(hosting(SLICE_A, 1, Set.of(A, B), Set.of(A)));
        var active = floor(hosting(SLICE_A, 1, Set.of(A, B), Set.of(A, B)));

        assertThat(refusalOf(run(Option.none(), accept(A, 11L, TargetRole.WORKER, loading)))).isInstanceOf(FloorNotHeld.class);
        assertThat(run(Option.none(), accept(A, 11L, TargetRole.WORKER, active)).isSuccess()).isTrue();
    }

    /// A slice the target does not host is not its concern, and `Floor.none()` (a forced request, or a target that already left) holds.
    @Test
    void floor_ignoresASliceTheTargetDoesNotHost_andNoneAnswersEverySliceAsHeld() {
        var notHosted = floor(hosting(SLICE_A, 1, Set.of(B), Set.of(B)));
        var hosted = floor(hosting(SLICE_A, 1, Set.of(A, B), Set.of(A)));

        assertThat(run(Option.none(), accept(A, 11L, TargetRole.WORKER, notHosted)).isSuccess()).isTrue();
        assertThat(run(Option.none(), accept(A, 11L, TargetRole.WORKER, hosted)).isFailure()).isTrue();
        assertThat(run(Option.none(), accept(A, 11L, TargetRole.WORKER, Floor.none())).isSuccess()).isTrue();
    }

    /// The refusal names every breached slice, sorted by artifact, as the operator's answer does.
    @Test
    void floor_namesEveryBreachedSlice_sortedByArtifact() {
        var both = floor(hosting(SLICE_B, 2, Set.of(A, B), Set.of(A, B)),
                         hosting(SLICE_A, 1, Set.of(A), Set.of(A)));
        var refusal = (FloorNotHeld) refusalOf(run(Option.none(), accept(A, 11L, TargetRole.WORKER, both)));

        assertThat(refusal.breaches()).extracting(DrainLedgerTransitions.Breach::artifact)
                  .containsExactly(SLICE_A, SLICE_B);
        assertThat(refusal.message()).contains(SLICE_A.asString()).contains(SLICE_B.asString());
    }

    /// The refusal's text is what the operator reads and what the CLI quotes (`ScriptedDrainHttp` carries the same sentence): it names the
    /// target, says the floor is the cause, and counts ACTIVE instances against `minAvailable`. A reworded text is a changed answer.
    @Test
    void floor_refusalMessage_isTheSentenceTheOperatorReads() {
        var breaching = floor(hosting(SLICE_A, 2, Set.of(A, B), Set.of(A)));
        var refusal = (FloorNotHeld) refusalOf(run(Option.none(), accept(A, 11L, TargetRole.WORKER, breaching)));

        assertThat(refusal.message()).isEqualTo("Draining node node-1 would breach the slice floor: org.example:slice-a:1.0.0"
                                                + " with 0 ACTIVE instance(s), below its minAvailable 2");
    }

    /// The floor binds a core too, and the budget is judged first: a core target the budget refuses is a BudgetNotHeld whatever the floor says.
    @Test
    void floor_bindsACore_andTheBudgetIsJudgedFirst() {
        var breaching = floor(hosting(SLICE_A, 1, Set.of(A), Set.of(A)));
        var noMajority = Input.Accept.accept(A,
                                             11L,
                                             Origin.OPERATOR,
                                             AcceptId.acceptId(UUID.randomUUID()),
                                             TargetRole.CORE,
                                             Budget.budget(Set.of(A, B, C), Set.of(A)),
                                             breaching, 0L);

        assertThat(refusalOf(run(Option.none(), accept(A, 11L, TargetRole.CORE, breaching)))).isInstanceOf(FloorNotHeld.class);
        assertThat(refusalOf(run(Option.none(), noMajority))).isInstanceOf(BudgetNotHeld.class);
    }

    /// The floor binds a worker too: its role skips the budget, never the floor (#1720). The failing budget is never asked: the refusal is the
    /// floor's. The control, the slice kept on a second instance, is admitted.
    @Test
    void floor_bindsAWorker_thoughTheBudgetIsSkipped() {
        var worker = NodeId.nodeId("worker-1").unwrap();
        var counted = Set.of(A, B, worker);
        var failingBudget = Budget.budget(VOTERS, Set.of());
        var breaching = Floor.floor(counted, List.of(hosting(SLICE_A, 1, Set.of(worker), Set.of(worker))));
        var kept = Floor.floor(counted, List.of(hosting(SLICE_A, 1, Set.of(worker, A), Set.of(worker, A))));

        assertThat(refusalOf(run(Option.none(), workerAccept(worker, failingBudget, breaching)))).isInstanceOf(FloorNotHeld.class);
        assertThat(after(run(Option.none(), workerAccept(worker, failingBudget, kept))).map(DrainLedger::queue).or(List.of())).hasSize(1);
    }

    private static Input.Accept workerAccept(NodeId worker, Budget budget, Floor floor) {
        return Input.Accept.accept(worker,
                                   11L,
                                   Origin.OPERATOR,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   TargetRole.WORKER,
                                   budget,
                                   floor, 0L);
    }
}
