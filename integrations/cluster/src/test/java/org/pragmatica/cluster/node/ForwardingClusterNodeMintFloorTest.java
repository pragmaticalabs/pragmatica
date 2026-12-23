// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Promise;
import org.pragmatica.utility.ULID;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: the refusal of a forwarded submission raises the forwarding node's mint floor before its caller sees the refusal.
class ForwardingClusterNodeMintFloorTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId CORE = NodeId.randomNodeId();
    private static final long BEHIND = 1_000L;
    private static final ULID REFUSING = ULID.ulidAbove(ULID.NIL, 5_000_000L);

    private record Cmd(String name) implements Command {}

    private record Key(String name) implements StructuredKey {}

    private final CopyOnWriteArrayList<ForwardApplyRequest<?>> sent = new CopyOnWriteArrayList<>();

    @Test
    void onForwardApplyResponse_refusal_nextSubmissionIsAboveTheRefusingStampWhenTheCallerIsTold() {
        var node = node();
        var mintedByCaller = node.apply(List.of(new Cmd("a")))
                                 .map(_ -> ULID.NIL)
                                 .recover(_ -> node.submissionIds().next().stamp().unwrap());

        assertThat(sent.getFirst().submissionId().stamp().unwrap()).isLessThan(REFUSING);
        node.onForwardApplyResponse(ForwardApplyResponse.forwardApplyResponse(CORE,
                                                                             sent.getFirst().correlationId(),
                                                                             StaleSubmission.staleSubmission(new Key("k"), REFUSING, 7L)));

        assertThat(mintedByCaller.await(timeSpan(10).seconds()).unwrap()).isGreaterThan(REFUSING);
        node.apply(List.of(new Cmd("b")));
        assertThat(sent.getLast().submissionId().stamp().unwrap()).isGreaterThan(REFUSING);
    }

    @SuppressWarnings("unchecked")
    private ForwardingClusterNode<Cmd> node() {
        var network = mock(ClusterNetwork.class);
        ClusterNode<Cmd> underlying = mock(ClusterNode.class);

        when(underlying.self()).thenReturn(SELF);
        when(underlying.submissionIds()).thenReturn(SubmissionIds.submissionIds(() -> BEHIND));
        when(network.send(any(), any(), any())).thenAnswer(call -> {
            sent.add(call.getArgument(1));
            return Promise.success(new WriteOutcome.Sent(call.getArgument(0)));
        });

        return ForwardingClusterNode.forwardingClusterNode(underlying, network, Set.of(CORE), timeSpan(30).seconds());
    }
}
