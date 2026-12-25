// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.api.ManagementApiResponses.ScheduledTaskInjectRequest;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.invoke.ScheduledClaimStore;
import org.pragmatica.aether.invoke.ScheduledFireObserver;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.ScheduledTaskStateRegistry;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// `/inject` and the scheduler's fires write one row (#3857). The route runs here over a real scheduler and a real store; the
/// answer to the scheduler's first row write is held, so its second fire waits when the inject comes.
class ScheduledTaskRoutesInjectOrderTest {
    private static final NodeId SELF = NodeId.nodeId("node-self").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:demo:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("tick").unwrap();
    private static final ScheduledTaskKey TASK = ScheduledTaskKey.scheduledTaskKey("demo", ARTIFACT, METHOD);
    private static final ScheduledTaskStateKey ROW = ScheduledTaskStateKey.scheduledTaskStateKey("demo", ARTIFACT, METHOD, SELF);

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(),
                                                                        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()),
                                                                        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()));
    private final ScheduledTaskStateRegistry stateRegistry = ScheduledTaskStateRegistry.scheduledTaskStateRegistry();
    private final AtomicInteger fires = new AtomicInteger();
    private final AtomicBoolean holdNext = new AtomicBoolean(true);
    private final List<Runnable> heldAnswers = new CopyOnWriteArrayList<>();

    @Test
    void failedInject_afterAFireThatStillWaitsForItsRow_staysTheLastResult() {
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var scheduler = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                  invoker(),
                                                                  SELF,
                                                                  command -> apply(List.of(command)).mapToUnit(),
                                                                  key -> store.getTyped(key, ScheduledTaskStateValue.class),
                                                                  noLeader(),
                                                                  timeSpan(30).seconds(),
                                                                  ScheduledFireObserver.NONE,
                                                                  ScheduledClaimStore.scheduledClaimStore(store, this::apply));
        var routes = ScheduledTaskRoutes.scheduledTaskRoutes(registry,
                                                             scheduler,
                                                             this::node,
                                                             invoker(),
                                                             stateRegistry,
                                                             () -> true);

        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(TASK, ScheduledTaskValue.intervalTask(SELF, "1s", ExecutionMode.ALL)),
                                                   Option.none()));
        scheduler.onQuorumStateChange(ClusterStateNotification.active());
        awaitUntil(() -> fires.get() == 2);
        // Draining ends the per-node timer: no third fire.
        scheduler.onDrainInitiated();
        awaitUntil(() -> scheduler.tryClaim(TASK));
        scheduler.release(TASK);

        var response = routes.handleInjectForTest(new ScheduledTaskInjectRequest("demo", ARTIFACT.asString(), METHOD.name()));

        // A route with a write path of its own commits its row here; one that hands it to the scheduler's queue is still waiting.
        response.await(timeSpan(500).millis());
        heldAnswers.forEach(Runnable::run);
        response.await(timeSpan(10).seconds());
        awaitUntil(() -> row().totalExecutions() == 2);
        var last = row();

        scheduler.stop();
        assertThat(last.lastOutcome()).isEqualTo(ScheduledTaskStateValue.OUTCOME_FAILURE);
        assertThat(last.consecutiveFailures()).isEqualTo(1);
        assertThat(last.lastFailureMessage()).isNotEmpty();
    }

    private ScheduledTaskStateValue row() {
        return store.getTyped(ROW, ScheduledTaskStateValue.class).unwrap();
    }

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        var applied = process(commands);

        if (holdNext.getAndSet(false)) {
            var answer = Promise.<List<Object>> promise();

            heldAnswers.add(() -> answer.succeed(applied));

            return answer;
        }

        return Promise.success(applied);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<Object> process(List<KVCommand<AetherKey>> commands) {
        synchronized (store) {
            var applied = store.<Object> process(store.createBatch(commands));

            commands.stream()
                    .filter(KVCommand.Put.class::isInstance)
                    .forEach(put -> stateRegistry.onStatePut(new ValuePut<>((KVCommand.Put) put, Option.none())));

            return applied;
        }
    }

    @SuppressWarnings("unchecked")
    private ManageableNode node() {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, args) -> switch (method.getName()) {
                                                           case "self" -> SELF;
                                                           case "kvStore" -> store;
                                                           case "apply" -> apply((List<KVCommand<AetherKey>>) args[0]);
                                                           default -> throw new UnsupportedOperationException(method.getName());
                                                       });
    }

    /// A scheduled fire passes its completion bound and succeeds; an inject passes none and fails.
    private SliceInvoker invoker() {
        return (SliceInvoker) Proxy.newProxyInstance(SliceInvoker.class.getClassLoader(),
                                                     new Class[]{SliceInvoker.class},
                                                     (_, method, args) -> switch (method.getName()) {
                                                         case "hasLocalSlice" -> true;
                                                         case "invokeAwaitingCompletion" -> args.length == 4
                                                                                            ? scheduledFire()
                                                                                            : Causes.cause("inject failed").promise();
                                                         default -> throw new UnsupportedOperationException(method.getName());
                                                     });
    }

    private Promise<Unit> scheduledFire() {
        fires.incrementAndGet();

        return Promise.success(Unit.unit());
    }

    private static LeaderManager noLeader() {
        return (LeaderManager) Proxy.newProxyInstance(LeaderManager.class.getClassLoader(),
                                                      new Class[]{LeaderManager.class},
                                                      (_, method, _) -> switch (method.getName()) {
                                                          case "isLeader" -> false;
                                                          case "leader", "currentLeaderEpoch" -> Option.none();
                                                          default -> null;
                                                      });
    }

    private static void awaitUntil(BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, Boolean::booleanValue, Duration.ofSeconds(15))
                 .assertMet("reached in time");
    }
}
