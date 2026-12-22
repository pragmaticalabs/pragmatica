// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/// #4333: a node between the caller and the engine passes the caller's submission id on, or refuses and submits nothing. A node
/// that submitted under an id of its own would let a retry be applied twice.
class ClusterNodeSubmissionIdTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final List<Cmd> COMMANDS = List.of(new Cmd("put"));

    private record Cmd(String name) implements Command {}

    private record Submission(CorrelationId id, List<Cmd> commands) {}

    private final CorrelationId submission = CorrelationId.randomCorrelationId();

    /// Invariant: one submission id takes at most one slot's effect, so the switch hands on the caller's own id.
    @Test
    void switchableNode_passesTheSubmissionIdOn() {
        var delegate = new CarryingNode();
        var node = SwitchableClusterNode.switchableClusterNode(delegate);

        var answer = node.<String> apply(submission, COMMANDS).await();

        assertThat(answer.unwrap()).containsExactly("carried");
        assertThat(delegate.carried).containsExactly(new Submission(submission, COMMANDS));
        assertThat(delegate.withoutId).as("never submitted under another id").isEmpty();
    }

    /// Invariant: a node type that cannot carry the id submits nothing.
    @Test
    void nodeWithoutSupport_refusesTheSubmissionId_andSubmitsNothing() {
        var node = new PlainNode();

        var answer = node.<String> apply(submission, COMMANDS).await();

        assertThat(answer).isEqualTo(new ConsensusError.SubmissionIdUnsupported(PlainNode.class.getName()).result());
        assertThat(node.withoutId).isEmpty();
    }

    /// Invariant: the worker's forwarder cannot carry the id yet, so it neither sends nor submits anything.
    @Test
    void forwardingNode_refusesTheSubmissionId_andSendsNothing() {
        var underlying = new CarryingNode();
        var network = mock(ClusterNetwork.class);
        var node = ForwardingClusterNode.forwardingClusterNode(underlying, network, Set.of(NodeId.randomNodeId()));

        var answer = node.<String> apply(submission, COMMANDS).await();

        assertThat(answer).isEqualTo(new ConsensusError.SubmissionIdUnsupported(ForwardingClusterNode.class.getName()).result());
        verifyNoInteractions(network);
        assertThat(underlying.carried).isEmpty();
        assertThat(underlying.withoutId).isEmpty();
    }

    /// Implements only the submission without an id: the two-argument one is the interface's default.
    private static class PlainNode implements ClusterNode<Cmd> {
        final List<List<Cmd>> withoutId = new CopyOnWriteArrayList<>();

        @Override
        public NodeId self() {
            return SELF;
        }

        @Override
        public TopologyManager topologyManager() {
            return mock(TopologyManager.class);
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public <R> Promise<List<R>> apply(List<Cmd> commands) {
            withoutId.add(commands);

            return Promise.success(List.of());
        }
    }

    private static final class CarryingNode extends PlainNode {
        private final List<Submission> carried = new CopyOnWriteArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <R> Promise<List<R>> apply(CorrelationId submissionId, List<Cmd> commands) {
            carried.add(new Submission(submissionId, commands));

            return Promise.success(List.of((R) "carried"));
        }
    }
}
