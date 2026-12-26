// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/// A republish that also declares a slice of another application is refused and stored; the application keeps running and stays the leader's to
/// write and to repair, because what the leader holds follows from the store: the stored version, and the slices whose committed target names it.
class RefusedRepublishTest {
    private static final BlueprintId APP = blueprintId("org.example:app:1.0.0");
    private static final BlueprintId APP_V2 = blueprintId("org.example:app:2.0.0");
    private static final BlueprintId HOLDER = blueprintId("org.example:holder:1.0.0");
    private static final String REPUBLISHED = "attempt-2";
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final DeclaredRoute ROUTE = DeclaredRoute.declaredRoute("GET", "/orders");
    private static final DeclaredRoute NEW_ROUTE = DeclaredRoute.declaredRoute("GET", "/orders/{id}");
    private static final String ONLY_NEW_ROUTE_LIVE = "/orders: none, /orders/{id}: Published at attempt-2";

    /// The stored version declares the new route for a slice the application keeps, so the new route is live and the old one is gone.
    @Test
    void aChangedRoute_isLive() {
        var h = runningThenRefused(NEW_ROUTE);

        settleDown(h);

        assertThat(routes(h)).as("the live route").isEqualTo(ONLY_NEW_ROUTE_LIVE);
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// Repairing a lost instance does not depend on the refused publish, so the new route is live and three instances run.
    @Test
    void aChangedRoute_isLiveAfterALostInstance() {
        var h = runningThenRefused(NEW_ROUTE);

        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        settleDown(h);

        assertThat(routes(h)).as("the live route").isEqualTo(ONLY_NEW_ROUTE_LIVE);
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// A new leader reads the same store, so the route row is present and it is the new route's.
    @Test
    void aChangedRoute_isLiveAfterALeaderChange() {
        var h = runningThenRefused(NEW_ROUTE);

        newLeader(h);
        settleDown(h);

        assertThat(routes(h)).as("the live route").isEqualTo(ONLY_NEW_ROUTE_LIVE);
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// The refused version declares another route, and the rollback that gives the running version back has not committed yet. Red when: the leader
    /// compares the route rows with the refused version meanwhile, so the route of the instances that run is removed.
    @Test
    void aChangedRoute_whileTheRollbackIsInFlight_theRouteOfTheRunningVersionStaysLive() {
        var h = running(ROUTE);

        h.holdKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK);
        refuse(h, NEW_ROUTE);
        follow(h, 2);

        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("control: the rollback is sent").hasSize(1);
        assertThat(stored(h)).as("control: it has not committed").isEqualTo(Option.some(republished(NEW_ROUTE)));
        assertThat(routes(h)).as("the routes").isEqualTo("/orders: Published at " + ATTEMPT + ", /orders/{id}: none");
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// The slice and its route are the same in both versions, so nothing that runs is replaced or removed.
    @Test
    void anUnchangedRoute_leavesRowsGoalsAndInstancesAlone() {
        var h = running(ROUTE);
        var before = goalsAndInstances(h);

        refuse(h, ROUTE);
        settleDown(h);

        assertUntouched(h, before);
    }

    /// The new leader finds the slice's committed target naming the application, so nothing that runs is replaced or removed.
    @Test
    void anUnchangedRoute_leavesRowsGoalsAndInstancesAloneAfterALeaderChange() {
        var h = running(ROUTE);
        var before = goalsAndInstances(h);

        refuse(h, ROUTE);
        newLeader(h);
        settleDown(h);

        assertUntouched(h, before);
    }

    /// What the leader holds follows from the store alone, so a leader that saw the refusal and one that did not hold the same.
    @Test
    void theLeaderState_isTheSameWithAndWithoutALeaderChange() {
        var kept = runningThenRefused(ROUTE);
        var changed = runningThenRefused(ROUTE);

        kept.advanceBySeconds(120);
        newLeader(changed);
        settleDown(kept);
        settleDown(changed);

        assertThat(leaderState(changed)).as("after a leader change, against no leader change").isEqualTo(leaderState(kept));
        assertThat(kept.model().blueprints.get(APP)).as("the mirror is the stored version").isEqualTo(stored(kept));
        assertThat(leaderState(kept).claims()).as("a slice belongs to the blueprint its committed target names")
                                              .isEqualTo(Map.of(ORDERS, List.of(APP), BILLING, List.of(HOLDER)));
    }

    /// The first target put witnesses the blueprint it was sent under, so after the refused republish it is refused once and a later one commits.
    @Test
    void aTargetPutInFlightAtTheRepublish_commitsWhenSentAgain() {
        var h = active();

        publish(h, blueprint(HOLDER.asString(), false, "holder", slice(BILLING, 1, 1, Set.of())));
        follow(h, 10);
        assertThat(targetOwner(h, BILLING)).as("control: the holder is deployed").isEqualTo(Option.some(HOLDER));
        h.clearLog();
        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, version(ATTEMPT, ROUTE, slice(ORDERS, 3, 1, Set.of())));
        var first = h.submits(SubmitKind.TARGETS).getFirst();

        h.policy = FsmHarness.SettlePolicy.APPLY;
        refuse(h, ROUTE);
        var verdict = h.applyHeld(first.correlationId());

        assertThat(verdict).as("control: the put in flight is refused").isInstanceOf(Settlement.Refused.class);
        h.settleHeld(first, verdict);
        h.clearLog();
        h.advanceBySeconds(900);

        assertThat(h.submits(SubmitKind.TARGETS)).as("control: the put is sent again").isNotEmpty();
        assertThat(targetOwner(h, BILLING)).as("control: the holder keeps its slice").isEqualTo(Option.some(HOLDER));
        assertThat(targetOwner(h, ORDERS)).as("the target commits").isEqualTo(Option.some(APP));
    }

    /// The rollback writes the target of the version whose republish was refused, so its witness has to be that version as stored.
    @Test
    void aRollbackToTheRepublishedVersion_commits() {
        var h = leader(DeploymentAtomicity.ALL_OR_NOTHING, 0.0, CORE_1, CORE_2, CORE_3).activate();

        deploy(h, ROUTE);
        refuse(h, ROUTE);
        follow(h, 10);
        publish(h, blueprint(APP_V2.asString(), false, "attempt-3", slice(ORDERS_V2, 3, 1, Set.of())), stored(h));
        assertThat(targetVersion(h)).as("control: the next version has the target").isEqualTo(Option.some("2.0.0"));
        node(h, CORE_1, 11).fails(ORDERS_V2, true);
        h.drain();
        h.advanceBySeconds(900);

        assertThat(h.submits(SubmitKind.ROLLBACK)).as("control: a rollback is sent").isNotEmpty();
        assertThat(targetVersion(h)).as("the rollback commits").isEqualTo(Option.some("1.0.0"));
    }

    /// The committed target names the application, so a new leader counts the slice as the application's.
    @Test
    void afterALeaderChange_theApplicationClaimsItsSlice() {
        var h = runningThenRefused(ROUTE);

        assertThat(claimants(h, ORDERS)).as("control: claimed before the leader change").contains(APP);
        newLeader(h);

        assertThat(claimants(h, ORDERS)).as("claimed after the leader change").contains(APP);
    }

    /// The stored version declares the route of a slice the application keeps, so its row is present under a new leader.
    @Test
    void afterALeaderChange_theRouteRowIsPresent() {
        var h = runningThenRefused(ROUTE);

        newLeader(h);
        follow(h, 60);

        assertThat(row(h, ROUTE).isPresent()).as("the route row").isTrue();
    }

    /// A refused publish removes nothing, so the instances run on under a new leader.
    @Test
    void afterALeaderChange_theInstancesRunOn() {
        var h = runningThenRefused(ROUTE);

        newLeader(h);
        follow(h, 60);

        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// The slice still belongs to the application, so a new leader replaces an instance it loses.
    @Test
    void afterALeaderChange_aLostInstanceIsReplaced() {
        var h = runningThenRefused(ROUTE);

        newLeader(h);
        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        follow(h, 60);

        assertThat(running(h)).as("the instances after the loss").hasSize(3);
    }

    /// The goal write witnesses the stored version, so the leader that refused the republish replaces a lost instance as well.
    @Test
    void withoutALeaderChange_aLostInstanceIsReplaced() {
        var h = runningThenRefused(ROUTE);

        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        follow(h, 60);

        assertThat(running(h)).as("the instances after the loss").hasSize(3);
    }

    /// The republish is stored before the holder's target commits and is refused after it; the application's own target is committed throughout, so
    /// a lost instance is replaced.
    @Test
    void aRepublishRacingTheHoldersTarget_aLostInstanceIsReplaced() {
        var h = active();

        publish(h, version(ATTEMPT, ROUTE, slice(ORDERS, 3, 1, Set.of())));
        follow(h, 20);
        assertThat(running(h)).as("control: three instances run").hasSize(3);
        h.holdKinds = Set.of(SubmitKind.TARGETS);
        publish(h, blueprint(HOLDER.asString(), false, "holder", slice(BILLING, 1, 1, Set.of())));
        assertThat(targetOwner(h, BILLING)).as("control: the holder's target is not committed at the republish").isEqualTo(Option.none());
        var republished = republished(ROUTE);

        publish(h, republished, stored(h));
        h.holdKinds = Set.of();
        List.copyOf(h.held.values())
            .forEach(submit -> h.settleHeld(submit, h.applyHeld(submit.correlationId())));
        follow(h, 20);
        assertRefusedAndStored(h, republished);
        assertThat(targetOwner(h, BILLING)).as("control: the holder's target is committed").isEqualTo(Option.some(HOLDER));
        assertThat(running(h)).as("control: the instances run on").hasSize(3);
        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        follow(h, 60);

        assertThat(running(h)).as("the instances after the loss").hasSize(3);
    }

    /// The mirror of both blueprints, the claimants and owner of both slices, their committed targets, the route row and the running instances.
    private record LeaderState(List<Option<AppBlueprintValue>> mirror,
                               Map<Artifact, List<BlueprintId>> claims,
                               List<Option<BlueprintId>> owners,
                               List<Option<AetherValue>> targets,
                               Option<DeclaredRouteValue> route,
                               List<NodeId> running) {}

    private static LeaderState leaderState(FsmHarness h) {
        var m = h.model();

        return new LeaderState(List.of(m.blueprints.get(APP), m.blueprints.get(HOLDER)),
                               Map.of(ORDERS, claimants(h, ORDERS), BILLING, claimants(h, BILLING)),
                               List.of(m.ownerByBase.get(ORDERS.base()), m.ownerByBase.get(BILLING.base())),
                               List.of(h.store.get(new SliceTargetKey(ORDERS.base())), h.store.get(new SliceTargetKey(BILLING.base()))),
                               row(h, ROUTE),
                               running(h));
    }

    private static void assertUntouched(FsmHarness h, List<Option<AetherValue>> before) {
        assertThat(h.mutations(DeclaredRouteKey.class)).as("no route row is removed").noneMatch(KVCommand.Remove.class::isInstance);
        assertThat(state(h, ROUTE)).as("the route is live").startsWith("Published");
        assertThat(goalsAndInstances(h)).as("the goals and the instances").isEqualTo(before);
    }

    private static FsmHarness running(DeclaredRoute route) {
        var h = active();

        deploy(h, route);

        return h;
    }

    private static FsmHarness runningThenRefused(DeclaredRoute route) {
        var h = running(ROUTE);

        refuse(h, route);
        follow(h, 20);
        assertThat(running(h)).as("control: the instances run on").hasSize(3);

        return h;
    }

    private static void deploy(FsmHarness h, DeclaredRoute route) {
        publish(h, blueprint(HOLDER.asString(), false, "holder", slice(BILLING, 1, 1, Set.of())));
        publish(h, version(ATTEMPT, route, slice(ORDERS, 3, 1, Set.of())));
        follow(h, 20);
        assertThat(running(h)).as("control: three instances run").hasSize(3);
        assertThat(state(h, route)).as("control: the route is live").isEqualTo("Published at " + ATTEMPT);
    }

    private static void refuse(FsmHarness h, DeclaredRoute route) {
        var republished = republished(route);

        h.clearLog();
        publish(h, republished, stored(h));
        assertRefusedAndStored(h, republished);
    }

    private static void assertRefusedAndStored(FsmHarness h, AppBlueprintValue republished) {
        assertThat(h.warns("blueprint-rejected")).as("control: the republish is refused").isNotEmpty();
        assertThat(stored(h)).as("control: the refused version is stored").isEqualTo(Option.some(republished));
    }

    /// The application's next version: its own slice as before, and the slice the holder has.
    private static AppBlueprintValue republished(DeclaredRoute route) {
        return version(REPUBLISHED, route, slice(ORDERS, 3, 1, Set.of()), slice(BILLING, 1, 1, Set.of()));
    }

    private static AppBlueprintValue version(String attempt, DeclaredRoute route, ResolvedSlice... slices) {
        var value = blueprint(APP.asString(), false, attempt, slices);

        return AppBlueprintValue.appBlueprintValue(value.blueprint(), false, attempt, Map.of(ORDERS, List.of(route)), value.publishedAt());
    }

    private static Option<AppBlueprintValue> stored(FsmHarness h) {
        return h.store.getTyped(new AppBlueprintKey(APP), AppBlueprintValue.class);
    }

    private static List<BlueprintId> claimants(FsmHarness h, Artifact artifact) {
        return Idx.members(h.model().blueprintsByArtifact, artifact).toList();
    }

    private static Option<BlueprintId> targetOwner(FsmHarness h, Artifact artifact) {
        return target(h, artifact).map(SliceTargetValue::owningBlueprint);
    }

    private static Option<String> targetVersion(FsmHarness h) {
        return target(h, ORDERS).map(value -> value.currentVersion().withQualifier());
    }

    private static Option<SliceTargetValue> target(FsmHarness h, Artifact artifact) {
        return h.store.getTyped(new SliceTargetKey(artifact.base()), SliceTargetValue.class);
    }

    private static String routes(FsmHarness h) {
        return "/orders: " + state(h, ROUTE) + ", /orders/{id}: " + state(h, NEW_ROUTE);
    }

    private static String state(FsmHarness h, DeclaredRoute route) {
        return row(h, route).map(row -> row.state().getClass().getSimpleName() + " at " + row.attemptId())
                            .or("none");
    }

    private static Option<DeclaredRouteValue> row(FsmHarness h, DeclaredRoute route) {
        return h.store.getTyped(RouteFixtures.key(route), DeclaredRouteValue.class);
    }

    private static List<Option<AetherValue>> goalsAndInstances(FsmHarness h) {
        return CORES.stream()
                    .flatMap(core -> List.of(h.store.get(new SliceDesiredKey(core, ORDERS)), h.store.get(new SliceObservedKey(core, ORDERS))).stream())
                    .toList();
    }

    private static List<NodeId> running(FsmHarness h) {
        return CORES.stream()
                    .filter(core -> h.store.getTyped(new SliceObservedKey(core, ORDERS), SliceObservedValue.class)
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
            CORES.forEach(core -> node(h, core, 11).follows(ORDERS).follows(BILLING));
            running(h).stream()
                      .filter(core -> h.store.get(new NodeRoutesKey(core, ORDERS)).isEmpty())
                      .forEach(core -> RouteFixtures.publishRoutes(h, core));
            h.drain();
            h.advanceBySeconds(5);
        }
    }
}
