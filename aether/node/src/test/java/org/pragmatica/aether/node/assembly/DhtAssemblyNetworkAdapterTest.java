// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.dht.DHTMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2583 P1: the DHT network adapter's `send` returns the cluster network's own outcome, so a refusal reaches the DHT
/// quorum fail-fast instead of a constant `Sent`.
class DhtAssemblyNetworkAdapterTest {
    private static final NodeId TARGET = new NodeId("dht-target");
    private static final NodeId SELF = new NodeId("dht-self");
    private static final NodeId DEPARTING = new NodeId("dht-departing");
    private static final ProtocolMessage MESSAGE = new DHTMessage.GetRequest("request-1",
                                                                             new NodeId("dht-self"),
                                                                             new byte[]{1});

    @Test
    void send_passesTheNetworksRefusalThrough() {
        var network = mock(ClusterNetwork.class);
        var refused = Promise.<WriteOutcome>success(new WriteOutcome.BackpressureRefused(TARGET));

        when(network.send(TARGET, MESSAGE)).thenReturn(refused);

        assertThat(adapterOver(network).send(TARGET, MESSAGE)).isSameAs(refused);
    }

    @Test
    void send_passesTheNetworksSentThrough() {
        var network = mock(ClusterNetwork.class);
        var sent = Promise.<WriteOutcome>success(new WriteOutcome.Sent(TARGET));

        when(network.send(TARGET, MESSAGE)).thenReturn(sent);

        assertThat(adapterOver(network).send(TARGET, MESSAGE)).isSameAs(sent);
    }

    /// #4457: a leaving node is no target for new reads and writes, but a catch-up may still ask it for its data.
    @Test
    void departingMember_isACatchUpPeer_butNotALivePeer() {
        var fsm = mock(MembershipFsm.class);

        when(fsm.dhtRoutableMembers()).thenReturn(new HashSet<>(Set.of(TARGET)));
        when(fsm.broadcastEligibleMembers()).thenReturn(new HashSet<>(Set.of(TARGET, DEPARTING)));

        var adapter = DhtAssembly.dhtNetwork(new DhtAssembly.DhtNetworkInputs(coreConfig(), null, null, new AtomicReference<>(fsm)));

        assertThat(adapter.livePeers()).containsExactlyInAnyOrder(SELF, TARGET);
        assertThat(adapter.catchUpPeers()).containsExactlyInAnyOrder(SELF, TARGET, DEPARTING);
    }

    private static AetherNodeConfig coreConfig() {
        var config = mock(AetherNodeConfig.class);
        var topology = mock(TopologyConfig.class);

        when(topology.coreNodes()).thenReturn(List.of());
        when(config.workerConfig()).thenReturn(Option.none());
        when(config.topology()).thenReturn(topology);
        when(config.self()).thenReturn(SELF);

        return config;
    }

    /// #2073: the caller's TTL reaches the transport, which drops the buffered frame at it instead of at its own cap.
    @Test
    void send_passesTheCallersOfflineTtlToTheNetwork() {
        var network = mock(ClusterNetwork.class);
        var sent = Promise.<WriteOutcome>success(new WriteOutcome.Sent(TARGET));
        var ttl = timeSpan(2).seconds();

        when(network.send(TARGET, MESSAGE, ttl)).thenReturn(sent);

        assertThat(adapterOver(network).send(TARGET, MESSAGE, ttl)).isSameAs(sent);
    }

    /// `send` reads only the cluster node's network; the config and DHT node feed `livePeers`, which these cases never
    /// call, so they are absent here.
    @SuppressWarnings("unchecked")
    private static org.pragmatica.dht.DHTNetwork adapterOver(ClusterNetwork network) {
        RabiaNode<KVCommand<AetherKey>> clusterNode = mock(RabiaNode.class);

        when(clusterNode.network()).thenReturn(network);

        return DhtAssembly.dhtNetwork(new DhtAssembly.DhtNetworkInputs(null, clusterNode, null, new AtomicReference<>()));
    }
}
