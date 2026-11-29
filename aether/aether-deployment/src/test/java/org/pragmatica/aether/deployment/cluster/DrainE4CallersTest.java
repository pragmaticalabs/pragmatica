// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T1;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.info;

/// The callers of E4 and the epoch rows (#3413 P13a, lane A): R3, R8, R10, R12 (the reap hook of caller (iii) and the tick of caller (iv)) and
/// R15 row 23 arms (a) to (d) (a read that straddles a re-activation).
///
/// Caller (iii) is driven by the production trigger, `onMembershipDecision(nodeRemoved(A))`, with A not shown live (L1-L3 false) and the lifecycle
/// double's `instancesForNode` answering the scripted listing. [unverified: that drive reaches `reapOf`'s end for a node the observer never saw; the
/// first enable of R3 proves it, and a red there that reads zero is the drive, not the hook.]
///
/// Pairs as in [DrainE4DeriveTest]: the real assertion `@Disabled`, a `_today` tripwire beside it.
class DrainE4CallersTest {
    private static final String ENABLE = "E4 core landed: enable DrainE4CallersTest's real tests, delete the _today tripwires";
    private static final Duration REAP = Duration.ofSeconds(10);
    private static final Duration SETTLE = Duration.ofMillis(800);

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

    // ---- R3: a termination requested and not confirmed ----

    @Disabled("lane B: enable with caller (iii); mutation: build a TERMINATED input in reapConfirmed or on the EXTERNAL arm")
    @Test
    void r3_reapUnconfirmedWhileTheByIdReadShowsRunning_noTerminatedInput() {
        world.listing(List.of(info(InstanceStatus.RUNNING, false)));
        world.answerFound(InstanceStatus.RUNNING, false);

        world.nodeRemoved(A);

        await().atMost(REAP).until(() -> !world.reads().isEmpty());
        assertThat(world.terminatedSubmits()).as("R3: the reap's end triggers a read that answers Found(running): no TERMINATED input").isEmpty();
    }

    @Test
    void r3_today_theReapEndMakesNoRead() {
        world.listing(List.of(info(InstanceStatus.RUNNING, false)));
        world.answerFound(InstanceStatus.RUNNING, false);

        world.nodeRemoved(A);

        await().during(SETTLE).atMost(REAP).until(() -> world.reads().isEmpty());
        assertThat(world.terminatedSubmits()).as("E4 is unwired: no hook after reapOf. It reads now: " + ENABLE + " (R3)").isEmpty();
    }

    // ---- R8, R12: AWS shutting-down, then the by-id read answers terminated ----

    @Disabled("lane B: enable with caller (iii) and (iv); mutation: read allTerminated instead of poweredOff at the submit")
    @Test
    void r8_shuttingDownIsNotAGrant_thenTerminatedOnTheNextTickCommits() {
        world.listing(List.of(info(InstanceStatus.TERMINATED, false)));
        world.answerFound(InstanceStatus.TERMINATED, false);

        world.nodeRemoved(A);
        await().atMost(REAP).until(() -> !world.reads().isEmpty());
        assertThat(world.terminatedSubmits()).as("R8: poweredOff fails, no E4").isEmpty();

        world.answerFound(InstanceStatus.TERMINATED, true);
        world.tick();

        assertThat(world.terminatedSubmits()).as("R8: the next tick reads poweredOff=true and E4 commits").hasSize(1);
    }

    @Disabled("lane B: enable with caller (iii) and (iv); mutation: route the tick through reapMayProceed")
    @Test
    void r12_shuttingDownReReadWithAutoHealDisabled_commitsOnTheTick() {
        world.disableAutoHeal();
        world.listing(List.of(info(InstanceStatus.TERMINATED, false)));
        world.answerFound(InstanceStatus.TERMINATED, false);
        world.nodeRemoved(A);
        await().atMost(REAP).until(() -> !world.reads().isEmpty());

        world.answerFound(InstanceStatus.TERMINATED, true);
        world.tick();

        assertThat(world.terminatedSubmits()).as("R12: E4 commits after the tick with auto-heal disabled (reapMayProceed false)").hasSize(1);
        assertThat(world.terminations()).as("R12: the tick terminates nothing").isLessThanOrEqualTo(1);
    }

    @Test
    void r8r12_today_theReapEndMakesNoRead() {
        world.listing(List.of(info(InstanceStatus.TERMINATED, false)));
        world.answerFound(InstanceStatus.TERMINATED, false);

        world.nodeRemoved(A);

        await().during(SETTLE).atMost(REAP).until(() -> world.reads().isEmpty());
        world.assertUnwiredToday(ENABLE + " (R8, R12)");
    }

    // ---- R10: the by-id read, not the label ----

    @Disabled("lane B: enable with E4-2 and (iv); mutation: read by label instead of by id")
    @Test
    void r10_labelledListingEmpty_byIdFoundThenNotFound_commits() {
        world.startedHead(T1, "aws", ID);
        world.listing(List.of());
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        assertThat(world.terminatedSubmits()).as("R10: Found(running) by id: seen, no E4").isEmpty();

        world.answerNotFound();
        world.tick();

        assertThat(world.terminatedSubmits()).as("R10: i-1 deleted, NotFound by id after a sighting: E4 commits").hasSize(1);
    }

    @Test
    void r10_today_nothingIsRead() {
        world.assertUnwiredToday(ENABLE + " (R10)");
    }

    // ---- row 23: a read that straddles a re-activation ----

    @Disabled("lane B: enable with E4-3; mutation: drop the epoch check (E4-3, E4-6 and the epoch in K)")
    @Test
    void row23a_readCompletesAfterReactivation_noWriteNoSubmit() {
        world.answerWith(_ -> {
            world.reactivate();
            return Promise.success(info(InstanceStatus.TERMINATED, true));
        });

        world.tick();

        assertThat(world.ctm().e4Sightings()).as("row 23 (a): zero sightings written after the clear").isEmpty();
        assertThat(world.terminatedSubmits()).as("row 23 (a): zero submits").isEmpty();
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        assertThat(world.reads()).as("row 23 (a): A is E4-pending in e+1").hasSize(2);
    }

    @Disabled("lane B: enable with E4-3; mutation: drop the epoch check (the late write lands after the clear)")
    @Test
    void row23b_foundRunningLandsAfterReactivation_theNextTicksNotFoundIsNoAnswer() {
        world.answerWith(_ -> {
            world.reactivate();
            return Promise.success(info(InstanceStatus.RUNNING, false));
        });
        world.tick();
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 23 (b): K of e+1 is not in S, so NotFound is no answer").isEmpty();
    }

    @Disabled("lane B: enable with E4-6; mutation: drop E4-6's re-derivation (apply would refuse it; the count is the red)")
    @Test
    void row23c_entryChangesBetweenReadAndSubmit_zeroSubmits() {
        world.answerWith(_ -> {
            world.replaceEntry(T1);
            return Promise.success(info(InstanceStatus.TERMINATED, true));
        });

        world.tick();

        assertThat(world.submits()).as("row 23 (c): K' != K at the submit, the submit COUNT is zero, not only Unchanged").isEmpty();
    }

    @Disabled("lane B: enable with E4-6; mutation: re-derive K' at E4-6 without the epoch")
    @Test
    void row23d_reactivationBetweenTheRefusalAndTheSubmit_zeroSubmitsKeyedByTheOldEpoch() {
        var epochBefore = new AtomicLong(world.ctm().drainTenure());
        world.answerFound(InstanceStatus.TERMINATED, true);
        world.onLivenessAsked(world::reactivate);

        world.tick();

        assertThat(world.livenessAsks()).as("row 23 (d): E4-5 asked once, so the double ran the re-activation").isPositive();
        assertThat(world.submitEpochs()).as("row 23 (d): zero submits whose key carries epoch e").doesNotContain(epochBefore.get());
    }

    @Test
    void row23_today_nothingStraddlesBecauseNothingReads() {
        world.assertUnwiredToday(ENABLE + " (row 23 (a)-(d))");
    }
}
