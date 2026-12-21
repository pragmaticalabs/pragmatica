// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.FsmObserver;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;


/// Membership W1 L8b (ruling C-L8-1, C-L8B-1): the record-backed `CoreMembershipSource`, NOT wired (production callers 0).
/// Core membership comes from committed node records; the worker half of `allMembers` and the age stay on a real
/// [MembershipFsm]. Where the two disagree on role, the record wins.
class RecordBackedMembershipSourceTest {
    private static final NodeId SELF = NodeId.nodeId("node-self").unwrap();
    private static final NodeId PEER_B = NodeId.nodeId("node-b").unwrap();
    private static final NodeId PEER_C = NodeId.nodeId("node-c").unwrap();
    private static final NodeId WORKER = NodeId.nodeId("node-worker").unwrap();
    private static final NodeId PROMOTED = NodeId.nodeId("node-promoted").unwrap();
    private static final NodeId DEPARTED = NodeId.nodeId("node-departed").unwrap();

    private static MembershipFsm fsmWithCoresAndWorkers(NodeId... workers) {
        var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                              System::currentTimeMillis,
                                              Long.MAX_VALUE,
                                              TimeSpan.timeSpan(40).millis());

        fsm.seed(Set.of(SELF, PEER_B, PEER_C));
        for (var worker : workers) {
            countAsWorker(fsm, worker);
        }

        return fsm;
    }

    private static void countAsWorker(MembershipFsm fsm, NodeId worker) {
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(worker,
                                                 nodeAddress("10.0.0.2", 6000).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, "worker")));
        fsm.onSwimHealthy(worker, 1L);
        assertThat(fsm.workerCountedMembers()).as("arming: %s is counted as a worker by the FSM", worker)
                  .contains(worker);
    }

    private static NodeRecordValue record(NodePhase phase, NodeRecordRole role) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               role,
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               0L,
                                               0,
                                               none());
    }

    /// The core half comes from records, the worker half and the age from the FSM.
    @Test
    void recordBacked_coreFromRecords_workerHalfAndAgeFromFsm() {
        var fsm = fsmWithCoresAndWorkers(WORKER);
        var records = Map.of(SELF,
                             record(NodePhase.ACTIVE, NodeRecordRole.CORE),
                             PEER_B,
                             record(NodePhase.DRAINING, NodeRecordRole.CORE));
        var source = TopologyAssembly.recordBacked(() -> records, () -> fsm);

        assertThat(source.coreMembers().get()).containsExactlyInAnyOrder(SELF, PEER_B);
        assertThat(source.allMembers().get()).as("record cores plus the FSM worker half; PEER_C has no record")
                  .containsExactlyInAnyOrder(SELF, PEER_B, WORKER);
        assertThat(source.memberAgeMs().apply(WORKER).isPresent()).as("age is the FSM's: the FSM tracks the worker")
                  .isTrue();
        assertThat(source.memberAgeMs().apply(DEPARTED).isPresent()).as("an untracked id has no age").isFalse();
    }

    /// C-L8B-1 must-fail: a node CORE (ACTIVE) in the records and worker-counted in the FSM appears exactly once, as core.
    @Test
    void recordBacked_coreInRecordsWorkerInFsm_appearsOnceAsCore() {
        var fsm = fsmWithCoresAndWorkers(WORKER, PROMOTED);
        var records = Map.of(SELF,
                             record(NodePhase.ACTIVE, NodeRecordRole.CORE),
                             PROMOTED,
                             record(NodePhase.ACTIVE, NodeRecordRole.CORE));
        var source = TopologyAssembly.recordBacked(() -> records, () -> fsm);

        assertThat(source.coreMembers().get()).containsExactlyInAnyOrder(SELF, PROMOTED);
        assertThat(source.allMembers().get()).containsExactlyInAnyOrder(SELF, PROMOTED, WORKER);
        assertThat(source.allMembers().get()).as("allMembers size equals the number of distinct ids").hasSize(3);
    }

    /// C-L8B-1 must-fail: the record wins on role in a non-voter phase too: a DEPARTED CORE record whose node the FSM counts
    /// as worker is in neither set.
    @Test
    void recordBacked_departedCoreRecordCountedWorkerByFsm_inNeitherSet() {
        var fsm = fsmWithCoresAndWorkers(WORKER, DEPARTED);
        var records = Map.of(SELF,
                             record(NodePhase.ACTIVE, NodeRecordRole.CORE),
                             DEPARTED,
                             record(NodePhase.DEPARTED, NodeRecordRole.CORE));
        var source = TopologyAssembly.recordBacked(() -> records, () -> fsm);

        assertThat(source.coreMembers().get()).containsExactly(SELF);
        assertThat(source.allMembers().get()).containsExactlyInAnyOrder(SELF, WORKER);
    }

    /// An unpublished FSM reads as no FSM half and an unknown age; the record core half still answers.
    @Test
    void recordBacked_fsmUnpublished_recordCoresOnlyAndNoAge() {
        var records = Map.of(SELF, record(NodePhase.ACTIVE, NodeRecordRole.CORE));
        var source = TopologyAssembly.recordBacked(() -> records, () -> null);

        assertThat(source.allMembers().get()).containsExactly(SELF);
        assertThat(source.memberAgeMs().apply(SELF).isPresent()).isFalse();
    }

    /// C-L8B-1 G1: records are read from the KV store's applied content through `KVStore#forEach`; only `NodeRecordKey` rows
    /// holding a `NodeRecordValue` are read.
    @Test
    void committedNodeRecords_readsNodeRecordRowsFromTheStoreContent() {
        var store = new StubKvStore();

        store.put(NodeRecordKey.nodeRecordKey(SELF), record(NodePhase.ACTIVE, NodeRecordRole.CORE));
        store.put(NodeRecordKey.nodeRecordKey(WORKER), record(NodePhase.ACTIVE, NodeRecordRole.WORKER));
        var records = TopologyAssembly.committedNodeRecords(store).get();

        assertThat(records.keySet()).containsExactlyInAnyOrder(SELF, WORKER);
        assertThat(records.get(WORKER).role()).isEqualTo(NodeRecordRole.WORKER);
    }

    private static final class StubKvStore extends KVStore<AetherKey, AetherValue> {
        private final Map<AetherKey, AetherValue> content = new HashMap<>();

        StubKvStore() {
            super(MessageRouter.mutable(),
                  new Serializer() {
                      @Override
                      public <T> void write(ByteBuf byteBuf, T object) {}
                  },
                  null);
        }

        void put(AetherKey key, AetherValue value) {
            content.put(key, value);
        }

        @Override
        public Map<AetherKey, AetherValue> snapshot() {
            return Map.copyOf(content);
        }
    }
}
