// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.invoke.ScheduledTaskManager.ScheduledTaskManagerAdapter;
import org.pragmatica.aether.invoke.ScheduledTaskManager.TaskOps;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry.ScheduledTask;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskClaimKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskClaimValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3857: every outcome row the scheduler writes is built on the COMMITTED row, after its own previous write of that key has
/// settled. The fires are run directly, no timer is armed, so no real-time interval can add one.
class ScheduledStateWriteOrderTest {
    private static final NodeId SELF = new NodeId("node-self");
    private static final NodeId OTHER = new NodeId("node-other");
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("cleanup").unwrap();
    private static final ScheduledTaskKey TASK = ScheduledTaskKey.scheduledTaskKey("cache", ARTIFACT, METHOD);
    private static final Cause WRITE_LOST = () -> "the write timed out";
    private static final Cause FIRE_FAILED = () -> "the fire failed";

    /// Fire 1 ends UNKNOWN and commits; fire 2's own write is lost; the late answer of fire 1 is then committed by another
    /// writer (an injected run, a previous leader). Fire 3 must keep it.
    @Test
    void lateAnswerByAnotherWriter_afterALostOwnWrite_isKeptByTheNextFire() {
        var node = new Node(ExecutionMode.SINGLE);

        node.fireUnknown();
        var fired = node.row();

        node.hold();
        node.fire();
        node.loseHeld();
        node.store.resolveLate(node.stateKey,
                               fired,
                               base -> ScheduledTaskStateValue.lateSuccessState(base, fired))
                  .await()
                  .unwrap();
        node.fire();
        awaitUntil(() -> node.row()
                             .fireSeq() == 2);
        assertThat(node.row().lateResolutions()).isEqualTo(1);
        assertThat(node.row().totalExecutions()).as("the late one and fire 3; fire 2's write was lost").isEqualTo(2);
    }

    @Test
    void fortyFastFires_whileAWriteHangs_goOutAsTwoWrites_allNodesMode() {
        var node = new Node(ExecutionMode.ALL);

        node.hold();
        fortyFires(node);
    }

    /// Each of these fires takes a claim of its own: a later claim of the same scheduler does not lose an earlier fire. The first
    /// row was submitted before the later claims, so it is applied before them; only its answer hangs.
    @Test
    void fortyFastFires_whileAWriteHangs_goOutAsTwoWrites_singleMode() {
        var node = new Node(ExecutionMode.SINGLE);

        node.holdAnswers();
        fortyFires(node);
    }

    private static void fortyFires(Node node) {
        IntStream.range(0, 40).forEach(_ -> node.fire());
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .fireSeq() == 40);
        assertThat(node.stateWrites).hasSize(2);
        assertThat(node.row().totalExecutions()).isEqualTo(40);
        assertThat(node.lostWrites).as("both landed").hasValue(0);
    }

    /// The fire's row is bound to a claim that another leader has overridden: it is refused. The skips waiting around it are
    /// bound to nothing and are recorded.
    @Test
    void refusedClaimBoundFire_doesNotTakeTheWaitingSkipsDown() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.skip();
        node.fire();
        node.skip();
        node.claimByAnotherLeader();
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .skippedOverlaps() == 3);
        assertThat(node.row().totalExecutions()).as("the overridden fire is not recorded").isZero();
        assertThat(node.lostWrites).as("the refused write is counted").hasValue(1);
    }

    /// Another leader's claim between two of this scheduler's own ends the run of own claims: the fire made before it does not
    /// go out under the token of the claim taken after it.
    @Test
    void anotherLeadersClaimBetweenTwoOwnOnes_isNotBridgedByTheLaterOne() {
        var node = new Node(ExecutionMode.SINGLE);
        var warnings = new CopyOnWriteArrayList<String>();
        var detach = LogCapture.warningsOf(ScheduledStateWrites.class, warnings);

        try {
            node.hold();
            node.skip();
            node.fire();
            node.claimByAnotherLeader();
            node.releaseClaim();
            node.fire();
            node.commitHeld();
            awaitUntil(() -> node.written() && node.row()
                                                   .fireSeq() == 1);
        } finally {
            detach.run();
        }

        assertThat(node.row().totalExecutions()).as("only the fire made after the other leader's claim").isEqualTo(1);
        assertThat(node.lostWrites).as("the other one was refused").hasValue(1);
        assertThat(warnings).singleElement().asString().contains("a write was lost");
    }

    /// The number after an own claim goes to another leader, which overtakes that claim's release: the next own claim is two
    /// numbers further on, and a fire waiting since before does not go out under its token. The overtaken fire itself is not
    /// recorded.
    @Test
    void claimNumberTakenByAnotherLeader_betweenTwoOwnClaims_endsTheRun() {
        var node = new Node(ExecutionMode.SINGLE);
        var warnings = new CopyOnWriteArrayList<String>();
        var detach = LogCapture.warningsOf(ScheduledStateWrites.class, warnings);

        try {
            node.hold();
            node.skip();
            node.fire();
            node.overtakingReleases = true;
            node.fire();
            node.overtakingReleases = false;
            node.fire();
            node.commitHeld();
            awaitUntil(() -> node.written() && node.row()
                                                   .fireSeq() >= 1);
        } finally {
            detach.run();
        }

        assertThat(node.row().totalExecutions()).as("only the fire made after the other leader's claim").isEqualTo(1);
        assertThat(node.lostWrites).as("the waiting one was refused").hasValue(1);
        assertThat(warnings).singleElement().asString().contains("a write was lost");
    }

    /// Claim, own release, claim: the numbers follow each other, so the fire that waited goes out under the later claim.
    @Test
    void ownNextClaim_whileAWriteWaits_losesNothing() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.fire();
        node.fire();
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .fireSeq() == 2);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
        assertThat(node.stateWrites).as("one binding, one write").hasSize(2);
        assertThat(node.lostWrites).hasValue(0);
    }

    /// The own next claim is committed but this scheduler has not had the answer yet: the waiting fire's row is not sent under
    /// the claim before it, which the applier would refuse.
    @Test
    void ownNextClaim_whoseAnswerIsOutstanding_holdsTheWaitingWriteBack() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.fire();
        node.holdingClaims = true;
        var next = node.startFire();

        assertThat(node.heldClaims).as("premise: the claim is committed, not answered").hasSize(1);
        node.commitHeld();
        awaitUntil(() -> node.ctx().stateWrites
                             .waitingFor(node.stateKey) == 0);
        assertThat(node.stateWrites).as("the fire's row waits for the claim's answer").hasSize(1);
        node.holdingClaims = false;
        node.heldClaims.getFirst().run();
        next.await();
        awaitUntil(() -> node.row()
                             .fireSeq() == 2);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
        assertThat(node.lostWrites).hasValue(0);
    }

    /// A claim whose answer was lost ends the run of own claims, whether or not it was committed: here it was not, so the next
    /// claim carries the next number, and the fire made before is still not bound to it.
    @Test
    void lostClaimAnswer_betweenTwoOwnClaims_endsTheRun() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.fire();
        node.losingClaims = true;
        node.fire();
        node.losingClaims = false;
        node.fire();
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .fireSeq() == 1);
        assertThat(node.row().totalExecutions()).as("only the fire made after the lost answer").isEqualTo(1);
        assertThat(node.lostWrites).as("the one before it was refused").hasValue(1);
    }

    /// The same for a release whose answer was lost: its fire is not recorded, and the claim after it, which takes the next
    /// number over the claim still held, starts a new run.
    @Test
    void lostReleaseAnswer_betweenTwoOwnClaims_endsTheRun() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.fire();
        node.losingReleases = true;
        node.fire();
        node.losingReleases = false;
        node.fire();
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .fireSeq() == 1);
        assertThat(node.row().totalExecutions()).as("only the fire made after the lost answer").isEqualTo(1);
        assertThat(node.lostWrites).as("the one before it was refused").hasValue(1);
    }

    /// Two fires go out in one row under the later claim: the last result is the later fire's, the counters hold both.
    @Test
    void earlierFire_writtenUnderTheLaterClaim_doesNotLookNewest() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.fire();
        node.fireFailing();
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .fireSeq() == 2);
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(node.row().consecutiveFailures()).isEqualTo(1);
        assertThat(node.row().totalExecutions()).as("the earlier fire is counted").isEqualTo(1);
    }

    /// An older fire's answer arrives after a newer fire's result: last result and last run stay the newer fire's.
    @Test
    void olderResult_arrivingAfterANewerOne_onlyAddsToTheCounters() {
        var node = new Node(ExecutionMode.SINGLE);

        node.fireUnknown();
        node.fireFailing();
        var newer = node.row();

        node.answerLate(0);
        awaitUntil(() -> node.row()
                             .lateResolutions() == 1);
        assertThat(node.row().totalExecutions()).isEqualTo(newer.totalExecutions() + 1);
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(node.row().lastExecutionAt()).isEqualTo(newer.lastExecutionAt());
        assertThat(node.row().newestFireAt()).isEqualTo(newer.newestFireAt());
        assertThat(node.row().consecutiveFailures()).isEqualTo(1);
    }

    /// The task is removed while a fire's UNKNOWN row is in flight and another waits: the condition still ends with the task.
    @Test
    void taskRemoved_whileEntriesWait_clearsTheOutcomeOfAllOfThem() {
        var node = new Node(ExecutionMode.ALL);

        node.hold();
        node.fireUnknown();
        node.fireUnknown();
        TaskOps.clearOpenConditions(node.ctx(), TASK, false);
        node.commitHeld();
        awaitUntil(() -> node.written()
                         && node.row()
                                .completionTimeouts() == 2
                         && !node.row()
                                 .outcomeUnknown());
        assertThat(node.row().fireSeq()).isEqualTo(2);
        assertThat(node.row().lastOutcome()).isEmpty();
    }

    /// A node leaves while its row is being closed: the second notice waits, then finds nothing unknown and writes nothing.
    @Test
    void nodeDeparted_whileEntriesWait_closesItsRowOnce() {
        var node = new Node(ExecutionMode.ALL);
        var departedKey = ScheduledTaskStateKey.scheduledTaskStateKey("cache", ARTIFACT, METHOD, OTHER);

        node.commit(departedKey,
                    ScheduledTaskStateValue.unknownOutcomeState(Option.none(), 0L, 100L));
        node.hold();
        TaskOps.closeDepartedNodeRows(node.ctx(), OTHER, true);
        TaskOps.closeDepartedNodeRows(node.ctx(), OTHER, true);
        assertThat(node.ctx().stateWrites.waitingFor(departedKey)).as("premise: the second one waits").isEqualTo(1);
        node.commitHeld();
        awaitUntil(() -> node.ctx().stateWrites
                             .pendingRowCount() == 0);
        assertThat(node.stateWrites).hasSize(1);
        assertThat(node.applier.getTyped(departedKey, ScheduledTaskStateValue.class).unwrap().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_NODE_DEPARTED);
    }

    /// The write is not accepted at all: the next one is built on the committed row at once, and the lost fire is missing.
    @Test
    void refusedSubmission_isMissingFromTheCounters_andTheNextFireIsRecorded() {
        var node = new Node(ExecutionMode.ALL);

        node.fire();
        node.hold();
        node.fire();
        node.loseHeld();
        node.fire();
        awaitUntil(() -> node.row()
                             .fireSeq() == 2);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
        assertThat(node.lostWrites).as("the lost write is counted, once").hasValue(1);
    }

    /// A change of leader settles nothing: what waits still waits, and is recorded once the write in flight settles.
    @Test
    void changeOfLeader_releasesNoWaitingWrite() {
        var node = new Node(ExecutionMode.ALL);

        node.hold();
        node.fire();
        node.fire();
        node.manager.onLeaderChange(LeaderNotification.leaderChange(Option.some(OTHER), false));
        assertThat(node.stateWrites).hasSize(1);
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row()
                                               .fireSeq() == 2);
    }

    @Test
    void stoppedScheduler_dropsWhatWaits() {
        var node = new Node(ExecutionMode.ALL);

        node.hold();
        node.fire();
        node.fire();
        node.manager.stop();
        node.commitHeld();
        assertThat(node.stateWrites).hasSize(1);
        assertThat(node.row().fireSeq()).isEqualTo(1);
    }

    /// The UNKNOWN row of fire 2 was lost, then an older fire's late answer committed. Fire 2's own late answer is built on the
    /// committed row, with fire 2 recorded on it again, not on the row fire 2 remembered.
    @Test
    void lateAnswerOfAFireWhoseOwnWriteWasLost_keepsWhatWasCommittedSince() {
        var node = new Node(ExecutionMode.ALL);

        node.fireUnknown();
        node.hold();
        node.fireUnknown();
        node.loseHeld();
        node.stub.lateOutcomes.getFirst().succeed(Unit.unit());
        awaitUntil(() -> node.row()
                             .lateResolutions() == 1);
        node.stub.lateOutcomes.getLast().succeed(Unit.unit());
        awaitUntil(() -> node.row()
                             .fireSeq() == 2);
        assertThat(node.row().lateResolutions()).isEqualTo(2);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
        assertThat(node.row().completionTimeouts()).isEqualTo(2);
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_SUCCESS);
    }

    /// An inject that ran after a fire whose row still waits for the write in flight is the newer run: the waiting fire only
    /// adds to the counters, whether the write in flight is lost or only its answer is slow.
    @Test
    void inject_whileAFireWaits_staysTheNewest_afterALostWrite_singleMode() {
        injectWhileAFireWaits(ExecutionMode.SINGLE, Node::hold, Node::loseHeld);
    }

    @Test
    void inject_whileAFireWaits_staysTheNewest_afterALostWrite_allNodesMode() {
        injectWhileAFireWaits(ExecutionMode.ALL, Node::hold, Node::loseHeld);
    }

    @Test
    void inject_whileAFireWaits_staysTheNewest_afterASlowAnswer_singleMode() {
        injectWhileAFireWaits(ExecutionMode.SINGLE, Node::holdAnswers, Node::commitHeld);
    }

    @Test
    void inject_whileAFireWaits_staysTheNewest_afterASlowAnswer_allNodesMode() {
        injectWhileAFireWaits(ExecutionMode.ALL, Node::holdAnswers, Node::commitHeld);
    }

    private static void injectWhileAFireWaits(ExecutionMode mode, Consumer<Node> hold, Consumer<Node> settle) {
        var node = new Node(mode);

        hold.accept(node);
        node.skip();
        node.fire();
        assertThat(node.ctx().stateWrites.waitingFor(node.stateKey)).as("premise: the fire waits").isEqualTo(1);
        var injectedAt = node.injectFailing();

        settle.accept(node);
        awaitUntil(() -> node.ctx().stateWrites
                             .pendingRowCount() == 0);
        assertInjectIsNewest(node, injectedAt);
        assertThat(node.row().totalExecutions()).as("the fire is counted").isEqualTo(1);
    }

    /// The answer of a manual run says whether its row was written: a scheduler that stopped writes none, neither the one that
    /// waits nor one handed over later.
    @Test
    void inject_whoseRowIsNotWrittenBecauseTheSchedulerStopped_isAnsweredSo() {
        var node = new Node(ExecutionMode.ALL);
        var claim = node.manager.claimForManualRun(node.task).await().unwrap().unwrap();

        node.hold();
        node.fire();
        var waiting = claim.recordOutcome(Result.unitResult(), Time.millis());

        node.manager.stop();
        var afterStop = claim.recordOutcome(Result.unitResult(), Time.millis());

        assertThat(waiting.await(timeSpan(5).seconds())).isEqualTo(ScheduledStateWrites.LostWrite.STOPPED.result());
        assertThat(afterStop.await(timeSpan(5).seconds())).isEqualTo(ScheduledStateWrites.LostWrite.STOPPED.result());
        assertThat(node.stateWrites).as("the fire's write only").hasSize(1);
    }

    /// The late answer of an inject waits behind the inject's own row and is counted on it, like a fire's.
    @Test
    void lateAnswerOfAnInject_whoseRowStillWaits_resolvesItOnceWritten() {
        var node = new Node(ExecutionMode.ALL);
        var claim = node.manager.claimForManualRun(node.task).await().unwrap().unwrap();
        var lateOutcome = Promise.<Unit> promise();
        var unknown = SliceInvokerError.CompletionUnknown.completionUnknown(ARTIFACT, METHOD, FIRE_FAILED, lateOutcome);

        node.hold();
        node.fire();
        var fired = Time.millis();

        awaitUntil(() -> Time.millis() > fired);
        var recorded = claim.recordOutcome(unknown.result(), Time.millis());

        lateOutcome.succeed(Unit.unit());
        assertThat(recorded.isResolved()).as("premise: the inject's row waits").isFalse();
        node.commitHeld();
        assertThat(recorded.await(timeSpan(5).seconds()).unwrap().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_UNKNOWN);
        awaitUntil(() -> node.row()
                             .lateResolutions() == 1);
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_SUCCESS);
        assertThat(node.row().totalExecutions()).as("the fire and the inject").isEqualTo(2);
    }

    /// Another node's inject holds the claim of a SINGLE-mode task and writes the shared row bound to it. The leader's waiting
    /// fire was made under the claim before, so the applier refuses its row: no queue spans two nodes, the claim does.
    @Test
    void injectOnAnotherNode_whileTheLeadersFireWaits_staysTheNewest() {
        var node = new Node(ExecutionMode.SINGLE);

        node.hold();
        node.skip();
        node.fire();
        node.claimByAnotherLeader();
        var token = node.store.read(ScheduledTaskClaimKey.scheduledTaskClaimKey(TASK)).unwrap().token();
        var injectedAt = Time.millis();

        node.commit(node.stateKey,
                    ScheduledTaskStateValue.failureState(Option.none(),
                                                         0L,
                                                         injectedAt,
                                                         "inject failed")
                                           .boundTo(Option.some(token)));
        node.releaseClaim();
        node.loseHeld();
        awaitUntil(() -> node.ctx().stateWrites
                             .pendingRowCount() == 0);
        assertInjectIsNewest(node, injectedAt);
        assertThat(node.lostWrites).as("the held skip and the refused fire").hasValue(2);
    }

    /// A bound write is applied, another writer replaces the row, then the answer comes: it landed, so it is not lost.
    @Test
    void landedWrite_replacedBeforeItsAnswer_isNotCountedLost() {
        var node = new Node(ExecutionMode.SINGLE);

        node.holdAnswers();
        node.fire();
        assertThat(node.row().totalExecutions()).as("premise: applied").isEqualTo(1);
        node.commit(node.stateKey,
                    ScheduledTaskStateValue.successState(Option.some(node.row()),
                                                         0L,
                                                         Time.millis()));
        node.commitHeld();
        awaitUntil(() -> node.ctx().stateWrites
                             .pendingRowCount() == 0);
        assertThat(node.lostWrites).hasValue(0);
    }

    /// Named limit: a worker's store is fed after a core has answered its writes, so a run started by hand there can be built
    /// on an older row, which then is the committed one. The next completed run records its own status. The runs the older row
    /// did not have stay missing from the total.
    @Test
    void manualRunBuiltOnALaggingStore_putsTheOlderCountersBack_andTheNextRunRestoresOnlyTheStatus() {
        var node = new Node(ExecutionMode.SINGLE);

        node.fire();
        var older = node.row();

        node.fire();
        node.fire();
        assertThat(node.row().totalExecutions()).as("premise: three successful runs").isEqualTo(3);
        node.lagging = Option.some(older);
        node.injectFailing();
        awaitUntil(() -> node.ctx().stateWrites
                             .pendingRowCount() == 0);
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(node.row().totalExecutions()).as("back to the older row's count").isEqualTo(1);
        node.lagging = Option.none();
        node.fire();
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_SUCCESS);
        assertThat(node.row().consecutiveFailures()).isZero();
        assertThat(node.row().totalExecutions()).as("four successful runs, two stay uncounted").isEqualTo(2);
    }

    private static void assertInjectIsNewest(Node node, long injectedAt) {
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(node.row().newestFireAt()).as("the inject is the newest run").isEqualTo(injectedAt);
        assertThat(node.row().consecutiveFailures()).isEqualTo(1);
    }

    private static void awaitUntil(BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean,
                            Boolean::booleanValue,
                            Duration.ofSeconds(10))
                 .assertMet("premise reached in time");
    }

    private record HeldWrite(Runnable land, Runnable lose) {
        static HeldWrite heldWrite(Runnable land, Runnable lose) {
            return new HeldWrite(land, lose);
        }
    }

    /// One scheduler over the cluster's own applier. Its outcome rows can be held in flight, then committed or lost.
    static final class Node {
        final KVStore<AetherKey, AetherValue> applier;
        final ScheduledClaimStore store;
        final ScheduledTaskStateKey stateKey;
        final ScheduledTaskManager manager;
        final ScheduledTask task;

        final ScheduledTaskManagerTest.StubSliceInvoker stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(),
                                                                                                             Option.none());

        final CopyOnWriteArrayList<ScheduledTaskStateValue> stateWrites = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<HeldWrite> held = new CopyOnWriteArrayList<>();
        final AtomicInteger lostWrites = new AtomicInteger();
        final CopyOnWriteArrayList<Runnable> heldClaims = new CopyOnWriteArrayList<>();
        volatile boolean holding;
        /// Set while this node's store is behind the cluster: the row its scheduler reads.
        volatile Option<ScheduledTaskStateValue> lagging = Option.none();
        /// The outcome row is applied when submitted, only its answer is held.
        volatile boolean holdingAnswers;
        /// A claim is applied, its answer is held.
        volatile boolean holdingClaims;
        /// A claim, or a release, fails and is not applied, which its writer cannot know.
        volatile boolean losingClaims;
        volatile boolean losingReleases;
        /// Another leader's claim is committed just before a release arrives, which is therefore refused.
        volatile boolean overtakingReleases;
        /// A late answer's own write: held in flight, or applied and then reported as failed.
        volatile boolean holdingLate;
        volatile boolean failingLate;

        Node(ExecutionMode mode) {
            var codec = FrameworkCodecs.frameworkCodecs();
            var registry = ScheduledTaskRegistry.scheduledTaskRegistry();

            applier = new KVStore<>(MessageRouter.mutable(), codec, codec);
            store = ScheduledClaimStore.scheduledClaimStore(applier, this::writeClaimOrLateAnswer);
            stateKey = mode == ExecutionMode.ALL
                       ? ScheduledTaskStateKey.scheduledTaskStateKey("cache", ARTIFACT, METHOD, SELF)
                       : ScheduledTaskStateKey.scheduledTaskStateKey("cache", ARTIFACT, METHOD);
            manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                stub,
                                                                SELF,
                                                                this::write,
                                                                key -> lagging.orElse(() -> applier.getTyped(key,
                                                                                                             ScheduledTaskStateValue.class)),
                                                                new ScheduledTaskManagerTest.TestLeaderManager(SELF),
                                                                timeSpan(30).seconds(),
                                                                lostWriteCounter(),
                                                                store);
            registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(TASK,
                                                                           ScheduledTaskValue.intervalTask(SELF,
                                                                                                           "1h",
                                                                                                           mode)),
                                                       Option.none()));
            task = registry.allTasks().getFirst();
            commitLeader();
        }

        ScheduledTaskManager.Context ctx() {
            return ((ScheduledTaskManagerAdapter) manager).ctx();
        }

        /// Returns once the fire has settled, so its outcome has been handed to the state writer.
        void fire() {
            startFire().await();
        }

        Promise<?> startFire() {
            stub.unknownWithLateOutcome.set(false);

            return fireInItsOwnMillisecond();
        }

        void fireUnknown() {
            stub.unknownWithLateOutcome.set(true);
            fireInItsOwnMillisecond().await();
        }

        /// Fires of one task never start in the same millisecond in production; their start times tell them apart.
        private Promise<?> fireInItsOwnMillisecond() {
            var before = Time.millis();

            awaitUntil(() -> Time.millis() > before);

            return TaskOps.fire(ctx(), task, () -> 0L);
        }

        void fireFailing() {
            stub.unknownWithLateOutcome.set(false);
            stub.setCompletionFailure(Option.some(FIRE_FAILED));
            fireInItsOwnMillisecond().await();
            stub.setCompletionFailure(Option.none());
        }

        /// The callee's late response to the fire that ended UNKNOWN as number `index`.
        void answerLate(int index) {
            stub.lateOutcomes.get(index).succeed(Unit.unit());
        }

        /// A manual run that failed, recorded as the inject route does. Returns when the run started; its row may still wait.
        long injectFailing() {
            var claim = manager.claimForManualRun(task).await().unwrap().unwrap();
            var before = Time.millis();

            awaitUntil(() -> Time.millis() > before);
            var firedAt = Time.millis();

            claim.recordOutcome(FIRE_FAILED.result(), firedAt).onResultRun(claim::release);

            return firedAt;
        }

        void skip() {
            TaskOps.recordSkippedOverlap(ctx(), task);
        }

        void hold() {
            holding = true;
        }

        void holdAnswers() {
            holdingAnswers = true;
        }

        void commitHeld() {
            holding = false;
            holdingAnswers = false;
            holdingLate = false;
            var landing = List.copyOf(held);

            held.clear();
            landing.forEach(write -> write.land()
                                          .run());
        }

        void loseHeld() {
            holding = false;
            var lost = List.copyOf(held);

            held.clear();
            lost.forEach(write -> write.lose()
                                       .run());
        }

        boolean written() {
            return applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                          .isPresent();
        }

        ScheduledTaskStateValue row() {
            return applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                          .unwrap();
        }

        void claimByAnotherLeader() {
            var claimKey = ScheduledTaskClaimKey.scheduledTaskClaimKey(TASK);

            store.write(new KVCommand.Put<>(claimKey,
                                            ScheduledTaskClaimValue.claimed(store.read(claimKey),
                                                                            OTHER,
                                                                            2,
                                                                            "other-claim",
                                                                            1L)))
                 .await()
                 .unwrap();
        }

        /// Gives up whatever claim is committed, as its holder would.
        void releaseClaim() {
            var claimKey = ScheduledTaskClaimKey.scheduledTaskClaimKey(TASK);

            store.write(new KVCommand.Put<>(claimKey,
                                            store.read(claimKey).unwrap().released())).await().unwrap();
        }

        void commit(ScheduledTaskStateKey key, ScheduledTaskStateValue row) {
            process(List.of(new KVCommand.Put<>(key, row)));
        }

        private ScheduledFireObserver lostWriteCounter() {
            return new ScheduledFireObserver() {
                @Override
                public Unit onFireHeld(ScheduledTaskKey task, long fireStartedAt, long inFlightMs) {
                    return Unit.unit();
                }

                @Override
                public Unit onFireReleased(ScheduledTaskKey task, long fireStartedAt, long inFlightMs, String outcome) {
                    return Unit.unit();
                }

                @Override
                public Unit onStateWriteLost(ScheduledTaskStateKey row) {
                    lostWrites.incrementAndGet();

                    return Unit.unit();
                }
            };
        }

        private Promise<List<Object>> writeClaimOrLateAnswer(List<KVCommand<AetherKey>> commands) {
            if (commands.getFirst() instanceof KVCommand.Put<?, ?> put && put.value() instanceof ScheduledTaskClaimValue claim) {
                return writeClaim(commands, claim.held());
            }

            if (!isLateAnswer(commands.getFirst())) {
                return Promise.success(process(commands));
            }

            if (holdingLate) {
                var pending = Promise.<List<Object>> promise();

                held.add(HeldWrite.heldWrite(() -> pending.succeed(process(commands)), () -> pending.fail(WRITE_LOST)));

                return pending;
            }

            var applied = process(commands);

            return failingLate
                   ? WRITE_LOST.promise()
                   : Promise.success(applied);
        }

        private Promise<List<Object>> writeClaim(List<KVCommand<AetherKey>> commands, boolean taking) {
            if (taking
                ? losingClaims
                : losingReleases) {
                return WRITE_LOST.promise();
            }

            if (!taking && overtakingReleases) {
                claimByAnotherLeader();
            }

            var applied = process(commands);

            if (taking && holdingClaims) {
                var pending = Promise.<List<Object>> promise();

                heldClaims.add(() -> pending.succeed(applied));

                return pending;
            }

            return Promise.success(applied);
        }

        private static boolean isLateAnswer(KVCommand<AetherKey> command) {
            return command instanceof KVCommand.LeaderTransaction<?, ?> transaction && transaction.key() instanceof ScheduledTaskStateKey;
        }

        private Promise<Unit> write(KVCommand<AetherKey> command) {
            if (command instanceof KVCommand.Put<?, ?> put && put.value() instanceof ScheduledTaskStateValue row) {
                stateWrites.add(row);
            }

            if (holding) {
                var pending = Promise.<Unit> promise();

                held.add(HeldWrite.heldWrite(() -> land(command, pending), () -> pending.fail(WRITE_LOST)));

                return pending;
            }

            process(List.of(command));
            if (holdingAnswers) {
                var pending = Promise.<Unit> promise();

                held.add(HeldWrite.heldWrite(() -> pending.succeed(Unit.unit()),
                                             () -> pending.fail(WRITE_LOST)));

                return pending;
            }

            return Promise.success(Unit.unit());
        }

        private void land(KVCommand<AetherKey> command, Promise<Unit> pending) {
            process(List.of(command));
            pending.succeed(Unit.unit());
        }

        private List<Object> process(List<KVCommand<AetherKey>> commands) {
            synchronized (applier) {
                return applier.process(new Batch<>(Batch.Id.randomId(),
                                                   commands.stream()
                                                           .map(_ -> CorrelationId.randomCorrelationId())
                                                           .toList(),
                                                   System.nanoTime(),
                                                   commands));
            }
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private void commitLeader() {
            var put = (KVCommand) new KVCommand.Put<>(LeaderKey.INSTANCE, LeaderValue.leaderValue(SELF, 1));

            process(List.of((KVCommand<AetherKey>) put));
        }
    }
}
