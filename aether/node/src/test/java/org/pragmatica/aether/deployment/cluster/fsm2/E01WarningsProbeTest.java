// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;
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

/// #4053 second red shape (e01w1 probe, scratch): WARNINGS x2 in a clean E01 deploy. The deploy pass runs while the readiness view is wired
/// (`some`) but lists no counted core yet (peers have reported, none READY), the shape between `none` (#3870 guard, Placement.emptyAudience)
/// and the full view. Red when the leader submits any WARNINGS in that clean deploy.
class E01WarningsProbeTest {
    private static final Set<NodeId> ALL = Set.of(CORE_1, CORE_2, CORE_3);

    private static AppBlueprintValue blueprint() {
        var expanded = ExpandedBlueprint.expandedBlueprint(APP_ID, List.of(slice(ORDERS, 3, 1, Set.of())));

        return AppBlueprintValue.appBlueprintValue(expanded, false, "attempt-1", Map.of(ORDERS, List.of(LIST, GET_ONE)));
    }

    private static Seams seamsOf(Set<NodeId> ready) {
        return Seams.UNWIRED.withCountedCores(ALL).withReady(ready).withCoreView(Option.some(ALL));
    }

    private static void follow(FsmHarness h, Set<NodeId> nodes) {
        nodes.stream().sorted().forEach(node -> node(h, node, 11).follows(ORDERS));
        h.drain();
    }

    private static String warnings(FsmHarness h) {
        return h.submits()
                .stream()
                .filter(submit -> submit.kind() == ClusterModel.SubmitKind.WARNINGS)
                .map(submit -> submit.transaction().mutations().stream().map(m -> m.key() + "=" + m.replacement()).toList().toString())
                .collect(Collectors.joining(" | "));
    }

    /// Red when: the deploy pass on a wired-but-empty readiness view raises a warning that the next pass (view complete) closes.
    @Test
    void cleanDeploy_readyViewWiredButEmptyAtDeployPass_submitsNoWarnings() {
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

        var warningSubmits = h.submits().stream().filter(submit -> submit.kind() == ClusterModel.SubmitKind.WARNINGS).count();

        assertThat(warningSubmits).as("WARNINGS submitted in a clean deploy: " + warnings(h)).isZero();
    }
}
