// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/// #4333: a node between the caller and the engine passes the caller's submission id on, or refuses and submits nothing. A node
/// that submitted under an id of its own would let a retry be applied twice.
class ClusterNodeSubmissionIdTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId FIRST_CORE = NodeId.randomNodeId();
    private static final NodeId SECOND_CORE = NodeId.randomNodeId();
    private static final List<Cmd> COMMANDS = List.of(new Cmd("put"));

    private record Cmd(String name) implements Command {}

    private record Submission(CorrelationId id, List<Cmd> commands) {}

    private final CorrelationId submission = CorrelationId.randomCorrelationId();
    private final ClusterNetwork network = mock(ClusterNetwork.class);
    private ArgumentCaptor<NodeId> targets;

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

    /// Invariant: one submission keeps one id from the caller to the core, also when the retry goes to another core.
    @Test
    void forwardingNode_sendsTheCallersId_andTheRetryReachesAnotherCoreUnderIt() {
        var node = forwardingNode();

        node.<String> apply(submission, COMMANDS);
        node.<String> apply(submission, COMMANDS);

        assertThat(requests()).extracting(ForwardApplyRequest::submissionId).containsExactly(submission, submission);
        assertThat(requests()).extracting(ForwardApplyRequest::commands).containsExactly(COMMANDS, COMMANDS);
        assertThat(requests()).extracting(ForwardApplyRequest::correlationId).as("one answer key per message").doesNotHaveDuplicates();
        assertThat(targets.getAllValues()).containsExactlyInAnyOrder(FIRST_CORE, SECOND_CORE);
    }

    /// Invariant: the id is minted here, once per submission, so equal commands submitted twice are two submissions.
    @Test
    void forwardingNode_mintsAnIdOfItsOwnForEverySubmissionWithoutOne() {
        var node = forwardingNode();

        node.<String> apply(COMMANDS);
        node.<String> apply(COMMANDS);

        assertThat(requests()).extracting(ForwardApplyRequest::submissionId).doesNotContainNull().doesNotHaveDuplicates();
    }

    /// Invariant: the retry is told "already committed, applied" as a typed cause, never as results.
    @Test
    void forwardingNode_givesTheRetryTheTypedCauseOfTheSecondCore() {
        var node = forwardingNode();
        var committed = new ConsensusError.AlreadyCommitted(SECOND_CORE, "batch-1", CommittedOutcome.APPLIED);

        var firstAttempt = node.<String> apply(submission, COMMANDS);
        var retry = node.<String> apply(submission, COMMANDS);

        node.onForwardApplyResponse(ForwardApplyResponse.forwardApplyResponse(SECOND_CORE, requests().getLast().correlationId(), committed));

        assertThat(retry.await()).isEqualTo(committed.result());
        assertThat(firstAttempt.isResolved()).as("the first attempt waits for its own answer").isFalse();
    }

    private ForwardingClusterNode<Cmd> forwardingNode() {
        return ForwardingClusterNode.forwardingClusterNode(new PlainNode(), network, Set.of(FIRST_CORE, SECOND_CORE), () -> IncarnationTag.NONE);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<ForwardApplyRequest<Cmd>> requests() {
        ArgumentCaptor<ForwardApplyRequest> messages = ArgumentCaptor.forClass(ForwardApplyRequest.class);

        targets = ArgumentCaptor.forClass(NodeId.class);
        verify(network, atLeastOnce()).send(targets.capture(), messages.capture(), any(TimeSpan.class));

        return (List) messages.getAllValues();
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
