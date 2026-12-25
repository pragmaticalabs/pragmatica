package org.pragmatica.aether.invoke;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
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
import org.pragmatica.lang.Unit;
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
        node.store.resolveLate(node.stateKey, fired, base -> ScheduledTaskStateValue.lateSuccessState(base, fired))
                  .await()
                  .unwrap();
        node.fire();
        awaitUntil(() -> node.row().fireSeq() == 2);

        assertThat(node.row().lateResolutions()).isEqualTo(1);
        assertThat(node.row().totalExecutions()).as("the late one and fire 3; fire 2's write was lost").isEqualTo(2);
    }

    @Test
    void fortyFastFires_whileAWriteHangs_goOutAsTwoWrites_allNodesMode() {
        fortyFires(new Node(ExecutionMode.ALL));
    }

    /// Each of these fires takes a claim of its own: a later claim of the same scheduler does not lose an earlier fire.
    @Test
    void fortyFastFires_whileAWriteHangs_goOutAsTwoWrites_singleMode() {
        fortyFires(new Node(ExecutionMode.SINGLE));
    }

    private static void fortyFires(Node node) {
        node.hold();
        IntStream.range(0, 40).forEach(_ -> node.fire());
        node.commitHeld();
        awaitUntil(() -> node.written() && node.row().fireSeq() == 40);

        assertThat(node.stateWrites).hasSize(2);
        assertThat(node.row().totalExecutions()).isEqualTo(40);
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
        awaitUntil(() -> node.written() && node.row().skippedOverlaps() == 3);

        assertThat(node.row().totalExecutions()).as("the overridden fire is not recorded").isZero();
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
        awaitUntil(() -> node.written() && node.row().completionTimeouts() == 2 && !node.row().outcomeUnknown());

        assertThat(node.row().fireSeq()).isEqualTo(2);
        assertThat(node.row().lastOutcome()).isEmpty();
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
        awaitUntil(() -> node.row().fireSeq() == 2);

        assertThat(node.row().totalExecutions()).isEqualTo(2);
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
        awaitUntil(() -> node.written() && node.row().fireSeq() == 2);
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
        awaitUntil(() -> node.row().lateResolutions() == 1);
        node.stub.lateOutcomes.getLast().succeed(Unit.unit());
        awaitUntil(() -> node.row().fireSeq() == 2);

        assertThat(node.row().lateResolutions()).isEqualTo(2);
        assertThat(node.row().totalExecutions()).isEqualTo(2);
        assertThat(node.row().completionTimeouts()).isEqualTo(2);
        assertThat(node.row().lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_SUCCESS);
    }

    private static void awaitUntil(BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, Boolean::booleanValue, Duration.ofSeconds(10))
                 .assertMet("premise reached in time");
    }

    private record HeldWrite(KVCommand<AetherKey> command, Promise<Unit> pending) {}

    /// One scheduler over the cluster's own applier. Its outcome rows can be held in flight, then committed or lost.
    private static final class Node {
        final KVStore<AetherKey, AetherValue> applier;
        final ScheduledClaimStore store;
        final ScheduledTaskStateKey stateKey;
        final ScheduledTaskManager manager;
        final ScheduledTask task;
        final ScheduledTaskManagerTest.StubSliceInvoker stub = new ScheduledTaskManagerTest.StubSliceInvoker(new CopyOnWriteArrayList<>(),
                                                                                                             Option.none());
        final CopyOnWriteArrayList<ScheduledTaskStateValue> stateWrites = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<HeldWrite> held = new CopyOnWriteArrayList<>();
        volatile boolean holding;

        Node(ExecutionMode mode) {
            var codec = FrameworkCodecs.frameworkCodecs();
            var registry = ScheduledTaskRegistry.scheduledTaskRegistry();

            applier = new KVStore<>(MessageRouter.mutable(), codec, codec);
            store = ScheduledClaimStore.scheduledClaimStore(applier, commands -> Promise.success(process(commands)));
            stateKey = mode == ExecutionMode.ALL
                       ? ScheduledTaskStateKey.scheduledTaskStateKey("cache", ARTIFACT, METHOD, SELF)
                       : ScheduledTaskStateKey.scheduledTaskStateKey("cache", ARTIFACT, METHOD);
            manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                stub,
                                                                SELF,
                                                                this::write,
                                                                key -> applier.getTyped(key, ScheduledTaskStateValue.class),
                                                                new ScheduledTaskManagerTest.TestLeaderManager(SELF),
                                                                timeSpan(30).seconds(),
                                                                ScheduledFireObserver.NONE,
                                                                store);
            registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(TASK, ScheduledTaskValue.intervalTask(SELF, "1h", mode)),
                                                       Option.none()));
            task = registry.allTasks().getFirst();
            commitLeader();
        }

        ScheduledTaskManager.Context ctx() {
            return ((ScheduledTaskManagerAdapter) manager).ctx();
        }

        /// Returns once the fire has settled, so its outcome has been handed to the state writer.
        void fire() {
            stub.unknownWithLateOutcome.set(false);
            TaskOps.fire(ctx(), task, () -> 0L).await();
        }

        void fireUnknown() {
            stub.unknownWithLateOutcome.set(true);
            TaskOps.fire(ctx(), task, () -> 0L).await();
        }

        void skip() {
            TaskOps.recordSkippedOverlap(ctx(), task);
        }

        void hold() {
            holding = true;
        }

        void commitHeld() {
            holding = false;
            held.forEach(write -> {
                process(List.of(write.command()));
                write.pending().succeed(Unit.unit());
            });
            held.clear();
        }

        void loseHeld() {
            holding = false;
            held.forEach(write -> write.pending().fail(WRITE_LOST));
            held.clear();
        }

        boolean written() {
            return applier.getTyped(stateKey, ScheduledTaskStateValue.class).isPresent();
        }

        ScheduledTaskStateValue row() {
            return applier.getTyped(stateKey, ScheduledTaskStateValue.class).unwrap();
        }

        void claimByAnotherLeader() {
            var claimKey = ScheduledTaskClaimKey.scheduledTaskClaimKey(TASK);

            store.write(new KVCommand.Put<>(claimKey,
                                            ScheduledTaskClaimValue.claimed(store.read(claimKey), OTHER, 2, "other-claim", 1L)))
                 .await()
                 .unwrap();
        }

        private Promise<Unit> write(KVCommand<AetherKey> command) {
            if (command instanceof KVCommand.Put<?, ?> put && put.value() instanceof ScheduledTaskStateValue row) {
                stateWrites.add(row);
            }

            if (holding) {
                var pending = Promise.<Unit> promise();

                held.add(new HeldWrite(command, pending));

                return pending;
            }

            process(List.of(command));

            return Promise.success(Unit.unit());
        }

        private List<Object> process(List<KVCommand<AetherKey>> commands) {
            synchronized (applier) {
                return applier.process(new Batch<>(Batch.Id.randomId(),
                                                   commands.stream().map(_ -> CorrelationId.randomCorrelationId()).toList(),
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
