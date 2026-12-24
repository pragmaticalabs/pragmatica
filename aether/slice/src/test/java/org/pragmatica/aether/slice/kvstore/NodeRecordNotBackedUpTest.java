// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Map;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeIdHighWaterKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeIdHighWaterValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// Ruling C-L2-1, the backup enforcer: a backup taken from a state holding a node record and the node-id high-water mark contains the
/// high-water entry and NO node-record entry. The reader is `BackupEntryCodec` (`isBackedUp`, which admits only a backed-up
/// `ClusterStateKey`); declaring `NodeRecordKey` a `ClusterStateKey` turns this red. The high-water entry is the control: it proves the
/// document is not simply empty. The quorum heartbeat row is held out the same way.
class NodeRecordNotBackedUpTest {
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(BackupFixtures.codec());
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();

    private static NodeRecordValue record() {
        return NodeRecordValue.nodeRecordValue(1L,
                                               NodePhase.ACTIVE,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    @Test
    void backup_carriesTheHighWaterEntry_andNoNodeRecordEntry() {
        var highWater = NodeIdHighWaterKey.nodeIdHighWaterKey("hetzner-eu", "core");
        var nodeRecord = NodeRecordKey.nodeRecordKey(NODE);
        var entries = Map.<AetherKey, AetherValue>of(highWater, new NodeIdHighWaterValue(7), nodeRecord, record());

        assertThat(BackupEntryCodec.isBackedUp(highWater)).as("control: the high-water mark is backed up").isTrue();
        assertThat(BackupEntryCodec.isBackedUp(nodeRecord)).as("a node record is not").isFalse();
        CODEC.encode(42L, entries)
             .onFailure(cause -> Assertions.fail(cause.message()))
             .onSuccess(document -> assertThat(document).contains(highWater.asString()).doesNotContain(nodeRecord.asString()))
             .flatMap(CODEC::decode)
             .onFailure(cause -> Assertions.fail(cause.message()))
             .onSuccess(restored -> assertThat(restored.entries()).containsOnlyKeys(highWater));
    }

    @Test
    void quorumHeartbeatRow_isNeverBackedUp() {
        assertThat(BackupEntryCodec.isBackedUp(QuorumHeartbeatKey.INSTANCE)).isFalse();
    }
}
