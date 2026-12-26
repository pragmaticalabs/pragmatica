// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.net.tcp.NodeAddress;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


/// The node a configured worker's assembly is built around: it refuses writes, and only its forwarder sends them (C-RHA2-L2 am2, #4810).
class WorkerMemberNodeTest {
    private static final NodeId SELF = new NodeId("worker-1");
    private static final NodeId CORE_1 = new NodeId("core-1");
    private static final NodeId CORE_2 = new NodeId("core-2");

    private record Cmd(String name) implements Command {}

    private final TopologyManager topologyManager = mock(TopologyManager.class);
    private final ClusterNetwork network = mock(ClusterNetwork.class);
    private final LeaderManager leaderManager = mock(LeaderManager.class);
    private WorkerMemberNode<Cmd> node;

    @BeforeEach
    void setUp() {
        when(topologyManager.self()).thenReturn(NodeInfo.nodeInfo(SELF,
                                                                  NodeAddress.nodeAddress("localhost", 4800).unwrap(),
                                                                  Map.of()));
        when(topologyManager.start()).thenReturn(Promise.unitPromise());
        when(topologyManager.stop()).thenReturn(Promise.unitPromise());
        when(network.start()).thenReturn(Promise.unitPromise());
        when(network.stop()).thenReturn(Promise.unitPromise());
        when(network.send(any(), any(), any())).thenAnswer(call -> Promise.success(new WriteOutcome.Sent(call.getArgument(0))));
        when(leaderManager.leader()).thenReturn(Option.none());
        node = WorkerMemberNode.workerMemberNode(WorkerClusterNode.Assembled.assembled(WorkerClusterNode.workerClusterNode(topologyManager,
                                                                                                                           network,
                                                                                                                           leaderManager,
                                                                                                                           Set.of(CORE_1)),
                                                                                       List.of()));
    }

    /// Red when: either write form is forwarded. A refusal reaches no core, so the network is what is checked.
    @Test
    void apply_eitherForm_isRefusedWithoutTouchingTheNetwork() {
        assertThat(failure(node.<String> apply(commands()))).isInstanceOf(WorkerWriteRefused.class);
        assertThat(failure(node.<String> apply(CorrelationId.randomCorrelationId(), commands()))).isInstanceOf(WorkerWriteRefused.class);
        verify(network, never()).send(any(), any(), any());
        verify(network, never()).send(any(), any());
    }

    /// Red when: the refusal is not transient (the management API then answers 500), or stops saying that nothing was applied.
    @Test
    void apply_noLeaderKnown_saysNotAppliedAndIsTransient() {
        var cause = failure(node.<String> apply(commands()));

        assertThat(cause.isTransient()).isTrue();
        assertThat(cause.isTerminal()).isFalse();
        assertThat(cause.message()).startsWith("Not applied").contains("leader").contains("none is known");
    }

    @Test
    void apply_leaderKnown_namesIt() {
        when(leaderManager.leader()).thenReturn(Option.some(CORE_2));
        assertThat(failure(node.<String> apply(commands())).message()).contains(CORE_2.id());
    }

    /// Red when: the worker builds a second forwarder, whose requests the node's own response route could not complete.
    @Test
    void forwarding_isTheOneForwarderThatTheNodeCompletes() {
        var forwarder = node.forwarding(Set.of(CORE_2));

        assertThat(node.forwarding(Set.of())).isSameAs(forwarder);
        var pending = forwarder.<String> apply(commands());

        verify(network).send(eq(CORE_1), any(), any());
        forwarder.onForwardApplyResponse(ForwardApplyResponse.forwardApplyResponse(CORE_1, 1L, List.of("ok")));
        pending.await(timeSpan(10).seconds())
               .onFailure(cause -> fail(cause.message()))
               .onSuccess(results -> assertThat(results).containsExactly("ok"));
    }

    /// Red when: an engine's answer is faked: a worker neither votes nor follows decisions, and says so at every point of its life.
    @Test
    void engineState_isConstantlyAbsent() {
        node.start().await(timeSpan(10).seconds());
        node.setPassiveClientReady(true);
        assertThat(node.isActive()).isFalse();
        assertThat(node.isObserving()).isFalse();
        assertThat(node.isPassiveClientReady()).isTrue();
        node.setPassiveClientReady(false);
        assertThat(node.isPassiveClientReady()).isFalse();
    }

    /// Red when: a request only an engine can carry out succeeds without doing anything (ruling E: refuse, never a no-op).
    @Test
    void engineRequests_areRefusedTyped() {
        assertThat(failure(node.reconfigure(ClusterConfig.clusterConfig(List.of(CORE_1)).unwrap()))).isEqualTo(WorkerNodeError.NO_CONSENSUS_ENGINE);
        assertThat(cause(node.admitActivation())).isEqualTo(WorkerNodeError.NO_CONSENSUS_ENGINE);
    }

    @Test
    void stop_thenStart_movesTheStopFlag() {
        assertThat(node.isEngineStopRequested()).isFalse();
        node.stop().await(timeSpan(10).seconds());
        assertThat(node.isEngineStopRequested()).isTrue();
        node.start().await(timeSpan(10).seconds());
        assertThat(node.isEngineStopRequested()).isFalse();
    }

    /// Red when: a worker starts with a seeded roster (ruling B), or an install does not reach the held roster.
    @Test
    void voterConfiguration_isEmptyUntilACoreReportsOne() {
        assertThat(node.voterConfiguration().isEmpty()).isTrue();
        install(voters(3, CORE_1));
        assertThat(node.voterConfiguration()).isEqualTo(Option.some(voters(3, CORE_1)));
    }

    /// Red when: the history forgets a replaced voter, or is updated after the listener that reads it.
    @Test
    void verifiedVoterHistoryIds_keepsEveryRosterAndIsCurrentInsideAListener() {
        var seen = new ArrayList<Set<NodeId>>();

        node.onVoterConfiguration(_ -> seen.add(node.verifiedVoterHistoryIds()));
        install(voters(1, CORE_1));
        install(voters(2, CORE_2));
        assertThat(seen).containsExactly(Set.of(CORE_1), Set.of(CORE_1, CORE_2));
    }

    @Test
    void completePassiveRestore_firesTheRestoreListeners() {
        var fired = new AtomicInteger();

        node.onStateRestored(fired::incrementAndGet);
        node.completePassiveRestore();
        assertThat(fired).hasValue(1);
    }

    private void install(VoterConfiguration configuration) {
        node.installPassiveVoters(configuration).onFailure(cause -> fail(cause.message()));
    }

    private static VoterConfiguration voters(long epoch, NodeId... members) {
        return VoterConfiguration.voterConfiguration(epoch,
                                                     List.of(members))
                                 .unwrap();
    }

    private static List<Cmd> commands() {
        return List.of(new Cmd("put"));
    }

    private static Cause failure(Promise<?> promise) {
        return cause(promise.await(timeSpan(10).seconds()));
    }

    private static Cause cause(Result<?> result) {
        return switch (result) {
            case Result.Failure<?> failure -> failure.cause();
            case Result.Success<?> success -> fail("expected a failure, got " + success.value());
        };
    }
}
