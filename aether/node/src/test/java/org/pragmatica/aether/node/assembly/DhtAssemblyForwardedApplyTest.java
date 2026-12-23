// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// #4333: a core submits a forwarded write under the id the worker sent and answers with the typed outcome.
class DhtAssemblyForwardedApplyTest {
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId WORKER = new NodeId("worker");
    private static final long ANSWER_KEY = 7L;
    private static final List<KVCommand<AetherKey>> COMMANDS = List.of(new KVCommand.Put<>(ConfigKey.forKey("bid1v"),
                                                                                         ConfigValue.configValue("bid1v", "v")));

    private final CorrelationId submission = CorrelationId.randomCorrelationId();
    private final ClusterNetwork network = mock(ClusterNetwork.class);
    @SuppressWarnings("unchecked")
    private final RabiaNode<KVCommand<AetherKey>> core = mock(RabiaNode.class);
    @SuppressWarnings("unchecked")
    private final KVStore<AetherKey, AetherValue> kvStore = mock(KVStore.class);

    @BeforeEach
    void wireCore() {
        when(core.self()).thenReturn(CORE);
        when(kvStore.incarnationTag()).thenReturn(IncarnationTag.NONE);
        when(core.network()).thenReturn(network);
        when(core.<Object> apply(anyList())).thenReturn(Promise.success(List.of("under another id")));
    }

    /// Invariant: a core never mints an id for a forwarded submit.
    @Test
    void forwardedSubmit_isSubmittedUnderTheCallersId() {
        when(core.<Object> apply(any(CorrelationId.class), anyList())).thenReturn(Promise.success(List.of("applied")));

        assertThat(answerOfTheCore()).isEqualTo(Result.success(List.of("applied")));
        verify(core).apply(eq(submission), eq(COMMANDS));
        verify(core, never()).apply(anyList());
    }

    /// Invariant: the worker learns that its submission is already committed and applied, not a text about it.
    @Test
    void committedSubmission_isAnsweredWithTheTypedOutcome() {
        var committed = new ConsensusError.AlreadyCommitted(CORE, "batch-1", CommittedOutcome.APPLIED);

        when(core.<Object> apply(any(CorrelationId.class), anyList())).thenReturn(committed.promise());

        assertThat(answerOfTheCore()).isEqualTo(committed.result());
    }

    private Result<?> answerOfTheCore() {
        var response = ArgumentCaptor.forClass(ForwardApplyResponse.class);

        DhtAssembly.handleForwardApplyRequest(ForwardApplyRequest.forwardApplyRequest(WORKER, ANSWER_KEY, submission, IncarnationTag.NONE, COMMANDS), core, kvStore);
        verify(network, timeout(10_000)).send(eq(WORKER), response.capture());
        assertThat(response.getValue().correlationId()).isEqualTo(ANSWER_KEY);

        return response.getValue().answer();
    }
}
