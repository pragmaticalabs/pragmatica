// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// The leader's tally of the voters' suspicion reports: which committed voter, if any, a majority of the committed voters
/// reports as failed. A committed departure is irreversible, so one observer is never enough: `n` departs only when
/// `2 * |{v in committedVoters : v's counted report names n}| > |committedVoters|`, with `n` itself in the denominator.
///
/// - The latest report of a voter replaces its earlier one whole (an empty set is a withdrawal); a report whose `seq` is not
///   above the held one is dropped, also after the held one expired, so a voter's `seq` must keep growing across its restarts.
/// - A report counts only while it is younger than the expiry, on the leader's monotonic clock, and only while its voter is
///   a committed voter.
/// - The tally is evaluated only when the leader's OWN report arrives, once per report interval: a frame that waited in a
///   stalled stream is replaced by the ones queued behind it before it is counted.
/// - The leader never picks itself. A suspect it cannot depart (a drain head, a phase other than ACTIVE or DRAINING) is
///   skipped, and the pick goes on to the next lowest [NodeId].
///
/// Pure and immutable; the leader starts every tenure with [#emptyTally()] and never seeds it from its own verdicts.
public record SuspicionTally(Map<NodeId, HeldReport> held) {
    private static final SuspicionTally EMPTY = new SuspicionTally(Map.of());

    public SuspicionTally {
        held = Map.copyOf(held);
    }

    public static SuspicionTally suspicionTally(Map<NodeId, HeldReport> held) {
        return new SuspicionTally(held);
    }

    /// No report held.
    public static SuspicionTally emptyTally() {
        return EMPTY;
    }

    /// One voter's report: the whole set of cores it holds failed, empty when it holds none.
    public record Report(NodeId voter, long seq, Set<NodeId> suspected) {
        public Report {
            suspected = Set.copyOf(suspected);
        }

        public static Report report(NodeId voter, long seq, Set<NodeId> suspected) {
            return new Report(voter, seq, suspected);
        }
    }

    /// The latest report of one voter, stamped with the leader's monotonic time at its arrival.
    public record HeldReport(Report report, long arrivedNs) {
        public static HeldReport heldReport(Report report, long arrivedNs) {
            return new HeldReport(report, arrivedNs);
        }

        private boolean names(NodeId node, long nowNs, long expiryNs) {
            return nowNs - arrivedNs < expiryNs && report.suspected()
                                                         .contains(node);
        }
    }

    /// The node a majority reports as failed, and the step input that departs it from its committed phase.
    public record Departure(NodeId node, Input input) {
        public static Departure departure(NodeId node, Input input) {
            return new Departure(node, input);
        }
    }

    /// The tally after a report arrived, and the departure it leads to, if any.
    public record Arrival(SuspicionTally tally, Option<Departure> departure) {
        public static Arrival arrival(SuspicionTally tally, Option<Departure> departure) {
            return new Arrival(tally, departure);
        }
    }

    /// `report` arrives at the leader `self`, which holds the committed `state`.
    public Arrival arrived(Report report, NodeId self, MembershipState state, long nowNs, long expiryNs) {
        return isSuperseded(report)
               ? Arrival.arrival(this, none())
               : with(report, nowNs).evaluated(report.voter(), self, state, nowNs, expiryNs);
    }

    private boolean isSuperseded(Report report) {
        return option(held.get(report.voter())).filter(latest -> report.seq() <= latest.report()
                                                                                       .seq())
                     .isPresent();
    }

    private SuspicionTally with(Report report, long nowNs) {
        var next = new HashMap<>(held);

        next.put(report.voter(), HeldReport.heldReport(report, nowNs));

        return suspicionTally(next);
    }

    private Arrival evaluated(NodeId voter, NodeId self, MembershipState state, long nowNs, long expiryNs) {
        return Arrival.arrival(this,
                               voter.equals(self)
                               ? pick(self, state, nowNs, expiryNs)
                               : none());
    }

    private Option<Departure> pick(NodeId self, MembershipState state, long nowNs, long expiryNs) {
        return option(majoritySuspects(state.committedVoters(),
                                       nowNs,
                                       expiryNs).filter(node -> !node.equals(self))
                                      .sorted()
                                      .flatMap(node -> departureOf(state, node).stream())
                                      .findFirst()
                                      .orElse(null));
    }

    private Stream<NodeId> majoritySuspects(Set<NodeId> voters, long nowNs, long expiryNs) {
        return voters.stream()
                     .filter(node -> 2 * reportersOf(node, voters, nowNs, expiryNs) > voters.size());
    }

    private long reportersOf(NodeId node, Set<NodeId> voters, long nowNs, long expiryNs) {
        return voters.stream()
                     .flatMap(voter -> option(held.get(voter)).stream())
                     .filter(latest -> latest.names(node, nowNs, expiryNs))
                     .count();
    }

    private static Option<Departure> departureOf(MembershipState state, NodeId node) {
        return state.recordOf(node)
                    .flatMap(record -> inputOf(state, node, record))
                    .map(input -> Departure.departure(node, input));
    }

    private static Option<Input> inputOf(MembershipState state, NodeId node, NodeRecord record) {
        return switch (record.phase()) {
            case ACTIVE -> some(Input.UnplannedDepart.unplannedDepart(node));
            case DRAINING -> queuedDrainFail(state, node, record);
            case RESERVED, PROVISIONING, ADMITTED, DEPARTED, TERMINATED, FREED -> none();
        };
    }

    /// A drain head is departed by its own drain (its report or its timeout), never by the tally.
    private static Option<Input> queuedDrainFail(MembershipState state, NodeId node, NodeRecord record) {
        return state.drainHead(record.ring())
                    .filter(node::equals)
                    .isPresent()
               ? none()
               : some(Input.QueuedDrainFail.queuedDrainFail(node));
    }
}
