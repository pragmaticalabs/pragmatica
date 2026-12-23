// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Retry;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// C-RHA2-L2 F: a forward that timed out or was failed by stop reports OUTCOME UNKNOWN, never "not applied", and no retry policy re-sends it.
class ForwardingClusterNodeOutcomeTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId CORE = NodeId.randomNodeId();
    private static final TimeSpan SHORT = timeSpan(50).millis();
    private static final TimeSpan LONG = timeSpan(30).seconds();

    private record Cmd(String name) implements Command {}

    private final CopyOnWriteArrayList<ForwardApplyRequest<?>> sent = new CopyOnWriteArrayList<>();

    /// Red when: the timeout is passed on as [CoreError.Timeout].
    @Test
    void apply_noAnswerWithinTheWait_reportsOutcomeUnknownNamingTheCoreAndTheTimeout() {
        var cause = failure(node(Set.of(CORE), SHORT).apply(commands()));

        assertThat(cause).isInstanceOfSatisfying(ForwardingError.OutcomeUnknown.class, unknown -> {
            assertThat(unknown.core()).isEqualTo(CORE);
            assertThat(unknown.origin()).isInstanceOf(CoreError.Timeout.class);
            assertThat(unknown.message()).contains("unknown", "may have been applied");
        });
    }

    /// Red when: `stop` fails a pending forward with a bare cause, which a caller reads as "not applied".
    @Test
    void stop_withAForwardPending_reportsOutcomeUnknown() {
        var node = node(Set.of(CORE), LONG);
        var pending = node.apply(commands());

        node.stop().await();

        assertThat(failure(pending)).isInstanceOfSatisfying(ForwardingError.OutcomeUnknown.class,
                                                            unknown -> assertThat(unknown.origin()).isEqualTo(ForwardingError.General.NODE_STOPPED));
    }

    /// Red when: `apply` does not re-check the flag, so a forward registered after the sweep waits out its whole timeout.
    @Test
    void apply_afterStop_isRefusedAndNothingIsSent() {
        var node = node(Set.of(CORE), LONG);

        node.stop().await();

        assertThat(failure(node.apply(commands()))).isEqualTo(ForwardingError.General.NODE_STOPPED);
        assertThat(sent).isEmpty();
    }

    /// Red when: `start` leaves the flag set, so a restarted node refuses every write.
    @Test
    void apply_afterRestart_isSentAgain() {
        var node = node(Set.of(CORE), LONG);

        node.stop().await();
        node.start().await();
        node.apply(commands());

        assertThat(sent).hasSize(1);
    }

    @Test
    void apply_noCorePeers_isRefusedAndNothingIsSent() {
        assertThat(failure(node(Set.of(), LONG).apply(commands()))).isEqualTo(ForwardingError.General.NO_CORE_PEERS);
        assertThat(sent).isEmpty();
    }

    @Test
    void onForwardApplyResponse_coreRefusal_isRelayedAsTheCoreWordedIt() {
        var node = node(Set.of(CORE), LONG);
        var pending = node.apply(commands());

        node.onForwardApplyResponse(ForwardApplyResponse.forwardApplyResponse(CORE, sent.getFirst().correlationId(), Causes.cause("refused by core")));

        var cause = failure(pending);
        assertThat(cause.message()).isEqualTo("refused by core");
        assertThat(cause).isNotInstanceOf(ForwardingError.class);
    }

    @Test
    void onForwardApplyResponse_results_completeTheForward() {
        var node = node(Set.of(CORE), LONG);
        var pending = node.<String>apply(commands());

        node.onForwardApplyResponse(ForwardApplyResponse.forwardApplyResponse(CORE, sent.getFirst().correlationId(), List.of("ok")));

        pending.await()
               .onFailure(cause -> fail(cause.message()))
               .onSuccess(results -> assertThat(results).containsExactly("ok"));
    }

    /// The enforcer: [Retry] stops on a terminal cause and on nothing else by default. Red when the unknown outcome is not terminal: the same
    /// commands are then forwarded once per attempt.
    @Test
    void retry_ofAForwardThatTimedOut_sendsTheCommandsOnce() {
        var node = node(Set.of(CORE), SHORT);

        failure(retried(new AtomicInteger(), () -> node.apply(commands())));

        assertThat(sent).hasSize(1);
    }

    @Test
    void retry_ofAForwardFailedByStop_sendsTheCommandsOnce() {
        var attempts = new AtomicInteger();
        var node = node(Set.of(CORE), LONG);
        var outcome = retried(attempts, () -> node.apply(commands()));

        node.stop().await();

        assertThat(failure(outcome)).isInstanceOf(ForwardingError.OutcomeUnknown.class);
        assertThat(attempts).hasValue(1);
    }

    /// Transient is what `RetryOn.TRANSIENT` re-sends and what the HTTP edge answers 503 for; the timeout origin is transient itself.
    @Test
    void outcomeUnknown_ofATransientOrigin_isTerminalAndNotTransient() {
        var timeout = new CoreError.Timeout("waited");
        var unknown = ForwardingError.OutcomeUnknown.outcomeUnknown(CORE, timeout);

        assertThat(timeout.isTransient()).isTrue();
        assertThat(unknown.isTransient()).isFalse();
        assertThat(unknown.isTerminal()).isTrue();
    }

    private static <T> Promise<T> retried(AtomicInteger attempts, Supplier<Promise<T>> operation) {
        return Retry.retry()
                    .attempts(3)
                    .strategy(BackoffStrategy.fixed().interval(timeSpan(1).millis()))
                    .execute(() -> {
                        attempts.incrementAndGet();
                        return operation.get();
                    });
    }

    private static List<Cmd> commands() {
        return List.of(new Cmd("put"));
    }

    private static Cause failure(Promise<?> promise) {
        return switch (promise.await(timeSpan(10).seconds())) {
            case Result.Failure<?> failure -> failure.cause();
            case Result.Success<?> success -> fail("expected a failure, got " + success.value());
        };
    }

    private ForwardingClusterNode<Cmd> node(Set<NodeId> cores, TimeSpan wait) {
        return ForwardingClusterNode.forwardingClusterNode(underlying(), network(), cores, () -> IncarnationTag.NONE, wait);
    }

    private ClusterNetwork network() {
        var network = mock(ClusterNetwork.class);
        when(network.send(any(), any(), any())).thenAnswer(call -> {
            sent.add(call.getArgument(1));
            return Promise.success(new WriteOutcome.Sent(call.getArgument(0)));
        });
        return network;
    }

    @SuppressWarnings("unchecked")
    private static ClusterNode<Cmd> underlying() {
        var underlying = (ClusterNode<Cmd>) mock(ClusterNode.class);
        when(underlying.self()).thenReturn(SELF);
        when(underlying.start()).thenReturn(Promise.unitPromise());
        when(underlying.stop()).thenReturn(Promise.unitPromise());
        when(underlying.submissionIds()).thenReturn(SubmissionIds.submissionIds());
        return underlying;
    }
}
