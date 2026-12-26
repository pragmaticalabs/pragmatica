// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.utility.ULID;

import static org.assertj.core.api.Assertions.assertThat;

/// #4334: the node FSM of the assembled system mints its submission ids from the source of the cluster node it submits to, so a refusal
/// that reached the node puts every later submission of the FSM above the refusing stamp.
class Fsm2SystemMintFloorTest {
    private static final Artifact ORDERS = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private static final long HOUR_MILLIS = 3_600_000L;

    @Test
    void nodeSubmission_afterTheNodeWasToldOfARefusingStamp_isAboveIt() {
        var refusing = ULID.ulidAbove(ULID.NIL, System.currentTimeMillis() + HOUR_MILLIS);

        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false).assembled()) {
            harness.cluster.submissionIds().raiseTo(refusing);
            harness.commitLeader();
            harness.router.route(ClusterStateNotification.active());
            harness.awaitThat(() -> harness.system.map(system -> system.nodeInterpreter().model().active()).or(false));
            harness.put(SliceTargetKey.sliceTargetKey(ORDERS.base()), SliceTargetValue.sliceTargetValue(ORDERS.version(), 1, 1, TARGET_OWNER));
            harness.leaderPut(SliceDesiredKey.sliceDesiredKey(Fsm2Harness.SELF, ORDERS),
                              new SliceDesiredValue(SliceGoal.ACTIVE, new Generation(3L, 1L), 1L));
            harness.awaitThat(() -> !harness.cluster.submitted.isEmpty());

            assertThat(harness.cluster.submitted).allSatisfy(id -> assertThat(id.stamp().unwrap()).isGreaterThan(refusing));
        }
    }
}
