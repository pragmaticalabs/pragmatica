// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.invoke.ScheduledStateWriteOrderTest.Node;
import org.pragmatica.aether.invoke.ScheduledTaskManager.ScheduledTaskManagerAdapter;
import org.pragmatica.aether.invoke.ScheduledTaskManager.TaskOps;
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
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #1723 F2, #3857: in production the state writer is asynchronous consensus, so a late response can land while a fire's own
/// row is still in flight, or lost. The fires are run directly, no timer is armed, so no real-time interval can add one.
class ScheduledTaskManagerLateRaceTest {
    /// While fire 1's row is in flight nothing is written; fire 2 is then built on that row once it is committed, so it takes
    /// the next number (its event ids depend on it) and keeps fire 1's timeout count.
    @Test
    void nextFire_waitsForTheWriteInFlight_andBuildsOnItsCommittedRow() {
        var node = new Node(ExecutionMode.ALL);

        node.hold();
        node.fireUnknown();
        node.fireUnknown();
        assertThat(node.stateWrites).as("fire 2 waits").hasSize(1);
        node.commitHeld();
        awaitUntil(() -> node.stateWrites.size() == 2);

        assertThat(node.stateWrites.getLast().fireSeq()).as("fire 2 follows fire 1").isEqualTo(2);
        assertThat(node.stateWrites.getLast().completionTimeouts()).as("both timeouts are counted").isEqualTo(2);
    }

    /// The scheduler keeps nothing of a row once its writes have settled, so what it holds cannot grow with the task count.
    @Test
    void queuedRow_isKeptWhileAWriteIsInFlight_andDroppedOnceItSettles() {
        var node = new Node(ExecutionMode.ALL);

        node.hold();
        node.fire();
        node.fire();
        assertThat(node.ctx().stateWrites.pendingRowCount()).as("kept while a write is in flight").isEqualTo(1);
        node.commitHeld();
        awaitUntil(() -> node.ctx().stateWrites.pendingRowCount() == 0);

        assertThat(node.row().fireSeq()).isEqualTo(2);
    }

    /// F2b: fire 1 times out and its UNKNOWN commits; fire 2 FAILS and its row is in flight; then fire 1's late success
    /// arrives. It waits for that write and lands on fire 2's row, so fire 2's failure is not overwritten with fire 1's success
    /// and the sequence does not go from 2 back to 1.
    @Test
    void olderFireLateAnswer_whileTheNewerFiresRowIsInFlight_waitsAndNeverOverwritesIt() {
        var node = new Node(ExecutionMode.ALL);

        node.fireUnknown();
        node.hold();
        node.fireFailing();
        node.answerLate(0);
        awaitUntil(() -> node.ctx().stateWrites.waitingFor(node.stateKey) == 1);
        assertThat(node.row().lateResolutions()).as("the late answer waits").isZero();
        node.commitHeld();
        awaitUntil(() -> node.row().lateResolutions() == 1);

        assertThat(node.row().fireSeq()).as("the sequence never goes backwards").isEqualTo(2);
        assertThat(node.row().lastOutcome()).as("the newer fire's FAILURE stands").isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(node.row().consecutiveFailures()).as("its streak is not reset").isEqualTo(1);
    }

    /// An older fire (seq 5, its response lost) is still unknown. Fire 6 times out; its answer arrives before its UNKNOWN
    /// commits. The resolution must not write the sequence backwards nor lower the gauge against a count that does not yet
    /// include fire 6: the committed pair (UNKNOWN, then the resolution) must leave fire 5 counted.
    @Test
    void lateAnswer_beforeItsUnknownCommit_neverRegressesTheSequence_orDropsAnotherFiresGauge() {
        var node = new Node(ExecutionMode.ALL);

        node.commit(node.stateKey,
                    new ScheduledTaskStateValue(0,
                                                0,
                                                0,
                                                3,
                                                "",
                                                0,
                                                0,
                                                ScheduledTaskStateValue.OUTCOME_UNKNOWN,
                                                5,
                                                100L,
                                                1,
                                                0));
        node.hold();
        node.fireUnknown();
        node.answerLate(0);
        assertThat(node.row().fireSeq()).as("premise: fire 6 is not committed").isEqualTo(5);
        node.commitHeld();
        awaitUntil(() -> node.row().lateResolutions() == 1);
        var unknown = node.stateWrites.getFirst();

        assertThat(unknown.fireSeq()).as("premise: fire 6").isEqualTo(6);
        assertThat(unknown.completionTimeouts()).as("premise: fires 5 and 6 timed out").isEqualTo(2);
        assertThat(node.row().fireSeq()).as("the sequence never goes backwards").isEqualTo(6);
        assertThat(node.row().completionTimeouts()).as("fire 6's timeout is kept").isEqualTo(2);
        assertThat(node.row().totalExecutions()).as("fire 6 was an execution").isEqualTo(4);
        assertThat(node.row().lastOutcome()).as("fire 6 is the newest").isEqualTo(ScheduledTaskStateValue.OUTCOME_SUCCESS);
    }

    /// A fire of the old leader is UNKNOWN; its late answer is turned into a compare-and-set while the old leader has not
    /// seen anything newer, and that is applied only after a new leader acquired the claim, ran and recorded its own fire.
    /// The swap is refused, and built again on the row as it then is. Claims and state rows go through one cluster applier.
    @Test
    void lateAnswer_appliedAfterANewerAcquisition_keepsTheNewerFiresOutcomeAndCounters() throws Exception {
        var oldNode = new NodeId("node-old");
        var newNode = new NodeId("node-new");
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var taskKey = ScheduledTaskKey.scheduledTaskKey("cache", artifact, method);
        var stateKey = ScheduledTaskStateKey.scheduledTaskStateKey("cache", artifact, method);
        var claimKey = ScheduledTaskClaimKey.scheduledTaskClaimKey(taskKey);
        var codec = FrameworkCodecs.frameworkCodecs();
        var applier = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), codec, codec);
        var store = ScheduledClaimStore.over(applier);
        var holding = new AtomicBoolean(true);
        var heldLate = new CopyOnWriteArrayList<HeldWrite>();
        var oldStore = ScheduledClaimStore.scheduledClaimStore(applier, commands -> {
            if (holding.get() && writesStateRow(commands.getFirst())) {
                var pending = Promise.<List<Object>>promise();
                heldLate.add(new HeldWrite(commands, pending));

                return pending;
            }

            return Promise.success(process(applier, commands));
        });
        var oldStub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var oldRegistry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var oldLeader = singleModeManager(oldRegistry, oldStub, oldNode, store::write, applier, oldStore);

        commitLeader(applier, oldNode, 1);

        oldStub.unknownWithLateOutcome.set(true);
        fireOnce(oldRegistry, oldLeader, taskKey, oldNode);
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .isPresent());
        oldStub.lateOutcomes.getFirst().succeed(Unit.unit());
        awaitUntil(() -> !heldLate.isEmpty());
        var newStub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var newRegistry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var newLeader = singleModeManager(newRegistry, newStub, newNode, store::write, applier, store);

        var seqAtStop = applier.getTyped(stateKey, ScheduledTaskStateValue.class).unwrap().fireSeq();

        commitLeader(applier, newNode, 2);
        newStub.setCompletionFailure(Option.some(() -> "newer fire failed"));
        fireOnce(newRegistry, newLeader, taskKey, newNode);
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .map(row -> row.fireSeq() > seqAtStop)
                                .or(false));
        newLeader.stop();
        var newer = applier.getTyped(stateKey, ScheduledTaskStateValue.class).unwrap();
        var newerClaim = applier.getTyped(claimKey, ScheduledTaskClaimValue.class).unwrap();

        assertThat(newer.lastOutcome()).as("premise: the newer fire failed")
                  .isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(newerClaim.holder()).as("premise: the new leader acquired the claim").isEqualTo(newNode);
        holding.set(false);
        heldLate.getFirst().apply(applier);
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .map(row -> row.lateResolutions() > newer.lateResolutions())
                                .or(false));
        var after = applier.getTyped(stateKey, ScheduledTaskStateValue.class).unwrap();

        assertThat(applier.getTyped(claimKey, ScheduledTaskClaimValue.class).unwrap()).isEqualTo(newerClaim);
        assertThat(after).as("fireSeq, outcome, streak, message, timeouts, executions, late resolutions")
                  .extracting(ScheduledTaskStateValue::fireSeq,
                              ScheduledTaskStateValue::lastOutcome,
                              ScheduledTaskStateValue::consecutiveFailures,
                              ScheduledTaskStateValue::lastFailureMessage,
                              ScheduledTaskStateValue::completionTimeouts,
                              ScheduledTaskStateValue::totalExecutions,
                              ScheduledTaskStateValue::lateResolutions)
                  .containsExactly(newer.fireSeq(),
                                   newer.lastOutcome(),
                                   newer.consecutiveFailures(),
                                   newer.lastFailureMessage(),
                                   newer.completionTimeouts(),
                                   newer.totalExecutions() + 1,
                                   newer.lateResolutions() + 1);
    }

    /// A newer fire whose writer never saw the older one's UNKNOWN takes the same number; its outcome still stands.
    @Test
    void lateAnswer_onARowWhoseNewerFireReusedTheNumber_leavesThatFiresOutcomeAlone() {
        var fired = ScheduledTaskStateValue.unknownOutcomeState(Option.none(), 0L, 100L);
        var newer = ScheduledTaskStateValue.failureState(Option.none(), 0L, 200L, "newer fire failed");
        var resolved = ScheduledTaskStateValue.lateSuccessState(newer, fired);

        assertThat(newer.fireSeq()).as("premise: the number is reused").isEqualTo(fired.fireSeq());
        assertThat(resolved.lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(resolved.consecutiveFailures()).isEqualTo(newer.consecutiveFailures());
        assertThat(resolved.totalExecutions()).isEqualTo(newer.totalExecutions() + 1);
        assertThat(resolved.lateResolutions()).isEqualTo(newer.lateResolutions() + 1);
    }

    @Test
    void lateAnswer_onARowThatKeepsChanging_isGivenUpAfterTheLastRound() {
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var key = ScheduledTaskStateKey.scheduledTaskStateKey("cache", artifact, method);
        var fired = ScheduledTaskStateValue.unknownOutcomeState(Option.none(), 0L, 100L);
        var rows = new ConcurrentHashMap<ScheduledTaskStateKey, ScheduledTaskStateValue>();
        var swaps = new AtomicInteger();
        var accepted = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        var store = new ScheduledTaskManagerTest.MapStateClaimStore(ScheduledClaimStore.inMemory(),
                                                                    rows,
                                                                    () -> rows.put(key,
                                                                                   ScheduledTaskStateValue.successState(Option.some(rows.get(key)),
                                                                                                                        0L,
                                                                                                                        200L + swaps.incrementAndGet())),
                                                                    accepted::add);

        rows.put(key, fired);
        var outcome = store.resolveLate(key, fired, base -> ScheduledTaskStateValue.lateSuccessState(base, fired))
                           .await();

        assertThat(outcome.isFailure()).as("given up").isTrue();
        assertThat(swaps.get()).isEqualTo(ScheduledClaimStore.LATE_ROUNDS);
        assertThat(accepted).isEmpty();
    }

    /// The newer row can carry the LOWER number (its writer saw neither of the older fire's UNKNOWNs): it is still the
    /// base, because it started later.
    @Test
    void resolutionBase_ofALaterRowCarryingALowerNumber_isTheCommittedRow() {
        var first = ScheduledTaskStateValue.unknownOutcomeState(Option.none(), 0L, 100L);
        var fired = ScheduledTaskStateValue.unknownOutcomeState(Option.some(first), 0L, 200L);
        var newer = ScheduledTaskStateValue.failureState(Option.none(), 0L, 300L, "newer fire failed");

        assertThat(newer.fireSeq()).as("premise: the number is lower").isLessThan(fired.fireSeq());
        assertThat(ScheduledTaskStateValue.resolutionBase(newer, fired)).isEqualTo(newer);
    }

    /// The late answer's own write is in flight when the next fire ends: the fire waits for it and is built on the answered row.
    @Test
    void nextFire_keepsTheLateAnswer_whoseWriteIsStillInFlight() {
        var node = new Node(ExecutionMode.SINGLE);

        node.fireUnknown();
        node.holdingLate = true;
        node.answerLate(0);
        awaitUntil(() -> node.held.size() == 1);
        node.fire();
        awaitUntil(() -> node.ctx().stateWrites.waitingFor(node.stateKey) == 1);
        assertThat(node.stateWrites).as("the fire waits").hasSize(1);
        node.commitHeld();
        awaitUntil(() -> node.row().fireSeq() == 2);

        assertThat(node.row().lateResolutions()).isEqualTo(1);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
    }

    /// The late write is applied but its submission reports failure: the next fire is built on the committed row all the same.
    @Test
    void nextFire_keepsTheLateAnswer_whoseSubmissionReportedFailure() {
        var node = new Node(ExecutionMode.SINGLE);

        node.fireUnknown();
        node.failingLate = true;
        node.answerLate(0);
        awaitUntil(() -> node.row().lateResolutions() == 1);
        node.fire();
        awaitUntil(() -> node.row().fireSeq() == 2);

        assertThat(node.row().lateResolutions()).isEqualTo(1);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
        assertThat(node.lostWrites).as("reported as lost").hasValue(1);
    }

    /// Fire 2's row is lost, then fire 1's late answer lands: fire 3 keeps the answer, and fire 2 is missing.
    @Test
    void laterFire_keepsTheLateAnswer_whenAFiresOwnWriteWasLost() {
        var node = new Node(ExecutionMode.SINGLE);

        node.fireUnknown();
        node.hold();
        node.fire();
        node.loseHeld();
        node.answerLate(0);
        awaitUntil(() -> node.row().lateResolutions() == 1);
        node.fire();
        awaitUntil(() -> node.row().fireSeq() == 2);

        assertThat(node.row().lateResolutions()).isEqualTo(1);
        assertThat(node.row().totalExecutions()).as("the late one and fire 3").isEqualTo(2);
    }

    private record HeldWrite(List<KVCommand<AetherKey>> commands, Promise<List<Object>> pending) {
        void apply(KVStore<AetherKey, AetherValue> applier) {
            pending.succeed(process(applier, commands));
        }
    }

    /// Any write of an outcome row the old leader makes through its claim store, conditional or not.
    private static boolean writesStateRow(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction && transaction.key() instanceof ScheduledTaskStateKey
               || command instanceof KVCommand.Put<?, ?> put && put.key() instanceof ScheduledTaskStateKey;
    }

    private static List<Object> process(KVStore<AetherKey, AetherValue> applier, List<KVCommand<AetherKey>> commands) {
        synchronized (applier) {
            return applier.process(new Batch<>(Batch.Id.randomId(),
                                               commands.stream().map(_ -> CorrelationId.randomCorrelationId()).toList(),
                                               System.nanoTime(),
                                               commands));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void commitLeader(KVStore<AetherKey, AetherValue> applier, NodeId leader, long view) {
        var put = (KVCommand) new KVCommand.Put<>(LeaderKey.INSTANCE, LeaderValue.leaderValue(leader, view));

        process(applier, List.of((KVCommand<AetherKey>) put));
    }

    private static ScheduledTaskManager singleModeManager(ScheduledTaskRegistry registry,
                                                          SliceInvoker invoker,
                                                          NodeId self,
                                                          Function<KVCommand<AetherKey>, Promise<Unit>> writer,
                                                          KVStore<AetherKey, AetherValue> applier,
                                                          ScheduledClaimStore store) {
        var leaderManager = new ScheduledTaskManagerTest.TestLeaderManager(self);

        leaderManager.setLeader(true);

        return ScheduledTaskManager.scheduledTaskManager(registry,
                                                         invoker,
                                                         self,
                                                         writer,
                                                         key -> applier.getTyped(key, ScheduledTaskStateValue.class),
                                                         leaderManager,
                                                         timeSpan(30).seconds(),
                                                         ScheduledFireObserver.NONE,
                                                         store);
    }

    /// One fire, run directly: the task's own timer is never armed.
    private static void fireOnce(ScheduledTaskRegistry registry, ScheduledTaskManager manager, ScheduledTaskKey taskKey, NodeId owner) {
        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(taskKey,
                                                                       ScheduledTaskValue.intervalTask(owner,
                                                                                                       "1h",
                                                                                                       ExecutionMode.SINGLE)),
                                                   Option.none()));
        TaskOps.fire(((ScheduledTaskManagerAdapter) manager).ctx(), registry.allTasks().getFirst(), () -> 0L).await();
    }

    private static void awaitUntil(BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, Boolean::booleanValue, Duration.ofSeconds(10))
                 .assertMet("premise reached in time");
    }
}
