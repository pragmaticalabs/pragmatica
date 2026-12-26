// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.swim.QuorumReport;

import static org.assertj.core.api.Assertions.assertThat;

/// A voter names the cores it holds failed only after it held its own quorum for the whole hold, and it reports every interval,
/// naming nobody otherwise. Each test names its failing input; [#qualifiedVoter_namesTheDeadUnconnectedCores] is the control that
/// the rule is live.
class SuspicionReportSenderTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId DEAD = NodeId.nodeId("core-2").unwrap();
    private static final NodeId DEAD_CONNECTED = NodeId.nodeId("core-3").unwrap();
    /// Not `Timing.DEFAULT`'s values, so a sender that ignores the timing it is given is caught.
    private static final long REPORT = 700L;
    private static final long HOLD = 14 * REPORT;
    private static final Timing TIMING = Timing.DEFAULT.withSuspicion(REPORT, HOLD).unwrap();
    private static final long WALL = 1_800_000_000_000L;

    private final ManualTimerService clock = new ManualTimerService();
    private final List<SuspicionReportMessage> sent = new ArrayList<>();
    private boolean detectorArmed = true;
    private QuorumReport quorum = QuorumReport.HELD;
    private Set<NodeId> dead = Set.of(DEAD, DEAD_CONNECTED);
    private Set<NodeId> connected = Set.of(DEAD_CONNECTED);

    /// Control, and the boundary of the hold: the first sample starts it, and the report `HOLD` after that one is the first to name.
    @Test
    void qualifiedVoter_namesTheDeadUnconnectedCores() {
        started(WALL);

        intervals(HOLD / REPORT);
        assertThat(sent).hasSize(14)
                        .allSatisfy(SuspicionReportSenderTest::namesNobody);

        intervals(1);
        assertThat(sent.getLast().suspected()).containsExactly(DEAD);
        assertThat(sent.getLast().sender()).isEqualTo(SELF);
    }

    /// Failing input: a core is dead here while its link is still open. The link says nothing about the verdict, so the report names it.
    @Test
    void deadCoreWithAnOpenLink_isNamed() {
        started(WALL);

        intervals(HOLD / REPORT + 1);

        assertThat(sent.getLast().suspected()).containsExactlyInAnyOrder(DEAD, DEAD_CONNECTED);
    }

    /// Control: a connected core that is not dead here is never named.
    @Test
    void liveConnectedCore_isNotNamed() {
        dead = Set.of(DEAD);
        started(WALL);

        intervals(HOLD / REPORT + 1);

        assertThat(sent.getLast().suspected()).containsExactly(DEAD);
    }

    /// Failing input: a node that never saw a quorum reports HELD, and holds every peer dead.
    @Test
    void neverArmedVoter_namesNobody() {
        detectorArmed = false;
        started(WALL);

        intervals(3 * HOLD / REPORT);

        assertThat(sent).hasSize(42)
                        .allSatisfy(SuspicionReportSenderTest::namesNobody);
    }

    /// Failing input: a node demoted to observer never reports its quorum lost, and keeps a stale dead set.
    @Test
    void observerVoter_namesNobody() {
        quorum = QuorumReport.OBSERVER;
        started(WALL);

        intervals(3 * HOLD / REPORT);

        assertThat(sent).hasSize(42)
                        .allSatisfy(SuspicionReportSenderTest::namesNobody);
    }

    /// Failing input: one sample with the quorum lost, in a voter that was qualified before it.
    @Test
    void lostSample_restartsTheHold() {
        qualified();

        quorum = QuorumReport.LOST;
        intervals(1);
        quorum = QuorumReport.HELD;

        assertHoldStartsOver();
    }

    /// Failing input: one sample as an observer, in a voter that was qualified before it.
    @Test
    void observerSample_restartsTheHold() {
        qualified();

        quorum = QuorumReport.OBSERVER;
        intervals(1);
        quorum = QuorumReport.HELD;

        assertHoldStartsOver();
    }

    /// Failing input: the process pauses for the whole hold between two samples that both report the quorum held. Nothing sampled the
    /// quorum in between, so the sample after the pause starts a new hold.
    @Test
    void pauseBetweenTwoHeldSamples_doesNotQualify() {
        started(WALL);
        intervals(1);

        clock.jump(HOLD);

        assertHoldStartedByTheLastSample();
    }

    /// Failing input: a voter that was qualified pauses for just longer than the longest gap the hold survives.
    @Test
    void pauseOfAQualifiedVoter_restartsTheHold() {
        qualified();

        clock.jump(TIMING.suspicionExpiry() + 1);

        assertHoldStartedByTheLastSample();
    }

    /// Control for the two above: one missed tick, and then the longest gap the hold survives, leave the hold running from its first sample.
    @Test
    void missedTicks_keepTheHold() {
        started(WALL);
        intervals(1);

        clock.jump(2 * REPORT);
        clock.jump(TIMING.suspicionExpiry());
        intervals((HOLD - 2 * REPORT - TIMING.suspicionExpiry()) / REPORT - 1);
        assertThat(sent).as("inside the hold").allSatisfy(SuspicionReportSenderTest::namesNobody);

        intervals(1);
        assertThat(sent.getLast().suspected()).as("`HOLD` after the first sample").containsExactly(DEAD);
    }

    /// Failing input: a named core reconnects, then leaves the dead set; the voter withdraws it by the next report.
    @Test
    void recoveredCore_isWithdrawnByTheNextReport() {
        qualified();

        connected = Set.of(DEAD, DEAD_CONNECTED);
        intervals(1);
        assertThat(sent.getLast()).satisfies(SuspicionReportSenderTest::namesNobody);

        connected = Set.of();
        dead = Set.of();
        intervals(1);
        assertThat(sent.getLast()).satisfies(SuspicionReportSenderTest::namesNobody);
    }

    /// Failing input: a second process under the same NodeId, started after a long run of the first one.
    @Test
    void restartedProcess_continuesAboveEverySeqOfTheEarlierOne() {
        started(WALL);
        intervals(300);
        var last = sent.getLast().seq();

        assertThat(sent.stream().map(SuspicionReportMessage::seq)).as("seq grows with every report")
                                                                 .isSorted()
                                                                 .doesNotHaveDuplicates();
        assertThat(firstSeqOfAProcessStartedAt(WALL + 300 * REPORT)).as("restarted at once").isGreaterThan(last);
        assertThat(firstSeqOfAProcessStartedAt(WALL + 1_000L)).as("the wall clock was set back by almost the whole earlier run")
                                                            .isGreaterThan(last);
    }

    /// The first report is one interval out, and a stopped sender sends nothing more.
    @Test
    void stop_endsTheCadence() {
        var sender = started(WALL);

        assertThat(sent).as("nothing before the first interval").isEmpty();
        intervals(1);
        assertThat(sent).hasSize(1);

        sender.stop();
        intervals(3);

        assertThat(sent).hasSize(1);
    }

    private void assertHoldStartsOver() {
        assertThat(sent.getLast()).as("the sample itself").satisfies(SuspicionReportSenderTest::namesNobody);

        var before = sent.size();

        intervals(HOLD / REPORT);
        assertThat(sent.subList(before, sent.size())).as("inside the new hold")
                                                     .hasSize(14)
                                                     .allSatisfy(SuspicionReportSenderTest::namesNobody);

        intervals(1);
        assertThat(sent.getLast().suspected()).as("after the new hold").containsExactly(DEAD);
    }

    /// The last sample itself reported the quorum held, so the new hold counts from it, one interval earlier than in
    /// [#assertHoldStartsOver].
    private void assertHoldStartedByTheLastSample() {
        assertThat(sent.getLast()).as("the sample after the pause").satisfies(SuspicionReportSenderTest::namesNobody);

        var before = sent.size();

        intervals(HOLD / REPORT - 1);
        assertThat(sent.subList(before, sent.size())).as("inside the new hold")
                                                     .hasSize(13)
                                                     .allSatisfy(SuspicionReportSenderTest::namesNobody);

        intervals(1);
        assertThat(sent.getLast().suspected()).as("after the new hold").containsExactly(DEAD);
    }

    private void qualified() {
        started(WALL);
        intervals(HOLD / REPORT + 1);
        assertThat(sent.getLast().suspected()).as("control: qualified").containsExactly(DEAD);
    }

    private long firstSeqOfAProcessStartedAt(long wallMs) {
        var before = sent.size();
        var sender = started(wallMs);

        // The earlier sender still runs on this clock and reports in the same interval, before the new one.
        intervals(1);
        sender.stop();

        return sent.subList(before, sent.size())
                   .getLast()
                   .seq();
    }

    private SuspicionReportSender started(long wallMs) {
        var sender = SuspicionReportSender.suspicionReportSender(SELF,
                                                                 SuspicionReportSender.Facts.facts(() -> detectorArmed,
                                                                                                   () -> quorum,
                                                                                                   () -> dead,
                                                                                                   () -> connected,
                                                                                                   () -> clock.nowMs * 1_000_000L),
                                                                 sent::add,
                                                                 clock,
                                                                 TIMING,
                                                                 () -> wallMs);

        sender.start();

        return sender;
    }

    /// One at a time: the timer service runs only what was armed before the call.
    private void intervals(long count) {
        for (var i = 0L; i < count; i++) {
            clock.advance(REPORT);
        }
    }

    private static void namesNobody(SuspicionReportMessage message) {
        assertThat(message.suspected()).isEmpty();
    }
}
