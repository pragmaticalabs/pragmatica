// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.api.routes.MachineDeleteRoutes.DeleteRequest;
import org.pragmatica.aether.api.routes.MachineDeleteRoutes.DeleteResponse;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeleteRefusal;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeletion;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.management.route.RouteTarget;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The machine delete route: what it asks the topology manager, who it names, and how each refusal is answered.
class MachineDeleteRoutesTest {
    private static final NodeId NODE = new NodeId("core-old");
    private static final DeleteRequest CONFIRMED = new DeleteRequest(Option.some(true));

    private final List<String> calls = new ArrayList<>();
    private Promise<MachineDeletion> answer = Promise.success(MachineDeletion.DELETED);

    @Test
    void delete_passesTheNodeAndTheBoundPrincipal_andAnswersTheState() {
        for (var state : MachineDeletion.values()) {
            answer = Promise.success(state);
            calls.clear();
            var principal = SecurityContext.securityContext("alice-key").unwrap().principal().value();

            assertThat(deleteAs("alice-key").await().unwrap()).isEqualTo(new DeleteResponse("core-old", state.name(), principal));
            assertThat(calls).containsExactly("core-old|" + principal);
        }
    }

    @Test
    void delete_withoutTheConfirmation_is400_andAsksNothing() {
        for (var request : List.of(new DeleteRequest(Option.none()), new DeleteRequest(Option.some(false)))) {
            routes().delete("core-old", request)
                    .await()
                    .onSuccess(body -> org.junit.jupiter.api.Assertions.fail("accepted: " + body))
                    .onFailure(cause -> assertThat(cause).isInstanceOf(ManagementServerError.InvalidRequest.class));
        }

        assertThat(calls).isEmpty();
    }

    /// The JSON the CLI sends (`ClusterDeleteMachineCommandTest` pins the same literal) is what this route reads.
    @Test
    void theRequestBodyKey_isConfirmDataLoss() {
        var mapper = JsonMapper.defaultJsonMapper();

        assertThat(mapper.readString("{\"confirmDataLoss\":true}", DeleteRequest.class).unwrap()).isEqualTo(CONFIRMED);
        assertThat(mapper.readString("{}", DeleteRequest.class).unwrap().confirmDataLoss()).isEqualTo(Option.none());
    }

    @Test
    void refusals_answer404ForNoMachineOnRecord_and409ForTheRest() {
        assertThat(statusOf(MachineDeleteRefusal.NotReserved.notReserved(NODE))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statusOf(MachineDeleteRefusal.General.NOT_ACTIVE)).isEqualTo(HttpStatus.CONFLICT);

        for (var reason : MachineDeleteRefusal.Reason.values()) {
            assertThat(statusOf(MachineDeleteRefusal.Refused.refused(NODE, reason))).as(reason.name()).isEqualTo(HttpStatus.CONFLICT);
        }
    }

    /// The CLI re-posts a 409 only on the phrase "retry the request"; a delete is repeated by the operator, never by the CLI.
    @Test
    void refusals_carryNoRetryHint() {
        for (var reason : MachineDeleteRefusal.Reason.values()) {
            assertThat(MachineDeleteRoutes.asManagementError(MachineDeleteRefusal.Refused.refused(NODE, reason)).message()).doesNotContain("retry the request");
        }
    }

    @Test
    void aRefusal_reachesTheCallerAsTheConflict() {
        answer = MachineDeleteRefusal.Refused.refused(NODE, MachineDeleteRefusal.Reason.MEMBER).promise();

        assertConflict(routes());
    }

    @Test
    void aNodeWithoutATopologyManager_refuses() {
        var node = mock(ManageableNode.class);

        when(node.clusterTopologyManager()).thenReturn(Option.none());

        assertConflict(MachineDeleteRoutes.machineDeleteRoutes(() -> node));
    }

    @Test
    void theRouteIsLeaderBound_withTheDocumentedPath() {
        assertThat(ManagementRoute.NODE_MACHINE_DELETE.target()).isEqualTo(RouteTarget.LEADER);
        assertThat(ManagementRoute.NODE_MACHINE_DELETE.assemble(List.of("core-old")).unwrap()).endsWith("/nodes/machine/delete/core-old");
    }

    private static void assertConflict(MachineDeleteRoutes routes) {
        routes.delete("core-old", CONFIRMED)
              .await()
              .onSuccess(body -> org.junit.jupiter.api.Assertions.fail("accepted: " + body))
              .onFailure(cause -> assertThat(cause).isInstanceOf(ManagementServerError.Conflict.class));
    }

    private MachineDeleteRoutes routes() {
        var manager = mock(ClusterTopologyManager.class);

        when(manager.deleteMachine(any(), anyString())).thenAnswer(call -> {
            calls.add(((NodeId) call.getArgument(0)).id() + "|" + call.getArgument(1));

            return answer;
        });

        var node = mock(ManageableNode.class);

        when(node.clusterTopologyManager()).thenReturn(Option.some(manager));

        return MachineDeleteRoutes.machineDeleteRoutes(() -> node);
    }

    private Promise<DeleteResponse> deleteAs(String key) {
        var context = SecurityContext.securityContext(key).unwrap();
        var result = new AtomicReference<Promise<DeleteResponse>>();

        ScopedValue.where(SecurityContextHolder.scopedValue(), context).run(() -> result.set(routes().delete("core-old", CONFIRMED)));

        return result.get();
    }

    private static HttpStatus statusOf(Cause refusal) {
        return ((HttpStatusAware) MachineDeleteRoutes.asManagementError(refusal)).httpStatus();
    }
}
