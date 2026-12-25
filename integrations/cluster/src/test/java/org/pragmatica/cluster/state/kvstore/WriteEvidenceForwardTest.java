// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.node.ForwardingClusterNode;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.Server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// #3885 M1, Ftransit: a worker's write goes through [ForwardingClusterNode]; when the forward fails AFTER the core may have applied the
/// write, [WriteEvidence] is `Unknown` (the caller concludes only "retry"), never `Accepted` or `Refused`. The 30 s forward timeout is not
/// waited: the same promise is failed by the paths that settle it earlier, `stop()` (the transit is cut), an error response, and a response
/// with no results (mutant M5: an empty result list maps to Accepted). A retry is a new write with its own id and settles from its own reply
/// only; the late answer of the first request, matched by no pending correlation, settles nothing.
class WriteEvidenceForwardTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId CORE = NodeId.randomNodeId();
    private static final Key K = new Key("cursor");

    private record Key(String id) implements StructuredKey {}

    private final List<ForwardApplyRequest<?>> sent = new CopyOnWriteArrayList<>();
    private final ForwardingClusterNode<KVCommand<StructuredKey>> node = forwarding();

    @SuppressWarnings("unchecked")
    private ForwardingClusterNode<KVCommand<StructuredKey>> forwarding() {
        ClusterNode<KVCommand<StructuredKey>> underlying = mock(ClusterNode.class);

        when(underlying.self()).thenReturn(SELF);
        when(underlying.start()).thenReturn(Promise.unitPromise());
        when(underlying.stop()).thenReturn(Promise.unitPromise());
        when(underlying.submissionIds()).thenReturn(SubmissionIds.submissionIds());

        return ForwardingClusterNode.forwardingClusterNode(underlying, recording(), Set.of(CORE), () -> IncarnationTag.NONE);
    }

    private static FencedWrite<StructuredKey, Object> write() {
        return FencedWrite.fencedWrite(List.of(new Put<StructuredKey, Object>(K, "v")));
    }

    private long correlationOfRequest(int index) {
        return sent.get(index).correlationId();
    }

    private void reply(long correlation, List<?> results, Option<String> error) {
        node.onForwardApplyResponse(error.fold(() -> ForwardApplyResponse.forwardApplyResponse(CORE, correlation, new ArrayList<Object>(results)),
                                               message -> ForwardApplyResponse.forwardApplyResponse(CORE, correlation, Causes.cause(message))));
    }

    /// Cuts every pending forward and leaves a node that forwards again: a stopped one refuses new writes instead of sending them.
    private void cutInTransit() {
        node.stop().await();
        node.start().await();
    }

    @Test
    void aForwardCutInTransit_isUnknown_neverAcceptedOrRefused() {
        var pending = WriteEvidence.submit(node, write());

        assertThat(pending.isResolved()).as("the forward is in flight").isFalse();

        node.stop();

        assertThat(pending.await().unwrap()).isInstanceOf(WriteEvidence.Unknown.class);
    }

    @Test
    void aForwardAnsweredWithAnError_isUnknown() {
        var pending = WriteEvidence.submit(node, write());

        reply(correlationOfRequest(0), List.of(), Option.some("core apply failed"));

        assertThat(pending.await().unwrap()).isInstanceOf(WriteEvidence.Unknown.class);
    }

    /// Mutant M5: a forwarded response with empty results maps to Accepted.
    @Test
    void aForwardAnsweredWithNoResults_isUnknown_failClosed() {
        var pending = WriteEvidence.submit(node, write());

        reply(correlationOfRequest(0), List.of(), Option.none());

        assertThat(pending.await().unwrap()).isInstanceOf(WriteEvidence.Unknown.class);
    }

    @Test
    void aForwardAnsweredWithAnotherWritersResult_isUnknown() {
        var pending = WriteEvidence.submit(node, write());

        reply(correlationOfRequest(0), List.of(TransactionResult.transactionResult("another-writer", Option.none())), Option.none());

        assertThat(pending.await().unwrap()).isInstanceOf(WriteEvidence.Unknown.class);
    }

    @Test
    void theRetryAfterAnUnknownForward_isANewWriteSettledByItsOwnReply() {
        var first = write();
        var firstPending = WriteEvidence.submit(node, first);

        cutInTransit();

        var retry = FencedWrite.fencedWrite(first.puts());
        var retryPending = WriteEvidence.submit(node, retry);

        assertThat(retry.transactionId()).as("a retry is a new write").isNotEqualTo(first.transactionId());
        assertThat(firstPending.await().unwrap()).isInstanceOf(WriteEvidence.Unknown.class);
        assertThat(retryPending.isResolved()).as("the retry waits for its own reply").isFalse();

        reply(correlationOfRequest(1), List.of(TransactionResult.transactionResult(retry.transactionId(), Option.none())), Option.none());

        assertThat(retryPending.await().unwrap()).isInstanceOf(WriteEvidence.Accepted.class);
    }

    /// The late reply of the first request (the core applied it after all) matches no pending correlation: it settles neither request.
    @Test
    void theLateReplyOfTheFirstRequest_settlesNeitherTheFirstNorTheRetry() {
        var first = write();
        var firstPending = WriteEvidence.submit(node, first);
        var firstCorrelation = correlationOfRequest(0);

        cutInTransit();

        var retry = FencedWrite.fencedWrite(first.puts());
        var retryPending = WriteEvidence.submit(node, retry);

        reply(firstCorrelation, List.of(TransactionResult.transactionResult(first.transactionId(), Option.none())), Option.none());

        assertThat(firstPending.await().unwrap()).isInstanceOf(WriteEvidence.Unknown.class);
        assertThat(retryPending.isResolved()).as("the late reply is not the retry's evidence").isFalse();
    }

    private ClusterNetwork recording() {
        return new ClusterNetwork() {
            @Override
            public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
                return record(nodeId, message);
            }

            @Override
            public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
                return record(nodeId, message);
            }

            @Override public <M extends ProtocolMessage> Unit broadcast(M message) {return Unit.unit();}
            @Override public void connect(NetworkServiceMessage.ConnectNode connectNode) {}
            @Override public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}
            @Override public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}
            @Override public void handleSend(NetworkServiceMessage.Send send) {}
            @Override public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}
            @Override public Promise<Unit> start() {return Promise.unitPromise();}
            @Override public Promise<Unit> stop() {return Promise.unitPromise();}
            @Override public int connectedNodeCount() {return 0;}
            @Override public Set<NodeId> connectedPeers() {return Set.of();}
            @Override public Option<Server> server() {return Option.none();}
        };
    }

    private Promise<WriteOutcome> record(NodeId nodeId, ProtocolMessage message) {
        sent.add((ForwardApplyRequest<?>) message);

        return Promise.success(new WriteOutcome.Sent(nodeId));
    }
}
