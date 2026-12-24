// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;

import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4229: a second `stop()` on a node whose stop is in flight (or complete) joins that stop's completion. Before the fix it
/// re-ran the stop sequence and waited on the shared-scope and backup-flush bounds (10 s each), so a teardown that stops a node
/// the abort path already stopped timed out. The pin is the TIME the second call takes after the first has completed, and that
/// both calls return the same result.
class AetherNodeStopJoinTest {
    private static final long JOIN_BOUND_NANOS = 1_000_000_000L;

    @TempDir
    Path tempDir;

    private AetherNode node;

    @AfterEach
    void tearDown() {
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_secondCallBackToBack_joinsTheStopInFlight() {
        bootAndStart();

        var first = node.stop();
        var second = node.stop();
        var firstResult = first.await(timeSpan(60).seconds());
        var firstDoneAt = System.nanoTime();
        var secondResult = second.await(timeSpan(60).seconds());
        var secondExtraNanos = System.nanoTime() - firstDoneAt;

        assertThat(firstResult.isSuccess()).as("control: the first stop succeeds").isTrue();
        assertThat(secondResult).as("the second stop returns the first stop's result").isEqualTo(firstResult);
        assertThat(secondExtraNanos).as("the second stop completes within 1 s of the first, took %d ms",
                                        secondExtraNanos / 1_000_000L)
                                    .isLessThanOrEqualTo(JOIN_BOUND_NANOS);
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_afterCompletion_returnsAtOnceWithTheSameResult() {
        bootAndStart();

        var firstResult = node.stop().await(timeSpan(60).seconds());
        var startedAt = System.nanoTime();
        var again = node.stop();
        var againResult = again.await(timeSpan(60).seconds());
        var againNanos = System.nanoTime() - startedAt;

        assertThat(firstResult.isSuccess()).as("control: the first stop succeeds").isTrue();
        assertThat(againResult).as("a stop after completion returns the completed stop's result").isEqualTo(firstResult);
        assertThat(againNanos).as("a stop after completion returns at once, took %d ms", againNanos / 1_000_000L)
                              .isLessThanOrEqualTo(JOIN_BOUND_NANOS);
    }

    /// P1(ii), #4216: a stopped node is never restarted. `start()` on a node whose stop was claimed fails with a cause naming
    /// the node, before any side effect (the start path is not entered).
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void start_afterStop_failsNamingTheNode() {
        bootAndStart();

        assertThat(node.stop().await(timeSpan(60).seconds()).isSuccess()).as("control: the stop succeeds").isTrue();

        var restart = node.start().await(timeSpan(30).seconds());

        assertThat(restart.isFailure()).as("a stopped node is never restarted: start() after stop() fails").isTrue();
        restart.onFailure(cause -> assertThat(cause.message()).as("the cause names the node").contains(node.self().id()));
    }

    private void bootAndStart() {
        node = AetherNode.aetherNode(AetherNodeContentStorageWarnBootTest.minimalConfig(Option.none(),
                                                                                        Option.none(),
                                                                                        ConfigurationProvider.builder().build(),
                                                                                        tempDir),
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(timeSpan(30).seconds()).onFailure(cause -> fail("start must succeed: " + cause.message()));
    }
}
