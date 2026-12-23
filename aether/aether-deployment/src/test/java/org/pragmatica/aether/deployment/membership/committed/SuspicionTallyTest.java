// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.committed.SuspicionTally.Departure;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally.Report;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.membership.committed.Fixture.L1;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.ledBy;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.node;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.record;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// The failure-departure rule: a node departs only when more than half of the committed voters report it, the node itself in
/// the denominator. `L1` is the leader; its own report is what evaluates the tally. Each test names its failing input.
class SuspicionTallyTest {
    private static final NodeId A = node("a");
    private static final NodeId B = node("b");
    private static final NodeId C = node("c");
    private static final NodeId M = node("m");
    private static final NodeId N = node("n");
    private static final NodeId REMOVED = node("removed");
    private static final long EXPIRY = 3_000L;

    /// Positive control: 3 of 4 voters report C, so the rule is live.
    @Test
    void majority_departsTheActiveSuspect() {
        assertThat(lastDeparture(voters(A, B, C), names(A, 1, C), names(B, 1, C), names(L1, 1, C))).isEqualTo(some(unplanned(C)));
    }

    /// Failing input: the leader alone suspects one of 3 voters.
    @Test
    void oneObserver_doesNotDepart() {
        assertThat(lastDeparture(voters(A, B), names(A, 1), names(L1, 1, B))).isEqualTo(none());
    }

    /// Failing input: 2 of 4 voters suspect; half is not a majority, and the suspect stays in the denominator.
    @Test
    void exactlyHalf_doesNotDepart() {
        assertThat(lastDeparture(voters(A, B, C), names(A, 1, C), names(L1, 1, C))).isEqualTo(none());
    }

    /// Failing input: A and B report C and fall silent; the leader still reports C when their reports have expired.
    @Test
    void expiredReport_doesNotCount() {
        var state = voters(A, B, C);
        var silent = arrive(arrive(SuspicionTally.emptyTally(), state, names(A, 1, C), 0L).tally(), state, names(B, 1, C), 0L).tally();

        assertThat(arrive(silent, state, names(L1, 1, C), EXPIRY - 1).departure()).as("control: inside the expiry they count")
                  .isEqualTo(some(unplanned(C)));
        assertThat(arrive(silent, state, names(L1, 1, C), EXPIRY).departure()).isEqualTo(none());
    }

    /// Failing input: the held report of a node that is no longer a committed voter would complete the majority.
    @Test
    void removedVoter_doesNotCount() {
        assertThat(lastDeparture(voters(A, B, C), names(REMOVED, 1, C), names(A, 1, C), names(L1, 1, C))).isEqualTo(none());
    }

    /// Failing input: A's older report arrives after its withdrawal.
    @Test
    void reorderedReport_keepsWithdrawal() {
        assertThat(lastDeparture(voters(A, B), names(A, 2), names(A, 1, B), names(L1, 1, B))).isEqualTo(none());
    }

    /// Failing input: a second frame of A under the `seq` of its withdrawal names B.
    @Test
    void repeatedSeq_keepsTheHeldReport() {
        assertThat(lastDeparture(voters(A, B), names(A, 1), names(A, 1, B), names(L1, 1, B))).isEqualTo(none());
    }

    /// Failing input: A's withdrawal has expired, then an older frame of A that names B arrives.
    @Test
    void expiredReport_doesNotLetALowerSeqIn() {
        var state = voters(A, B);
        var withdrawn = arrive(SuspicionTally.emptyTally(), state, names(A, 5), 0L).tally();
        var older = arrive(withdrawn, state, names(A, 4, B), EXPIRY + 1).tally();
        var newer = arrive(withdrawn, state, names(A, 6, B), EXPIRY + 1).tally();

        assertThat(arrive(older, state, names(L1, 1, B), EXPIRY + 1).departure()).isEqualTo(none());
        assertThat(arrive(newer, state, names(L1, 1, B), EXPIRY + 1).departure()).as("control: a higher seq is taken")
                  .isEqualTo(some(unplanned(B)));
    }

    /// Failing input: A reports B, then reports nothing.
    @Test
    void latestReplaces_notAccumulates() {
        assertThat(lastDeparture(voters(A, B), names(A, 1, B), names(A, 2), names(L1, 1, B))).isEqualTo(none());
    }

    /// Failing input: every other voter reports the leader.
    @Test
    void leaderAsSuspect_neverDeparts() {
        assertThat(lastDeparture(voters(A, B), names(A, 1, L1), names(B, 1, L1), names(L1, 1))).isEqualTo(none());
    }

    /// Failing input: B's old frame, released from a stalled stream, completes the majority until its withdrawal behind it arrives.
    @Test
    void staleFrameThenWithdrawal_doesNotDepart() {
        assertThat(departures(voters(A, B, C),
                              names(L1, 1, C),
                              names(A, 1, C),
                              names(B, 1, C),
                              names(B, 2),
                              names(L1, 2, C))).isEmpty();
    }

    /// Failing input: the two lowest suspects are a drain head and the leader, neither of which the tally may depart; the
    /// third, an ACTIVE node, has a majority of its own.
    @Test
    void skipsHeadAndLeader() {
        var state = ledBy(Map.of(A, draining(1),
                                 B, active(),
                                 M, active(),
                                 N, active()));

        assertThat(lastDeparture(state,
                                 names(A, 1, L1, N),
                                 names(B, 1, A, L1, N),
                                 names(M, 1, A, L1, N),
                                 names(L1, 1, A, N))).isEqualTo(some(unplanned(N)));
    }

    /// A queued (non-head) DRAINING suspect departs through its own input.
    @Test
    void queuedDrainingSuspect_failsItsQueuedDrain() {
        var state = ledBy(Map.of(A, draining(1), B, draining(2), C, active()));

        assertThat(lastDeparture(state, names(A, 1, B), names(C, 1, B), names(L1, 1, B))).isEqualTo(some(Departure.departure(B,
                                                                                                                            Input.QueuedDrainFail.queuedDrainFail(B))));
    }

    private static Option<Departure> lastDeparture(MembershipState state, Report... reports) {
        return replay(state, reports).getLast()
                                     .departure();
    }

    private static List<Departure> departures(MembershipState state, Report... reports) {
        return replay(state, reports).stream()
                                     .flatMap(arrival -> arrival.departure().stream())
                                     .toList();
    }

    private static List<SuspicionTally.Arrival> replay(MembershipState state, Report... reports) {
        var arrivals = new ArrayList<SuspicionTally.Arrival>();
        var tally = SuspicionTally.emptyTally();

        for (var report : reports) {
            arrivals.add(arrive(tally, state, report, 0L));
            tally = arrivals.getLast()
                            .tally();
        }

        return arrivals;
    }

    private static SuspicionTally.Arrival arrive(SuspicionTally tally, MembershipState state, Report report, long nowNs) {
        return tally.arrived(report, L1, state, nowNs, EXPIRY);
    }

    private static Report names(NodeId voter, long seq, NodeId... suspected) {
        return Report.report(voter, seq, Set.of(suspected));
    }

    private static Departure unplanned(NodeId node) {
        return Departure.departure(node, Input.UnplannedDepart.unplannedDepart(node));
    }

    /// `L1` and `others`, all ACTIVE.
    private static MembershipState voters(NodeId... others) {
        return ledBy(Arrays.stream(others).collect(Collectors.toMap(Function.identity(), _ -> active())));
    }

    private static NodeRecord active() {
        return record(NodePhase.ACTIVE, 2, Fixture.BOOT);
    }

    private static NodeRecord draining(long drainSeq) {
        return record(NodePhase.DRAINING, 3, Fixture.BOOT, Fixture.RING, drainSeq);
    }
}
