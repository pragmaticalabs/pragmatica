// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// The source listing a CTM test double needs for a reap (#4284): the CTM lists the node's source before it terminates and confirms after.
/// A node is listed RUNNING until a terminate of it succeeded, then not at all.
final class ReapInventory {
    private final Set<NodeId> terminated = ConcurrentHashMap.newKeySet();

    Promise<List<InstanceInfo>> listing(NodeId node) {
        return Promise.success(terminated.contains(node)
                               ? List.of()
                               : List.of(running(node)));
    }

    Promise<Unit> terminating(NodeId node, Promise<Unit> call) {
        return call.withSuccess(_ -> terminated.add(node));
    }

    private static InstanceInfo running(NodeId node) {
        return new InstanceInfo(InstanceId.instanceId("i-" + node.id()).unwrap(),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of(),
                                Option.some(node.id()),
                                Option.none());
    }
}
