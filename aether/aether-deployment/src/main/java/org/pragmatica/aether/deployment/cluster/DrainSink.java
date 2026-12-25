// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import org.pragmatica.aether.deployment.cluster.FenceFailure.AttemptCancelled;
import org.pragmatica.aether.deployment.cluster.FenceFailure.CalledUnderOwnerMonitor;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.slf4j.LoggerFactory;


/// The narrowest sink of a DRAIN request: every writer of a DRAIN passes through one implementation.
public interface DrainSink {
    /// Requests a drain of `target`; `gate` runs once, in the continuation, before the write.
    Promise<Unit> request(NodeId target, DrainGate gate);

    /// The attempt that requested the drain of `target` is over, and the command is not: the sink forgets what it held for the
    /// attempt (#2315). Called when an attempt ends without a clear of the command (a failed request, an eviction at its gate); the
    /// sink that holds nothing keeps the default. A clear of the command ends the attempt through `drainCommandClear` instead.
    @Contract
    default void release(NodeId target) {}

    /// The attempt `attempt` that requested the drain of `target` ended leaving its command in the ledger to the node's DEAD edge, by design
    /// (an eviction, #3413 G39): the sink forgets the attempt and ends nothing. An attempt that fails, or whose command is cleared, is not
    /// handed over: the sink that holds its id ends the entry it may have opened. The sink that holds nothing keeps the default.
    @Contract
    default void handOver(NodeId target, AcceptId attempt) {}

    /// The manager's activation found the open entry `entry` in the committed ledger, opened by the attempt `entry.acceptId()` of an earlier leader
    /// (#3413 G43): the sink holds the attempt as its own, so the END it issues for the target names the entry's id and the entry's life
    /// (`entry.incarnation()`, G44.1a). The sink that holds nothing keeps the default.
    @Contract
    default void adopt(OpenDrain entry) {}

    /// The manager deactivated (#3413 G44.2): what the sink retries for the tenure that ended (the activation's terminal facts) stops, so nothing is
    /// written for it afterwards. The sink that holds nothing keeps the default.
    @Contract
    default void deactivated() {}

    /// The manager began an activation tenure (#3413 G45.2): the sink takes the tenure's stamp and answers it, a nonzero value current until
    /// [#deactivated] ends the tenure. The manager calls it UNDER its monitor, in the one step that publishes the tenure, so the stamp and the
    /// tenure begin and end together; the sink does no I/O here. A DEAD edge is admitted to the dead-life reconciler iff a stamp is current. The
    /// sink that holds nothing answers 0, which is never current.
    default long activating() {
        return 0L;
    }

    /// The manager activated as leader (#3413 G44): terminal facts are a level, not an edge, so the sink feeds the dead life of every
    /// Dead member membership holds (#3413 G45: open entry or not) to the one dead-life reconciler, which commits it: an entry of a target that died while
    /// no leader held authority ends here, with no new DEAD edge. The manager calls it after it released its monitor (G45 L1), with the stamp
    /// [#activating] answered for this activation (G45.2): a stamp no longer current (the tenure ended, or another began) feeds nothing. The sink that
    /// holds nothing keeps the default.
    @Contract
    default void activated(long stamp) {}

    /// The wait of an accepted drain for its command (#4457). The sink that commands a drain as soon as it is requested keeps the default.
    default DrainQueue queue() {
        return DrainQueue.unqueued();
    }

    /// A sink that runs the whole request on the calling thread: it reads [DrainGate#ownerMonitorHeld] at entry and fails with
    /// [FenceFailure.CalledUnderOwnerMonitor], logged at ERROR with the target, if it answers `true`. Otherwise it adds the target
    /// through `registryAdd` under [DrainGate#runIfOwned]; when the gate ran, it calls `fsmCall` and succeeds, else it fails with
    /// [FenceFailure.AttemptCancelled]. It keeps no request in flight.
    static DrainSink synchronous(Consumer<NodeId> registryAdd, Consumer<NodeId> fsmCall) {
        return synchronous(registryAdd,
                           fsmCall,
                           _ -> {});
    }

    /// [#synchronous(Consumer, Consumer)] whose [#release] calls `registryRelease`: the holder of the ids `registryAdd` took.
    static DrainSink synchronous(Consumer<NodeId> registryAdd,
                                 Consumer<NodeId> fsmCall,
                                 Consumer<NodeId> registryRelease) {
        return new DrainSink() {
            @Override
            public Promise<Unit> request(NodeId target, DrainGate gate) {
                return gate.ownerMonitorHeld()
                       ? refuseUnderOwnerMonitor(target)
                       : drainIfOwned(registryAdd, fsmCall, target, gate);
            }

            @Contract
            @Override
            public void release(NodeId target) {
                registryRelease.accept(target);
            }
        };
    }

    /// A sink whose write is the ledger's ACCEPT (#3413 P11a): it reads [DrainGate#ownerMonitorHeld] at entry and fails with
    /// [FenceFailure.CalledUnderOwnerMonitor] as [#synchronous] does. Otherwise it submits `accept` under [DrainGate#runIfOwned], naming the
    /// attempt the gate belongs to ([DrainGate#attempt], G37: the sink never mints one, so a retry through the same gate is the same attempt);
    /// when the gate ran, the answer is the ACCEPT's own, and `fsmCall` runs only once the ACCEPT is committed (ledger first, then the membership state machine). A
    /// refused or failed ACCEPT fails the request and never reaches `fsmCall`; when the gate did not run it fails with
    /// [FenceFailure.AttemptCancelled]. It keeps no request in flight and no attempt to release: an accepted entry leaves the ledger by its own END, and the holder of the attempts named by `accept` is told of an attempt that leaves the entry to the DEAD edge through `handedOver`.
    static DrainSink acknowledging(BiFunction<NodeId, AcceptId, Promise<Unit>> accept, Consumer<NodeId> fsmCall) {
        return acknowledging(accept, fsmCall, DrainSink::handsOverNothing);
    }

    @Contract
    private static void handsOverNothing(NodeId target, AcceptId attempt) {}

    /// [#acknowledging(BiFunction, Consumer)] whose [#handOver] calls `handedOver`: the holder of the attempts `accept` asked for.
    static DrainSink acknowledging(BiFunction<NodeId, AcceptId, Promise<Unit>> accept,
                                   Consumer<NodeId> fsmCall,
                                   BiConsumer<NodeId, AcceptId> handedOver) {
        return acknowledging(accept, fsmCall, handedOver, DrainSink::adoptsNothing);
    }

    @Contract
    private static void adoptsNothing(OpenDrain entry) {}

    /// [#acknowledging(BiFunction, Consumer, BiConsumer)] whose [#adopt] calls `adopted`: the holder of the attempts `accept` asked for.
    static DrainSink acknowledging(BiFunction<NodeId, AcceptId, Promise<Unit>> accept,
                                   Consumer<NodeId> fsmCall,
                                   BiConsumer<NodeId, AcceptId> handedOver,
                                   Consumer<OpenDrain> adopted) {
        return acknowledging(accept, fsmCall, handedOver, adopted, DrainSink::noTenure, DrainSink::nothingToRederive);
    }

    private static long noTenure() {
        return 0L;
    }

    @Contract
    private static void nothingToRederive(long stamp) {}

    /// [#acknowledging(BiFunction, Consumer, BiConsumer, Consumer)] whose [#activating] answers `begun` and whose [#activated] runs `rederived`: the
    /// holder of the tenure stamp, the ledger writer and the membership the dead lives are read from.
    static DrainSink acknowledging(BiFunction<NodeId, AcceptId, Promise<Unit>> accept,
                                   Consumer<NodeId> fsmCall,
                                   BiConsumer<NodeId, AcceptId> handedOver,
                                   Consumer<OpenDrain> adopted,
                                   LongSupplier begun,
                                   LongConsumer rederived) {
        return acknowledging(accept, fsmCall, handedOver, adopted, begun, rederived, DrainSink::nothingToCancel);
    }

    @Contract
    private static void nothingToCancel() {}

    /// [#acknowledging(BiFunction, Consumer, BiConsumer, Consumer, LongSupplier, LongConsumer)] whose [#deactivated] runs `cancelled`: the holder
    /// of the tenure `begun` stamped and of the retries `rederived` started.
    static DrainSink acknowledging(BiFunction<NodeId, AcceptId, Promise<Unit>> accept,
                                   Consumer<NodeId> fsmCall,
                                   BiConsumer<NodeId, AcceptId> handedOver,
                                   Consumer<OpenDrain> adopted,
                                   LongSupplier begun,
                                   LongConsumer rederived,
                                   Runnable cancelled) {
        return acknowledging(accept, fsmCall, handedOver, adopted, begun, rederived, cancelled, DrainQueue.unqueued());
    }

    /// [#acknowledging(BiFunction, Consumer, BiConsumer, Consumer, LongSupplier, LongConsumer, Runnable)] whose [#queue] is `queue`: the ledger an
    /// accepted drain waits in until it is the head.
    static DrainSink acknowledging(BiFunction<NodeId, AcceptId, Promise<Unit>> accept,
                                   Consumer<NodeId> fsmCall,
                                   BiConsumer<NodeId, AcceptId> handedOver,
                                   Consumer<OpenDrain> adopted,
                                   LongSupplier begun,
                                   LongConsumer rederived,
                                   Runnable cancelled,
                                   DrainQueue queue) {
        return new DrainSink() {
            @Override
            public Promise<Unit> request(NodeId target, DrainGate gate) {
                return gate.ownerMonitorHeld()
                       ? refuseUnderOwnerMonitor(target)
                       : acceptIfOwned(accept, fsmCall, target, gate);
            }

            @Contract
            @Override
            public void handOver(NodeId target, AcceptId attempt) {
                handedOver.accept(target, attempt);
            }

            @Contract
            @Override
            public void adopt(OpenDrain entry) {
                adopted.accept(entry);
            }

            @Override
            public long activating() {
                return begun.getAsLong();
            }

            @Contract
            @Override
            public void activated(long stamp) {
                rederived.accept(stamp);
            }

            @Contract
            @Override
            public void deactivated() {
                cancelled.run();
            }

            @Override
            public DrainQueue queue() {
                return queue;
            }
        };
    }

    private static Promise<Unit> acceptIfOwned(BiFunction<NodeId, AcceptId, Promise<Unit>> accept,
                                               Consumer<NodeId> fsmCall,
                                               NodeId target,
                                               DrainGate gate) {
        var submitted = new AtomicReference<Promise<Unit>>();

        return gate.runIfOwned(() -> submitted.set(accept.apply(target,
                                                                gate.attempt())
                                                         .onSuccess(_ -> fsmCall.accept(target))))
               ? submitted.get()
               : AttemptCancelled.attemptCancelled().promise();
    }

    private static Promise<Unit> refuseUnderOwnerMonitor(NodeId target) {
        return CalledUnderOwnerMonitor.calledUnderOwnerMonitor(target)
                                      .<Unit> promise()
                                      .onFailure(cause -> LoggerFactory.getLogger(DrainSink.class).error("{}",
                                                                                                         cause.message()));
    }

    private static Promise<Unit> drainIfOwned(Consumer<NodeId> registryAdd,
                                              Consumer<NodeId> fsmCall,
                                              NodeId target,
                                              DrainGate gate) {
        return gate.runIfOwned(() -> registryAdd.accept(target))
               ? callFsm(fsmCall, target)
               : AttemptCancelled.attemptCancelled().promise();
    }

    private static Promise<Unit> callFsm(Consumer<NodeId> fsmCall, NodeId target) {
        fsmCall.accept(target);

        return Promise.unitPromise();
    }
}
