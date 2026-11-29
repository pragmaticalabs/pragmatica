// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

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
import org.junit.jupiter.api.Timeout;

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
    private static final Map<Integer, Long> ONE_PARTITION = Map.of(PARTITION, CORE_OFFSET);
    private static final Map<Integer, Long> THREE_PARTITIONS = Map.of(PARTITION, CORE_OFFSET, 1, 9L, 2, 4L);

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

    /// #3883 (R3, m9). Each row reads ITS partition's checkpoint: three partitions committed at three different offsets, listed out of
    /// order. Mutation: key every row's read at partition 0 and the rows of partitions 1 and 2 carry partition 0's offset.
    @Test
    void topicsGroups_overSeveralPartitions_eachRowCarriesItsOwnPartitionsCursor() {
        var rows = rowsOverThreePartitions();
        var cursors = rows.stream().collect(Collectors.toMap(TopicRoutes.TopicGroupPartition::partition, TopicRoutes.TopicGroupPartition::committedCursor));

        assertThat(cursors).as("each partition's row carries the offset its own checkpoint committed")
                           .isEqualTo(Map.of(0, Option.some(7L), 1, Option.some(9L), 2, Option.some(4L)));
    }

    /// #3883 (R3, m8). The rows are ordered by partition whatever order the assignments arrive in (here 2, 0, 1). Mutation: reverse the
    /// sort, or drop it, and the operator reads the partitions out of order.
    @Test
    void topicsGroups_overSeveralPartitions_listsTheRowsInPartitionOrder() {
        var rows = rowsOverThreePartitions();

        assertThat(rows.stream().map(TopicRoutes.TopicGroupPartition::partition).toList()).containsExactly(0, 1, 2);
    }

    /// #3883 (R3): the row's read has its own bound, shorter than the forwarding node's 30 s apply timeout. A read that never answers
    /// (a black-holed core peer) degrades to the unreadable column with the timeout as its cause, within the route's bound.
    /// Mutation: drop the bound and the route waits on the read forever, so the test's timeout fails it.
    @Test
    @Timeout(20)
    void topicsGroups_whenTheCommittedCursorReadNeverAnswers_saysUnreadableWithinTheRouteBound() {
        var startedAt = System.nanoTime();
        var row = rowOver(node(workerView(), _ -> Promise.<Option<StreamCursorCheckpointValue>> promise()));
        var waited = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(row.committedCursorUnreadable()).contains("timed out");
        assertThat(row.committedCursor()).isEqualTo(Option.none());
        assertThat(waited).as("the route's own bound, well under the 30 s forwarded-apply timeout").isLessThan(Duration.ofSeconds(15));
    }

    private final StreamPartitionManager manager = StreamPartitionManager.streamPartitionManager();

    @AfterEach
    void tearDown() {
        manager.close();
    }

    private List<TopicRoutes.TopicGroupPartition> rowsOverThreePartitions() {
        var view = workerView(THREE_PARTITIONS);

        return rowsOver(node(view, view.remote(), threePartitionStatus()));
    }

    private TopicRoutes.TopicGroupPartition rowOver(View view) {
        return rowOver(node(view, view.remote()));
    }

    private TopicRoutes.TopicGroupPartition rowOver(ManageableNode node) {
        var rows = rowsOver(node);

        assertThat(rows).as("control: the partition is listed").hasSize(1);

        return rows.getFirst();
    }

    private List<TopicRoutes.TopicGroupPartition> rowsOver(ManageableNode node) {
        var response = RouteProbe.run(TopicRoutes.topicRoutes(() -> node).routes(), ManagementRoute.TOPICS_GROUPS, List.of("ns", "events", "1.0.0", "groups"), Map.<String, List<String>> of())
                                 .onFailure(cause -> fail("the route must answer: " + cause.message()))
                                 .map(TopicRoutes.TopicGroupsResponse.class::cast)
                                 .unwrap();

        assertThat(response.groups()).as("control: the group is listed").hasSize(1);

        return response.groups().getFirst().partitions();
    }

    /// What the core's applier committed: one cursor checkpoint, at the epoch and offset above.
    private static Map<AetherKey, AetherValue> coreState() {
        return coreState(ONE_PARTITION);
    }

    /// One checkpoint per partition, each at its own offset (partition 0 at [#CORE_OFFSET]).
    private static Map<AetherKey, AetherValue> coreState(Map<Integer, Long> offsets) {
        var state = new ConcurrentHashMap<AetherKey, AetherValue>();
        var token = AssignmentToken.assignmentToken(CONSUMER, Epoch.ZERO, Option.none());

        offsets.forEach((partition, offset) -> state.put(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, partition, GROUP),
                                                         StreamCursorCheckpointValue.streamCursorCheckpointValue(offset, token, CORE_EPOCH)));
        return state;
    }

    /// A node's view of the committed state: its own mirror, and the authoritative read that answers from the core's state.
    private record View(KVStore<AetherKey, AetherValue> mirror, boolean worker, CommittedCursorRead remote) {}

    private static View coreView() {
        return viewOver(coreState(), false);
    }

    private static View workerView() {
        return workerView(ONE_PARTITION);
    }

    private static View workerView(Map<Integer, Long> offsets) {
        return viewOver(coreState(offsets), true);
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
        return node(view, remote, status());
    }

    private ManageableNode node(View view, CommittedCursorRead remote, ConsumerStatus status) {
        var node = mock(ManageableNode.class);
        var consumers = mock(StreamConsumerManager.class);
        var support = mock(ProjectionNodeSupport.class);

        when(consumers.topicGroupStatuses(TOPIC_STREAM)).thenReturn(List.of(status));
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

    /// Partitions 2, 0, 1: the order the assignments arrive in is not the partition order.
    private static ConsumerStatus threePartitionStatus() {
        return status(List.of(new PartitionAssignment(2, Option.some(CONSUMER), Option.some(CONSUMER)),
                              new PartitionAssignment(PARTITION, Option.some(CONSUMER), Option.some(CONSUMER)),
                              new PartitionAssignment(1, Option.some(CONSUMER), Option.some(CONSUMER))));
    }

    private static ConsumerStatus status() {
        return status(List.of(new PartitionAssignment(PARTITION, Option.some(CONSUMER), Option.some(CONSUMER))));
    }

    private static ConsumerStatus status(List<PartitionAssignment> assignments) {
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
                                  assignments,
                                  Option.none());
    }
}
