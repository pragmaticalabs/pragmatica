// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.RouteFixtures.*;

/// #4053, C-4053-1 step 1: the leader transaction budget of Fsm2DeployE01Test (design 7.1 as amended: 1 TARGETS + 2 ROUTES + 6 GOALS + 1 SUCCEEDED = 10, core
/// kinds 8), counted the way the E01 test counts it (`aether_deployment_fsm_submissions_total{fsm=cluster,outcome=submitted}` by `kind`, counted at submit),
/// on the leader `ClusterFsm` driven in production order against the real applier. No cluster.
///
/// Interleaving A: all three nodes are eligible at the first reconcile. Interleaving B: one node is eligible at the first reconcile, the blueprint is SUCCEEDED
/// on its first ACTIVE instance (`Outcomes.isDeployed`, owner Q17: stands), and the other two become eligible afterwards. B + refusal: the late pair's LOAD
/// GOALS are in flight when the committed leader value moves (still naming this node), so the applier refuses them with a stale witness and the FSM resubmits
/// them (`Outbox.refused`, `refused_witness_stale`, `Outbox.direct`, then `Outbox.submitOne` counts the resubmission under `resubmitted_witness_stale`).
///
/// Under B + refusal the budget holds by R-5.7.2 / C-4152-1: a stale-witness resubmission is unbudgeted, so 7.1 counts first submissions only
/// ([#budget_bPlusOneStaleRefusal_holds], [#budget_bPlusBothStaleRefused_holds]).
class E01BudgetModelTest {
    private static final Set<NodeId> ALL = Set.of(CORE_1, CORE_2, CORE_3);
    private static final String ATTEMPT = "attempt-1";
    private static final int INSTANCES = 3;

    /// Design 7.1 as amended (#3836): by kind, a clean deploy of one slice by three declaring routes.
    private static final Map<String, Long> BUDGET = Map.of("TARGETS", 1L, "ROUTES", 2L, "GOALS", 6L, "SUCCEEDED", 1L);
    private static final long BUDGET_TOTAL = 10L;
    private static final long BUDGET_CORE_KINDS = 8L;

    private static AppBlueprintValue blueprint() {
        var expanded = ExpandedBlueprint.expandedBlueprint(APP_ID, List.of(slice(ORDERS, INSTANCES, 1, Set.of())));

        return AppBlueprintValue.appBlueprintValue(expanded, false, ATTEMPT, Map.of(ORDERS, List.of(LIST, GET_ONE)), 1L);
    }

    /// The seams of a running cluster: membership reports the three cores (the core view the absence judgment reads; unwired it raises
    /// `worker-absence-unjudgeable`, a WARNINGS transaction no clean deploy submits), and `ready` of them are in the placement audience.
    private static Seams seamsOf(Set<NodeId> ready) {
        return Seams.UNWIRED.withCountedCores(ALL).withReady(ready).withCoreView(Option.some(ALL));
    }

    /// The leader with three counted cores and `ready` of them in the placement audience (the readiness view at that reconcile).
    private static FsmHarness leaderWithReady(Set<NodeId> ready) {
        var h = FsmHarness.harness();

        h.commitLeader(FsmHarness.SELF, 1L);
        h.seams = seamsOf(ready);

        return h.activate();
    }

    /// The nodes in `nodes` follow their goals through LOAD and ACTIVATE, each stage drained once for all of them, then publish their routes.
    private static void runNodes(FsmHarness h, Set<NodeId> nodes) {
        follow(h, nodes);
        follow(h, nodes);
        nodes.stream().sorted().forEach(node -> publishRoutes(h, node));
    }

    private static void follow(FsmHarness h, Set<NodeId> nodes) {
        nodes.stream().sorted().forEach(node -> node(h, node, 11).follows(ORDERS));
        h.drain();
    }

    /// `submissions_total{fsm=cluster,outcome=submitted}` by kind, exactly the counter E01 reads.
    private static Map<String, Long> submittedByKind(FsmHarness h) {
        var byKind = new TreeMap<String, Long>();

        for (var kind : ClusterModel.SubmitKind.values()) {
            var count = h.metricTotal("aether_deployment_fsm_submissions_total",
                                      tags -> "cluster".equals(tags.get("fsm")) && "submitted".equals(tags.get("outcome")) && kind.name().equals(tags.get("kind")));

            if (count > 0) {
                byKind.put(kind.name(), count);
            }
        }

        return byKind;
    }

    private static long total(Map<String, Long> byKind) {
        return byKind.values().stream().mapToLong(Long::longValue).sum();
    }

    private static long coreKinds(Map<String, Long> byKind) {
        return byKind.entrySet().stream().filter(e -> Set.of("TARGETS", "GOALS", "SUCCEEDED").contains(e.getKey())).mapToLong(Map.Entry::getValue).sum();
    }

    /// The submissions in the order they were drafted, for the assertion messages.
    private static String ledger(FsmHarness h) {
        return h.submits().stream().map(E01BudgetModelTest::render).collect(Collectors.joining(" ", " [ledger: ", "]"));
    }

    /// A WARNINGS submission is rendered with the rows it writes, so a kind outside the budget names its cause.
    private static String render(ClusterEffect.Submit submit) {
        return submit.kind() == ClusterModel.SubmitKind.WARNINGS
               ? "WARNINGS" + submit.transaction().mutations().stream().map(mutation -> mutation.key() + "=" + mutation.replacement()).toList()
               : submit.kind().name();
    }

    /// Interleaving B up to the late pair's eligibility: ready = {CORE_1} at the first reconcile, SUCCEEDED on CORE_1's first ACTIVE row.
    private static FsmHarness interleavingBFirstWave() {
        var h = leaderWithReady(Set.of(CORE_1));

        publish(h, blueprint());
        runNodes(h, Set.of(CORE_1));

        return h;
    }

    /// The late pair becomes eligible: the next reconcile derives their LOAD goals. `held` leaves the GOALS in flight (submitted, not applied).
    private static void latePairEligible(FsmHarness h, boolean held) {
        h.holdKinds = held ? Set.of(ClusterModel.SubmitKind.GOALS) : Set.of();
        h.seams = seamsOf(ALL);
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
    }

    /// Interleaving B + the stale-witness refusal of `refused` of the late pair's LOAD GOALS: the others are applied first, then the committed leader moves to a new
    /// value naming this node without the FSM hearing of it (the window the pre-submit self-check exists for), then the rest are applied and the applier refuses them;
    /// the FSM resubmits (the hold is lifted before the refusals settle, so a resubmission is applied).
    private static FsmHarness interleavingBWithStaleRefusal(int refused) {
        var h = interleavingBFirstWave();

        latePairEligible(h, true);
        var inFlight = new ArrayList<>(h.held.values());

        assertThat(inFlight).as("control: the late pair's two LOAD GOALS are in flight" + ledger(h)).hasSize(2);
        var accepted = inFlight.size() - refused;

        inFlight.stream().limit(accepted).forEach(submit -> h.settle(submit, h.applyHeld(submit.correlationId())));
        h.notifying = false;
        h.commitLeader(FsmHarness.SELF, 2L);
        h.notifying = true;
        h.holdKinds = Set.of();
        var settlements = inFlight.stream().skip(accepted).map(submit -> Map.entry(submit, h.applyHeld(submit.correlationId()))).toList();

        settlements.forEach(entry -> assertThat(entry.getValue()).as("control: the applier refuses a transaction under the old witness")
                                                                 .isInstanceOf(ClusterInput.Settlement.Refused.class));
        settlements.forEach(entry -> h.settle(entry.getKey(), entry.getValue()));
        h.drain();
        runNodes(h, Set.of(CORE_2, CORE_3));

        return h;
    }

    // -- A and B: the positive controls ---------------------------------------------------------------------------------------------------------------------
    /// Red when: a clean deploy with every node eligible at the first reconcile submits other than 1 TARGETS + 2 ROUTES + 6 GOALS + 1 SUCCEEDED (the ledger of
    /// the cluster runs, interleaving A, 5 of 6 runs).
    @Test
    void interleavingA_allThreeEligible_matchesTheBudget() {
        var h = leaderWithReady(ALL);

        publish(h, blueprint());
        runNodes(h, ALL);
        var byKind = submittedByKind(h);

        assertThat(byKind).as("by kind" + ledger(h)).isEqualTo(BUDGET);
        assertThat(total(byKind)).as("positive control: A totals the 10 of the cluster ledger" + ledger(h)).isEqualTo(BUDGET_TOTAL);
        assertThat(coreKinds(byKind)).isEqualTo(BUDGET_CORE_KINDS);
        assertThat(h.submits().size()).as("the Submit effects are the counter's producer").isEqualTo((int) total(byKind));
    }

    /// Red when: a clean deploy with one node eligible at the first reconcile, SUCCEEDED on its first ACTIVE row and the late pair placed at the next
    /// reconcile submits other than the budget (interleaving B, the run oxzcg0epyc95 of the cluster).
    @Test
    void interleavingB_oneEligibleThenTwo_matchesTheBudget() {
        var h = interleavingBFirstWave();
        var firstWave = submittedByKind(h);

        assertThat(firstWave).as("control: B's first wave is 1 TARGETS + 2 ROUTES + 2 GOALS + the SUCCEEDED on the first ACTIVE instance" + ledger(h))
                             .isEqualTo(Map.of("TARGETS", 1L, "ROUTES", 2L, "GOALS", 2L, "SUCCEEDED", 1L));
        latePairEligible(h, false);
        runNodes(h, Set.of(CORE_2, CORE_3));
        var byKind = submittedByKind(h);

        assertThat(byKind).as("by kind" + ledger(h)).isEqualTo(BUDGET);
        assertThat(total(byKind)).as("positive control: B totals the 10 of the cluster ledger" + ledger(h)).isEqualTo(BUDGET_TOTAL);
        assertThat(coreKinds(byKind)).isEqualTo(BUDGET_CORE_KINDS);
    }

    // -- B + a stale-witness refusal ------------------------------------------------------------------------------------------------------------------------
    /// R-5.7.2 / C-4152-1: a stale-witness resubmission is unbudgeted. Under B, one stale-witness refusal of the late pair's LOAD GOALS is resubmitted by the FSM
    /// (`Outbox.routeRefusal` -> `Outbox.direct` -> flush -> `Outbox.submitOne`, the counter producer) and counted under `resubmitted_witness_stale`, never
    /// under `submitted`: the leader's first submissions stay 6 GOALS and 10 transactions.
    ///
    /// Red when: the resubmission is counted as a first submission (`outcome=submitted`, 7 GOALS / 11), or is not counted at all (the resubmitted arm is 0).
    @Test
    void budget_bPlusOneStaleRefusal_holds() {
        assertBudgetHolds(interleavingBWithStaleRefusal(1), 1L);
    }

    /// R-5.7.2 / C-4152-1, both of the late pair's LOAD GOALS refused (a leader value moving stales every transaction in flight): both resubmissions are
    /// unbudgeted, the first submissions stay 6 GOALS and 10 transactions.
    ///
    /// Red when: either resubmission is counted as a first submission (8 GOALS / 12, or 7 / 11), or the resubmitted arm is not 2.
    @Test
    void budget_bPlusBothStaleRefused_holds() {
        assertBudgetHolds(interleavingBWithStaleRefusal(2), 2L);
    }

    /// R-5.7.2 / C-4152-1: only the stale-witness resubmission itself is unbudgeted. The SUCCEEDED transaction (a whole-draft kind, no pairs: a version refusal
    /// re-derives it through `Outbox.rederiveWhole` -> `draft.nextAttempt()`) is refused under a stale witness and resubmitted (`resubmitted_witness_stale`, 1);
    /// that resubmission is then refused for its version (the witness is current, `refused_version`) and re-derived. The re-derived resubmission is budgeted
    /// (`Outbox.submitOne` records the in-flight submission as DERIVED): `submitted` SUCCEEDED goes from 1 to 2 and the transactions from 10 to 11, while
    /// `resubmitted_witness_stale` stays at 1. (A GOALS draft carries pairs and is re-derived by pair, never through `nextAttempt()`: it cannot pin this.)
    ///
    /// Red when: the in-flight submission keeps its WITNESS_STALE provenance (the re-derived resubmission is counted under `resubmitted_witness_stale`, 2, and
    /// `submitted` SUCCEEDED stays 1, so the 7.1 counter under-counts), or the re-derived resubmission is not submitted at all.
    @Test
    void budget_bPlusStaleSucceededThenVersionRefusal_countsTheSecondResubmission() {
        var h = leaderWithReady(Set.of(CORE_1));

        publish(h, blueprint());
        h.holdKinds = Set.of(ClusterModel.SubmitKind.SUCCEEDED);
        runNodes(h, Set.of(CORE_1));
        var first = new ArrayList<>(h.held.values());

        assertThat(first).as("control: the SUCCEEDED transaction is in flight" + ledger(h)).hasSize(1);
        h.notifying = false;
        h.commitLeader(FsmHarness.SELF, 2L);
        h.notifying = true;
        var stale = h.applyHeld(first.getFirst().correlationId());

        assertThat(stale).as("control: the applier refuses it under the old witness").isInstanceOf(ClusterInput.Settlement.Refused.class);
        h.settle(first.getFirst(), stale);
        h.drain();
        var resubmission = new ArrayList<>(h.held.values());

        assertThat(resubmission).as("control: the WITNESS_STALE resubmission is in flight" + ledger(h)).hasSize(1);
        h.holdKinds = Set.of();
        h.settle(resubmission.getFirst(), h.refused(resubmission.getFirst()));
        h.drain();
        runNodes(h, Set.of(CORE_1));
        var byKind = submittedByKind(h);

        assertThat(resubmittedWitnessStale(h, "SUCCEEDED")).as("the stale refusal is resubmitted once, unbudgeted" + ledger(h)).isEqualTo(1L);
        assertThat(h.metricTotal("aether_deployment_fsm_submissions_total", tags -> "refused_version".equals(tags.get("outcome"))))
                .as("control: the resubmission is refused for its version" + ledger(h)).isEqualTo(1L);
        assertThat(byKind.get("SUCCEEDED")).as("the re-derived resubmission is budgeted: 2 SUCCEEDED" + ledger(h)).isEqualTo(2L);
        assertThat(total(byKind)).as("first wave of B (6) + the re-derived SUCCEEDED" + ledger(h)).isEqualTo(7L);
    }

    private static void assertBudgetHolds(FsmHarness h, long refusals) {
        var byKind = submittedByKind(h);

        assertThat(byKind).as("by kind" + ledger(h)).isEqualTo(BUDGET);
        assertThat(total(byKind)).as("design 7.1: 10 transactions" + ledger(h)).isEqualTo(BUDGET_TOTAL);
        assertThat(resubmittedWitnessStale(h)).as("each stale-witness refusal is resubmitted once, under its own outcome" + ledger(h)).isEqualTo(refusals);
    }

    /// `submissions_total{fsm=cluster,outcome=resubmitted_witness_stale}` of the GOALS kind: the unbudgeted resubmissions of R-5.7.2.
    private static long resubmittedWitnessStale(FsmHarness h) {
        return resubmittedWitnessStale(h, "GOALS");
    }

    private static long resubmittedWitnessStale(FsmHarness h, String kind) {
        return h.metricTotal("aether_deployment_fsm_submissions_total",
                             tags -> "cluster".equals(tags.get("fsm")) && "resubmitted_witness_stale".equals(tags.get("outcome")) && kind.equals(tags.get("kind")));
    }
}
