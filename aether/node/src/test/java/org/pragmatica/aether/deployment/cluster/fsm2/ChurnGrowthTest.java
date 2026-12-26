// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaReach;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicTier;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4049: the leader's model does not grow under deployment churn. One application is published, scaled and deleted many times on three
/// cores, some rounds failing to load or to activate, and one core leaves half way. Every collection of [ClusterModel], nested ones
/// included ([ModelWeights#paths]), is then within the bound [#BOUNDS] states for it, the same version deployed each time or a new one.
class ChurnGrowthTest {
    private static final int ROUNDS = 500;
    /// Fewer: a round costs more while [#PER_HUNDRED_VERSIONS] grows. A collection that keeps one entry per version still ends far above its bound.
    private static final int VERSION_ROUNDS = 100;
    private static final long TICK_MS = Timing.DEFAULT.tick();
    /// Past every expiry the model schedules: retry, schema and departure clocks included.
    private static final long QUIET_MS = 3_600_000L;
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final SchemaVersionKey SCHEMA = new SchemaVersionKey("ds");

    private static final ResourceAddress TOPIC = ResourceAddress.resourceAddress("org.example", "orders", "1.0.0").unwrap();

    private static final MethodName ON_ORDER = MethodName.methodName("onOrder").unwrap();

    private enum Fault {
        NONE,
        LOAD,
        ACTIVATION;
        static Fault of(int round) {
            return switch (round % 10) {
                case 3 -> LOAD;
                case 7 -> ACTIVATION;
                default -> NONE;
            };
        }
    }

    /// The weight (elements, nested ones included) a collection may hold once the churn is over. One not named here is empty.
    private static final Map<String, Integer> HELD = Map.ofEntries(
    // one per core admitted
    Map.entry("admissions", 3),
    // the core that left
                                                                   Map.entry("departed", 1),
    // the leader, joined by its own activation (#4509)
                                                                   Map.entry("joined", 1),
    // the departure record of the core that left
                                                                   Map.entry("records", 1),
    // the cores that stay
                                                                   Map.entry("seams.countedCores", 2),
                                                                   Map.entry("seams.ready", 2),
    // the one datasource
                                                                   Map.entry("schemas", 1),
                                                                   Map.entry("schemaDispatchedAt", 1),
    // tick and heartbeat
                                                                   Map.entry("timers", 2),
    // one open warning
                                                                   Map.entry("unjudgeableWarned", 1),
                                                                   Map.entry("openText", 1),
    // one per warning ever raised
                                                                   Map.entry("warningRows", 3),
    // one per warning and slice, node or blueprint judged
                                                                   Map.entry("fresh", 20));

    /// The collections of the model that are empty once the churn is over, or absent: a part this world never sets (an [Option] left empty).
    private static final Set<String> EMPTY = Set.of("absentSince",
                                                    "activationDeadline",
                                                    "admittedAt",
                                                    "announcementSeenAt",
                                                    "applies",
                                                    "applyClocks",
                                                    "applyDeadlineWarned",
                                                    "artifactIntents",
                                                    "assignedByCommunity",
                                                    "assignmentRefusals",
                                                    "awaitedTargets",
                                                    "blockingSchemasByOwner",
                                                    "blueprints",
                                                    "blueprintsByArtifact",
                                                    "closeText",
                                                    "clusterConfig.desiredTopology",
                                                    "communities",
                                                    "communityPlacements",
                                                    "declaredByArtifact",
                                                    "declaredByOwner",
                                                    "declaredRoutes",
                                                    "departing",
                                                    "departureHolds",
                                                    "dependencies",
                                                    "dependents",
                                                    "desired",
                                                    "desiredByArtifact",
                                                    "desiredByNode",
                                                    "directives",
                                                    "divergent",
                                                    "drainLoops",
                                                    "drainReplacements",
                                                    "drainStarted",
                                                    "emptyAudienceWarned",
                                                    "exclusionEndReasons",
                                                    "failedPairs",
                                                    "goalIntents",
                                                    "growthBlocked",
                                                    "heldByArtifact",
                                                    "holdSignatures",
                                                    "imbalancedTicks",
                                                    "inherited",
                                                    "invalidPlacementWarned",
                                                    "judgments",
                                                    "livenessSince",
                                                    "livenessVetoed",
                                                    "membership.committed",
                                                    "membership.committedHeartbeat.ballots",
                                                    "membership.committedHeartbeat.voters",
                                                    "membership.committedRings",
                                                    "membership.state.commanded",
                                                    "membership.state.deadLives",
                                                    "membership.state.nextDrainSeq",
                                                    "membership.state.records",
                                                    "membership.state.replicaReported",
                                                    "membership.state.ringEpoch",
                                                    "membership.state.ringFenceHolder",
                                                    "noPolicyWarned",
                                                    "nodePlacements",
                                                    "observed",
                                                    "observedByArtifact",
                                                    "observedByNode",
                                                    "orphanTargets",
                                                    "outbox",
                                                    "outcomes",
                                                    "ownerByBase",
                                                    "parked",
                                                    "parkedOps",
                                                    "pendingByArtifact",
                                                    "pendingByNode",
                                                    "pendingGoals",
                                                    "pendingJoins",
                                                    "pendingTargetPuts",
                                                    "placementOps",
                                                    "receipts",
                                                    "redriveAt",
                                                    "refusedPublishes",
                                                    "reissues",
                                                    "retryAt",
                                                    "retryExhaustedWarned",
                                                    "rosterCount",
                                                    "rosters",
                                                    "routes",
                                                    "routesByArtifact",
                                                    "routesByNode",
                                                    "routings",
                                                    "schemaLocks",
                                                    "schemaStalledWarned",
                                                    "schemaUnknownWarned",
                                                    "seams.coreRoleMembers",
                                                    "seams.coreView",
                                                    "seams.draining",
                                                    "seams.localAlive",
                                                    "seams.memberSource",
                                                    "seams.rabiaVoters.roster.members",
                                                    "seams.superseded",
                                                    "seenAt",
                                                    "stray",
                                                    "strayWarned",
                                                    "submitted",
                                                    "suppressedWarned",
    // One report per voter; the churn delivers none.
                                                    "suspicions.held",
                                                    "targets",
                                                    "topicRows",
                                                    "topicRowsByNode",
                                                    "transitionedAt",
                                                    "unforeseenJoins",
                                                    "unloadedDesired",
                                                    "unmatchedWarned",
                                                    "unnotifiedAttempts",
                                                    "unplacedWarned",
                                                    "unresponsiveByNode",
                                                    "versionsByBase",
                                                    "withheldBlocked");

    /// What #3274 keeps per warning subject, and a versioned artifact is a subject: the growth allowed per 100 rounds, each with a new version
    /// of the application (two artifacts), as measured. #3281 is to bound it. `fresh` holds one entry per code, artifact version and node.
    private static final Map<String, Integer> PER_HUNDRED_VERSIONS = Map.of("fresh",
                                                                            700,
                                                                            "warningRows",
                                                                            200,
                                                                            "closeText",
                                                                            10);

    /// What the run must have filled, or the bounds say nothing.
    private static final Set<String> EXERCISED = Set.of("routes",
                                                        "topicRows",
                                                        "judgments",
                                                        "holdSignatures",
                                                        "retryAt",
                                                        "seenAt",
                                                        "observed",
                                                        "applies");

    private final MbWorld world = MbWorld.world(CORE_1, CORE_2, CORE_3);
    private final FsmHarness h = world.h;
    private final TreeMap<String, Integer> peak = new TreeMap<>();
    private int served;
    private BlueprintId app = blueprintId("org.example:app:1.0.0");
    private Artifact orders = ORDERS;
    private Artifact billing = BILLING;

    @Test
    void churn_leavesEveryCollectionOfTheModelWithinItsBound() {
        assertThat(overBound(churned(ROUNDS, false), 0)).isEmpty();
    }

    /// Red when: a collection outside [#PER_HUNDRED_VERSIONS] keeps an entry per version, or one inside it keeps more than its rate; the same
    /// for the rows left in the store.
    @Test
    void churnOfVersions_growsOnlyTheWarningHistory_atItsRate() {
        var over = overBound(churned(VERSION_ROUNDS, true), VERSION_ROUNDS);
        Map<?, ?> rows = h.store.snapshot();
        var warnings = rows.keySet().stream().filter(FsmWarningKey.class::isInstance).count();

        assertThat(over).isEmpty();
        assertThat(warnings).as("warning rows in the store").isLessThanOrEqualTo(allowed("warningRows", VERSION_ROUNDS));
        assertThat(rows.size() - warnings).as("other rows: leader, departure, schema").isLessThanOrEqualTo(3L);
    }

    @Test
    void everyCollectionOfTheModelHasABound() {
        var bounded = new TreeSet<>(EMPTY);

        bounded.addAll(HELD.keySet());
        assertThat(ModelWeights.paths(ClusterModel.class)).isEqualTo(bounded);
    }

    /// The weights after `rounds` of churn and after every timer that is meant to expire something has run.
    private TreeMap<String, Integer> churned(int rounds, boolean versions) {
        CORES.forEach(core -> world.admit(core, tokenOf(core)));
        world.activate();
        for (var round = 0; round < rounds; round++) {
            if (versions) {
                app = blueprintId("org.example:app:1.0." + round);
                orders = artifact("org.example:orders:1.0." + round);
                billing = artifact("org.example:billing:1.0." + round);
            }

            churn(round, round == rounds / 2);
        }

        assertThat(EXERCISED).allSatisfy(path -> assertThat(peak.getOrDefault(path, 0)).as(path)
                                                           .isPositive());
        assertThat(served).as("the rounds with no fault served, the others did not").isEqualTo(rounds - rounds / 5);

        return quiet();
    }

    private static TreeMap<String, Integer> overBound(TreeMap<String, Integer> weights, int versions) {
        weights.entrySet().removeIf(entry -> entry.getValue() <= allowed(entry.getKey(), versions));

        return weights;
    }

    private static int allowed(String path, int versions) {
        return HELD.getOrDefault(path, 0) + PER_HUNDRED_VERSIONS.getOrDefault(path, 0) * versions / 100;
    }

    // -- one round -------------------------------------------------------------------------------------------------
    private void churn(int round, boolean leaving) {
        var fault = Fault.of(round);

        schema(SchemaStatus.PENDING);
        publish("attempt-" + round);
        converge(1, fault);
        schema(SchemaStatus.COMPLETED);
        converge(4, fault);
        scale();
        converge(2, fault);
        if (leaving) {
            leave(CORE_3);
        }

        converge(2, fault);
        served += world.cores.stream()
                             .anyMatch(core -> SlFixtures.stateOf(h, core, orders) == SliceObservedState.ACTIVE)
                  ? 1
                  : 0;
        delete();
        converge(5, Fault.NONE);
        h.clearLog();
    }

    private void publish(String attempt) {
        var expanded = ExpandedBlueprint.expandedBlueprint(app,
                                                           List.of(slice(billing, 1, 1, Set.of()),
                                                                   slice(orders, 1, 1, Set.of(billing))));
        var routes = Map.of(orders,
                            List.of(DeclaredRoute.declaredRoute("GET", "/orders")));

        SlFixtures.publish(h, AppBlueprintValue.appBlueprintValue(expanded, false, attempt, routes, 1L), Option.none());
    }

    private void schema(SchemaStatus status) {
        h.seed(SCHEMA, new SchemaVersionValue("ds", 1, "m1", status, "g:a:1", app, 2, h.wallMs, SchemaReach.MIGRATED));
        h.drain();
    }

    private void scale() {
        var key = new SliceTargetKey(orders.base());

        h.store.get(key).map(SliceTargetValue.class::cast).onPresent(target -> h.seed(key, target.withInstances(3)));
        h.drain();
    }

    /// The batch `BlueprintService#removeFromStore` commits: the blueprint and its outcome.
    private void delete() {
        h.seedRemove(new AppBlueprintKey(app));
        h.seedRemove(new DeploymentOutcomeKey(app));
        h.drain();
    }

    private void leave(NodeId node) {
        world.cores.remove(node);
        h.admissions.remove(node);
        h.deliver(new ClusterInput.NodeRemoved(node));
        world.refreshSeams(seams -> seams.withCountedCores(world.cores)
                                         .withReady(world.cores));
    }

    // -- the nodes -------------------------------------------------------------------------------------------------
    private void converge(int ticks, Fault fault) {
        for (var tick = 0; tick < ticks; tick++) {
            world.cores.forEach(core -> List.of(orders, billing).forEach(slice -> act(core, slice, fault)));
            h.drain();
            observe();
            h.advance(TICK_MS);
        }
    }

    /// What a node does for one slice between two ticks. A tombstone it wrote before is removed (its grace is over) before the goal is read.
    private void act(NodeId node, Artifact slice, Fault fault) {
        var tombstone = SlFixtures.stateOf(h, node, slice) == SliceObservedState.UNLOADED;

        if (tombstone) {
            h.seedRemove(new SliceObservedKey(node, slice));
        } else if (h.store.get(new SliceObservedKey(node, slice)).isPresent() || !unloading(node, slice)) {
            follow(new NodeSim(h, node, process(tokenOf(node))), node, slice, fault);
        }
    }

    private void follow(NodeSim sim, NodeId node, Artifact slice, Fault fault) {
        if (fault != Fault.NONE && slice.equals(orders) && hosting(node, slice)) {
            fail(sim, slice, fault);

            return;
        }

        sim.follows(slice);
        if (SlFixtures.stateOf(h, node, slice) == SliceObservedState.ACTIVE) {
            announce(node, slice);
        } else {
            withdraw(node, slice);
        }
    }

    private void fail(NodeSim sim, Artifact slice, Fault fault) {
        sim.writes(slice, SliceObservedState.LOADING);
        if (fault == Fault.ACTIVATION) {
            sim.writes(slice, SliceObservedState.LOADED).writes(slice, SliceObservedState.ACTIVATING);
        }

        sim.fails(slice, fault == Fault.LOAD);
    }

    private boolean hosting(NodeId node, Artifact slice) {
        return SlFixtures.goalOf(h, node, slice).isPresent() && !unloading(node, slice);
    }

    private boolean unloading(NodeId node, Artifact slice) {
        return SlFixtures.goalOf(h, node, slice)
                         .map(goal -> goal == SliceGoal.UNLOADED)
                         .or(false);
    }

    private void announce(NodeId node, Artifact slice) {
        if (h.store.get(new NodeRoutesKey(node, slice)).isEmpty()) {
            RouteFixtures.publishRoutes(h, node, slice);
            h.seed(topicKey(node, slice), TopicSubscriptionValue.topicSubscriptionValue(node, TopicTier.ANY));
        }
    }

    private void withdraw(NodeId node, Artifact slice) {
        if (h.store.get(new NodeRoutesKey(node, slice)).isPresent()) {
            h.seedRemove(new NodeRoutesKey(node, slice));
            h.seedRemove(topicKey(node, slice));
        }
    }

    private static TopicSubscriptionKey topicKey(NodeId node, Artifact slice) {
        return TopicSubscriptionKey.topicSubscriptionKey(TOPIC, slice, ON_ORDER, node);
    }

    private static long tokenOf(NodeId node) {
        return 11L + CORES.indexOf(node);
    }

    // -- the measurement -------------------------------------------------------------------------------------------
    private void observe() {
        ModelWeights.weights(h.model()).forEach((path, weight) -> peak.merge(path, weight, Math::max));
    }

    private TreeMap<String, Integer> quiet() {
        converge(10, Fault.NONE);
        for (var left = QUIET_MS; left > 0; left -= TICK_MS) {
            h.advance(TICK_MS);
        }

        h.clearLog();

        return ModelWeights.weights(h.model());
    }
}
