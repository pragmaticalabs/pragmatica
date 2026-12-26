// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.projection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.node.projection.ProjectionRegistry.Registration;
import org.pragmatica.aether.node.projection.ProjectionRegistry.RegistryError;
import org.pragmatica.aether.resource.projection.ProjectionStore.PartitionReplay;
import org.pragmatica.aether.resource.projection.ProjectionStore.ReplayStatus;
import org.pragmatica.aether.resource.projection.ProjectionStore.RewindToken;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #1400: the group's COMMITTED cursor reaches the projection hosted on a node that did not commit it. A projection
/// whose partition moved to another assignee sees no local commit, so it leaves REBUILDING only through this route.
/// The harness-level behaviour (a real store, a real applier, the move itself) is pinned in
/// `DurableProjectionRebuildTest`; here the hook is pinned in isolation, including a partition this node never
/// committed (captured by the rewind, held by someone else).
class ProjectionAwareCursorStoreCheckpointPutTest {
    private static final String GROUP = "slice#method";
    private static final String STREAM = "topic";
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();
    private static final RewindEpoch REWOUND = RewindEpoch.rewindEpoch(1L, 3L, 2L);

    @Test
    void onCheckpointPut_reportsAPartitionTheNodeNeverCommitted_stampedWithTheRecordsRewindEpoch() {
        var handle = new RecordingHandle();
        var store = hookOver(registryOf(handle));

        store.onCheckpointPut(checkpointPut(3, 7L, REWOUND));

        assertThat(handle.reports).as("one report: the record's partition and offset, under the token of ITS rewind epoch")
                  .containsExactly(new Report(NodeReplayCursor.tokenOf(REWOUND), 3, 7L));
        assertThat(store.reportFailureCount()).isZero();
    }

    @Test
    void onCheckpointPut_ignoresAPutThatIsNotACursorCheckpoint() {
        var handle = new RecordingHandle();
        var store = hookOver(registryOf(handle));

        store.onCheckpointPut(subscriptionPut());
        assertThat(handle.reports).as("a subscription put is not a cursor").isEmpty();

        store.onCheckpointPut(checkpointPut(0, 1L, REWOUND));
        assertThat(handle.reports).as("control: a checkpoint put on the same hook does report").hasSize(1);
        assertThat(store.reportFailureCount()).isZero();
    }

    @Test
    void onCheckpointPut_isANoOp_whenNoProjectionIsHostedHere() {
        var store = hookOver(registryOf(Option.none()));

        store.onCheckpointPut(checkpointPut(0, 5L, REWOUND));

        assertThat(store.reportFailureCount()).as("a group with no projection on this node is not a failure").isZero();
    }

    @Test
    void onCheckpointPut_countsAThrowingProjection_andNeverPropagates() {
        var store = hookOver(registryOf(new ThrowingHandle()));

        store.onCheckpointPut(checkpointPut(0, 5L, REWOUND));

        assertThat(store.reportFailureCount()).isEqualTo(1L);
    }

    @Test
    void onCheckpointPut_countsAThrowingRegistry_andNeverPropagates() {
        var registry = new StubRegistry() {
            @Override
            public Option<ProjectionHandle> lookup(String topicStream, String groupId) {
                throw new IllegalStateException("custom registry failed");
            }
        };
        var store = hookOver(registry);

        store.onCheckpointPut(checkpointPut(0, 5L, REWOUND));

        assertThat(store.reportFailureCount()).isEqualTo(1L);
    }

    /// Two durable subscribers of one slice leave the projection without a group: it is never followed and stays REBUILDING, so the follow
    /// tick says it once, and again after the group resolved in between. Mutation: drop the `onFailure` of `followRegistration`.
    @Test
    void followCommittedCursors_anAmbiguousGroup_isSaidOnce_andAgainAfterItResolved() {
        var ambiguous = new RegistryError.AmbiguousSubscriber(SLICE, STREAM, List.of("a", "b")).<String>result();
        var group = new AtomicReference<>(ambiguous);
        var store = hookOver(hosting(group, new AtomicReference<>(Result.success(LIVE))));

        try (var capture = LogCapture.capture(ProjectionAwareCursorStore.class, Level.WARN, false)) {
            follow(store, 2);
            assertThat(capture.messages()).singleElement().asString().contains("REBUILDING").contains(STREAM);

            group.set(Result.success(GROUP));
            follow(store, 1);
            group.set(ambiguous);
            follow(store, 2);
            assertThat(capture.messages()).hasSize(2);
        }
    }

    /// Before the slice's subscription is visible there is no group yet: the normal start of every deployment, so nothing is said.
    /// Mutation: warn on every refusal of `groupIdOf`.
    @Test
    void followCommittedCursors_aSubscriberNotYetVisible_isSilent() {
        var group = new AtomicReference<>(new RegistryError.NoSubscriberVisible(SLICE, STREAM).<String>result());
        var store = hookOver(hosting(group, new AtomicReference<>(Result.success(LIVE))));

        try (var capture = LogCapture.capture(ProjectionAwareCursorStore.class, Level.WARN, false)) {
            follow(store, 2);
            assertThat(capture.messages()).isEmpty();
        }
    }

    /// Mutation: drop the `onFailure` of `followRebuilding`, or never clear it on a status that was read.
    @Test
    void followCommittedCursors_anUnreadableReplayStatus_isSaidOnce_andAgainAfterItWasRead() {
        var unreadable = Causes.cause("store is down").<ReplayStatus>result();
        var status = new AtomicReference<>(unreadable);
        var store = hookOver(hosting(new AtomicReference<>(Result.success(GROUP)), status));

        try (var capture = LogCapture.capture(ProjectionAwareCursorStore.class, Level.WARN, false)) {
            follow(store, 2);
            assertThat(capture.messages()).singleElement().asString().contains("store is down").contains("hosted");

            status.set(Result.success(LIVE));
            follow(store, 1);
            status.set(unreadable);
            follow(store, 2);
            assertThat(capture.messages()).hasSize(2);
        }
    }

    /// A projection withdrawn while it could not be followed takes its warning with it: deployed again and still ambiguous, it is said again.
    /// Mutation: drop the `keepOnly` of `followCommittedCursors`.
    @Test
    void followCommittedCursors_aProjectionDeployedAgain_isSaidAgain() {
        var ambiguous = new RegistryError.AmbiguousSubscriber(SLICE, STREAM, List.of("a", "b")).<String>result();
        var hosted = new AtomicBoolean(true);
        var store = hookOver(hosting(new AtomicReference<>(ambiguous), new AtomicReference<>(Result.success(LIVE)), hosted));

        try (var capture = LogCapture.capture(ProjectionAwareCursorStore.class, Level.WARN, false)) {
            follow(store, 2);
            hosted.set(false);
            follow(store, 1);
            hosted.set(true);
            follow(store, 2);

            assertThat(capture.messages()).hasSize(2);
        }
    }

    /// The replay status is slice code and may throw instead of failing: it is said once like any other failure, and the projection hosted after
    /// it is still followed in the same tick. Mutation: drop the lift around `replayStatus` in `followRebuilding`.
    @Test
    void followCommittedCursors_aThrowingReplayStatus_isSaidOnce_andTheNextProjectionIsFollowed() {
        var rebuilding = new ReplayStatus(1L, Map.of(0, new PartitionReplay(0L, 9L)), Option.none());
        var throwing = new Registration(SLICE, STREAM, Option.none(), new ThrowingStatusHandle());
        var healthy = new Registration(SLICE, "healthy", Option.none(), new StatusHandle(new AtomicReference<>(Result.success(rebuilding))));
        var store = hookOver(hosting(new AtomicReference<>(Result.success(GROUP)), () -> List.of(throwing, healthy)));
        var read = new CopyOnWriteArrayList<String>();

        try (var capture = LogCapture.capture(ProjectionAwareCursorStore.class, Level.WARN, false)) {
            for (var tick = 0; tick < 2; tick++) {
                store.followCommittedCursors(key -> noCursor(read, key));
            }

            assertThat(capture.messages()).singleElement().asString().contains("throwing").contains("status is broken");
        }

        assertThat(read).containsExactly("healthy", "healthy");
    }

    private static Promise<Option<StreamCursorCheckpointValue>> noCursor(List<String> read, StreamCursorCheckpointKey key) {
        read.add(key.streamName());

        return Promise.success(Option.none());
    }

    private static final ArtifactBase SLICE = Artifact.artifact("org.example:orders:1.0.0").unwrap().base();
    private static final ReplayStatus LIVE = new ReplayStatus(1L, Map.of(), Option.none());

    private static void follow(ProjectionAwareCursorStore store, int ticks) {
        for (var tick = 0; tick < ticks; tick++) {
            store.followCommittedCursors(_ -> Promise.success(Option.none()));
        }
    }

    private static ProjectionRegistry hosting(AtomicReference<Result<String>> group, AtomicReference<Result<ReplayStatus>> status) {
        return hosting(group, status, new AtomicBoolean(true));
    }

    private static ProjectionRegistry hosting(AtomicReference<Result<String>> group,
                                              AtomicReference<Result<ReplayStatus>> status,
                                              AtomicBoolean hosted) {
        var registration = new Registration(SLICE, STREAM, Option.none(), new StatusHandle(status));

        return hosting(group, () -> hosted.get() ? List.of(registration) : List.of());
    }

    private static ProjectionRegistry hosting(AtomicReference<Result<String>> group, Supplier<List<Registration>> registrations) {
        return new StubRegistry() {
            @Override
            public Option<ProjectionHandle> lookup(String topicStream, String groupId) {
                return Option.none();
            }

            @Override
            public Result<String> groupIdOf(ArtifactBase slice, String topicStream, Option<String> method) {
                return group.get();
            }

            @Override
            public List<Registration> registrations() {
                return registrations.get();
            }
        };
    }

    private record StatusHandle(AtomicReference<Result<ReplayStatus>> status) implements ProjectionHandle {
        @Override
        public String projectionName() {
            return "hosted";
        }

        @Override
        public Promise<Unit> onCursorCommitted(RewindToken token, int partition, long committedCursor) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> rebuild() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<ReplayStatus> replayStatus() {
            return Promise.resolved(status.get());
        }
    }

    private record ThrowingStatusHandle() implements ProjectionHandle {
        @Override
        public String projectionName() {
            return "throwing";
        }

        @Override
        public Promise<Unit> onCursorCommitted(RewindToken token, int partition, long committedCursor) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> rebuild() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<ReplayStatus> replayStatus() {
            throw new IllegalStateException("status is broken");
        }
    }

    private static ProjectionAwareCursorStore hookOver(ProjectionRegistry registry) {
        return ProjectionAwareCursorStore.projectionAwareCursorStore(new NoDelegate(), registry);
    }

    private static ValuePut<StreamCursorCheckpointKey, StreamCursorCheckpointValue> checkpointPut(int partition,
                                                                                                  long offset,
                                                                                                  RewindEpoch epoch) {
        var token = AssignmentToken.assignmentToken(OTHER, Epoch.epoch(1L, 1L, 1L), Option.none());

        return new ValuePut<>(new KVCommand.Put<>(StreamCursorCheckpointKey.streamCursorCheckpointKey(STREAM, partition, GROUP),
                                                  StreamCursorCheckpointValue.streamCursorCheckpointValue(offset,
                                                                                                          token,
                                                                                                          epoch,
                                                                                                          Epoch.ZERO)),
                              Option.none());
    }

    private static ValuePut<TopicSubscriptionKey, TopicSubscriptionValue> subscriptionPut() {
        var artifact = Artifact.artifact("org.example:orders:1.0.0").unwrap();
        var key = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress("org.example:" + STREAM + ":1.0.0").unwrap(),
                                                            artifact,
                                                            MethodName.methodName("onEvent").unwrap(),
                                                            OTHER);

        return new ValuePut<>(new KVCommand.Put<>(key, TopicSubscriptionValue.topicSubscriptionValue(OTHER)), Option.none());
    }

    private static ProjectionRegistry registryOf(ProjectionHandle handle) {
        return registryOf(Option.some(handle));
    }

    private static ProjectionRegistry registryOf(Option<ProjectionHandle> hosted) {
        return new StubRegistry() {
            @Override
            public Option<ProjectionHandle> lookup(String topicStream, String groupId) {
                return hosted;
            }
        };
    }

    record Report(RewindToken token, int partition, long committedCursor) {}

    private static final class RecordingHandle implements ProjectionHandle {
        final List<Report> reports = new CopyOnWriteArrayList<>();

        @Override
        public String projectionName() {
            return "recording";
        }

        @Override
        public Promise<Unit> onCursorCommitted(RewindToken token, int partition, long committedCursor) {
            reports.add(new Report(token, partition, committedCursor));

            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> rebuild() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<ReplayStatus> replayStatus() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class ThrowingHandle implements ProjectionHandle {
        @Override
        public String projectionName() {
            return "throwing";
        }

        @Override
        public Promise<Unit> onCursorCommitted(RewindToken token, int partition, long committedCursor) {
            throw new IllegalStateException("projection refused the report");
        }

        @Override
        public Promise<Unit> rebuild() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<ReplayStatus> replayStatus() {
            throw new UnsupportedOperationException();
        }
    }

    private abstract static class StubRegistry implements ProjectionRegistry {
        @Override
        public Result<Unit> register(Registration registration) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void unregister(ArtifactBase slice, String topicStream) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Result<String> groupIdOf(ArtifactBase slice, String topicStream, Option<String> method) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Registration> registrations(String topicStream) {
            return List.of();
        }

        @Override
        public List<Registration> registrations() {
            return List.of();
        }
    }

    private static final class NoDelegate implements ConsumerCursorStore {
        @Override
        public Promise<CommitOutcome> commit(String consumerGroup, String streamName, int partition, long offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Promise<Option<Long>> fetch(String consumerGroup, String streamName, int partition) {
            throw new UnsupportedOperationException();
        }
    }
}
