// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.stream.consumer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerGroupKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/// #4334: the applier refuses a whole submission whose stamp is below the one recorded for a key it writes. Nothing of it is
/// applied, so the coordinator has to read again, decide again and submit anew, or the rebalance (the reclaim) is lost
/// until some later event. The coordinator drives a REAL [KVStore] with real stamps: this node's clock is far behind the clock of
/// another writer, so its first submission over that writer's record is refused.
@Timeout(60)
class ConsumerGroupResubmissionTest {
    private static final NodeId SELF = new NodeId("leader-node");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final String GROUP = "my-group";
    private static final String STREAM = "events";
    private static final int PARTITIONS = 4;
    private static final long LIFE = 1L;
    private static final int SUBMISSIONS_AT_MOST = 4;
    private static final long QUIET_MILLIS = 300L;

    private record Submission(CorrelationId id, List<KVCommand<AetherKey>> commands) {}

    private record Held(Submission submission, Promise<List<Object>> promise) {}

    private final SubmissionIds ownIds = SubmissionIds.submissionIds(() -> 1_000L);
    private final SubmissionIds otherIds = SubmissionIds.submissionIds(() -> 1_000_000L);
    /// Offered after the submission met the store, so a test that took one sees its effect.
    private final BlockingQueue<Submission> submitted = new LinkedBlockingQueue<>();
    private final List<Held> held = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> store;
    private ConsumerGroupRegistry registry;
    private ConsumerGroupCoordinator coordinator;
    private Option<ValueRemove<StreamConfigKey, StreamConfigValue>> streamRemoved = Option.none();
    private long slot;
    private volatile boolean holding;
    private volatile boolean overtaken;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        store = new KVStore<>(router, stubSerializer(), stubDeserializer());
        registry = ConsumerGroupRegistry.consumerGroupRegistry();
        router.addRoute(ValuePut.class, this::route);
        router.addRoute(ValueRemove.class, this::routeRemove);
        coordinator = ConsumerGroupCoordinator.consumerGroupCoordinator(stampingClusterNode(),
                                                                        registry,
                                                                        () -> Epoch.epoch(1L, 2L, 0L),
                                                                        StreamLives.committedIn(store));
        commit(ownIds.next(), List.of(streamConfig()));
        becomeLeader();
    }

    @Test
    void rebalance_refusedOnce_isDecidedAgainAndCommits_withoutAnotherEvent() {
        commitByAnotherWriter(List.of(assignmentOfTheDeposedLeader(0)));

        joinGroup("c1", NODE_A);

        var refused = nextSubmission();
        var repeated = nextSubmission();

        assertThat(committedOwners()).hasSize(PARTITIONS).containsOnly("c1");
        assertThat(repeated.id()).as("a new submission, not the refused one again").isNotEqualTo(refused.id());
        assertThat(epochOf(repeated).isStrictlyAfter(epochOf(refused))).as("a new decision, not the old command list").isTrue();
        assertNothingMoreIsSubmitted();
    }

    @Test
    void rebalance_refusedOnce_isDecidedFromTheCurrentRoster() {
        commitByAnotherWriter(List.of(assignmentOfTheDeposedLeader(0)));
        holding = true;
        joinGroup("c1", NODE_A);
        joinGroup("c2", NODE_B);
        holding = false;

        release(0);
        nextSubmission();
        nextSubmission();

        assertThat(committedOwners()).as("c2 joined before the repeat").containsExactly("c1", "c2", "c1", "c2");
    }

    @Test
    void rebalance_refusedByItsOwnLaterRebalance_hasNothingLeftToSubmit() {
        holding = true;
        joinGroup("c1", NODE_A);
        joinGroup("c2", NODE_B);
        holding = false;

        release(1);
        release(0);
        nextSubmission();
        nextSubmission();

        assertNothingMoreIsSubmitted();
        assertThat(committedOwners()).containsExactly("c1", "c2", "c1", "c2");
    }

    @Test
    void rebalance_refusedAfterAReactivation_isNotRepeatedByTheOldActivation() {
        holding = true;
        joinGroup("c1", NODE_A);
        becomeLeader();
        joinGroup("c2", NODE_B);
        holding = false;

        release(1);
        release(0);
        nextSubmission();
        nextSubmission();

        assertNothingMoreIsSubmitted();
        assertThat(committedOwners()).as("the roster of the current activation stands").hasSize(PARTITIONS).containsOnly("c2");
    }

    @Test
    void rebalance_refusedEveryTime_ends() {
        overtaken = true;

        joinGroup("c1", NODE_A);

        for (var i = 0; i < SUBMISSIONS_AT_MOST; i++) {
            nextSubmission();
        }

        assertNothingMoreIsSubmitted();
        assertThat(committedOwners()).isEmpty();
    }

    @Test
    void reclaim_refusedOnce_isDecidedAgainAndRemovesTheDeadLifesRecords_withoutAnotherEvent() {
        commitByAnotherWriter(List.of(assignmentOfTheDeposedLeader(0), assignmentOfTheDeposedLeader(1)));

        deleteStream();

        var refused = nextSubmission();
        var repeated = nextSubmission();

        assertThat(repeated.id()).isNotEqualTo(refused.id());
        assertThat(registry.recordsOf(STREAM)).isEmpty();
        assertThat(store.get(groupKey(0)).isEmpty()).isTrue();
        assertThat(store.get(groupKey(1)).isEmpty()).isTrue();
        assertNothingMoreIsSubmitted();
    }

    @Test
    void reclaim_refusedEveryTime_ends() {
        commitByAnotherWriter(List.of(assignmentOfTheDeposedLeader(0)));
        overtaken = true;

        deleteStream();

        for (var i = 0; i < SUBMISSIONS_AT_MOST; i++) {
            nextSubmission();
        }

        assertNothingMoreIsSubmitted();
    }

    /// One event, delivered once: everything after it has to come from the coordinator itself.
    private void deleteStream() {
        commitByAnotherWriter(List.of(new KVCommand.Remove<AetherKey>(StreamConfigKey.streamConfigKey(STREAM))));
        assertThat(streamRemoved.isPresent()).isTrue();
        streamRemoved.onPresent(coordinator::onStreamConfigRemove);
    }

    private void becomeLeader() {
        coordinator.onLeaderChange(new LeaderChange(Option.some(SELF), true));
    }

    private void joinGroup(String consumerId, NodeId nodeId) {
        assertThat(coordinator.joinGroup(GROUP, STREAM, PARTITIONS, consumerId, nodeId).isSuccess()).isTrue();
    }

    private Submission nextSubmission() {
        return Option.option(poll(10_000L)).or(() -> {
            throw new AssertionError("nothing was submitted: the refused decision is lost");
        });
    }

    private void assertNothingMoreIsSubmitted() {
        assertThat(poll(QUIET_MILLIS)).isNull();
    }

    private Submission poll(long millis) {
        try {
            return submitted.poll(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for a submission", e);
        }
    }

    private void commitByAnotherWriter(List<KVCommand<AetherKey>> commands) {
        assertThat(commit(otherIds.next(), commands).isSuccess()).isTrue();
    }

    private synchronized Result<List<Object>> commit(CorrelationId id, List<KVCommand<AetherKey>> commands) {
        return store.applyCommitted(Batch.create(stubSerializer(), id, commands), ++slot);
    }

    /// The commit of a held submission: the test chooses the order.
    private void release(int index) {
        var next = held.get(index);

        next.promise().resolve(settle(next.submission()));
    }

    /// What a node does with an outcome: a refusal raises the floor of its ids before the submitter hears of it.
    private Result<List<Object>> settle(Submission submission) {
        var outcome = (overtaken
                       ? refusedByANewerWrite()
                       : commit(submission.id(), submission.commands())).onFailure(this::raiseFloor);

        submitted.add(submission);

        return outcome;
    }

    private Result<List<Object>> refusedByANewerWrite() {
        return otherIds.next()
                       .stamp()
                       .toResult(Causes.cause("an unstamped id"))
                       .flatMap(stamp -> StaleSubmission.staleSubmission(groupKey(0), stamp, slot).result());
    }

    private void raiseFloor(Cause cause) {
        if (cause instanceof SubmissionRefusal refusal) {
            refusal.stampToPass().onPresent(ownIds::raiseTo);
        }
    }

    private Promise<List<Object>> submit(List<KVCommand<AetherKey>> commands) {
        var submission = new Submission(ownIds.next(), commands);

        if (holding) {
            var promise = Promise.<List<Object>>promise();

            held.add(new Held(submission, promise));

            return promise;
        }

        return Promise.resolved(settle(submission));
    }

    private ClusterNode<KVCommand<AetherKey>> stampingClusterNode() {
        return new ClusterNode<>() {
            @Override
            public NodeId self() {
                return SELF;
            }

            @Override
            public TopologyManager topologyManager() {
                return null;
            }

            @Override
            public Promise<Unit> start() {
                return Promise.success(Unit.unit());
            }

            @Override
            public Promise<Unit> stop() {
                return Promise.success(Unit.unit());
            }

            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
                return (Promise) submit(commands);
            }
        };
    }

    private static KVCommand<AetherKey> streamConfig() {
        return new KVCommand.Put<AetherKey, AetherValue>(StreamConfigKey.streamConfigKey(STREAM),
                                                         StreamConfigValue.streamConfigValue(StreamConfig.streamConfig(STREAM)
                                                                                                         .withIncarnation(LIFE)));
    }

    private static KVCommand<AetherKey> assignmentOfTheDeposedLeader(int partition) {
        return new KVCommand.Put<AetherKey, AetherValue>(groupKey(partition),
                                                         ConsumerGroupValue.consumerGroupValue(NODE_B,
                                                                                               "departed",
                                                                                               Epoch.epoch(1L, 1L, 7L),
                                                                                               LIFE));
    }

    private static ConsumerGroupKey groupKey(int partition) {
        return ConsumerGroupKey.consumerGroupKey(GROUP, STREAM, partition);
    }

    private List<String> committedOwners() {
        return registry.assignmentsFor(GROUP, STREAM)
                       .entrySet()
                       .stream()
                       .sorted(Map.Entry.comparingByKey())
                       .map(entry -> entry.getValue().consumerId())
                       .toList();
    }

    private static Epoch epochOf(Submission submission) {
        return submission.commands().getFirst() instanceof KVCommand.Put<?, ?> put && put.value() instanceof ConsumerGroupValue value
               ? value.epoch()
               : Epoch.ZERO;
    }

    @SuppressWarnings("unchecked")
    private void route(ValuePut<?, ?> event) {
        if (event.cause().key() instanceof ConsumerGroupKey) {
            registry.onConsumerGroupPut((ValuePut<ConsumerGroupKey, AetherValue>) event);
        }
    }

    @SuppressWarnings("unchecked")
    private void routeRemove(ValueRemove<?, ?> event) {
        if (event.cause().key() instanceof ConsumerGroupKey) {
            registry.onConsumerGroupRemove((ValueRemove<ConsumerGroupKey, ConsumerGroupValue>) event);
        }
        if (event.cause().key() instanceof StreamConfigKey) {
            streamRemoved = Option.some((ValueRemove<StreamConfigKey, StreamConfigValue>) event);
        }
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf buffer) {
                return null;
            }
        };
    }
}
