// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.cluster.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.consensus.net.WriteOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// #1996: a `ForwardApplyRequest` must not outlive, in a core peer's offline buffer, the 30s the worker waits for its answer.
/// A worker that was told the apply timed out would otherwise see the commands applied on the core minutes later, on
/// reattach. The transport drops the frame at the flush once the wait it was handed has passed, so what is pinned here is
/// the wait `apply` hands over: the same 30s that arms its timeout.
class ForwardingClusterNodeOfflineTtlTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId CORE = NodeId.randomNodeId();

    private record Sent(ProtocolMessage message, TimeSpan lifetime) {}

    private record Cmd(String name) implements Command {}

    @Test
    void apply_handsTheTransportItsOwnThirtySecondWaitAsTheFrameLifetime() {
        var bounded = new CopyOnWriteArrayList<Sent>();
        var plain = new CopyOnWriteArrayList<ProtocolMessage>();
        var underlying = mock(ClusterNode.class);
        when(underlying.self()).thenReturn(SELF);
        when(underlying.submissionIds()).thenReturn(SubmissionIds.submissionIds());
        @SuppressWarnings("unchecked")
        var node = ForwardingClusterNode.<Cmd>forwardingClusterNode(underlying, recording(bounded, plain), Set.of(CORE), () -> IncarnationTag.NONE);

        var pending = node.apply(List.of(new Cmd("put")));

        assertThat(plain).as("a forwarded apply is never sent without a frame lifetime").isEmpty();
        assertThat(bounded).hasSize(1);
        assertThat(bounded.getFirst().message()).isInstanceOf(ForwardApplyRequest.class);
        assertThat(bounded.getFirst().lifetime().millis()).isEqualTo(TimeSpan.timeSpan(30).seconds().millis());
        assertThat(pending.isResolved()).as("the caller is still waiting: the lifetime is its wait, not an early failure").isFalse();
    }

    /// Red when: `forwardApplyTimeout()` reports a value other than the wait `apply` actually uses, so a worker's write
    /// timers sized from it (deployment spec R-3.4.4, G-6) would not outlast the forwarder's own timeout.
    @Test
    void forwardApplyTimeout_isTheWaitApplyHandsOver() {
        var bounded = new CopyOnWriteArrayList<Sent>();
        var underlying = mock(ClusterNode.class);
        when(underlying.self()).thenReturn(SELF);
        when(underlying.submissionIds()).thenReturn(SubmissionIds.submissionIds());
        @SuppressWarnings("unchecked")
        var node = ForwardingClusterNode.<Cmd>forwardingClusterNode(underlying, recording(bounded, new CopyOnWriteArrayList<>()), Set.of(CORE), () -> IncarnationTag.NONE);

        node.apply(List.of(new Cmd("put")));

        assertThat(bounded).hasSize(1);
        assertThat(ForwardingClusterNode.forwardApplyTimeout()
                                        .millis()).isEqualTo(bounded.getFirst()
                                                                    .lifetime()
                                                                    .millis());
    }

    private static ClusterNetwork recording(List<Sent> bounded, List<ProtocolMessage> plain) {
        return new ClusterNetwork() {
            @Override
            public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
                plain.add(message);

                return Promise.success(new WriteOutcome.Sent(nodeId));
            }

            @Override
            public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
                bounded.add(new Sent(message, offlineTtl));

                return Promise.success(new WriteOutcome.Sent(nodeId));
            }

            @Override public <M extends ProtocolMessage> Unit broadcast(M message) {return Unit.unit();}
            @Override public void connect(org.pragmatica.consensus.net.NetworkServiceMessage.ConnectNode connectNode) {}
            @Override public void disconnect(org.pragmatica.consensus.net.NetworkServiceMessage.DisconnectNode disconnectNode) {}
            @Override public void listNodes(org.pragmatica.consensus.net.NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}
            @Override public void handleSend(org.pragmatica.consensus.net.NetworkServiceMessage.Send send) {}
            @Override public void handleBroadcast(org.pragmatica.consensus.net.NetworkServiceMessage.Broadcast broadcast) {}
            @Override public Promise<Unit> start() {return Promise.unitPromise();}
            @Override public Promise<Unit> stop() {return Promise.unitPromise();}
            @Override public int connectedNodeCount() {return 0;}
            @Override public Set<NodeId> connectedPeers() {return Set.of();}
            @Override public Option<Server> server() {return Option.none();}
        };
    }
}
