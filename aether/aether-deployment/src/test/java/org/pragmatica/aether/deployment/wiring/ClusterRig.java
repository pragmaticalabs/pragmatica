// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.AbsenceBounds;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterFsm;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.Seams;
import org.pragmatica.aether.deployment.cluster.fsm2.Settings;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.swim.SwimConfig;

import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;

/// A cluster FSM interpreter assembled the way PR C will assemble it, from the production pieces: the real `ClusterFsm`, `Submitter`,
/// `KvSnapshotter`, `FsmMailbox`/`FsmTimers`/`ClusterFsmInterpreter` and the real `KVStore` applier (committing at increasing slots), with a manual
/// clock. The KV routes below do what `Fsm2Routes` will do (PR C): stamp each notification with `(revision, replay)` and deliver it.
final class ClusterRig implements AutoCloseable {
    static final NodeId CORE_2 = NodeId.nodeId("core-2").unwrap();
    static final NodeId CORE_3 = NodeId.nodeId("core-3").unwrap();
    static final long START_WALL = 1_760_000_000_000L;
    static final long START_MONO = 5_000_000_000L;

    final ManualTimerService clock = new ManualTimerService();
    final MessageRouter.MutableRouter router = MessageRouter.mutable();
    final KVStore<AetherKey, AetherValue> store = WiringFixtures.store(router);
    final Applier applier = new Applier(store);
    final StubCluster cluster = WiringFixtures.over(applier);
    final List<ClusterEffect> sunk = Collections.synchronizedList(new ArrayList<>());
    final List<String> stepped = Collections.synchronizedList(new ArrayList<>());
    final Set<String> stepThreads = Collections.synchronizedSet(new java.util.HashSet<>());
    final AtomicInteger snapshots = new AtomicInteger();
    final ClusterFsmInterpreter interpreter;
    private static final int SETTLE_ROUNDS = 100;
    private final AtomicInteger barrier = new AtomicInteger();
    private final AtomicInteger outcomesTaken = new AtomicInteger();
    private volatile java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(0);
    private volatile String gatedInput = "";
    /// The committed leader changes without the FSM hearing of it yet: the window the pre-submit self-check exists for.
    volatile boolean muteLeaderNotifications;
    /// The seams the next `Rebuild` reads; the default is a three-core roster with no `coreView`.
    volatile Seams supplied;
    /// The seams the model held at the end of its last `Rebuild` step.
    volatile Seams atRebuild;
    /// The model at the end of the last `Rebuild` step that left the FSM Active (#3886: what a recovery's `Rebuild` derived, before anything later heals it).
    volatile ClusterModel modelAtRebuild;
    /// The DEAD set the next `Rebuild` reads from local membership; the default is empty.
    volatile ClusterInput.DeadSet dead = ClusterInput.DeadSet.NONE;
    /// The next snapshot read fails once: the `Rebuild` of that activation is lost, and the FSM rests in `Rebuilding`.
    volatile boolean failNextSnapshot;
    /// #3886: that many further snapshot reads throw after `failNextSnapshot` was spent (the recovery's own read failing while Rebuilding).
    volatile int failMoreSnapshots;
    /// #3886 M1: the next `ClusterFsm.step` throws at its first line (the clock read), once. The kept state is what a throw anywhere in a step leaves: the step's copy is discarded.
    private final AtomicBoolean failNextStep = new AtomicBoolean();
    /// #3886 M2: the n-th effect handed to the sink from now on throws, once (0: disarmed): the step that produced it has already committed its state, and the
    /// rest of its effects are dropped.
    private final AtomicInteger sinkCountdown = new AtomicInteger();
    /// #3886 M2, a poison step: every `Metric` of this name handed to the sink throws, until [#unpoison()] (empty: none).
    private volatile String poisonedMetric = "";
    /// #3886: arms `sinkCountdown` with `failSinkAt` when the consumer takes this input, so the n-th sink effect of its step throws (empty: none).
    private volatile String failSinkOf = "";
    private volatile int failSinkAt;
    /// #3886: arms `failNextStep` when the consumer takes this input, so its step is the one that throws (empty: none). Naming the input, not a
    /// position in the mailbox, is what keeps a settle barrier from taking the fault (#4622).
    private volatile String failStepOf = "";
    /// #4622: the next reconcile pass delivers a settle barrier from inside its own step, ahead of everything that pass enqueues.
    private volatile boolean barrierInsidePass;
    /// Lane L6b: where a sunk `SendDrainCommand` goes besides `sunk` (nowhere by default, as in production until L7).
    private volatile Consumer<ClusterEffect.SendDrainCommand> drainTransport = _ -> {};

    ClusterRig() {
        this(FsmRuntime.STOP_WAIT_MS);
    }

    /// `stopWaitMs` is the wait a `close()` gives a consumer that is inside an input (design 7).
    ClusterRig(long stopWaitMs) {
        this(stopWaitMs, Timing.DEFAULT);
    }

    /// A rig whose FSM runs on `timing` (the tick is `timeouts.deployment.reconciliation_interval` in production, `Fsm2System`).
    ClusterRig(Timing timing) {
        this(FsmRuntime.STOP_WAIT_MS, timing);
    }

    private ClusterRig(long stopWaitMs, Timing timing) {
        var settings = Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds()).withTiming(timing);
        var fsm = ClusterFsm.clusterFsm(settings, this::wallMs, () -> START_MONO + clock.nowMs * 1_000_000L);
        var submitter = Submitter.submitter(() -> cluster, Submitter.CommittedReader.committedReader(store));

        interpreter = ClusterFsmInterpreter.clusterFsmInterpreter(new ClusterFsmInterpreter.Parts(fsm,
                                                                                                  submitter,
                                                                                                  KvSnapshotter.kvSnapshotter(store),
                                                                                                  this::seams,
                                                                                                  Map::of,
                                                                                                  () -> dead,
                                                                                                  clock,
                                                                                                  this::sink,
                                                                                                  this::stepped),
                                                                  stopWaitMs);
        router.addRoute(KVStoreNotification.ValuePut.class, this::onPut);
        router.addRoute(KVStoreNotification.ValueRemove.class, this::onRemove);
        armFaultsWhenTaken();
        applier.commitLeader(LEADER);
        interpreter.start();
    }

    /// #4622: wraps the mailbox's handler so the named faults are armed on the consumer thread for exactly the item about to be handled. Production
    /// has no seam that sees an input before its step, hence the reflective write; it happens before `start()` creates the consumer thread.
    @SuppressWarnings("unchecked")
    private void armFaultsWhenTaken() {
        try {
            var mailboxField = FsmRuntime.class.getDeclaredField("mailbox");
            var handlerField = FsmMailbox.class.getDeclaredField("handler");

            mailboxField.setAccessible(true);
            handlerField.setAccessible(true);

            var mailbox = mailboxField.get(interpreter);
            var handler = (Consumer<Object>) handlerField.get(mailbox);
            Consumer<Object> arming = item -> armThenHandle(item, handler);

            handlerField.set(mailbox, arming);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("the rig cannot reach the mailbox handler", e);
        }
    }

    private void armThenHandle(Object item, Consumer<Object> handler) {
        var input = inputOf(item);

        armFaults(input);

        if (input.equals("WriteSettled")) {
            outcomesTaken.incrementAndGet();
        }

        handler.accept(item);
    }

    /// The name the fault is armed by: the input's for an item that carries one, the item's own kind otherwise. Never empty, which is what "disarmed" is.
    private static String inputOf(Object item) {
        return switch (item) {
            case FsmItem.Input<?, ?> input -> input.input().getClass().getSimpleName();
            case FsmItem.Kv<?, ?> kv -> kv.input().getClass().getSimpleName();
            default -> item.getClass().getSimpleName();
        };
    }

    private void armFaults(String input) {
        if (input.equals(failSinkOf)) {
            failSinkOf = "";
            sinkCountdown.set(failSinkAt);
        }

        if (input.equals(failStepOf)) {
            failStepOf = "";
            failNextStep.set(true);
        }
    }

    static AbsenceBounds bounds() {
        var swim = SwimConfig.DEFAULT;

        return AbsenceBounds.derive(swim.suspectTimeout(),
                                    SwimSettings.swimSettings().suspectTimeout(),
                                    swim.lhmMaxScore(),
                                    SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER,
                                    TimeSpan.timeSpan(30).seconds(),
                                    ClusterTimeouts.clusterTimeouts().communityAbsence(),
                                    TimeSpan.timeSpan(5).seconds()
                                            .plus(swim.period())
                                            .plus(MembershipConfig.membershipConfig().splitTimeout()))
                            .unwrap();
    }

    private long wallMs() {
        if (failNextStep.compareAndSet(true, false)) {
            throw new IllegalStateException("injected: the step throws (#3886)");
        }

        return START_WALL + clock.nowMs;
    }

    private void sink(ClusterEffect effect) {
        if (sinkCountdown.get() > 0 && sinkCountdown.decrementAndGet() == 0) {
            throw new IllegalStateException("injected: the sink throws (#3886)");
        }

        if (effect instanceof ClusterEffect.Metric metric && metric.name().equals(poisonedMetric)) {
            throw new IllegalStateException("injected: a poison step, the sink throws on " + poisonedMetric + " (#3886)");
        }

        sunk.add(effect);
        if (barrierInsidePass && effect instanceof ClusterEffect.Metric metric && metric.name().equals("aether_deployment_fsm_reconcile_passes_total")) {
            barrierInsidePass = false;
            deliverBarrier();
        }

        if (effect instanceof ClusterEffect.SendDrainCommand command) {
            drainTransport.accept(command);
        }
    }

    private Seams seams() {
        snapshots.incrementAndGet();
        if (failNextSnapshot) {
            failNextSnapshot = false;
            throw new IllegalStateException("snapshot unavailable");
        }

        if (failMoreSnapshots > 0) {
            failMoreSnapshots--;
            throw new IllegalStateException("snapshot unavailable");
        }

        return supplied != null
               ? supplied
               : Seams.UNWIRED.withCountedCores(Set.of(SELF, CORE_2, CORE_3)).withReady(Set.of(SELF, CORE_2, CORE_3));
    }

    private void stepped(String fsm, String input, long nanos) {
        stepThreads.add(Thread.currentThread().getName());
        stepped.add(input);
        if (input.equals("Rebuild") && interpreter.state() instanceof ClusterState.Active active) {
            atRebuild = active.model().seams();
            modelAtRebuild = active.model();
        }

        if (input.equals(gatedInput)) {
            await().atMost(Duration.ofSeconds(10)).until(() -> gate.getCount() == 0);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void onPut(KVStoreNotification.ValuePut put) {
        var key = put.cause().key();
        var value = put.cause().value();

        if (key instanceof AetherKey aetherKey && value instanceof AetherValue aetherValue) {
            kv(new ClusterInput.KvPut(aetherKey, aetherValue));
        } else if (key instanceof LeaderKey && value instanceof LeaderValue leader && !muteLeaderNotifications) {
            kv(new ClusterInput.LeaderObserved(leader));
        }
    }

    @SuppressWarnings({"rawtypes"})
    private void onRemove(KVStoreNotification.ValueRemove remove) {
        if (remove.cause().key() instanceof AetherKey key) {
            kv(new ClusterInput.KvRemove(key));
        }
    }

    private void kv(ClusterInput input) {
        interpreter.deliverKv(input, store.notificationRevision().or(0L), store.isReplaying());
    }

    // -- scenario steps ------------------------------------------------------------------------------------------------
    /// Holds the consumer inside the observer of its next `input` step until [#release()].
    void holdConsumerAt(String input) {
        gate = new java.util.concurrent.CountDownLatch(1);
        gatedInput = input;
    }

    void release() {
        gatedInput = "";
        gate.countDown();
    }

    /// #3886 M1: the step of the next `input` the consumer takes from the mailbox throws (arm it before the input that leads to it).
    ClusterRig failStepOf(String input) {
        failStepOf = input;

        return this;
    }

    /// #3886 M1: the next step throws.
    ClusterRig failNextStep() {
        failNextStep.set(true);

        return this;
    }

    /// #3886 M2: the next effect of the next step throws in the sink, after the step committed its state.
    ClusterRig failNextSink() {
        sinkCountdown.set(1);

        return this;
    }

    /// #3886 M2: the `n`-th effect the sink receives from the step of the next `input` the consumer takes throws (arm it before the input that leads to it).
    ClusterRig failSinkOf(String input, int n) {
        failSinkAt = n;
        failSinkOf = input;

        return this;
    }

    /// #3886 M2, poison: every `Metric` named `name` throws in the sink until [#unpoison()].
    ClusterRig poison(String name) {
        poisonedMetric = name;

        return this;
    }

    ClusterRig unpoison() {
        poisonedMetric = "";

        return this;
    }

    ClusterRig activate() {
        interpreter.activate();

        return settle();
    }

    /// #3886: activates WITHOUT the settle barrier, for a test that waits for the armed failure itself before it settles.
    ClusterRig activateUnsettled() {
        interpreter.activate();

        return this;
    }

    /// A target of `instances` for `artifact`: the leader places goals for it.
    ClusterRig target(Artifact artifact, int instances) {
        applier.put(new SliceTargetKey(artifact.base()), SliceTargetValue.sliceTargetValue(artifact.version(), instances, 1));

        return this;
    }

    /// A committed DEPARTED record for `node` naming `process`, written the way the leader writes it: one `LeaderTransaction`.
    ClusterRig departed(NodeId node, AetherValue.ProcessIncarnation process) {
        var key = AetherKey.NodeDepartureKey.nodeDepartureKey(node);
        var value = new AetherValue.NodeDepartureValue(AetherValue.DepartureState.DEPARTED,
                                                       1L,
                                                       process,
                                                       Option.some(AetherValue.DepartureCause.NODE_REMOVED),
                                                       START_WALL);

        applier.commit(List.of(new KVCommand.LeaderTransaction<>(key,
                                                                                                      "departed-" + node.id(),
                                                                                                      LEADER,
                                                                                                      List.of(),
                                                                                                      List.of(new KVCommand.Mutation<>(key,
                                                                                                                                                                              Option.none(),
                                                                                                                                                                              Option.some(value))))));

        return this;
    }

    ClusterRig settle() {
        // Idle is more than an empty mailbox. A step may enqueue a follow-up behind a barrier already queued, and the outcome of an
        // answered submission is delivered from another thread. So: every owed outcome was taken before this barrier went in, and
        // nothing is queued behind it.
        for (var round = 0; round < SETTLE_ROUNDS; round++) {
            var taken = outcomesTaken.get();

            passBarrier();

            if (interpreter.mailboxDepth() == 0 && taken >= cluster.answeredCommands()) {
                return this;
            }

            awaitOutcomes();
        }

        throw new AssertionError("the interpreter did not go idle after " + SETTLE_ROUNDS + " barriers");
    }

    private void awaitOutcomes() {
        await().atMost(Duration.ofSeconds(10)).until(() -> outcomesTaken.get() >= cluster.answeredCommands());
    }

    private void passBarrier() {
        var before = countOf("ProcessKnown");

        deliverBarrier();
        awaitBarrier(before);
    }

    /// #4622: [#target] followed by a [#settle()] whose barrier reaches the mailbox while the pass that target leads to is still inside its step.
    ClusterRig targetSettledFromInsideThePass(Artifact artifact, int instances) {
        var before = countOf("ProcessKnown");

        barrierInsidePass = true;
        target(artifact, instances);

        return awaitBarrier(before);
    }

    private void deliverBarrier() {
        // An inert input: an unknown node's token 0 is what the admission already holds for it, so it changes no row and no clock.
        interpreter.deliver(new ClusterInput.ProcessKnown(NodeId.nodeId("barrier-" + barrier.incrementAndGet()).unwrap(), 0L));
    }

    private ClusterRig awaitBarrier(long before) {
        await().atMost(Duration.ofSeconds(10)).until(() -> countOf("ProcessKnown") > before);

        return this;
    }

    long countOf(String input) {
        synchronized (stepped) {
            return stepped.stream().filter(input::equals).count();
        }
    }

    long metric(String input, String result) {
        synchronized (sunk) {
            return sunk.stream()
                       .filter(ClusterEffect.Metric.class::isInstance)
                       .map(ClusterEffect.Metric.class::cast)
                       .filter(m -> m.name().equals("aether_deployment_fsm_inputs_total"))
                       .filter(m -> input.equals(m.tags().get("input")) && result.equals(m.tags().get("result")))
                       .mapToLong(ClusterEffect.Metric::delta)
                       .sum();
        }
    }

    /// The total of the sunk counter `name`, over all its tags.
    long counter(String name) {
        synchronized (sunk) {
            return sunk.stream()
                       .filter(ClusterEffect.Metric.class::isInstance)
                       .map(ClusterEffect.Metric.class::cast)
                       .filter(m -> m.name().equals(name))
                       .mapToLong(ClusterEffect.Metric::delta)
                       .sum();
        }
    }

    /// Lane L6b: every sunk `SendDrainCommand` is handed to `transport` from now on, on the interpreter's thread.
    ClusterRig onDrainCommand(Consumer<ClusterEffect.SendDrainCommand> transport) {
        drainTransport = transport;

        return this;
    }

    /// Lane L6b: the `SendDrainCommand` effects sunk so far, in order.
    List<ClusterEffect.SendDrainCommand> drainCommands() {
        synchronized (sunk) {
            return sunk.stream().filter(ClusterEffect.SendDrainCommand.class::isInstance).map(ClusterEffect.SendDrainCommand.class::cast).toList();
        }
    }

    long routed(Class<?> event) {
        synchronized (sunk) {
            return sunk.stream().filter(ClusterEffect.Route.class::isInstance).map(ClusterEffect.Route.class::cast).filter(r -> event.isInstance(r.event())).count();
        }
    }

    boolean isActive() {
        return interpreter.state() instanceof ClusterState.Active;
    }

    void awaitThat(BooleanSupplier condition) {
        await().atMost(Duration.ofSeconds(10)).until(condition::getAsBoolean);
    }

    @Override
    public void close() {
        interpreter.close();
    }
}
