// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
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
import org.pragmatica.http.routing.Route;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #3285 (R3): `TOPICS_GROUPS` reports a partition's committed cursor from `node.kvStore()`. On a worker that read is the worker's
/// replica, which the production [ReplicaFilter] cuts of every cursor checkpoint, so the row reads "no cursor committed" for a
/// group the core committed at offset 7. The node here is a WORKER VIEW over a store the core committed into: `getTyped` answers
/// from the committed map unless the production filter excludes the key, the same cut `ClusterCursorStoreTest.WorkerForwarding`
/// applies. The committed map stands for the core's applier state (the route reads only through `getTyped`).
///
/// The tripwire pins today's row; the twin, `@Disabled("#3285 lane B")`, pins the invariant (a row never presents an empty local
/// read as the committed cursor) in its strongest form: the row carries the core's cursor. Lane B reads it through the node's
/// authoritative reader, which `ManageableNode` does not expose yet, so lane B adds that seam to this fixture's node. If lane B
/// chooses an explicit "unknown" row instead, it rewrites the twin to that marker; the strong form is the author's guess.
class ManagementTopicWorkerCursorStatusTest {
    private static final String TOPIC_STREAM = "topic:ns:events:1.0.0";
    private static final String GROUP = "app#onEvent";
    private static final int PARTITION = 0;
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId CONSUMER = NodeId.nodeId("node-2").unwrap();
    private static final RewindEpoch CORE_EPOCH = RewindEpoch.rewindEpoch(1L, 1L, 1L);
    private static final long CORE_OFFSET = 7L;

    @Test
    void topicsGroups_overAWorkerView_reportsNoCommittedCursor_forAGroupTheCoreCommitted_today() {
        var row = rowOver(workerView());

        assertThat(row.committedCursor()).as("TRIPWIRE #3285 (R3), today's behaviour: the worker's local read is empty, so the row reads 'none committed'."
                                             + " When the route reads authoritatively, enable topicsGroups_overAWorkerView_reportsTheCoresCommittedCursor and delete this test")
                                         .isEqualTo(Option.none());
        assertThat(row.committedEpoch()).as("TRIPWIRE #3285 (R3): the epoch is the absent-value default").isEmpty();
    }

    /// Control for the tripwire's instrument: the same store seen as a core reports the committed cursor, so the empty row above comes
    /// from the cut and not from the fixture.
    @Test
    void topicsGroups_overACoreView_reportsTheCommittedCursor() {
        var row = rowOver(coreView());

        assertThat(row.committedCursor()).isEqualTo(Option.some(CORE_OFFSET));
        assertThat(row.committedEpoch()).isEqualTo(CORE_EPOCH.toString());
    }

    /// #3285 (R3) twin. Mutation for lane B: restore the local read and this goes red.
    @Disabled("#3285 lane B")
    @Test
    void topicsGroups_overAWorkerView_reportsTheCoresCommittedCursor() {
        var row = rowOver(workerView());

        assertThat(row.committedCursor()).as("#3285 (R3): a worker's row carries the cursor the core committed, not the empty local read")
                                         .isEqualTo(Option.some(CORE_OFFSET));
        assertThat(row.committedEpoch()).isEqualTo(CORE_EPOCH.toString());
    }

    private final StreamPartitionManager manager = StreamPartitionManager.streamPartitionManager();

    @AfterEach
    void tearDown() {
        manager.close();
    }

    private TopicRoutes.TopicGroupPartition rowOver(KVStore<AetherKey, AetherValue> view) {
        var response = RouteProbe.run(routes(view), ManagementRoute.TOPICS_GROUPS, List.of("ns", "events", "1.0.0", "groups"), Map.<String, List<String>> of())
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
        var token = AssignmentToken.assignmentToken(CONSUMER, Epoch.ZERO);

        state.put(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP),
                  StreamCursorCheckpointValue.streamCursorCheckpointValue(CORE_OFFSET, token, CORE_EPOCH));
        return state;
    }

    private static KVStore<AetherKey, AetherValue> coreView() {
        return viewOver(coreState(), false);
    }

    private static KVStore<AetherKey, AetherValue> workerView() {
        return viewOver(coreState(), true);
    }

    @SuppressWarnings("unchecked")
    private static KVStore<AetherKey, AetherValue> viewOver(Map<AetherKey, AetherValue> state, boolean worker) {
        var view = (KVStore<AetherKey, AetherValue>) mock(KVStore.class);

        when(view.getTyped(any(), any())).thenAnswer(call -> readThrough(state, worker, (AetherKey) call.getArgument(0), (Class<?>) call.getArgument(1)));
        return view;
    }

    private static Option<?> readThrough(Map<AetherKey, AetherValue> state, boolean worker, AetherKey key, Class<?> type) {
        return worker && ReplicaFilter.replicaFilter().excludes(key)
               ? Option.none()
               : Option.option(state.get(key)).filter(type::isInstance);
    }

    private Stream<Route<?>> routes(KVStore<AetherKey, AetherValue> view) {
        var node = mock(ManageableNode.class);
        var consumers = mock(StreamConsumerManager.class);

        when(consumers.topicGroupStatuses(TOPIC_STREAM)).thenReturn(List.of(status()));
        when(node.kvStore()).thenReturn(view);
        when(node.streamConsumerManager()).thenReturn(consumers);
        when(node.projectionNodeSupport()).thenReturn(Option.none());
        when(node.self()).thenReturn(SELF);
        stubStream(node);

        return TopicRoutes.topicRoutes(() -> node).routes();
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
