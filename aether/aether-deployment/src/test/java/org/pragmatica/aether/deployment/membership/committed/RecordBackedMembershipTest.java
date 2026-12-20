// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.pragmatica.lang.Option.none;
import static org.assertj.core.api.Assertions.assertThat;


/// Invariant `CountedEqualsCommittedActiveCores` (membership W1 L8b): the record source counts a node exactly when its record
/// is a CORE-role voter (ACTIVE or DRAINING); every other phase and every WORKER record is uncounted.
class RecordBackedMembershipTest {
    private static final NodeId NODE = NodeId.nodeId("core-1").unwrap();

    static Stream<Object[]> phaseRoleTable() {
        return Stream.of(NodePhase.values()).flatMap(phase -> Stream.of(NodeRecordRole.CORE, NodeRecordRole.WORKER).map(role -> new Object[]{phase, role, counted(phase,
                                                                                                                                                                  role)}));
    }

    private static boolean counted(NodePhase phase, NodeRecordRole role) {
        return role == NodeRecordRole.CORE && (phase == NodePhase.ACTIVE || phase == NodePhase.DRAINING);
    }

    @ParameterizedTest
    @MethodSource("phaseRoleTable")
    void coreMembers_everyPhaseTimesRole_countsOnlyCoreVoters(NodePhase phase, NodeRecordRole role, boolean expected) {
        var members = RecordBackedMembership.coreMembers(Map.of(NODE, record(phase, role)));

        assertThat(members.contains(NODE)).as("%s %s counted", phase, role).isEqualTo(expected);
    }

    @Test
    void coreMembers_departedCoreRecord_isNotCounted() {
        assertThat(RecordBackedMembership.coreMembers(Map.of(NODE, record(NodePhase.DEPARTED, NodeRecordRole.CORE)))).isEmpty();
    }

    @Test
    void coreMembers_admittedCoreRecord_isNotCounted() {
        assertThat(RecordBackedMembership.coreMembers(Map.of(NODE, record(NodePhase.ADMITTED, NodeRecordRole.CORE)))).isEmpty();
    }

    @Test
    void coreRecordIds_everyPhase_includesCoreOnly() {
        var worker = NodeId.nodeId("worker-1").unwrap();
        var records = Map.of(NODE,
                             record(NodePhase.FREED, NodeRecordRole.CORE),
                             worker,
                             record(NodePhase.ACTIVE, NodeRecordRole.WORKER));

        assertThat(RecordBackedMembership.coreRecordIds(records)).isEqualTo(Set.of(NODE));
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
}
