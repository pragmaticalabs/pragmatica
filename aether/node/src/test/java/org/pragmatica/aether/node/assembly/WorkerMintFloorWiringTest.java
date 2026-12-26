// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.pragmatica.aether.config.WorkerConfig;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.assembly.ReplicaClientAssembly.DirectoryInstall;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.SwitchableClusterNode;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.replica.ReplicaFeedClient.GovernorArm;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaEntries;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSubscribe;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.ULID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// #4334: the feed of a worker raises the very source the worker's forwarder mints from. Both sides are the production assembly over one cluster
/// node; only the engine and the wire are doubles. Red when: the applier is given another id source.
class WorkerMintFloorWiringTest {
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId WORKER = new NodeId("worker");

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), null, null);
    private final ClusterNetwork network = mock(ClusterNetwork.class);
    private final RabiaNode<KVCommand<AetherKey>> node = workerNode();
    private final MessageRouter.MutableRouter feed = MessageRouter.mutable();

    @Test
    void entryFromTheFeed_putsTheNextIdOfTheForwarderAboveItsStamp() {
        var forwarder = WorkerHierarchyAssembly.workerSwitch(new WorkerHierarchyAssembly.WorkerSwitchInputs(workerConfig(),
                                                                                                            node,
                                                                                                            mock(SwitchableClusterNode.class),
                                                                                                            Set.of(CORE),
                                                                                                            store));
        var client = startReplicaClient();
        var received = mint(SubmissionIds.submissionIds());

        assertThat(mint(forwarder.submissionIds())).as("control: the worker's clock is behind the stamp").isLessThan(received);

        client.client().tick();
        feed.route(entriesStamped(received, subscription().requestId()));

        await().untilAsserted(() -> assertThat(mint(forwarder.submissionIds())).isGreaterThan(received));
    }

    private static ULID mint(SubmissionIds ids) {
        return ids.next().stamp().unwrap();
    }

    private ReplicaClientAssembly.Started startReplicaClient() {
        var routes = new ArrayList<MessageRouter.Entry<?>>();
        var started = ReplicaClientAssembly.replicaClient(true,
                                                          new ReplicaClientAssembly.Inputs(WORKER,
                                                                                           store,
                                                                                           node,
                                                                                           Option::none,
                                                                                           () -> Set.of(CORE),
                                                                                           new GovernorArm(() -> false, Option::none),
                                                                                           new DirectoryInstall(_ -> Result.success(Unit.unit()), _ -> {}, _ -> {}, _ -> {}),
                                                                                           () -> {},
                                                                                           new AtomicReference<>(),
                                                                                           routes,
                                                                                           _ -> {}))
                                           .unwrap();

        routes.forEach(this::route);

        return started;
    }

    private <T extends Message> void route(MessageRouter.Entry<T> entry) {
        entry.entries().forEach(route -> feed.addRoute(route.first(), route.last()));
    }

    private ReplicaSubscribe subscription() {
        var sent = ArgumentCaptor.forClass(ReplicaSubscribe.class);

        verify(network, timeout(10_000)).send(eq(CORE), sent.capture());

        return sent.getValue();
    }

    private static ReplicaEntries entriesStamped(ULID stamp, long requestId) {
        var entry = new ReplicaEntry(IncarnationTag.NONE, 1L, 1L, "batch-xref-" + stamp.encoded() + "-0123456789abcdef", List.of(new KVCommand.Remove<>(AetherKey.ClusterConfigKey.CURRENT)));

        return new ReplicaEntries(CORE, requestId, 0L, List.of(entry), 2L);
    }

    private static AetherNodeConfig workerConfig() {
        var config = mock(AetherNodeConfig.class);

        when(config.workerConfig()).thenReturn(Option.some(mock(WorkerConfig.class)));

        return config;
    }

    @SuppressWarnings("unchecked")
    private RabiaNode<KVCommand<AetherKey>> workerNode() {
        var ids = SubmissionIds.submissionIds(() -> 1L);
        RabiaNode<KVCommand<AetherKey>> worker = mock(RabiaNode.class);

        when(worker.self()).thenReturn(WORKER);
        when(worker.network()).thenReturn(network);
        when(worker.submissionIds()).thenReturn(ids);

        return worker;
    }
}
