// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Unit;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Unit.unit;


/// Worker-local observation scope. Verified metadata supplies addresses, never liveness.
/// Transport authorization and application RPC routing remain independent of this scope.
/// `connectedPeers` is the transport's live view, read for a peer that comes into scope.
public record WorkerPeerScope(NodeId self,
                              Supplier<Set<NodeId>> coreIds,
                              MembershipFsm membership,
                              CoreSwimHealthDetector swim,
                              Supplier<Set<NodeId>> connectedPeers,
                              AtomicReference<Set<NodeId>> directoryIds,
                              AtomicReference<Option<Set<NodeId>>> projectedCoreIds) {
    public static WorkerPeerScope workerPeerScope(NodeId self,
                                                  Supplier<Set<NodeId>> coreIds,
                                                  MembershipFsm membership,
                                                  CoreSwimHealthDetector swim,
                                                  Supplier<Set<NodeId>> connectedPeers) {
        var scope = new WorkerPeerScope(self,
                                        coreIds,
                                        membership,
                                        swim,
                                        connectedPeers,
                                        new AtomicReference<>(Set.of()),
                                        new AtomicReference<>(Option.none()));

        scope.setTrackingScope();

        return scope;
    }

    public boolean contains(NodeId peer) {
        return self.equals(peer) || routingCoreIds().contains(peer) || directoryIds.get()
                                                                                   .contains(peer);
    }

    /// These identities route requests only; they do not authorize voting or quorum evidence.
    public Set<NodeId> routingCoreIds() {
        return projectedCoreIds.get()
                               .or(coreIds);
    }

    /// The directory replaces the scope. A peer it brings in may have connected earlier, and that event was dropped (#4760), so
    /// its connection is read from the transport once the new scope is set. Health needs no such step: SWIM records nothing for a
    /// peer outside the scope and reports it healthy at its first answer inside.
    public synchronized Unit installDirectory(List<NodeInfo> directory) {
        var entering = directory.stream()
                                .map(NodeInfo::id)
                                .filter(peer -> !contains(peer))
                                .toList();

        projectedCoreIds.set(Option.some(directory.stream()
                                                  .filter(info -> "core".equalsIgnoreCase(info.labels()
                                                                                              .getOrDefault(NodeInfo.LABEL_ROLE,
                                                                                                            "")))
                                                  .map(NodeInfo::id)
                                                  .collect(Collectors.toUnmodifiableSet())));
        directoryIds.set(directory.stream().map(NodeInfo::id).collect(Collectors.toUnmodifiableSet()));
        setTrackingScope();
        directory.forEach(membership::onMemberDescriptor);
        entering.forEach(peer -> membership.onPeerInScope(peer, this::isConnected));
        swim.observePeerDirectory(directory);

        return unit();
    }

    private boolean isConnected(NodeId peer) {
        return connectedPeers.get()
                             .contains(peer);
    }

    private void setTrackingScope() {
        membership.setTrackingEligibility(this::contains);
        swim.setMembershipEligibility(this::contains);
    }
}
