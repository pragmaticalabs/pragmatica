// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.LogLevelKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4810: a worker has no consensus engine, and the log level is the one cluster-state write that a worker's management API still takes.
/// It is forwarded to a core, committed there, and reaches every node. Mutation: hand `LogLevelRegistry` the worker's own node
/// (`AetherNode`, the `logLevelWriter` input), which refuses the write.
@PortBudget
class EmberWorkerLogLevelForwardTest {
    private static final int CORES = 3;
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                                EmberTestPorts.POOL_LAST,
                                                                                EmberTestPorts.POOL_STEP,
                                                                                SLOTS,
                                                                                MGMT_OFFSET,
                                                                                APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final String LOGGER = "org.example.forwarded";
    private static final String LEVEL = "DEBUG";

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop()
                   .await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(600)
    void logLevelSetOnAWorker_isCommittedOnEveryCore() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(CORES,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "wll"),
                                                START_BOUND);
        var cores = cluster.allNodes();
        var added = cluster.addWorkerNode()
                           .await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts: " + added)
                                     .isTrue();
        var worker = cluster.getNode(added.unwrap()
                                          .id())
                            .unwrap();

        awaitTrue("the worker becomes ready", worker::isReady);
        var written = worker.logLevelRegistry()
                            .setLevel(LOGGER, LEVEL)
                            .await(START_BOUND);

        assertThat(written.isSuccess()).as("the forwarded write: " + written)
                                       .isTrue();
        assertThat(cores).hasSize(CORES);
        awaitTrue("every core holds the level that the worker set",
                  () -> cores.stream()
                             .allMatch(core -> LEVEL.equals(storedLevel(core))));
    }

    private static String storedLevel(AetherNode node) {
        return node.kvStore()
                   .getTyped(LogLevelKey.forLogger(LOGGER), LogLevelValue.class)
                   .map(LogLevelValue::level)
                   .or("");
    }

    private static void awaitTrue(String what, BooleanSupplier condition) {
        pollUntil(condition::getAsBoolean, Boolean::booleanValue, Duration.ofSeconds(120), Duration.ofMillis(250)).assertMet(what);
    }
}
