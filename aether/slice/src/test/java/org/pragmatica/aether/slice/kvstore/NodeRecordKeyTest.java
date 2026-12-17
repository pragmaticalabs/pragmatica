// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeLeaseKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RuntimeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.cluster.state.kvstore.HolderGuarded;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L2: the node record key, the quorum heartbeat key and the holder keys of the two inert fences. The classification
/// rows (RuntimeKey, never ClusterStateKey) are pinned here; the backup consequence is `NodeRecordNotBackedUpTest`'s.
class NodeRecordKeyTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();

    @Test
    void nodeRecordKey_withNodeId_buildsKey() {
        var key = NodeRecordKey.nodeRecordKey(NODE);

        assertThat(key.nodeId()).isEqualTo(NODE);
        assertThat(key.asString()).isEqualTo("node-record/core-7");
        assertThat(key.toString()).isEqualTo(key.asString());
    }

    @Test
    void nodeRecordKey_parse_roundTrip_preservesNodeId() {
        var key = NodeRecordKey.nodeRecordKey(NODE);

        NodeRecordKey.nodeRecordKey(key.asString())
                     .onFailureRun(Assertions::fail)
                     .onSuccess(parsed -> assertThat(parsed).isEqualTo(key));
    }

    @Test
    void nodeRecordKey_parse_missingPrefix_fails() {
        assertThat(NodeRecordKey.nodeRecordKey("node-records/core-7").isFailure()).isTrue();
        assertThat(NodeRecordKey.nodeRecordKey("node-lease/core-7").isFailure()).isTrue();
    }

    @Test
    void nodeRecordKey_parse_missingNodeId_fails() {
        assertThat(NodeRecordKey.nodeRecordKey("node-record/").isFailure()).isTrue();
    }

    @Test
    void quorumHeartbeatKey_hasOneRow_andParsesBackToIt() {
        var key = QuorumHeartbeatKey.INSTANCE;

        assertThat(key.asString()).isEqualTo("quorum-heartbeat/current");
        assertThat(key.toString()).isEqualTo(key.asString());
        QuorumHeartbeatKey.quorumHeartbeatKey(key.asString())
                          .onFailureRun(Assertions::fail)
                          .onSuccess(parsed -> assertThat(parsed).isEqualTo(key));
    }

    @Test
    void quorumHeartbeatKey_parse_anythingElse_fails() {
        assertThat(QuorumHeartbeatKey.quorumHeartbeatKey("quorum-heartbeat/").isFailure()).isTrue();
        assertThat(QuorumHeartbeatKey.quorumHeartbeatKey("quorum-heartbeat/other").isFailure()).isTrue();
        assertThat(QuorumHeartbeatKey.quorumHeartbeatKey("drain-ledger/current").isFailure()).isTrue();
    }

    /// C-L2-1: the node record names a node of the running cluster, so it is RuntimeKey and never a ClusterStateKey; a leader transaction alone
    /// writes it. The heartbeat row is RuntimeKey too (seams S4).
    @Test
    void theNewKeys_areRuntimeKeys_andNeverClusterStateKeys() {
        assertThat(RuntimeKey.class.isAssignableFrom(NodeRecordKey.class) && !ClusterStateKey.class.isAssignableFrom(NodeRecordKey.class)).as("NodeRecordKey is a RuntimeKey and never a ClusterStateKey").isTrue();
        assertThat(RuntimeKey.class.isAssignableFrom(QuorumHeartbeatKey.class) && !ClusterStateKey.class.isAssignableFrom(QuorumHeartbeatKey.class)).as("QuorumHeartbeatKey is a RuntimeKey and never a ClusterStateKey").isTrue();
        assertThat(LeaderAuthorizedKey.class.isAssignableFrom(NodeRecordKey.class)).as("NodeRecordKey is a LeaderAuthorizedKey").isTrue();
        assertThat(LeaderAuthorizedKey.class.isAssignableFrom(QuorumHeartbeatKey.class)).as("QuorumHeartbeatKey is not").isFalse();
    }

    /// Facts the backup enforcer relies on: the two keys the inert fences guard are runtime rows too.
    @Test
    void theGuardedKeys_areRuntimeKeys() {
        assertThat(RuntimeKey.class.isAssignableFrom(NodeLeaseKey.class) && !ClusterStateKey.class.isAssignableFrom(NodeLeaseKey.class)).as("NodeLeaseKey is a RuntimeKey and never a ClusterStateKey").isTrue();
        assertThat(RuntimeKey.class.isAssignableFrom(SliceObservedKey.class) && !ClusterStateKey.class.isAssignableFrom(SliceObservedKey.class)).as("SliceObservedKey is a RuntimeKey and never a ClusterStateKey").isTrue();
    }

    @Test
    void nodeLeaseKey_isHolderGuarded_byTheNodesRecord() {
        assertThat(NodeLeaseKey.nodeLeaseKey(NODE).holderKey()).isEqualTo(Option.some(NodeRecordKey.nodeRecordKey(NODE)));
        assertThat(NodeLeaseKey.nodeLeaseKey(NODE)).isInstanceOf(HolderGuarded.class);
    }

    @Test
    void sliceObservedKey_isHolderGuarded_byTheNodesRecord() {
        assertThat(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT).holderKey()).isEqualTo(Option.some(NodeRecordKey.nodeRecordKey(NODE)));
        assertThat(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT)).isInstanceOf(HolderGuarded.class);
    }

    /// Q13: a node record reaches a worker (O(cores)); the heartbeat row never does.
    @Test
    void replicaFilter_includesTheNodeRecord_andExcludesTheHeartbeat() {
        assertThat(ReplicaFilter.excludesAetherKey(NodeRecordKey.nodeRecordKey(NODE))).as("node record INCLUDED").isFalse();
        assertThat(ReplicaFilter.excludesAetherKey(QuorumHeartbeatKey.INSTANCE)).as("heartbeat EXCLUDED").isTrue();
        assertThat(ReplicaFilter.excludesAetherKey(NodeLeaseKey.nodeLeaseKey(NODE))).as("control: a plain included key").isFalse();
    }
}
