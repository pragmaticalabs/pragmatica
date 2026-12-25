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
import java.util.function.Consumer;

import org.pragmatica.aether.artifact.Artifact;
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
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #1723 F2: in production the state writer is asynchronous consensus and the reader is the COMMITTED registry, so a
/// late response can land after a fire's UNKNOWN row was submitted but before it committed. Every other test applies
/// writes synchronously and cannot see that window. Here commits are deferred and the response wins the race.
class ScheduledTaskManagerLateRaceTest {
    private static final Cause LATE_WRITE_TIMED_OUT = () -> "submission timed out";
    /// Commits never land during the test: every fire's prior must still include the rows this manager already submitted,
    /// or the second fire reuses the first fire's sequence (and so its event ids) and loses its timeout count.
    @Test
    void nextFire_buildsOnTheRowAlreadySubmitted_notOnTheLaggingCommittedOne() throws Exception {
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var self = new NodeId("node-self");
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var submitted = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        Consumer<KVCommand<AetherKey>> writer = command -> {
            if (command instanceof KVCommand.Put<AetherKey, ?> put && put.value() instanceof ScheduledTaskStateValue value) {
                submitted.add(value);
            }
        };
        var manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                stub,
                                                                self,
                                                                writer,
                                                                _ -> Option.none(),
                                                                new ScheduledTaskManagerTest.TestLeaderManager(self));

        stub.unknownWithLateOutcome.set(true);
        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(ScheduledTaskKey.scheduledTaskKey("cache",
                                                                                                         artifact,
                                                                                                         method),
                                                                       ScheduledTaskValue.intervalTask(self,
                                                                                                       "1s",
                                                                                                       ExecutionMode.ALL)),
                                                   Option.none()));
        manager.onQuorumStateChange(ClusterStateNotification.active());
        var deadline = System.currentTimeMillis() + 6_000;

        while (submitted.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }

        manager.stop();
        assertThat(submitted).hasSizeGreaterThanOrEqualTo(2);
        assertThat(submitted.get(1).fireSeq()).as("fire 2 follows fire 1").isEqualTo(2);
        assertThat(submitted.get(1).completionTimeouts()).as("both timeouts are counted").isEqualTo(2);
    }

    /// The last-submitted rows protect only what is in flight: once the commit has caught up (the committed row is the
    /// submitted one, or a newer fire's) the entry is dropped, so the map cannot grow with the task count over time. While
    /// the commit LAGS the entry stays.
    @Test
    void submittedRow_isDropped_onceTheCommitCatchesUp_andKeptWhileItLags() throws Exception {
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var self = new NodeId("node-self");
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var key = ScheduledTaskStateKey.scheduledTaskStateKey("cache", artifact, method, self);
        var committed = new ConcurrentHashMap<ScheduledTaskStateKey, ScheduledTaskStateValue>();
        var submitted = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        Consumer<KVCommand<AetherKey>> writer = command -> {
            if (command instanceof KVCommand.Put<AetherKey, ?> put && put.value() instanceof ScheduledTaskStateValue value) {
                submitted.add(value);
            }
        };
        var manager = (ScheduledTaskManager.ScheduledTaskManagerAdapter) ScheduledTaskManager.scheduledTaskManager(registry,
                                                                                                                   stub,
                                                                                                                   self,
                                                                                                                   writer,
                                                                                                                   k -> Option.option(committed.get(k)),
                                                                                                                   new ScheduledTaskManagerTest.TestLeaderManager(self));

        stub.unknownWithLateOutcome.set(true);
        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(ScheduledTaskKey.scheduledTaskKey("cache",
                                                                                                         artifact,
                                                                                                         method),
                                                                       ScheduledTaskValue.intervalTask(self,
                                                                                                       "1s",
                                                                                                       ExecutionMode.ALL)),
                                                   Option.none()));
        manager.onQuorumStateChange(ClusterStateNotification.active());
        var deadline = System.currentTimeMillis() + 6_000;

        while (submitted.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }

        manager.stop();
        assertThat(submitted).isNotEmpty();
        assertThat(manager.currentRowFor(key).or((ScheduledTaskStateValue) null)).as("the commit lags: the submitted row is what decisions build on")
                  .isEqualTo(submitted.getLast());
        assertThat(manager.submittedRowCount()).as("kept while the commit lags").isEqualTo(1);
        committed.put(key, submitted.getLast());
        assertThat(manager.currentRowFor(key).or((ScheduledTaskStateValue) null)).as("caught up: the committed row")
                  .isEqualTo(submitted.getLast());
        assertThat(manager.submittedRowCount()).as("the entry is gone once the commit caught up").isZero();
    }

    /// F2b: fire 1 times out and its UNKNOWN commits; fire 2 FAILS and its row is submitted but not yet committed; then
    /// fire 1's late success arrives. The resolution is a compare-and-set on the COMMITTED row, and the store applies the
    /// in-flight write first, as consensus does: the answer lands on fire 2's row, so fire 2's failure is not overwritten
    /// with fire 1's success and the sequence does not go from 2 back to 1.
    @Test
    void olderFireLateAnswer_whileTheNewerFiresRowIsInFlight_neverOverwritesIt() throws Exception {
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var self = new NodeId("node-self");
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var key = ScheduledTaskStateKey.scheduledTaskStateKey("cache", artifact, method, self);
        var committed = new ConcurrentHashMap<ScheduledTaskStateKey, ScheduledTaskStateValue>();
        var submitted = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        var inFlight = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        // consensus applies what was submitted earlier first: the compare-and-set of the late answer sees those rows
        var store = new ScheduledTaskManagerTest.MapStateClaimStore(ScheduledClaimStore.inMemory(),
                                                                    committed,
                                                                    () -> inFlight.forEach(row -> committed.put(key, row)),
                                                                    submitted::add);
        Cause boom = () -> "fire 2 failed";
        Consumer<KVCommand<AetherKey>> writer = command -> {
            if (command instanceof KVCommand.Put<AetherKey, ?> put && put.value() instanceof ScheduledTaskStateValue value) {
                submitted.add(value);
                if (submitted.size() == 1) {
                    committed.put(key, value);
                    stub.unknownWithLateOutcome.set(false);
                    stub.setCompletionFailure(Option.some(boom));
                } else if (submitted.size() == 2) {
                    inFlight.add(value);
                    stub.lateOutcomes.getFirst()
                                     .succeed(Unit.unit());
                }
            }
        };
        var manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                stub,
                                                                self,
                                                                writer,
                                                                k -> Option.option(committed.get(k)),
                                                                new ScheduledTaskManagerTest.TestLeaderManager(self),
                                                                ScheduledTaskManager.DEFAULT_COMPLETION_BOUND,
                                                                ScheduledFireObserver.NONE,
                                                                store);

        stub.unknownWithLateOutcome.set(true);
        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(ScheduledTaskKey.scheduledTaskKey("cache",
                                                                                                         artifact,
                                                                                                         method),
                                                                       ScheduledTaskValue.intervalTask(self,
                                                                                                       "1s",
                                                                                                       ExecutionMode.ALL)),
                                                   Option.none()));
        manager.onQuorumStateChange(ClusterStateNotification.active());
        var deadline = System.currentTimeMillis() + 6_000;

        while (submitted.size() < 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }

        manager.stop();
        assertThat(submitted).as("premise: fire 1 UNKNOWN, fire 2 FAILURE, the resolution")
                  .hasSizeGreaterThanOrEqualTo(3);
        var fire2 = submitted.get(1);
        var resolved = submitted.get(2);

        assertThat(fire2.lastOutcome()).as("premise: fire 2 failed").isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(resolved.fireSeq()).as("the sequence never goes backwards").isGreaterThanOrEqualTo(fire2.fireSeq());
        assertThat(resolved.lastOutcome()).as("the newer fire's FAILURE stands")
                  .isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(resolved.consecutiveFailures()).as("its streak is not reset").isEqualTo(fire2.consecutiveFailures());
        assertThat(resolved.lateResolutions()).as("fire 1 is still counted as answered").isEqualTo(1);
    }

    /// An older fire (seq 5, its response lost) is still unknown. Fire 6 times out; its answer arrives before its
    /// UNKNOWN commits. The resolution must not write the sequence backwards nor lower the gauge against a count that
    /// does not yet include fire 6: the committed pair (UNKNOWN, then the resolution) must leave fire 5 counted.
    @Test
    void lateAnswer_beforeItsUnknownCommit_neverRegressesTheSequence_orDropsAnotherFiresGauge() throws Exception {
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var self = new NodeId("node-self");
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var key = ScheduledTaskStateKey.scheduledTaskStateKey("cache", artifact, method, self);
        var committed = new ConcurrentHashMap<ScheduledTaskStateKey, ScheduledTaskStateValue>();

        committed.put(key,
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
        var submitted = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        var inFlight = new CopyOnWriteArrayList<ScheduledTaskStateValue>();
        // consensus applies what was submitted earlier first: the compare-and-set of the late answer sees those rows
        var store = new ScheduledTaskManagerTest.MapStateClaimStore(ScheduledClaimStore.inMemory(),
                                                                    committed,
                                                                    () -> inFlight.forEach(row -> committed.put(key, row)),
                                                                    submitted::add);
        Consumer<KVCommand<AetherKey>> writer = command -> {
            if (command instanceof KVCommand.Put<AetherKey, ?> put && put.value() instanceof ScheduledTaskStateValue value) {
                submitted.add(value);
                if (submitted.size() == 1) {
                    inFlight.add(value);
                    // the callee's response arrives just after the timeout, before this Put commits
                    stub.lateOutcomes.getLast()
                                     .succeed(Unit.unit());
                }
            }
        };
        var manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                stub,
                                                                self,
                                                                writer,
                                                                k -> Option.option(committed.get(k)),
                                                                new ScheduledTaskManagerTest.TestLeaderManager(self),
                                                                ScheduledTaskManager.DEFAULT_COMPLETION_BOUND,
                                                                ScheduledFireObserver.NONE,
                                                                store);

        stub.unknownWithLateOutcome.set(true);
        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(ScheduledTaskKey.scheduledTaskKey("cache",
                                                                                                         artifact,
                                                                                                         method),
                                                                       ScheduledTaskValue.intervalTask(self,
                                                                                                       "1s",
                                                                                                       ExecutionMode.ALL)),
                                                   Option.none()));
        manager.onQuorumStateChange(ClusterStateNotification.active());
        var deadline = System.currentTimeMillis() + 5_000;

        while (submitted.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }

        manager.stop();
        assertThat(submitted).as("premise: the UNKNOWN row, then the resolution").hasSizeGreaterThanOrEqualTo(2);
        var unknown = submitted.get(0);
        var resolved = submitted.get(1);

        assertThat(unknown.fireSeq()).as("premise: fire 6").isEqualTo(6);
        assertThat(unknown.completionTimeouts()).as("premise: fires 5 and 6 timed out").isEqualTo(2);
        assertThat(resolved.fireSeq()).as("the sequence never goes backwards").isEqualTo(6);
        assertThat(resolved.completionTimeouts()).as("fire 6's timeout is kept: the row is built on the UNKNOWN row it wrote")
                  .isEqualTo(2);
        assertThat(resolved.lateResolutions()).as("only fire 6 is resolved").isEqualTo(1);
        assertThat(resolved.totalExecutions()).as("fire 6 was an execution").isEqualTo(4);
        assertThat(resolved.lastOutcome()).as("fire 6 is the newest").isEqualTo(ScheduledTaskStateValue.OUTCOME_SUCCESS);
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
        startSingleModeTask(oldRegistry, oldLeader, taskKey, oldNode);
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .isPresent());
        oldLeader.stop();
        oldStub.lateOutcomes.getFirst().succeed(Unit.unit());
        awaitUntil(() -> !heldLate.isEmpty());
        var newStub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var newRegistry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var newLeader = singleModeManager(newRegistry, newStub, newNode, store::write, applier, store);

        var seqAtStop = applier.getTyped(stateKey, ScheduledTaskStateValue.class).unwrap().fireSeq();

        commitLeader(applier, newNode, 2);
        newStub.setCompletionFailure(Option.some(() -> "newer fire failed"));
        startSingleModeTask(newRegistry, newLeader, taskKey, newNode);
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

    /// The manager's committed view does not show the late write yet: only the row it keeps from the answer carries it.
    @Test
    void nextFire_keepsTheLateAnswer_whileTheCommittedViewLags() {
        var row = rowAfterLateAnswerThenNextFire(Fault.LATE_WRITE_NOT_YET_VISIBLE);

        assertThat(row.lateResolutions()).isEqualTo(1);
        assertThat(row.totalExecutions()).isEqualTo(2);
    }

    /// The late write is applied but its submission reports failure, so the manager is never told. The row it remembers
    /// predates the answer and must not win over the committed one.
    @Test
    void nextFire_keepsTheLateAnswer_whoseSubmissionReportedFailure() {
        var row = rowAfterLateAnswerThenNextFire(Fault.LATE_WRITE_REPORTED_FAILED);

        assertThat(row.lateResolutions()).isEqualTo(1);
        assertThat(row.totalExecutions()).isEqualTo(2);
    }

    /// Fire 2's row is lost, so the manager remembers a row AHEAD of the committed one, built before the late answer. It
    /// must take the answer too, or fire 3, built on it, drops it.
    @Test
    void laterFire_keepsTheLateAnswer_whenTheRememberedRowsOwnWriteWasLost() {
        var row = rowAfterLateAnswerThenNextFire(Fault.SECOND_FIRE_WRITE_LOST);

        assertThat(row.lateResolutions()).isEqualTo(1);
        assertThat(row.totalExecutions()).isEqualTo(3);
    }

    private enum Fault {
        LATE_WRITE_NOT_YET_VISIBLE,
        LATE_WRITE_REPORTED_FAILED,
        SECOND_FIRE_WRITE_LOST
    }

    /// One manager: fire 1 ends UNKNOWN and commits, its late success is applied, then the next fire completes and commits.
    /// With [Fault#SECOND_FIRE_WRITE_LOST] fire 2 runs before the late answer and its row never commits.
    private static ScheduledTaskStateValue rowAfterLateAnswerThenNextFire(Fault fault) {
        var node = new NodeId("node-self");
        var artifact = Artifact.artifact("org.example:my-slice:1.0.0").unwrap();
        var method = MethodName.methodName("cleanup").unwrap();
        var taskKey = ScheduledTaskKey.scheduledTaskKey("cache", artifact, method);
        var stateKey = ScheduledTaskStateKey.scheduledTaskStateKey("cache", artifact, method);
        var codec = FrameworkCodecs.frameworkCodecs();
        var applier = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), codec, codec);
        var store = ScheduledClaimStore.scheduledClaimStore(applier, commands -> {
            var applied = process(applier, commands);

            return fault == Fault.LATE_WRITE_REPORTED_FAILED && isLateStateWrite(commands.getFirst())
                   ? LATE_WRITE_TIMED_OUT.promise()
                   : Promise.success(applied);
        });
        var view = new ConcurrentHashMap<ScheduledTaskStateKey, ScheduledTaskStateValue>();
        var stateWrites = new AtomicInteger();
        Consumer<KVCommand<AetherKey>> writer = command -> {
            if (stateWrites.incrementAndGet() != 2 || fault != Fault.SECOND_FIRE_WRITE_LOST) {
                store.write(command);
                applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                       .onPresent(row -> view.put(stateKey, row));
            }
        };
        var stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(), Option.none());
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var leaderManager = new ScheduledTaskManagerTest.TestLeaderManager(node);

        leaderManager.setLeader(true);
        var manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                stub,
                                                                node,
                                                                writer,
                                                                key -> fault == Fault.LATE_WRITE_NOT_YET_VISIBLE
                                                                       ? Option.option(view.get(key))
                                                                       : applier.getTyped(key,
                                                                                          ScheduledTaskStateValue.class),
                                                                leaderManager,
                                                                timeSpan(30).seconds(),
                                                                ScheduledFireObserver.NONE,
                                                                store);

        commitLeader(applier, node, 1);
        stub.unknownWithLateOutcome.set(true);
        startSingleModeTask(registry, manager, taskKey, node);
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .isPresent());
        stub.unknownWithLateOutcome.set(false);

        if (fault == Fault.SECOND_FIRE_WRITE_LOST) {
            awaitUntil(() -> stateWrites.get() >= 2);
        }

        var nextCommittedFire = fault == Fault.SECOND_FIRE_WRITE_LOST ? 3 : 2;

        stub.lateOutcomes.getFirst().succeed(Unit.unit());
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .map(row -> row.lateResolutions() == 1 && row.fireSeq() == 1)
                                .or(false));
        awaitUntil(() -> applier.getTyped(stateKey, ScheduledTaskStateValue.class)
                                .map(row -> row.fireSeq() == nextCommittedFire)
                                .or(false));
        manager.stop();

        return applier.getTyped(stateKey, ScheduledTaskStateValue.class).unwrap();
    }

    private static boolean isLateStateWrite(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               && transaction.key() instanceof ScheduledTaskStateKey;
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
                                                          Consumer<KVCommand<AetherKey>> writer,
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

    private static void startSingleModeTask(ScheduledTaskRegistry registry,
                                            ScheduledTaskManager manager,
                                            ScheduledTaskKey taskKey,
                                            NodeId owner) {
        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(taskKey,
                                                                       ScheduledTaskValue.intervalTask(owner,
                                                                                                       "1s",
                                                                                                       ExecutionMode.SINGLE)),
                                                   Option.none()));
        manager.onLeaderChange(LeaderNotification.leaderChange(Option.some(owner), true));
        manager.onQuorumStateChange(ClusterStateNotification.active());
    }

    private static void awaitUntil(BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, Boolean::booleanValue, Duration.ofSeconds(10))
                 .assertMet("premise reached in time");
    }
}
