// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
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

    // ---- #4414: no order between the reap's E4 read and its terminal handlers; the outcome is the same in both ----
    //
    // The read takes the ledger entry, the committed source, the provider's by-id answer and process liveness; the handlers and the identity
    // retirement remove none of them. Each order is forced by holding the other step, on a chain still pending when the hook is attached.
    // The confirmed rows reap a node with no named source, where the confirmation is the terminal handler's own commit (#4363); r3g pins
    // the named source, where the chain confirms before the hook and the handler adds nothing.

    @Test
    void r3b_confirmedReap_readBeforeTheTerminalHandler_oneTerminalCommit() throws InterruptedException {
        world.watchReapConfirmation();

        readRunsWhileTheHandlerIsHeld(world.holdSourcelessTermination(), Result.success(Unit.unit()));

        assertThat(world.handlersRun()).as("the confirmed handler, once").containsExactly("reapAnswered");
        assertThat(world.retirements()).as("one confirmation commit").isEqualTo(1);
    }

    @Test
    void r3c_confirmedReap_readAfterTheTerminalHandler_oneTerminalCommit() throws InterruptedException {
        world.watchReapConfirmation();

        handlerRunsWhileTheReadIsHeld(world.holdSourcelessTermination(), Result.success(Unit.unit()));

        assertThat(world.ctm().marks().read(A).retryDue()).as("the reap ended confirmed: no retry is due").isFalse();

        assertThat(world.handlersRun()).as("the confirmed handler, once").containsExactly("reapAnswered");
        assertThat(world.retirements()).as("one confirmation commit").isEqualTo(1);
    }

    @Test
    void r3d_failedReap_readBeforeTheTerminalHandler_oneTerminalCommit() throws InterruptedException {
        try (var _ = world.watchReapFailure()) {
            readRunsWhileTheHandlerIsHeld(world.holdFirstListing(), Causes.cause("listing failed").result());
        }

        assertThat(world.handlersRun()).as("the failed handler, once").containsExactly("attemptFailed");
    }

    @Test
    void r3f_failedReap_readAfterTheTerminalHandler_oneTerminalCommit() throws InterruptedException {
        try (var _ = world.watchReapFailure()) {
            handlerRunsWhileTheReadIsHeld(world.holdFirstListing(), Causes.cause("listing failed").result());
        }

        assertThat(world.handlersRun()).as("the failed handler, once").containsExactly("attemptFailed");
    }

    @Test
    void r3e_aReadThatNeverAnswersDoesNotHoldUpTheReap() throws InterruptedException {
        world.watchReapConfirmation();
        var terminated = world.holdSourcelessTermination();
        world.answerHeld();

        world.nodeRemoved(A);
        join(answerFromAnotherThread(terminated, Result.success(Unit.unit())));

        await().atMost(SETTLE).until(() -> world.heldReads() == 1);
        assertThat(world.handlersRun()).as("the terminal handler ran with the read still unanswered").containsExactly("reapAnswered");
        assertThat(world.ctm().e4Issues()).containsKey(A);
        assertThat(world.ctm().marks().read(A).retryDue()).as("the reap ended confirmed, not failed: no retry is due").isFalse();
    }

    @Test
    void r3g_confirmedReapAtANamedSource_isConfirmedOnceByTheChain() throws InterruptedException {
        world.watchReapConfirmation();
        var listed = world.holdFirstListing();
        world.answerHeld();

        world.nodeRemoved(A);
        join(answerFromAnotherThread(listed, Result.success(List.of(info(InstanceStatus.TERMINATED, false)))));

        assertThat(world.retirements()).as("one confirmation commit, made in the chain").isEqualTo(1);
        assertThat(world.handlersRun()).as("the terminal handler retired nothing").isEmpty();
        assertThat(world.ctm().marks().read(A).retryDue()).as("the reap ended confirmed: no retry is due").isFalse();
    }

    /// The terminal handler is held at its first effect until the read has committed.
    private <T> void readRunsWhileTheHandlerIsHeld(Promise<T> pending, Result<T> answer) throws InterruptedException {
        var handler = world.holdTerminalHandler();
        world.applyingSubmits();
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.nodeRemoved(A);
        assertThat(world.reads()).as("the reap is unanswered: nothing was read yet").isEmpty();
        var answering = answerFromAnotherThread(pending, answer);

        awaitEntered(handler);
        await().atMost(SETTLE).until(() -> world.terminatedSubmits().size() == 1);
        assertThat(handler.passed()).as("the terminal handler was still held when the read committed").isFalse();
        handler.release().succeed(Unit.unit());
        join(answering);
        assertOneTerminalCommit();
    }

    /// The read is held before it issues anything until the terminal handler has finished (it runs on the answering thread).
    private <T> void handlerRunsWhileTheReadIsHeld(Promise<T> pending, Result<T> answer) throws InterruptedException {
        var hook = world.holdReapHook();
        world.applyingSubmits();
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.nodeRemoved(A);
        var answering = answerFromAnotherThread(pending, answer);

        awaitEntered(hook);
        join(answering);
        assertThat(world.handlersRun()).as("the terminal handler finished").hasSize(1);
        assertThat(world.reads()).as("and the read was not issued yet").isEmpty();
        assertThat(world.terminatedSubmits()).isEmpty();
        assertThat(hook.passed()).as("the read was still held").isFalse();
        hook.release().succeed(Unit.unit());
        assertOneTerminalCommit();
    }

    private void assertOneTerminalCommit() {
        await().atMost(SETTLE).until(() -> !world.terminatedSubmits().isEmpty() && world.ctm().e4Issues().isEmpty());
        world.tick();
        await().atMost(SETTLE).until(() -> world.ctm().e4Issues().isEmpty());

        assertThat(world.terminatedSubmits()).as("exactly one terminal commit, and a later tick adds none").hasSize(1);
        assertThat(world.ledger().map(DrainLedger::queue).or(List.of())).as("the commit removed the drain").isEmpty();
    }

    private static <T> Thread answerFromAnotherThread(Promise<T> promise, Result<T> answer) {
        return Thread.ofVirtual().start(() -> promise.resolve(answer));
    }

    private static void join(Thread answering) throws InterruptedException {
        assertThat(answering.join(SETTLE)).as("the answering thread finished").isTrue();
    }

    private static void awaitEntered(DrainE4World.HookGate gate) {
        assertThat(gate.entered().await(timeSpan(10).seconds()).isSuccess()).as("the held step ran").isTrue();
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
