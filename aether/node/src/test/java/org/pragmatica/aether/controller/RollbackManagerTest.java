// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.RollbackConfig;
import org.pragmatica.aether.invoke.SliceFailureEvent;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.PreviousVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PreviousVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Serializer;
import io.netty.buffer.ByteBuf;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(value = 60, unit = SECONDS)
class RollbackManagerTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId LEADER = NodeId.nodeId("node-1").unwrap();

    private RollbackConfig config;
    private TestClusterNode clusterNode;
    private TestKVStore kvStore;
    private TestLeaderManager leaderManager;
    private RollbackManager rollbackManager;

    @BeforeEach
    void setup() {
        config = RollbackConfig.rollbackConfig();
        clusterNode = new TestClusterNode(SELF);
        kvStore = new TestKVStore();
        kvStore.seedCommittedLeader(SELF);
        leaderManager = new TestLeaderManager();
        rollbackManager = RollbackManager.rollbackManager(SELF, config, clusterNode, kvStore, leaderManager);
    }

    @Nested
    class DisabledRollback {
        @Test
        void disabled_ignoresAllEvents() {
            var disabled = RollbackManager.disabled();
            var artifact = Artifact.artifact("org.example:test:1.0.0").unwrap();

            disabled.onAllInstancesFailed(createFailureEvent(artifact));

            assertThat(disabled.getStats(artifact.base()).isEmpty()).isTrue();
        }
    }

    @Nested
    class LeaderAwareness {
        @Test
        void nonLeader_doesNotTrackVersionChanges() {
            var v1 = Artifact.artifact("org.example:test:1.0.0").unwrap();
            var v2 = Artifact.artifact("org.example:test:2.0.0").unwrap();

            simulateSliceTargetChange(v1);
            simulateSliceTargetChange(v2);

            assertThat(clusterNode.appliedCommands).isEmpty();
        }

        @Test
        void leader_tracksVersionChanges() {
            leaderManager.setLeader(true);
            rollbackManager.activate();
            var v1 = Artifact.artifact("org.example:test:1.0.0").unwrap();
            var v2 = Artifact.artifact("org.example:test:2.0.0").unwrap();

            simulateSliceTargetChange(v1);
            simulateSliceTargetChange(v2);

            assertThat(clusterNode.appliedCommands).hasSize(1);
            var command = clusterNode.appliedCommands.getFirst();
            // #2613: the record is a guarded leader transaction, never a plain put.
            assertThat(command).isInstanceOf(KVCommand.LeaderTransaction.class);
            var mutations = ((KVCommand.LeaderTransaction<?, ?>) command).mutations();
            assertThat(mutations).hasSize(1);
            assertThat(mutations.getFirst().key()).isInstanceOf(PreviousVersionKey.class);
        }
    }

    @Nested
    class RollbackTriggering {
        @BeforeEach
        void becomeLeader() {
            leaderManager.setLeader(true);
            rollbackManager.activate();
        }

        @Test
        void noPreviousVersion_doesNotRollback() {
            var artifact = Artifact.artifact("org.example:test:1.0.0").unwrap();

            simulateSliceTargetChange(artifact);
            rollbackManager.onAllInstancesFailed(createFailureEvent(artifact));

            assertThat(clusterNode.appliedCommands).isEmpty();
        }

        @Test
        void withPreviousVersion_triggersRollback() {
            var v1 = Artifact.artifact("org.example:test:1.0.0").unwrap();
            var v2 = Artifact.artifact("org.example:test:2.0.0").unwrap();

            simulateSliceTargetChange(v1);
            simulateSliceTargetChange(v2);
            clusterNode.appliedCommands.clear();

            rollbackManager.onAllInstancesFailed(createFailureEvent(v2));

            // #1573: ONE fenced leader transaction — the persisted rollback record first, then the target.
            assertThat(clusterNode.appliedCommands).hasSize(1);
            assertThat(clusterNode.appliedCommands.getFirst()).isInstanceOf(KVCommand.LeaderTransaction.class);
            var mutations = ((KVCommand.LeaderTransaction<?, ?>) clusterNode.appliedCommands.getFirst()).mutations();
            assertThat(mutations).hasSize(2);
            assertThat(mutations.getFirst().key()).isInstanceOf(PreviousVersionKey.class);
            assertThat(mutations.get(1).key()).isInstanceOf(SliceTargetKey.class);
            var sliceTargetKey = (SliceTargetKey) mutations.get(1).key();
            assertThat(sliceTargetKey.artifactBase()).isEqualTo(v1.base());
            var sliceTargetValue = (SliceTargetValue) mutations.get(1).replacement().unwrap();
            assertThat(sliceTargetValue.currentVersion().withQualifier()).isEqualTo("1.0.0");
        }
    }

    @Nested
    class StatsTracking {
        @BeforeEach
        void becomeLeader() {
            leaderManager.setLeader(true);
            rollbackManager.activate();
        }

        @Test
        void afterRollback_statsAreUpdated() {
            var v1 = Artifact.artifact("org.example:test:1.0.0").unwrap();
            var v2 = Artifact.artifact("org.example:test:2.0.0").unwrap();

            simulateSliceTargetChange(v1);
            simulateSliceTargetChange(v2);
            clusterNode.appliedCommands.clear();

            rollbackManager.onAllInstancesFailed(createFailureEvent(v2));
            deliverCommittedRecord(committedRollbackRecord());

            var stats = rollbackManager.getStats(v2.base());
            assertThat(stats.isPresent()).isTrue();

            stats.onPresent(s -> {
                assertThat(s.rollbackCount()).isEqualTo(1);
                assertThat(s.lastRolledBackFrom().isPresent()).isTrue();
                assertThat(s.lastRolledBackFrom().unwrap().withQualifier()).isEqualTo("2.0.0");
                assertThat(s.lastRolledBackTo().isPresent()).isTrue();
                assertThat(s.lastRolledBackTo().unwrap().withQualifier()).isEqualTo("1.0.0");
            });
        }

        @Test
        void resetRollbackCount_clearsStats() {
            var v1 = Artifact.artifact("org.example:test:1.0.0").unwrap();
            var v2 = Artifact.artifact("org.example:test:2.0.0").unwrap();

            simulateSliceTargetChange(v1);
            simulateSliceTargetChange(v2);
            clusterNode.appliedCommands.clear();

            rollbackManager.onAllInstancesFailed(createFailureEvent(v2));
            var rolledBack = committedRollbackRecord();
            deliverCommittedRecord(rolledBack);
            rollbackManager.resetRollbackCount(v2.base());

            // D1-react: the mirror holds only committed values, so the reset reaches the stats when its record commits.
            assertThat(rollbackManager.getStats(v2.base()).map(RollbackManager.RollbackStats::rollbackCount))
                .as("an uncommitted reset leaves the committed count")
                .isEqualTo(Option.some(1));

            deliverCommittedRecord(rolledBack.withRollbackCountReset());

            var stats = rollbackManager.getStats(v2.base());
            assertThat(stats.isPresent()).isTrue();
            stats.onPresent(s -> assertThat(s.rollbackCount()).isZero());
        }
    }

    // Helper methods

    /// The rollback record the last submitted leader transaction writes (the double accepts it; it never reaches the store).
    private PreviousVersionValue committedRollbackRecord() {
        return clusterNode.appliedCommands.stream()
                                          .filter(KVCommand.LeaderTransaction.class::isInstance)
                                          .map(command -> (KVCommand.LeaderTransaction<?, ?>) command)
                                          .flatMap(transaction -> transaction.mutations().stream())
                                          .filter(mutation -> mutation.key() instanceof PreviousVersionKey)
                                          .map(mutation -> (PreviousVersionValue) mutation.replacement().unwrap())
                                          .reduce((first, second) -> second)
                                          .orElseThrow();
    }

    /// The committed record's notification: the mirror's one counter writer.
    private void deliverCommittedRecord(PreviousVersionValue record) {
        var key = PreviousVersionKey.previousVersionKey(record.artifactBase());

        rollbackManager.onPreviousVersionPut(new ValuePut<>(new KVCommand.Put<>(key, record), Option.none()));
    }
    private void simulateSliceTargetChange(Artifact artifact) {
        var key = SliceTargetKey.sliceTargetKey(artifact.base());
        var replaced = kvStore.getTyped(key, SliceTargetValue.class);
        var value = SliceTargetValue.sliceTargetValue(artifact.version(), 1, TARGET_OWNER);
        var put = new KVCommand.Put<SliceTargetKey, SliceTargetValue>(key, value);
        // #2613: the record is derived from the committed target, so the target is committed before the notification.
        kvStore.process(kvStore.createBatch(List.<KVCommand<AetherKey>>of(new KVCommand.Put<AetherKey, AetherValue>(key, value))));
        var notification = new ValuePut<>(put, replaced);
        rollbackManager.onSliceTargetPut(notification);
    }

    private SliceFailureEvent.AllInstancesFailed createFailureEvent(Artifact artifact) {
        return SliceFailureEvent.AllInstancesFailed.allInstancesFailed(
            "request-123",
            artifact,
            MethodName.methodName("doSomething").unwrap(),
            Option.some(Causes.cause("Test failure")),
            List.of(NodeId.nodeId("node-2").unwrap(), NodeId.nodeId("node-3").unwrap())
        );
    }

    // Test doubles
    static class TestClusterNode implements ClusterNode<KVCommand<AetherKey>> {
        private final NodeId self;
        final List<KVCommand<AetherKey>> appliedCommands = new CopyOnWriteArrayList<>();

        TestClusterNode(NodeId self) {
            this.self = self;
        }

        @Override
        public NodeId self() {
            return self;
        }

        @Override
        public TopologyManager topologyManager() {
            return null;
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            appliedCommands.addAll(commands);
            return Promise.success((List<R>) commands.stream().map(TestClusterNode::accepted).toList());
        }

        /// #1573 N2: a rollback is a leader transaction; this double accepts every one.
        private static Object accepted(KVCommand<AetherKey> command) {
            return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
                   ? new KVCommand.TransactionResult(transaction.transactionId(), true)
                   : Unit.unit();
        }
    }

    static class TestKVStore extends KVStore<AetherKey, AetherValue> {
        private final ConcurrentHashMap<AetherKey, AetherValue> data = new ConcurrentHashMap<>();

        TestKVStore() {
            super(MessageRouter.mutable(), new Serializer() {
                @Override
                public <T> void write(ByteBuf byteBuf, T object) {}
            }, null);
        }

        /// #1573 N2: a rollback commits only while this node is the committed leader.
        @SuppressWarnings({"unchecked", "rawtypes"})
        void seedCommittedLeader(NodeId leader) {
            process(createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(leader, 1)))));
        }

        @Override
        public Map<AetherKey, AetherValue> snapshot() {
            return new ConcurrentHashMap<>(data);
        }

        void put(AetherKey key, AetherValue value) {
            data.put(key, value);
        }
    }

    static class TestLeaderManager implements LeaderManager {
        private volatile boolean leader = false;

        void setLeader(boolean value) {
            this.leader = value;
        }

        @Override public Option<NodeId> leader() {
            return leader ? Option.some(LEADER) : Option.none();
        }

        @Override public boolean isLeader() {
            return leader;
        }

        @Override public Option<Long> currentLeaderEpoch() {
            return Option.none();
        }

        @Override public void onLeaderCommitted(NodeId leader) {}
        @Override public void triggerElection() {}
        @Override public void stop() {}
        @Override public void peerJoined(org.pragmatica.consensus.topology.TransportObservation.PeerJoined p) {}
        @Override public void peerDisconnected(org.pragmatica.consensus.topology.TransportObservation.PeerDisconnected p) {}
        @Override public void peerObservedFaulty(org.pragmatica.consensus.topology.TransportObservation.PeerObservedFaulty p) {}
        @Override public void peerReconnected(org.pragmatica.consensus.topology.TransportObservation.PeerReconnected p) {}
        @Override public void watchClusterState(org.pragmatica.consensus.topology.ClusterStateNotification q) {}
    }
}
