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
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T1;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.info;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The callers of E4 and the epoch rows (#3413 P13a, lane A): R3, R8, R10, R12 (the reap hook of caller (iii) and the tick of caller (iv)) and
/// R15 row 23 arms (a) to (d) (a read that straddles a re-activation).
///
/// Caller (iii) is driven by the production trigger, `onMembershipDecision(nodeRemoved(A))`, with A not shown live (L1-L3 false) and the lifecycle
/// double's `instancesForNode` answering the scripted listing. [verified: R3's first enable on host (ticket 1795980440588916037-3582845): the drive reaches `reapOf`'s end for a node the observer never saw, once the world wires the retirement check; R12 drives caller (iv) because an auto-heal-disabled reap is held before `reapOf`.]
class DrainE4CallersTest {
    private static final Duration SETTLE = Duration.ofSeconds(10);
    /// How long a held hook is watched for a terminal handler that overtakes it.
    private static final Duration HELD = Duration.ofSeconds(1);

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

    @Test
    void r3_reapUnconfirmedWhileTheByIdReadShowsRunning_noTerminatedInput() {
        world.listing(List.of(info(InstanceStatus.RUNNING, false)));
        world.answerFound(InstanceStatus.RUNNING, false);

        world.nodeRemoved(A);

        world.awaitReapRead();
        assertThat(world.terminatedSubmits()).as("R3: the reap's end triggers a read that answers Found(running): no TERMINATED input").isEmpty();
    }

    @Test
    void r3b_theReapsReadIsIssuedBeforeTheTerminalHandlersRun() {
        var readsAtRetirement = world.readsSeenByRetirement();
        world.listing(List.of(info(InstanceStatus.TERMINATED, false)));
        world.answerFound(InstanceStatus.TERMINATED, false);

        world.nodeRemoved(A);

        await().atMost(Duration.ofSeconds(10)).until(() -> readsAtRetirement.get() >= 0);
        assertThat(readsAtRetirement.get()).as("the hook is ahead of reapConfirmed: its read was issued before the retirement ran").isEqualTo(1);
    }

    // ---- #4414: the read is ISSUED before a terminal handler runs, on a chain that is still pending when the hook is attached ----

    @Test
    void r3c_confirmedReap_theTerminalHandlerDoesNotOvertakeTheHook() {
        var retirements = world.readsAtEveryRetirement();
        var listed = world.holdFirstListing();
        var hook = world.holdReapHook();
        world.answerFound(InstanceStatus.TERMINATED, false);

        world.nodeRemoved(A);
        answerFromAnotherThread(listed, Result.success(List.of(info(InstanceStatus.TERMINATED, false))));

        awaitEntered(hook);
        await().during(HELD).atMost(SETTLE).until(() -> retirements.size() == 1);
        hook.release().succeed(Unit.unit());
        await().atMost(SETTLE).until(() -> retirements.size() == 2);
        assertThat(retirements).as("in-chain retirement, then reapConfirmed's in the terminal handler, after the read").containsExactly(0, 1);
    }

    @Test
    void r3d_failedReap_theTerminalHandlerDoesNotOvertakeTheHook() {
        var listed = world.holdFirstListing();
        var hook = world.holdReapHook();
        world.answerFound(InstanceStatus.RUNNING, false);

        world.nodeRemoved(A);
        answerFromAnotherThread(listed, Causes.cause("listing failed").result());

        awaitEntered(hook);
        // reapUnconfirmed's effect is the retry it schedules, and the retry lists again.
        await().during(HELD).atMost(SETTLE).until(() -> world.readsAtListings().size() == 1);
        hook.release().succeed(Unit.unit());
        await().atMost(SETTLE).until(() -> world.readsAtListings().size() == 2);
        assertThat(world.readsAtListings()).as("the retry of reapUnconfirmed starts after the read").containsExactly(0, 1);
    }

    @Test
    void r3e_aReadThatNeverAnswersDoesNotHoldUpTheReap() {
        var retirements = world.readsAtEveryRetirement();
        var listed = world.holdFirstListing();
        world.answerHeld();

        world.nodeRemoved(A);
        answerFromAnotherThread(listed, Result.success(List.of(info(InstanceStatus.TERMINATED, false))));

        await().atMost(SETTLE).until(() -> retirements.size() == 2);
        assertThat(world.heldReads()).as("the read was issued and is still unanswered").isEqualTo(1);
        assertThat(world.ctm().e4Issues()).containsKey(A);
        assertThat(world.ctm().failedReaps()).as("the reap ended confirmed, not failed").isEmpty();
    }

    private static <T> void answerFromAnotherThread(Promise<T> promise, Result<T> answer) {
        Thread.ofVirtual().start(() -> promise.resolve(answer));
    }

    private static void awaitEntered(DrainE4World.HookGate hook) {
        assertThat(hook.entered().await(timeSpan(10).seconds()).isSuccess()).as("the reap hook ran").isTrue();
    }

    // ---- R8, R12: AWS shutting-down, then the by-id read answers terminated ----

    @Test
    void r8_shuttingDownIsNotAGrant_thenTerminatedOnTheNextTickCommits() {
        world.listing(List.of(info(InstanceStatus.TERMINATED, false)));
        world.answerFound(InstanceStatus.TERMINATED, false);

        world.nodeRemoved(A);
        world.awaitReapRead();
        assertThat(world.terminatedSubmits()).as("R8: poweredOff fails, no E4").isEmpty();

        world.answerFound(InstanceStatus.TERMINATED, true);
        world.tick();

        assertThat(world.terminatedSubmits()).as("R8: the next tick reads poweredOff=true and E4 commits").hasSize(1);
    }

    @Test
    void r12_shuttingDownReReadWithAutoHealDisabled_commitsOnTheTick() {
        world.disableAutoHeal();
        world.listing(List.of(info(InstanceStatus.TERMINATED, false)));
        world.answerFound(InstanceStatus.TERMINATED, false);
        world.nodeRemoved(A);
        world.tick();
        assertThat(world.terminatedSubmits()).as("R12: poweredOff false at the first tick, no E4").isEmpty();

        world.answerFound(InstanceStatus.TERMINATED, true);
        world.tick();

        assertThat(world.terminatedSubmits()).as("R12: E4 commits after the tick with auto-heal disabled (reapMayProceed false)").hasSize(1);
        assertThat(world.terminations()).as("R12: zero terminateNode calls, the gated reap and the tick alike").isZero();
    }

    // ---- R10: the by-id read, not the label ----

    @Test
    void r10_labelledListingEmpty_byIdFoundThenNotFound_commits() {
        world.sourceKind(Result.success("aws"));
        world.startedHead(T1, "aws", ID);
        world.listing(List.of());
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        assertThat(world.terminatedSubmits()).as("R10: Found(running) by id: seen, no E4").isEmpty();

        world.answerNotFound();
        world.tick();

        assertThat(world.terminatedSubmits()).as("R10: i-1 deleted, NotFound by id after a sighting: E4 commits").hasSize(1);
    }

    // ---- row 23: a read that straddles a re-activation ----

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

    @Test
    void row23e_aReactivationThenASightingAndANotFound_theNewTenureCommits() {
        world.reactivate();
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        world.answerNotFound();

        world.tick();

        assertThat(world.terminatedSubmits()).as("row 23 (e): the sighting is made in the tenure the key was made in, so its NotFound grants").hasSize(1);
        assertThat(world.submitEpochs()).as("row 23 (e): the submit is keyed by the new tenure").containsExactly(world.ctm().drainTenure());
    }

    @Test
    void row23f_aReadCompletesAfterDeactivation_noSightingIsWritten() {
        world.answerHeld();
        world.heldTick();
        world.ctm().deactivate();

        world.completeHeld(0, InstanceStatus.TERMINATED, true);

        assertThat(world.ctm().e4Sightings()).as("row 23 (f): the completion finds its marker (only activate clears it), the tenure guard writes no sighting").isEmpty();
        assertThat(world.submits()).as("row 23 (f): zero submits").isEmpty();
    }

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

    @Test
    void row23c_entryChangesBetweenReadAndSubmit_zeroSubmits() {
        world.answerWith(_ -> {
            world.replaceEntry(T1);
            return Promise.success(info(InstanceStatus.TERMINATED, true));
        });

        world.tick();

        assertThat(world.submits()).as("row 23 (c): K' != K at the submit, the submit COUNT is zero, not only Unchanged").isEmpty();
    }

    @Test
    void row23d_reactivationBetweenTheRefusalAndTheSubmit_zeroSubmitsKeyedByTheOldEpoch() {
        var epochBefore = new AtomicLong(world.ctm().drainTenure());
        world.answerFound(InstanceStatus.TERMINATED, true);
        world.onLivenessAsked(world::reactivate);

        world.tick();

        assertThat(world.livenessAsks()).as("row 23 (d): E4-5 asked once, so the double ran the re-activation").isPositive();
        assertThat(world.submitEpochs()).as("row 23 (d): zero submits whose key carries epoch e").doesNotContain(epochBefore.get());
    }
}
