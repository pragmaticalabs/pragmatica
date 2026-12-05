// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ManagementRoutePermissions;
import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes.AttestRequest;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes.AttestResponse;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DrainAttestRefusal;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.management.route.RouteTarget;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.http.handler.security.RoutePermission.OPERATOR_AND_ABOVE;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #3413 P14a (E5, owner question Q5): the operator's attestation route. The request names the node (path) and states, in the body, that the drain's own
/// process runs nowhere; the server's authenticated principal is the operator; refusals are statements about the cluster's state (404 no open drain, 409
/// otherwise), never a server fault; the judgment (`processLive` at entry and at commit) is the manager's and is pinned by `DrainE5AttestTest`.
class NodeLifecycleRoutesAttestTest {
    private final List<String> calls = new ArrayList<>();
    private Cause refusal;

    private NodeLifecycleRoutes routes() {
        var manager = mock(ClusterTopologyManager.class);

        when(manager.attestDrain(any(), anyString())).thenAnswer(call -> {
            calls.add(((NodeId) call.getArgument(0)).id() + "|" + call.getArgument(1));

            return refusal == null
                   ? Promise.success(Unit.unit())
                   : refusal.<Unit> promise();
        });

        var node = mock(ManageableNode.class);

        when(node.clusterTopologyManager()).thenReturn(Option.some(manager));

        return NodeLifecycleRoutes.nodeLifecycleRoutes(() -> node);
    }

    /// The operator is the principal the server bound for the request, read where the request runs.
    private Promise<AttestResponse> attestAs(String key, String node, AttestRequest request) {
        var context = SecurityContext.securityContext(key).unwrap();
        var result = new AtomicReference<Promise<AttestResponse>>();

        ScopedValue.where(SecurityContextHolder.scopedValue(), context).run(() -> result.set(routes().attestDrain(node, request)));

        return result.get();
    }

    @Test
    void attest_passesTheNodeAndTheBoundPrincipalAsOperator() {
        var principal = SecurityContext.securityContext("alice-key").unwrap().principal().value();
        var response = attestAs("alice-key", "core-1", new AttestRequest(true)).await();

        assertThat(principal).isNotEqualTo("unknown");
        assertThat(calls).containsExactly("core-1|" + principal);
        response.onSuccess(body -> assertThat(body).isEqualTo(new AttestResponse("core-1", principal)))
                .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
    }

    @Test
    void attest_withNoBoundPrincipal_isAttributedToUnknown() {
        routes().attestDrain("core-1", new AttestRequest(true)).await();

        assertThat(calls).containsExactly("core-1|unknown");
    }

    /// The JSON the CLI sends (`ClusterDrainAttestCommandTest#attested_exitsZero_andSendsTheNodeAndTheStatement` pins the same literal) is what this route reads.
    @Test
    void theRequestBodyKey_isConfirmGone() {
        var parsed = org.pragmatica.json.JsonMapper.defaultJsonMapper().readString("{\"confirmGone\":true}", AttestRequest.class).unwrap();

        assertThat(parsed).isEqualTo(new AttestRequest(true));
    }

    /// The route is the statement: no body, an absent key or `false` is a 400 and attests nothing.
    @Test
    void attest_withoutTheStatement_is400_andAttestsNothing() {
        for (var request : new AttestRequest[] {null, new AttestRequest(null), new AttestRequest(false)}) {
            var response = routes().attestDrain("core-1", request).await();

            assertThat(response.isFailure()).isTrue();
            response.onFailure(cause -> assertThat(cause).isInstanceOf(ManagementServerError.InvalidRequest.class));
        }

        assertThat(calls).isEmpty();
    }

    @Test
    void refusals_answer404ForNoOpenDrain_503ForAnUnwiredSeam_and409ForTheRest() {
        var node = new NodeId("core-1");

        assertThat(statusOf(new DrainAttestRefusal.NotHeld(node))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statusOf(new DrainAttestRefusal.ProcessLive(node))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(statusOf(new DrainAttestRefusal.Changed(node))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(statusOf(new DrainAttestRefusal.NotActive())).isEqualTo(HttpStatus.CONFLICT);
        assertThat(statusOf(new DrainAttestRefusal.SeamUnwired("drain ledger reader"))).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void aLiveProcessRefusal_reachesTheCallerAsTheConflict() {
        refusal = new DrainAttestRefusal.ProcessLive(new NodeId("core-1"));

        var response = routes().attestDrain("core-1", new AttestRequest(true)).await();

        assertThat(response.isFailure()).isTrue();
        response.onFailure(cause -> assertThat(cause).isInstanceOf(ManagementServerError.Conflict.class));
    }

    @Test
    void aNodeWithoutATopologyManager_refusesInsteadOfThrowing() {
        var node = mock(ManageableNode.class);

        when(node.clusterTopologyManager()).thenReturn(Option.none());

        var response = NodeLifecycleRoutes.nodeLifecycleRoutes(() -> node).attestDrain("core-1", new AttestRequest(true)).await();

        assertThat(response.isFailure()).isTrue();
        response.onFailure(cause -> assertThat(cause).isInstanceOf(ManagementServerError.Conflict.class));
    }

    @Test
    void theRouteIsLeaderBound_aPost_withTheDocumentedPath_andIsServed() {
        assertThat(ManagementRoute.NODE_DRAIN_ATTEST.target()).isEqualTo(RouteTarget.LEADER);
        assertThat(ManagementRoute.NODE_DRAIN_ATTEST.assemble(List.of("core-1")).unwrap()).endsWith("/nodes/drain-attest/core-1");
        assertThat(routes().routes()).as("the route table serves NODE_DRAIN_ATTEST").anyMatch(route -> route.path().contains("/nodes/drain-attest"));
    }

    /// Ending a running drain on the operator's statement is an operator operation: the table denies an absent route as ADMIN-only.
    @Test
    void theRoute_needsTheOperatorRole_notAdmin() {
        assertThat(ManagementRoutePermissions.permissionFor(ManagementRoute.NODE_DRAIN_ATTEST)).isEqualTo(OPERATOR_AND_ABOVE);
    }

    /// The refusal's text carries no "retry the request" hint: the CLI retries a 409 only on that phrase, and an attestation must never be re-posted by it.
    @Test
    void refusals_carryNoRetryHint() {
        for (var refusal : new DrainAttestRefusal[] {new DrainAttestRefusal.ProcessLive(new NodeId("core-1")), new DrainAttestRefusal.Changed(new NodeId("core-1"))}) {
            assertThat(refusal.message()).doesNotContain("retry the request");
            assertThat(NodeLifecycleRoutes.asAttestError(refusal).message()).doesNotContain("retry the request");
        }
    }

    private static HttpStatus statusOf(Cause refusal) {
        return ((HttpStatusAware) NodeLifecycleRoutes.asAttestError(refusal)).httpStatus();
    }
}
