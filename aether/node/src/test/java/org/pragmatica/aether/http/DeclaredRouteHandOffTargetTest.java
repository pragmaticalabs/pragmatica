// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.handler.RouteIdentity;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The hand-off target of the production dispatch (#3389, CTO ruling on v3880a F1: the parity oracle is the production path, which picks the
/// LONGEST matching prefix, `AppHttpServer.findMatchingRemoteRoute`, #1659). The parity test cannot tell the longest prefix from the shortest:
/// its server has no forwarder, so a request handed to either route is the same 503. Here the server holds a forwarder whose network records the
/// node each frame is sent to, and the two routes are hosted by different nodes, so the node a frame is sent to tells which route the request was handed to.
class DeclaredRouteHandOffTargetTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("handoff-self").unwrap();
    private static final NodeId SHORT_HOST = NodeId.nodeId("handoff-short").unwrap();
    private static final NodeId LONG_HOST = NodeId.nodeId("handoff-long").unwrap();

    private final List<NodeId> sentTo = new CopyOnWriteArrayList<>();
    private final HttpRouteRegistry registry = HttpRouteRegistry.httpRouteRegistry();
    private AppHttpServer server;

    @BeforeEach
    void setUp() {
        var network = mock(ClusterNetwork.class);
        var serializer = mock(Serializer.class);

        when(network.connectedPeers()).thenReturn(Set.of(SHORT_HOST, LONG_HOST));
        when(network.validateOutboundMessage(any(ProtocolMessage.class))).thenReturn(Result.success(Unit.unit()));
        when(network.send(any(NodeId.class), any(ProtocolMessage.class), any(TimeSpan.class))).thenAnswer(this::recordSend);
        when(serializer.encode(any())).thenReturn(new byte[0]);
        server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                             ForwardingTimeouts.forwardingTimeouts(),
                                             SELF,
                                             registry,
                                             Option.none(),
                                             Option.some(network),
                                             Option.some(serializer),
                                             Option.some(mock(Deserializer.class)),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.none(),
                                             Option.<DeploymentManager>none());
        TlsProbe.requireStarted(server.start().await(), "app listener");
        publish(SHORT_HOST, "/orders");
        publish(LONG_HOST, "/orders/archive");
        await().atMost(Duration.ofSeconds(20))
               .until(() -> server.currentRouteTable().remoteRoutes().size() == 2);
    }

    @AfterEach
    void tearDown() {
        server.stop().await();
    }

    private Promise<WriteOutcome> recordSend(InvocationOnMock invocation) {
        sentTo.add(invocation.getArgument(0));

        return Promise.promise();
    }

    /// One node hosting one route, replicated the way a node publishes it: into the registry and the server's route snapshot (the snapshot is
    /// rebuilt on the server's own node-routes notification, asynchronously, so the setup waits for it).
    private void publish(NodeId host, String template) {
        var identity = RouteIdentity.ofTemplate("GET", template);
        var entry = new RouteEntry(identity.method(),
                                   identity.prefix(),
                                   "handle",
                                   "ACTIVE",
                                   100,
                                   0L,
                                   "PUBLIC",
                                   "PUBLIC",
                                   identity.arity(),
                                   identity.spacers(),
                                   identity.spacerSlots());
        var put = new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(host, ARTIFACT), NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                                 Option.<NodeRoutesValue>none());

        registry.onNodeRoutesPut(put);
        server.onNodeRoutesPut(put);
    }

    private NodeId handedOffTo(String path) {
        sentTo.clear();
        RecordedDispatch.dispatch(server, "GET", path);
        await().atMost(Duration.ofSeconds(10))
               .until(() -> !sentTo.isEmpty());

        return sentTo.getFirst();
    }

    /// Red when: the dispatch picks the shortest matching prefix (or the first in registry order) instead of the longest. `/orders/archive/2024`
    /// matches both `/orders` and `/orders/archive`; the host of the longer one must receive it, as the hosting node's own local lookup picks it.
    @Test
    void bothPrefixesMatch_theLongestPrefixReceivesTheHandOff() {
        assertThat(handedOffTo("/orders/archive/2024")).as("two prefixes match; the longest one's host").isEqualTo(LONG_HOST);
        assertThat(sentTo).as("exactly one frame").hasSize(1);
    }

    /// Control: the recorder tells the routes apart, so the test above cannot pass by every request landing on one host. A path only the shorter
    /// prefix matches goes to its host.
    @Test
    void onlyTheShortPrefixMatches_itsHostReceivesTheHandOff() {
        assertThat(handedOffTo("/orders/17")).as("only the shorter prefix matches").isEqualTo(SHORT_HOST);
    }
}
