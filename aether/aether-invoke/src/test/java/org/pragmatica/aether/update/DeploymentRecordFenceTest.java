// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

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
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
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
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.seedLeaderAndOwner;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4328: a deployment record changes only by a transaction that the applier refuses unless the committed leader is the writing node and
/// the committed record is the one the command was built from.
///
/// Every race is forced the way consensus orders it: the late command is built from the record it read, the other command commits, and
/// only then does the late command reach the applier ([#beforeNextCommit]). Only consensus is faked; every command set is applied to the
/// store the manager reads, and all assertions are over committed values.
class DeploymentRecordFenceTest {
    private static final Version OLD = Version.version("1.0.0").unwrap();
    private static final Version NEW = Version.version("2.0.0").unwrap();
    private static final Artifact SLICE = Artifact.artifact("org.test:first-slice:1.0.0").unwrap();
    private static final ArtifactBase BASE = SLICE.base();
    private static final String BLUEPRINT = "org.test:my-app:1.0.0";
    private static final NodeId SUCCESSOR = NodeId.nodeId("node-2").unwrap();

    private final List<List<KVCommand<AetherKey>>> commandSets = new ArrayList<>();

    private Runnable beforeNextCommit = () -> {};

    private KVStore<AetherKey, AetherValue> kvStore;
    private DeploymentManager manager;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        publish(SLICE);
        commit(kvStore,
               List.of(new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(BASE),
                                                                 SliceTargetValue.sliceTargetValue(OLD, 3))));
        seedLeaderAndOwner(kvStore);
        manager = DeploymentManager.deploymentManager(racingNode(), kvStore);
        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
    }

    @Nested
    class LateCommand {
        @Test
        void promote_rollbackCommitsFirst_staysRolledBack() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.rollback(id)));
            var late = manager.promote(id);

            assertEnded(id, DeploymentState.ROLLED_BACK, OLD);
            assertThat(late.isFailure()).as("the late promote is refused").isTrue();
        }

        @Test
        void promote_completeCommitsFirst_staysCompleted() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.complete(id)));
            var late = manager.promote(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertThat(late.isFailure()).as("the late promote is refused").isTrue();
        }

        @Test
        void rollback_completeCommitsFirst_staysCompleted() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.complete(id)));
            var late = manager.rollback(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertThat(late.isFailure()).as("the late rollback is refused").isTrue();
        }
    }

    @Nested
    class DeposedNode {
        @Test
        void promote_successorCommittedAndApplied_refused() {
            assertRefusedAfterDeposition(id -> manager.promote(id));
        }

        @Test
        void complete_successorCommittedAndApplied_refused() {
            assertRefusedAfterDeposition(id -> manager.complete(id));
        }

        @Test
        void rollback_successorCommittedAndApplied_refused() {
            assertRefusedAfterDeposition(id -> manager.rollback(id));
        }

        @Test
        void start_successorCommittedAndApplied_refused() {
            commitLeader(SUCCESSOR);
            assertThat(start().isFailure()).isTrue();
            assertThat(activeRecords()).isEmpty();
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        /// The successor commits while the deposed node's command is on its way: the applier refuses it, and the rebuild does not
        /// adopt the successor's leadership.
        @Test
        void promote_successorCommitsFirst_refused() {
            var id = succeeded(start()).deploymentId();
            var before = committedRecord(id);

            beforeNextCommit(() -> commitLeader(SUCCESSOR));
            assertThat(manager.promote(id).isFailure()).isTrue();
            assertThat(committedRecord(id)).isEqualTo(before);
        }

        private void assertRefusedAfterDeposition(java.util.function.Function<String, Result<Deployment>> command) {
            var id = succeeded(start()).deploymentId();
            var before = committedRecord(id);
            var routing = kvStore.get(VersionRoutingKey.versionRoutingKey(BASE));

            commitLeader(SUCCESSOR);
            assertThat(command.apply(id).isFailure()).isTrue();
            assertThat(committedRecord(id)).isEqualTo(before);
            assertThat(kvStore.get(VersionRoutingKey.versionRoutingKey(BASE))).isEqualTo(routing);
            assertThat(committedTarget().currentVersion()).isEqualTo(NEW);
        }
    }

    @Nested
    class InterleavedStarts {
        @Test
        void start_otherStartOfTheBlueprintCommitsFirst_leavesOneActiveDeployment() {
            beforeNextCommit(() -> succeeded(start()));
            var loser = start();

            assertThat(activeRecords()).hasSize(1);
            assertThat(loser.isFailure()).as("the losing start is refused").isTrue();
            assertThat(messageOf(loser)).contains(activeRecords().getFirst().deploymentId());
        }
    }

    private void assertEnded(String id, DeploymentState state, Version target) {
        assertThat(committedRecord(id).state()).isEqualTo(state.name());
        assertThat(kvStore.get(VersionRoutingKey.versionRoutingKey(BASE)).isEmpty()).as("no routing entry").isTrue();
        assertThat(committedTarget().currentVersion()).isEqualTo(target);
    }

    private Result<Deployment> start() {
        return manager.start(BLUEPRINT,
                             NEW,
                             DeploymentStrategy.BLUE_GREEN,
                             new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()),
                             HealthThresholds.DEFAULT,
                             CleanupPolicy.GRACE_PERIOD,
                             3);
    }

    private void publish(Artifact... slices) {
        var resolved = List.of(slices)
                           .stream()
                           .map(slice -> ResolvedSlice.resolvedSlice(slice, 3, false).unwrap())
                           .toList();
        var blueprint = ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(BLUEPRINT).unwrap(),
                                                            resolved);

        commit(kvStore,
               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                 AppBlueprintValue.appBlueprintValue(blueprint))));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId leader) {
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               new LeaderValue(leader, 2)))));
    }

    private DeploymentValue committedRecord(String id) {
        return (DeploymentValue) kvStore.get(DeploymentKey.deploymentKey(id))
                                        .unwrap();
    }

    private SliceTargetValue committedTarget() {
        return (SliceTargetValue) kvStore.get(SliceTargetKey.sliceTargetKey(BASE))
                                         .unwrap();
    }

    private List<DeploymentValue> activeRecords() {
        var active = new ArrayList<DeploymentValue>();

        kvStore.forEach(DeploymentKey.class, DeploymentValue.class, (_, value) -> active.add(value));
        active.removeIf(value -> DeploymentState.valueOf(value.state()).isTerminal());

        return active;
    }

    private static Deployment succeeded(Result<Deployment> result) {
        return result.fold(cause -> Assertions.<Deployment> fail(cause.message()), deployment -> deployment);
    }

    private static String messageOf(Result<Deployment> result) {
        return result.fold(cause -> cause.message(),
                           deployment -> Assertions.<String> fail("Unexpected success: " + deployment));
    }

    /// Runs `other` once, between the next command set being built and being applied.
    private void beforeNextCommit(Runnable other) {
        beforeNextCommit = () -> {
            beforeNextCommit = () -> {};
            other.run();
        };
    }

    @SuppressWarnings("unchecked")
    private RabiaNode<KVCommand<AetherKey>> racingNode() {
        var committing = committingNode(kvStore);

        return (RabiaNode<KVCommand<AetherKey>>) Proxy.newProxyInstance(RabiaNode.class.getClassLoader(),
                                                                        new Class[]{RabiaNode.class},
                                                                        (_, method, args) -> raced(committing,
                                                                                                   method,
                                                                                                   args));
    }

    @SuppressWarnings("unchecked")
    private Object raced(RabiaNode<KVCommand<AetherKey>> committing, Method method, Object[] args) throws Throwable {
        if ("apply".equals(method.getName())) {
            beforeNextCommit.run();
            commandSets.add(List.copyOf((List<KVCommand<AetherKey>>) args[0]));
        }

        try {
            return method.invoke(committing, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
