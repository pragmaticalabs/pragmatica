// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningSink;


/// RED-FIRST STUB (#4284 P1b step 1): the API only; the comparison, the in-flight set, the kept set and both series land in step 2.
public final class IncarnationGate {
    public static final String JOIN_AFTER_ISSUE_TOTAL = "aether_terminate_join_after_issue_total";
    public static final String GATE_HOLD_SECONDS = "aether_terminate_gate_hold_seconds";

    @FunctionalInterface
    public interface MetricSink {
        @Contract
        void record(String name, double value);
    }

    public sealed interface Refusal extends Cause {
        record TenureReplaced(NodeId node, long ticketTenure, long tenure) implements Refusal {
            static TenureReplaced tenureReplaced(NodeId node, long ticketTenure, long tenure) {
                return new TenureReplaced(node, ticketTenure, tenure);
            }

            @Override
            public String message() {
                return "Terminate of " + node.id()
                     + " refused: its ticket is of tenure " + ticketTenure
                     + ", the gate is at " + tenure;
            }
        }

        record Rejoined(NodeId node, long ticketIncarnation, long incarnation) implements Refusal {
            static Rejoined rejoined(NodeId node, long ticketIncarnation, long incarnation) {
                return new Rejoined(node, ticketIncarnation, incarnation);
            }

            @Override
            public String message() {
                return "Terminate of " + node.id()
                     + " refused: its ticket is of incarnation " + ticketIncarnation
                     + ", the node is now at " + incarnation;
            }
        }
    }

    private final Map<NodeId, Long> incarnations = new HashMap<>();
    private final LongSupplier nanoClock;
    private final MetricSink metrics;
    private final Supplier<OperatorWarningSink> warnings;
    private long tenure;

    private IncarnationGate(LongSupplier nanoClock, MetricSink metrics, Supplier<OperatorWarningSink> warnings) {
        this.nanoClock = nanoClock;
        this.metrics = metrics;
        this.warnings = warnings;
    }

    public static IncarnationGate incarnationGate(LongSupplier nanoClock,
                                                  MetricSink metrics,
                                                  Supplier<OperatorWarningSink> warnings) {
        return new IncarnationGate(nanoClock, metrics, warnings);
    }

    public synchronized ReapTicket decide(NodeId node, Option<Unit> decided) {
        return ReapTicket.reapTicket(node, tenure, incarnationOf(node), decided, this);
    }

    public synchronized ReapTicket baseline(NodeId node, Option<Unit> decided) {
        return ReapTicket.reapTicket(node, tenure, 0L, decided, this);
    }

    @Contract
    public synchronized void bump(NodeId node) {
        incarnations.merge(node, 1L, Long::sum);
    }

    @Contract
    public synchronized void clear() {
        incarnations.clear();
    }

    @Contract
    public synchronized void endTenure() {}

    @Contract
    public synchronized void forget(NodeId node) {}

    synchronized Promise<Unit> issue(ReapTicket ticket, Supplier<Promise<Unit>> call) {
        return call.get();
    }

    private long incarnationOf(NodeId node) {
        return Option.option(incarnations.get(node)).or(0L);
    }
}
