// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #3330: a worker's halt on the removal of its own directive is decided from the delivered change alone. Over real
/// consensus (3 cores) a live, directed worker has its directive removed in one transaction and a directive for ANOTHER
/// community created for it in the very next one; the worker halts through the local drain (`AetherNode.EXIT_DRAINED`).
/// One run, as proof that committed KV changes reach the worker's halt. Which way they arrive depends on apply timing:
/// each arrival order of the decision is pinned by the node module's `OwnDirectiveRetirementTest` and
/// `OwnDirectiveWiringTest`, among them `ownDirectiveRemove_storeAlreadyHoldsALaterDirective_stillHalts`.
@PortBudget
class EmberOwnDirectiveRemovalThenCreationTest {
    private static final int CORES = 3;
    private static final int SLOTS = CORES + 5;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long HALT_BOUND_MS = 60_000L;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        Option.option(cluster).onPresent(started -> started.stop()
                                                           .await(STOP_BOUND));
    }

    @Test
    @Timeout(1800)
    void removalThenCreationInAnotherCommunity_workerHalts() {
        cluster = EmberTestPorts.startedCluster(new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                         EmberTestPorts.POOL_LAST,
                                                                         EmberTestPorts.POOL_STEP,
                                                                         SLOTS,
                                                                         MGMT_OFFSET,
                                                                         APP_OFFSET),
                                                basePort -> emberCluster(CORES,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_OFFSET,
                                                                         "odr"),
                                                START_BOUND);
        awaitCondition("a leader is elected",
                       120_000L,
                       () -> cluster.currentLeader()
                                    .isPresent());
        removeThenCreateAndAwaitHalt();
    }

    private void removeThenCreateAndAwaitHalt() {
        var workerId = admitDirectedWorker();
        var key = new AetherKey.ActivationDirectiveKey(workerId);
        var prior = leader().kvStore().getTyped(key, AetherValue.ActivationDirectiveValue.class).unwrap();
        var community = leader().kvStore()
                              .getTyped(new AetherKey.CommunityKey(prior.communityId()),
                                        AetherValue.CommunityValue.class)
                              .unwrap();
        var movedTo = new AetherKey.CommunityKey("odr-moved");
        var moved = new AetherValue.ActivationDirectiveValue(prior.role(), movedTo.communityId(), "");

        assertThat(failureOf(List.of(new KVCommand.Mutation<>(key,
                                                              Option.some(prior),
                                                              Option.none())))).as("the removal is committed")
                  .isEmpty();
        assertThat(failureOf(List.of(new KVCommand.Mutation<>(movedTo,
                                                              Option.none(),
                                                              Option.some(community)),
                                     new KVCommand.Mutation<>(key,
                                                              Option.none(),
                                                              Option.some(moved))))).as("the creation in another community is committed right after")
                  .isEmpty();
        awaitCondition("worker " + workerId.id() + " halts",
                       HALT_BOUND_MS,
                       () -> cluster.exitCodeOf(workerId.id())
                                    .isPresent());
        assertThat(cluster.exitCodeOf(workerId.id())).as("the worker halts through the local drain")
                  .isEqualTo(Option.some(AetherNode.EXIT_DRAINED));
    }

    private NodeId admitDirectedWorker() {
        var added = cluster.addWorkerNode().await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts").isTrue();
        var workerId = added.unwrap();
        var key = new AetherKey.ActivationDirectiveKey(workerId);

        awaitCondition("worker " + workerId.id() + " is ready and directed",
                       120_000L,
                       () -> cluster.getNode(workerId.id())
                                    .filter(AetherNode::isReady)
                                    .filter(node -> node.kvStore()
                                                        .getTyped(key, AetherValue.ActivationDirectiveValue.class)
                                                        .isPresent())
                                    .isPresent());

        return workerId;
    }

    /// Empty when the transaction was accepted; otherwise what the cluster answered, so a failure names its class:
    /// refused (with the kind, the key it names and that key's committed value on the submitting node), or no result
    /// carrying the transaction id (with every result received), each with the leader at submission and afterwards.
    private String failureOf(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        var node = leader();
        var submittedTo = node.self().id();
        var transactionId = UUID.randomUUID().toString();
        var authority = node.kvStore().getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(mutations.getFirst().key(),
                                                                              transactionId,
                                                                              authority,
                                                                              List.of(),
                                                                              mutations);
        var results = node.<Object> apply(List.of(command)).await(START_BOUND).unwrap();
        var own = results.stream()
                         .filter(KVCommand.TransactionResult.class::isInstance)
                         .map(KVCommand.TransactionResult.class::cast)
                         .filter(result -> result.transactionId()
                                                 .equals(transactionId))
                         .findFirst();

        return own.map(result -> result.accepted()
                                 ? ""
                                 : refusalDescription(node, result, submittedTo, authority))
                  .orElseGet(() -> "no result for transaction " + transactionId
                                  + " submitted to " + submittedTo
                                  + " under " + authority
                                  + " (leader now " + cluster.currentLeader()
                                  + "); results=" + results);
    }

    private String refusalDescription(AetherNode node,
                                      KVCommand.TransactionResult result,
                                      String submittedTo,
                                      LeaderValue authority) {
        var refusal = result.refusal();

        return "transaction " + result.transactionId()
             + " refused: " + refusal
             + "; submitted to " + submittedTo
             + " under " + authority
             + ", committed on that node now " + node.kvStore()
                                                     .getTyped(LeaderKey.INSTANCE, LeaderValue.class)
             + " (leader now " + cluster.currentLeader()
             + ")"
             + "; refused key now: " + refusedKeyNow(node, refusal);
    }

    private static String refusedKeyNow(AetherNode node, Option<KVCommand.Refusal> refusal) {
        return refusal.flatMap(KVCommand.Refusal::key)
                      .map(key -> key + " -> " + node.kvStore()
                                                     .get((AetherKey) key))
                      .or("none named");
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .unwrap();
    }

    private static void awaitCondition(String what, long boundMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + boundMs;

        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis() <= deadline).as("timed out waiting: %s", what).isTrue();
            sleep(250);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
