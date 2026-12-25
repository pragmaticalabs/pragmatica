// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.OTHER_SOURCE;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T1;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.info;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.read;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.reported;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// E4-2 to E4-8, the answer table driven through caller (iv) (#3413 P13a, lane A): R15 rows 1-7, 6a, 11, 12, 15 (the CTMR hop), 16 to 16f (the read marker, G26 r2, replacing the old row 16), 18, 21, 22.
/// Every row drives the process NOT shown live (L1, L2, L3 all false) unless the row says otherwise, so the refusal cannot mask a mutation.
///
/// E4-pending is read as `derive(t) = some(K)` (facts-i3413-p13a.md section R, ruling R-p13a-1): a started head with a derivable key is read on
/// every tick the head has no marker (G26 r2: the map head to issue). Rows 4, 5, 22 depend on it; rows 16 to 16f pin its cost.
class DrainE4AnswerTest {
    /// The bound on a wait for a read, a tick or a marker removal that does not depend on E4's own timeout.
    private static final Duration EXPIRY = Duration.ofSeconds(60);
    /// The bound on one by-id read for the rows that wait it out; the other rows keep the shipped one, so their held reads cannot expire under them.
    private static final TimeSpan SHORT_READ_TIMEOUT = timeSpan(3).seconds();
    /// The bound on a wait for the short read timeout to fire: below the shipped one, so that a manager ignoring the supplied bound fails here.
    private static final Duration TIMEOUT_EXPIRY = Duration.ofSeconds(20);
    /// How long an expected no-op (an old completion) is watched for an effect it must not have.
    private static final Duration ABSENT = Duration.ofMillis(500);
    private static final int RACE_REPETITIONS = 200;
    private static final int CONCURRENT_TICKS = 4;
    private static final String DEFAULT_READ = read(SourceName.DEFAULT.value(), ID);

    private DrainE4World world;

    @BeforeEach
    void setUp() {
        arrange(DrainE4World.drainE4World());
    }

    private void arrange(DrainE4World arranged) {
        world = arranged;
        world.activate();
        world.notShownLive();
        world.startedHead(T0, KIND, ID);
    }

    @AfterEach
    void tearDown() {
        world.ctm().deactivate();
    }

    private void shortenReadTimeout() {
        world.ctm().deactivate();
        arrange(DrainE4World.drainE4WorldWithReadTimeout(SHORT_READ_TIMEOUT));
    }

    @Test
    void shippedReadTimeout_isThirtySeconds() {
        var shipped = (ClusterTopologyManagerRecord) world.shippedCtm();

        assertThat(shipped.e4ReadTimeout()).as("a manager built as a node builds it bounds one by-id read at 30 s").isEqualTo(timeSpan(30).seconds());
    }

    @Test
    void row1_foundTerminatedPoweredOff_grantsAndSubmitsTerminated() {
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();

        assertThat(world.reads()).containsExactly(DEFAULT_READ);
        assertThat(world.terminatedSubmits()).hasSize(1);
        var submitted = world.terminatedSubmits().getFirst();
        assertThat(submitted.target()).isEqualTo(A);
        assertThat(submitted.token()).isEqualTo(T0);
        assertThat(submitted.reported()).isEqualTo(reported(KIND, ID));
    }

    @Test
    void row2_foundTerminatedNotPoweredOff_noGrantButSeen() {
        world.answerFound(InstanceStatus.TERMINATED, false);
        world.tick();
        assertThat(world.terminatedSubmits()).as("row 2: AWS shutting-down is not a grant").isEmpty();
        assertThat(world.reads()).hasSize(1);

        world.answerNotFound();
        world.tick();

        assertThat(world.terminatedSubmits()).as("row 2: it was seen, so the later NotFound grants").hasSize(1);
    }

    @Test
    void row3_foundRunning_noGrantButSeen() {
        world.answerFound(InstanceStatus.RUNNING, false);

        world.tick();

        assertThat(world.reads()).hasSize(1);
        assertThat(world.terminatedSubmits()).as("row 3: an unlabelled running instance is not a grant").isEmpty();
    }

    @Test
    void row3b_foundRunningButPoweredOff_noGrantEvenAfterwards() {
        world.answerFound(InstanceStatus.RUNNING, true);

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 3b: the grant needs terminated AND powered off, a powered-off flag alone is not a grant").isEmpty();
    }

    @Test
    void row4_notFoundAfterASightingUnderTheSameEntry_grants() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 4: K is in S, NotFound grants (needs the head read again: R-p13a-1)").hasSize(1);
    }

    @Test
    void row5_notFoundNeverSeen_noAnswer() {
        world.answerNotFound();

        world.ticks(2);

        assertThat(world.reads()).as("row 5: the read is made").isNotEmpty();
        assertThat(world.terminatedSubmits()).as("row 5: a wrong id answers NotFound for any non-live id; no sighting, no grant").isEmpty();
    }

    @Test
    void row6_notFoundForAPairSeenAtAnotherSource_noAnswer() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.committedSource(Option.some(OTHER_SOURCE));
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 6: the sighting was made at the default source").isEmpty();
    }

    @Test
    void row6a_notFoundForAReusedNameUnderANewToken_noAnswer() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.replaceEntry(T1);
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 6a: E1's sighting (T0) never vouches for E2 (T1)").isEmpty();
    }

    @Test
    void row7_failed_noAnswer() {
        world.answerFailed();

        world.ticks(2);

        assertThat(world.reads()).hasSize(2);
        assertThat(world.terminatedSubmits()).as("row 7: a provider error is not a termination").isEmpty();
    }

    @Test
    void row11_entryReplacedDuringTheRead_noSubmitCarriesTheOldToken() {
        world.answerWith(_ -> {
            world.replaceEntry(T1);
            return Promise.success(info(InstanceStatus.TERMINATED, true));
        });

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 11: no submit carries token T0 against the T1 entry").noneMatch(submit -> submit.token() == T0);
    }

    @Test
    void row12_autoHealDisabled_theReadCommitsAndTerminatesNothing() {
        world.disableAutoHeal();
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 12: E4 commits with auto-heal disabled").hasSize(1);
        assertThat(world.terminations()).as("row 12: zero terminateNode calls").isZero();
    }

    @Test
    void row15_ctmrHop_instanceNotFoundIsNotFound_otherCausesAreFailed() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerFailed();
        world.tick();
        assertThat(world.terminatedSubmits()).as("row 15: a provider error after a sighting is Failed, no answer").isEmpty();

        world.answerNotFound();
        world.tick();

        assertThat(world.terminatedSubmits()).as("row 15: an InstanceNotFound cause after a sighting is NotFound, a grant").hasSize(1);
    }

    @Test
    void row16_aReadHeldOpenAcrossThreeTicks_issuesOne() {
        world.answerHeld();

        world.heldTick();
        world.heldTick();
        world.heldTick();

        assertThat(world.reads()).as("row 16: the first tick issues the read, the marker makes the next two skip").containsExactly(DEFAULT_READ);
        assertThat(world.ctm().e4Issues()).as("row 16: one marker, for A").containsOnlyKeys(A);
    }

    @Test
    void row16b_aNeverCompletingRead_thenTheTimeout_theNextTickIssuesOne() {
        shortenReadTimeout();
        world.answerHeld();
        world.heldTick();
        var first = world.ctm().e4Issues().get(A);

        assertThat(first).as("row 16b: the read is in flight before the bound").isNotNull();
        await().atMost(TIMEOUT_EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());
        world.heldTick();

        assertThat(world.reads()).as("row 16b: the timed-out read is replaced by exactly one more").hasSize(2).containsOnly(DEFAULT_READ);
        assertThat(world.ctm().e4Issues().get(A)).as("row 16b: the new marker is a fresh issue").isNotNull().isNotSameAs(first);
    }

    @Test
    void row16g_aSightedPair_thenAReadThatTimesOut_theTimeoutIsNotANotFound() {
        shortenReadTimeout();
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerHeld();
        world.heldTick();

        assertThat(world.ctm().e4Issues()).as("row 16g: the read is in flight before the bound").containsOnlyKeys(A);
        await().atMost(TIMEOUT_EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());

        assertThat(world.terminatedSubmits()).as("row 16g: the timeout is a failed read, never the NotFound a sighted pair would be granted on").isEmpty();
    }

    @Test
    void row16h_concurrentTicksOnOneHead_neverTwoReadsInFlight() throws Exception {
        world.answerHeld();

        for (var i = 0; i < RACE_REPETITIONS; i++) {
            await().atMost(EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());
            raceTicks(CONCURRENT_TICKS);
            world.completeAllHeld(InstanceStatus.RUNNING, false);
        }

        assertThat(world.maxOutstanding()).as("row 16h: %d rounds of %d simultaneous ticks, one marker put wins, so one read at a time".formatted(RACE_REPETITIONS,
                                                                                                                                                 CONCURRENT_TICKS))
                                          .isEqualTo(1);
    }

    /// The racing ticks are not awaited: with a held read the winner's promise stays open until the read is completed.
    private void raceTicks(int ticks) throws Exception {
        var gate = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(ticks)) {
            var started = IntStream.range(0, ticks)
                                   .mapToObj(_ -> pool.submit(() -> startThen(gate, () -> world.ctm().e4Recheck())))
                                                    .toList();

            gate.countDown();

            for (var tick : started) {
                tick.get(EXPIRY.toSeconds(), TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void row16c_aNeverCompletingRead_thenActivate_theFirstTickIssuesOne() {
        world.answerHeld();
        world.heldTick();
        var first = world.ctm().e4Issues().get(A);

        world.reactivate();
        world.heldTick();

        assertThat(world.reads()).as("row 16c: the marker of the old tenure is gone, so the new tenure's first tick reads").hasSize(2);
        assertThat(world.ctm().e4Issues().get(A)).as("row 16c: one marker, a fresh issue").isNotNull().isNotSameAs(first);
    }

    @Test
    void row16d_anOldTenuresCompletionAfterTheNewIssue_leavesOneInFlight_andTheNextTickIssuesNone() {
        world.answerHeld();
        world.heldTick();
        world.reactivate();
        world.heldTick();
        var second = world.ctm().e4Issues().get(A);

        world.completeHeld(0, InstanceStatus.TERMINATED, true);

        await().atMost(EXPIRY).during(ABSENT).until(() -> world.ctm().e4Issues().get(A) == second && world.terminatedSubmits().isEmpty());
        world.heldTick();
        assertThat(world.reads()).as("row 16d: the old completion is a no-op: still one in flight, so the next tick issues none").hasSize(2);
    }

    @Test
    void row16e_timeoutReissueThenTheFirstReadsLateAnswer_stillOneInFlight() {
        shortenReadTimeout();
        world.answerHeld();
        world.heldTick();
        await().atMost(TIMEOUT_EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());
        world.heldTick();
        var second = world.ctm().e4Issues().get(A);

        assertThat(second).as("row 16e: the second read is in flight when the first one answers").isNotNull();

        world.completeHeld(0, InstanceStatus.TERMINATED, true);

        await().atMost(EXPIRY).during(ABSENT).until(() -> world.ctm().e4Issues().get(A) == second && world.terminatedSubmits().isEmpty());
        world.heldTick();
        assertThat(world.reads()).as("row 16e: the late answer is dropped: still one in flight, so the next tick issues none").hasSize(2);
    }

    @Test
    void row16f_theIssueRacingTheCompletion_neverTwoInFlight() throws Exception {
        world.answerHeld();

        for (var i = 0; i < RACE_REPETITIONS; i++) {
            await().atMost(EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());
            world.heldTick();
            raceCompletionAgainstATick(world.heldReads() - 1);
            world.completeAllHeld(InstanceStatus.RUNNING, false);
        }

        assertThat(world.maxOutstanding()).as("row 16f: %d races of a tick against the completion of the read in flight, never two reads open at once".formatted(RACE_REPETITIONS))
                                          .isEqualTo(1);
    }

    /// The racing tick is not awaited: with a held read its promise stays open until the read or its timeout completes it.
    private void raceCompletionAgainstATick(int index) throws Exception {
        var gate = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var completion = pool.submit(() -> startThen(gate, () -> world.completeHeld(index, InstanceStatus.RUNNING, false)));
            var tick = pool.submit(() -> startThen(gate, () -> world.ctm().e4Recheck()));

            gate.countDown();
            completion.get(EXPIRY.toSeconds(), TimeUnit.SECONDS);
            tick.get(EXPIRY.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static Unit startThen(CountDownLatch gate, Runnable action) throws InterruptedException {
        gate.await();
        action.run();

        return Unit.unit();
    }

    @Test
    void row18a_grantWhileAIsShownLiveWithItsToken_refusedAndStillPending() {
        world.shownLive(T0);
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.ticks(2);

        assertThat(world.reads()).as("row 18 (a): the read is made on each tick: A stays E4-pending").hasSize(2);
        assertThat(world.terminatedSubmits()).as("row 18 (a): REFUSED_LIVE").isEmpty();
    }

    @Test
    void row18b_grantWhileAIsShownLiveWithUnknownRecordedToken_refused() {
        world.shownLive(0L);
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();

        assertThat(world.reads()).hasSize(1);
        assertThat(world.terminatedSubmits()).as("row 18 (b): an unknown token is not 'different': the node stays live").isEmpty();
    }

    @Test
    void row18c_grantWhileAIsLiveUnderAnotherToken_grants() {
        world.shownLive(T1);
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 18 (c): the leader KNOWS another process runs there: not this entry's process").hasSize(1);
    }

    @Test
    void row21_sightedThenReactivatedThenDeleted_noAnswerInTheNewTenure() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.reactivate();
        world.answerNotFound();

        world.ticks(2);

        assertThat(world.terminatedSubmits()).as("row 21: K carries epoch e+1, the earlier key carries e").isEmpty();
        assertThat(world.reads()).as("row 21: A is E4-pending in the new tenure").hasSize(3);
    }

    @Test
    void row22_failedThenFoundRunningThenDeleted_commitsWithoutAHeldHead() {
        world.answerFailed();
        world.tick();
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 22: the first sighting failed, the second landed, the delete is read: E4 commits").hasSize(1);
    }
}
