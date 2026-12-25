// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.lang.annotation.Target;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Retention;
import java.lang.annotation.ElementType;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.lang.Contract;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import static org.pragmatica.aether.deployment.cluster.CtmTenureWorld.ClearOutcome.clearOutcome;
import static org.pragmatica.aether.deployment.cluster.CtmTenureWorld.Fence;
import static org.pragmatica.aether.deployment.cluster.CtmTenureWorld.PEER_D;
import static org.pragmatica.aether.deployment.cluster.CtmTenureWorld.PEER_E;
import static org.pragmatica.aether.deployment.cluster.CtmTenureWorld.PEER_F;
import static org.pragmatica.aether.deployment.cluster.CtmTenureWorld.PEER_G;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;


/// G21 (#3413): one tenure read per decision, from guard to act. Each test drives a tenure change between the guard and the act of one
/// chain (a [HookedCell] fires it right after the guard's read) and asserts the act did not run on the new tenure.
///
/// Chain A: the grace expiry of a drain. `reapOwned` fences on `holds(entry.epoch())`; `reapForReason` hands the epoch down; the act is
/// `reapDrainedNode`.
///
/// Chains B1, B2, C1 and C2 take the same shape, and the act is a lifecycle call for the node (a listing for its reap, a termination), recorded by
/// the world's lifecycle double: B1 `recheckDeferredReap` -> `reapUnlessLive` -> `terminateDeparted`; B2 `terminateOrphans` -> `terminateOrphan` ->
/// `terminateDeparted`; C1 `confirmedReap` -> `gatedReap` -> `reapOf` -> `reapRetiredIn`; C2 `recheckUnconfirmed` -> `recheckMarked` -> `reapRetiredIn`.
/// Each test runs an undisturbed chain of the same shape first (its control), then the disturbed one.
///
/// Chains D1, D2, D3 and E act on the worker topology and the formation, and the act is a reconciliation pass (the placement reconciler is reached) or the
/// end of a formation: D1 `pollWorkerTopology` -> `reconcileWorkerTopologyIn`; D2 `completeWorkerReconcilePass` -> `reconcileWorkerTopologyIn`; D3 `activate`
/// -> `reconcileWorkerTopologyIn` and `startWorkerTopologyPolling`; E `activate` -> `activateWithFormation` -> timer -> `checkFormationComplete`.
///
/// The F3 pairs are a fence on the first line of a method and the act it then performs on the epoch it read: `reapDrainedNode`, `surplusTrimGraceExpired` and
/// `terminateDeparted`. The code before the fix already captured the epoch once there, so these tests pass on it and on the fix alike: what they pin is the
/// epoch staying fenced, a later edit that reads the tenure again for the act turns them red.
///
/// Chains F1-F7 (#4138) put the tenure change inside an ASYNC step of `reapRetiredIn`'s chain instead of after a tenure read: the step is issued under
/// e, the tenure is replaced while it is pending (the world's lifecycle double holds it), and then it answers. The act after the step must re-check
/// the tenure there, at the act: F1 the listing -> `terminateNode`; F2 the listing after the terminate -> the confirmation (`reapConfirmed`, which
/// retires the directive and departure record); F3 an external node's `releaseExternal` -> the confirmation; F4 the last attempt of the bounded
/// retries -> `reapUnconfirmed`'s mark and operator event; F5 an instance's termination -> the listing after it (`terminateThenConfirm`), which asks the
/// provider nothing under e+1; F6 the mark re-check's listing -> its failure handler's second warning (`operatorOnlyOnceAbsent`); F7 a sourceless
/// node's termination by id -> the confirmation in `reapOf`'s success answer. The incarnation check that follows each step does not stand in for it:
/// activation clears the incarnations, so a node that joined before tenure e is incarnation 0 in e and in e+1 alike. Each row asserts an ABSENCE only
/// after the fence of the node has answered: the world waits for the DEBUG line the fence logs when it drops the stale continuation, and a fence that
/// never answers fails the row on that wait, naming the node, not on a count read too early.
class CtmTenureInterleavingTest {
    /// The rows that park a scheduler thread run on real time, as a parked thread is never quiet; every other row holds the controlled clock.
    @RegisterExtension
    final ClockUnlessParking clock = new ClockUnlessParking();

    private CtmTenureWorld world;

    @BeforeEach
    void setUp() {
        world = CtmTenureWorld.ctmTenureWorld(clock.held);
        world.activateForDrains();
    }

    @AfterEach
    void tearDown() {
        world.close();
    }

    @Test
    void chainA_tenureReplacedBetweenReapOwnedFenceAndReapDrainedNodeAct_noReapInTheNewTenure() {
        world.drainAndAwaitReap(PEER_E);
        var reaps = world.reapsAfterReplacementAtTheFence(PEER_D);

        assertThat(reaps).as("the act ran on the tenure the fence checked (e) and found gone; it must not reap under e+1. "
                            + "Control: an undisturbed drain of the same shape reaped once")
                  .isZero();
    }

    @Test
    void chainB1_tenureReplacedBetweenDeferredRecheckFenceAndTerminateDepartedAct_noActInTheNewTenure() {
        world.deferredReapRunsToTheAct(PEER_E);
        var acts = world.actsAfterReplacementAtDeferredRecheck(PEER_D);

        assertThat(acts).as("the act ran on the tenure the fence checked (e) and found gone; it must not terminate under e+1. "
                           + "Control: an undisturbed deferred reap of the same shape acted once SWIM cleared")
                  .isZero();
    }

    @Test
    void chainB2_tenureReplacedBetweenTerminateOrphansGuardAndTerminateOrphanAct_noActInTheNewTenure() {
        world.orphanReplayRunsToTheAct(PEER_E);
        var acts = world.actsAfterReplacementAtOrphanGuard(PEER_D);

        assertThat(acts).as("the act ran on the tenure the guard checked (e) and found gone; it must not terminate under e+1. "
                           + "Control: an undisturbed replay of the same shape terminated the orphan")
                  .isZero();
    }

    @Test
    void chainB1_deactivatedDuringTheDeferral_theRecheckRunsNoPass() {
        var passes = world.passesAfterDeactivationDuringTheDeferral(PEER_D);

        assertThat(passes).as("the pass that was reading the evidence of life ends its own way; its re-check finds the tenure gone and runs no pass")
                  .isEqualTo(1);
    }

    @Test
    void chainB2_nodeJoinedBetweenTheSecondReadAndTheTerminate_noActOnTheNewIncarnation() {
        world.orphanReplayRunsToTheAct(PEER_E);
        var acts = world.actsAfterAJoinBehindTheSecondOrphanRead(PEER_D);

        assertThat(acts).as("the second read was of the earlier incarnation; the terminate must not act on the one that joined since. "
                           + "Control: an undisturbed replay of the same shape terminated the orphan")
                  .isZero();
    }

    @Test
    void chainB2_nodeJoinedBetweenTheLifeReadAndThePark_faultyOfTheNewIncarnationStartsNoReap() {
        world.replayParkedReapRunsToTheAct(PEER_E);
        var acts = world.actsOfFaultyAfterAJoinBehindTheReplaysPark(PEER_D);

        assertThat(acts).as("the park was decided for the earlier incarnation; a FAULTY of the one that joined since must not start its reap. "
                           + "Control: without the join the parked reap was re-armed and acted")
                  .isZero();
    }

    @Test
    void chainC1_tenureReplacedBetweenConfirmedReapFenceAndReapRetiredAct_noActInTheNewTenure() {
        world.confirmedReapRunsToTheAct(PEER_E);
        var acts = world.actsAfterReplacementAtConfirmedReap(PEER_D);

        assertThat(acts).as("the act ran on the tenure the fence checked (e) and found gone; it must not list or terminate under e+1. "
                           + "Control: an undisturbed confirmed reap of the same shape acted")
                  .isZero();
    }

    @Test
    void chainC1_staleChainReadsTheFenceBeforeTheChainUnderTest_hookStillRunsAtTheFenceOfTheChainUnderTest() {
        world.confirmedReapRunsToTheAct(PEER_E);
        var acts = world.actsAfterReplacementAtConfirmedReapAfterRivalRead(PEER_D, PEER_E);

        assertThat(world.hookRanOnTheChainUnderTest()).as("the replacement ran at the fence of another chain (a retry of the control's reap), not at the fence of the "
                                                         + "chain under test; the act then ran on a tenure nothing replaced (#4054)")
                  .isTrue();
        assertThat(acts).as("the act ran on the tenure the fence checked (e) and found gone; it must not list or terminate under e+1")
                  .isZero();
    }

    @Test
    void chainC2_tenureReplacedBetweenRecheckUnconfirmedFenceAndRecheckMarkedAct_noActInTheNewTenure() {
        world.markedNodeIsRechecked(PEER_E);
        var acts = world.actsAfterReplacementAtMarkRecheck(PEER_D);

        assertThat(acts).as("the act ran on the tenure the fence checked (e) and found gone; it must not list or terminate under e+1. "
                           + "Control: an undisturbed re-check of a marked node acted")
                  .isZero();
    }

    @Test
    void chainD1_tenureReplacedBetweenPollFenceAndReconcileAct_noPassInTheNewTenure() {
        world.workerPollRunsAPass();
        var passes = world.workerPassesAfterReplacementAtPoll();

        assertThat(passes).as("the act ran on the tenure the poll's fence checked (e) and found gone; it must not run a pass under e+1. "
                             + "Control: an undisturbed poll of the same shape ran a pass")
                  .isZero();
    }

    @Test
    void chainD2_tenureReplacedBetweenPassCompletionFenceAndReplayAct_noPassInTheNewTenure() {
        world.missedTriggerIsReplayed();
        var passes = world.workerPassesAfterReplacementAtPassCompletion();

        assertThat(passes).as("the replay ran on the tenure the completion's fence checked (e) and found gone; it must not run a pass under e+1. "
                             + "Control: an undisturbed completion of the same shape replayed the missed trigger")
                  .isZero();
    }

    @Test
    void chainD3_tenureReplacedBetweenActivationAndItsFirstTenureRead_noPassInTheNewTenure() {
        world.activationRunsAWorkerPass();
        var passes = world.workerPassesAfterReplacementAtActivation();

        assertThat(passes).as("the activation acted on the tenure it began (e) and found it gone; it must not run a pass under e+1. "
                             + "Control: an undisturbed activation of the same shape ran a pass")
                  .isZero();
    }

    @Test
    @ParksTheScheduler
    void chainE_tenureReplacedBetweenFormationTimerFireAndItsFence_noFormationEndInTheNewTenure() {
        world.formationCompletesUndisturbed();
        var ends = world.formationActsAfterReplacementAtTimer();

        assertThat(ends).as("the timer of the first activation (e) ended the formation of the tenure that replaced it (e+1), before that tenure's own timer. "
                           + "Control: an undisturbed formation of the same shape ended at its timer")
                  .isZero();
    }

    @Test
    void pairReapDrainedNode_tenureReplacedBetweenFenceAndTerminateDrainedAct_noActInTheNewTenure() {
        world.reapRunsToTheAct(Fence.DRAINED_NODE, PEER_E, false);
        var acts = world.actsAfterReplacementAt(Fence.DRAINED_NODE, PEER_D, false);

        assertThat(acts).as("terminateDrained read the tenure again instead of the epoch the fence checked (e); it must not act under e+1. "
                           + "Control: an undisturbed drain of the same shape acted")
                  .isZero();
    }

    @Test
    void pairReapDrainedNode_tenureReplacedBetweenFenceAndParkRefusedReapAct_noActInTheNewTenure() {
        world.reapRunsToTheAct(Fence.DRAINED_NODE, PEER_F, true);
        var acts = world.actsAfterReplacementAt(Fence.DRAINED_NODE, PEER_G, true);

        assertThat(acts).as("parkRefusedReap read the tenure again instead of the epoch the fence checked (e); its retry must not act under e+1. "
                           + "Control: an undisturbed refused reap of the same shape was retried and acted")
                  .isZero();
    }

    @Test
    void pairSurplusTrimGraceExpired_tenureReplacedBetweenFenceAndReapUnlessLiveAct_noActInTheNewTenure() {
        world.reapRunsToTheAct(Fence.SURPLUS_TRIM, PEER_E, false);
        var acts = world.actsAfterReplacementAt(Fence.SURPLUS_TRIM, PEER_D, false);

        assertThat(acts).as("reapUnlessLive read the tenure again instead of the epoch the fence checked (e); it must not act under e+1. "
                           + "Control: an undisturbed surplus trim of the same shape acted")
                  .isZero();
    }

    @Test
    void pairTerminateDeparted_tenureReplacedBetweenFenceAndTerminateRetiredAct_noActInTheNewTenure() {
        world.reapRunsToTheAct(Fence.DEPARTED, PEER_E, false);
        var acts = world.actsAfterReplacementAt(Fence.DEPARTED, PEER_D, false);

        assertThat(acts).as("terminateRetired read the tenure again instead of the epoch the fence checked (e); it must not act under e+1. "
                           + "Control: an undisturbed departed reap of the same shape acted")
                  .isZero();
    }

    @Test
    void pairTerminateDeparted_tenureReplacedBetweenFenceAndParkRefusedReapAct_noActInTheNewTenure() {
        world.reapRunsToTheAct(Fence.DEPARTED, PEER_F, true);
        var acts = world.actsAfterReplacementAt(Fence.DEPARTED, PEER_G, true);

        assertThat(acts).as("parkRefusedReap read the tenure again instead of the epoch the fence checked (e); its retry must not act under e+1. "
                           + "Control: an undisturbed refused departed reap of the same shape was retried and acted")
                  .isZero();
    }

    @Test
    void pairReapDrainedNode_otherReapAsksWhileRefusalIsArmed_parkedReapStillDroppedInTheNewTenure() {
        world.reapRunsToTheAct(Fence.DRAINED_NODE, PEER_F, true);
        var acts = world.actsAfterReplacementAtWhileRivalAsks(Fence.DRAINED_NODE, PEER_G, PEER_F);

        assertThat(acts).as("the refused drained reap was parked under e and its retry must not act under e+1, whatever another node's reap asks meanwhile")
                  .isZero();
    }

    @Test
    void pairTerminateDeparted_otherReapAsksWhileRefusalIsArmed_parkedReapStillDroppedInTheNewTenure() {
        world.reapRunsToTheAct(Fence.DEPARTED, PEER_F, true);
        var acts = world.actsAfterReplacementAtWhileRivalAsks(Fence.DEPARTED, PEER_G, PEER_F);

        assertThat(acts).as("the refused departed reap was parked under e and its retry must not act under e+1, whatever another node's reap asks meanwhile")
                  .isZero();
    }

    @Test
    void chainF1_tenureReplacedWhileReapListingPending_noTerminateInTheNewTenure() {
        world.confirmedReapTerminates(PEER_E);
        var terminations = world.terminationsAfterReplacementDuringListing(PEER_D);

        assertThat(terminations).as("the listing was issued under e and answered under e+1; the terminate after it must re-check the tenure and not run under e+1. "
                                   + "Control: an undisturbed confirmed reap of the same shape terminated the listed instance")
                  .isZero();
    }

    @Test
    void chainF2_tenureReplacedWhileRelistingAfterTerminatePending_noConfirmationInTheNewTenure() {
        world.confirmedReapRetires(PEER_E);
        var retirements = world.retirementsAfterReplacementDuringRelisting(PEER_D);

        assertThat(retirements).as("the listing after the terminate was issued under e and answered under e+1; the confirmation after it must re-check the "
                                  + "tenure and not retire the node's directive and departure record under e+1. "
                                  + "Control: an undisturbed confirmed reap of the same shape confirmed and retired")
                  .isZero();
    }

    @Test
    void chainF3_tenureReplacedWhileExternalReleasePending_noConfirmationInTheNewTenure() {
        world.externalReapRetires(PEER_E);
        var retirements = world.retirementsAfterReplacementDuringRelease(PEER_D);

        assertThat(retirements).as("the release of the external node was issued under e and answered under e+1; the confirmation after it must re-check the "
                                  + "tenure and retire nothing under e+1. The ONE retirement is the one made under e before the release was issued "
                                  + "(am2 (4), row 5: the departure is the confirmation, so the identity is retired ahead of the release commit). "
                                  + "Control: an undisturbed external reap of the same shape retires exactly once")
                  .isEqualTo(1L);
    }

    @Test
    void chainF4_tenureReplacedWhileLastReapAttemptPending_noUnconfirmedMarkInTheNewTenure() {
        world.reapSpendsItsRetriesAndMarks(PEER_E);
        var marks = world.unconfirmedMarksAfterReplacementDuringLastAttempt(PEER_D);

        assertThat(marks).as("the last attempt's listing was issued under e and failed under e+1; the failure handler must re-check the tenure and not mark "
                            + "the termination unconfirmed (KV mark and operator event) under e+1. "
                            + "Control: an undisturbed reap of the same shape spent its retries and marked")
                  .isZero();
    }

    @Test
    void chainF5_tenureReplacedWhileTerminationPending_noListingInTheNewTenure() {
        world.confirmedReapRetires(PEER_E);
        var listings = world.listingsAfterReplacementDuringTermination(PEER_D);

        assertThat(listings).as("the termination was issued under e and answered under e+1; the listing after it must re-check the tenure and not ask the "
                               + "provider anything under e+1, a read included. Control: an undisturbed confirmed reap of the same shape listed again and confirmed")
                  .isZero();
    }

    @Test
    void chainF6_tenureReplacedWhileMarkRecheckListingPending_noSecondWarningInTheNewTenure() {
        world.adoptedMarkIsWarnedOnceAbsent(PEER_E);
        var events = world.unconfirmedEventsAfterReplacementDuringMarkRecheck(PEER_D);

        assertThat(events).as("the re-check's listing was issued under e and answered under e+1; its failure handler must re-check the tenure and not "
                             + "warn and rewrite the mark under e+1: the new tenure's own re-check warned once. "
                             + "Control: an undisturbed adopted mark of the same shape was warned")
                  .isEqualTo(1L);
    }

    @Test
    void chainF7_tenureReplacedWhileSourcelessTerminationPending_noConfirmationInTheNewTenure() {
        world.sourcelessReapRetires(PEER_E);
        var retirements = world.retirementsAfterReplacementDuringSourcelessTermination(PEER_D);

        assertThat(retirements).as("the termination by node id was issued under e and answered under e+1; the confirmation after it must re-check the tenure "
                                  + "and not retire the node's directive and departure record under e+1. "
                                  + "Control: an undisturbed sourceless reap of the same shape confirmed and retired")
                  .isZero();
    }

    @Test
    void chainG1_tenureReplacedWhilePlacementCommitPending_noPlacementRememberedInTheNewTenure() {
        world.workerPlacementIsRecorded(PEER_E);
        var remembered = world.placementsRememberedAfterReplacementDuringCommit(PEER_D);

        assertThat(remembered).as("the placement commit was issued under e and answered under e+1; the continuation after it must re-check the tenure and not "
                                 + "remember the placement (recordedPlacements) under e+1, which would make the new tenure skip the commit it never made. "
                                 + "Control: an undisturbed worker pass of the same shape recorded the placement")
                  .isZero();
    }

    @Test
    void chainG2_tenureReplacedWhilePlacementProvisionWritePending_noRecordInTheNewTenure() {
        world.placementProvisionIsRecorded(PEER_E);
        var effects = world.provisionEffectsAfterReplacementDuringWrite(PEER_D);

        assertThat(effects).as("the placement write was issued under e and answered under e+1; the continuation after it must re-check the tenure and not log the "
                              + "billable instance or remember the role intent under e+1. "
                              + "Control: an undisturbed placement provision of the same shape logged the instance and remembered the intent")
                  .isZero();
    }

    @Test
    void chainG3_tenureReplacedWhileDroppedReplacementLookupPending_noReapInTheNewTenure() {
        world.droppedReplacementIsLookedUp(PEER_E);
        var effects = world.lookupEffectsAfterReplacementDuringLookup(PEER_D);

        assertThat(effects).as("the lookup of the dropped replacement was issued under e and answered under e+1; its handler must re-check the tenure and neither "
                              + "start the reap nor warn under e+1. Control: an undisturbed lookup of the same shape warned and started the reap")
                  .isZero();
    }

    @Test
    void chainG4_tenureReplacedWhileClearLabelReadPending_noInstanceReadInTheNewTenure() {
        world.operatorClearCompletes(PEER_E);
        var reads = world.statusReadsAfterReplacementDuringLabelRead(PEER_D);

        assertThat(reads).as("the labels read of the operator's clear was issued under e and answered under e+1; the read by id after it must re-check the tenure "
                            + "and not ask the provider anything under e+1. Control: an undisturbed clear of the same shape read the instance by id")
                  .isZero();
    }

    @Test
    void chainG5_tenureReplacedWhileClearStatusReadPending_noMarkDeleteInTheNewTenure() {
        world.operatorClearCompletes(PEER_E);
        var deletes = world.markDeletesAfterReplacementDuringStatusRead(PEER_D);

        assertThat(deletes).as("the by-id read of the operator's clear was issued under e and answered under e+1; the judgement and the mark delete after it must "
                              + "re-check the tenure and not commit under e+1. Control: an undisturbed clear of the same shape deleted the mark")
                  .isZero();
    }

    @Test
    void chainG6_tenureReplacedWhileClearMarkDeletePending_exactlyOneClearedEventW1() {
        world.operatorClearCompletes(PEER_E);
        var events = world.clearedEventsAfterReplacementDuringMarkDelete(PEER_D);

        assertThat(events).as("the mark delete of the operator's clear was issued under e and committed under e+1; the delete is durable, so under W1 (am2 (2), the one "
                             + "named exception of the fence) the replaced tenure raises the CLEARED event once, with no write and no provider call. Control: an "
                             + "undisturbed clear of the same shape was audited")
                  .isEqualTo(1L);
    }

    /// C-CTM4138-1.am1 and .am2, the tenure-replaced clear and placement obligations (#4186 round 2): each row compares what the NEW tenure ends with against the
    /// same chain run undisturbed (its baseline), or against the typed answer the REST layer maps, not against absence.
    @Test
    void chainG6_tenureReplacedWhileClearMarkDeletePending_newTenureEndsEqualToTheNoDropBaseline() {
        var baseline = world.undisturbedForcedClear(PEER_E);
        var replaced = world.forcedClearOutcomeAfterReplacementDuringMarkDelete(PEER_D);

        assertThat(baseline).as("control: an undisturbed forced clear returned the capacity, retired the identity, raised CLEARED once and left the node "
                               + "out of the unconfirmed set")
                  .isEqualTo(clearOutcome(1, 1, 1, false));
        assertThat(replaced).as("the mark delete of the operator's clear was issued under e and committed under e+1; no effect the delete's commit left to "
                               + "the clear (capacity return, identity retirement, the one CLEARED event) may be lost with the replaced tenure, and e+1 must "
                               + "not keep the node as unconfirmed (its re-checks read that set)")
                  .isEqualTo(baseline);
    }

    /// C-CTM4138-1.am2 (5), schedule 1 (am4): a failed capacity return STOPS the clear before the mark delete; going on would leave a half-done state nothing
    /// reconciles. The background re-check is held, so nothing else touches the mark: it stays and the retry clears it.
    @Test
    @ParksTheScheduler
    void chainG6_schedule1_recheckHeld_capacityReturnFails_markStaysRefusalTypedAndTheRetryReturnsCapacityOnce() {
        var run = world.recheckHeldWhileAForcedClearFailsAndIsRetried(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.markDeletesAfterFailure())
                  .as("schedule 1 (re-check held): the capacity return failed before the mark delete: no delete of the mark was committed")
                  .isZero();
            softly.assertThat(run.unconfirmedAfterFailure())
                  .as("schedule 1 (re-check held): the capacity return failed before the mark delete: the node stays unconfirmed for the operator's retry")
                  .isTrue();
            softly.assertThat(run.failedAnswer())
                  .as("schedule 1: the answer of the stopped clear is a typed refusal (it maps to a conflict) naming what was done, not a success")
                  .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.StepFailed.class);
            softly.assertThat(run.retryAnswer().isSuccess())
                  .as("schedule 1: the operator's retry after the fault clears: " + run.retryAnswer())
                  .isTrue();
            softly.assertThat(run.capacityReturnsAfterRetry())
                  .as("schedule 1: the failed return was not a return: after the retry the capacity was returned exactly once")
                  .isEqualTo(1L);
        });
    }

    /// C-CTM4138-1.am4, schedule 2: the background re-check that confirms the node gone may close the mark while the operator's clear is in flight; that is
    /// correct. The clear still answers its typed refusal, the retry then answers the existing not-found, and the mark is closed once, by the re-check alone.
    @Test
    @ParksTheScheduler
    void chainG6_schedule2_recheckConfirmsGone_capacityReturnFails_markClosedByTheRecheckAndTheRetryIsNotFound() {
        var run = world.recheckConfirmsGoneAfterAForcedClearFailed(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.failedAnswer())
                  .as("schedule 2: the clear stopped at its failed capacity return before the re-check was released: a typed step failure")
                  .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.StepFailed.class);
            softly.assertThat(run.markDeletes())
                  .as("schedule 2 (re-check confirms gone mid-clear): the mark was deleted exactly once, by the re-check (the stopped clear and its retry delete nothing)")
                  .isEqualTo(1L);
            softly.assertThat(run.unconfirmed())
                  .as("schedule 2: the confirmed node is no longer held as unconfirmed")
                  .isFalse();
            softly.assertThat(run.confirmedEvents())
                  .as("schedule 2: the warning is closed once, as CONFIRMED")
                  .isEqualTo(1L);
            softly.assertThat(run.retryAnswer())
                  .as("schedule 2: the retry answers the existing not-found refusal (it maps to a 404)")
                  .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NotMarked.class);
            softly.assertThat(run.capacityReturns())
                  .as("schedule 2: the stopped clear returned no capacity and the retry, refused, returned none")
                  .isZero();
            softly.assertThat(run.clearedEvents())
                  .as("schedule 2: no CLEARED event: the operator's clear never completed")
                  .isZero();
        });
    }

    @Test
    void chainG4_tenureReplacedWhileClearLabelReadPending_clearAnswersATypedRefusal() {
        var answer = world.clearAnswerAfterReplacementDuringLabelRead(PEER_D);

        assertThat(answer).as("the labels read of the operator's clear was issued under e and answered under e+1; the REST-facing answer must be a typed refusal "
                             + "(it maps to a conflict), not a plain cause (a 500)")
                  .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.class);
    }

    @Test
    void chainG5_tenureReplacedWhileClearStatusReadPending_clearAnswersATypedRefusal() {
        var answer = world.clearAnswerAfterReplacementDuringStatusRead(PEER_D);

        assertThat(answer).as("the by-id read of the operator's clear was issued under e and answered under e+1; the REST-facing answer must be a typed refusal "
                             + "(it maps to a conflict), not a plain cause (a 500)")
                  .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.class);
    }

    @Test
    @ParksTheScheduler
    void chainG6_adoptionRace_clearedMarkIsNotRecreatedByTheNewTenure() {
        var run = world.adoptionRaceAfterReplacementDuringMarkDelete(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.adopted()).as("precondition: e+1 adopted the mark whose delete was still pending").isTrue();
            softly.assertThat(run.markCommits()).as("only the clear's delete may commit on the mark key; a second commit re-created the cleared mark").isEqualTo(1L);
            softly.assertThat(run.unconfirmedEventsAfterClear()).as("no UNCONFIRMED warning may be re-raised after the operator's clear").isZero();
            softly.assertThat(run.stillUnconfirmed()).as("e+1 must not keep the cleared node as unconfirmed").isFalse();
        });
    }

    /// C-4186-R3.am1: the origin guard. A committed delete of a mark key drops the entry a tenure ADOPTED (control) and never the entry it RAISED itself, whose own
    /// mark write is still in flight.
    @Test
    @ParksTheScheduler
    void chainG6_committedMarkDelete_dropsTheAdoptedEntryAndKeepsTheRaisedOne() {
        var outcome = world.committedMarkDeleteOfAnAdoptedAndOfARaisedEntry(PEER_D, PEER_E);

        assertSoftly(softly -> {
            softly.assertThat(outcome.adopted()).as("precondition: the tenure adopted the mark before its delete was delivered").isTrue();
            softly.assertThat(outcome.adoptedEntryDropped())
                  .as("control: the delete of the adopted mark committed, so the adopted entry is dropped")
                  .isTrue();
            softly.assertThat(outcome.raisedEntryKept())
                  .as("this tenure's own mark of the raised node is still in flight: a committed delete of the key does not describe it, so the entry stays")
                  .isTrue();
        });
    }

    /// C-4186-F1: the delete of an ADOPTED mark has committed in the store, but its ValueRemove is not delivered yet (the manager's handler has not run); the
    /// re-check of that window reads no mark and a listing that comes back empty. It must not write the mark back nor raise the warning again.
    @Test
    @ParksTheScheduler
    void chainG6_adoptedMarkDeletedButNotYetDelivered_isNotRecreatedByTheRecheck() {
        var run = world.recheckAfterAnUndeliveredDeleteOfAnAdoptedMark(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.adopted()).as("precondition: the tenure adopted the mark").isTrue();
            softly.assertThat(run.storeEmpty()).as("precondition: the store holds no mark of the node (its delete committed)").isTrue();
            softly.assertThat(run.recheckTicks()).as("precondition: the re-check ran to its last act after the delete").isPositive();
            softly.assertThat(run.markCommits())
                  .as("no write of the mark after its committed delete: a put-if-absent from the re-check re-created the cleared mark")
                  .isZero();
            softly.assertThat(run.unconfirmedEvents())
                  .as("no second UNCONFIRMED warning: the previous leader raised it, and the operator has cleared it since")
                  .isZero();
        });
    }

    /// #4363: the schedule that failed the row above in the merge queue. A re-check of an older tenure is still entering the hold when the adopting tenure's own
    /// re-check reaches it: the hold must stop both, or the second one acts on the mark before its delete and the row counts its write and its warning.
    @Test
    @ParksTheScheduler
    void chainG6_olderTickEnteringTheHold_theAdoptingTenuresRecheckIsHeldToo() {
        var run = world.recheckAfterAnUndeliveredDeleteWhileAnOlderTickEntersTheHold(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.adopted()).as("precondition: the tenure adopted the mark").isTrue();
            softly.assertThat(run.storeEmpty()).as("precondition: the store holds no mark of the node (its delete committed)").isTrue();
            softly.assertThat(run.recheckTicks()).as("precondition: the re-check ran to its last act after the delete").isPositive();
            softly.assertThat(run.markCommits()).as("no write of the mark").isZero();
            softly.assertThat(run.unconfirmedEvents()).as("no second UNCONFIRMED warning").isZero();
        });
    }

    /// #4363: the delete of an ADOPTED mark commits while the listing of the re-check that read it is pending, and its ValueRemove is not delivered. The store
    /// refuses the re-check's first write (it expects the value read), and only a COMMITTED one is followed by the warning: the operator has cleared this mark.
    @Test
    void chainG6_markDeletedDuringTheRechecksListing_isNeitherRewrittenNorWarnedAgain() {
        var run = world.recheckWhoseMarkIsDeletedDuringItsListing(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.unconfirmedAtTheDelete()).as("precondition: the tenure held the node unconfirmed when the delete committed").isTrue();
            softly.assertThat(run.refusedExpected()).as("precondition: the re-check's write reached the store after the delete, and was refused").isNotEmpty();
            softly.assertThat(run.storeEmpty()).as("the mark stays deleted").isTrue();
            softly.assertThat(run.markCommits()).as("no write of the mark after its committed delete").isZero();
            softly.assertThat(run.unconfirmedEvents()).as("no second UNCONFIRMED warning after the committed delete").isZero();
        });
    }

    /// #4363: the delete commits after the adoption's first read of the marks. The adoption must decide from ONE read: a second read that finds the mark gone
    /// leaves the node unconfirmed but not ADOPTED, so neither the delivered delete nor the C-4186-F1 skip drops it, and the re-check re-creates the mark.
    @Test
    @ParksTheScheduler
    void chainG6_markDeletedDuringTheAdoption_isNotRecreatedByTheRecheck() {
        var run = world.recheckAfterADeleteDuringTheAdoption(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.unconfirmedAtTheDelete()).as("precondition: the delete committed inside the activation").isTrue();
            softly.assertThat(run.storeEmpty()).as("the mark stays deleted").isTrue();
            softly.assertThat(run.markCommits()).as("no write of the mark after its committed delete").isZero();
            softly.assertThat(run.unconfirmedEvents()).as("no second UNCONFIRMED warning after the committed delete").isZero();
        });
    }

    /// #4363: a warning that waits for a write is not lost with it: a refused write raises nothing, and a later re-check asks again and warns once. The warning
    /// comes BEFORE the mark is written `absent`: a leader that stopped after that write and before the warning would leave a mark no later tenure warns about.
    @Test
    void chainG6_writeRefusedThenAccepted_warnsOnceAndBeforeTheMarkIsAbsent() {
        var run = world.rewriteRefusedOnceThenAccepted(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.eventsWhileRefused()).as("no warning while the write is refused").isZero();
            softly.assertThat(run.eventsAtTheAbsentWrite()).as("the warning was raised before the mark was written absent").isEqualTo(1);
            softly.assertThat(run.eventsAfter()).as("one warning in all").isEqualTo(1);
        });
    }

    /// #4363: no node with a mark goes unwarned. The leader stops after its confirming write committed and before the warning: the mark is not `absent`, so the
    /// next tenure (here the same manager, whose memory still holds the listing evidence) re-checks it and warns; the late answer adds nothing.
    @Test
    void chainG6_leaderStoppedBetweenTheConfirmingWriteAndTheWarning_theNextTenureWarns() {
        var run = world.leaderStoppedBetweenTheConfirmingWriteAndTheWarning(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.eventsAtTheStop()).as("precondition: the stopped leader had not warned").isZero();
            softly.assertThat(run.absentAtTheStop()).as("the mark the stopped leader left still asks for a re-check").isFalse();
            softly.assertThat(run.eventsOfTheNextTenure()).as("the next tenure warns").isEqualTo(1);
            softly.assertThat(run.eventsAfterTheLateAnswer()).as("the chain of the ended tenure adds no warning").isEqualTo(1);
        });
    }

    /// #4363: the same two stops, the next leader being ANOTHER manager: it has only the mark in the store, none of the stopped leader's memory.
    @Test
    void chainG6_leaderStoppedAfterTheConfirmingWrite_aNewManagerWarns() {
        var left = world.markLeftByAStopBeforeTheWarning(PEER_D);

        assertThat(left.operatorOnly()).as("precondition: the stopped leader had not warned").isZero();
        assertANewManagerWarns(left);
    }

    @Test
    void chainG6_leaderStoppedAfterTheWarning_aNewManagerWarnsAgain() {
        var left = world.markLeftByAStopAfterTheWarning(PEER_D);

        assertThat(left.operatorOnly()).as("precondition: the stopped leader had warned").isEqualTo(1);
        assertANewManagerWarns(left);
    }

    private void assertANewManagerWarns(CtmTenureWorld.MarkLeft left) {
        // Each world captures the log: the new manager's world replaces the stopped one's.
        world.close();
        world = CtmTenureWorld.ctmTenureWorld(clock.held);
        world.activateForDrains();
        var warnings = world.operatorOnlyWarningsOfALeaderAdopting(PEER_D, left.mark());

        assertThat(left.mark().absent()).as("the mark the stopped leader left still asks for a warning").isFalse();
        assertThat(warnings).as("the new manager warns").isEqualTo(1);
    }

    /// #4363 (F1): the warning of an entry whose mark was never stored waits for no write: a store that refuses every write must not silence it. The refused
    /// write is not repeated either: two writes in all, the raise's and the re-check's.
    @Test
    void chainG6_raisedWithoutAStoredMark_warnsOnceAlthoughTheStoreRefuses() {
        var run = world.raisedWithoutAMarkWhileWritesAreRefused(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.operatorOnly()).as("operator-only warnings while every write is refused").isEqualTo(1);
            softly.assertThat(run.refusedWrites()).as("the refused write is not repeated").isEqualTo(2);
        });
    }

    /// #4363 (F2): a RAISED entry whose mark committed is STORED: a re-check that finds the mark gone, before the clear has ended, skips it.
    @Test
    @ParksTheScheduler
    void chainG6_raisedEntryCleared_aRecheckBeforeTheClearEndsNeitherWritesNorWarns() {
        assertNotTouchedAfterTheDelete(world.raisedAndClearedWhileARecheckRuns(PEER_D, false));
    }

    /// #4363 (F2): as above, any write of the re-check being answered only after the clear has ended.
    @Test
    @ParksTheScheduler
    void chainG6_raisedEntryCleared_aWriteAnsweredAfterTheClearNeitherRestoresTheMarkNorWarns() {
        assertNotTouchedAfterTheDelete(world.raisedAndClearedWhileARecheckRuns(PEER_D, true));
    }

    /// #4363: the entry became STORED after the re-check read no mark, and its mark was cleared before the listing ended: the old read must not write it back.
    @Test
    void chainG6_raiseCommittedAndClearedDuringTheRechecksListing_isNeitherWrittenNorWarned() {
        assertNotTouchedAfterTheDelete(world.raiseCommittedDuringTheRechecksListing(PEER_D, true));
    }

    /// #4363: as above, the mark standing: the skipped decision is not a lost warning, the next re-check lists again and warns.
    @Test
    void chainG6_raiseCommittedDuringTheRechecksListing_theNextRecheckWarns() {
        var run = world.raiseCommittedDuringTheRechecksListing(PEER_D, false);

        assertSoftly(softly -> {
            softly.assertThat(run.raisedNotAdopted()).as("precondition: the entry was raised by this tenure").isTrue();
            softly.assertThat(run.markInTheStore()).as("the mark stands").isTrue();
            softly.assertThat(run.operatorOnly()).as("operator-only warnings of the standing mark").isEqualTo(1);
        });
    }

    /// #4363: an answer that belongs to the mark of an EARLIER incarnation does not make the entry raised since STORED: its own mark was never written, so
    /// skipping it as cleared would lose its warning.
    @Test
    @ParksTheScheduler
    void chainG6_answerOfAnEarlierIncarnationsWrite_doesNotSilenceTheEntryRaisedSince() {
        var run = world.answerOfAnEarlierIncarnationsWrite(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.markInTheStoreAtTheAnswer()).as("precondition: the entry raised since has no mark in the store").isFalse();
            softly.assertThat(run.operatorOnly()).as("operator-only warnings of the entry raised since").isEqualTo(1);
        });
    }

    /// #4363 (F6): as above across a tenure: the answer of the write an earlier tenure made says nothing about the entry this tenure raised.
    @Test
    @ParksTheScheduler
    void chainG6_answerOfAnEarlierTenuresWrite_doesNotSilenceTheEntry() {
        assertRefusedRaiseIsWarnedOnce(world.answerOfAnEarlierTenuresWrite(PEER_D));
    }

    /// #4363 (F7): that the mark of the incarnation before the rejoin was stored says nothing about the entry raised since.
    @Test
    @ParksTheScheduler
    void chainG6_storedThenRejoinedThenRaisedRefused_warns() {
        assertRefusedRaiseIsWarnedOnce(world.storedThenRejoinedThenRaisedRefused(PEER_D));
    }

    /// #4363: as the row of the earlier tenure, a clear between the two raises. The clear attested that the instance is gone, so the re-check that is not
    /// silenced closes the second warning instead of asking for a hand; a silenced entry would leave it open for good.
    @Test
    @ParksTheScheduler
    void chainG6_clearedAndRaisedAgain_theEarlierWritesAnswerDoesNotSilenceIt() {
        var run = world.clearedAndRaisedAgain(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.markInTheStore()).as("precondition: the entry raised since has no mark in the store").isFalse();
            softly.assertThat(run.refusedWrites()).as("precondition: the second raise's write was refused").isEqualTo(1);
            softly.assertThat(run.confirmed()).as("confirmations of the entry raised since").isEqualTo(1);
            softly.assertThat(run.operatorOnly()).as("operator-only warnings").isZero();
        });
    }

    private static void assertRefusedRaiseIsWarnedOnce(CtmTenureWorld.RaisedRefusedAfterAnEarlierMark run) {
        assertSoftly(softly -> {
            softly.assertThat(run.markInTheStore()).as("precondition: the entry raised since has no mark in the store").isFalse();
            softly.assertThat(run.refusedWrites()).as("the entry raised since asked for its own mark, once").isEqualTo(1);
            softly.assertThat(run.operatorOnly()).as("operator-only warnings of the entry raised since").isEqualTo(1);
        });
    }

    /// #4363: why the delivered delete drops an ADOPTED entry only, although the re-check skips every STORED one. The delete of the mark a rejoin removed is
    /// delivered after the node was raised again and its new mark stored: it does not describe the entry, which stays and is warned about.
    @Test
    @ParksTheScheduler
    void chainG6_oldDeleteDeliveredAfterTheNodeWasRaisedAgain_theEntryStaysAndIsWarned() {
        var run = world.oldDeleteDeliveredAfterTheNodeWasRaisedAgain(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.secondStored()).as("precondition: the second raise's mark is stored, and not adopted").isTrue();
            softly.assertThat(run.entryKept()).as("the entry stays after the late delivery of the first mark's delete").isTrue();
            softly.assertThat(run.markInTheStore()).as("the second mark stands").isTrue();
            softly.assertThat(run.operatorOnly()).as("operator-only warnings of the second mark").isEqualTo(1);
        });
    }

    /// #4363: a STORED entry whose mark was deleted by a clear that then lost its answer stays in memory. Nothing reports it as marked, and the entry is what
    /// lets the operator's retry finish the clear and close the warning; after that the node is not marked.
    @Test
    @ParksTheScheduler
    void chainG6_clearCommittedAndItsAnswerLost_theEntryIsNotReportedAndTheRetryClosesTheWarning() {
        var run = world.clearedWithALostAnswer(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.entryLingers()).as("precondition: the mark is deleted and the entry is still in memory").isTrue();
            softly.assertThat(run.reportedMarked()).as("the cleared mark is reported by unconfirmedMarks()").isFalse();
            softly.assertThat(run.writesAfterTheDelete()).as("writes of the mark after its committed delete").isZero();
            softly.assertThat(run.operatorOnly()).as("operator-only warnings after the committed delete").isZero();
            softly.assertThat(run.providerCalls()).as("listings and terminations of the cleared node by a re-check").isZero();
            softly.assertThat(run.retry().isSuccess()).as("the retry of the clear succeeds").isTrue();
            softly.assertThat(run.clearedEvents()).as("the retry closes the warning, once").isEqualTo(1);
            softly.assertThat(run.entryAfterTheRetry()).as("the entry is gone after the retry").isFalse();
            softly.assertThat(run.afterTheRetry()).as("a clear after the retry answers NotMarked")
                  .isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.NotMarked(PEER_D).result());
        });
    }

    /// #4363: the delete commits and is DELIVERED between the confirming write and its answer: the entry is gone when the warning is due, so none is raised.
    @Test
    void chainG6_deleteDeliveredBetweenTheConfirmingWriteAndTheWarning_isNotWarned() {
        var run = world.markDeletedBetweenTheConfirmingWriteAndTheWarning(PEER_D, true);

        assertSoftly(softly -> {
            softly.assertThat(run.unconfirmedAtTheDelete()).as("precondition: the tenure held the node unconfirmed when the delete committed").isTrue();
            softly.assertThat(run.unconfirmedEvents()).as("no warning after the delivered delete").isZero();
            softly.assertThat(run.storeEmpty()).as("the mark stays deleted").isTrue();
        });
    }

    /// #4363, the accepted limit: the same delete NOT yet delivered is followed by one late warning, and the `absent` write, which expects the mark the
    /// re-check confirmed, is refused: the mark is not written back.
    @Test
    void chainG6_deleteUndeliveredBetweenTheConfirmingWriteAndTheWarning_warnsOnceAndTheMarkStaysDeleted() {
        var run = world.markDeletedBetweenTheConfirmingWriteAndTheWarning(PEER_D, false);

        assertSoftly(softly -> {
            softly.assertThat(run.unconfirmedEvents()).as("one late warning").isEqualTo(1);
            softly.assertThat(run.refusedExpected()).as("the absent write reached the store and was refused").hasSize(1);
            softly.assertThat(run.storeEmpty()).as("the mark stays deleted").isTrue();
        });
    }

    private static void assertNotTouchedAfterTheDelete(CtmTenureWorld.RaisedThenCleared run) {
        assertSoftly(softly -> {
            softly.assertThat(run.raisedNotAdopted()).as("precondition: raised by this tenure, not adopted, still unconfirmed at the delete").isTrue();
            softly.assertThat(run.writesAfterTheDelete()).as("writes of the mark after its committed delete").isZero();
            softly.assertThat(run.markInTheStore()).as("the mark is back in the store").isFalse();
            softly.assertThat(run.operatorOnly()).as("operator-only warnings after the committed delete").isZero();
        });
    }

    /// R4-1 (#4186): the tick's read still held the ADOPTED mark, so the C-4186-F1 filter kept the node; the mark's delete then commits and its ValueRemove is
    /// delivered inside that tick, between the filter and the per-node act (from the liveness call for the node). The handler dropped the entry: the tick
    /// must not list nor terminate the node whose mark the operator cleared.
    @Test
    @ParksTheScheduler
    void chainG6_entryDroppedDuringTheTick_isNotRecheckedAgain() {
        var run = world.recheckAfterTheHandlerDropsAnAdoptedEntryMidTick(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.adopted()).as("precondition: the tenure adopted the mark").isTrue();
            softly.assertThat(run.handlerRanInTheTick())
                  .as("precondition: the delete was delivered inside the re-check tick, after its read and before its last act")
                  .isTrue();
            softly.assertThat(run.entryDropped()).as("precondition: the handler dropped the adopted entry").isTrue();
            softly.assertThat(run.recheckTicks()).as("precondition: the re-check ran to its last act").isPositive();
            softly.assertThat(run.listings())
                  .as("no provider listing of the node in this tick: the handler dropped it after the tick's copy, so it is no longer unconfirmed")
                  .isZero();
            softly.assertThat(run.terminations()).as("no terminate of the node in this tick").isZero();
        });
    }

    /// C-4186-F1 condition 1, the premise of the re-check's skip: every write of an ADOPTED mark is a compare-and-set on the value read from the store, so only
    /// a committed delete empties it. The adopted mark is replaced in the store right after the re-check read it; the rewrite (`operatorWarned`) carries the
    /// value it read as its expected value, the store refuses it, and the other value stands. A future write that does not carry the read value breaks this row.
    @Test
    @ParksTheScheduler
    void chainG6_rewriteOfAnAdoptedMark_isACompareAndSetOnTheValueRead() {
        var run = world.rewriteOfAnAdoptedMarkReplacedAfterTheRecheckRead(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.adopted()).as("precondition: the tenure adopted the mark").isTrue();
            softly.assertThat(run.refusedExpected())
                  .as("the rewrite of the adopted mark was attempted with the value the re-check read as its expected previous value")
                  .containsExactly(Option.some(run.adoptedValue()));
            softly.assertThat(run.markCommits()).as("the store refused it: no write of the mark committed").isZero();
            softly.assertThat(run.storedAfter()).as("the other value stands in the store").isEqualTo(Option.some(run.otherValue()));
        });
    }

    /// C-CTM4138-1.am2 (5), A2-1 (#4186 v4186e): a FORCED clear whose capacity return succeeded and whose identity retirement failed STOPS before the mark delete
    /// and says so; the retry after the fault clears completes it and returns no second capacity.
    @Test
    @ParksTheScheduler
    void chainG6_forcedClear_identityRetireFails_markStaysStepFailedNamesCapacityDoneAndTheRetryReturnsNoSecondCapacity() {
        var run = world.recheckHeldWhileAForcedClearFailsItsIdentityRetireAndIsRetried(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(run.failedAnswer())
                  .as("the identity retirement failed: a typed step failure, not a success")
                  .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.StepFailed.class);
            softly.assertThat(run.failedAnswer() instanceof ClusterTopologyManager.UnconfirmedClearRefusal.StepFailed failed ? failed.done() : "")
                  .as("the answer names what was done: the capacity return ran, the identity retirement did not")
                  .isEqualTo("capacity returned (where owed)");
            softly.assertThat(run.markDeletesAfterFailure())
                  .as("the failed retirement stopped the clear before the mark delete: no delete of the mark was committed")
                  .isZero();
            softly.assertThat(run.unconfirmedAfterFailure())
                  .as("the node stays unconfirmed for the operator's retry")
                  .isTrue();
            softly.assertThat(run.capacityReturnsAfterFailure())
                  .as("the capacity return before the failed retirement succeeded: returned once")
                  .isEqualTo(1L);
            softly.assertThat(run.retryAnswer().isSuccess())
                  .as("the retry after the fault clears: " + run.retryAnswer())
                  .isTrue();
            softly.assertThat(run.capacityReturnsAfterRetry())
                  .as("the retry asks no second capacity return: exactly once in all")
                  .isEqualTo(1L);
            softly.assertThat(run.identityRetirementsAfterRetry())
                  .as("the retry retired the identity (the failed attempt recorded none)")
                  .isEqualTo(1L);
        });
    }

    @Test
    void chainG6_tenureReplacedWhileClearMarkDeletePending_clearAnswersSuccess() {
        var answer = world.clearWholeAnswerAfterReplacementDuringMarkDelete(PEER_D);

        assertThat(answer.isSuccess()).as("every durable effect of the clear ran before its mark delete, which committed under e+1; the answer is a success "
                                         + "(a typed refusal is only for a drop before the delete: G4, G5), not " + answer)
                  .isTrue();
    }

    @Test
    void chainG2_tenureReplacedWhilePlacementProvisionWritePending_newTenureRederivesTheWarningAndTheRoleIntent() {
        var seen = world.provisionAfterReplacementDuringWrite(PEER_D);

        assertSoftly(softly -> {
            softly.assertThat(seen.reDerivedWarnings())
                  .as("the placement write was issued under e and committed under e+1; e+1 must log the provisioned-replacement warning for the node once, "
                     + "carrying origin=activation-rederive (source=<provider> kept) (the line the dropped continuation would have logged is the only place the instance id is stated)")
                  .isEqualTo(1L);
            softly.assertThat(seen.roleMismatchWarnings())
                  .as("the role intent of the provisioned worker must be held by e+1: a join of the node advertising a core role logs the role-mismatch warning once")
                  .isEqualTo(1L);
        });
    }

    /// R2 (C-CTM4138-1, the three inline fences): green at the fence's commit and killed by removing it (the mutate run of #4186 round 2). Each asserts an
    /// ABSENCE only after the chain has answered, or after the world saw a later pass of e+1 record a sentinel.
    @Test
    void r2Provision_tenureReplacedWhileProvisionNodePending_noPlacementPutByTheOldTenure() {
        var control = world.placementPutsOfAnUndisturbedProvision(PEER_E);
        var puts = world.placementPutsAfterReplacementDuringProvision(PEER_D);

        assertThat(control).as("control: the same provision, undisturbed, wrote the placement; a chain that never writes would pass the absence below for nothing")
                           .isPositive();
        assertThat(puts).as("the create was issued under e and answered under e+1; `recordPlacementProvision` must re-check the tenure and not write the "
                           + "placement of the billable instance under e+1")
                  .isZero();
    }

    @Test
    void r2WorkerListing_tenureReplacedWhileWorkerListingPending_noPlacementCommitByTheOldTenure() {
        var commits = world.placementCommitsAfterReplacementDuringWorkerListing(PEER_D, PEER_E);

        assertThat(commits).as("the worker listing was issued under e and answered under e+1; the continuation must re-check the tenure and not commit the "
                              + "placement it lists. Sentinel: a pass of e+1 over another node recorded its placement first")
                  .isZero();
    }

    @Test
    void r2AbsenceTimer_tenureReplacedBetweenScheduleAndFire_noAbsenceListingByTheOldTenure() {
        var listings = world.absenceListingsAfterReplacementBetweenScheduleAndFire(PEER_D);

        assertThat(listings).as("the absence re-check was scheduled under e and fired under e+1; `recheckAbsence` must re-check the tenure and not list the "
                               + "provider for it")
                  .isZero();
    }

    /// Identity retire (C-CTM4138-1.am2 (4), row 5 of the am1 facts, the external reap): the directive and departure record of a node whose termination
    /// was confirmed under e must end as the undisturbed baseline leaves them, whichever tenure completes the retire. Rows 7, 10 and 11 are the
    /// documented residual of C-CTM4138-1.am3, pinned by the #4226 row at the end. The internal caller's retry tick
    /// is not run: a tick re-reaps under e+1 and retires the node by itself, which would hide the obligation the replaced tenure left undone.
    @Test
    void chainF3_tenureReplacedWhileExternalReleasePending_identityRetiredAsInTheNoDropBaseline() {
        world.externalReapRetires(PEER_E);
        var baseline = world.retirementsOf(PEER_E);
        var retired = world.retirementsAfterReplacementDuringRelease(PEER_D);

        assertThat(baseline).as("control: an undisturbed external reap retired the identity").isPositive();
        assertThat(retired).as("the release of an EXTERNAL node committed under e and was answered under e+1: the identity retirement of the confirmed reap must "
                              + "not be lost with the replaced tenure (am2 (4), row 5). The retirement is idempotent, so the undisturbed run may state it again in the "
                              + "terminal handler: the invariant is that it was stated, not how many times")
                  .isPositive();
    }

    /// The residual of am3 (option (b), pragmatica #4226): rows 7, 10 and 11 of the am1 facts (a reap whose own chain is replaced after the terminate
    /// was accepted: `confirmedIfSameIncarnation`, `terminateThenConfirm`, `reapAnswered`) leave the identity retire of a confirmed reap undone when the
    /// answer lands under e+1. This row pins today's residual so the follow-up (#4226, option (a)) must turn it around on purpose: it then asserts
    /// the baseline, as the F3 row above does.
    @Test
    void chainF7_residual4226_tenureReplacedWhileSourcelessTerminationPending_identityNotRetiredAfterTheDrop() {
        world.sourcelessReapRetires(PEER_E);
        var baseline = world.retirementsOf(PEER_E);
        var retired = world.retirementsAfterReplacementDuringSourcelessTermination(PEER_D);

        assertThat(baseline).as("control: an undisturbed sourceless reap retired the identity").isPositive();
        assertThat(retired).as("residual 4226 (C-CTM4138-1.am3): the termination by node id was accepted under e and answered under e+1; the fence drops the "
                              + "answer and the identity retire of the reap is left undone, as today. #4226 turns this row around to the baseline")
                  .isZero();
    }

    /// A row whose hook holds a scheduler thread until the row releases it.
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface ParksTheScheduler {}

    static final class ClockUnlessParking implements BeforeEachCallback, AfterTestExecutionCallback, AfterEachCallback {
        private final ControlledTime time = ControlledTime.controlledTime();
        private Option<ControlledTime> held = Option.none();

        @Contract
        @Override
        public void beforeEach(ExtensionContext context) {
            held = Option.some(time)
                         .filter(_ -> !context.getRequiredTestMethod().isAnnotationPresent(ParksTheScheduler.class));
            held.onPresent(clock -> clock.beforeEach(context));
        }

        @Contract
        @Override
        public void afterTestExecution(ExtensionContext context) {
            held.onPresent(clock -> clock.afterTestExecution(context));
        }

        @Contract
        @Override
        public void afterEach(ExtensionContext context) {
            held.onPresent(clock -> clock.afterEach(context));
        }
    }

}
