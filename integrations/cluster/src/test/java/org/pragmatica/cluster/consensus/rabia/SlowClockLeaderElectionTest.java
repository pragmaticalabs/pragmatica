// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster.StringKey;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.TransportObservation.PeerJoined;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.topology.TransportObservation.ObservationSource.QUIC;
import static org.pragmatica.consensus.topology.TransportObservation.peerJoined;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: a node whose clock is an hour behind took the last leader record from a snapshot, so it never received that record's stamp. Its
/// first leader proposal is refused as stale; the refusal raises its mint floor and counts as a failed proposal, so the next one elects.
class SlowClockLeaderElectionTest {
    private static final long HOUR_MILLIS = 3_600_000L;
    private static final long FORMER_VIEW = 0L;
    /// The election starts after its grace periods.
    private static final Duration FIRST_PROPOSAL = Duration.ofSeconds(30);
    /// Below the proposal timeout of 10 s: a refusal taken for success is retried only after that timeout.
    private static final Duration RETRY = Duration.ofSeconds(8);

    private final List<Cause> failedProposals = new CopyOnWriteArrayList<>();
    private NodeId slow;
    private TestCluster cluster;
    private LeaderManager leaderManager;
    private long observation;

    @BeforeEach
    void setUp() {
        cluster = new TestCluster(3);
        slow = cluster.ids().getFirst();
        cluster.awaitStart();
        cluster.submitAndWait(cluster.ids().getLast(), leaderPut(cluster.ids().getLast(), FORMER_VIEW));
        restartWithASlowClock();
        leaderManager = electingOn(slow);
    }

    @AfterEach
    void tearDown() {
        leaderManager.stop();
        Promise.allOf(cluster.engines().values().stream().map(RabiaEngine::stop).toList()).await(timeSpan(10).seconds());
    }

    @Test
    void triggerElection_onANodeThatNeverReceivedTheLastLeaderStamp_electsAfterOneRefusal() {
        leaderManager.triggerElection();

        await("the first proposal is refused").atMost(FIRST_PROPOSAL).until(() -> !failedProposals.isEmpty());
        assertThat(failedProposals.getFirst()).isInstanceOf(StaleSubmission.class);

        await("the next proposal elects").atMost(RETRY).until(() -> leaderManager.leader().equals(Option.some(slow)));
        assertThat(failedProposals).as("one refusal is enough").hasSize(1);
    }

    /// The node returns with an empty store and takes the leader record from the others' snapshot.
    private void restartWithASlowClock() {
        cluster.awaitAppliedEverywhere(LeaderKey.INSTANCE);
        cluster.disconnect(slow);
        cluster.engines().get(slow).stop().await(timeSpan(10).seconds());
        cluster.addNewNode(slow, SubmissionIds.submissionIds(() -> System.currentTimeMillis() - HOUR_MILLIS));
        cluster.awaitNode(slow);
        assertThat(((Map<?, ?>) cluster.stores().get(slow).snapshot()).get(LeaderKey.INSTANCE)).as("the record came with the snapshot")
                                                                                              .isEqualTo(LeaderValue.leaderValue(cluster.ids().getLast(), FORMER_VIEW));
    }

    private LeaderManager electingOn(NodeId node) {
        var router = MessageRouter.mutable();
        var manager = LeaderManager.leaderManager(node, router, this::propose, cluster.ids());

        router.addRoute(PeerJoined.class, manager::peerJoined);
        router.addRoute(ClusterStateNotification.class, manager::watchClusterState);
        cluster.routers().get(node).addRoute(ValuePut.class, (ValuePut<?, ?> put) -> reportLeader(manager, put));
        cluster.ids().forEach(id -> router.route(peerJoined(id, cluster.ids(), QUIC, ++observation)));
        router.route(ClusterStateNotification.active());

        return manager;
    }

    /// The former leader is gone, so its record is not reported: the replay of the snapshot may still be on its way when the manager starts,
    /// and a manager that sees that record follows it instead of electing.
    private static void reportLeader(LeaderManager manager, ValuePut<?, ?> put) {
        if (put.cause().value() instanceof LeaderValue leader && leader.viewSequence() > FORMER_VIEW) {
            manager.onLeaderCommitted(leader.leader(), leader.viewSequence());
        }
    }

    /// What the node's own proposal handler does: the leader record is one submission, and its failure is the proposal's.
    private Promise<Unit> propose(NodeId candidate, long viewSequence) {
        return cluster.engines()
                      .get(slow)
                      .apply(List.of(leaderPut(candidate, viewSequence)))
                      .onFailure(failedProposals::add)
                      .mapToUnit();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static KVCommand<StringKey> leaderPut(NodeId leader, long viewSequence) {
        return (KVCommand) new KVCommand.Put<>(LeaderKey.INSTANCE, LeaderValue.leaderValue(leader, viewSequence));
    }
}
