// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.invoke.ScheduledFireObserver;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.ScheduledTaskStateRegistry;
import org.pragmatica.aether.invoke.SliceInvoker;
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
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The scheduler as the node wires it reads a task's row from the committed state (#3857), not from the view fed by
/// notifications, which can be behind it.
class SchedulerCommittedRowWiringTest {
    private static final NodeId SELF = NodeId.nodeId("node-self").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:demo:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("tick").unwrap();
    private static final ScheduledTaskStateKey ROW = ScheduledTaskStateKey.scheduledTaskStateKey("demo", ARTIFACT, METHOD, SELF);

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(),
                                                                        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()),
                                                                        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()));

    @Test
    void fire_keepsACommittedRow_whoseNotificationIsNotDeliveredYet() {
        var once = ScheduledTaskStateValue.successState(Option.none(), 0L, 1L);
        var committed = ScheduledTaskStateValue.successState(Option.some(once), 0L, 2L);
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var undelivered = ScheduledTaskStateRegistry.scheduledTaskStateRegistry();

        process(List.of(new KVCommand.Put<>(ROW, committed)));
        var scheduler = SliceRuntimeAssembly.schedulerOver(registry,
                                                           undelivered,
                                                           succeedingInvoker(),
                                                           SELF,
                                                           store,
                                                           commands -> Promise.success(process(commands)),
                                                           noLeader(),
                                                           ScheduledFireObserver.NONE);

        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(ScheduledTaskKey.scheduledTaskKey("demo", ARTIFACT, METHOD),
                                                                       ScheduledTaskValue.intervalTask(SELF, "1s", ExecutionMode.ALL)),
                                                   Option.none()));
        scheduler.onQuorumStateChange(ClusterStateNotification.active());
        awaitUntil(() -> !row().equals(committed));
        var afterTheFire = row();

        scheduler.stop();
        assertThat(afterTheFire.totalExecutions()).as("the two committed runs and this fire").isGreaterThanOrEqualTo(3);
    }

    private ScheduledTaskStateValue row() {
        return store.getTyped(ROW, ScheduledTaskStateValue.class).unwrap();
    }

    private List<Object> process(List<KVCommand<AetherKey>> commands) {
        synchronized (store) {
            return store.process(store.createBatch(commands));
        }
    }

    private static SliceInvoker succeedingInvoker() {
        return (SliceInvoker) Proxy.newProxyInstance(SliceInvoker.class.getClassLoader(),
                                                     new Class[]{SliceInvoker.class},
                                                     (_, method, _) -> switch (method.getName()) {
                                                         case "hasLocalSlice" -> true;
                                                         case "invokeAwaitingCompletion" -> Promise.success(Unit.unit());
                                                         default -> throw new UnsupportedOperationException(method.getName());
                                                     });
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
