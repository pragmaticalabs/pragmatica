// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;

/// #4333 through the production entry point: 3 cores and a real worker, whose `apply` is forwarded to the cores in turn.
///
/// Invariant: one submission id keeps one value from the worker to every core's ledger. The worker commits a write, commits
/// a later write to the same key, and then repeats the first submission. Every core that gets the repeat answers "already
/// committed, applied" as a typed cause, and the later write stands.
@PortBudget
class EmberWorkerSubmissionRetryTest {
    private static final int CORES = 3;
    private static final int SLOTS = CORES + 3;
    private static final int MGMT_OFFSET = 10;
    private static final int APP_OFFSET = 20;
    /// Requests go to the cores in turn, and the worker's own writes take turns too: several repeats reach more than one core.
    private static final int REPEATS = 2 * CORES;
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long READY_BOUND_MS = 120_000L;
    private static final ConfigKey KEY = ConfigKey.forKey("worker-submission-retry");

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        Option.option(cluster).onPresent(started -> started.stop().await(STOP_BOUND));
    }

    @Test
    @Timeout(420)
    void repeatedSubmission_afterItsCommit_isAnsweredTypedByEveryCore_andTheLaterWriteStands() throws InterruptedException {
        cluster = EmberTestPorts.startedCluster(new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                          EmberTestPorts.POOL_LAST,
                                                                          EmberTestPorts.POOL_STEP,
                                                                          SLOTS,
                                                                          MGMT_OFFSET,
                                                                          APP_OFFSET),
                                                base -> emberCluster(CORES, base, base + MGMT_OFFSET, base + APP_OFFSET, "wsr"),
                                                START_BOUND);
        awaitCondition("a leader is elected", () -> cluster.currentLeader().isPresent());
        var worker = directedWorker();
        var submission = CorrelationId.randomCorrelationId();
        var first = put("first");

        assertThat(worker.<Object> apply(submission, first).await(START_BOUND).isSuccess()).as("the first write").isTrue();
        assertThat(worker.<Object> apply(put("later")).await(START_BOUND).isSuccess()).as("the later write").isTrue();
        awaitCondition("every node applied the later write", () -> cluster.allNodes().stream().allMatch(node -> holds(node, "later")));

        var answeredBy = repeat(worker, submission, first);

        assertThat(answeredBy).as("cores that answered the repeats").hasSizeGreaterThan(1);
        assertThat(worker.<Object> apply(put("last")).await(START_BOUND).isSuccess()).as("CONTROL: the worker still writes").isTrue();
        awaitCondition("every node applied the last write", () -> cluster.allNodes().stream().allMatch(node -> holds(node, "last")));
    }

    private Set<NodeId> repeat(AetherNode worker, CorrelationId submission, List<KVCommand<AetherKey>> commands) {
        var answeredBy = new HashSet<NodeId>();

        for (int attempt = 0; attempt < REPEATS; attempt++) {
            var answer = worker.<Object> apply(submission, commands)
                               .await(START_BOUND)
                               .fold(cause -> cause, results -> unexpected(results));

            assertThat(ConsensusError.confirmsApplied(answer)).as("repeat %d: %s", attempt, answer.message()).isTrue();
            answeredBy.add(((ConsensusError.AlreadyCommitted) answer).nodeId());
            assertThat(cluster.allNodes()).as("repeat %d: the later write stands", attempt).allMatch(node -> holds(node, "later"));
        }

        return answeredBy;
    }

    private static Cause unexpected(List<Object> results) {
        return Causes.cause("answered with results " + results);
    }

    private AetherNode directedWorker() throws InterruptedException {
        var added = cluster.addWorkerNode().await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts").isTrue();
        var workerId = added.unwrap();
        var directive = new ActivationDirectiveKey(workerId);

        awaitCondition("worker " + workerId.id() + " is ready and directed",
                       () -> cluster.getNode(workerId.id())
                                    .filter(AetherNode::isReady)
                                    .filter(node -> node.kvStore().getTyped(directive, ActivationDirectiveValue.class).isPresent())
                                    .isPresent());

        return cluster.getNode(workerId.id()).unwrap();
    }

    private static List<KVCommand<AetherKey>> put(String value) {
        return List.of(new KVCommand.Put<>(KEY, ConfigValue.configValue(KEY.key(), value)));
    }

    private static boolean holds(AetherNode node, String value) {
        return node.kvStore()
                   .getTyped(KEY, ConfigValue.class)
                   .filter(held -> held.value().equals(value))
                   .isPresent();
    }

    private static void awaitCondition(String what, BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + READY_BOUND_MS * 1_000_000L;

        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("%s within %d ms", what, READY_BOUND_MS).isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
