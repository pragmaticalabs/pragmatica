// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue;
import org.pragmatica.lang.Contract;

import io.micrometer.core.instrument.Counter;


/// A timeline of the deployment FSM's transaction counters, for a red run to carry its own picture (#4053).
///
/// The E-01 budget assertions read `aether_deployment_fsm_submissions_total{fsm=cluster,outcome=submitted}` and `applies_total{fsm=cluster}`
/// summed over every node since the cluster started: counters carry no time and no node. A red run therefore says only that the sum is off,
/// never which transaction (kind, round, node, when) was extra. This class polls every node's counters at a fixed period and records each
/// increase as a row: milliseconds since the ledger started, node, the metric, its `kind` and `outcome` tags, the increase, and the node's
/// total after it. Marks (deploy sent, SUCCEEDED seen, stable) are rows too, so a row's place against the deploy window is readable.
/// A counter that increases twice between two polls is one row with the combined increase; the period (25 ms) is far finer than a round.
///
/// The WARNINGS kind tag cannot name a warning, so every poll also reads each node's `FsmWarningKey` rows and records each new
/// (key, revision) once, open or closed, with the node that first showed it. Keys are kept as they appear: a warning the run opens and
/// closes, or whose row is later removed, still names itself in [#warningKeys] and [#render].
///
/// Instrumentation only: it reads meters and KV rows and never touches the cluster. Start it once the nodes are running (the first poll records the totals so far).
final class Fsm2TxLedger implements AutoCloseable {
    private static final long PERIOD_MS = 25;

    private static final List<String> METRICS = List.of("aether_deployment_fsm_submissions_total",
                                                        "aether_deployment_fsm_applies_total");

    private final long originNs = System.nanoTime();
    private final Supplier<List<AetherNode>> nodes;
    private final List<String> rows = new CopyOnWriteArrayList<>();
    private final Map<String, Double> seen = new HashMap<>();
    private final Map<String, Long> warningRevisions = new HashMap<>();
    private final Set<String> warningKeys = new TreeSet<>();

    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(runnable -> daemon(runnable));

    private Fsm2TxLedger(Supplier<List<AetherNode>> nodes) {
        this.nodes = nodes;
    }

    /// Starts polling the nodes returned by `nodes` (read on every poll, so nodes that appear later are picked up).
    static Fsm2TxLedger start(Supplier<List<AetherNode>> nodes) {
        var ledger = new Fsm2TxLedger(nodes);

        ledger.poller.scheduleWithFixedDelay(ledger::poll, 0, PERIOD_MS, TimeUnit.MILLISECONDS);

        return ledger;
    }

    /// Records a named point of the run (deploy sent, SUCCEEDED seen, ...).
    @Contract
    void mark(String name) {
        rows.add("+%6d ms  MARK %s".formatted(elapsedMs(), name));
    }

    /// The rows so far, one per line, for an assertion message. Polls once more first so a late increase is not missed.
    String render() {
        poll();

        return "\nFSM transaction ledger (#4053), counters summed per node, submissions_total and applies_total of fsm=cluster/node:\n" + String.join("\n",
                                                                                                                                                      rows);
    }

    /// Every `FsmWarningKey` the run has shown on any node so far, open or closed, removed rows included. Polls once more first.
    synchronized String warningKeys() {
        poll();

        return warningKeys.toString();
    }

    @Override
    public void close() {
        poller.shutdownNow();
    }

    private synchronized void poll() {
        nodes.get().forEach(this::pollNode);
    }

    private void pollNode(AetherNode node) {
        METRICS.forEach(metric -> pollMetric(node, metric));
        node.kvStore()
            .forEach(FsmWarningKey.class,
                     FsmWarningValue.class,
                     (key, value) -> recordWarning(node, key, value));
    }

    private void recordWarning(AetherNode node, FsmWarningKey key, FsmWarningValue value) {
        var name = key.asString();

        warningKeys.add(name);
        if (warningRevisions.getOrDefault(name, Long.MIN_VALUE) < value.revision()) {
            warningRevisions.put(name, value.revision());
            rows.add("+%6d ms  node %s WARNING %s open=%s revision=%d message=%s".formatted(elapsedMs(),
                                                                                            node.self().id(),
                                                                                            name,
                                                                                            value.open(),
                                                                                            value.revision(),
                                                                                            value.message()));
        }
    }

    private void pollMetric(AetherNode node, String metric) {
        node.deploymentWiring().meters().find(metric).counters().forEach(counter -> record(node, metric, counter));
    }

    private void record(AetherNode node, String metric, Counter counter) {
        var id = counter.getId();
        var key = node.self().id() + "|" + metric + "|" + id.getTags();
        var previous = seen.getOrDefault(key, 0.0);
        var now = counter.count();

        seen.put(key, now);
        if (now != previous) {
            rows.add("+%6d ms  node %s %s fsm=%s kind=%s outcome=%s +%.0f (now %.0f)".formatted(elapsedMs(),
                                                                                                node.self().id(),
                                                                                                metric.replace("aether_deployment_fsm_",
                                                                                                               ""),
                                                                                                id.getTag("fsm"),
                                                                                                id.getTag("kind"),
                                                                                                id.getTag("outcome"),
                                                                                                now - previous,
                                                                                                now));
        }
    }

    private long elapsedMs() {
        return (System.nanoTime() - originNs) / 1_000_000;
    }

    private static Thread daemon(Runnable runnable) {
        var thread = new Thread(runnable, "fsm2-tx-ledger");

        thread.setDaemon(true);

        return thread;
    }
}
