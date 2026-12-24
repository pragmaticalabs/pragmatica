// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.stream.ConsumerFence;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamConsumerRuntime.IdlePolicy;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.StreamTripwireSupport.PARTITION;
import static org.pragmatica.aether.ember.StreamTripwireSupport.awaitUntil;
import static org.pragmatica.aether.ember.StreamTripwireSupport.engineKey;

/// #4259: an orderly stop of one node of a three-node cluster commits the cursor of its assigned consumer to consensus, so the
/// next assignee resumes behind the last handled event. The final commit settles only while the stopping node still receives
/// consensus messages, i.e. before its router is quiesced. The checkpoint interval is an hour, so the stop's flush is the only
/// thing that can commit the cursor, and the committed value is read on the nodes that stay.
@PortBudget
class EmberStopCommitsConsumerCursorTest {
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long ISR_BUDGET_MS = 90_000L;
    private static final long DELIVERY_BUDGET_MS = 30_000L;
    private static final long SETTLE_BUDGET_MS = 5_000L;
    private static final long EVENTS = 3L;
    private static final String GROUP = "s4259-group";
    private static final String STREAM = "s4259";
    private static final String ENGINE_KEY = engineKey(STREAM);
    private static final StreamCursorCheckpointKey CHECKPOINT = StreamCursorCheckpointKey.streamCursorCheckpointKey(ENGINE_KEY, PARTITION, GROUP);
    private static final ConsumerConfig ONLY_THE_STOP_COMMITS = ConsumerConfig.consumerConfig(GROUP,
                                                                                              16,
                                                                                              ConsumerConfig.ProcessingMode.ORDERED,
                                                                                              ConsumerConfig.ErrorStrategy.RETRY,
                                                                                              3_600_000L,
                                                                                              3,
                                                                                              "s4259-dlq");

    private EmberCluster cluster;
    private Path dataDir;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
        StreamTripwireSupport.deleteTree(dataDir);
    }

    @Test
    @Timeout(420)
    void orderlyStop_ofOneNodeOfThree_commitsTheCursorBehindTheLastHandledEvent() {
        cluster = EmberTestPorts.startedCluster(StreamTripwireSupport.PORTS, this::threeNodes, START_BOUND);
        StreamTripwireSupport.awaitLeader(cluster);

        var stopping = cluster.allNodes().getLast();

        StreamTripwireSupport.createStream(stopping, StreamTripwireSupport.smallRingStream(STREAM, 1, 100_000L, 3_600_000L));
        StreamTripwireSupport.awaitFullIsr(cluster, ENGINE_KEY, ISR_BUDGET_MS);
        for (var event = 0; event < EVENTS; event++) {
            StreamTripwireSupport.publishViaOnceActivated(stopping.managementPort(), STREAM, "e" + event);
        }

        var runtime = StreamTripwireSupport.component(stopping, "streamConsumerRuntime", StreamConsumerRuntime.class);

        attachAssigned(stopping, runtime);
        awaitUntil(() -> runtime.cursorPosition(ENGINE_KEY, PARTITION, GROUP).equals(Option.some(EVENTS)), DELIVERY_BUDGET_MS, "all events are handled");
        assertThat(committedCursor(stopping)).as("control: nothing but the stop commits this cursor").isEqualTo(Option.none());

        var stopped = cluster.killNode(stopping.self().id()).await(STOP_BOUND);

        assertThat(stopped.isSuccess()).as("the orderly stop: %s", stopped).isTrue();

        var survivor = cluster.allNodes().getFirst();

        awaitUntil(() -> committedCursor(survivor).isPresent(), SETTLE_BUDGET_MS, "the stopped node's cursor is committed");
        assertThat(committedCursor(survivor)).as("the committed cursor is the offset behind the last handled event").isEqualTo(Option.some(EVENTS));
        assertThat(runtime.cursorCommitFailureCount()).as("the final commit settled on the stopping node itself").isZero();
    }

    private static Option<Long> committedCursor(AetherNode node) {
        return node.kvStore().getTyped(CHECKPOINT, StreamCursorCheckpointValue.class).map(StreamCursorCheckpointValue::committedOffset);
    }

    /// The admission the declarative consumer manager gives: a committed assignment naming the node, and a subscription fenced under its epoch.
    private static void attachAssigned(AetherNode node, StreamConsumerRuntime runtime) {
        var epoch = node.currentGenerationEpoch().withCounter(1L);
        var clock = StreamTripwireSupport.component(node, "hlcClock", HlcClock.class);
        var assignment = new KVCommand.Put<AetherKey, AetherValue>(AetherKey.ConsumerAssignmentKey.consumerAssignmentKey(ENGINE_KEY, PARTITION, GROUP),
                                                                   ConsumerAssignmentValue.consumerAssignmentValue(node.self(), epoch, 1L, clock.now(), Option.none()));
        var written = node.<Object> apply(List.of(assignment)).await(TimeSpan.timeSpan(30).seconds());

        assertThat(written.isSuccess()).as("assignment committed: %s", written).isTrue();

        var attached = runtime.subscribe(ENGINE_KEY,
                                         PARTITION,
                                         ONLY_THE_STOP_COMMITS,
                                         (_, _, _) -> Promise.unitPromise(),
                                         IdlePolicy.KEEP_UNTIL_UNSUBSCRIBED,
                                         admittedUnder(epoch));

        assertThat(attached.isSuccess()).as("subscribed: %s", attached).isTrue();
    }

    private static ConsumerFence admittedUnder(Epoch epoch) {
        return new ConsumerFence() {
            @Override
            public Epoch epoch() {
                return epoch;
            }

            @Override
            public boolean admitted() {
                return true;
            }
        };
    }

    private EmberCluster threeNodes(int basePort) {
        dataDir = StreamTripwireSupport.newDataDir("s4259-stop-cursor");

        return StreamTripwireSupport.threeNodes(basePort, "s4259", dataDir);
    }
}
