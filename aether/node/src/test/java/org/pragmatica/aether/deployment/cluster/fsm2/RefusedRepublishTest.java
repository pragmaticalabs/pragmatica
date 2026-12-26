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
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

/// A republish that also declares a slice of another application is refused, and its rollback puts the running version back: the stored blueprint, the
/// target and the live route are the running version's, with and without a leader change, and the leader repairs what is lost once that commits.
class RefusedRepublishTest {
    private static final BlueprintId APP = blueprintId("org.example:app:1.0.0");
    private static final BlueprintId APP_V2 = blueprintId("org.example:app:2.0.0");
    private static final BlueprintId HOLDER = blueprintId("org.example:holder:1.0.0");
    private static final String REPUBLISHED = "attempt-2";
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final DeclaredRoute ROUTE = DeclaredRoute.declaredRoute("GET", "/orders");
    private static final DeclaredRoute NEW_ROUTE = DeclaredRoute.declaredRoute("GET", "/orders/{id}");
    private static final String ONLY_OLD_ROUTE_LIVE = "/orders: Published at attempt-2, /orders/{id}: none";

    /// The live routes are those of the version the committed target runs, which the rollback gives back; the refused version writes none.
    @Test
    void aChangedRoute_theOldRouteIsLive() {
        var h = running(ROUTE);
        var before = stored(h);
        var target = runningTarget(h);

        publishRefused(h, NEW_ROUTE);
        settleDown(h);

        assertOldRouteLive(h);
        assertThat(runningTarget(h)).as("the target").isEqualTo(target);
        assertRolledBack(h, before);
    }

    /// The instance is lost while the rollback is in flight. It is replaced once the rollback has committed, and the old route stays live.
    @Test
    void aChangedRoute_theOldRouteIsLiveAfterALostInstance() {
        var h = running(ROUTE);
        var before = stored(h);

        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        publishRefused(h, NEW_ROUTE);
        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        assertThat(stored(h)).as("control: the rollback has not committed").isEqualTo(Option.some(republished(NEW_ROUTE)));
        commitHeld(h);
        settleDown(h);

        assertOldRouteLive(h);
        assertRolledBack(h, before);
    }

    /// The leader is lost after the rollback has committed, or with the rollback in flight: then the new leader finds the refused version stored and
    /// rolls it back itself.
    @ParameterizedTest(name = "rollback in flight: {0}")
    @ValueSource(booleans = {false, true})
    void aChangedRoute_theOldRouteIsLiveAfterALeaderChange(boolean inFlight) {
        var h = refusedThenNewLeader(NEW_ROUTE, inFlight);

        settleDown(h);

        assertOldRouteLive(h);
        assertThat(stored(h)).as("the stored version is the running one")
                             .isEqualTo(Option.some(version(REPUBLISHED, ROUTE, slice(ORDERS, 3, 1, Set.of()))));
    }

    /// The refused publish also moves the slice to its next version, under the same blueprint id or under the next one.
    @ParameterizedTest
    @EnumSource(NextVersion.class)
    void anotherSliceVersion_theRunningVersionStays(NextVersion next) {
        var h = running(ROUTE);
        var before = stored(h);
        var target = runningTarget(h);

        h.clearLog();
        publish(h, next.refused(), before);
        assertThat(h.warns("blueprint-rejected")).as("control: the republish is refused").isNotEmpty();
        settleDown(h);

        assertThat(stored(h)).as("the stored version").isEqualTo(next == NextVersion.SAME_ID ? underRefusedAttempt(before) : before);
        assertThat(h.store.get(new AppBlueprintKey(APP_V2))).as("the refused id").isEqualTo(Option.none());
        assertThat(runningTarget(h)).as("the target").isEqualTo(target);
        assertThat(CORES).as("no goal for the refused slice version").allMatch(core -> h.store.get(new SliceDesiredKey(core, ORDERS_V2)).isEmpty());
        assertThat(state(h, ROUTE)).as("the old route").startsWith("Published");
        assertNoOtherRouteWritten(h);
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// The refused version declares another route, and the rollback that gives the running version back has not committed yet. Red when: the leader
    /// compares the route rows with the refused version meanwhile, so the route of the instances that run is removed.
    @Test
    void aChangedRoute_whileTheRollbackIsInFlight_theRouteOfTheRunningVersionStaysLive() {
        var h = running(ROUTE);

        h.holdKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK);
        publishRefused(h, NEW_ROUTE);
        follow(h, 2);

        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("control: the rollback is sent").hasSize(1);
        assertThat(stored(h)).as("control: it has not committed").isEqualTo(Option.some(republished(NEW_ROUTE)));
        assertThat(routes(h)).as("the routes").isEqualTo("/orders: Published at " + ATTEMPT + ", /orders/{id}: none");
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// The leader learns the refused version before its notification: the goal that replaces a lost instance expects the stored version, so its refusal
    /// carries the refused one. Red when: the leader takes it in without the version that runs, so the application loses its claim and its route
    /// before the rollback commits.
    @Test
    void aChangedRoute_learnedFromARefusalAheadOfItsNotification_theRouteOfTheRunningVersionStaysLive() {
        var h = running(ROUTE);
        var onlyTheOldRoute = "/orders: Published at " + ATTEMPT + ", /orders/{id}: none";
        var goal = heldGoalOfALostInstance(h);
        var publish = commitUnnoticed(h, republished(NEW_ROUTE));
        var refusal = h.applyHeld(goal.correlationId());

        assertThat(refusal).as("control: the goal is refused with the refused version")
                           .isInstanceOfSatisfying(Settlement.Refused.class,
                                                   refused -> assertThat(refused.values()).containsEntry(new AppBlueprintKey(APP),
                                                                                                         h.store.get(new AppBlueprintKey(APP))));
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        h.clearLog();
        h.settleHeld(goal, refusal);
        var claimedAhead = claimants(h, ORDERS);

        h.advanceBySeconds(5);
        var routesAhead = routes(h);

        publish.forEach(h::deliver);
        follow(h, 2);

        assertThat(h.submits(SubmitKind.ROLLBACK)).as("control: the rollback is sent").hasSize(1);
        assertThat(stored(h)).as("control: it has not committed").isEqualTo(Option.some(republished(NEW_ROUTE)));
        assertAll(() -> assertThat(claimedAhead).as("the claim ahead of the notification").containsExactly(APP),
                  () -> assertThat(routesAhead).as("the routes ahead of the notification").isEqualTo(onlyTheOldRoute),
                  () -> assertThat(claimants(h, ORDERS)).as("the claim").containsExactly(APP),
                  () -> assertThat(routes(h)).as("the routes").isEqualTo(onlyTheOldRoute));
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

    /// The new leader finds the running version stored and its target naming the application, so nothing that runs is replaced or removed.
    @Test
    void anUnchangedRoute_leavesRowsGoalsAndInstancesAloneAfterALeaderChange() {
        var h = running(ROUTE);
        var before = goalsAndInstances(h);

        refuse(h, ROUTE);
        newLeader(h);
        settleDown(h);

        assertUntouched(h, before);
    }

    /// What the leader holds follows from the store alone, so a leader that rolled the refused publish back and one that did not hold the same.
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
        assertThat(stored(changed)).as("the stored version").isEqualTo(stored(kept));
        assertThat(leaderState(kept).claims()).as("a slice belongs to the blueprint its committed target names")
                                              .isEqualTo(Map.of(ORDERS, List.of(APP), BILLING, List.of(HOLDER)));
    }

    /// The slice had no committed target at the republish, so the rollback writes none. The put in flight witnesses the row it was sent under, which the
    /// rollback replaces under another attempt, so that put is refused; this leader still awaits the target and sends it again for the restored row.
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
        assertThat(h.submits(SubmitKind.ROLLBACK).getFirst().transaction().mutations()).as("the rollback writes no target")
                                                                                       .noneMatch(mutation -> mutation.key() instanceof SliceTargetKey);
        var verdict = h.applyHeld(first.correlationId());

        assertThat(verdict).as("control: the put in flight is refused").isInstanceOf(Settlement.Refused.class);
        h.settleHeld(first, verdict);
        h.clearLog();
        follow(h, 180);

        assertThat(h.submits(SubmitKind.TARGETS)).as("control: the put is sent again").isNotEmpty();
        assertThat(targetOwner(h, BILLING)).as("control: the holder keeps its slice").isEqualTo(Option.some(HOLDER));
        assertThat(runningTarget(h)).as("the target commits").isEqualTo(Option.some("1.0.0 x3 of " + APP.asString()));
        assertThat(running(h)).as("the instances").hasSize(3);
        assertThat(state(h, ROUTE)).as("the route").startsWith("Published");
    }

    /// The next version is published over the running one as the refused republish left it, so its rollback puts exactly that row back.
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
    @ParameterizedTest(name = "rollback in flight: {0}")
    @ValueSource(booleans = {false, true})
    void afterALeaderChange_theApplicationClaimsItsSlice(boolean inFlight) {
        var h = refusedThenNewLeader(ROUTE, inFlight);

        assertThat(claimants(h, ORDERS)).as("claimed after the leader change").containsExactly(APP);
        assertThat(claimants(h, BILLING)).as("the holder's slice").containsExactly(HOLDER);
    }

    /// The running version is stored and declares the route, so its row is live under a new leader.
    @ParameterizedTest(name = "rollback in flight: {0}")
    @ValueSource(booleans = {false, true})
    void afterALeaderChange_theRouteRowIsPresent(boolean inFlight) {
        var h = refusedThenNewLeader(ROUTE, inFlight);

        follow(h, 60);

        assertThat(state(h, ROUTE)).as("the route row").startsWith("Published");
    }

    /// Neither the refused publish nor its rollback removes an instance, so the instances run on under a new leader.
    @ParameterizedTest(name = "rollback in flight: {0}")
    @ValueSource(booleans = {false, true})
    void afterALeaderChange_theInstancesRunOn(boolean inFlight) {
        var h = refusedThenNewLeader(ROUTE, inFlight);

        follow(h, 60);

        assertThat(running(h)).as("the instances").hasSize(3);
    }

    /// The slice belongs to the application, so a new leader replaces an instance it loses.
    @ParameterizedTest(name = "rollback in flight: {0}")
    @ValueSource(booleans = {false, true})
    void afterALeaderChange_aLostInstanceIsReplaced(boolean inFlight) {
        var h = refusedThenNewLeader(ROUTE, inFlight);

        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        follow(h, 60);

        assertThat(running(h)).as("the instances after the loss").hasSize(3);
    }

    /// The goal write witnesses the stored version, so the leader that rolled the refused republish back replaces a lost instance as well.
    @Test
    void withoutALeaderChange_aLostInstanceIsReplaced() {
        var h = runningThenRefused(ROUTE);

        lose(h, CORE_1);
        assertThat(running(h)).as("control: one instance is lost").hasSize(2);
        follow(h, 60);

        assertThat(running(h)).as("the instances after the loss").hasSize(3);
    }

    /// The holder's target is in flight while the republish is refused and rolled back; the application's own target is committed throughout, so a lost
    /// instance is replaced.
    @Test
    void aRepublishRacingTheHoldersTarget_aLostInstanceIsReplaced() {
        var h = active();

        publish(h, version(ATTEMPT, ROUTE, slice(ORDERS, 3, 1, Set.of())));
        follow(h, 20);
        assertThat(running(h)).as("control: three instances run").hasSize(3);
        h.holdKinds = Set.of(SubmitKind.TARGETS);
        publish(h, blueprint(HOLDER.asString(), false, "holder", slice(BILLING, 1, 1, Set.of())));
        assertThat(targetOwner(h, BILLING)).as("control: the holder's target is not committed at the republish").isEqualTo(Option.none());
        var before = stored(h);

        publishRefused(h, ROUTE);
        commitHeld(h);
        follow(h, 20);
        assertRolledBack(h, before);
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
        assertThat(h.mutations(DeclaredRouteKey.class)).as("no route row is removed").noneMatch(mutation -> mutation.replacement().isEmpty());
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

    /// The refused republish and its rollback, both committed.
    private static void refuse(FsmHarness h, DeclaredRoute route) {
        var before = stored(h);

        publishRefused(h, route);
        assertRolledBack(h, before);
    }

    private static ClusterEffect.Submit heldGoalOfALostInstance(FsmHarness h) {
        h.holdKinds = Set.of(SubmitKind.GOALS);
        lose(h, CORE_1);
        h.advanceBySeconds(5);
        assertThat(h.held).as("control: the goal of the lost instance is in flight").hasSize(1);

        return h.held.values()
                     .iterator()
                     .next();
    }

    /// Commits what [LcSupport#publish] does for `value`, without telling the FSM; returns the notifications it has yet to get.
    private static List<ClusterInput> commitUnnoticed(FsmHarness h, AppBlueprintValue value) {
        var previous = stored(h);
        var outcome = DeploymentOutcomeValue.inProgress(h.wallMs, 2L, value.attemptId());
        var apply = DeploymentApplyValue.deploymentApplyValue(APP, value.attemptId(), previous, h.wallMs, h.targetsBefore(value, previous));
        var puts = List.of(new ClusterInput.KvPut(new DeploymentOutcomeKey(APP), outcome),
                           new ClusterInput.KvPut(DeploymentApplyKey.deploymentApplyKey(APP), apply),
                           new ClusterInput.KvPut(new AppBlueprintKey(APP), value));

        puts.forEach(put -> h.seedQuietly(put.key(), put.value()));

        return List.copyOf(puts);
    }

    private static void publishRefused(FsmHarness h, DeclaredRoute route) {
        h.clearLog();
        publish(h, republished(route), stored(h));
        assertThat(h.warns("blueprint-rejected")).as("control: the republish is refused").isNotEmpty();
    }

    private static void assertRolledBack(FsmHarness h, Option<AppBlueprintValue> before) {
        assertThat(h.submits(SubmitKind.ROLLBACK)).as("the rollback of the refused republish").hasSize(1);
        assertThat(stored(h)).as("the stored version is the running one").isEqualTo(underRefusedAttempt(before));
    }

    /// A rollback to the same blueprint id puts the earlier value back under the attempt it rolls back.
    private static Option<AppBlueprintValue> underRefusedAttempt(Option<AppBlueprintValue> before) {
        return before.map(value -> AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                                       value.registerOnly(),
                                                                       REPUBLISHED,
                                                                       value.declaredRoutes(),
                                                                       value.publishedAt()));
    }

    private static FsmHarness refusedThenNewLeader(DeclaredRoute route, boolean inFlight) {
        var h = running(ROUTE);
        var before = stored(h);

        h.holdKinds = inFlight ? Set.of(SubmitKind.ROLLBACK) : Set.of();
        publishRefused(h, route);
        assertThat(stored(h)).as("control: the refused version is stored only while the rollback is in flight")
                             .isEqualTo(inFlight ? Option.some(republished(route)) : underRefusedAttempt(before));
        h.held.clear();
        h.holdKinds = Set.of();
        newLeader(h);

        return h;
    }

    private static void commitHeld(FsmHarness h) {
        h.holdKinds = Set.of();
        List.copyOf(h.held.values())
            .forEach(submit -> h.settleHeld(submit, h.applyHeld(submit.correlationId())));
    }

    private static void assertOldRouteLive(FsmHarness h) {
        assertThat(routes(h)).as("the live route").isEqualTo(ONLY_OLD_ROUTE_LIVE);
        assertNoOtherRouteWritten(h);
        assertThat(running(h)).as("the instances").hasSize(3);
    }

    private static void assertNoOtherRouteWritten(FsmHarness h) {
        assertThat(h.mutations(DeclaredRouteKey.class)).as("the refused version writes no route row")
                                                       .allMatch(mutation -> mutation.key().equals(RouteFixtures.key(ROUTE)));
    }

    /// The version, the count and the owner of the committed target; its timestamp is the rollback's.
    private static Option<String> runningTarget(FsmHarness h) {
        return target(h, ORDERS).map(value -> value.currentVersion().withQualifier() + " x" + value.targetInstances() + " of " + value.owningBlueprint()
                                                                                                                                    .asString());
    }

    private enum NextVersion {
        SAME_ID(APP),
        NEXT_ID(APP_V2);

        private final BlueprintId id;

        NextVersion(BlueprintId id) {
            this.id = id;
        }

        private AppBlueprintValue refused() {
            return version(id, REPUBLISHED, ORDERS_V2, NEW_ROUTE, slice(ORDERS_V2, 3, 1, Set.of()), slice(BILLING, 1, 1, Set.of()));
        }
    }

    /// The application's next version: its own slice as before, and the slice the holder has.
    private static AppBlueprintValue republished(DeclaredRoute route) {
        return version(REPUBLISHED, route, slice(ORDERS, 3, 1, Set.of()), slice(BILLING, 1, 1, Set.of()));
    }

    private static AppBlueprintValue version(String attempt, DeclaredRoute route, ResolvedSlice... slices) {
        return version(APP, attempt, ORDERS, route, slices);
    }

    private static AppBlueprintValue version(BlueprintId id, String attempt, Artifact routed, DeclaredRoute route, ResolvedSlice... slices) {
        var value = blueprint(id.asString(), false, attempt, slices);

        return AppBlueprintValue.appBlueprintValue(value.blueprint(), false, attempt, Map.of(routed, List.of(route)), value.publishedAt());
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
