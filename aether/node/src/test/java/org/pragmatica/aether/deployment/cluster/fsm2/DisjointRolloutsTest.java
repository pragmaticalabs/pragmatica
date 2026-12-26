// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.Deployment.SliceVersions;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentState;
import org.pragmatica.aether.update.DeploymentStrategy;
import org.pragmatica.aether.update.HealthThresholds;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.SlFixtures.*;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4328: the one overlap of two starts that is allowed. Version 1 of a blueprint runs {orders, billing}; version 2 {orders} and version 3
/// {billing} are started at the same moment. They have no slice in common, so both commit, and each drops the slice the other deploys.
///
/// This is accepted only because it does no harm: ending either rollout, either way and in either order, leaves the other one's target,
/// version routing, record and running instances as they were, and a new leader restores both. When one of these tests goes red, the
/// overlap must be refused instead (the second start answers 409).
///
/// The real `DeploymentManager` and the real leader engine run over one store: every command set of the manager is applied there and
/// reaches the engine as the committed notifications. Only consensus and the nodes are simulated.
class DisjointRolloutsTest {
    private static final String RUNNING = "org.example:app:1.0.0";
    private static final String BOTH_SLICES = "org.example:app:4.0.0";
    private static final Artifact BILLING_V3 = artifact("org.example:billing:3.0.0");
    private static final List<Artifact> ARTIFACTS = List.of(ORDERS, ORDERS_V2, BILLING, BILLING_V3);
    /// Enough passes of 20 s for the reconcile ticks, the two ticks of the orphan-target sweep and the awaited-target bound.
    private static final int PASSES = 12;

    private enum Rollout {
        VERSION_2("org.example:app:2.0.0", ORDERS, ORDERS_V2),
        VERSION_3("org.example:app:3.0.0", BILLING, BILLING_V3);
        private final String blueprint;
        private final Artifact before;
        private final Artifact after;
        Rollout(String blueprint, Artifact before, Artifact after) {
            this.blueprint = blueprint;
            this.before = before;
            this.after = after;
        }
        Rollout other() {
            return this == VERSION_2
                   ? VERSION_3
                   : VERSION_2;
        }
        Version version() {
            return artifact(blueprint).version();
        }
    }

    private enum End {
        COMPLETE(DeploymentState.COMPLETED),
        ROLLBACK(DeploymentState.ROLLED_BACK);
        private final DeploymentState state;
        End(DeploymentState state) {
            this.state = state;
        }
        Result<Deployment> apply(DeploymentManager manager, String deploymentId) {
            return this == COMPLETE
                   ? manager.complete(deploymentId)
                   : manager.rollback(deploymentId);
        }
        Artifact survivor(Rollout rollout) {
            return this == COMPLETE
                   ? rollout.after
                   : rollout.before;
        }
    }

    /// Everything one rollout owns: its slice's target and version routing, its record, and the active instances per version.
    private record Footprint(Option<AetherValue> target,
                             Option<AetherValue> routing,
                             Option<AetherValue> record,
                             Map<String, Integer> active) {
        static Footprint footprint(Option<AetherValue> target,
                                   Option<AetherValue> routing,
                                   Option<AetherValue> record,
                                   Map<String, Integer> active) {
            return new Footprint(target, routing, record, active);
        }
    }

    private final FsmHarness h = threeCores();
    private final Map<Rollout, String> ids = new EnumMap<>(Rollout.class);

    private Runnable beforeNextCommit = () -> {};

    private DeploymentManager manager;
    private long term = 1L;

    static Stream<Arguments> endings() {
        return Stream.of(Rollout.values()).flatMap(committedFirst -> Stream.of(Rollout.values()).flatMap(endedFirst -> endings(committedFirst,
                                                                                                                               endedFirst)));
    }

    private static Stream<Arguments> endings(Rollout committedFirst, Rollout endedFirst) {
        return Stream.of(End.values()).flatMap(first -> Stream.of(End.values()).flatMap(second -> Stream.of(false, true).map(newLeader -> Arguments.of(committedFirst,
                                                                                                                                                       endedFirst,
                                                                                                                                                       first,
                                                                                                                                                       second,
                                                                                                                                                       newLeader))));
    }

    /// Control: one rollout with nothing beside it keeps the version it replaces running until it ends.
    @ParameterizedTest(name = "{0} alone")
    @MethodSource("rollouts")
    void startedAlone_keepsTheReplacedVersionRunning(Rollout rollout) {
        runVersionOne();
        start(rollout);
        settle();
        assertRunning(rollout);
    }

    @AfterEach
    void noTargetOwnerIsOnlyRegistered() {
        h.assertNoTargetOwnerIsOnlyRegistered();
    }

    /// One rollout that moves both slices: every slice needs its version routing ahead of its new target, not only the first one.
    @Test
    void startedAlone_keepsTheReplacedVersionOfEverySliceRunning() {
        runVersionOne();
        h.seed(new AppBlueprintKey(blueprintId(BOTH_SLICES)),
               blueprint(BOTH_SLICES, true, ATTEMPT, slice(ORDERS_V2, 1, 1, Set.of()), slice(BILLING_V3, 1, 1, Set.of())));
        var deploymentId = start(BOTH_SLICES, artifact(BOTH_SLICES).version());

        Stream.of(Rollout.values()).forEach(rollout -> ids.put(rollout, deploymentId));
        settle();
        Stream.of(Rollout.values()).forEach(this::assertRunning);
    }

    /// The replaced version answers requests through the whole rollback, so no instance of it may be ordered to unload on the way. The
    /// settled state does not show that: an instance that was unloaded is placed again once the target names its version.
    @ParameterizedTest(name = "{0}")
    @MethodSource("rollouts")
    void rolledBack_neverOrdersTheReplacedVersionToUnload(Rollout rollout) {
        runVersionOne();
        start(rollout);
        settle();
        h.clearLog();
        succeeded(manager.rollback(ids.get(rollout)));
        settle();
        assertThat(orderedToUnload()).as("the new version is unloaded, the replaced one never")
                  .contains(rollout.after)
                  .doesNotContain(rollout.before);
        assertEnded(rollout, End.ROLLBACK);
    }

    @ParameterizedTest(name = "{0} commits first; {1} ends first by {2}, the other by {3}; new leader before each end: {4}")
    @MethodSource("endings")
    void startedTogether_endingOneLeavesTheOtherAsItWas(Rollout committedFirst,
                                                        Rollout endedFirst,
                                                        End firstEnd,
                                                        End secondEnd,
                                                        boolean newLeader) {
        var endedSecond = endedFirst.other();

        startTogether(committedFirst);
        changeLeaderIf(newLeader);
        endLeavingTheOtherAsItWas(endedFirst, firstEnd);
        changeLeaderIf(newLeader);
        endLeavingTheOtherAsItWas(endedSecond, secondEnd);
        changeLeader();
        assertEnded(endedFirst, firstEnd);
        assertEnded(endedSecond, secondEnd);
    }

    @ParameterizedTest(name = "{0} commits first")
    @MethodSource("rollouts")
    void startedTogether_aNewLeaderRestoresBoth(Rollout committedFirst) {
        startTogether(committedFirst);
        changeLeader();
        assertThat(manager.list()).extracting(Deployment::deploymentId)
                  .containsExactlyInAnyOrderElementsOf(ids.values());
        Stream.of(Rollout.values()).forEach(this::assertRestored);
    }

    static Stream<Rollout> rollouts() {
        return Stream.of(Rollout.values());
    }

    /// The version both rollouts replaced is deleted once they are complete. It declares both slices, and each target still names it as its
    /// owner; the slices belong to the versions that declare them now.
    @Test
    void bothCompleted_deletingTheReplacedVersionKeepsBothSlices() {
        startTogether(Rollout.VERSION_2);
        endLeavingTheOtherAsItWas(Rollout.VERSION_2, End.COMPLETE);
        endLeavingTheOtherAsItWas(Rollout.VERSION_3, End.COMPLETE);
        h.seedRemove(new AppBlueprintKey(blueprintId(RUNNING)));
        settle();
        changeLeader();
        Stream.of(Rollout.values()).forEach(rollout -> assertEnded(rollout, End.COMPLETE));
    }

    // -- the scenario --------------------------------------------------------------------------------------------
    /// Both starts are built from the state in which only version 1 runs; `committedFirst` commits between the other one's build and its
    /// arrival at the applier.
    private void startTogether(Rollout committedFirst) {
        runVersionOne();
        beforeNextCommit = () -> {
            beforeNextCommit = () -> {};
            start(committedFirst);
        };
        start(committedFirst.other());
        settle();
        Stream.of(Rollout.values()).forEach(this::assertRunning);
    }

    /// Only version 1 runs; versions 2 and 3 are registered.
    private void runVersionOne() {
        h.activate();
        publish(h,
                blueprint(RUNNING, false, ATTEMPT, slice(ORDERS, 1, 1, Set.of()), slice(BILLING, 1, 1, Set.of())),
                Option.none());
        Stream.of(Rollout.values()).forEach(this::register);
        settle();
        assertThat(active(ORDERS, BILLING)).as("control: version 1 runs both slices")
                  .isEqualTo(Map.of(ORDERS.asString(),
                                    1,
                                    BILLING.asString(),
                                    1));
        manager = activeManager();
    }

    private void register(Rollout rollout) {
        h.seed(new AppBlueprintKey(blueprintId(rollout.blueprint)),
               blueprint(rollout.blueprint, true, ATTEMPT, slice(rollout.after, 1, 1, Set.of())));
    }

    private void start(Rollout rollout) {
        ids.put(rollout, start(rollout.blueprint, rollout.version()));
    }

    private String start(String blueprint, Version version) {
        var started = manager.start(blueprint,
                                    version,
                                    DeploymentStrategy.BLUE_GREEN,
                                    new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()),
                                    HealthThresholds.DEFAULT,
                                    CleanupPolicy.IMMEDIATE,
                                    1);

        return succeeded(started).deploymentId();
    }

    private void endLeavingTheOtherAsItWas(Rollout ended, End end) {
        var before = footprint(ended.other());

        succeeded(end.apply(manager, ids.get(ended)));
        settle();
        assertEnded(ended, end);
        assertThat(footprint(ended.other())).as("%s after the %s of %s", ended.other(), end, ended).isEqualTo(before);
    }

    private void changeLeaderIf(boolean newLeader) {
        if (newLeader) {
            changeLeader();
        }
    }

    /// A new term: the manager and the engine are rebuilt from the committed store alone.
    private void changeLeader() {
        var before = Stream.of(Rollout.values()).map(this::footprint).toList();

        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(FsmHarness.SELF, ++term);
        h.activate();
        manager = activeManager();
        settle();
        assertThat(Stream.of(Rollout.values()).map(this::footprint)).as("both rollouts after the leader change")
                  .containsExactlyElementsOf(before);
    }

    /// Time passes and every node follows its goals.
    private void settle() {
        for (var pass = 0; pass < PASSES; pass++) {
            h.drain();
            Stream.of(CORE_1, CORE_2, CORE_3)
                  .map(core -> node(h, core, 1L))
                  .forEach(node -> ARTIFACTS.forEach(node::follows));
            h.drain();
            h.advance(20_000L);
        }
    }

    // -- assertions ----------------------------------------------------------------------------------------------
    private void assertRunning(Rollout rollout) {
        assertThat(state(rollout)).isEqualTo(DeploymentState.DEPLOYED.name());
        assertThat(h.store.get(routingKey(rollout)).isPresent()).as("%s has its version routing", rollout).isTrue();
        assertThat(active(rollout.before, rollout.after)).as("%s runs both versions", rollout)
                  .containsOnlyKeys(rollout.before.asString(),
                                    rollout.after.asString());
    }

    private void assertEnded(Rollout rollout, End end) {
        var survivor = end.survivor(rollout);

        assertThat(state(rollout)).isEqualTo(end.state.name());
        assertThat(h.store.get(routingKey(rollout)).isPresent()).as("%s has no version routing", rollout).isFalse();
        assertThat(h.store.get(targetKey(rollout)).map(value -> ((SliceTargetValue) value).currentVersion())).isEqualTo(Option.some(survivor.version()));
        assertThat(active(rollout.before, rollout.after)).as("%s runs one version", rollout)
                  .containsOnlyKeys(survivor.asString());
    }

    private void assertRestored(Rollout rollout) {
        var restored = manager.status(ids.get(rollout)).unwrap();

        assertThat(restored.blueprintId()).isEqualTo(rollout.blueprint);
        assertThat(restored.state()).isEqualTo(DeploymentState.DEPLOYED);
        assertThat(restored.artifacts()).containsExactly(rollout.after.base());
        assertThat(restored.versionsOf(rollout.after.base())).isEqualTo(Option.some(SliceVersions.sliceVersions(rollout.before.version(),
                                                                                                                rollout.after.version())));
    }

    // -- the committed state -------------------------------------------------------------------------------------
    private Footprint footprint(Rollout rollout) {
        return Footprint.footprint(h.store.get(targetKey(rollout)),
                                   h.store.get(routingKey(rollout)),
                                   h.store.get(DeploymentKey.deploymentKey(ids.get(rollout))),
                                   active(rollout.before, rollout.after));
    }

    private String state(Rollout rollout) {
        return ((DeploymentValue) h.store.get(DeploymentKey.deploymentKey(ids.get(rollout)))
                                         .unwrap()).state();
    }

    private static SliceTargetKey targetKey(Rollout rollout) {
        return SliceTargetKey.sliceTargetKey(rollout.after.base());
    }

    private static VersionRoutingKey routingKey(Rollout rollout) {
        return VersionRoutingKey.versionRoutingKey(rollout.after.base());
    }

    /// The versions with instances that are active and wanted, with their number.
    private Map<String, Integer> active(Artifact... artifacts) {
        var running = new TreeMap<String, Integer>();

        for (var artifact : artifacts) {
            hosts(h, artifact).stream()
                 .filter(host -> stateOf(h, host, artifact) == SliceObservedState.ACTIVE)
                 .forEach(_ -> running.merge(artifact.asString(),
                                             1,
                                             Integer::sum));
        }

        return running;
    }

    /// The versions the engine ordered some node to unload since the log was cleared.
    private Set<Artifact> orderedToUnload() {
        return h.mutations(SliceDesiredKey.class)
                .stream()
                .filter(DisjointRolloutsTest::isUnloadGoal)
                .map(mutation -> ((SliceDesiredKey) mutation.key()).artifact())
                .collect(Collectors.toSet());
    }

    private static boolean isUnloadGoal(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return mutation.replacement()
                       .filter(SliceDesiredValue.class::isInstance)
                       .map(SliceDesiredValue.class::cast)
                       .filter(desired -> desired.goal() == SliceGoal.UNLOADED)
                       .isPresent();
    }

    // -- the manager ---------------------------------------------------------------------------------------------
    private DeploymentManager activeManager() {
        var created = DeploymentManager.deploymentManager(committingNode(), h.store);

        created.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return created;
    }

    private static Deployment succeeded(Result<Deployment> result) {
        return result.fold(cause -> Assertions.<Deployment> fail(cause.message()), deployment -> deployment);
    }

    @SuppressWarnings("unchecked")
    private RabiaNode<KVCommand<AetherKey>> committingNode() {
        return (RabiaNode<KVCommand<AetherKey>>) Proxy.newProxyInstance(RabiaNode.class.getClassLoader(),
                                                                        new Class[]{RabiaNode.class},
                                                                        (_, method, args) -> answer(method.getName(),
                                                                                                    args));
    }

    @SuppressWarnings("unchecked")
    private Object answer(String method, Object[] args) {
        return switch (method) {
            case "self" -> FsmHarness.SELF;
            case "apply" -> commit((List<KVCommand<AetherKey>>) args[0]);
            default -> throw new UnsupportedOperationException("Not used by the deployment manager: " + method);
        };
    }

    private Promise<List<Object>> commit(List<KVCommand<AetherKey>> commands) {
        beforeNextCommit.run();

        return Promise.success(h.store.<Object> process(h.store.createBatch(commands)));
    }
}
