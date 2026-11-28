// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.projection.ProjectionNodeSupport;
import org.pragmatica.aether.node.projection.ProjectionRegistry;
import org.pragmatica.aether.node.stream.CommittedCursorRead;
import org.pragmatica.aether.node.stream.StreamConsumerManager;
import org.pragmatica.aether.node.stream.StreamConsumerManager.ConsumerStatus;
import org.pragmatica.aether.node.stream.StreamConsumerManager.PartitionAssignment;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #3285 (R3): `TOPICS_GROUPS` reports a partition's committed cursor through the node's authoritative read, never from
/// `node.kvStore()`. On a worker that mirror is the worker's replica, which the production [ReplicaFilter] cuts of every cursor
/// checkpoint, so a local read would present "no cursor committed" for a group the core committed at offset 7. The node here is a
/// WORKER VIEW over a store the core committed into: `getTyped` answers from the committed map unless the production filter
/// excludes the key, the same cut `ClusterCursorStoreTest.WorkerForwarding` applies; the authoritative read is the production
/// `CommittedCursorRead.byRole` whose remote arm answers from that map, as a forwarded Get answers from the core. The committed map
/// stands for the core's applier state.
///
/// A read that fails is not "none committed": the row says it could not read (`committedCursorUnreadable`).
class ManagementTopicWorkerCursorStatusTest {
    private static final String TOPIC_STREAM = "topic:ns:events:1.0.0";
    private static final String GROUP = "app#onEvent";
    private static final int PARTITION = 0;
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId CONSUMER = NodeId.nodeId("node-2").unwrap();
    private static final RewindEpoch CORE_EPOCH = RewindEpoch.rewindEpoch(1L, 1L, 1L);
    private static final long CORE_OFFSET = 7L;

    /// Control for the instrument: the same store seen as a core reports the committed cursor from its own state, so the worker's row
    /// below carries the cursor because of the authoritative read, not because of the fixture.
    @Test
    void topicsGroups_overACoreView_reportsTheCommittedCursor() {
        var row = rowOver(coreView());

        assertThat(row.committedCursor()).isEqualTo(Option.some(CORE_OFFSET));
        assertThat(row.committedEpoch()).isEqualTo(CORE_EPOCH.toString());
    }

    /// #3285 (R3). Mutation: read the node's `kvStore()` again and this goes red (the worker's mirror is cut).
    @Test
    void topicsGroups_overAWorkerView_reportsTheCoresCommittedCursor() {
        var row = rowOver(workerView());

        assertThat(row.committedCursor()).as("#3285 (R3): a worker's row carries the cursor the core committed, not the empty local read")
                                         .isEqualTo(Option.some(CORE_OFFSET));
        assertThat(row.committedEpoch()).isEqualTo(CORE_EPOCH.toString());
    }

    /// #3285 (R3), the degrade: an unreadable committed cursor is reported as unreadable, with its cause, and as no cursor and no
    /// epoch; it is never the "none committed" an absent value reads as.
    @Test
    void topicsGroups_whenTheCommittedCursorIsUnreadable_saysSoInsteadOfNoneCommitted() {
        var row = rowOver(node(workerView(), _ -> Causes.cause("no core peer answered the read").promise()));

        assertThat(row.committedCursorUnreadable()).isEqualTo("no core peer answered the read");
        assertThat(row.committedCursor()).isEqualTo(Option.none());
        assertThat(row.committedEpoch()).isEmpty();
    }

    private final StreamPartitionManager manager = StreamPartitionManager.streamPartitionManager();

    @AfterEach
    void tearDown() {
        manager.close();
    }

    private TopicRoutes.TopicGroupPartition rowOver(View view) {
        return rowOver(node(view, view.remote()));
    }

    private TopicRoutes.TopicGroupPartition rowOver(ManageableNode node) {
        var response = RouteProbe.run(TopicRoutes.topicRoutes(() -> node).routes(), ManagementRoute.TOPICS_GROUPS, List.of("ns", "events", "1.0.0", "groups"), Map.<String, List<String>> of())
                                 .onFailure(cause -> fail("the route must answer: " + cause.message()))
                                 .map(TopicRoutes.TopicGroupsResponse.class::cast)
                                 .unwrap();

        assertThat(response.groups()).as("control: the group is listed").hasSize(1);
        assertThat(response.groups().getFirst().partitions()).as("control: the partition is listed").hasSize(1);

        return response.groups().getFirst().partitions().getFirst();
    }

    /// What the core's applier committed: one cursor checkpoint, at the epoch and offset above.
    private static Map<AetherKey, AetherValue> coreState() {
        var state = new ConcurrentHashMap<AetherKey, AetherValue>();
        var token = AssignmentToken.assignmentToken(CONSUMER, Epoch.ZERO, Option.none());

        state.put(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP),
                  StreamCursorCheckpointValue.streamCursorCheckpointValue(CORE_OFFSET, token, CORE_EPOCH));
        return state;
    }

    /// A node's view of the committed state: its own mirror, and the authoritative read that answers from the core's state.
    private record View(KVStore<AetherKey, AetherValue> mirror, boolean worker, CommittedCursorRead remote) {}

    private static View coreView() {
        return viewOver(coreState(), false);
    }

    private static View workerView() {
        return viewOver(coreState(), true);
    }

    @SuppressWarnings("unchecked")
    private static View viewOver(Map<AetherKey, AetherValue> state, boolean worker) {
        var mirror = (KVStore<AetherKey, AetherValue>) mock(KVStore.class);

        when(mirror.getTyped(any(), any())).thenAnswer(call -> readThrough(state, worker, (AetherKey) call.getArgument(0), (Class<?>) call.getArgument(1)));

        return new View(mirror,
                        worker,
                        key -> Promise.success(Option.option(state.get(key))
                                                     .filter(StreamCursorCheckpointValue.class::isInstance)
                                                     .map(StreamCursorCheckpointValue.class::cast)));
    }

    private static Option<?> readThrough(Map<AetherKey, AetherValue> state, boolean worker, AetherKey key, Class<?> type) {
        return worker && ReplicaFilter.replicaFilter().excludes(key)
               ? Option.none()
               : Option.option(state.get(key)).filter(type::isInstance);
    }

    private ManageableNode node(View view, CommittedCursorRead remote) {
        var node = mock(ManageableNode.class);
        var consumers = mock(StreamConsumerManager.class);
        var support = mock(ProjectionNodeSupport.class);

        when(consumers.topicGroupStatuses(TOPIC_STREAM)).thenReturn(List.of(status()));
        // No projection is hosted here: the row's projection state is UNKNOWN, and the route reads the registry to find that out.
        when(support.registry()).thenReturn(ProjectionRegistry.projectionRegistry(List::of));
        when(support.committedCursorRead()).thenReturn(CommittedCursorRead.byRole(() -> view.worker(),
                                                                                  key -> view.mirror().getTyped(key, StreamCursorCheckpointValue.class),
                                                                                  remote));
        when(node.kvStore()).thenReturn(view.mirror());
        when(node.streamConsumerManager()).thenReturn(consumers);
        when(node.projectionNodeSupport()).thenReturn(Option.some(support));
        when(node.self()).thenReturn(SELF);
        stubStream(node);

        return node;
    }

    private void stubStream(ManageableNode node) {
        manager.createStream(StreamConfig.streamConfig(TOPIC_STREAM,
                                                                                    1,
                                                                                    RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 600_000),
                                                                                    "earliest"))
               .onFailure(cause -> fail(cause.message()));
        when(node.streamPartitionManager()).thenReturn(manager);
    }

    private static ConsumerStatus status() {
        return new ConsumerStatus(TOPIC_STREAM,
                                  "topic",
                                  "app",
                                  "onEvent",
                                  GROUP,
                                  false,
                                  "Event",
                                  true,
                                  Option.none(),
                                  List.of(),
                                  List.of(),
                                  List.of(new PartitionAssignment(PARTITION, Option.some(CONSUMER), Option.some(CONSUMER))),
                                  Option.none());
    }
}
