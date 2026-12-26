// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.update.DeploymentManager.ActiveRouting;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.commit;
import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.committingNode;
import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.stubDeserializer;
import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.stubSerializer;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4378: promoting a rollout to full traffic changed its state to `PROMOTING` and left its routing at the
/// last split. Every transition that changes a deployment's routing must store that routing in the same
/// consensus command set as the state: in the deployment record (read back by the next leader) and in the
/// version routing of every slice of the blueprint (what the nodes receive).
///
/// The rollout is started and moved only through the manager, and the consensus stub commits every command
/// set into the store the manager reads, so all assertions are over committed values.
class DeploymentPromoteRoutingTest {
    private static final Version OLD = Version.version("1.0.0").unwrap();
    private static final Version NEW = Version.version("2.0.0").unwrap();
    private static final Artifact FIRST = Artifact.artifact("org.test:first-slice:2.0.0").unwrap();
    private static final Artifact SECOND = Artifact.artifact("org.test:second-slice:2.0.0").unwrap();
    private static final List<ArtifactBase> BASES = List.of(FIRST.base(), SECOND.base());
    private static final String BLUEPRINT = "org.test:my-app:1.0.0";

    private static final StrategyConfig CANARY_1_50_100 = new StrategyConfig.CanaryConfig(List.of(stage(1),
                                                                                                  stage(50),
                                                                                                  stage(100)),
                                                                                          CanaryAnalysisConfig.DEFAULT);

    private final List<List<KVCommand<AetherKey>>> commandSets = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private DeploymentManager manager;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        var blueprint = ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(BLUEPRINT).unwrap(),
                                                            List.of(ResolvedSlice.resolvedSlice(FIRST, 3, false).unwrap(),
                                                                    ResolvedSlice.resolvedSlice(SECOND, 3, false).unwrap()));

        commit(kvStore,
               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                 RolloutFixture.recordUsingNothingDurable(blueprint, 1L)),
                       new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(FIRST.base()),
                                                                 SliceTargetValue.sliceTargetValue(OLD,
                                                                                                   3,
                                                                                                   blueprint.id())),
                       new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(SECOND.base()),
                                                                 SliceTargetValue.sliceTargetValue(OLD,
                                                                                                   3,
                                                                                                   blueprint.id()))));
        SliceTargetOverridePreservationTest.seedLeaderAndOwner(kvStore);
        manager = activeManager();
    }

    @Nested
    class PromotionToFullTraffic {
        @Test
        void canary_storesAllNewRoutingWithTheState_andTheNextLeaderReadsIt() {
            var id = start(DeploymentStrategy.CANARY, CANARY_1_50_100);

            assertStoredTogether(succeeded(manager.promote(id)), DeploymentState.ROUTING, "1:99");
            assertStoredTogether(succeeded(manager.promote(id)), DeploymentState.ROUTING, "50:50");
            assertStoredTogether(succeeded(manager.promote(id)), DeploymentState.PROMOTING, "1:0");
            assertNextLeaderReads(id, DeploymentState.PROMOTING, VersionRouting.ALL_NEW);
        }

        @Test
        void blueGreen_storesAllNewRoutingWithTheState_andTheNextLeaderReadsIt() {
            var id = start(DeploymentStrategy.BLUE_GREEN,
                           new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()));

            assertStoredTogether(succeeded(manager.promote(id)), DeploymentState.PROMOTING, "1:0");
            assertNextLeaderReads(id, DeploymentState.PROMOTING, VersionRouting.ALL_NEW);
        }

        @Test
        void rolling_storesAllNewRoutingWithTheState_andTheNextLeaderReadsIt() {
            var id = start(DeploymentStrategy.ROLLING, new StrategyConfig.RollingConfig(false));

            assertStoredTogether(succeeded(manager.promote(id)), DeploymentState.PROMOTING, "1:0");
            assertNextLeaderReads(id, DeploymentState.PROMOTING, VersionRouting.ALL_NEW);
        }
    }

    /// Both ends of a promoted rollout remove the version routing of every slice in the command set that
    /// stores the final state. They differ in the slice targets: completion keeps the new version, rollback
    /// restores the old one.
    @Nested
    class EndOfAPromotedRollout {
        @Test
        void complete_removesTheRoutingWithTheState_andKeepsTheNewVersion() {
            var id = promotedBlueGreen();

            assertEnded(succeeded(manager.complete(id)), DeploymentState.COMPLETED, NEW);
        }

        @Test
        void rollback_removesTheRoutingWithTheState_andRestoresTheOldVersion() {
            var id = promotedBlueGreen();

            assertEnded(succeeded(manager.rollback(id)), DeploymentState.ROLLED_BACK, OLD);
        }

        private String promotedBlueGreen() {
            var id = start(DeploymentStrategy.BLUE_GREEN,
                           new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()));

            assertThat(succeeded(manager.promote(id)).state()).isEqualTo(DeploymentState.PROMOTING);

            return id;
        }

        private void assertEnded(Deployment ended, DeploymentState state, Version target) {
            var written = lastCommandSet();

            assertThat(ended.state()).isEqualTo(state);
            assertThat(writtenDeployment(written, ended.deploymentId()).state()).isEqualTo(state.name());
            assertThat(removedKeys(written)).containsAll(BASES.stream()
                                                              .map(VersionRoutingKey::versionRoutingKey)
                                                              .toList());
            BASES.forEach(base -> assertThat(kvStore.get(VersionRoutingKey.versionRoutingKey(base)).isEmpty()).as("routing of %s",
                                                                                                                  base)
                                            .isTrue());
            BASES.forEach(base -> assertThat(committedTarget(base).currentVersion()).as("target of %s", base)
                                            .isEqualTo(target));
            var next = nextLeader();

            assertThat(next.status(ended.deploymentId()).unwrap().state()).isEqualTo(state);
            BASES.forEach(base -> assertThat(next.activeRouting(base).isEmpty()).as("active routing of %s", base)
                                            .isTrue());
        }
    }

    private void assertStoredTogether(Deployment moved, DeploymentState state, String routing) {
        var written = lastCommandSet();

        assertThat(moved.state()).isEqualTo(state);
        assertThat(moved.routing()).hasToString(routing);
        assertThat(writtenDeployment(written, moved.deploymentId()).state()).isEqualTo(state.name());
        assertThat(writtenDeployment(written,
                                     moved.deploymentId()).routing()).as("routing in the deployment record")
                  .isEqualTo(routing);
        BASES.forEach(base -> assertThat(writtenRouting(written, base)).as("routing written for %s with the state", base)
                                        .isEqualTo(routing));
        BASES.forEach(base -> assertThat(committedRouting(base)).as("routing committed for %s", base)
                                        .isEqualTo(routing));
    }

    private void assertNextLeaderReads(String id, DeploymentState state, VersionRouting routing) {
        var next = nextLeader();

        assertThat(next.list()).extracting(Deployment::deploymentId).containsExactly(id);
        assertThat(next.status(id).unwrap().state()).isEqualTo(state);
        BASES.forEach(base -> assertThat(next.activeRouting(base).unwrap()).as("active routing of %s", base)
                                        .isEqualTo(new ActiveRouting(routing, OLD, NEW)));
    }

    private String start(DeploymentStrategy strategy, StrategyConfig config) {
        return succeeded(manager.start(BLUEPRINT,
                                       NEW,
                                       strategy,
                                       config,
                                       HealthThresholds.DEFAULT,
                                       CleanupPolicy.GRACE_PERIOD,
                                       3)).deploymentId();
    }

    private DeploymentManager nextLeader() {
        manager.deactivate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return activeManager();
    }

    private DeploymentManager activeManager() {
        var created = DeploymentManager.deploymentManager(recordingNode(), kvStore);

        created.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return created;
    }

    private List<KVCommand<AetherKey>> lastCommandSet() {
        return commandSets.getLast();
    }

    private VersionRoutingValue committedRoutingValue(ArtifactBase base) {
        return (VersionRoutingValue) kvStore.get(VersionRoutingKey.versionRoutingKey(base))
                                            .unwrap();
    }

    private String committedRouting(ArtifactBase base) {
        return ratio(committedRoutingValue(base));
    }

    private SliceTargetValue committedTarget(ArtifactBase base) {
        return (SliceTargetValue) kvStore.get(SliceTargetKey.sliceTargetKey(base))
                                         .unwrap();
    }

    private static String ratio(VersionRoutingValue value) {
        return value.newWeight() + ":" + value.oldWeight();
    }

    private static String writtenRouting(List<KVCommand<AetherKey>> commands, ArtifactBase base) {
        return ratio(written(commands, VersionRoutingKey.versionRoutingKey(base), VersionRoutingValue.class));
    }

    private static DeploymentValue writtenDeployment(List<KVCommand<AetherKey>> commands, String id) {
        return written(commands, DeploymentKey.deploymentKey(id), DeploymentValue.class);
    }

    private static <V> V written(List<KVCommand<AetherKey>> commands, AetherKey key, Class<V> type) {
        return commands.stream()
                       .flatMap(command -> valuesAt(command, key))
                       .filter(type::isInstance)
                       .map(type::cast)
                       .findFirst()
                       .orElseGet(() -> Assertions.fail("the command set does not write " + key));
    }

    private static Stream<?> valuesAt(KVCommand<AetherKey> command, AetherKey key) {
        return switch (command) {
            case KVCommand.Put<?, ?> put when put.key().equals(key) -> Stream.of(put.value());
            case KVCommand.LeaderTransaction<?, ?> transaction -> transaction.mutations().stream().filter(mutation -> mutation.key()
                                                                                                                              .equals(key)).flatMap(mutation -> mutation.replacement()
                                                                                                                                                                        .stream());
            default -> Stream.empty();
        };
    }

    private static List<AetherKey> removedKeys(List<KVCommand<AetherKey>> commands) {
        return commands.stream()
                       .flatMap(DeploymentPromoteRoutingTest::removedBy)
                       .toList();
    }

    private static Stream<AetherKey> removedBy(KVCommand<AetherKey> command) {
        return switch (command) {
            case KVCommand.Remove<AetherKey> remove -> Stream.of(remove.key());
            case KVCommand.LeaderTransaction<AetherKey, ?> transaction -> transaction.mutations().stream().filter(mutation -> mutation.replacement()
                                                                                                                                      .isEmpty()).map(KVCommand.Mutation::key);
            default -> Stream.empty();
        };
    }

    private static Deployment succeeded(Result<Deployment> result) {
        return result.fold(cause -> Assertions.<Deployment> fail(cause.message()), deployment -> deployment);
    }

    private static CanaryStage stage(int trafficPercent) {
        return CanaryStage.canaryStage(trafficPercent, 0).unwrap();
    }

    /// The committing node, with every command set it is handed kept in order.
    @SuppressWarnings("unchecked")
    private RabiaNode<KVCommand<AetherKey>> recordingNode() {
        var committing = committingNode(kvStore);

        return (RabiaNode<KVCommand<AetherKey>>) Proxy.newProxyInstance(RabiaNode.class.getClassLoader(),
                                                                        new Class[]{RabiaNode.class},
                                                                        (_, method, args) -> method.invoke(recorded(committing,
                                                                                                                    method,
                                                                                                                    args),
                                                                                                           args));
    }

    /// Keeps the command set of an `apply` call and hands back the node the call goes to.
    @SuppressWarnings("unchecked")
    private Object recorded(Object committing, Method method, Object[] args) {
        if ("apply".equals(method.getName())) {
            commandSets.add(List.copyOf((List<KVCommand<AetherKey>>) args[0]));
        }

        return committing;
    }
}
