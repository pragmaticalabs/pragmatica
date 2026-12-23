// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.fsm;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.config.ConfigNotificationManager;
import org.pragmatica.aether.deployment.drain.DrainReason;
import org.pragmatica.aether.deployment.node.NodeDeploymentManager.SuspendedSlice;
import org.pragmatica.aether.deployment.node.RoutingEpochAckTracker;
import org.pragmatica.aether.http.HttpRoutePublisher;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceNodeKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.statemachine.Fsm;


public final class NodeDeploymentContext {
    private final Fsm<NodeDeploymentState, ClusterFsmEvent> fsm;
    private final NodeId self;
    private final NodeAddress selfAddress;
    private final SliceStore sliceStore;
    private final SliceActionConfig configuration;
    private final SliceCodec nodeCodec;
    private final ClusterNode<KVCommand<AetherKey>> cluster;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final InvocationHandler invocationHandler;
    private final MessageRouter router;
    private final Option<HttpRoutePublisher> httpRoutePublisher;
    private final Option<SliceInvokerFacade> sliceInvokerFacade;
    private final TimeSpan activationChainTimeout;
    private final TimeSpan transitionRetryDelay;
    private final AtomicLong quorumSequence;
    private final AtomicReference<Runnable> shutdownCallback;
    private final AtomicReference<Runnable> activeOnEntryCallback;
    private final AtomicReference<OperatorWarningSink> operatorWarnings;
    private final OwnerLifetime lifetime;

    private final java.util.Set<String> unregisteredConsumers = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /// #1109 H4: starts parked for want of a committed target, from the first refusal until the park resolves. Held here, not in
    /// the `Active` state, because `Active` is rebuilt on every quorum cycle and the bounded park is measured across them.
    private final java.util.concurrent.ConcurrentMap<SliceNodeKey, ParkedStart> parkedStarts = new java.util.concurrent.ConcurrentHashMap<>();

    /// #4334: how many attempts this node has started per slice. Held here for the same reason as `parkedStarts`: a failure of an attempt before
    /// a quorum cycle must see the attempt started after it. Never reset, so two attempts never share a number.
    private final ConcurrentHashMap<SliceNodeKey, Long> startedAttempts = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    private final Supplier<Option<Epoch>> currentEpochSupplier;
    private final NodeDeploymentState dormant;
    private final NodeDeploymentState stopped;

    public NodeDeploymentContext(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm,
                                 NodeId self,
                                 NodeAddress selfAddress,
                                 SliceStore sliceStore,
                                 SliceActionConfig configuration,
                                 SliceCodec nodeCodec,
                                 ClusterNode<KVCommand<AetherKey>> cluster,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 InvocationHandler invocationHandler,
                                 MessageRouter router,
                                 Option<HttpRoutePublisher> httpRoutePublisher,
                                 Option<SliceInvokerFacade> sliceInvokerFacade,
                                 TimeSpan activationChainTimeout,
                                 TimeSpan transitionRetryDelay) {
        this(fsm,
             self,
             selfAddress,
             sliceStore,
             configuration,
             nodeCodec,
             cluster,
             kvStore,
             invocationHandler,
             router,
             httpRoutePublisher,
             sliceInvokerFacade,
             activationChainTimeout,
             transitionRetryDelay,
             System::currentTimeMillis,
             Option::none);
    }

    public NodeDeploymentContext(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm,
                                 NodeId self,
                                 NodeAddress selfAddress,
                                 SliceStore sliceStore,
                                 SliceActionConfig configuration,
                                 SliceCodec nodeCodec,
                                 ClusterNode<KVCommand<AetherKey>> cluster,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 InvocationHandler invocationHandler,
                                 MessageRouter router,
                                 Option<HttpRoutePublisher> httpRoutePublisher,
                                 Option<SliceInvokerFacade> sliceInvokerFacade,
                                 TimeSpan activationChainTimeout,
                                 TimeSpan transitionRetryDelay,
                                 Supplier<Option<Epoch>> currentEpochSupplier) {
        this(fsm,
             self,
             selfAddress,
             sliceStore,
             configuration,
             nodeCodec,
             cluster,
             kvStore,
             invocationHandler,
             router,
             httpRoutePublisher,
             sliceInvokerFacade,
             activationChainTimeout,
             transitionRetryDelay,
             System::currentTimeMillis,
             currentEpochSupplier);
    }

    public NodeDeploymentContext(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm,
                                 NodeId self,
                                 NodeAddress selfAddress,
                                 SliceStore sliceStore,
                                 SliceActionConfig configuration,
                                 SliceCodec nodeCodec,
                                 ClusterNode<KVCommand<AetherKey>> cluster,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 InvocationHandler invocationHandler,
                                 MessageRouter router,
                                 Option<HttpRoutePublisher> httpRoutePublisher,
                                 Option<SliceInvokerFacade> sliceInvokerFacade,
                                 TimeSpan activationChainTimeout,
                                 TimeSpan transitionRetryDelay,
                                 LongSupplier clock) {
        this(fsm,
             self,
             selfAddress,
             sliceStore,
             configuration,
             nodeCodec,
             cluster,
             kvStore,
             invocationHandler,
             router,
             httpRoutePublisher,
             sliceInvokerFacade,
             activationChainTimeout,
             transitionRetryDelay,
             clock,
             Option::none);
    }

    public NodeDeploymentContext(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm,
                                 NodeId self,
                                 NodeAddress selfAddress,
                                 SliceStore sliceStore,
                                 SliceActionConfig configuration,
                                 SliceCodec nodeCodec,
                                 ClusterNode<KVCommand<AetherKey>> cluster,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 InvocationHandler invocationHandler,
                                 MessageRouter router,
                                 Option<HttpRoutePublisher> httpRoutePublisher,
                                 Option<SliceInvokerFacade> sliceInvokerFacade,
                                 TimeSpan activationChainTimeout,
                                 TimeSpan transitionRetryDelay,
                                 LongSupplier clock,
                                 Supplier<Option<Epoch>> currentEpochSupplier) {
        this(fsm,
             self,
             selfAddress,
             sliceStore,
             configuration,
             nodeCodec,
             cluster,
             kvStore,
             invocationHandler,
             router,
             httpRoutePublisher,
             sliceInvokerFacade,
             activationChainTimeout,
             transitionRetryDelay,
             clock,
             currentEpochSupplier,
             OwnerLifetime.ownerLifetime());
    }

    /// `lifetime` is the node deployment manager's one scheduling lifetime (#3754): every timer the node deployment FSM arms goes through it,
    /// entry into `Stopped` ends it, and every consensus write of the FSM goes through a door that refuses once it has ended. It is per
    /// context, not per `Active`: `Active` is rebuilt on every quorum cycle, and the bounded park of a refused start is measured across cycles.
    /// The one family not on the lifetime is `Promise.timeout` (the activation chain and the consensus-operation bounds in `NodeDeploymentState`): its
    /// expiry after the stop reaches only local teardown (unregister, unpublish) and writes the gate refuses, so it has no post-stop consensus effect.
    /// Tests pass `OwnerLifetime.ownerLifetime(seam)` with a hand-driven seam.
    public NodeDeploymentContext(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm,
                                 NodeId self,
                                 NodeAddress selfAddress,
                                 SliceStore sliceStore,
                                 SliceActionConfig configuration,
                                 SliceCodec nodeCodec,
                                 ClusterNode<KVCommand<AetherKey>> cluster,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 InvocationHandler invocationHandler,
                                 MessageRouter router,
                                 Option<HttpRoutePublisher> httpRoutePublisher,
                                 Option<SliceInvokerFacade> sliceInvokerFacade,
                                 TimeSpan activationChainTimeout,
                                 TimeSpan transitionRetryDelay,
                                 LongSupplier clock,
                                 Supplier<Option<Epoch>> currentEpochSupplier,
                                 OwnerLifetime lifetime) {
        this.fsm = fsm;
        this.self = self;
        this.selfAddress = selfAddress;
        this.sliceStore = sliceStore;
        this.configuration = configuration;
        this.nodeCodec = nodeCodec;
        this.cluster = LifetimeGatedCluster.lifetimeGatedCluster(self, cluster, lifetime);
        this.kvStore = kvStore;
        this.invocationHandler = invocationHandler;
        this.router = router;
        this.httpRoutePublisher = httpRoutePublisher;
        this.sliceInvokerFacade = sliceInvokerFacade;
        this.activationChainTimeout = activationChainTimeout;
        this.transitionRetryDelay = transitionRetryDelay;
        this.quorumSequence = new AtomicLong(0);
        this.shutdownCallback = new AtomicReference<>();
        this.activeOnEntryCallback = new AtomicReference<>();
        this.operatorWarnings = new AtomicReference<>(OperatorWarningSink.logOnly());
        this.lifetime = lifetime;
        this.clock = clock;
        this.currentEpochSupplier = currentEpochSupplier;
        this.dormant = new NodeDeploymentState.Dormant(this, List.of(), Map.of());
        this.stopped = new NodeDeploymentState.Stopped(this);
    }

    /// #1109 H4: how long a start may stay parked before the operator is told. A LOAD that is not parked would be in LOADING, whose own
    /// bound is 2 minutes; a start parked past that waits on something other than ordinary lag.
    private final AtomicReference<TimeSpan> parkedStartBound = new AtomicReference<>(SliceState.LOADING.timeout().or(TimeSpan.timeSpan(2).minutes()));

    public TimeSpan parkedStartBound() {
        return parkedStartBound.get();
    }

    @Contract
    public void setParkedStartBound(TimeSpan bound) {
        parkedStartBound.set(bound);
    }

    /// A start (`state` is what was refused: LOAD, ACTIVATE or an ACTIVE claim) parked since `since`; `warned` once the
    /// operator warning for it has been raised.
    /// #3028 design 4 rule 4 (iii): the in-flight force-cleanup of each artifact, until it settles. Held here, not in `Active`, because a cleanup
    /// started before a quorum cycle may still run after it, and a LOAD of the same artifact in the next `Active` must wait for it.
    private final ConcurrentHashMap<Artifact, Promise<Unit>> cleanupsInFlight = new ConcurrentHashMap<>();

    public boolean cleanupInFlight(Artifact artifact) {
        return cleanupsInFlight.containsKey(artifact);
    }

    /// Records `cleanup` as the artifact's in-flight cleanup; the entry goes when it settles, whatever the outcome. The removal is a DEPENDENT
    /// step (`withResult`), done before the settling `resolve` returns: an `onResult` event handler runs asynchronously, and a remove arriving
    /// right after the settle would find the entry still there and skip its cleanup. Registered after the `put`, so a cleanup that already
    /// settled removes its entry at once.
    @Contract
    public void trackCleanup(Artifact artifact, Promise<Unit> cleanup) {
        cleanupsInFlight.put(artifact, cleanup);
        cleanup.withResult(_ -> cleanupsInFlight.remove(artifact, cleanup));
    }

    /// Resolves once the artifact's in-flight cleanup, if any, has settled. FER: a failed cleanup was already logged at its site
    /// (`CLEANUP_FAILED`); this wait orders a LOAD after the cleanup and nothing more, so the failure is absorbed and the LOAD proceeds.
    public Promise<Unit> cleanupSettled(Artifact artifact) {
        return Option.option(cleanupsInFlight.get(artifact))
                     .map(cleanup -> cleanup.recover(_ -> Unit.unit()))
                     .or(Promise.unitPromise());
    }

    public record ParkedStart(long since, SliceState state, boolean warned) {}

    /// The number of the attempt this node started last for the slice; 0 before the first.
    public long startedAttempt(SliceNodeKey sliceKey) {
        return startedAttempts.getOrDefault(sliceKey, 0L);
    }

    /// Counts a new attempt: the node takes up a command of the leader, or reactivates the slice.
    public long startAttempt(SliceNodeKey sliceKey) {
        return startedAttempts.merge(sliceKey, 1L, Long::sum);
    }

    /// Records the first refusal of a start. True when this call opened the park (the caller arms the bound); a repeated
    /// refusal of the same slice keeps the original `since`, so the bound runs from the first refusal.
    @Contract
    public boolean parkStart(SliceNodeKey sliceKey, SliceState state) {
        return parkedStarts.putIfAbsent(sliceKey, new ParkedStart(nowMs(), state, false)) == null;
    }

    public Option<ParkedStart> parkedStart(SliceNodeKey sliceKey) {
        return Option.option(parkedStarts.get(sliceKey));
    }

    /// True for the one caller that moved the park from silent to warned.
    @Contract
    public boolean markParkWarned(SliceNodeKey sliceKey) {
        var transitioned = new java.util.concurrent.atomic.AtomicBoolean();

        parkedStarts.computeIfPresent(sliceKey,
                                      (_, parked) -> {
                                          transitioned.set(!parked.warned());

                                          return new ParkedStart(parked.since(), parked.state(), true);
                                      });

        return transitioned.get();
    }

    /// Ends the park; returns what was recorded so the caller can raise the recovery when a warning stood.
    @Contract
    public Option<ParkedStart> unparkStart(SliceNodeKey sliceKey) {
        return Option.option(parkedStarts.remove(sliceKey));
    }

    public long nowMs() {
        return clock.getAsLong();
    }

    public Fsm<NodeDeploymentState, ClusterFsmEvent> fsm() {
        return fsm;
    }

    @Contract
    public void dispatch(ClusterFsmEvent event) {
        fsm.dispatch(event);
    }

    public NodeDeploymentState dormant() {
        return dormant;
    }

    public NodeDeploymentState stopped() {
        return stopped;
    }

    public NodeDeploymentState newDormantWithSuspended(List<SuspendedSlice> suspended,
                                                       Map<SliceNodeKey, SliceState> deferredStarts) {
        if (suspended.isEmpty() && deferredStarts.isEmpty()) {
            return dormant;
        }

        return new NodeDeploymentState.Dormant(this, suspended, deferredStarts);
    }

    public NodeDeploymentState.Active newActive(List<SuspendedSlice> pendingReactivation) {
        return newActive(pendingReactivation, Map.of());
    }

    public NodeDeploymentState.Active newActive(List<SuspendedSlice> pendingReactivation,
                                                Map<SliceNodeKey, SliceState> deferredStarts) {
        return new NodeDeploymentState.Active(this,
                                              new ConcurrentHashMap<>(),
                                              ConfigNotificationManager.configNotificationManager(),
                                              RoutingEpochAckTracker.routingEpochAckTracker(),
                                              pendingReactivation,
                                              new ConcurrentHashMap<>(deferredStarts));
    }

    public NodeDeploymentState.Leaving newLeaving(DrainReason reason) {
        return new NodeDeploymentState.Leaving(this, reason, List.of());
    }

    public NodeId self() {
        return self;
    }

    public NodeAddress selfAddress() {
        return selfAddress;
    }

    public SliceStore sliceStore() {
        return sliceStore;
    }

    public SliceActionConfig configuration() {
        return configuration;
    }

    public SliceCodec nodeCodec() {
        return nodeCodec;
    }

    /// The FSM's only door to consensus: a write submitted after the lifetime ended is refused ([LifetimeGatedCluster]).
    public ClusterNode<KVCommand<AetherKey>> cluster() {
        return cluster;
    }

    public OwnerLifetime lifetime() {
        return lifetime;
    }

    public KVStore<AetherKey, AetherValue> kvStore() {
        return kvStore;
    }

    public InvocationHandler invocationHandler() {
        return invocationHandler;
    }

    public MessageRouter router() {
        return router;
    }

    public Option<HttpRoutePublisher> httpRoutePublisher() {
        return httpRoutePublisher;
    }

    public Option<SliceInvokerFacade> sliceInvokerFacade() {
        return sliceInvokerFacade;
    }

    public TimeSpan activationChainTimeout() {
        return activationChainTimeout;
    }

    public TimeSpan transitionRetryDelay() {
        return transitionRetryDelay;
    }

    public AtomicLong quorumSequence() {
        return quorumSequence;
    }

    /// Where operator-attention conditions of this node's deployments are raised. [OperatorWarningSink#logOnly]
    /// until the node binds its own sink (never a process-wide one: Ember runs several nodes in one JVM).
    public OperatorWarningSink operatorWarnings() {
        return operatorWarnings.get();
    }

    /// Subjects (`<slice>.<method>[<section>]`) of declared stream consumers a `stream-consumer-not-registered`
    /// warning was raised for and that have not registered since, so the resolved warning is raised only for those.
    @Contract
    public void markUnregisteredConsumer(String subject) {
        unregisteredConsumers.add(subject);
    }

    /// True when `subject` was marked, which is also what clears it.
    public boolean clearUnregisteredConsumer(String subject) {
        return unregisteredConsumers.remove(subject);
    }

    @Contract
    public void setOperatorWarningSink(OperatorWarningSink sink) {
        operatorWarnings.set(sink);
    }

    public Option<Runnable> shutdownCallback() {
        return Option.option(shutdownCallback.get());
    }

    @Contract
    public void setShutdownCallback(Runnable callback) {
        shutdownCallback.set(callback);
    }

    public Option<Runnable> activeOnEntryCallback() {
        return Option.option(activeOnEntryCallback.get());
    }

    @Contract
    public void setActiveOnEntryCallback(Runnable callback) {
        activeOnEntryCallback.set(callback);
    }

    public boolean isActive() {
        return fsm.current() instanceof NodeDeploymentState.Active;
    }

    public boolean isDormant() {
        return fsm.current() instanceof NodeDeploymentState.Dormant;
    }

    public Supplier<Option<Epoch>> currentEpochSupplier() {
        return currentEpochSupplier;
    }
}
