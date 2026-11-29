// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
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

/// E4-2 to E4-8, the answer table driven through caller (iv) (#3413 P13a, lane A): R15 rows 1-7, 6a, 11, 12, 15 (the CTMR hop), 16 to 16f (the read marker, G26 r2, replacing the old row 16), 18, 21, 22.
/// Every row drives the process NOT shown live (L1, L2, L3 all false) unless the row says otherwise, so the refusal cannot mask a mutation.
///
/// E4-pending is read as `derive(t) = some(K)` (facts-i3413-p13a.md section R, ruling R-p13a-1): a started head with a derivable key is read on
/// every tick the head has no marker (G26 r2: the map head to issue). Rows 4, 5, 22 depend on it; rows 16 to 16f pin its cost.
///
/// Pairs as in [DrainE4DeriveTest]: the real assertion `@Disabled`, a `_today` tripwire beside it.
class DrainE4AnswerTest {
    private static final String ENABLE = "E4 core landed: enable DrainE4AnswerTest's real tests, delete the _today tripwires";
    /// The bound on a wait for E4's own timeout to fire. [unverified: the named read timeout is lane B's; it must stay under this, or raise it.]
    private static final Duration EXPIRY = Duration.ofSeconds(60);
    /// How long an expected no-op (an old completion) is watched for an effect it must not have.
    private static final Duration ABSENT = Duration.ofMillis(500);
    private static final int RACE_REPETITIONS = 200;
    private static final String DEFAULT_READ = read(SourceName.DEFAULT.value(), ID);

    private DrainE4World world;

    @BeforeEach
    void setUp() {
        world = DrainE4World.drainE4World();
        world.activate();
        world.notShownLive();
        world.startedHead(T0, KIND, ID);
    }

    @AfterEach
    void tearDown() {
        world.ctm().deactivate();
    }

    @Disabled("lane B: enable with E4-4; mutation: require NotFound only")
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

    @Disabled("lane B: enable with E4-4; mutation: read status Terminated alone")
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

    @Disabled("lane B: enable with E4-4; mutation: grant on any Found")
    @Test
    void row3_foundRunning_noGrantButSeen() {
        world.answerFound(InstanceStatus.RUNNING, false);

        world.tick();

        assertThat(world.reads()).hasSize(1);
        assertThat(world.terminatedSubmits()).as("row 3: an unlabelled running instance is not a grant").isEmpty();
    }

    @Disabled("lane B: enable with E4-4 and R-p13a-1; mutation: drop the sighting record")
    @Test
    void row4_notFoundAfterASightingUnderTheSameEntry_grants() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 4: K is in S, NotFound grants (needs the head read again: R-p13a-1)").hasSize(1);
    }

    @Disabled("lane B: enable with E4-4; mutation: drop the seen-before guard (E4 while T0 may run)")
    @Test
    void row5_notFoundNeverSeen_noAnswer() {
        world.answerNotFound();

        world.ticks(2);

        assertThat(world.reads()).as("row 5: the read is made").isNotEmpty();
        assertThat(world.terminatedSubmits()).as("row 5: a wrong id answers NotFound for any non-live id; no sighting, no grant").isEmpty();
    }

    @Disabled("lane B: enable with E4-4; mutation: key the sighting without the source")
    @Test
    void row6_notFoundForAPairSeenAtAnotherSource_noAnswer() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.committedSource(Option.some(OTHER_SOURCE));
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 6: the sighting was made at the default source").isEmpty();
    }

    @Disabled("lane B: enable with E4-4; mutation: drop processToken from K at the membership check")
    @Test
    void row6a_notFoundForAReusedNameUnderANewToken_noAnswer() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.replaceEntry(T1);
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 6a: E1's sighting (T0) never vouches for E2 (T1)").isEmpty();
    }

    @Disabled("lane B: enable with E4-4; mutation: treat Failed as NotFound")
    @Test
    void row7_failed_noAnswer() {
        world.answerFailed();

        world.ticks(2);

        assertThat(world.reads()).hasSize(2);
        assertThat(world.terminatedSubmits()).as("row 7: a provider error is not a termination").isEmpty();
    }

    @Disabled("lane B: enable with E4-6; mutation: drop E4's token comparison (the later entry ends)")
    @Test
    void row11_entryReplacedDuringTheRead_noSubmitCarriesTheOldToken() {
        world.answerWith(_ -> {
            world.replaceEntry(T1);
            return Promise.success(info(InstanceStatus.TERMINATED, true));
        });

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 11: no submit carries token T0 against the T1 entry").noneMatch(submit -> submit.token() == T0);
    }

    @Disabled("lane B: enable with E4-4 and E4-9; mutation: route through recheckMarked or reapRetired")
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

    @Disabled("lane B: enable with E4-2; mutation: byIdFailure maps every cause to Failed or to NotFound")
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

    @Disabled("lane B: enable with E4-9 (M1, M2); mutation: issue a read on every tick, marker or not")
    @Test
    void row16_aReadHeldOpenAcrossThreeTicks_issuesOne() {
        world.answerHeld();

        world.heldTick();
        world.heldTick();
        world.heldTick();

        assertThat(world.reads()).as("row 16: the first tick issues the read, the marker makes the next two skip").containsExactly(DEFAULT_READ);
        assertThat(world.ctm().e4Issues()).as("row 16: one marker, for A").containsOnlyKeys(A);
    }

    @Disabled("lane B: enable with E4-9 (M1, M3); mutation: no timeout on the read, or the timeout does not remove the marker")
    @Test
    void row16b_aNeverCompletingRead_thenTheTimeout_theNextTickIssuesOne() {
        world.answerHeld();
        world.heldTick();
        var first = world.ctm().e4Issues().get(A);

        await().atMost(EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());
        world.heldTick();

        assertThat(world.reads()).as("row 16b: the timed-out read is replaced by exactly one more").hasSize(2).containsOnly(DEFAULT_READ);
        assertThat(world.ctm().e4Issues().get(A)).as("row 16b: the new marker is a fresh issue").isNotNull().isNotSameAs(first);
    }

    @Disabled("lane B: enable with E4-8 and E4-9 (M4); mutation: activate clears the sightings but not the issue map")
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

    @Disabled("lane B: enable with E4-9 (M3, M5); mutation: the completion removes by head alone, not remove(head, issue)")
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

    @Disabled("lane B: enable with E4-9 (M3, M5); mutation: the late answer of a timed-out read completes the read of the new issue")
    @Test
    void row16e_timeoutReissueThenTheFirstReadsLateAnswer_stillOneInFlight() {
        world.answerHeld();
        world.heldTick();
        await().atMost(EXPIRY).until(() -> world.ctm().e4Issues().isEmpty());
        world.heldTick();
        var second = world.ctm().e4Issues().get(A);

        world.completeHeld(0, InstanceStatus.TERMINATED, true);

        await().atMost(EXPIRY).during(ABSENT).until(() -> world.ctm().e4Issues().get(A) == second && world.terminatedSubmits().isEmpty());
        world.heldTick();
        assertThat(world.reads()).as("row 16e: the late answer is dropped: still one in flight, so the next tick issues none").hasSize(2);
    }

    @Disabled("lane B: enable with E4-9 (M1, M3); mutation: get-then-put instead of putIfAbsent, or the marker removed before the completion is processed")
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

    @Disabled("lane B: enable with E4-5; mutation: drop the refusal")
    @Test
    void row18a_grantWhileAIsShownLiveWithItsToken_refusedAndStillPending() {
        world.shownLive(T0);
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.ticks(2);

        assertThat(world.reads()).as("row 18 (a): the read is made on each tick: A stays E4-pending").hasSize(2);
        assertThat(world.terminatedSubmits()).as("row 18 (a): REFUSED_LIVE").isEmpty();
    }

    @Disabled("lane B: enable with E4-5; mutation: drop the refusal")
    @Test
    void row18b_grantWhileAIsShownLiveWithUnknownRecordedToken_refused() {
        world.shownLive(0L);
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();

        assertThat(world.reads()).hasSize(1);
        assertThat(world.terminatedSubmits()).as("row 18 (b): an unknown token is not 'different': the node stays live").isEmpty();
    }

    @Disabled("lane B: enable with E4-5; mutation: make the refusal NodeId-only")
    @Test
    void row18c_grantWhileAIsLiveUnderAnotherToken_grants() {
        world.shownLive(T1);
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 18 (c): the leader KNOWS another process runs there: not this entry's process").hasSize(1);
    }

    @Disabled("lane B: enable with E4-8; mutation: drop the clear AND the epoch from K (each alone stays green)")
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

    @Disabled("lane B: enable with E4-9 and R-p13a-1; mutation: require DRAIN_HEAD_HELD for E4-pending")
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

    // ---- tripwires: today nothing is read or submitted, with the valid started head of setUp as the control ----

    @Test
    void rows1to7_today_nothingIsReadOrSubmitted() {
        world.assertUnwiredToday(ENABLE + " (rows 1-7, 6a)");
    }

    @Test
    void rows11to12_today_nothingIsReadOrSubmitted() {
        world.assertUnwiredToday(ENABLE + " (rows 11, 12)");
    }

    @Test
    void row15_today_nothingIsReadOrSubmitted() {
        world.assertUnwiredToday(ENABLE + " (row 15)");
    }

    @Test
    void rows16to16f_today_noReadIsHeldAndNoMarkerIsPut() {
        world.answerHeld();

        world.assertUnwiredToday(ENABLE + " (rows 16 to 16f)");

        assertThat(world.heldReads()).as("E4 is unwired: no read is handed out, held or not. One is handed out now: " + ENABLE + " (rows 16 to 16f)").isZero();
    }

    @Test
    void rows18to22_today_nothingIsReadOrSubmitted() {
        world.shownLive(T0);
        world.assertUnwiredToday(ENABLE + " (rows 18, 21, 22)");
    }
}
