// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import org.pragmatica.aether.cli.CliJson;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// #1543 F — `aether cluster upgrade --wait`: what ends the wait, and what does not. A transient poll failure (a leader change while
/// the run replaces the node you are talking to) never ends it; a paused run does, because it will not move without an operator.
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UpgradeRunWaitTest {
    private static String status(String state, int index, String inFlight, String reason) {
        return "{\"present\":true,\"targetVersion\":\"2.0.0\",\"state\":\"" + state + "\",\"stop\":\"NONE\",\"index\":" + index + ",\"total\":3,\"inFlight\":\"" + inFlight
               + "\",\"reason\":\"" + reason + "\"}";
    }

    private final AtomicLong now = new AtomicLong();
    private final List<String> progress = new ArrayList<>();

    @SafeVarargs
    private UpgradeRunWait run(long bound, Result<String>... answers) {
        var queue = new ArrayDeque<>(List.of(answers));

        return UpgradeRunWait.await(() -> queue.size() > 1 ? queue.poll() : queue.peek(), now::get, ms -> now.addAndGet(ms), bound, 1000L, progress::add);
    }

    @Test
    void completes_whenTheRunCompletes_afterProgress() {
        var outcome = run(60_000L,
                          Result.success(status("RUNNING", 0, "a", "")),
                          Result.success(status("RUNNING", 1, "b", "")),
                          Result.success(status("COMPLETED", 3, "", "")));

        assertThat(outcome).isEqualTo(new UpgradeRunWait.Completed("2.0.0", ""));
        assertThat(progress).hasSize(3).first().asString().contains("0 of 3").contains("replacing a");
        assertThat(ClusterUpgradeCommand.exitFor(outcome)).isEqualTo(ExitCode.SUCCESS);
    }

    @Test
    void aFailedPoll_isNotAnOutcome_theNextPollDecides() {
        var outcome = run(60_000L,
                          Result.success(status("RUNNING", 1, "b", "")),
                          org.pragmatica.lang.utils.Causes.cause("connection refused").result(),
                          Result.success(status("COMPLETED", 3, "", "")));

        assertThat(outcome).isInstanceOf(UpgradeRunWait.Completed.class);
    }

    @Test
    void aPausedRun_endsTheWait_withItsReason_andFailsTheCommand() {
        var outcome = run(60_000L, Result.success(status("PAUSED", 1, "", "replacement of x was rolled back")));

        assertThat(outcome).isEqualTo(new UpgradeRunWait.Paused("replacement of x was rolled back"));
        assertThat(ClusterUpgradeCommand.exitFor(outcome)).isEqualTo(ExitCode.ERROR);
    }

    @Test
    void anAbortedRun_failsTheCommand() {
        var outcome = run(60_000L, Result.success(status("ABORTED", 1, "", "aborted by an operator")));

        assertThat(outcome).isEqualTo(new UpgradeRunWait.Aborted("aborted by an operator"));
        assertThat(ClusterUpgradeCommand.exitFor(outcome)).isEqualTo(ExitCode.ERROR);
    }

    @Test
    void aRunThatNeverEnds_timesOut_reportingWhatItLastSaw() {
        var outcome = run(5_000L, Result.success(status("RUNNING", 1, "b", "")));

        assertThat(outcome).isInstanceOf(UpgradeRunWait.TimedOut.class);
        assertThat(((UpgradeRunWait.TimedOut) outcome).lastSeen()).contains("1 of 3");
        assertThat(ClusterUpgradeCommand.exitFor(outcome)).isEqualTo(ExitCode.TIMEOUT);
        assertThat(progress).as("an unchanged status is printed once, not every poll").hasSize(1);
    }

    @Test
    void aClusterThatAnswersNothingAtAll_timesOut_notHangs() {
        var outcome = run(5_000L, org.pragmatica.lang.utils.Causes.cause("connection refused").result());

        assertThat(outcome).isEqualTo(new UpgradeRunWait.TimedOut("no answer yet"));
    }

    @Test
    void noRunAtAll_isReportedAsSuch() {
        assertThat(run(5_000L, Result.success("{\"present\":false}"))).isInstanceOf(UpgradeRunWait.NoRun.class);
    }

    private static String captured(boolean error, Runnable action) {
        var bytes = new java.io.ByteArrayOutputStream();
        var original = error ? System.err : System.out;
        var capture = new java.io.PrintStream(bytes, true);

        if (error) System.setErr(capture); else System.setOut(capture);
        try {
            action.run();
        } finally {
            if (error) System.setErr(original); else System.setOut(original);
        }

        return bytes.toString();
    }

    /// The run ended, so the command succeeds; what it did not see is said, and the claim about every node is not made.
    @Test
    void aCompletedRunThatNamesNodes_warns_andDoesNotSayThatEveryNodeReportsTheTarget() {
        var outcome = run(60_000L, Result.success(status("COMPLETED", 3, "", "core-2 was not seen")));

        assertThat(outcome).isEqualTo(new UpgradeRunWait.Completed("2.0.0", "core-2 was not seen"));
        assertThat(captured(true, () -> ClusterUpgradeCommand.exitFor(outcome))).contains("Warning").contains("core-2 was not seen");
        assertThat(captured(false, () -> ClusterUpgradeCommand.exitFor(outcome))).doesNotContain("every node in the leader's view");
        assertThat(ClusterUpgradeCommand.exitFor(outcome)).isEqualTo(ExitCode.SUCCESS);
    }

    /// A node absent from the leader's view for the whole run is in no record the run reads, so the claim is about the view.
    @Test
    void aCompletedRunThatNamesNobody_claimsOnlyTheLeadersView() {
        var outcome = run(60_000L, Result.success(status("COMPLETED", 3, "", "")));

        assertThat(captured(false, () -> ClusterUpgradeCommand.exitFor(outcome))).contains("completed: every node in the leader's view reports it.");
    }

    @Test
    void aStatusAnswer_deservesAWarning_onlyWhenACompletedRunNamesNodes() {
        assertThat(warningOf(status("COMPLETED", 3, "", "core-2 was not seen"))).contains("core-2 was not seen");
        assertThat(warningOf(status("COMPLETED", 3, "", ""))).isEmpty();
        assertThat(warningOf(status("PAUSED", 1, "", "rolled back"))).isEmpty();
        assertThat(warningOf("{\"present\":false}")).isEmpty();
    }

    private static String warningOf(String json) {
        return CliJson.mapper().readTree(json).option().flatMap(UpgradeRunWait::warning).or("");
    }
}
