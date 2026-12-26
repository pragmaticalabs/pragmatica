// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeleteRefusal;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeletion;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.pragmatica.http.routing.PathParameter.aString;


/// The operator deletes the machine of ONE node that is no longer a member, by node id. The leader checks the node and asks the provider
/// ([ManagementRoute#NODE_MACHINE_DELETE] is LEADER-bound); the delete is audited with the operator the server authenticated.
public final class MachineDeleteRoutes implements RouteSource {
    /// `confirmDataLoss` must be true: the disk goes with the machine. It confirms, it overrides no refusal.
    public record DeleteRequest(Option<Boolean> confirmDataLoss) {}

    /// `state` is `DELETED` (the provider shows the machine gone, the record is closed) or `DELETING` (asked, not shown gone yet: repeat).
    public record DeleteResponse(String node, String state, String operator) {}

    private final Supplier<ManageableNode> nodeSupplier;

    private MachineDeleteRoutes(Supplier<ManageableNode> nodeSupplier) {
        this.nodeSupplier = nodeSupplier;
    }

    public static MachineDeleteRoutes machineDeleteRoutes(Supplier<ManageableNode> nodeSupplier) {
        return new MachineDeleteRoutes(nodeSupplier);
    }

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(ManagementRoutes.<DeleteResponse> route(ManagementRoute.NODE_MACHINE_DELETE)
                                         .withPath(aString())
                                         .withBody(DeleteRequest.class)
                                         .toJson(this::delete));
    }

    /// The operator is read here, on the request's own thread, where the server bound the authenticated principal.
    Promise<DeleteResponse> delete(String nodeId, DeleteRequest request) {
        var operator = operator();

        if (!request.confirmDataLoss().or(false)) {
            return ManagementServerError.InvalidRequest.literal("confirmDataLoss must be true: the disk of the machine is deleted with it").promise();
        }

        return RequestParse.asRequest(NodeId.nodeId(nodeId))
                           .async()
                           .flatMap(node -> deleteOn(node, operator))
                           .mapError(MachineDeleteRoutes::asManagementError);
    }

    private Promise<DeleteResponse> deleteOn(NodeId node, String operator) {
        return nodeSupplier.get()
                           .clusterTopologyManager()
                           .fold(() -> MachineDeleteRefusal.General.NOT_ACTIVE.<MachineDeletion> promise(),
                                 manager -> manager.deleteMachine(node, operator))
                           .map(state -> new DeleteResponse(node.id(),
                                                            state.name(),
                                                            operator));
    }

    /// The authenticated management principal bound by the server for this request, or `unknown` when none is bound (a test, or security off).
    private static String operator() {
        return SecurityContextHolder.currentContext()
                                    .map(context -> context.principal()
                                                           .value())
                                    .or("unknown");
    }

    /// 404 for a node with no machine on record, 409 for every other refusal.
    static Cause asManagementError(Cause cause) {
        return switch (cause) {
            case MachineDeleteRefusal.NotReserved refusal -> new ManagementServerError.NotFound(refusal);
            case MachineDeleteRefusal refusal -> new ManagementServerError.Conflict(refusal);
            default -> cause;
        };
    }
}
