// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #2146: the only two answers that prove a machine gone, and only when nothing carries the node's label.
class AbsenceProofTest {
    private static final NodeId NODE = new NodeId("n-1");
    private static final InstanceId ID = new InstanceId("i-1");

    @Test
    void anEmptyListingAndNotFound_isAProofOfThatInstance() {
        AbsenceProof.absenceProof(NODE, "i-1", List.of(), notFound())
                    .onEmpty(() -> org.junit.jupiter.api.Assertions.fail("not found is absence"))
                    .onPresent(proof -> {
                        assertThat(proof.node()).isEqualTo(NODE);
                        assertThat(proof.instanceId()).isEqualTo("i-1");
                    });
    }

    @Test
    void anEmptyListingAndTerminated_isAProof() {
        assertThat(proven(List.of(), Result.success(instance(InstanceStatus.TERMINATED)))).isTrue();
    }

    @Test
    void anyOtherStatus_isNoProof() {
        for (var status : List.of(InstanceStatus.RUNNING, InstanceStatus.PROVISIONING, InstanceStatus.STOPPING, InstanceStatus.UNKNOWN)) {
            assertThat(proven(List.of(), Result.success(instance(status)))).as("%s", status).isFalse();
        }
    }

    @Test
    void anyOtherFailure_isNoProof() {
        assertThat(proven(List.of(), Causes.<InstanceInfo>cause("timeout").result())).isFalse();
        assertThat(proven(List.of(), EnvironmentError.operationNotSupported("no provider").<InstanceInfo>result())).isFalse();
    }

    @Test
    void aListedInstance_isNoProofWhateverTheReadSays() {
        var listed = List.of(instance(InstanceStatus.RUNNING));

        assertThat(proven(listed, notFound())).isFalse();
        assertThat(proven(listed, Result.success(instance(InstanceStatus.TERMINATED)))).isFalse();
    }

    private static boolean proven(List<InstanceInfo> listing, Result<InstanceInfo> read) {
        return AbsenceProof.absenceProof(NODE, "i-1", listing, read).isPresent();
    }

    private static Result<InstanceInfo> notFound() {
        return EnvironmentError.instanceNotFound(ID).result();
    }

    private static InstanceInfo instance(InstanceStatus status) {
        return new InstanceInfo(ID, status, List.of(), InstanceType.ON_DEMAND, Map.of(), Option.some("n-1"), Option.none());
    }
}
