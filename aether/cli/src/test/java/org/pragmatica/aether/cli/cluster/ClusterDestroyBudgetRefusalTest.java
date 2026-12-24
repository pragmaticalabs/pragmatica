// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.List;

import org.pragmatica.http.HttpOperations;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.notFound;
import static org.assertj.core.api.Assertions.assertThat;


/// #1032: `cluster destroy` knows the disruption-budget refusal by its problem `type`; the `detail` text is free to change.
class ClusterDestroyBudgetRefusalTest {
    private static final String NODE = "node-a";

    private HttpOperations originalHttp;
    private String originalEndpoint;

    @BeforeEach
    void stubEndpoint() {
        originalHttp = ClusterHttpClient.HTTP_OPS_REF.get();
        originalEndpoint = ClusterHttpClient.ENDPOINT_OVERRIDE.get();
        ClusterHttpClient.setEndpointOverride("http://10.0.0.1:8080");
    }

    @AfterEach
    void restore() {
        ClusterHttpClient.HTTP_OPS_REF.set(originalHttp);
        ClusterHttpClient.ENDPOINT_OVERRIDE.set(originalEndpoint);
    }

    private static ClusterDestroyCommand.NodeResult drainRefusedWith(String type, String detail) {
        var refusal = new ScriptedDrainHttp.Step.Reply(409,
                                                       "{\"type\":\"" + type
                                                      + "\",\"title\":\"Conflict\",\"status\":409,"
                                                      + "\"detail\":\"" + detail
                                                      + "\"}");

        ClusterHttpClient.HTTP_OPS_REF.set(new ScriptedDrainHttp(refusal, notFound(NODE)));

        return new ClusterDestroyCommand().drainAllNodes(List.of(NODE))
                                          .getFirst();
    }

    @Test
    void drain_budgetRefusalTypeWithOtherWording_isHeldForQuorum() {
        var result = drainRefusedWith("urn:pragmatica:problem:refusal.budget-not-held", "No room left to lose a node");

        assertThat(result.heldForQuorum()).isTrue();
        assertThat(result.failure()).isFalse();
    }

    @Test
    void drain_budgetWordingWithoutItsType_isAFailure() {
        var result = drainRefusedWith("about:blank", "Disruption budget exceeded: draining node-a");

        assertThat(result.heldForQuorum()).isFalse();
        assertThat(result.failure()).isTrue();
    }
}
