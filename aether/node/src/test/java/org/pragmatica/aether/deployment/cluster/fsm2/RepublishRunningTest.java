// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;


/// A republish that moves a slice to another version and also declares a slice of another application is refused and rolled back; the version that
/// runs keeps its routes, because the slice's committed target still names it.
class RepublishRunningTest {
    private static final BlueprintId APP = blueprintId("org.example:app:1.0.0");
    private static final BlueprintId APP_V2 = blueprintId("org.example:app:2.0.0");
    private static final BlueprintId HOLDER = blueprintId("org.example:holder:1.0.0");
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final String REPUBLISHED = "attempt-2";
    private static final String LATER = "attempt-3";
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final List<Artifact> VERSIONS = List.of(ORDERS, ORDERS_V2, ORDERS_V3);

    private static final List<DeclaredRoute> ROUTES = List.of(DeclaredRoute.declaredRoute("GET", "/orders"));

    /// The running version is published again after the refusal: it is accepted, its route is live at the new attempt and the deployment succeeds.
    @Test
    void theRunningVersionPublishedAgain_succeeds() {
        var h = runningThenRefused();

        settleDown(h);
        publishRunningAgain(h);
        assertTheRunningVersionIsRestored(h);
    }

    /// The same under a new leader, which reads the version the rollback put back from the store.
    @Test
    void theRunningVersionPublishedAgain_succeedsAfterALeaderChange() {
        var h = runningThenRefused();

        newLeader(h);
        settleDown(h);
        publishRunningAgain(h);
        assertTheRunningVersionIsRestored(h);
    }

    private static void publishRunningAgain(FsmHarness h) {
        publish(h,
                version(APP, LATER, Map.of(ORDERS, ROUTES), slice(ORDERS, 3, 1, Set.of())),
                stored(h));
        settleDown(h);
    }

    private static void assertTheRunningVersionIsRestored(FsmHarness h) {
        assertThat(rows(h)).as("the route rows").isEqualTo(Map.of("1.0.0", "Published at " + LATER));
        assertThat(running(h, ORDERS)).as("the instances of the running version").hasSize(3);
        assertThat(h.store.getTyped(new DeploymentOutcomeKey(APP),
                                    DeploymentOutcomeValue.class)
                          .map(outcome -> outcome.status() + " for " + outcome.attemptId())).as("the outcome")
                  .isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED + " for " + LATER));
    }

    private static FsmHarness running() {
        var h = active();

        publish(h,
                blueprint(HOLDER.asString(), false, "holder", slice(BILLING, 1, 1, Set.of())));
        publish(h,
                version(APP, ATTEMPT, Map.of(ORDERS, ROUTES), slice(ORDERS, 3, 1, Set.of())));
        follow(h, 20);
        assertThat(running(h, ORDERS)).as("control: three instances run").hasSize(3);
        assertThat(rows(h)).as("control: the route is live").isEqualTo(Map.of("1.0.0", "Published at " + ATTEMPT));

        return h;
    }

    private static FsmHarness runningThenRefused() {
        var h = running();

        refuse(h, REPUBLISHED, ORDERS_V2);
        follow(h, 20);
        assertThat(running(h, ORDERS)).as("control: the instances run on").hasSize(3);

        return h;
    }

    /// The application's next version: its slice at another version, and the slice the holder has.
    private static void refuse(FsmHarness h, String attempt, Artifact orders) {
        var republished = version(APP,
                                  attempt,
                                  Map.of(orders, ROUTES),
                                  slice(orders, 3, 1, Set.of()),
                                  slice(BILLING, 1, 1, Set.of()));

        var before = stored(h);

        h.clearLog();
        publish(h, republished, before);
        assertThat(h.warns("blueprint-rejected")).as("control: the republish is refused").isNotEmpty();
        assertThat(stored(h).map(AppBlueprintValue::blueprint)).as("control: the running content is stored again").isEqualTo(before.map(AppBlueprintValue::blueprint));
    }

    private static AppBlueprintValue version(BlueprintId id,
                                             String attempt,
                                             Map<Artifact, List<DeclaredRoute>> routes,
                                             ResolvedSlice... slices) {
        var value = blueprint(id.asString(), false, attempt, slices);

        return AppBlueprintValue.appBlueprintValue(value.blueprint(), false, attempt, routes, value.publishedAt());
    }

    private static Option<AppBlueprintValue> stored(FsmHarness h) {
        return h.store.getTyped(new AppBlueprintKey(APP), AppBlueprintValue.class);
    }

    /// Every committed route row, by the slice version it is for.
    private static Map<String, String> rows(FsmHarness h) {
        var rows = new TreeMap<String, String>();

        h.store.forEach(DeclaredRouteKey.class,
                        DeclaredRouteValue.class,
                        (key, row) -> rows.put(key.artifact().version().withQualifier(),
                                               row.state().getClass().getSimpleName() + " at " + row.attemptId()));

        return rows;
    }

    private static List<NodeId> running(FsmHarness h, Artifact artifact) {
        return CORES.stream()
                    .filter(core -> h.store.getTyped(new SliceObservedKey(core, artifact),
                                                     SliceObservedValue.class)
                                           .filter(row -> row.state() == SliceObservedState.ACTIVE)
                                           .isPresent())
                    .toList();
    }

    private static void newLeader(FsmHarness h) {
        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        h.advanceBySeconds(120);
    }

    /// Long enough for every deadline and re-send bound to pass.
    private static void settleDown(FsmHarness h) {
        follow(h, 60);
        h.advanceBySeconds(900);
        follow(h, 5);
    }

    private static void follow(FsmHarness h, int rounds) {
        for (var round = 0; round < rounds; round++) {
            CORES.forEach(core -> node(h, core, 11).follows(ORDERS)
                                      .follows(ORDERS_V2)
                                      .follows(ORDERS_V3)
                                      .follows(BILLING));
            VERSIONS.forEach(artifact -> publishRoutes(h, artifact));
            h.drain();
            h.advanceBySeconds(5);
        }
    }

    private static void publishRoutes(FsmHarness h, Artifact artifact) {
        running(h, artifact).stream()
               .filter(core -> h.store.get(new NodeRoutesKey(core, artifact))
                                      .isEmpty())
               .forEach(core -> RouteFixtures.publishRoutes(h, core, artifact));
    }
}
