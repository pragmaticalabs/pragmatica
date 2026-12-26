// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.node.machine.NodeFsm;
import org.pragmatica.aether.deployment.node.machine.NodeFsmConfig;
import org.pragmatica.aether.deployment.node.machine.NodeFsmEffect;
import org.pragmatica.aether.deployment.node.machine.NodeFsmInput;
import org.pragmatica.aether.deployment.node.machine.NodeFsmTimings;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue.NamedAddress;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;

/// A node FSM interpreter assembled the way PR C will assemble it, from the production pieces: the real `NodeFsm`, `Submitter`,
/// `KvSnapshotter`, `FsmMailbox`/`FsmTimers`/`NodeFsmInterpreter` and the real `KVStore` applier (committing at increasing slots), with a
/// manual clock and a scriptable local runtime. The KV routes below do what `Fsm2Routes` will do (PR C): stamp the notification with
/// `(revision, replay)` and deliver it to the interpreter, own-node filter included.
final class NodeRig implements AutoCloseable {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    final ManualTimerService clock = new ManualTimerService();
    /// The node's only source of submission ids. A test that needs a stamp above the node's last id takes it here: ids of two sources minted
    /// in one millisecond have no order.
    final SubmissionIds submissionIds = SubmissionIds.submissionIds();
    final MessageRouter.MutableRouter router = MessageRouter.mutable();
    final KVStore<AetherKey, AetherValue> store = WiringFixtures.store(router);
    final Applier applier = new Applier(store);
    final StubCluster cluster = WiringFixtures.over(applier);
    final BootTokens tokens = BootTokens.bootTokens(SELF_TOKEN);
    final LocalOpsDouble localOps = new LocalOpsDouble();
    final List<NodeFsmEffect> sunk = Collections.synchronizedList(new ArrayList<>());
    final List<String> stepped = Collections.synchronizedList(new ArrayList<>());
    final Set<String> stepThreads = Collections.synchronizedSet(new java.util.HashSet<>());
    final AtomicInteger selfReady = new AtomicInteger();
    final AtomicInteger snapshots = new AtomicInteger();
    final NodeFsmTimings timings;
    final NodeFsmInterpreter interpreter;
    private final AtomicInteger barrier = new AtomicInteger();
    private final RigMailbox mailbox;
    private final AtomicInteger settlements = new AtomicInteger();
    volatile long wall = 1_760_000_100_000L;
    /// What the slice store reports loaded at a snapshot; a test that re-enters the node over slices its first incarnation loaded sets it.
    volatile Set<Artifact> loaded = Set.of();
    /// v3886a: while set, every snapshot read throws it (the entry's snapshot, the recovery cycle's included).
    volatile RuntimeException snapshotFault;
    /// #3886 M2: the next effect handed to the sink throws, once: the step that produced it has already committed its state, the rest of its effects are dropped.
    private final AtomicBoolean failNextSink = new AtomicBoolean();
    /// Arms `failNextSink` when the consumer takes this input (empty: none). Naming the input keeps any other one from taking the fault (#4655).
    private volatile String failSinkOf = "";

    NodeRig() {
        this(NodeFsmTimings.nodeFsmTimings());
    }

    NodeRig(NodeFsmTimings timings) {
        this(timings, true);
    }

    /// `started` false leaves the consumer unstarted (a node closed before it ran).
    NodeRig(boolean started) {
        this(NodeFsmTimings.nodeFsmTimings(), started);
    }

    NodeRig(NodeFsmTimings timings, boolean started) {
        this(timings, started, null);
    }

    /// `ops` replaces the scriptable local runtime: the real executor over the real adapter, for the tests that run a chain end to end.
    NodeRig(NodeFsmTimings timings, boolean started, LocalOps ops) {
        this(timings, started, ops, ReplayRule.CORE);
    }

    /// A node of the role `replayRule` names (design D8): [ReplayRule#WORKER] for a worker's interpreter.
    NodeRig(ReplayRule replayRule) {
        this(NodeFsmTimings.nodeFsmTimings(), true, null, replayRule);
    }

    private NodeRig(NodeFsmTimings timings, boolean started, LocalOps ops, ReplayRule replayRule) {
        this.timings = timings;
        var config = NodeFsmConfig.nodeFsmConfig(SELF, PROCESS).withTimings(timings);
        var fsm = NodeFsm.nodeFsm(config, () -> wall, submissionIds::next);
        var submitter = Submitter.submitter(() -> cluster, Submitter.CommittedReader.committedReader(store));

        interpreter = NodeFsmInterpreter.nodeFsmInterpreter(new NodeFsmInterpreter.Parts(fsm,
                                                                                         submitter,
                                                                                         KvSnapshotter.kvSnapshotter(store),
                                                                                         () -> {
                                                                                             var fault = snapshotFault;

                                                                                             snapshots.incrementAndGet();
                                                                                             if (fault != null) {
                                                                                                 throw fault;
                                                                                             }
                                                                                             return loaded;
                                                                                         },
                                                                                         tokens::tokenOf,
                                                                                         ops == null
                                                                                         ? localOps
                                                                                         : ops,
                                                                                         clock,
                                                                                         this::sink,
                                                                                         selfReady::incrementAndGet,
                                                                                         (_, input, _) -> {
                                                                                             stepThreads.add(Thread.currentThread().getName());
                                                                                             var held = gate;

                                                                                             stepped.add(input);
                                                                                             holdAt(held);
                                                                                         }),
                                                                  FsmRuntime.STOP_WAIT_MS,
                                                                  replayRule);
        mailbox = RigMailbox.rigMailbox(interpreter, this::armFaults, this::handled, this::outcomesHandled);
        routes();
        applier.commitLeader(LEADER);

        if (started) {
            interpreter.start();
        }
    }

    /// While set, the consumer thread parks after stepping an input until the latch opens: a test queues several items behind it, in a fixed order.
    volatile CountDownLatch gate;

    private void sink(NodeFsmEffect effect) {
        if (failNextSink.compareAndSet(true, false)) {
            throw new IllegalStateException("injected: the sink throws (#3886)");
        }

        sunk.add(effect);
    }

    /// #3886 M2: the first effect the sink receives from the step of the next `input` the consumer takes throws (arm it before the input that leads to it).
    NodeRig failSinkOf(String input) {
        failSinkOf = input;

        return this;
    }

    private void armFaults(Object input) {
        if (input.getClass().getSimpleName().equals(failSinkOf)) {
            failSinkOf = "";
            failNextSink.set(true);
        }
    }

    private void handled(Object input) {
        if (input instanceof NodeFsmInput.WriteSettled) {
            settlements.incrementAndGet();
        }
    }

    /// One `WriteSettled` per answered submission, and no local op outcome still on a thread of its own.
    private boolean outcomesHandled() {
        return settlements.get() >= cluster.answered(true).size() && localOps.inFlight.get() == 0;
    }

    /// `held` is read before the input is recorded: a test that has seen the record may set the next gate at once.
    private void holdAt(CountDownLatch held) {
        if (held != null) {
            RigMailbox.await("the gate opens", () -> held.getCount() == 0);
        }
    }

    private void routes() {
        router.addRoute(KVStoreNotification.ValuePut.class, this::onPut);
        router.addRoute(KVStoreNotification.ValueRemove.class, this::onRemove);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void onPut(KVStoreNotification.ValuePut put) {
        var key = put.cause().key();
        var value = put.cause().value();

        input(key, value).onPresent(this::kv);
    }

    @SuppressWarnings({"rawtypes"})
    private void onRemove(KVStoreNotification.ValueRemove remove) {
        removal(remove.cause().key()).onPresent(this::kv);
    }

    private void kv(NodeFsmInput input) {
        interpreter.deliverKv(input, store.notificationRevision().or(0L), store.isReplaying());
    }

    private Option<NodeFsmInput> input(Object key, Object value) {
        return switch (key) {
            case SliceDesiredKey k when k.nodeId().equals(SELF) && value instanceof SliceDesiredValue v -> Option.some(new NodeFsmInput.DesiredPut(k.artifact(), v));
            case SliceObservedKey k when value instanceof SliceObservedValue v ->
                Option.some(new NodeFsmInput.ObservedPut(k.nodeId(), k.artifact(), v, tokens.tokenOf(k.nodeId())));
            case SliceTargetKey k when value instanceof SliceTargetValue v -> Option.some(new NodeFsmInput.TargetPut(k.artifactBase(), v.currentVersion()));
            default -> Option.none();
        };
    }

    private Option<NodeFsmInput> removal(Object key) {
        return switch (key) {
            case SliceDesiredKey k when k.nodeId().equals(SELF) -> Option.some(new NodeFsmInput.DesiredRemove(k.artifact()));
            case SliceObservedKey k -> Option.some(new NodeFsmInput.ObservedRemove(k.nodeId(), k.artifact()));
            case SliceTargetKey k -> Option.some(new NodeFsmInput.TargetRemove(k.artifactBase()));
            default -> Option.none();
        };
    }

    // -- scenario steps ------------------------------------------------------------------------------------------------
    /// The bindings the publish of the owner commits: a stream alias of an owned slice has an address only through them.
    NodeRig ownerBinds(String alias) {
        var address = ResourceAddress.resourceAddress("owner", alias, "1.0.0").unwrap();

        applier.put(new BlueprintStreamBindingsKey(TARGET_OWNER),
                    BlueprintStreamBindingsValue.blueprintStreamBindingsValue(List.of(NamedAddress.namedAddress(alias, address))));

        return this;
    }

    NodeRig permit(Artifact artifact) {
        applier.put(new SliceTargetKey(artifact.base()), SliceTargetValue.sliceTargetValue(artifact.version(), 1, 1, TARGET_OWNER));

        return this;
    }

    /// The leader's goal for `artifact` on this node: a `LeaderAuthorized` value, so it is committed by a `LeaderTransaction`.
    NodeRig goal(Artifact artifact, SliceGoal goal) {
        applier.commit(List.of(WiringFixtures.put(store, "goal-" + applier.slot(), LEADER, artifact, goal)));

        return this;
    }

    NodeRig enter() {
        interpreter.requestEntry(false);

        return settle();
    }

    /// Waits until the FSM is at rest: the mailbox is empty, the inputs its own steps enqueued included, and the outcome of every answered
    /// submission is handled (#4655).
    NodeRig settle() {
        mailbox.settle(this::deliverBarrier);

        return this;
    }

    private Object deliverBarrier() {
        var input = new NodeFsmInput.ConfigChanged("barrier-" + barrier.incrementAndGet());

        mailbox.barrier(input);
        interpreter.deliver(input);

        return input;
    }

    long countOf(String input) {
        synchronized (stepped) {
            return stepped.stream().filter(input::equals).count();
        }
    }

    /// The rounds counted at submission (`submissions_total{fsm=node, kind, outcome=submitted}`), one per Submit that left for the engine.
    long submitted(String kind) {
        synchronized (sunk) {
            return sunk.stream()
                       .filter(NodeFsmEffect.Metric.class::isInstance)
                       .map(NodeFsmEffect.Metric.class::cast)
                       .filter(m -> m.name().equals("aether_deployment_fsm_submissions_total"))
                       .filter(m -> kind.equals(m.labels().get("kind")) && "submitted".equals(m.labels().get("outcome")))
                       .mapToLong(NodeFsmEffect.Metric::delta)
                       .sum();
        }
    }

    long metric(String input, String result) {
        synchronized (sunk) {
            return sunk.stream()
                       .filter(NodeFsmEffect.Metric.class::isInstance)
                       .map(NodeFsmEffect.Metric.class::cast)
                       .filter(m -> m.name().equals("aether_deployment_fsm_inputs_total"))
                       .filter(m -> input.equals(m.labels().get("input")) && result.equals(m.labels().get("result")))
                       .mapToLong(NodeFsmEffect.Metric::delta)
                       .sum();
        }
    }

    Option<SliceObservedState> stateOf(Artifact artifact) {
        return Option.option(store.get(SliceObservedKey.sliceObservedKey(SELF, artifact)).or((AetherValue) null))
                     .filter(SliceObservedValue.class::isInstance)
                     .map(SliceObservedValue.class::cast)
                     .map(SliceObservedValue::state);
    }

    void awaitState(Artifact artifact, SliceObservedState state) {
        RigMailbox.await(artifact + " is " + state, () -> stateOf(artifact).map(state::equals).or(false));
    }

    void awaitThat(BooleanSupplier condition) {
        RigMailbox.await("the awaited condition holds", condition);
    }

    @Override
    public void close() {
        interpreter.close();
    }
}
