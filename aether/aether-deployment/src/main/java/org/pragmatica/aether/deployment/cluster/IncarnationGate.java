// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The terminate gate (#4284, design-4226 2.1, C-4226-R2): the incarnation of every node the leader has seen join, and the tenure.
///
/// I-T: a bump of N between a ticket's check and `provider.terminate(id)` is impossible. [#issue] compares the ticket's tenure and
/// incarnation with the gate's and runs the synchronous part of the provider call under this object's monitor, which every mutator
/// ([#bump], [#clear], [#endTenure]) also takes; every lookup the terminate needs is made before [#issue]. A bump is therefore either
/// before the critical section (the ticket is refused with a typed [Refusal]) or after the provider call was issued, the residual (A1)
/// observed by the in-flight event (design 2.3). The gate never calls back into the topology manager, so its monitor is always the inner one.
///
/// Observers: `aether_terminate_join_after_issue_total` counts a join of a node whose terminate answered in this tenure and whose departure
/// was not learned since ((A2), design 5); `aether_terminate_gate_hold_seconds` times each critical section ((G), design 3.6).
public final class IncarnationGate {
    private static final Logger log = LoggerFactory.getLogger(IncarnationGate.class);
    public static final String JOIN_AFTER_ISSUE_TOTAL = "aether_terminate_join_after_issue_total";
    public static final String GATE_HOLD_SECONDS = "aether_terminate_gate_hold_seconds";

    /// Where the gate's two series go: a count adds `1` under [#JOIN_AFTER_ISSUE_TOTAL], a hold records seconds under [#GATE_HOLD_SECONDS].
    /// The node binds it to its metric registry where it builds the gate (P1c).
    @FunctionalInterface
    public interface MetricSink {
        @Contract
        void record(String name, double value);
    }

    /// Why a ticket was refused without calling the provider.
    public sealed interface Refusal extends Cause {
        /// The ticket was minted in a tenure that has since ended or been replaced by a new activation.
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

        /// The node joined again after the ticket was minted: the ticket names an incarnation that is no longer the node's.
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
    /// Nodes with a provider call issued and not yet answered, with the number of such calls (design 2.3).
    private final Map<NodeId, Integer> inFlight = new HashMap<>();
    /// Nodes whose ticket's call answered in this tenure, success or failure, until their departure is learned ((A2), C-4305-P1B Q2).
    private final Set<NodeId> kept = new HashSet<>();
    /// Departures learned per node while a call of it is in flight. A call whose number changed between its issue and its answer is older than
    /// a departure, so its answer is not kept. The entry goes with the node's last call in flight, and with nothing else: a join does not make
    /// the departure older than the call.
    private final Map<NodeId, Integer> departures = new HashMap<>();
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

    /// Mints the ticket of a decision to terminate `node`: the current tenure and the node's current incarnation, read under the monitor.
    public synchronized ReapTicket decide(NodeId node, Option<Unit> decided) {
        return ReapTicket.reapTicket(node, tenure, incarnationOf(node), decided, this);
    }

    /// Mints the ticket of a node no join of which this tenure has seen (design 2.2): incarnation `0`, so any join since refuses it.
    public synchronized ReapTicket baseline(NodeId node, Option<Unit> decided) {
        return ReapTicket.reapTicket(node, tenure, 0L, decided, this);
    }

    /// `node` joined: a new incarnation. Refuses every ticket minted for an earlier one; raises the in-flight event when a call of `node` is
    /// between [#issue] and its answer, and counts a join after issue when `node`'s terminate answered and its departure was not learned.
    @Contract
    public synchronized void bump(NodeId node) {
        incarnations.merge(node, 1L, Long::sum);
        if (inFlight.containsKey(node)) {
            raiseInFlightRejoin(node);
        }

        if (kept.remove(node)) {
            metrics.record(JOIN_AFTER_ISSUE_TOTAL, 1.0);
        }
    }

    /// A new activation: forgets every incarnation and starts a new tenure, so no ticket minted before it is issued.
    @Contract
    public synchronized void clear() {
        incarnations.clear();
        kept.clear();
        tenure++;
    }

    /// The tenure ended (deactivation): no ticket minted in it is issued from now on.
    @Contract
    public synchronized void endTenure() {
        kept.clear();
        tenure++;
    }

    /// The departure of `node` was learned: a later join of the id is a new node, not a join after issue. That holds for a terminate that
    /// answered already and for one still in flight, whose late answer is then not kept; a call issued after this departure counts.
    /// The incarnation is kept: [#bump] and [#clear] are the only mutators of it, so a ticket minted before stays refused.
    @Contract
    public synchronized void forget(NodeId node) {
        kept.remove(node);
        if (inFlight.containsKey(node)) {
            departures.merge(node, 1, Integer::sum);
        }
    }

    /// The critical section of I-T: `call` runs inside the monitor only when the ticket's tenure and incarnation are the gate's.
    synchronized Promise<Unit> issue(ReapTicket ticket, Supplier<Promise<Unit>> call) {
        return refusal(ticket).fold(() -> admitted(ticket, call), Cause::promise);
    }

    private Option<Refusal> refusal(ReapTicket ticket) {
        if (ticket.tenure() != tenure) {
            return Option.some(Refusal.TenureReplaced.tenureReplaced(ticket.node(), ticket.tenure(), tenure));
        }

        var current = incarnationOf(ticket.node());

        return ticket.incarnation() == current
               ? Option.none()
               : Option.some(Refusal.Rejoined.rejoined(ticket.node(), ticket.incarnation(), current));
    }

    private Promise<Unit> admitted(ReapTicket ticket, Supplier<Promise<Unit>> call) {
        var started = nanoClock.getAsLong();
        var departuresAtIssue = departuresOf(ticket.node());

        inFlight.merge(ticket.node(), 1, Integer::sum);
        var answer = call.get();

        metrics.record(GATE_HOLD_SECONDS,
                       (double)(nanoClock.getAsLong() - started) / TimeUnit.SECONDS.toNanos(1));

        return answer.withResult(_ -> answered(ticket, departuresAtIssue));
    }

    /// A failed answer counts too: a provider timeout may follow a VM that did stop, and that terminate raced the join all the same.
    @Contract
    private synchronized void answered(ReapTicket ticket, int departuresAtIssue) {
        if (ticket.tenure() == tenure && departuresOf(ticket.node()) == departuresAtIssue) {
            kept.add(ticket.node());
        }

        inFlight.merge(ticket.node(), -1, Integer::sum);
        if (inFlight.remove(ticket.node(), 0)) {
            departures.remove(ticket.node());
        }
    }

    private Unit raiseInFlightRejoin(NodeId node) {
        return OperatorWarnings.raise(log,
                                      warnings.get(),
                                      OperatorWarningCode.TERMINATE_IN_FLIGHT_REJOIN,
                                      node.id(),
                                      "Node {} joined again while its terminate was in flight; the member may have been terminated",
                                      node.id());
    }

    /// The departures of `node` learned while a call of it is in flight: `0` when none is.
    synchronized int departuresOf(NodeId node) {
        return Option.option(departures.get(node)).or(0);
    }

    /// The incarnation of `node` this tenure is on: `0` until a join of it was learned.
    synchronized long incarnationOf(NodeId node) {
        return Option.option(incarnations.get(node)).or(0L);
    }
}
