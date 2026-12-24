// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Map;

import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.api.NodeDepartureNotifier;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;


/// #1137: a worker's departure reaches the event stream through the membership DEAD edge: `NODE_LEFT` when it was drained
/// (the orderly leave), `NODE_FAILED` when it died. The real FSM, alert manager and departure notifier are wired as
/// `MembershipAssembly` wires them.
class WorkerDepartureEventTest {
    private static final NodeId SELF = new NodeId("observer-node");
    private static final NodeId WORKER = new NodeId("worker-1");

    private final ClusterEventAggregator aggregator = Mockito.mock(ClusterEventAggregator.class);

    @Test
    void drainedWorker_leaving_emitsNodeLeft() {
        var fsm = wiredFsm();

        fsm.onDrainRequested(WORKER);
        fsm.onSwimDeparted(WORKER, 1L);
        verify(aggregator).onAnnouncedDeparture(WORKER);
        verify(aggregator, never()).onConfirmedDeparture(WORKER);
    }

    @Test
    void deadWorker_emitsNodeFailed() {
        var fsm = wiredFsm();

        fsm.onSwimDeparted(WORKER, 1L);
        verify(aggregator).onConfirmedDeparture(WORKER);
        verify(aggregator, never()).onAnnouncedDeparture(WORKER);
    }

    @SuppressWarnings("unchecked")
    private MembershipFsm wiredFsm() {
        var fsm = MembershipFsm.membershipFsm();
        var alerts = AlertManager.alertManager(Mockito.mock(ClusterNode.class),
                                               (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class));
        var notifier = NodeDepartureNotifier.nodeDepartureNotifier(aggregator,
                                                                   alerts,
                                                                   SELF,
                                                                   OperatorWarningSink.handingOffTo(_ -> {}));

        fsm.onTransition(record -> alerts.noteMembershipTransition(record.nodeId(), record.cause()));
        fsm.onReachableDeath(notifier::onConfirmedDeparture);
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(WORKER,
                                                 NodeAddress.nodeAddress("127.0.0.1", 9001).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, "worker")));
        fsm.onSwimHealthy(WORKER, 1L);

        return fsm;
    }
}
