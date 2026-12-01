/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.cluster.node.rabia;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ConsensusMetrics;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.consensus.rabia.RabiaPersistence;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.MessageRouter.DelegateRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.SelfSignedCertificateProvider;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3855 edit round: an assembled node that is given no lease signal runs lease-neutral. The overload without a
/// `leaderPingFreshFn` hands the election the library default (a ping is always fresh), so a follower never re-elects for want
/// of a signal nobody wired. Aether's own node passes its readiness-backed predicate through the longer overload; this pin
/// is for every other embedder of the shorter one. The node is assembled, never started; the context is read through the
/// manager's private fields (the manager has no accessor for it).
class RabiaNodeLeaseDefaultTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER = new NodeId("node-2");

    @Test
    @SuppressWarnings("unchecked")
    void rabiaNode_withoutALeaseSignal_treatsEveryLeaderPingAsFresh() throws ReflectiveOperationException {
        var node = assembled();
        var manager = node.leaderManager();
        var wiringField = LeaderManager.FsmBackedLeaderManager.class.getDeclaredField("wiring");

        wiringField.setAccessible(true);
        var wiring = wiringField.get(manager);
        var ctxField = wiring.getClass().getDeclaredField("ctx");

        ctxField.setAccessible(true);
        var ctx = ctxField.get(wiring);
        var pingFresh = ctx.getClass().getMethod("leaderPingFreshFn");

        pingFresh.setAccessible(true);
        var predicate = (Predicate<NodeId>) pingFresh.invoke(ctx);

        assertThat(predicate.test(PEER)).as("no lease signal wired: a leader's ping is always fresh").isTrue();
    }

    private static RabiaNode<KVCommand<StructuredKey>> assembled() {
        var router = DelegateRouter.delegate();
        var serializer = mock(Serializer.class);
        var deserializer = mock(Deserializer.class);
        var store = new KVStore<StructuredKey, Object>(MessageRouter.mutable(), serializer, deserializer);
        var topology = new TopologyConfig(SELF,
                                          2,
                                          timeSpan(1).seconds(),
                                          timeSpan(1).seconds(),
                                          List.of(info(SELF, 4811), info(PEER, 4812)));

        return RabiaNode.rabiaNode(NodeConfig.nodeConfig(ProtocolConfig.testConfig(), topology),
                                   router,
                                   store,
                                   serializer,
                                   deserializer,
                                   ConsensusMetrics.noop(),
                                   true,
                                   RabiaPersistence.<KVCommand<StructuredKey>> inMemory(),
                                   tls())
                        .unwrap();
    }

    private static NodeInfo info(NodeId id, int port) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("localhost", port).unwrap());
    }

    private static TlsConfig tls() {
        var provider = SelfSignedCertificateProvider.selfSignedCertificateProvider("t3855-lease-default-test".getBytes(StandardCharsets.UTF_8))
                                                    .unwrap();

        return TlsConfig.fromProvider(provider, SELF.id(), "localhost").unwrap();
    }
}
