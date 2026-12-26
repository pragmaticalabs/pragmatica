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
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;


/// A republish that moves a slice to another version and also declares a slice of another application is refused and rolled back; the version that
/// runs keeps its routes, because the slice's committed target still names it.
class RefusedUpgradeTest {
    private static final BlueprintId APP = blueprintId("org.example:app:1.0.0");
    private static final BlueprintId APP_V2 = blueprintId("org.example:app:2.0.0");
    private static final BlueprintId HOLDER = blueprintId("org.example:holder:1.0.0");
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final String REPUBLISHED = "attempt-2";
    private static final String LATER = "attempt-3";
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final List<Artifact> VERSIONS = List.of(ORDERS, ORDERS_V2, ORDERS_V3);

    private static final List<DeclaredRoute> ROUTES = List.of(DeclaredRoute.declaredRoute("GET", "/orders"));

    /// The committed target names the version that runs, so its route stays live and the refused version's does not become live.
    @Test
    void theRunningVersion_keepsItsRoute() {
        var h = runningThenRefused();

        settleDown(h);
        assertOnlyTheRunningVersionIsLive(h);
    }

    /// A new leader reads the same target and the same rows from the store, so it keeps the same route.
    @Test
    void theRunningVersion_keepsItsRouteAfterALeaderChange() {
        var h = runningThenRefused();

        newLeader(h);
        settleDown(h);
        assertOnlyTheRunningVersionIsLive(h);
    }

    /// The rollback has not committed, so the refused version is the stored one, for this leader and for the next, which reads it from the store.
    @ParameterizedTest(name = "leader change: {0}")
    @ValueSource(booleans = {false, true})
    void theRunningVersion_keepsItsRouteWhileTheRollbackIsInFlight(boolean leaderLost) {
        var h = running();
        var refused = refused(REPUBLISHED, ORDERS_V2);

        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        publish(h, refused, stored(h));
        if (leaderLost) {
            newLeader(h);
        }

        follow(h, 20);
        assertThat(stored(h)).as("control: the refused version is stored").isEqualTo(Option.some(refused));
        assertThat(rows(h)).as("the route rows").isEqualTo(Map.of("1.0.0", "Published at " + ATTEMPT));
        assertThat(running(h, ORDERS)).as("the instances of the running version").hasSize(3);
        assertThat(targetVersion(h)).as("the committed target").isEqualTo(Option.some("1.0.0"));
    }

    /// The lost instance is replaced by one of the version the target names, and the route of that version stays live throughout.
    @Test
    void theRunningVersion_keepsItsRouteAfterALostInstance() {
        var h = runningThenRefused();

        lose(h, CORE_1);
        assertThat(running(h, ORDERS)).as("control: one instance is lost").hasSize(2);
        settleDown(h);
        assertOnlyTheRunningVersionIsLive(h);
    }

    /// The target names neither refused version, so no row of either is left and the running version's stays.
    @Test
    void aSecondRefusal_leavesOnlyTheRowOfTheRunningVersion() {
        var h = runningThenRefused();

        refuse(h, LATER, ORDERS_V3);
        settleDown(h);
        assertThat(rows(h)).as("the route rows")
                  .isEqualTo(Map.of("1.0.0", "Published at attempt-3"));
    }

    /// The target follows the accepted version, so the earlier version's row goes and only the accepted version's route is live.
    @Test
    void theNextAcceptedVersion_replacesTheRoute() {
        var h = runningThenRefused();

        publishTheNextVersion(h);
        assertOnlyTheAcceptedVersionIsLive(h);
    }

    /// A leader change between the refusal and the accepted version ends in the same state.
    @Test
    void theNextAcceptedVersionAfterALeaderChange_replacesTheRoute() {
        var h = runningThenRefused();

        newLeader(h);
        settleDown(h);
        assertOnlyTheRunningVersionIsLive(h);
        publishTheNextVersion(h);
        assertOnlyTheAcceptedVersionIsLive(h);
    }

    /// Only a refused blueprint keeps rows its stored version does not declare: an accepted one replaces them before its target commits.
    @Test
    void anAcceptedVersion_replacesTheRowBeforeItsTargetCommits() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        publish(h,
                version(APP, REPUBLISHED, Map.of(ORDERS_V2, ROUTES), slice(ORDERS_V2, 3, 1, Set.of())),
                stored(h));
        assertThat(targetVersion(h)).as("control: the target names the earlier version").isEqualTo(Option.some("1.0.0"));
        assertThat(rows(h)).as("the route rows").isEqualTo(Map.of("2.0.0", "Declared at attempt-2"));
    }

    /// Another version of the application takes the slice over and declares no route. The running version is stored and declares the route, so its row
    /// stays, with a refused republish before that and without one: the rollback leaves nothing of the refusal behind.
    @ParameterizedTest(name = "refused republish before: {0}")
    @ValueSource(booleans = {false, true})
    void aSliceAnotherVersionTakesOver_endsAsWithoutARefusal(boolean refusedBefore) {
        var h = refusedBefore ? runningThenRefused() : running();

        publish(h,
                version(APP_V2, LATER, Map.of(), slice(ORDERS, 3, 1, Set.of())));
        settleDown(h);
        assertThat(target(h).map(SliceTargetValue::owningBlueprint)).as("control: the target names the other version")
                  .isEqualTo(Option.some(APP_V2));
        assertThat(rows(h)).as("the route rows")
                  .isEqualTo(Map.of("1.0.0", "Published at " + (refusedBefore ? REPUBLISHED : ATTEMPT)));
        assertThat(running(h, ORDERS)).as("the instances").hasSize(3);
    }

    /// A deleted application has no route, whichever version was stored when it was deleted.
    @Test
    void theDeletedApplication_leavesNoRouteRow() {
        var h = runningThenRefused();

        deleteTheApplication(h);
        assertThat(rows(h)).as("the route rows").isEmpty();
    }

    /// A new leader removes the rows of a deleted application too, the one the refused publish left included.
    @Test
    void theDeletedApplicationAfterALeaderChange_leavesNoRouteRow() {
        var h = runningThenRefused();

        newLeader(h);
        settleDown(h);
        assertOnlyTheRunningVersionIsLive(h);
        deleteTheApplication(h);
        assertThat(rows(h)).as("the route rows").isEmpty();
    }

    private static void publishTheNextVersion(FsmHarness h) {
        publish(h,
                version(APP, LATER, Map.of(ORDERS_V2, ROUTES), slice(ORDERS_V2, 3, 1, Set.of())),
                stored(h));
        settleDown(h);
    }

    private static void deleteTheApplication(FsmHarness h) {
        h.seedRemove(new AppBlueprintKey(APP));
        h.drain();
        settleDown(h);
    }

    private static void assertOnlyTheAcceptedVersionIsLive(FsmHarness h) {
        assertThat(rows(h)).as("the route rows").isEqualTo(Map.of("2.0.0", "Published at attempt-3"));
        assertThat(running(h, ORDERS_V2)).as("the instances of the accepted version").hasSize(3);
        assertThat(running(h, ORDERS)).as("the instances of the earlier version").isEmpty();
    }

    private static void assertOnlyTheRunningVersionIsLive(FsmHarness h) {
        assertThat(rows(h)).as("the route row of the running version").containsEntry("1.0.0", "Published at " + REPUBLISHED);
        assertThat(rows(h).getOrDefault("2.0.0", "none")).as("the route row of the refused version")
                  .doesNotStartWith("Published");
        assertThat(running(h, ORDERS)).as("the instances of the running version").hasSize(3);
        assertThat(running(h, ORDERS_V2)).as("the instances of the refused version").isEmpty();
        assertThat(targetVersion(h)).as("the committed target").isEqualTo(Option.some("1.0.0"));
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

    /// The refused republish and its rollback, both committed.
    private static void refuse(FsmHarness h, String attempt, Artifact orders) {
        var before = stored(h);

        h.clearLog();
        publish(h, refused(attempt, orders), before);
        assertThat(h.warns("blueprint-rejected")).as("control: the republish is refused").isNotEmpty();
        assertThat(stored(h).map(AppBlueprintValue::blueprint)).as("control: the running content is stored again").isEqualTo(before.map(AppBlueprintValue::blueprint));
    }

    /// The application's next version: its slice at another version, and the slice the holder has.
    private static AppBlueprintValue refused(String attempt, Artifact orders) {
        return version(APP, attempt, Map.of(orders, ROUTES), slice(orders, 3, 1, Set.of()), slice(BILLING, 1, 1, Set.of()));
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

    private static Option<SliceTargetValue> target(FsmHarness h) {
        return h.store.getTyped(new SliceTargetKey(ORDERS.base()), SliceTargetValue.class);
    }

    private static Option<String> targetVersion(FsmHarness h) {
        return target(h).map(value -> value.currentVersion()
                                           .withQualifier());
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

    /// The node lost the slice: its goal, its state and its routes are gone.
    private static void lose(FsmHarness h, NodeId core) {
        h.seedRemove(new SliceDesiredKey(core, ORDERS));
        h.seedRemove(new SliceObservedKey(core, ORDERS));
        h.seedRemove(new NodeRoutesKey(core, ORDERS));
        h.drain();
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
