// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RuntimeKey;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.AssignmentGuarded;
import org.pragmatica.cluster.state.kvstore.FencedWriteOnly;
import org.pragmatica.cluster.state.kvstore.HolderGuarded;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.cluster.state.kvstore.PresenceGuarded;
import org.pragmatica.cluster.state.kvstore.ValueTypedKey;

import static org.assertj.core.api.Assertions.assertThat;

/// Streams Wave 1 lane K, census of `AetherKey.Streams`.
///
/// Invariant I-1 (key half): every stream key but the name index carries a `StreamUid` component, so a stream is addressed by its uid and never by
/// a name. Backup scope: the six cluster-state keys are `ClusterStateKey` (backed up), the holder and the landing mark are `RuntimeKey` (never backed up). Markers: which
/// key is leader-authorized, assignment-guarded, fenced-write-only and holder-guarded is pinned per key, so a marker that drops off a key fails here
/// by name. Enforcer: reflection over the nested records (`getPermittedSubclasses` does not see them through the plain interface). Failing input: a
/// key added without a uid, a ninth record, a holder re-rooted under `ClusterStateKey`, or a marker dropped.
class StreamKeysCarryStreamUidTest {
    private static final List<Class<?>> RECORDS = Arrays.stream(AetherKey.Streams.class.getDeclaredClasses())
                                                        .filter(Class::isRecord)
                                                        .sorted((a, b) -> a.getSimpleName().compareTo(b.getSimpleName()))
                                                        .toList();

    private static List<String> names(Stream<Class<?>> types) {
        return types.map(Class::getSimpleName).sorted().toList();
    }

    private static boolean hasUid(Class<?> type) {
        return Arrays.stream(type.getRecordComponents()).anyMatch(component -> component.getType() == StreamUid.class);
    }

    @Test
    void census_countsExactlyTheNineKeys() {
        assertThat(names(RECORDS.stream())).containsExactly("ConsumerGroupKey",
                                                            "CursorKey",
                                                            "DeclaredLossKey",
                                                            "EntityCheckpointKey",
                                                            "LandingMarkKey",
                                                            "PartitionMetaKey",
                                                            "StreamDefKey",
                                                            "StreamHolderKey",
                                                            "StreamNameIndexKey");
    }

    @Test
    void everyKeyButTheNameIndex_carriesAStreamUid() {
        assertThat(names(RECORDS.stream().filter(StreamKeysCarryStreamUidTest::hasUid))).as("keys with a StreamUid component")
                                                                                         .containsExactly("ConsumerGroupKey",
                                                                                                          "CursorKey",
                                                                                                          "DeclaredLossKey",
                                                                                                          "EntityCheckpointKey",
                                                                                                          "LandingMarkKey",
                                                                                                          "PartitionMetaKey",
                                                                                                          "StreamDefKey",
                                                                                                          "StreamHolderKey");
    }

    @Test
    void sevenKeysAreClusterState_andTheHolderAndTheLandingMarkAreRuntime() {
        assertThat(names(RECORDS.stream().filter(ClusterStateKey.class::isAssignableFrom))).as("backed-up roots")
                                                                                            .containsExactly("ConsumerGroupKey",
                                                                                                             "CursorKey",
                                                                                                             "DeclaredLossKey",
                                                                                                             "EntityCheckpointKey",
                                                                                                             "PartitionMetaKey",
                                                                                                             "StreamDefKey",
                                                                                                             "StreamNameIndexKey");
        assertThat(names(RECORDS.stream().filter(RuntimeKey.class::isAssignableFrom))).as("runtime roots").containsExactly("LandingMarkKey", "StreamHolderKey");
    }

    @Test
    void markers_arePinnedPerKey() {
        assertThat(names(RECORDS.stream().filter(LeaderAuthorizedKey.class::isAssignableFrom))).as("LeaderAuthorizedKey")
                                                                                                 .containsExactly("ConsumerGroupKey",
                                                                                                                  "DeclaredLossKey",
                                                                                                                  "LandingMarkKey",
                                                                                                                  "PartitionMetaKey",
                                                                                                                  "StreamDefKey",
                                                                                                                  "StreamNameIndexKey");
        assertThat(names(RECORDS.stream().filter(AssignmentGuarded.class::isAssignableFrom))).as("AssignmentGuarded").containsExactly("CursorKey");
        assertThat(names(RECORDS.stream().filter(FencedWriteOnly.class::isAssignableFrom))).as("FencedWriteOnly").containsExactly("StreamHolderKey");
        assertThat(names(RECORDS.stream().filter(HolderGuarded.class::isAssignableFrom))).as("HolderGuarded").containsExactly("StreamHolderKey");
        assertThat(names(RECORDS.stream().filter(PresenceGuarded.class::isAssignableFrom))).as("PresenceGuarded").containsExactly("LandingMarkKey");
        assertThat(names(RECORDS.stream().filter(ValueTypedKey.class::isAssignableFrom))).as("ValueTypedKey").containsExactly("DeclaredLossKey", "LandingMarkKey");
    }
}
