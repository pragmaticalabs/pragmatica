// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.RouteFixtures.*;

/// #4053, ruling C-E01-AUD (CTO, 2026-12-21): a deploy that lands before the readiness view lists a READY core raises the true
/// `placement-audience-empty` warning, and the next pass (view complete) closes it with `placement-audience-available`. The pair is
/// correct behaviour, not noise: the #3870 guard (Placement.emptyAudience) waits only on an unwired view (`none`); a view that is wired
/// (`some`) but lists no READY core is a genuinely empty audience. The forge E01 test gates its deploy on readiness instead
/// (Fsm2DeployE01Test); this class pins the early-deploy pair so that neither a hidden warning nor a debounce can land unnoticed.
class EarlyDeployAudienceWarningTest {
    private static final Set<NodeId> ALL = Set.of(CORE_1, CORE_2, CORE_3);
    private static final String OPEN = "open " + Warnings.EMPTY_AUDIENCE;
    private static final String CLOSE = "close " + Warnings.EMPTY_AUDIENCE + " by " + Recoveries.PLACEMENT_AUDIENCE_AVAILABLE;

    /// One warning row a WARNINGS submit wrote: the index of its submit, the key and the row (absent for a removal).
    private record Row(int submit, FsmWarningKey key, Option<FsmWarningValue> value) {
        static Row row(int submit, FsmWarningKey key, Option<FsmWarningValue> value) {
            return new Row(submit, key, value);
        }

        /// `placement-audience-available` is a recovery: Warnings.raise writes it as the closed row (`open=false`) of its opener's key.
        String transition() {
            return value.filter(FsmWarningValue::open)
                        .map(_ -> "open " + key.code())
                        .or(() -> "close " + key.code() + closedBy());
        }

        private String closedBy() {
            return value.filter(row -> row.message().contains("the audience is not empty"))
                        .map(_ -> " by " + Recoveries.PLACEMENT_AUDIENCE_AVAILABLE)
                        .or("");
        }

        @Override
        public String toString() {
            return "#" + submit + " " + key.asString() + "=" + value.map(FsmWarningValue::toString).or("<removed>");
        }
    }

    private static AppBlueprintValue blueprint() {
        var expanded = ExpandedBlueprint.expandedBlueprint(APP_ID, List.of(slice(ORDERS, 3, 1, Set.of())));

        return AppBlueprintValue.appBlueprintValue(expanded, false, "attempt-1", Map.of(ORDERS, List.of(LIST, GET_ONE)), 1L);
    }

    private static Seams seamsOf(Set<NodeId> ready) {
        return Seams.UNWIRED.withCountedCores(ALL).withReady(ready).withCoreView(Option.some(ALL));
    }

    private static void follow(FsmHarness h, Set<NodeId> nodes) {
        nodes.stream().sorted().forEach(node -> node(h, node, 11).follows(ORDERS));
        h.drain();
    }

    private static List<Row> warningRows(List<ClusterEffect.Submit> submits) {
        return IntStream.range(0, submits.size())
                        .filter(index -> submits.get(index).kind() == ClusterModel.SubmitKind.WARNINGS)
                        .boxed()
                        .flatMap(index -> rowsOf(index, submits.get(index)))
                        .toList();
    }

    private static Stream<Row> rowsOf(int index, ClusterEffect.Submit submit) {
        return submit.transaction()
                     .mutations()
                     .stream()
                     .filter(mutation -> mutation.key() instanceof FsmWarningKey)
                     .map(mutation -> Row.row(index,
                                              (FsmWarningKey) mutation.key(),
                                              mutation.replacement().filter(FsmWarningValue.class::isInstance)
                                                      .map(FsmWarningValue.class::cast)));
    }

    private static int firstGoals(List<ClusterEffect.Submit> submits) {
        return IntStream.range(0, submits.size())
                        .filter(index -> submits.get(index).kind() == ClusterModel.SubmitKind.GOALS)
                        .findFirst()
                        .orElse(-1);
    }

    /// Red when: the early deploy raises any other warning, opens or closes `placement-audience-empty` other than exactly once each and
    /// in that order (a product change that hides the true warning, or a debounce that swallows the pair, both land here), or the GOALS
    /// are not drafted once the audience is available.
    @Test
    void deployBeforeReadiness_opensAndClosesTheEmptyAudienceWarningOnce() {
        var h = FsmHarness.harness();
        h.commitLeader(FsmHarness.SELF, 1L);
        h.seams = seamsOf(Set.of());
        h.activate();
        publish(h, blueprint());
        h.seams = seamsOf(ALL);
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        follow(h, ALL);
        follow(h, ALL);
        ALL.stream().sorted().forEach(node -> publishRoutes(h, node));

        var submits = h.submits();
        var rows = warningRows(submits);
        var keys = rows.stream().map(Row::toString).collect(Collectors.joining(" | "));
        var goals = firstGoals(submits);

        assertThat(rows.stream().map(Row::transition).toList())
                .as("warning rows of an early deploy, in order: " + keys)
                .containsExactly(OPEN, CLOSE);
        assertThat(rows.stream().map(Row::key).distinct().toList())
                .as("one episode, one key: " + keys)
                .hasSize(1);
        assertThat(goals)
                .as("GOALS drafted after the audience became available (first GOALS submit after the opening WARNINGS #"
                    + rows.getFirst().submit() + "): " + keys)
                .isGreaterThan(rows.getFirst().submit());
    }
}
