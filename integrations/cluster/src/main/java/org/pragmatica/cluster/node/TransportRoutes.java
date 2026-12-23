// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import java.util.function.Consumer;

import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NetworkMessage.DiscoverNodes;
import org.pragmatica.consensus.net.NetworkMessage.DiscoveredNodes;
import org.pragmatica.consensus.net.NetworkMessage.Hello;
import org.pragmatica.consensus.net.NetworkMessage.HelloRefused;
import org.pragmatica.consensus.net.NetworkMessage.KVSyncRequest;
import org.pragmatica.consensus.net.NetworkMessage.KVSyncResponse;
import org.pragmatica.consensus.net.NetworkMessage.KeepAlive;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage.Broadcast;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectedNodesList;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectionEstablished;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectionFailed;
import org.pragmatica.consensus.net.NetworkServiceMessage.DisconnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.ListConnectedNodes;
import org.pragmatica.consensus.net.NetworkServiceMessage.OfflineFramesExpired;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.consensus.topology.TransportObservation.PeerDisconnected;
import org.pragmatica.consensus.topology.TransportObservation.PeerJoined;
import org.pragmatica.consensus.topology.TransportObservation.PeerObservedFaulty;
import org.pragmatica.consensus.topology.TransportObservation.PeerReconnected;
import org.pragmatica.messaging.MessageRouter.Entry;
import org.pragmatica.messaging.MessageRouter.Entry.SealedBuilder;

import static org.pragmatica.messaging.MessageRouter.Entry.route;


/// The routes every node needs whether or not it runs a consensus engine: transport, topology and leadership. The engine's own routes stay
/// with the node that has one.
public sealed interface TransportRoutes {
    /// The two KV-sync messages are the only ones the caller decides: a voter serves them, a worker does not.
    static Entry<NetworkMessage> networkMessages(TopologyObserver topologyManager,
                                                 LeaderManager leaderManager,
                                                 Consumer<KVSyncRequest> onKvSyncRequest,
                                                 Consumer<KVSyncResponse> onKvSyncResponse) {
        return SealedBuilder.from(NetworkMessage.class).route(route(DiscoverNodes.class,
                                                                    topologyManager::handleDiscoverNodes),
                                                              route(DiscoveredNodes.class,
                                                                    topologyManager::handleDiscoveredNodes),
                                                              route(Hello.class,
                                                                    _ -> {}),
        // HelloRefused answers a refused handshake on the CONTROL stream and is consumed by the
        // dialer's Hello handler, never routed; the route satisfies sealed-hierarchy completeness.
                                                              route(HelloRefused.class,
                                                                    _ -> {}),
        // Transport-internal liveness beacon (Wave 5): swallowed by the
        // QuicClusterNetwork inbound funnel BEFORE routing (it only refreshes
        // the per-peer receipt clock). This route exists solely to satisfy
        // sealed-hierarchy startup completeness — it must never receive traffic.
                                                              route(KeepAlive.class,
                                                                    _ -> {}),
                                                              route(KVSyncRequest.class, onKvSyncRequest),
                                                              route(KVSyncResponse.class, onKvSyncResponse),
                                                              route(LeaderPreVoteRequest.class,
                                                                    leaderManager::leaderPreVoteRequest),
                                                              route(LeaderPreVoteResponse.class,
                                                                    leaderManager::leaderPreVoteResponse));
    }

    static Entry<NetworkServiceMessage> networkServiceMessages(TopologyObserver topologyManager,
                                                               ClusterNetwork network) {
        return SealedBuilder.from(NetworkServiceMessage.class).route(route(ConnectedNodesList.class,
                                                                           topologyManager::reconcile),
                                                                     route(ConnectNode.class, network::connect),
                                                                     route(DisconnectNode.class, network::disconnect),
                                                                     route(ListConnectedNodes.class, network::listNodes),
        // R5: transport never mutates topology projection. ConnectionFailed/Established
        // are forwarded to SWIM via QuicClusterNetwork's peer-state listener
        // (MembershipAssembly.attachQuicPeerStateListener -> swimDetector.recordTransportHint).
        // The router routes are retained only to satisfy sealed-hierarchy coverage.
                                                                     route(ConnectionFailed.class,
                                                                           _ -> {}),
        // #1996: a dropped-frame notification is an operator event, delivered by the node's own route to its event
        // aggregator; here the route only satisfies sealed-hierarchy coverage.
                                                                     route(OfflineFramesExpired.class,
                                                                           _ -> {}),
                                                                     route(ConnectionEstablished.class,
                                                                           _ -> {}),
                                                                     route(Send.class, network::handleSend),
                                                                     route(Broadcast.class, network::handleBroadcast));
    }

    // Audit item 5 (cluster-topology-overhaul §Wave 8.5) — NAMED DEFERRAL: leader election
    // stays fed from raw TransportObservation rather than the MembershipDecision delta
    // stream. The MembershipDecision TYPE lives in the consensus module, but its only
    // producer (aether-deployment's MembershipDeltaProjector) lives a layer above — rewiring
    // here would make this module's election liveness depend on an upper-layer feed that
    // does not exist for non-Aether users of integrations/cluster, and would couple
    // election-after-leader-kill latency to membership-decision convergence. The
    // minority-flap WRITE path that rewiring targeted is closed at the applier instead:
    // H4 fences LeaderKey writes by viewSequence (KVStore.handlePut + LeaderValue).
    static Entry<TransportObservation> transportObservations(LeaderManager leaderManager) {
        return SealedBuilder.from(TransportObservation.class).route(route(PeerJoined.class, leaderManager::peerJoined),
                                                                    route(PeerDisconnected.class,
                                                                          leaderManager::peerDisconnected),
                                                                    route(PeerObservedFaulty.class,
                                                                          leaderManager::peerObservedFaulty),
                                                                    route(PeerReconnected.class,
                                                                          leaderManager::peerReconnected));
    }

    record unused() implements TransportRoutes {}
}
