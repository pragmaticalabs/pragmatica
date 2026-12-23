// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.fsm;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.deployment.CommittedSliceTarget;
import org.pragmatica.aether.deployment.config.ConfigNotificationManager;
import org.pragmatica.aether.deployment.drain.DrainReason;
import org.pragmatica.aether.deployment.node.NodeDeploymentManager.SliceDeployment;
import org.pragmatica.aether.deployment.node.NodeDeploymentManager.SuspendedSlice;
import org.pragmatica.aether.deployment.node.RoutingEpochAckTracker;
import org.pragmatica.aether.deployment.node.fsm.LifetimeGatedCluster.WriteRefused;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.CatchUpSwept;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.ConfigChanged;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.LeavingRequested;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.NodeArtifactPutReceived;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.NodeArtifactRemoveReceived;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.NodeRoutesPutReceived;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.SliceTargetPutReceived;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents.VersionRoutingPutReceived;
import org.pragmatica.aether.http.HttpRoutePublisher;
import org.pragmatica.aether.invoke.CronExpression;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.metrics.deployment.DeploymentEvent.DeploymentCompleted;
import org.pragmatica.aether.metrics.deployment.DeploymentEvent.DeploymentFailed;
import org.pragmatica.aether.metrics.deployment.DeploymentEvent.StateTransition;
import org.pragmatica.aether.slice.ConfigFacade;
import org.pragmatica.aether.slice.DefaultSliceBridge;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.SliceLoadingFailure;
import org.pragmatica.aether.slice.SliceLoadingFailure.Intermittent.SliceNotInStore;
import org.pragmatica.aether.slice.SliceLoadingFailure.Unrecognised;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.OwningBlueprintResolver;
import org.pragmatica.aether.slice.blueprint.TopicAddressResolver;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskPauseKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceNodeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistrationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryKey;
import org.pragmatica.aether.deployment.validation.TopicTierPreflight;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceNodeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistrationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistryValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicPublisherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicTier;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.BlueprintStreamAddresses;
import org.pragmatica.aether.slice.stream.KvBackedStreamRegistry;
import org.pragmatica.aether.slice.stream.StreamRegistryEntry;
import org.pragmatica.aether.resource.ScheduleConfig;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.resource.TopicConfig;
import org.pragmatica.aether.resource.TopicDurability;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.config.ConfigError;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.QuorumDisappeared;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.QuorumEstablished;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.Shutdown;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.statemachine.FsmState;
import org.pragmatica.statemachine.TransitionRequest;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@SuppressWarnings("JBCT-RET-01")
public sealed interface NodeDeploymentState extends FsmState<NodeDeploymentState, ClusterFsmEvent> permits NodeDeploymentState.Dormant, NodeDeploymentState.Active, NodeDeploymentState.Leaving, NodeDeploymentState.Stopped {
    Logger LOG = LoggerFactory.getLogger(NodeDeploymentState.class);
    NodeDeploymentContext ctx();

    /// `deferredStarts` (#1068) rides the quorum cycle with the suspended slices: an ACTIVATE or ACTIVE
    /// claim refused for want of a target before quorum was lost has no other route back — the leader
    /// never re-issues either, and only LOAD keys are rescanned on re-entry.
    record Dormant(NodeDeploymentContext ctx,
                   List<SuspendedSlice> suspendedSlices,
                   Map<SliceNodeKey, SliceState> deferredStarts) implements NodeDeploymentState {
        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            switch (event) {
                case QuorumEstablished _ -> tx.transitionTo(ctx.newActive(suspendedSlices, deferredStarts));
                case Shutdown _ -> tx.transitionTo(ctx.stopped());
                default -> tx.ignore();
            }
        }
    }

    record Stopped(NodeDeploymentContext ctx) implements NodeDeploymentState {
        @Override
        public void onEntry() {
            // #3754: the one end of the node's scheduling lifetime; every timer the FSM armed is cancelled here, from any state that reached Stopped.
            ctx.lifetime().end();
            LOG.debug("NodeDeploymentManager stopped");
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            tx.ignore();
        }
    }

    record Active(NodeDeploymentContext ctx,
                  ConcurrentHashMap<SliceNodeKey, SliceDeployment> deployments,
                  ConfigNotificationManager configNotificationManager,
                  RoutingEpochAckTracker routingEpochAckTracker,
                  List<SuspendedSlice> pendingReactivation,
                  // #1068: starts refused for want of a committed target, keyed by slice, holding the
                  // state that was refused. Re-evaluated on the next SliceTargetPut/VersionRoutingPut
                  // for the same artifact base; dropped when a newer put or a removal for the key arrives.
                  ConcurrentHashMap<SliceNodeKey, SliceState> deferredStarts) implements NodeDeploymentState {
        private static final Logger log = LoggerFactory.getLogger(Active.class);
        private static final TimeSpan CONSENSUS_OPERATION_TIMEOUT = TimeSpan.timeSpan(30).seconds();
        private static final int CONSENSUS_MAX_RETRIES = 2;
        private static final int MAX_TRANSITION_RETRIES = 5;

        private static final Fn1<Cause, SliceNodeKey> CLEANUP_FAILED = Causes.forOneValue("Failed to cleanup slice %s during abrupt removal");

        private static final Fn1<Cause, SliceNodeKey> STATE_UPDATE_FAILED = Causes.forOneValue("Failed to update slice state for %s");

        private static final Fn1<Cause, SliceNodeKey> UNLOAD_FAILED = Causes.forOneValue("Failed to unload slice %s");

        /// #916: typed `Intermittent`, NOT a plain `Causes.forOneValue`. Untyped it fell through
        /// what was then `SliceLoadingFailure.classify`'s permanent catch-all, so an ACTIVATE that
        /// merely crossed an in-flight unload of the same artifact was reported `fatal`, and the
        /// leader rolled the blueprint back under `ALL_OR_NOTHING`. Non-fatal routes it to the
        /// cluster's existing bounded retry (`ClusterDeploymentState.Active.handleTransientFailure`,
        /// 5 attempts). #930 removed that catch-all — [#handleSliceNotFoundForActivation] now
        /// declares `Unrecognised.RETRY` — but typing the cause here still matters, because it makes
        /// the classification a property of the cause rather than of whichever site raises it.
        private static final Fn1<Cause, String> SLICE_NOT_FOUND_FOR_ACTIVATION = artifact -> SliceNotInStore.sliceNotInStore(artifact,
                                                                                                                             "activation");

        /// #916: the second store-absence cause on the same activation chain
        /// ([#registerSliceForInvocation]), typed for the same reason and reachable through the same
        /// unload/activate crossing — the slice can be evicted between `handleActivating`'s lookup
        /// and this one.
        private static final Fn1<Cause, String> SLICE_NOT_LOADED_FOR_REGISTRATION = artifact -> SliceNotInStore.sliceNotInStore(artifact,
                                                                                                                                "invocation registration");

        private static final Fn1<Cause, String> SLICE_NOT_FOUND_FOR_REACTIVATION = artifact -> SliceNotInStore.sliceNotInStore(artifact,
                                                                                                                               "reactivation after quorum restore");

        /// #1660: an untyped cause on purpose — classified under `Unrecognised.RETRY` it can only ever be
        /// non-fatal, see [#handleReactivationFailure].
        private static final Fn1<Cause, String> REACTIVATION_FAILED = Causes.forOneValue("Reactivation after quorum restore failed: %s");

        @Override
        public void onEntry() {
            log.info("Node {} NodeDeploymentManager activated",
                     ctx.self().id());
            ctx.activeOnEntryCallback().onPresent(Runnable::run);
            seedEpochAckExpectationsFromKvStore();
            dropStaleDeferredStarts();
            processPendingLoadCommands();
            var reactivation = withoutSwept(pendingReactivation, sweepUncommittedSlices());

            if (!reactivation.isEmpty()) {
                log.info("Node {} has {} suspended slices to reactivate",
                         ctx.self().id(),
                         reactivation.size());
                reactivateSuspendedSlices(reactivation);
            }
        }

        /// #3028 design 4 rule 3 (D2): a slice the sweep unloaded is never reactivated. Reactivating it would find no loaded slice and write
        /// FAILED for a key the leader removed, resurrecting the key and drawing a redeploy; while its unload is still in flight it would
        /// republish the routes of a slice the cluster re-placed.
        private static List<SuspendedSlice> withoutSwept(List<SuspendedSlice> suspended, Set<Artifact> swept) {
            return suspended.stream()
                            .filter(slice -> !swept.contains(slice.key().artifact()))
                            .toList();
        }

        /// #3028 design 4 rule 2: every slice this node holds loaded without a delivered `NodeArtifactKey` for this node goes through
        /// [#forceCleanupSlice]. Runs from `onEntry` (a remove replayed while Dormant was dropped) and on [CatchUpSwept] after each delivered
        /// replay burst. The committed set is the KV DELIVERED view, never storage mid-install (rule 4 i). Returns the swept artifacts.
        private Set<Artifact> sweepUncommittedSlices() {
            var swept = ctx.sliceStore()
                           .loaded()
                           .stream()
                           .map(SliceStore.LoadedSlice::artifact)
                           .filter(this::noDeliveredEntry)
                           .collect(Collectors.toUnmodifiableSet());

            swept.forEach(this::sweepSlice);

            return swept;
        }

        private boolean noDeliveredEntry(Artifact artifact) {
            return ctx.kvStore()
                      .delivered(NodeArtifactKey.nodeArtifactKey(ctx.self(),
                                                                 artifact))
                      .isEmpty();
        }

        private void sweepSlice(Artifact artifact) {
            log.info("Node {} unloads {}: loaded, but the delivered view holds no entry for it (#3028 catch-up sweep)",
                     ctx.self().id(),
                     artifact);
            forceCleanupSlice(SliceNodeKey.sliceNodeKey(artifact, ctx.self()));
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            switch (event) {
                case NodeArtifactPutReceived(ValuePut<NodeArtifactKey, NodeArtifactValue> valuePut) -> handleNodeArtifactPut(valuePut,
                                                                                                                             tx);
                case NodeArtifactRemoveReceived(ValueRemove<NodeArtifactKey, NodeArtifactValue> valueRemove) -> handleNodeArtifactRemove(valueRemove,
                                                                                                                                         tx);
                case NodeRoutesPutReceived(var valuePut) -> handleNodeRoutesPut(valuePut, tx);
                case ConfigChanged(String changedKey) -> handleConfigChanged(changedKey, tx);
                case SliceTargetPutReceived(var valuePut) -> tx.handle(() -> redriveDeferredStarts(valuePut.cause()
                                                                                                           .key()
                                                                                                           .artifactBase()));
                case VersionRoutingPutReceived(var valuePut) -> tx.handle(() -> redriveDeferredStarts(valuePut.cause()
                                                                                                              .key()
                                                                                                              .artifactBase()));
                case CatchUpSwept _ -> tx.handle(this::sweepUncommittedSlices);
                case LeavingRequested(DrainReason reason) -> tx.transitionTo(ctx.newLeaving(reason));
                case QuorumDisappeared _ -> handleQuorumDisappeared(tx);
                case Shutdown _ -> handleShutdown(tx);
                default -> tx.ignore();
            }
        }

        private void handleQuorumDisappeared(TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            var suspended = suspendSlices();

            log.info("Node {} NodeDeploymentManager deactivated with {} suspended slices",
                     ctx.self().id(),
                     suspended.size());
            tx.transitionTo(ctx.newDormantWithSuspended(suspended, Map.copyOf(deferredStarts)));
        }

        private void handleShutdown(TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            var suspended = suspendSlices();

            log.info("Node {} NodeDeploymentManager shutting down with {} suspended slices",
                     ctx.self().id(),
                     suspended.size());
            tx.transitionTo(ctx.stopped());
        }

        private void handleNodeArtifactPut(ValuePut<NodeArtifactKey, NodeArtifactValue> valuePut,
                                           TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            var key = valuePut.cause().key();

            if (!key.isForNode(ctx.self())) {
                tx.ignore();

                return;
            }

            tx.handle(() -> processNodeArtifactPut(valuePut));
        }

        private void processNodeArtifactPut(ValuePut<NodeArtifactKey, NodeArtifactValue> valuePut) {
            var key = valuePut.cause().key();
            var value = valuePut.cause().value();
            var sliceKey = SliceNodeKey.sliceNodeKey(key.artifact(), key.nodeId());
            var sliceNodeValue = SliceNodeValue.sliceNodeValue(value.state());

            log.debug("NodeArtifactKey put received for key: {}, state: {}", key, value.state());
            recordDeployment(sliceKey, sliceNodeValue);
            processStateTransition(sliceKey, value.state());
        }

        private void handleNodeArtifactRemove(ValueRemove<NodeArtifactKey, NodeArtifactValue> valueRemove,
                                              TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            var key = valueRemove.cause().key();

            if (!key.isForNode(ctx.self())) {
                tx.ignore();

                return;
            }

            var sliceKey = SliceNodeKey.sliceNodeKey(key.artifact(), key.nodeId());

            tx.handle(() -> handleSliceValueRemove(sliceKey));
        }

        /// #381 — a committed `ConfigKey` change (cluster-wide or scoped to this node) is pushed to every
        /// registered slice whose declared section the key falls under; each slice reads through its own
        /// composite facade, which already layers the KV overlay the change landed in.
        private void handleConfigChanged(String changedKey,
                                         TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            tx.handle(() -> configNotificationManager.notifyChange(changedKey, this::buildConfigFacade));
        }

        private void handleNodeRoutesPut(ValuePut<AetherKey.NodeRoutesKey, org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue> valuePut,
                                         TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            tx.handle(() -> processNodeRoutesPut(valuePut));
        }

        private void processNodeRoutesPut(ValuePut<AetherKey.NodeRoutesKey, org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue> valuePut) {
            var key = valuePut.cause().key();
            var value = valuePut.cause().value();
            var sliceKey = SliceNodeKey.sliceNodeKey(key.artifact(), ctx.self());

            routingEpochAckTracker.observeAck(sliceKey,
                                              key.nodeId(),
                                              value.observedCoreEpoch())
                                  .onPresent(this::fastTransitionToActive);
        }

        @Contract
        public void processPendingLoadCommands() {
            ctx.kvStore().forEach(NodeArtifactKey.class, NodeArtifactValue.class, this::processPendingLoadEntry);
        }

        private void processPendingLoadEntry(NodeArtifactKey key, NodeArtifactValue value) {
            if (!key.isForNode(ctx.self()) || value.state() != SliceState.LOAD) {
                return;
            }

            log.info("Node {} found pending LOAD command for {}, processing",
                     ctx.self().id(),
                     key.artifact());
            var sliceKey = SliceNodeKey.sliceNodeKey(key.artifact(), key.nodeId());

            recordDeployment(sliceKey,
                             SliceNodeValue.sliceNodeValue(value.state()));
            processStateTransition(sliceKey, value.state());
        }

        private Option<SliceStore.LoadedSlice> findLoadedSlice(Artifact artifact) {
            return Option.from(ctx.sliceStore()
                                  .loaded()
                                  .stream()
                                  .filter(ls -> ls.artifact()
                                                  .equals(artifact))
                                  .findFirst());
        }

        /// Look up the slice-composite for `artifact` and wrap it as a `ConfigService`.
        ///
        /// Returns `Option.none()` when the slice has no composite (e.g. node was started
        /// without a node-composite, slice isn't loaded yet, or load failed). Callers must
        /// fall back to global `ConfigService.instance()` or treat as missing config.
        private Option<ConfigService> sliceConfigService(Artifact artifact) {
            return ctx.sliceStore()
                      .sliceComposite(artifact)
                      .map(Active::wrapAsConfigService);
        }

        private static ConfigService wrapAsConfigService(ConfigurationProvider provider) {
            return ProviderBasedConfigService.providerBasedConfigService(provider);
        }

        private void fastTransitionToActive(SliceNodeKey sliceKey) {
            var current = Option.option(deployments.get(sliceKey)).map(SliceDeployment::state);

            if (!current.map(state -> state == SliceState.ROUTING).or(false)) {
                return;
            }

            log.debug("Cross-node ack threshold reached for {} — fast-transitioning ROUTING → ACTIVE",
                      sliceKey.artifact());
            transitionTo(sliceKey, SliceState.ACTIVE);
        }

        private void handleSliceValueRemove(SliceNodeKey sliceKey) {
            log.debug("ValueRemove received for key: {}", sliceKey);
            deployments.remove(sliceKey);
            unpark(sliceKey, "the entry was removed");
            routingEpochAckTracker.clear(sliceKey);
            if (shouldForceCleanup(sliceKey)) {
                forceCleanupSlice(sliceKey);
            }
        }

        private void recordDeployment(SliceNodeKey sliceKey, SliceNodeValue sliceNodeValue) {
            var state = sliceNodeValue.state();
            var timestamp = ctx.nowMs();

            unpark(sliceKey, "a newer state for the entry was committed");
            if (isLeaderCommand(state)) {
                ctx.startAttempt(sliceKey);
            }

            var previousDeployment = Option.option(deployments.get(sliceKey));
            var previousState = previousDeployment.map(SliceDeployment::state);
            var deployment = SliceDeployment.sliceDeployment(sliceKey, state, timestamp);

            deployments.put(sliceKey, deployment);
            var effectiveFromState = previousState.or(state);

            ctx.router()
               .route(StateTransition.stateTransition(sliceKey.artifact(),
                                                      ctx.self(),
                                                      effectiveFromState,
                                                      state,
                                                      timestamp));
            if (state == SliceState.FAILED) {
                var errorMessage = sliceNodeValue.failureReason().or("Unknown failure");

                previousState.onPresent(prevState -> ctx.router()
                                                        .route(DeploymentFailed.deploymentFailed(sliceKey.artifact(),
                                                                                                 ctx.self(),
                                                                                                 prevState,
                                                                                                 errorMessage,
                                                                                                 timestamp)));
            }
        }

        /// A removed entry forces cleanup whenever the slice is loaded locally, whatever its `deployments` state:
        /// a LOADED, ACTIVATING or ROUTING slice would otherwise stay loaded after the leader removed it (#3028 gap 1),
        /// on the replay-burst path and on the incremental `ReplicaApplier.accept` path alike.
        private boolean shouldForceCleanup(SliceNodeKey sliceKey) {
            return findLoadedSlice(sliceKey.artifact()).isPresent();
        }

        /// One cleanup per artifact at a time: a second request while one is in flight (a replayed remove, then the post-burst sweep) joins it.
        private void forceCleanupSlice(SliceNodeKey sliceKey) {
            if (ctx.cleanupInFlight(sliceKey.artifact())) {
                return;
            }

            ctx.trackCleanup(sliceKey.artifact(), cleanupChain(sliceKey));
        }

        private Promise<Unit> cleanupChain(SliceNodeKey sliceKey) {
            return unpublishTopicSubscriptions(sliceKey).flatMap(this::unpublishStreamSubscriptions)
                                              .flatMap(key -> releaseStreamReferences(key).map(_ -> key))
                                              .flatMap(this::unpublishScheduledTasks)
                                              .flatMap(this::unpublishHttpRoutes)
                                              .withSuccess(this::unregisterSliceFromInvocation)
                                              .flatMap(this::deactivateThenUnload)
                                              .onFailure(cause -> logCleanupFailure(sliceKey, cause));
        }

        /// #3933: the unload runs whatever the deactivation did, because a deactivation whose `stop()` failed or timed
        /// out leaves the slice ACTIVE and registered, and the leader has already removed it. The unload stops it
        /// again, unregisters it and closes its class loader; the first failure is what the cleanup reports.
        private Promise<Unit> deactivateThenUnload(SliceNodeKey sliceKey) {
            return ctx.sliceStore()
                      .deactivateSlice(sliceKey.artifact())
                      .fold(deactivated -> unloadAfter(sliceKey, deactivated));
        }

        private Promise<Unit> unloadAfter(SliceNodeKey sliceKey, Result<SliceStore.LoadedSlice> deactivated) {
            return ctx.sliceStore()
                      .unloadSlice(sliceKey.artifact())
                      .fold(unloaded -> deactivated.flatMap(_ -> unloaded)
                                                   .async());
        }

        private void logCleanupFailure(SliceNodeKey sliceKey, Cause cause) {
            logError(CLEANUP_FAILED, sliceKey, cause);
        }

        @Contract
        public void processStateTransition(SliceNodeKey sliceKey, SliceState state) {
            switch (state) {
                case LOAD -> handleLoading(sliceKey);
                case LOADING -> {}
                case LOADED -> handleLoaded(sliceKey);
                case ACTIVATE -> handleActivating(sliceKey);
                case ACTIVATING -> scheduleActivationRemediation(sliceKey);
                case ROUTING -> {}
                case ACTIVE -> handleActive(sliceKey);
                case DEACTIVATE -> handleDeactivating(sliceKey);
                case DEACTIVATING -> {}
                case FAILED -> handleFailed(sliceKey);
                case UNLOAD -> handleUnloading(sliceKey);
                case UNLOADING -> {}
                // #964: a slice state written by a node running a newer SliceState. Driving the local
                // FSM on a state this node cannot name would act on evidence it does not have, so
                // nothing is driven -- but it is said out loud, because an empty arm here is exactly
                // the silence this ticket exists to remove.
                case UNKNOWN -> log.warn("Slice {} carries a state this node cannot decode — the writer is running a" + " newer SliceState (#964). No transition is driven for it.",
                                         sliceKey);
            }
        }

        private void handleLoading(SliceNodeKey sliceKey) {
            if (!committedTargetPermits(sliceKey, SliceState.LOAD)) {
                return;
            }

            transitionForLoad(sliceKey, SliceState.LOADING).flatMap(this::afterCleanupSettled)
                             .flatMap(this::loadSliceWithTimeout)
                             .flatMap(key -> transitionForLoad(key, SliceState.LOADED))
                             .withFailure(cause -> handleLoadingFailure(sliceKey, cause));
        }

        /// The LOADING and LOADED consensus writes of the load chains. Their exhausted retries are an infrastructure
        /// fault, not a verdict on the artifact: the cause is typed `Intermittent`, so `handleLoadingFailure`'s
        /// PERMANENT disposition (#930, which is for a load that fails on the artifact itself) does not condemn a
        /// healthy artifact as fatal (#2163). Deliberately not done inside the shared `writeState`.
        private Promise<SliceNodeKey> transitionForLoad(SliceNodeKey sliceKey, SliceState newState) {
            return transitionTo(sliceKey, newState).mapError(cause -> new SliceLoadingFailure.Intermittent.Timeout("consensus write of " + newState,
                                                                                                                   cause));
        }

        /// #3028 design 4 rule 4 (iii): a load waits for an in-flight [#forceCleanupSlice] of the same artifact. Otherwise the load finds the
        /// slice "already loaded", the cleanup then unloads it, and an assigned slice is left not running.
        private Promise<SliceNodeKey> afterCleanupSettled(SliceNodeKey sliceKey) {
            return ctx.cleanupSettled(sliceKey.artifact())
                      .map(_ -> sliceKey);
        }

        private Promise<SliceNodeKey> loadSliceWithTimeout(SliceNodeKey sliceKey) {
            return ctx.configuration()
                      .timeoutFor(SliceState.LOADING)
                      .async()
                      .flatMap(timeout -> ctx.sliceStore()
                                             .loadSlice(sliceKey.artifact())
                                             .timeout(timeout))
                      .map(_ -> sliceKey);
        }

        /// #930 — PERMANENT. A load that failed for a reason the classifier does not recognise is
        /// most often the artifact itself: a bad or unresolvable coordinate, a malformed manifest,
        /// an envelope this runtime cannot read. Retrying those on the same node re-runs the same
        /// deterministic work. The genuinely retryable load failures are typed at their own raise
        /// sites — `Intermittent.ArtifactNotFound` and `Intermittent.NetworkError` — and are
        /// returned unchanged by `classify` regardless of what this site declares.
        private void handleLoadingFailure(SliceNodeKey sliceKey, Cause cause) {
            log.error("Failed to load slice {}: {}", sliceKey.artifact(), cause.message());
            transitionToFailed(sliceKey, cause, Unrecognised.PERMANENT);
        }

        private void handleLoaded(SliceNodeKey sliceKey) {
            log.debug("Slice {} loaded, awaiting activation", sliceKey.artifact());
        }

        private void handleActivating(SliceNodeKey sliceKey) {
            if (!committedTargetPermits(sliceKey, SliceState.ACTIVATE)) {
                return;
            }

            findLoadedSlice(sliceKey.artifact()).onEmpty(() -> handleSliceNotFoundForActivation(sliceKey))
                           .onPresent(_ -> performActivation(sliceKey));
        }

        private void handleSliceNotFoundForActivation(SliceNodeKey sliceKey) {
            var cause = SLICE_NOT_FOUND_FOR_ACTIVATION.apply(sliceKey.artifact().asString());
            // #916: WARN, not ERROR. This is now a retryable crossing the cluster recovers from on
            // its own; logging it at ERROR trained operators to treat a self-healing condition as an
            // incident.
            //
            // #930: the declared disposition is RETRY, and it is unreachable here — the cause is
            // already typed `Intermittent.SliceNotInStore`, so `classify` returns it unchanged. It
            // is stated rather than defaulted because nothing prevents a future edit from raising an
            // untyped cause at this site, and this is the intent that would then apply.
            log.warn("Slice {} state is ACTIVATE but not found in SliceStore — reporting intermittent, cluster will retry",
                     sliceKey.artifact());
            transitionToFailed(sliceKey, cause, Unrecognised.RETRY);
        }

        private void performActivation(SliceNodeKey sliceKey) {
            transitionTo(sliceKey, SliceState.ACTIVATING).flatMap(this::activateSliceWithTimeout)
                        .flatMap(this::registerSliceForInvocation)
                        .flatMap(this::publishTopicSubscriptions)
                        .flatMap(this::publishStreamSubscriptions)
                        .flatMap(this::publishScheduledTasks)
                        .flatMap(this::registerAndNotifyConfig)
                        .flatMap(this::publishRoutesIfPresent)
                        .flatMap(this::transitionToActiveWithStreamRefs)
                        .timeout(ctx.activationChainTimeout())
                        .withFailure(cause -> handleActivationFailure(sliceKey, cause));
        }

        private Promise<SliceNodeKey> publishRoutesIfPresent(SliceNodeKey sliceKey) {
            if (!sliceHasHttpRoutes(sliceKey.artifact())) {
                return Promise.success(sliceKey);
            }

            return transitionTo(sliceKey, SliceState.ROUTING).withSuccess(this::registerEpochAckExpectation)
                               .flatMap(key -> publishHttpRoutes(key).map(_ -> key));
        }

        private void registerEpochAckExpectation(SliceNodeKey sliceKey) {
            var targets = collectTargetNodesForArtifact(sliceKey);

            if (targets.isEmpty()) {
                return;
            }

            routingEpochAckTracker.registerExpectation(sliceKey, Epoch.ZERO, targets);
            scheduleRoutingRemediation(sliceKey);
        }

        /// #325 — node-local ROUTING-timeout remediation arm. A slice that has published its routes
        /// locally and entered ROUTING transitions to ACTIVE only on cross-node epoch-acks
        /// ([#fastTransitionToActive]). On a freshly reformed cluster (post-wipe S20 redeploy,
        /// leadership just handed off, route-table ownership in flux) those acks can be dropped or
        /// arrive epoch-stale, and the `case ROUTING -> {}` observer is a no-op — so the slice wedges
        /// in ROUTING indefinitely (the 2/3-active signature). This arm schedules a single one-shot
        /// at [`SliceState#ROUTING`]'s own timeout; if the slice is STILL ROUTING when it fires, the
        /// routes are already published and serving locally, so the cross-node ack is a confirmation
        /// optimization — NOT a local-serving correctness gate. Reconcile ROUTING → ACTIVE with the committed state rather than
        /// leaving the cluster-side stuck-remediator to UNLOAD-and-redeploy (which re-enters the same
        /// ack wait and can wedge again). Idempotent: the fire is guarded on the slice still being in
        /// ROUTING, and an ack that lands first clears the tracker and transitions to ACTIVE, so the
        /// later timeout no-ops.
        @Contract
        void scheduleRoutingRemediation(SliceNodeKey sliceKey) {
            SliceState.ROUTING.timeout().onPresent(timeout -> ctx.lifetime()
                                                                 .schedule(_ -> remediateStuckRouting(sliceKey),
                                                                           timeout));
        }

        /// ROUTING-timeout fire: if the slice is still ROUTING (no ack-driven transition happened),
        /// clear the now-moot ack expectation and reconcile with the committed state ([#reconcileWithCommitted]:
        /// adopt a committed ACTIVE, else re-drive the chain's last write). No-op when the slice already
        /// left ROUTING (acked through, failed, or was removed). Package-private so the
        /// remediation contract is unit-testable without waiting out the real routing timeout
        /// (mirrors the package-private [#routingEpochAckTracker] test accessor on this record).
        @Contract
        void remediateStuckRouting(SliceNodeKey sliceKey) {
            var current = Option.option(deployments.get(sliceKey)).map(SliceDeployment::state);

            if (!current.map(state -> state == SliceState.ROUTING).or(false)) {
                return;
            }

            routingEpochAckTracker.clear(sliceKey);
            reconcileWithCommitted(sliceKey, SliceState.ROUTING, "the routing timeout");
        }

        /// #1117 — what BOTH remediation timers do once they have decided the slice is stuck. They used to write a
        /// bare ACTIVE on the local view alone, and the local view moves only when this node's own apply delivers
        /// its notification. So a node whose last write had COMMITTED but whose local state still read ROUTING or
        /// ACTIVATING wrote a second ACTIVE over the committed one, and the extra put is what moved a durable
        /// group's assignee (#1333, #1385: 7-19 events redelivered).
        ///
        /// "Committed" here is this node's APPLIED mirror of its own `NodeArtifactKey` (`ctx.kvStore()`), NOT a
        /// consensus read. It removes the case "applied but the notification never reached the FSM"; it does not
        /// remove "committed by consensus but not yet applied here", where the mirror is as stale as the local view and
        /// the re-drive still happens. The read, the adopt and the write are not atomic against the notification path:
        /// a notification landing in between runs the ACTIVE handler twice, which is idempotent.
        ///
        /// Decision by the mirror's value for this node's deployment of the artifact:
        ///  - ACTIVE: adopt it into local state exactly as the missed notification would (record, then drive the
        ///    handler). No write.
        ///  - EARLIER in the activation chain (LOAD through ROUTING): the chain's last write was never answered, so
        ///    re-drive it IN FULL ([#transitionToActiveWithStreamRefs]: ACTIVE with its endpoints plus the stream-ref
        ///    commands), never a bare ACTIVE, which would leave the stream refcounts unacquired; but only while a
        ///    committed `SliceTarget` still names this version, because a rolled-back or replaced version must not be
        ///    started again (#1068). The stream-ref commands are this instance's own holder keys (#1978, I-36): the re-drive
        ///    puts the same keys the original write carried, so the original landing late as well changes nothing, and no
        ///    other holder's reference is read or overwritten.
        ///  - anything else (DEACTIVATE, DEACTIVATING, FAILED, UNLOAD, UNLOADING, UNKNOWN, or no entry): the slice has
        ///    left the activation chain, so ACTIVE is never written over it. The mirror's value is adopted into local
        ///    state as its own notification would have been (an absent entry is handled as the removal it is), and the
        ///    remediation stops.
        /// Every line names the node, the local state and the committed state, because the lines carried none and
        /// four reports could not say which node was stuck.
        @Contract
        private void reconcileWithCommitted(SliceNodeKey sliceKey, SliceState localState, String timer) {
            var committed = committedStateOf(sliceKey);

            committed.onEmpty(() -> adoptAbsentEntry(sliceKey, localState, timer))
                     .onPresent(state -> reconcileWithPresent(sliceKey, localState, timer, state));
        }

        private void reconcileWithPresent(SliceNodeKey sliceKey,
                                          SliceState localState,
                                          String timer,
                                          SliceState committed) {
            if (committed == SliceState.ACTIVE) {
                log.warn("Node {} slice {} still {} locally after {}, but its COMMITTED state is ACTIVE — adopting the "
                        + "committed ACTIVE into local state, no write (the local view missed its own notification)",
                         ctx.self().id(),
                         sliceKey.artifact(),
                         localState,
                         timer);
                adoptCommitted(sliceKey, committed);

                return;
            }

            if (isEarlierInActivationChain(committed)) {
                redriveLastWrite(sliceKey, localState, timer, committed);

                return;
            }

            log.warn("Node {} slice {} still {} locally after {}, but its COMMITTED state is {}, which is not earlier in "
                    + "the activation chain — NOT writing ACTIVE over it; adopting the committed state into local state",
                     ctx.self().id(),
                     sliceKey.artifact(),
                     localState,
                     timer,
                     committed);
            adoptCommitted(sliceKey, committed);
        }

        private void redriveLastWrite(SliceNodeKey sliceKey,
                                      SliceState localState,
                                      String timer,
                                      SliceState committed) {
            if (!CommittedSliceTarget.permits(ctx.kvStore(), sliceKey.artifact())) {
                log.warn("Node {} slice {} still {} locally after {}; committed state is {}, but no committed SliceTarget "
                        + "names this version any more (#1068) — NOT re-driving ACTIVE",
                         ctx.self().id(),
                         sliceKey.artifact(),
                         localState,
                         timer,
                         committed);

                return;
            }

            log.warn("Node {} slice {} still {} locally after {}; committed state is {} — re-driving the chain's last "
                    + "write (ACTIVE with its stream refs). The remaining chain steps are publication and "
                    + "confirmation, not local-serving correctness gates.",
                     ctx.self().id(),
                     sliceKey.artifact(),
                     localState,
                     timer,
                     committed);
            transitionToActiveWithStreamRefs(sliceKey);
        }

        private void adoptAbsentEntry(SliceNodeKey sliceKey, SliceState localState, String timer) {
            log.warn("Node {} slice {} still {} locally after {}, but its committed entry is ABSENT — the slice was removed; "
                    + "NOT writing ACTIVE, handling it as the removal it is",
                     ctx.self().id(),
                     sliceKey.artifact(),
                     localState,
                     timer);
            handleSliceValueRemove(sliceKey);
        }

        /// What this node's own notification would have done for `state`: record it, then drive its handler.
        private void adoptCommitted(SliceNodeKey sliceKey, SliceState state) {
            recordDeployment(sliceKey, SliceNodeValue.sliceNodeValue(state));
            processStateTransition(sliceKey, state);
        }

        private static boolean isEarlierInActivationChain(SliceState state) {
            return switch (state) {
                case LOAD, LOADING, LOADED, ACTIVATE, ACTIVATING, ROUTING -> true;
                case ACTIVE, DEACTIVATE, DEACTIVATING, FAILED, UNLOAD, UNLOADING, UNKNOWN -> false;
            };
        }

        private Option<SliceState> committedStateOf(SliceNodeKey sliceKey) {
            return ctx.kvStore()
                      .getTyped(NodeArtifactKey.nodeArtifactKey(ctx.self(),
                                                                sliceKey.artifact()),
                                NodeArtifactValue.class)
                      .map(NodeArtifactValue::state);
        }

        /// #601 — ACTIVATING had no node-local remediation at all, only a `case ACTIVATING -> {}` no-op
        /// observer: structurally the same gap #325 closed for ROUTING. A node whose activation stalled
        /// had nothing local to recover or report it, leaving only the leader-side stuck-remediator —
        /// which judges by a projection and, until `d9b37e180`, force-UNLOADed a slice that had been
        /// serving traffic 35 seconds earlier.
        ///
        /// Mirrors [#scheduleRoutingRemediation], with ONE deliberate difference: progressing to ACTIVE is gated
        /// on positive local proof that the slice can actually serve.
        @Contract
        private void scheduleActivationRemediation(SliceNodeKey sliceKey) {
            SliceState.ACTIVATING.timeout().onPresent(timeout -> ctx.lifetime()
                                                                    .schedule(_ -> remediateStuckActivating(sliceKey),
                                                                              timeout));
        }

        /// ACTIVATING-timeout fire. No-op when the slice has already left ACTIVATING.
        ///
        /// THE PROOF MATTERS MORE THAN THE TRANSITION. `findLoadedSlice` is NOT sufficient evidence — the
        /// activation chain loads the slice at `activateSliceWithTimeout` and only registers it for
        /// invocation one step later, so a chain stalled in between leaves the slice LOADED but unable to
        /// serve. Forcing ACTIVE on that would manufacture a phantom-ACTIVE slice and the cluster would
        /// route traffic to something that cannot answer — strictly worse than leaving it stuck. The gate
        /// is therefore `invocationHandler().localSlice(...)`, which is present exactly when the bridge is
        /// registered and calls can be served. That was true in the observed incident: the chain had run
        /// past registration and published endpoints, and the node was serving `publish` calls.
        ///
        /// When the slice is NOT serving this deliberately does nothing beyond a loud warning. The
        /// activation chain carries its own longer `activationChainTimeout`, so failing the slice here
        /// would preempt a chain that may still legitimately complete; the chain's own timeout and the
        /// (now KV-confirming) cluster remediator remain the backstops.
        @Contract
        void remediateStuckActivating(SliceNodeKey sliceKey) {
            var stillActivating = Option.option(deployments.get(sliceKey))
                                        .map(SliceDeployment::state)
                                        .map(state -> state == SliceState.ACTIVATING)
                                        .or(false);

            if (!stillActivating) {
                return;
            }

            ctx.invocationHandler()
               .localSlice(sliceKey.artifact())
               .onPresent(_ -> reconcileWithCommitted(sliceKey, SliceState.ACTIVATING, "the activation timeout"))
               .onEmpty(() -> log.warn("Node {} slice {} still ACTIVATING locally after the activation timeout (committed "
                                      + "state {}) and is NOT registered for invocation — NOT forcing ACTIVE, because a "
                                      + "slice the cluster routes to but which cannot serve is worse than one stuck "
                                      + "activating. Leaving it to the activation chain's own timeout and the "
                                      + "cluster-side remediator.",
                                       ctx.self().id(),
                                       sliceKey.artifact(),
                                       committedStateOf(sliceKey).map(SliceState::name).or("absent")));
        }

        private Set<NodeId> collectTargetNodesForArtifact(SliceNodeKey sliceKey) {
            var targets = new HashSet<NodeId>();

            ctx.kvStore()
               .forEach(NodeArtifactKey.class,
                        NodeArtifactValue.class,
                        (k, v) -> collectTargetIfMatches(targets, sliceKey, k, v));

            return Set.copyOf(targets);
        }

        private void collectTargetIfMatches(Set<NodeId> targets,
                                            SliceNodeKey sliceKey,
                                            NodeArtifactKey key,
                                            NodeArtifactValue value) {
            if (!key.artifact().equals(sliceKey.artifact())) {
                return;
            }

            if (key.nodeId().equals(ctx.self())) {
                return;
            }

            if (value.state() == SliceState.FAILED || value.state() == SliceState.UNLOAD || value.state() == SliceState.UNLOADING) {
                return;
            }

            targets.add(key.nodeId());
        }

        private void seedEpochAckExpectationsFromKvStore() {
            ctx.kvStore().forEach(NodeRoutesKey.class, NodeRoutesValue.class, this::seedEpochAckExpectationForRoute);
        }

        private void seedEpochAckExpectationForRoute(NodeRoutesKey key, NodeRoutesValue value) {
            if (!key.nodeId().equals(ctx.self()) || value.routes().isEmpty()) {
                return;
            }

            var sliceKey = SliceNodeKey.sliceNodeKey(key.artifact(), key.nodeId());
            var targets = collectTargetNodesForArtifact(sliceKey);

            if (targets.isEmpty()) {
                return;
            }

            log.debug("Seeding epoch-ack expectation for {} from KVStore ({} targets)",
                      sliceKey.artifact(),
                      targets.size());
            // Epoch.ZERO matches the live registration path above: the stored observedCoreEpoch is
            // STRICTER than live (an acker whose KV lags fails the tracker's isAtLeast check and the
            // seeded slice wedges in ROUTING until the stuck-remediator unloads it).
            routingEpochAckTracker.registerExpectation(sliceKey, Epoch.ZERO, targets);
            // #325 — arm the node-local ROUTING timeout on the rejoin/boot seed path too: this is the
            // exact path the comment above flagged as wedge-prone (a lagging or already-moved-on acker
            // never satisfies the expectation). The arm force-progresses the slice to ACTIVE instead
            // of leaving it stuck for the cluster-side unload-and-redeploy loop. Guarded on the slice
            // being in ROUTING when the timeout fires, so a seed for an already-ACTIVE route no-ops.
            scheduleRoutingRemediation(sliceKey);
        }

        private boolean sliceHasHttpRoutes(Artifact artifact) {
            return ctx.httpRoutePublisher()
                      .flatMap(publisher -> findLoadedSlice(artifact).map(ls -> publisher.hasRoutes(ls.slice()
                                                                                                      .getClass()
                                                                                                      .getClassLoader(),
                                                                                                    ls.slice())))
                      .or(false);
        }

        private Promise<SliceNodeKey> activateSliceWithTimeout(SliceNodeKey sliceKey) {
            return ctx.configuration()
                      .timeoutFor(SliceState.ACTIVATING)
                      .async()
                      .flatMap(timeout -> ctx.sliceStore()
                                             .activateSlice(sliceKey.artifact())
                                             .timeout(timeout))
                      .map(_ -> sliceKey);
        }

        /// #930 — RETRY, and this is the site that closes #923.
        ///
        /// Activation is the step that touches everything outside the slice: consensus (every
        /// `publish*` leg goes through [#applyWithRetry], which raises an UNTYPED
        /// `Causes.cause("Consensus batch timed out after N retries")` after
        /// `CONSENSUS_MAX_RETRIES` attempts of `CONSENSUS_OPERATION_TIMEOUT` each), resource
        /// creation, endpoint and route publication. Those failures are properties of the cluster's
        /// current health, not of the artifact, and they are exactly the population the old
        /// permanent catch-all condemned: a consensus outage during activation reached
        /// `Fatal.UnexpectedError` and rolled the whole blueprint back under `ALL_OR_NOTHING`.
        ///
        /// Declaring RETRY does not weaken that atomicity, because #922 gave the retry budget a
        /// terminal: a cause that keeps failing spends the budget and then, if the owning
        /// blueprint's apply is still outstanding, settles permanently WITH a rollback and a
        /// durable `DeploymentOutcomeValue`. The bound moved from the cause's Java type to the
        /// apply's own record; it did not disappear.
        private void handleActivationFailure(SliceNodeKey sliceKey, Cause cause) {
            log.error("Activation failed for {}: {}", sliceKey.artifact(), cause.message());
            unregisterSliceFromInvocation(sliceKey);
            unpublishHttpRoutes(sliceKey).flatMap(this::unpublishTopicSubscriptions)
                               .flatMap(this::unpublishStreamSubscriptions)
                               .flatMap(this::unpublishScheduledTasks)
                               .withFailure(partialCause -> log.warn("Partial unpublish during activation-failure cleanup for {}: {}",
                                                                     sliceKey.artifact(),
                                                                     partialCause.message()))
                               .withResult(_ -> transitionToFailed(sliceKey, cause, Unrecognised.RETRY));
        }

        private void handleActive(SliceNodeKey sliceKey) {
            if (findLoadedSlice(sliceKey.artifact()).isEmpty()) {
                redeployClaimedActiveSlice(sliceKey);

                return;
            }

            routingEpochAckTracker.clear(sliceKey);
            ctx.router().route(DeploymentCompleted.deploymentCompleted(sliceKey.artifact(), ctx.self(), ctx.nowMs()));
        }

        /// M5 boot/rejoin KV-convergence (cluster-topology-overhaul §5.9): the KV store claims
        /// this self-instance ACTIVE but the slice is not loaded locally — a wiped node
        /// (`down -v`) or local-vs-KV divergence. Converge to the KV desired state by re-running
        /// the standard deploy chain: LOADING → load → LOADED → ACTIVATE (the ACTIVATE branch
        /// drives the existing `performActivation` chain back to ACTIVE). Phantom-ACTIVE entries
        /// are impossible by construction — the claim is healed, not detected. Reached via the
        /// post-activation action-log replay of pre-activation `NodeArtifactKey` events (§5.8)
        /// or any live ACTIVE put observed without a locally loaded slice; a load failure lands
        /// in FAILED through the regular `handleLoadingFailure` path (CDM-visible).
        ///
        /// #1068: "the KV desired state" is the committed `SliceTargetKey`, not the ACTIVE claim on
        /// its own. A rollback whose UNLOAD timed out leaves exactly such a claim behind, and healing
        /// it resurrected a slice with no owning blueprint (measured in CI run 34772700962). The
        /// gate below is what makes the claim's absence of a target decisive.
        private void redeployClaimedActiveSlice(SliceNodeKey sliceKey) {
            if (!committedTargetPermits(sliceKey, SliceState.ACTIVE)) {
                return;
            }

            log.info("Node {} KV claims ACTIVE for {} but the slice is not loaded locally — redeploying (KV convergence)",
                     ctx.self().id(),
                     sliceKey.artifact());
            transitionForLoad(sliceKey, SliceState.LOADING).flatMap(this::afterCleanupSettled)
                             .flatMap(this::loadSliceWithTimeout)
                             .flatMap(key -> transitionForLoad(key, SliceState.LOADED))
                             .onSuccess(key -> processStateTransition(key, SliceState.ACTIVATE))
                             .onFailure(cause -> handleLoadingFailure(sliceKey, cause));
        }

        /// #1068 — the node-side half of "a rolled-back version never starts again". Every path that
        /// starts a slice (LOAD, ACTIVATE, the KV-convergence redeploy) first asks the COMMITTED store
        /// whether it still targets this version ([CommittedSliceTarget]). The store read here is the
        /// one the consensus applier writes into — the same `KVStore` instance `RabiaNode` drives — so
        /// a node that applied the rollback's `SliceTargetKey` removal refuses every later start.
        ///
        /// A refusal is DEFERRED, never final. Measured in CI run 34785390505 (`SliceMediaTypeTest`):
        /// follower smt-3 applied a LOAD 4 ms before it applied the `SliceTargetKey` put the leader had
        /// already acted on, refused, and nothing re-checked — the slice never loaded. Whether that
        /// follower applied out of order or caught up through a snapshot install, the store CAN lack an
        /// earlier put when a later command runs. So the refused state is parked in `deferredStarts`
        /// and re-driven by [#redriveDeferredStarts] when a target or routing entry for the base
        /// arrives; a rollback leftover (target REMOVED, nothing arrives) stays parked and writes
        /// nothing — the leader's orphan sweep (`StaleEntryCleaner.cleanupOrphanedSliceEntries`) owns
        /// that key and re-issues UNLOAD until it is gone, and the UNLOAD put clears the deferral.
        private boolean committedTargetPermits(SliceNodeKey sliceKey, SliceState refusedState) {
            if (CommittedSliceTarget.permits(ctx.kvStore(), sliceKey.artifact())) {
                unpark(sliceKey, "the committed target arrived");

                return true;
            }

            deferredStarts.put(sliceKey, refusedState);
            if (ctx.parkStart(sliceKey, refusedState)) {
                ctx.lifetime().schedule(_ -> escalateParkedStart(sliceKey), ctx.parkedStartBound());
            }

            log.warn("Node {} defers {} of {}: no committed SliceTarget names this version (#1068) — "
                    + "re-evaluated when a target arrives; if the blueprint was rolled back the leader's orphan sweep removes the entry",
                     ctx.self().id(),
                     refusedState,
                     sliceKey.artifact());

            return false;
        }

        /// #1068 — `Dormant` ignores every put and removal, so a deferral carried across a quorum cycle can
        /// outlive its key (the leader's sweep removed the leftover meanwhile) or the state it was refused
        /// at. Re-driving such an entry would load a slice the leader never allocated. Keep only the
        /// deferrals the committed store still shows at the deferred state; the rest are dropped here on
        /// entry, before the LOAD rescan.
        private void dropStaleDeferredStarts() {
            deferredStarts.entrySet()
                          .stream()
                          .filter(this::deferralIsStale)
                          .map(Map.Entry::getKey)
                          .toList()
                          .forEach(sliceKey -> unpark(sliceKey, "the entry no longer holds the parked state"));
        }

        private static String parkSubject(SliceNodeKey sliceKey) {
            return sliceKey.artifact() + "@" + sliceKey.nodeId()
                                                       .id();
        }

        /// Ends a park (target arrived, entry superseded or removed). The recovery event is raised only when the warning was.
        /// The parked state is not touched while it is still parked: [#escalateParkedStart] never removes it.
        private void unpark(SliceNodeKey sliceKey, String why) {
            deferredStarts.remove(sliceKey);
            ctx.unparkStart(sliceKey)
               .filter(NodeDeploymentContext.ParkedStart::warned)
               .onPresent(parked -> OperatorWarnings.raise(log,
                                                           ctx.operatorWarnings(),
                                                           OperatorWarningCode.SLICE_START_DEFERRAL_ENDED,
                                                           parkSubject(sliceKey),
                                                           "Node {} no longer holds the deferred {} of {}: {}",
                                                           ctx.self().id(),
                                                           parked.state(),
                                                           sliceKey.artifact(),
                                                           why));
        }

        /// Fires `parkedStartBound` after the first refusal. Silent while the bound has not elapsed on the node's clock, while the
        /// committed store no longer shows the parked state (the park resolved some other way), and after the warning was raised once.
        /// It only raises: the park stays in `deferredStarts` and is re-driven by the next target exactly as before.
        /// Package-private so the contract is testable with an injected clock instead of waiting out the real bound.
        @Contract
        void escalateParkedStart(SliceNodeKey sliceKey) {
            ctx.parkedStart(sliceKey)
               .filter(parked -> ctx.nowMs() - parked.since() >= ctx.parkedStartBound()
                                                                    .millis())
               .filter(parked -> !deferralIsStale(Map.entry(sliceKey,
                                                            parked.state())))
               // #3754 (N): a body already past the lifetime's wrapper read when the node stopped raises nothing; this node is the
               // sole writer of the park mark, and the warning is in-memory/event only.
               .filter(_ -> !ctx.lifetime()
                                .isEnded())
               .filter(_ -> ctx.markParkWarned(sliceKey))
               .onPresent(parked -> OperatorWarnings.raise(log,
                                                           ctx.operatorWarnings(),
                                                           OperatorWarningCode.SLICE_START_AWAITING_TARGET,
                                                           parkSubject(sliceKey),
                                                           "Node {} has held the {} of {} for {} ms: no committed SliceTarget names this version (#1109). "
                                                          + "The start stays parked and is re-driven when the target arrives; if the blueprint was rolled back, "
                                                          + "the leader's orphan sweep removes the entry",
                                                           ctx.self().id(),
                                                           parked.state(),
                                                           sliceKey.artifact(),
                                                           ctx.nowMs() - parked.since()));
        }

        private boolean deferralIsStale(Map.Entry<SliceNodeKey, SliceState> deferred) {
            var key = NodeArtifactKey.nodeArtifactKey(ctx.self(),
                                                      deferred.getKey().artifact());

            return ctx.kvStore()
                      .getTyped(key, NodeArtifactValue.class)
                      .map(value -> value.state() != deferred.getValue())
                      .or(true);
        }

        /// #1068 — a committed `SliceTargetKey` or `VersionRoutingKey` for `base` just arrived: every
        /// start this node deferred for that base is re-driven through the same gate. Not permitted
        /// still (a different version) parks it again.
        private void redriveDeferredStarts(ArtifactBase base) {
            var matching = deferredStarts.keySet()
                                         .stream()
                                         .filter(sliceKey -> base.matches(sliceKey.artifact()))
                                         .toList();

            matching.forEach(this::redriveDeferredStart);
        }

        private void redriveDeferredStart(SliceNodeKey sliceKey) {
            Option.option(deferredStarts.remove(sliceKey))
                  .onPresent(state -> log.info("Node {} re-evaluating deferred {} of {} after a committed target arrived (#1068)",
                                               ctx.self().id(),
                                               state,
                                               sliceKey.artifact()))
                  .onPresent(state -> processStateTransition(sliceKey, state));
        }

        private Promise<Unit> publishHttpRoutes(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            log.debug("publishHttpRoutes called for {} - httpRoutePublisher.isPresent={}, sliceInvokerFacade.isPresent={}",
                      artifact,
                      ctx.httpRoutePublisher().isPresent(),
                      ctx.sliceInvokerFacade().isPresent());

            return ctx.httpRoutePublisher()
                      .flatMap(publisher -> ctx.sliceInvokerFacade()
                                               .flatMap(facade -> findLoadedSlice(artifact).map(ls -> doPublishHttpRoutes(artifact,
                                                                                                                          publisher,
                                                                                                                          facade,
                                                                                                                          ls))))
                      .or(Promise.unitPromise());
        }

        private Promise<Unit> doPublishHttpRoutes(Artifact artifact,
                                                  HttpRoutePublisher publisher,
                                                  SliceInvokerFacade facade,
                                                  SliceStore.LoadedSlice ls) {
            var classLoader = ls.slice().getClass().getClassLoader();

            log.debug("Publishing HTTP routes for {} using classLoader={}",
                      artifact,
                      classLoader.getClass().getName());

            return publisher.publishRoutes(artifact,
                                           classLoader,
                                           ls.slice(),
                                           facade)
                            .onFailure(cause -> log.warn("Failed to publish HTTP routes for {}: {}",
                                                         artifact,
                                                         cause.message()));
        }

        private Promise<SliceNodeKey> registerSliceForInvocation(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).toResult(SLICE_NOT_LOADED_FOR_REGISTRATION.apply(artifact.asString()))
                                  .flatMap(ls -> registerSliceBridge(artifact,
                                                                     ls.slice()))
                                  .async()
                                  .map(_ -> sliceKey);
        }

        private Result<Unit> registerSliceBridge(Artifact artifact, Slice slice) {
            var sliceCodec = slice.codec(ctx.nodeCodec());
            var sliceBridge = DefaultSliceBridge.defaultSliceBridge(artifact, slice, sliceCodec);

            ctx.invocationHandler().registerSlice(artifact, sliceBridge);
            log.debug("Registered slice {} for invocation", artifact);

            return Result.unitResult();
        }

        private void unregisterSliceFromInvocation(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            ctx.invocationHandler().unregisterSlice(artifact);
            log.debug("Unregistered slice {} from invocation", artifact);
        }

        private Promise<Unit> publishEndpoints(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> publishEndpointsForSlice(artifact,
                                                                                ls.slice()))
                                  .or(Promise.unitPromise());
        }

        private Promise<Unit> publishEndpointsForSlice(Artifact artifact, Slice slice) {
            var methods = slice.methods();

            if (methods.isEmpty()) {
                return Promise.unitPromise();
            }

            var nodeArtifactKey = NodeArtifactKey.nodeArtifactKey(ctx.self(), artifact);
            KVCommand<AetherKey> command = new KVCommand.Put<>(nodeArtifactKey, endpointBearingActive(slice));

            return applyWithRetry(List.of(command)).onSuccess(_ -> log.debug("Published {} endpoints for slice {}",
                                                                             methods.size(),
                                                                             artifact))
                                 .onFailure(cause -> log.error("Failed to publish endpoints for {}: {}",
                                                               artifact,
                                                               cause.message()));
        }

        /// The ACTIVE value that carries this node's endpoints for `slice`: `instanceNumber` is derived
        /// from the node id, `methods` from the slice. Written by [#publishEndpointsForSlice] and by
        /// every ACTIVE state transition ([#nodeArtifactValueFor]).
        private NodeArtifactValue endpointBearingActive(Slice slice) {
            int instanceNumber = Math.abs(ctx.self().id().hashCode());
            var methodNames = slice.methods().stream().map(m -> m.name()
                                                                 .name()).toList();

            return NodeArtifactValue.activeNodeArtifactValue(instanceNumber, methodNames);
        }

        /// #771: an ACTIVE transition carries the slice's endpoints IN THE SAME PUT. The leader
        /// activates dependents on the first ACTIVE it observes for this key
        /// (`ClusterDeploymentState.handleSliceActive`), and every node's `EndpointRegistry` learns
        /// the endpoints from the same key's `methods` — so an ACTIVE written first and the endpoints
        /// published in a later put left a window in which a dependent was told to activate before
        /// the endpoint it invokes at activation (`SliceInvoker.verifyEndpointExists`) existed
        /// anywhere. The retry classification that #771's mitigation added covered the symptom; this
        /// closes the order. Every ACTIVE write goes through here — the activation chain, the ROUTING
        /// ack fast path and the stuck-ACTIVATING/ROUTING remediations all reach it via `transitionTo`
        /// — so no path can announce ACTIVE without its endpoints. A slice with no methods, or one no
        /// longer in the store, writes the plain value as before.
        private NodeArtifactValue nodeArtifactValueFor(Artifact artifact, SliceNodeValue value) {
            var state = value.state();

            if (state == SliceState.FAILED) {
                return new NodeArtifactValue(SliceState.FAILED, value.failureReason(), value.fatal(), 0, List.of(), 0L);
            }

            if (state == SliceState.ACTIVE) {
                return findLoadedSlice(artifact).filter(ls -> !ls.slice()
                                                                 .methods()
                                                                 .isEmpty())
                                      .map(ls -> endpointBearingActive(ls.slice()))
                                      .or(() -> NodeArtifactValue.nodeArtifactValue(state, 0L));
            }

            return NodeArtifactValue.nodeArtifactValue(state,
                                                       state.isTransitional()
                                                       ? ctx.nowMs()
                                                       : 0L);
        }

        private void handleDeactivating(SliceNodeKey sliceKey) {
            findLoadedSlice(sliceKey.artifact()).onEmpty(() -> handleSliceNotFoundForDeactivation(sliceKey))
                           .onPresent(_ -> performDeactivation(sliceKey));
        }

        private void handleSliceNotFoundForDeactivation(SliceNodeKey sliceKey) {
            log.warn("Slice {} not found in store during deactivation, transitioning to LOADED", sliceKey.artifact());
            transitionTo(sliceKey, SliceState.LOADED);
        }

        private void performDeactivation(SliceNodeKey sliceKey) {
            transitionTo(sliceKey, SliceState.DEACTIVATING).flatMap(this::unpublishTopicSubscriptions)
                        .flatMap(this::unpublishStreamSubscriptions)
                        .flatMap(key -> releaseStreamReferences(key).map(_ -> key))
                        .flatMap(this::unpublishScheduledTasks)
                        .flatMap(this::unpublishHttpRoutes)
                        .withSuccess(this::unregisterSliceFromInvocation)
                        .withSuccess(this::unregisterConfig)
                        .flatMap(this::deactivateSliceWithTimeout)
                        .flatMap(key -> transitionTo(key, SliceState.LOADED))
                        .withFailure(cause -> handleDeactivationFailure(sliceKey, cause));
        }

        private Promise<SliceNodeKey> deactivateSliceWithTimeout(SliceNodeKey sliceKey) {
            return ctx.configuration()
                      .timeoutFor(SliceState.DEACTIVATING)
                      .async()
                      .flatMap(timeout -> ctx.sliceStore()
                                             .deactivateSlice(sliceKey.artifact())
                                             .timeout(timeout))
                      .map(_ -> sliceKey);
        }

        /// #930 — RETRY. A slice that cannot be DEACTIVATED says nothing about whether the artifact
        /// can be deployed; the failure is in teardown, and the states this transition feeds are
        /// the same ones an unload re-drives. Declaring PERMANENT here would let a failed teardown
        /// condemn the artifact and roll back a blueprint that had already applied.
        private void handleDeactivationFailure(SliceNodeKey sliceKey, Cause cause) {
            log.error("Deactivation failed for {}: {}", sliceKey.artifact(), cause.message());
            transitionToFailed(sliceKey, cause, Unrecognised.RETRY);
        }

        private Promise<SliceNodeKey> unpublishHttpRoutes(SliceNodeKey sliceKey) {
            return ctx.httpRoutePublisher()
                      .map(publisher -> publisher.unpublishRoutes(sliceKey.artifact()))
                      .or(Promise.unitPromise())
                      .map(_ -> sliceKey);
        }

        // #1068: there is deliberately no `unpublishEndpoints` mirror of `publishEndpoints`. The one
        // that existed wrote `NodeArtifactValue(ACTIVE, methods=[])` into every teardown chain —
        // between the UNLOADING put and the key removal, between DEACTIVATING and LOADED, and after a
        // key had already been removed. `EndpointRegistry` ignores empty-method puts, so it
        // unpublished nothing; the transitional put before it already carries an empty method list
        // and the unload's Remove unregisters. What the write DID do was claim ACTIVE for a slice
        // being torn down, and one such claim committing after the local unload is the resurrection
        // measured in CI run 34772700962.
        private Promise<SliceNodeKey> publishTopicSubscriptions(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> doPublishTopicSubscriptions(artifact,
                                                                                   ls.slice()))
                                  .or(Promise.unitPromise())
                                  .map(_ -> sliceKey);
        }

        private Promise<Unit> doPublishTopicSubscriptions(Artifact artifact, Slice slice) {
            var entries = readSubscriptionsFromManifest(artifact, slice);
            var publishers = readPublishersFromManifest(artifact, slice);

            if (entries.isEmpty() && publishers.isEmpty()) {
                return Promise.unitPromise();
            }

            var commands = Stream.concat(entries.stream()
                                                .<KVCommand<AetherKey>> map(entry -> buildTopicSubscriptionPutCommand(artifact,
                                                                                                                      entry)),
                                         publishers.stream()
                                                   .filter(publisher -> publisher.tier() != TopicTier.UNDECLARED)
                                                   .<KVCommand<AetherKey>> map(publisher -> buildTopicPublisherPutCommand(artifact,
                                                                                                                          publisher)))
                                 .toList();

            return refuseTierConflicts(artifact, entries, publishers).async()
                                      .flatMap(_ -> applyWithRetry(commands))
                                      .onSuccess(_ -> log.debug("Published {} topic subscriptions and {} topic publishers for {}",
                                                                entries.size(),
                                                                publishers.size(),
                                                                artifact))
                                      .onFailure(cause -> log.error("Failed to publish topic subscriptions for {}: {}",
                                                                    artifact,
                                                                    cause.message()));
        }

        /// #1337: the cross-deployment half of the tier check, in BOTH orders. A subscriber whose handler needs the durable tier is
        /// refused while an ephemeral publisher of its topic is registered; a publisher that delivers ephemerally is refused while a
        /// subscriber that needs the durable tier is registered. A row of the same slice at ANOTHER version does not count: an upgrade
        /// replaces its predecessor, and must not be blocked by it. The rows are the ones the owning slices wrote at activation and
        /// remove at unload, and the leader removes a dead node's, so a conflict here is a live one. Two slices activating at the same
        /// instant can each miss the other's row; the runtime refusal in `TopicPublisher` is the backstop for that.
        private Result<Unit> refuseTierConflicts(Artifact artifact,
                                                 List<SubscriptionManifestEntry> subscriptions,
                                                 List<PublisherManifestEntry> publishers) {
            var conflicts = new ArrayList<String>();

            subscriptions.stream()
                         .filter(subscription -> subscription.tier()
                                                             .requiresDurable())
                         .forEach(subscription -> ephemeralPublishersAt(subscription.address(),
                                                                        artifact).forEach(publisher -> conflicts.add("topic " + subscription.address()
                                                                                                                                            .asString()
                                                                                                                    + " is subscribed by " + artifact.asString()
                                                                                                                    + "." + subscription.methodName()
                                                                                                                                        .name()
                                                                                                                    + ", whose handler takes a MessageContext and needs a durable topic, but " + publisher
                                                                                                                    + " publishes it on the EPHEMERAL tier")));
            publishers.stream()
                      .filter(publisher -> publisher.tier()
                                                    .deliversEphemeral())
                      .forEach(publisher -> durableSubscribersAt(publisher.address(),
                                                                 artifact).forEach(subscriber -> conflicts.add("topic " + publisher.address()
                                                                                                                                   .asString()
                                                                                                              + " is published on the EPHEMERAL tier by " + artifact.asString()
                                                                                                              + " but subscribed by " + subscriber
                                                                                                              + ", whose handler takes a MessageContext and needs a durable topic")));

            return conflicts.isEmpty()
                   ? Result.unitResult()
                   : TopicTierPreflight.TopicTierMismatchRefused.FACTORY.apply(String.join("; ", conflicts)).result();
        }

        private List<String> ephemeralPublishersAt(ResourceAddress address, Artifact self) {
            var found = new ArrayList<String>();

            ctx.kvStore()
               .forEach(TopicPublisherKey.class,
                        TopicPublisherValue.class,
                        (key, value) -> collectConflictingRow(found,
                                                              key.address(),
                                                              key.artifact(),
                                                              key.nodeId(),
                                                              value.tier().deliversEphemeral(),
                                                              address,
                                                              self));

            return found;
        }

        private List<String> durableSubscribersAt(ResourceAddress address, Artifact self) {
            var found = new ArrayList<String>();

            ctx.kvStore()
               .forEach(TopicSubscriptionKey.class,
                        TopicSubscriptionValue.class,
                        (key, value) -> collectConflictingRow(found,
                                                              key.address(),
                                                              key.artifact(),
                                                              key.nodeId(),
                                                              value.tier().requiresDurable(),
                                                              address,
                                                              self));

            return found;
        }

        private static void collectConflictingRow(List<String> found,
                                                  ResourceAddress rowAddress,
                                                  Artifact rowArtifact,
                                                  NodeId rowNode,
                                                  boolean conflicting,
                                                  ResourceAddress address,
                                                  Artifact self) {
            if (conflicting && rowAddress.equals(address) && !rowArtifact.base().equals(self.base())) {
                var description = rowArtifact.asString() + " (on " + rowNode.id() + ")";

                if (!found.contains(description)) {
                    found.add(description);
                }
            }
        }

        private KVCommand<AetherKey> buildTopicPublisherPutCommand(Artifact artifact, PublisherManifestEntry entry) {
            var key = TopicPublisherKey.topicPublisherKey(entry.address(), artifact, ctx.self());

            return new KVCommand.Put<>(key,
                                       TopicPublisherValue.topicPublisherValue(ctx.self(), entry.tier()));
        }

        /// #1448: the key is node-scoped, so this node's subscription record is its own row. Before the
        /// node component existed, every instance of the slice wrote ONE shared row and the matching
        /// [#buildTopicSubscriptionRemoveCommand] deleted it for the whole cluster.
        private KVCommand<AetherKey> buildTopicSubscriptionPutCommand(Artifact artifact,
                                                                      SubscriptionManifestEntry entry) {
            var key = TopicSubscriptionKey.topicSubscriptionKey(entry.address(),
                                                                artifact,
                                                                entry.methodName(),
                                                                ctx.self());
            var value = TopicSubscriptionValue.topicSubscriptionValue(ctx.self(), entry.tier());

            return new KVCommand.Put<>(key, value);
        }

        private Promise<SliceNodeKey> unpublishTopicSubscriptions(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> doUnpublishTopicSubscriptions(artifact,
                                                                                     ls.slice()))
                                  .or(Promise.unitPromise())
                                  .map(_ -> sliceKey);
        }

        private Promise<Unit> doUnpublishTopicSubscriptions(Artifact artifact, Slice slice) {
            var entries = readSubscriptionsFromManifest(artifact, slice);
            var publishers = readPublishersFromManifest(artifact, slice);

            if (entries.isEmpty() && publishers.isEmpty()) {
                return Promise.unitPromise();
            }

            var commands = Stream.concat(entries.stream()
                                                .<KVCommand<AetherKey>> map(entry -> buildTopicSubscriptionRemoveCommand(artifact,
                                                                                                                         entry)),
                                         publishers.stream()
                                                   .<KVCommand<AetherKey>> map(publisher -> new KVCommand.Remove<>(TopicPublisherKey.topicPublisherKey(publisher.address(),
                                                                                                                                                       artifact,
                                                                                                                                                       ctx.self()))))
                                 .toList();

            return applyWithRetry(commands).onSuccess(_ -> log.debug("Unpublished {} topic subscriptions and {} topic publishers for {}",
                                                                     entries.size(),
                                                                     publishers.size(),
                                                                     artifact))
                                 .onFailure(cause -> log.error("Failed to unpublish topic subscriptions for {}: {}",
                                                               artifact,
                                                               cause.message()));
        }

        /// #1448: scoped to `ctx.self()`, so an unload removes THIS node's subscription row and leaves
        /// every other instance's row — and therefore the durable group's declaration — standing. The
        /// node component must match [#buildTopicSubscriptionPutCommand] exactly or the unload silently
        /// removes nothing and the record outlives the instance.
        private KVCommand<AetherKey> buildTopicSubscriptionRemoveCommand(Artifact artifact,
                                                                         SubscriptionManifestEntry entry) {
            var key = TopicSubscriptionKey.topicSubscriptionKey(entry.address(),
                                                                artifact,
                                                                entry.methodName(),
                                                                ctx.self());

            return new KVCommand.Remove<>(key);
        }

        /// `tier` is what the handler requires of delivery (#1337): [TopicTier#DURABLE] for the context-carrying shape, which the
        /// slice processor marks `context=message` in the manifest, [TopicTier#ANY] for a bare handler.
        private record SubscriptionManifestEntry(ResourceAddress address, MethodName methodName, TopicTier tier) {}

        /// A topic the slice publishes and the tier it delivers on (#1337): [TopicTier#DURABLE] / [TopicTier#EPHEMERAL] from the topic's
        /// declared durability, [TopicTier#UNDECLARED] when that could not be read (no row is written then, so nothing is refused on a guess).
        private record PublisherManifestEntry(ResourceAddress address, TopicTier tier) {}

        private record ScheduledTaskManifestEntry(String configSection, MethodName methodName) {}

        private record ReactiveManifestEntry(String category,
                                             String method,
                                             String config,
                                             Properties manifest,
                                             String prefix) {
            String getProperty(String key) {
                return manifest.getProperty(prefix + key, "");
            }
        }

        @SuppressWarnings("JBCT-EX-01")
        private List<ReactiveManifestEntry> readReactiveBindingsFromManifest(Artifact artifact, Slice slice) {
            var result = new ArrayList<ReactiveManifestEntry>();
            var classLoader = slice.getClass().getClassLoader();

            for (var iface : slice.getClass().getInterfaces()) {
                if (iface == Slice.class) {
                    continue;
                }

                var manifestPath = "META-INF/slice/" + iface.getSimpleName() + ".manifest";

                readReactiveEntriesFromManifest(artifact, classLoader, manifestPath, result);
            }

            return result;
        }

        @SuppressWarnings("JBCT-EX-01")
        private void readReactiveEntriesFromManifest(Artifact artifact,
                                                     ClassLoader classLoader,
                                                     String manifestPath,
                                                     List<ReactiveManifestEntry> result) {
            try (var is = classLoader.getResourceAsStream(manifestPath)) {
                if (is == null) {
                    return;
                }

                var props = new Properties();

                props.load(is);
                var count = Integer.parseInt(props.getProperty("reactive.count", "0"));

                for (int i = 0; i < count; i++) {
                    var prefix = "reactive." + i + ".";
                    var category = props.getProperty(prefix + "category", "");
                    var method = props.getProperty(prefix + "method", "");
                    var config = props.getProperty(prefix + "config", "");

                    result.add(new ReactiveManifestEntry(category, method, config, props, prefix));
                }
            } catch (Exception e) {
                log.warn("Could not read reactive manifest {} of {}: {}", manifestPath, artifact, e.toString());
            }
        }

        @SuppressWarnings("JBCT-EX-01")
        private List<SubscriptionManifestEntry> readSubscriptionsFromManifest(Artifact artifact, Slice slice) {
            var reactive = readReactiveBindingsFromManifest(artifact, slice);
            var result = new ArrayList<SubscriptionManifestEntry>();

            for (var entry : reactive) {
                if ("subscription".equals(entry.category())) {
                    resolveSubscriptionAddress(artifact, entry).flatMap(address -> MethodName.methodName(entry.method()).map(method -> new SubscriptionManifestEntry(address,
                                                                                                                                                                     method,
                                                                                                                                                                     requiredTier(entry))))
                                              .option()
                                              .onPresent(result::add);
                }
            }

            return result;
        }

        private List<PublisherManifestEntry> readPublishersFromManifest(Artifact artifact, Slice slice) {
            return readPublishBindingsFromManifest(artifact, slice).stream()
                                                  .flatMap(entry -> publisherEntry(artifact, entry).stream())
                                                  .toList();
        }

        private Option<PublisherManifestEntry> publisherEntry(Artifact artifact, ReactiveManifestEntry entry) {
            return resolveSubscriptionAddress(artifact, entry).option()
                                             .map(address -> new PublisherManifestEntry(address,
                                                                                        declaredPublisherTier(artifact,
                                                                                                              entry.config())));
        }

        /// What the publisher's topic section declares, read through the same slice composite the publisher factory binds from. An ABSENT
        /// section is the ephemeral default, exactly as at provisioning; a section that exists but cannot be bound, or no config service
        /// at all, is [TopicTier#UNDECLARED].
        private TopicTier declaredPublisherTier(Artifact artifact, String section) {
            return sliceConfigService(artifact).orElse(ConfigService::instance)
                                     .map(service -> publisherTierIn(service, section))
                                     .or(TopicTier.UNDECLARED);
        }

        private static TopicTier publisherTierIn(ConfigService service, String section) {
            return service.hasSection(section)
                   ? service.config(section, TopicConfig.class)
                            .map(config -> config.durability() == TopicDurability.DURABLE
                                           ? TopicTier.DURABLE
                                           : TopicTier.EPHEMERAL)
                            .or(TopicTier.UNDECLARED)
                   : TopicTier.EPHEMERAL;
        }

        @SuppressWarnings("JBCT-EX-01")
        private List<ReactiveManifestEntry> readPublishBindingsFromManifest(Artifact artifact, Slice slice) {
            var result = new ArrayList<ReactiveManifestEntry>();
            var classLoader = slice.getClass().getClassLoader();

            for (var iface : slice.getClass().getInterfaces()) {
                if (iface == Slice.class) {
                    continue;
                }

                var manifestPath = "META-INF/slice/" + iface.getSimpleName() + ".manifest";

                try (var is = classLoader.getResourceAsStream(manifestPath)) {
                    if (is != null) {
                        var props = new Properties();

                        props.load(is);
                        var count = Integer.parseInt(props.getProperty("publish.topics.count", "0"));

                        for (int i = 0; i < count; i++) {
                            var prefix = "publish.topic." + i + ".";

                            result.add(new ReactiveManifestEntry("publisher",
                                                                 "",
                                                                 props.getProperty(prefix + "config", ""),
                                                                 props,
                                                                 prefix));
                        }
                    }
                } catch (Exception e) {
                    log.warn("Could not read publisher manifest {} of {}: {}", manifestPath, artifact, e.toString());
                }
            }

            return result;
        }

        /// #1337: the manifest's `context=message` marker (#386 D5) is the only thing that makes a handler need the durable tier.
        private static TopicTier requiredTier(ReactiveManifestEntry entry) {
            return "message".equals(entry.getProperty("context"))
                   ? TopicTier.DURABLE
                   : TopicTier.ANY;
        }

        /// Resolve a subscription's topic address, preferring the manifest-generated `topicName`
        /// derived from the single-source `Topic<T>` constant (#396). When present, the address is
        /// resolved directly from that name via [TopicAddressResolver] — the author no longer writes a
        /// resources.toml `topic_name`, so the legacy [TopicConfig] section lookup would fail. Falls
        /// back to the legacy `config`-section lookup for subscriptions declared the old way.
        private Result<ResourceAddress> resolveSubscriptionAddress(Artifact artifact, ReactiveManifestEntry entry) {
            var manifestTopicName = entry.getProperty("topicName");

            return manifestTopicName.isEmpty()
                   ? resolveTopicAddress(artifact, entry.config())
                   : TopicAddressResolver.resolve(owningBlueprintOf(artifact), artifact, manifestTopicName);
        }

        /// Resolve a subscription's declared topic config to a canonical [ResourceAddress].
        ///
        /// Reads the declared `topicName` via [TopicConfig] and delegates the namespace derivation
        /// to [TopicAddressResolver] — the single source of truth shared with the publisher side
        /// ([org.pragmatica.aether.invoke.PublisherFactory]) so a co-deployed pub/sub pair always
        /// resolves the same declared topic to the same address.
        private Result<ResourceAddress> resolveTopicAddress(Artifact artifact, String configSection) {
            return sliceConfigService(artifact).orElse(ConfigService::instance)
                                     .toResult(Causes.cause("ConfigService not available for topic resolution"))
                                     .flatMap(svc -> svc.config(configSection, TopicConfig.class))
                                     .flatMap(config -> resolveTopicAddress(artifact, config));
        }

        private Result<ResourceAddress> resolveTopicAddress(Artifact artifact, TopicConfig config) {
            return TopicAddressResolver.resolve(owningBlueprintOf(artifact), artifact, config.topicName());
        }

        /// The blueprint owning `sliceArtifact`, which is what a bare topic name is scoped to (#1216).
        ///
        /// Reads the SAME `SliceTargetValue.owningBlueprint` the publisher side reaches through its
        /// node-supplied [OwningBlueprintResolver] extension, and the same field
        /// [#lookupOwningBlueprintId] already resolves for stream refcounting — one committed fact,
        /// two readers, so the two ends of a co-deployed pair cannot derive different namespaces.
        /// [Option#none] (no deployment behind this runtime) scopes to the slice's own coordinates,
        /// which the publisher does too.
        private Option<Artifact> owningBlueprintOf(Artifact sliceArtifact) {
            return OwningBlueprintResolver.owningBlueprintOf(ctx.kvStore(), sliceArtifact);
        }

        private Promise<SliceNodeKey> publishScheduledTasks(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> doPublishScheduledTasks(artifact,
                                                                               ls.slice()))
                                  .or(Promise.unitPromise())
                                  .map(_ -> sliceKey);
        }

        /// The interval/cron STRING is node-local config, resolved here — at activation time — not
        /// visible to `BlueprintService.validate` (blueprint DSL parsing happens strictly earlier and
        /// has no access to per-node `ScheduleConfig`). This is therefore the earliest point an invalid
        /// schedule string CAN be rejected. Rejection must be observable, not a log line: an invalid
        /// entry fails [#buildValidatedScheduledTaskPutCommand] with a named [Cause]; [Result#allOf]
        /// aggregates every invalid entry into one composite cause; the failed [Promise] propagates
        /// through [#performActivation]'s `.withFailure` into [#handleActivationFailure] /
        /// `transitionToFailed`, landing in [NodeArtifactValue#failureReason] — which
        /// `ClusterEventAggregator.handleDeploymentFailed` already surfaces as a WARNING-severity
        /// `DeploymentFailed` event naming the task, the offending string, and the parser's message.
        private Promise<Unit> doPublishScheduledTasks(Artifact artifact, Slice slice) {
            var entries = readScheduledTasksFromManifest(artifact, slice);

            if (entries.isEmpty()) {
                return Promise.unitPromise();
            }

            var results = new ArrayList<Result<KVCommand<AetherKey>>>();

            for (var entry : entries) {
                resolveScheduleConfig(artifact, entry.configSection()).onPresent(config -> results.add(buildValidatedScheduledTaskPutCommand(artifact,
                                                                                                                                             entry,
                                                                                                                                             config)));
            }

            if (results.isEmpty()) {
                return Promise.unitPromise();
            }

            return Promise.resolved(Result.allOf(results))
                          .flatMap(commands -> applyWithRetry(commands))
                          .onSuccess(_ -> log.debug("Published {} scheduled tasks for {}",
                                                    results.size(),
                                                    artifact))
                          .onFailure(cause -> log.error("Failed to publish scheduled tasks for {}: {}",
                                                        artifact,
                                                        cause.message()));
        }

        private static final Fn3<Cause, String, String, String> INVALID_SCHEDULE_STRING = Causes.forThreeValues("Scheduled task '%s' has an invalid schedule '%s': %s");

        /// Validates the schedule string BEFORE building the [ScheduledTaskValue] — an invalid
        /// interval/cron string must never reach the KV Put. See [#doPublishScheduledTasks] for why
        /// this is the earliest real validation gate and how the rejection reaches the operator.
        private Result<KVCommand<AetherKey>> buildValidatedScheduledTaskPutCommand(Artifact artifact,
                                                                                   ScheduledTaskManifestEntry entry,
                                                                                   ScheduleConfig config) {
            var key = ScheduledTaskKey.scheduledTaskKey(entry.configSection(), artifact, entry.methodName());
            var taskName = entry.configSection() + "." + entry.methodName().name();
            Result<ScheduledTaskValue> validated = config.interval().isEmpty()
                                                   ? CronExpression.parse(config.cron())
                                                                   .map(_ -> ScheduledTaskValue.cronTask(ctx.self(),
                                                                                                         config.cron(),
                                                                                                         config.executionMode()))
                                                                   .mapError(cause -> INVALID_SCHEDULE_STRING.apply(taskName,
                                                                                                                    config.cron(),
                                                                                                                    cause.clientMessage()))
                                                   : ScheduledTaskManager.IntervalParser.parse(config.interval())
                                                                                        .map(_ -> ScheduledTaskValue.intervalTask(ctx.self(),
                                                                                                                                  config.interval(),
                                                                                                                                  config.executionMode()))
                                                                                        .mapError(cause -> INVALID_SCHEDULE_STRING.apply(taskName,
                                                                                                                                         config.interval(),
                                                                                                                                         cause.clientMessage()));

            return validated.map(value -> new KVCommand.Put<>(key, value));
        }

        private Promise<SliceNodeKey> unpublishScheduledTasks(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> doUnpublishScheduledTasks(artifact,
                                                                                 ls.slice()))
                                  .or(Promise.unitPromise())
                                  .map(_ -> sliceKey);
        }

        private Promise<Unit> doUnpublishScheduledTasks(Artifact artifact, Slice slice) {
            var entries = readScheduledTasksFromManifest(artifact, slice);

            if (entries.isEmpty()) {
                return Promise.unitPromise();
            }
            // ScheduledTaskKey is CLUSTER-scoped (scheduled-task/{section}/{artifact}/{method}, no
            // NodeId — see AetherKey.ScheduledTaskKey): all replicas hosting the task share one entry.
            // A single replica's deactivate (CDM rebalance, drain) must NOT Remove it while another
            // replica still hosts the task — that would destroy the live registration AND the operator
            // pause. Remove only when this node is the LAST hosting replica. The operator pause is its
            // own key (ScheduledTaskPauseKey, which republishing never touches); it goes with the task
            // when the task itself goes, so a later redeploy starts unpaused as before.
            if (artifactHostedElsewhere(artifact)) {
                log.debug("Skipping scheduled-task unpublish for {} — still hosted on other nodes", artifact);

                return Promise.unitPromise();
            }

            var commands = entries.stream()
                                  .flatMap(entry -> buildScheduledTaskRemoveCommands(artifact, entry))
                                  .toList();

            return applyWithRetry(commands).onSuccess(_ -> log.debug("Unpublished {} scheduled tasks for {}",
                                                                     entries.size(),
                                                                     artifact))
                                 .onFailure(cause -> log.error("Failed to unpublish scheduled tasks for {}: {}",
                                                               artifact,
                                                               cause.message()));
        }

        /// True when at least one OTHER live node still hosts `artifact`. Reuses the same
        /// `NodeArtifactKey` scan as [#collectTargetNodesForArtifact] (excludes self and
        /// FAILED/UNLOAD/UNLOADING replicas) so the last-replica decision matches the topology the
        /// rest of the FSM observes.
        boolean artifactHostedElsewhere(Artifact artifact) {
            return ! collectTargetNodesForArtifact(SliceNodeKey.sliceNodeKey(artifact, ctx.self())).isEmpty();
        }

        private Stream<KVCommand<AetherKey>> buildScheduledTaskRemoveCommands(Artifact artifact,
                                                                              ScheduledTaskManifestEntry entry) {
            var key = ScheduledTaskKey.scheduledTaskKey(entry.configSection(), artifact, entry.methodName());

            return Stream.<KVCommand<AetherKey>> of(new KVCommand.Remove<>(key),
                                                    new KVCommand.Remove<>(ScheduledTaskPauseKey.scheduledTaskPauseKey(key)));
        }

        private record ConfigUpdateManifestEntry(String configSection, String factoryClassName) {}

        private Promise<SliceNodeKey> registerAndNotifyConfig(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            findLoadedSlice(artifact).onPresent(ls -> registerSliceForConfigUpdates(artifact, ls.slice()));

            return Promise.success(sliceKey);
        }

        private void registerSliceForConfigUpdates(Artifact artifact, Slice slice) {
            var entries = readConfigUpdateEntriesFromManifest(artifact, slice);

            if (entries.isEmpty()) {
                return;
            }

            var classLoader = slice.getClass().getClassLoader();
            var factoryClassName = entries.getFirst().factoryClassName();
            var sliceInstance = extractSliceInstance(slice);
            var sections = entries.stream().map(ConfigUpdateManifestEntry::configSection).toList();

            configNotificationManager.register(artifact, sliceInstance, classLoader, factoryClassName, sections);
            configNotificationManager.notifyInitial(artifact, sections, buildConfigFacade(artifact));
            log.debug("Registered slice {} for config updates on sections: {}", artifact, sections);
        }

        private void unregisterConfig(SliceNodeKey sliceKey) {
            configNotificationManager.unregister(sliceKey.artifact());
        }

        private Object extractSliceInstance(Slice slice) {
            for (var iface : slice.getClass().getInterfaces()) {
                if (iface != Slice.class) {
                    return slice;
                }
            }

            return slice;
        }

        @SuppressWarnings("JBCT-EX-01")
        private List<ConfigUpdateManifestEntry> readConfigUpdateEntriesFromManifest(Artifact artifact, Slice slice) {
            var result = new ArrayList<ConfigUpdateManifestEntry>();
            var classLoader = slice.getClass().getClassLoader();

            for (var iface : slice.getClass().getInterfaces()) {
                if (iface == Slice.class) {
                    continue;
                }

                var manifestPath = "META-INF/slice/" + iface.getSimpleName() + ".manifest";

                readConfigUpdateEntries(artifact, classLoader, manifestPath, result);
            }

            return result;
        }

        @SuppressWarnings("JBCT-EX-01")
        private void readConfigUpdateEntries(Artifact artifact,
                                             ClassLoader classLoader,
                                             String manifestPath,
                                             List<ConfigUpdateManifestEntry> result) {
            try (var is = classLoader.getResourceAsStream(manifestPath)) {
                if (is == null) {
                    return;
                }

                var props = new Properties();

                props.load(is);
                var factoryClassName = props.getProperty("slice.factory", "");

                if (factoryClassName.isEmpty()) {
                    return;
                }

                ConfigUpdateSections.configUpdateSections(props).forEach(section -> result.add(new ConfigUpdateManifestEntry(section,
                                                                                                                             factoryClassName)));
            } catch (Exception e) {
                log.warn("Could not read config update manifest {} of {}: {}", manifestPath, artifact, e.toString());
            }
        }

        private ConfigFacade buildConfigFacade(Artifact artifact) {
            return sliceConfigService(artifact).orElse(ConfigService::instance)
                                     .map(org.pragmatica.aether.deployment.wiring.DeploymentConfigFacades::configServiceToFacade)
                                     .or(org.pragmatica.aether.deployment.wiring.DeploymentConfigFacades.NO_OP_CONFIG);
        }

        @SuppressWarnings("JBCT-EX-01")
        private List<ScheduledTaskManifestEntry> readScheduledTasksFromManifest(Artifact artifact, Slice slice) {
            var reactive = readReactiveBindingsFromManifest(artifact, slice);
            var result = new ArrayList<ScheduledTaskManifestEntry>();

            for (var entry : reactive) {
                if ("scheduled".equals(entry.category())) {
                    MethodName.methodName(entry.method())
                              .map(method -> new ScheduledTaskManifestEntry(entry.config(),
                                                                            method))
                              .option()
                              .onPresent(result::add);
                }
            }

            return result;
        }

        private Option<ScheduleConfig> resolveScheduleConfig(Artifact artifact, String configSection) {
            return sliceConfigService(artifact).orElse(ConfigService::instance)
                                     .flatMap(svc -> svc.config(configSection, ScheduleConfig.class)
                                                        .onFailure(cause -> log.warn("Slice {} schedule config binding failed for section {}: {}",
                                                                                     artifact,
                                                                                     configSection,
                                                                                     cause.message()))
                                                        .option());
        }

        private Promise<SliceNodeKey> publishStreamSubscriptions(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> doPublishStreamSubscriptions(artifact,
                                                                                    ls.slice()))
                                  .or(Promise.unitPromise())
                                  .map(_ -> sliceKey);
        }

        private Promise<Unit> doPublishStreamSubscriptions(Artifact artifact, Slice slice) {
            var entries = readStreamSubscriptionsFromManifest(artifact, slice);

            if (entries.isEmpty()) {
                return Promise.unitPromise();
            }

            var commands = entries.stream()
                                  .<KVCommand<AetherKey>> map(entry -> buildStreamSubscriptionPutCommand(artifact, entry))
                                  .toList();

            return applyWithRetry(commands).onSuccess(_ -> log.debug("Published {} stream subscriptions for {}",
                                                                     entries.size(),
                                                                     artifact))
                                 .onFailure(cause -> log.error("Failed to publish stream subscriptions for {}: {}",
                                                               artifact,
                                                               cause.message()));
        }

        private KVCommand<AetherKey> buildStreamSubscriptionPutCommand(Artifact artifact,
                                                                       StreamSubscriptionManifestEntry entry) {
            var streamName = entry.streamName();
            var key = StreamRegistrationKey.streamRegistrationKey(streamName,
                                                                  entry.configSection(),
                                                                  artifact,
                                                                  entry.methodName());
            var consumerGroup = artifact.base().asString() + "-" + entry.methodName().name();
            var value = StreamRegistrationValue.streamRegistrationValue(ctx.self(),
                                                                        consumerGroup,
                                                                        entry.batchMode(),
                                                                        entry.eventType());

            return new KVCommand.Put<>(key, value);
        }

        private Promise<SliceNodeKey> unpublishStreamSubscriptions(SliceNodeKey sliceKey) {
            var artifact = sliceKey.artifact();

            return findLoadedSlice(artifact).map(ls -> doUnpublishStreamSubscriptions(artifact,
                                                                                      ls.slice()))
                                  .or(Promise.unitPromise())
                                  .map(_ -> sliceKey);
        }

        private Promise<Unit> doUnpublishStreamSubscriptions(Artifact artifact, Slice slice) {
            var entries = readStreamSubscriptions(artifact,
                                                  slice,
                                                  (entry, cause) -> logUnresolvedOnRemoval(artifact, entry, cause),
                                                  entry -> {});

            if (entries.isEmpty()) {
                return Promise.unitPromise();
            }

            if (artifactHostedElsewhere(artifact)) {
                log.debug("Skipping stream-subscription unpublish for {} — still hosted on other nodes", artifact);

                return Promise.unitPromise();
            }

            var commands = entries.stream()
                                  .<KVCommand<AetherKey>> map(entry -> buildStreamSubscriptionRemoveCommand(artifact,
                                                                                                            entry))
                                  .toList();

            return applyWithRetry(commands).onSuccess(_ -> log.debug("Unpublished {} stream subscriptions for {}",
                                                                     entries.size(),
                                                                     artifact))
                                 .onFailure(cause -> log.error("Failed to unpublish stream subscriptions for {}: {}",
                                                               artifact,
                                                               cause.message()));
        }

        private KVCommand<AetherKey> buildStreamSubscriptionRemoveCommand(Artifact artifact,
                                                                          StreamSubscriptionManifestEntry entry) {
            var streamName = entry.streamName();
            var key = StreamRegistrationKey.streamRegistrationKey(streamName,
                                                                  entry.configSection(),
                                                                  artifact,
                                                                  entry.methodName());

            return new KVCommand.Remove<>(key);
        }

        private record StreamSubscriptionManifestEntry(String streamName,
                                                       String configSection,
                                                       MethodName methodName,
                                                       boolean batchMode,
                                                       String eventType) {}

        /// The registering read: a consumer that cannot be resolved here is one that will receive nothing, so it is raised
        /// (#1935). Only the publish path may use it; removal re-reads the same manifest for a slice that is going away.
        private List<StreamSubscriptionManifestEntry> readStreamSubscriptionsFromManifest(Artifact artifact,
                                                                                          Slice slice) {
            return readStreamSubscriptions(artifact,
                                           slice,
                                           (entry, cause) -> raiseConsumerNotRegistered(artifact, entry, cause),
                                           entry -> raiseConsumerRegisteredAgain(artifact, entry));
        }

        /// Removal of a consumer that never resolved has nothing to remove and nothing for an operator to do: raising
        /// "could NOT be registered" there would be a false CRITICAL on every deactivation of the slice.
        private void logUnresolvedOnRemoval(Artifact artifact, ReactiveManifestEntry entry, Cause cause) {
            ctx.clearUnregisteredConsumer(consumerSubject(artifact, entry));
            log.debug("Declarative stream consumer {}.{} on section [{}] was never resolved, nothing to unpublish: {}",
                      artifact,
                      entry.method(),
                      entry.config(),
                      cause.message());
        }

        @SuppressWarnings("JBCT-EX-01")
        private List<StreamSubscriptionManifestEntry> readStreamSubscriptions(Artifact artifact,
                                                                              Slice slice,
                                                                              java.util.function.BiConsumer<ReactiveManifestEntry, Cause> onUnresolved,
                                                                              java.util.function.Consumer<ReactiveManifestEntry> onResolved) {
            var reactive = readReactiveBindingsFromManifest(artifact, slice);
            var result = new ArrayList<StreamSubscriptionManifestEntry>();

            for (var entry : reactive) {
                if ("stream".equals(entry.category())) {
                    var batchMode = Boolean.parseBoolean(entry.getProperty("batch"));
                    var eventType = entry.getProperty("eventType");

                    resolveStreamName(artifact,
                                      entry.config()).flatMap(streamName -> MethodName.methodName(entry.method()).map(method -> new StreamSubscriptionManifestEntry(streamName,
                                                                                                                                                                    entry.config(),
                                                                                                                                                                    method,
                                                                                                                                                                    batchMode,
                                                                                                                                                                    eventType)))
                                     .onSuccess(_ -> onResolved.accept(entry))
                                     .onFailure(cause -> onUnresolved.accept(entry, cause))
                                     .option()
                                     .onPresent(result::add);
                }
            }

            return result;
        }

        /// Resolve the stream a `[streams.X]` consumer subscribes to.
        ///
        /// Takes the stream name from the section suffix (`[streams.orders]` → `orders`) — the same alias the
        /// stream resource factories' own section binder (#1549, `StreamConfigParser.parseStreamConfig`)
        /// assigns, so a consumer resolves to exactly the stream its publisher writes to. Nothing else of the
        /// section is read (since #1549 the record binder is NOT what provisions the stream); it no longer binds
        /// [StreamConfig] at all (#822, see below).
        ///
        /// This previously bound a dedicated `StreamNameConfig(String streamName)`, which required a
        /// `stream-name` key that no `resources.toml` carries (the stream's name comes from the config
        /// section, e.g. `[streams.orders]` → `orders`). Resolution therefore always failed and every
        /// declarative registration was silently dropped by the `.option()` below — a consumer that
        /// declared correctly still received nothing, with no diagnostic anywhere. Part of #488.
        ///
        /// #1040: the bound name is then qualified to the engine key, because the shared alias is only half
        /// the guarantee — the resource factories
        /// rewrite that name to the blueprint's declared address, and a subscriber left on the bare
        /// alias would register against a ring no publisher writes to. Both sides derive through
        /// [BlueprintStreamAddresses#engineKeyFor] against the same bindings map, so the property this
        /// method was written to hold — a consumer resolves to exactly the stream its publisher writes
        /// to — survives the change rather than being re-established by coincidence.
        /// #1935: a declared consumer that cannot be registered receives nothing, and the slice activates anyway,
        /// so the log line alone left an operator with a healthy-looking slice and a silent consumer. It is now also
        /// an operator warning (CRITICAL `stream-consumer-not-registered`) naming the slice, method, stream section
        /// and cause, raised on this node's event log; the aggregator throttles it per (code, subject).
        ///
        /// The slice still ACTIVATES: that is a choice. One unregistered consumer must not take down the slice's
        /// other entry points (routes, other consumers, scheduled tasks), the failure is per-entry and the cause is
        /// usually configuration the operator can correct without redeploying code, and failing activation would
        /// put the whole slice into the retry loop for a condition a retry cannot fix. The cost, accepted here, is a
        /// slice that reports healthy while a consumer is dead; the warning is what makes that visible. There is no
        /// slice-status field for an activated-with-caveat condition, so none is added.
        private void raiseConsumerNotRegistered(Artifact artifact, ReactiveManifestEntry entry, Cause cause) {
            ctx.markUnregisteredConsumer(consumerSubject(artifact, entry));
            OperatorWarnings.raise(log,
                                   ctx.operatorWarnings(),
                                   OperatorWarningCode.STREAM_CONSUMER_NOT_REGISTERED,
                                   consumerSubject(artifact, entry),
                                   "Declarative stream consumer {}.{} on section [{}] could NOT be registered, it will receive nothing: {}",
                                   artifact,
                                   entry.method(),
                                   entry.config(),
                                   cause.message());
        }

        private static String consumerSubject(Artifact artifact, ReactiveManifestEntry entry) {
            return artifact + "." + entry.method() + "[" + entry.config() + "]";
        }

        /// The resolved counterpart (#1935): raised only when `stream-consumer-not-registered` was raised for this same
        /// consumer and it now registers, so an operator who saw the CRITICAL also sees it end. A consumer that always
        /// registered, or one whose slice was removed in between, raises nothing.
        private void raiseConsumerRegisteredAgain(Artifact artifact, ReactiveManifestEntry entry) {
            var subject = consumerSubject(artifact, entry);

            if (ctx.clearUnregisteredConsumer(subject)) {
                OperatorWarnings.raise(log,
                                       ctx.operatorWarnings(),
                                       OperatorWarningCode.STREAM_CONSUMER_REGISTERED_AGAIN,
                                       subject,
                                       "Declarative stream consumer {}.{} on section [{}] is registered again",
                                       artifact,
                                       entry.method(),
                                       entry.config());
            }
        }

        /// The consumer needs only the stream's NAME, which is the section's last segment: `StreamConfigParser`
        /// accepts no `name` key, so the name never came from the section's contents. It used to bind the whole
        /// `StreamConfig` through the generic record binder just to read `name` back, which refuses a documented
        /// section (`retention = "time"` is a scalar where `StreamConfig.retention` is a record) and had no business
        /// interpreting the stream's other keys; that is the parser's job (#822). The section must still exist: a
        /// consumer on a section nobody declared is not registered.
        private Result<String> resolveStreamName(Artifact artifact, String configSection) {
            return sliceConfigService(artifact).orElse(ConfigService::instance)
                                     .toResult(Causes.cause("ConfigService not available for stream name resolution"))
                                     .flatMap(svc -> requireSection(svc, configSection))
                                     .flatMap(_ -> streamNameOf(configSection))
                                     .flatMap(alias -> BlueprintStreamAddresses.engineKeyFor(ctx.kvStore(),
                                                                                             artifact,
                                                                                             alias));
        }

        private static Result<ConfigService> requireSection(ConfigService svc, String configSection) {
            return svc.hasSection(configSection)
                   ? Result.success(svc)
                   : ConfigError.sectionNotFound(configSection).result();
        }

        private static Result<String> streamNameOf(String configSection) {
            var lastDot = configSection.lastIndexOf('.');

            return lastDot < 0 || lastDot == configSection.length() - 1
                   ? Causes.cause("Stream section '" + configSection + "' has no stream name segment").result()
                   : Result.success(configSection.substring(lastDot + 1));
        }

        private void handleFailed(SliceNodeKey sliceKey) {
            log.warn("Slice {} entered FAILED state", sliceKey.artifact());
        }

        private void handleUnloading(SliceNodeKey sliceKey) {
            transitionTo(sliceKey, SliceState.UNLOADING).flatMap(this::unpublishTopicSubscriptions)
                        .flatMap(this::unpublishStreamSubscriptions)
                        .flatMap(key -> releaseStreamReferences(key).map(_ -> key))
                        .flatMap(this::unpublishScheduledTasks)
                        .flatMap(this::unpublishHttpRoutes)
                        .withSuccess(this::unregisterSliceFromInvocation)
                        .flatMap(this::unloadSliceWithTimeout)
                        .flatMap(this::deleteSliceNodeKey)
                        .withSuccess(this::removeFromDeployments)
                        .withFailure(cause -> handleUnloadFailure(sliceKey, cause));
        }

        private Promise<SliceNodeKey> unloadSliceWithTimeout(SliceNodeKey sliceKey) {
            return ctx.configuration()
                      .timeoutFor(SliceState.UNLOADING)
                      .async()
                      .flatMap(timeout -> ctx.sliceStore()
                                             .unloadSlice(sliceKey.artifact())
                                             .timeout(timeout))
                      .map(_ -> sliceKey);
        }

        private void handleUnloadFailure(SliceNodeKey sliceKey, Cause cause) {
            log.error("Failed to unload {}: {}", sliceKey.artifact(), cause.message());
            deleteSliceNodeKey(sliceKey).onSuccess(this::removeFromDeployments)
                              .onFailure(deleteCause -> log.error("Failed to delete slice-node-key {} after unload failure: {}",
                                                                  sliceKey,
                                                                  deleteCause.message()));
        }

        private Promise<SliceNodeKey> deleteSliceNodeKey(SliceNodeKey sliceKey) {
            var nodeArtifactKey = NodeArtifactKey.nodeArtifactKey(ctx.self(), sliceKey.artifact());
            KVCommand<AetherKey> removeArtifact = new KVCommand.Remove<>(nodeArtifactKey);

            return applyWithRetry(List.of(removeArtifact)).map(_ -> sliceKey)
                                 .onSuccess(_ -> log.debug("Deleted node-artifact-key {} from KV-Store", nodeArtifactKey));
        }

        private Promise<SliceNodeKey> transitionTo(SliceNodeKey sliceKey, SliceState newState) {
            return updateSliceState(sliceKey, SliceNodeValue.sliceNodeValue(newState));
        }

        // ── Stream reference counting (event-stream-namespaces §8.5) ──────────────────────────
        // Per-instance refcount accounting tied to slice ACTIVE state. ACQUIRE is consensus-batched
        // onto the same SliceNodeValue ACTIVE put so the refcount mutation is consensus-ordered
        // relative to the slice-state mutation. RELEASE rides the deactivate / unload / force-cleanup
        // exit paths. Address resolution goes through the per-blueprint BlueprintStreamBindings written
        // by BlueprintService at deploy time. Command construction reuses Stage-1's
        // KvBackedStreamRegistry acquire/release command builders (NOT the Promise-returning
        // acquireReference/releaseReference wrappers, which would split the consensus round and break
        // the §8.5 atomic-batch invariant).
        /// Spec §8.5: piggyback per-stream refcount increments on the same consensus round as the
        /// SliceNodeValue ACTIVE put. N active replicas ⇒ N refs (per-instance accounting).
        private Promise<SliceNodeKey> transitionToActiveWithStreamRefs(SliceNodeKey sliceKey) {
            var refCommands = buildStreamRefCommands(sliceKey, RefcountAction.ACQUIRE);

            return updateSliceStateWithExtraCommands(sliceKey,
                                                     SliceNodeValue.sliceNodeValue(SliceState.ACTIVE),
                                                     refCommands);
        }

        /// Mirror of [#transitionToActiveWithStreamRefs] for transitions OUT of ACTIVE. Removes the
        /// per-stream holder keys this slice instance had been holding (#1978). Best-effort: a release failure is logged but does not abort
        /// the deactivate/unload chain (the slice is already leaving ACTIVE).
        private Promise<Unit> releaseStreamReferences(SliceNodeKey sliceKey) {
            var commands = buildStreamRefCommands(sliceKey, RefcountAction.RELEASE);

            if (commands.isEmpty()) {
                return Promise.unitPromise();
            }

            return applyWithRetry(commands).onSuccess(_ -> log.debug("Released {} stream refs for {}",
                                                                     commands.size(),
                                                                     sliceKey.artifact()))
                                 .onFailure(cause -> log.warn("Failed to release stream refs for {}: {}",
                                                              sliceKey.artifact(),
                                                              cause.message()));
        }

        private static final long SLICE_HOLDER_ATTEMPT = 0L;

        private enum RefcountAction {
            ACQUIRE,
            RELEASE
        }

        private List<KVCommand<AetherKey>> buildStreamRefCommands(SliceNodeKey sliceKey, RefcountAction action) {
            var loaded = findLoadedSlice(sliceKey.artifact());

            if (loaded.isEmpty()) {
                return List.of();
            }

            var declarations = readStreamRoleDeclarationsFromManifest(sliceKey.artifact(),
                                                                      loaded.unwrap().slice());

            if (declarations.isEmpty()) {
                return List.of();
            }

            var bindings = lookupStreamBindings(sliceKey);

            if (bindings.isEmpty()) {
                return List.of();
            }

            var registry = streamRegistry();
            var commands = new ArrayList<KVCommand<AetherKey>>();

            for (var declaration : declarations) {
                bindings.flatMap(b -> b.addressFor(declaration.alias()))
                        .onPresent(address -> appendRefCommands(registry, commands, sliceKey, address, action));
            }

            return List.copyOf(commands);
        }

        /// One reference per (stream, this node, this artifact): the slice's own holder key (#1978, I-36). Attempt 0, because a node
        /// has one instance of an artifact at a time; acquire and release of the same instance name the same key. The release carries
        /// the value the key holds now as its witness, so a release still in flight (retried by [#applyWithRetry]) when the next
        /// instance acquires again is refused instead of removing the new instance's reference.
        private void appendRefCommands(KvBackedStreamRegistry registry,
                                       List<KVCommand<AetherKey>> sink,
                                       SliceNodeKey sliceKey,
                                       ResourceAddress address,
                                       RefcountAction action) {
            switch (action) {
                case ACQUIRE -> sink.addAll(registry.acquireCommands(blueprintTemplate(address),
                                                                     ctx.self(),
                                                                     sliceKey.artifact(),
                                                                     SLICE_HOLDER_ATTEMPT,
                                                                     ctx.nowMs()));
                case RELEASE -> sink.add(KvBackedStreamRegistry.releaseCommand(ctx.kvStore(),
                                                                               address,
                                                                               ctx.self(),
                                                                               sliceKey.artifact(),
                                                                               SLICE_HOLDER_ATTEMPT));
            }
        }

        private StreamRegistryEntry blueprintTemplate(ResourceAddress address) {
            return StreamRegistryEntry.blueprint(address,
                                                 RetentionPolicy.retentionPolicy(),
                                                 Instant.ofEpochMilli(ctx.nowMs()));
        }

        private KvBackedStreamRegistry streamRegistry() {
            return KvBackedStreamRegistry.kvBackedStreamRegistry(ctx.cluster(), ctx.kvStore());
        }

        private Option<BlueprintStreamBindingsValue> lookupStreamBindings(SliceNodeKey sliceKey) {
            return lookupOwningBlueprintId(sliceKey).flatMap(this::lookupBindingsFor);
        }

        private Option<BlueprintStreamBindingsValue> lookupBindingsFor(BlueprintId blueprintId) {
            return ctx.kvStore()
                      .get(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(blueprintId))
                      .filter(BlueprintStreamBindingsValue.class::isInstance)
                      .map(BlueprintStreamBindingsValue.class::cast);
        }

        private Option<BlueprintId> lookupOwningBlueprintId(SliceNodeKey sliceKey) {
            return ctx.kvStore()
                      .get(SliceTargetKey.sliceTargetKey(sliceKey.artifact().base()))
                      .filter(SliceTargetValue.class::isInstance)
                      .map(SliceTargetValue.class::cast)
                      .flatMap(SliceTargetValue::owningBlueprint);
        }

        /// Per-slice (alias, role) pair extracted from the slice manifest. The `role` field is
        /// retained even though refcount accounting (§8.1) treats producer and consumer references
        /// uniformly.
        private record StreamRoleDeclaration(String alias, @SuppressWarnings("unused") String role) {}

        @SuppressWarnings("JBCT-EX-01")
        private List<StreamRoleDeclaration> readStreamRoleDeclarationsFromManifest(Artifact artifact, Slice slice) {
            var result = new ArrayList<StreamRoleDeclaration>();
            var classLoader = slice.getClass().getClassLoader();

            for (var iface : slice.getClass().getInterfaces()) {
                if (iface == Slice.class) {
                    continue;
                }

                appendStreamRoleDeclarations(artifact,
                                             classLoader,
                                             "META-INF/slice/" + iface.getSimpleName() + ".manifest",
                                             result);
            }

            return result;
        }

        @SuppressWarnings("JBCT-EX-01")
        private void appendStreamRoleDeclarations(Artifact artifact,
                                                  ClassLoader classLoader,
                                                  String manifestPath,
                                                  List<StreamRoleDeclaration> sink) {
            try (var is = classLoader.getResourceAsStream(manifestPath)) {
                if (is == null) {
                    return;
                }

                var props = new Properties();

                props.load(is);
                appendRoleEntries(props, "stream.publisher.", "stream.publishers.count", "producer", sink);
                appendRoleEntries(props, "stream.access.", "stream.access.count", "consumer", sink);
            } catch (Exception e) {
                log.warn("Could not read stream role declarations from manifest {} of {}: {}",
                         manifestPath,
                         artifact,
                         e.toString());
            }
        }

        private static void appendRoleEntries(Properties props,
                                              String prefix,
                                              String countKey,
                                              String defaultRole,
                                              List<StreamRoleDeclaration> sink) {
            var count = parseManifestCount(props.getProperty(countKey));

            for (int i = 0; i < count; i++) {
                var configSection = props.getProperty(prefix + i + ".config");

                if (configSection == null || configSection.isEmpty()) {
                    continue;
                }

                var alias = aliasOf(configSection);

                if (alias.isEmpty()) {
                    continue;
                }

                sink.add(new StreamRoleDeclaration(alias, props.getProperty(prefix + i + ".role", defaultRole)));
            }
        }

        private static int parseManifestCount(String raw) {
            if (Option.option(raw).map(String::isEmpty).or(true)) {
                return 0;
            }

            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException _) {
                return 0;
            }
        }

        private static String aliasOf(String configSection) {
            var prefix = "streams.";

            return configSection.startsWith(prefix)
                   ? configSection.substring(prefix.length())
                   : "";
        }

        /// Variant of [#updateSliceState] that batches `extraCommands` (the stream-ref
        /// mutations) into the same `cluster().apply(...)` round as the SliceNodeValue put, so the
        /// refcount mutation is consensus-ordered with the slice-state mutation (spec §8.5).
        Promise<SliceNodeKey> updateSliceStateWithExtraCommands(SliceNodeKey sliceKey,
                                                                SliceNodeValue value,
                                                                List<KVCommand<AetherKey>> extraCommands) {
            return writeState(stateWrite(sliceKey, value, extraCommands));
        }

        /// #930 — every caller states the permanence of an unrecognised cause. The value written
        /// here carries a `fatal` flag across consensus to the cluster leader, which branches a
        /// blueprint rollback on it, so the disposition is an input to this operation rather than
        /// something read off the cause's Java type on arrival.
        private Promise<SliceNodeKey> transitionToFailed(SliceNodeKey sliceKey,
                                                         Cause cause,
                                                         Unrecognised unrecognised) {
            return transitionToFailedWithRetry(failedWrite(sliceKey, cause, unrecognised), 0);
        }

        /// #4333: every round of [#transitionToFailedWithRetry] writes this one submission. The value comes from the original
        /// cause alone, so a round is a repeat of the same decision, not a new one: a round that finds the write already
        /// committed must not put FAILED over what the leader wrote since.
        StateWrite failedWrite(SliceNodeKey sliceKey, Cause cause, Unrecognised unrecognised) {
            return stateWrite(sliceKey, SliceNodeValue.failedSliceNodeValue(cause, unrecognised), List.of());
        }

        Promise<SliceNodeKey> transitionToFailedWithRetry(StateWrite write, int attempt) {
            return writeState(write).onFailure(writeCause -> handleFailedTransitionRetry(write, writeCause, attempt));
        }

        /// A refused submission is never repeated, because it is refused every time (#4334); the row decides what follows it
        /// ([#settleRefusedFailed]). Any other failure repeats the same submission.
        void handleFailedTransitionRetry(StateWrite write, Cause writeCause, int attempt) {
            if (writeCause instanceof SubmissionRefusal refusal) {
                log.warn("FAILED state for {} was refused: {}",
                         write.sliceKey().artifact(),
                         writeCause.message());
                lookAgainLater(write, refusal, attempt);
            } else if (attempt < MAX_TRANSITION_RETRIES) {
                log.warn("Failed to write FAILED state for {} (attempt {}/{}), retrying in {}ms: {}",
                         write.sliceKey().artifact(),
                         attempt + 1,
                         MAX_TRANSITION_RETRIES,
                         ctx.transitionRetryDelay().millis(),
                         writeCause.message());
                ctx.lifetime()
                   .schedule(_ -> transitionToFailedWithRetry(write, attempt + 1),
                             ctx.transitionRetryDelay());
            } else {
                reportFailedNotWritten(write);
            }
        }

        /// Every look follows a full delay, the first one too: a clock behind the refusing stamp gets time to pass it, and a worker's mirror gets
        /// time to receive the refusing write. Looks and new submissions share the bound of the rounds.
        private void lookAgainLater(StateWrite write, SubmissionRefusal refusal, int attempt) {
            if (attempt < MAX_TRANSITION_RETRIES) {
                ctx.lifetime()
                   .schedule(_ -> settleRefusedFailed(write, refusal, attempt + 1),
                             ctx.transitionRetryDelay());
            } else {
                reportFailedNotWritten(write);
            }
        }

        /// One look at the row after a refused FAILED (#4334). It counts only from a store that is exact at the refusal's revision or past it:
        /// an earlier one may not show the LOAD or UNLOAD that refused the write, and FAILED would then lie over it. Revision, exactness and row
        /// come from one read. The attempt number is read after the row: this node counts an attempt before it writes a state of it.
        private void settleRefusedFailed(StateWrite write, SubmissionRefusal refusal, int attempt) {
            var seen = ownRow(write.sliceKey());

            if (!seen.exact() || seen.revision() < refusal.revision()) {
                lookAgainLater(write, refusal, attempt);
            } else if (rowState(seen).filter(Active::isOverwrittenByFailed).isPresent() && ctx.startedAttempt(write.sliceKey()) == write.sliceAttempt()) {
                transitionToFailedWithRetry(write.submittedAnew(), attempt);
            } else {
                log.info("FAILED state for {} is not written again: the row is {} and a newer decision stands",
                         write.sliceKey().artifact(),
                         describeRow(seen));
            }
        }

        private KVStore.RevisionedSnapshot<AetherKey, AetherValue> ownRow(SliceNodeKey sliceKey) {
            return ctx.kvStore()
                      .snapshotWithRevision(NodeArtifactKey.nodeArtifactKey(ctx.self(),
                                                                            sliceKey.artifact())::equals);
        }

        private static Option<SliceState> rowState(KVStore.RevisionedSnapshot<AetherKey, AetherValue> seen) {
            return Option.from(seen.entries()
                                   .values()
                                   .stream()
                                   .filter(NodeArtifactValue.class::isInstance)
                                   .map(NodeArtifactValue.class::cast)
                                   .map(NodeArtifactValue::state)
                                   .findFirst());
        }

        private static String describeRow(KVStore.RevisionedSnapshot<AetherKey, AetherValue> seen) {
            return rowState(seen).map(SliceState::name)
                           .or("absent");
        }

        /// The states this node writes itself while it carries out an attempt. A command of the leader stands, FAILED is already there, and an
        /// UNKNOWN state may be a command this node cannot name.
        private static boolean isOverwrittenByFailed(SliceState state) {
            return switch (state) {
                case LOADING, LOADED, ACTIVATING, ROUTING, ACTIVE, DEACTIVATING, UNLOADING -> true;
                case LOAD, ACTIVATE, DEACTIVATE, UNLOAD, FAILED, UNKNOWN -> false;
            };
        }

        private static boolean isLeaderCommand(SliceState state) {
            return switch (state) {
                case LOAD, ACTIVATE, DEACTIVATE, UNLOAD -> true;
                case LOADING, LOADED, ACTIVATING, ROUTING, ACTIVE, DEACTIVATING, UNLOADING, FAILED, UNKNOWN -> false;
            };
        }

        private void reportFailedNotWritten(StateWrite write) {
            log.error("CRITICAL: Failed to write FAILED state for {} after {} attempts. Slice stuck in transitional state. Row state: {}",
                      write.sliceKey().artifact(),
                      MAX_TRANSITION_RETRIES,
                      describeRow(ownRow(write.sliceKey())));
        }

        private void removeFromDeployments(SliceNodeKey sliceKey) {
            deployments.remove(sliceKey);
        }

        private Promise<SliceNodeKey> updateSliceState(SliceNodeKey sliceKey, SliceNodeValue value) {
            return writeState(stateWrite(sliceKey, value, List.of()));
        }

        /// One slice-state write and the submission every attempt of it repeats (#4333). `sliceAttempt` is the attempt of the slice this node was
        /// at when it decided the write ([NodeDeploymentContext#startedAttempt]).
        record StateWrite(SliceNodeKey sliceKey,
                          SliceState state,
                          long sliceAttempt,
                          CorrelationId submissionId,
                          List<KVCommand<AetherKey>> commands) {
            static StateWrite stateWrite(SliceNodeKey sliceKey,
                                         SliceState state,
                                         long sliceAttempt,
                                         List<KVCommand<AetherKey>> commands) {
                return new StateWrite(sliceKey,
                                      state,
                                      sliceAttempt,
                                      CorrelationId.randomCorrelationId(),
                                      List.copyOf(commands));
            }

            /// The same write as a new decision: a new id, and with it a new stamp (#4334).
            StateWrite submittedAnew() {
                return stateWrite(sliceKey, state, sliceAttempt, commands);
            }
        }

        /// Built once per write, before its first attempt: the value carries the clock for a transitional state and the
        /// loaded slice's endpoints for ACTIVE, so building it per attempt would make each retry another submission.
        private StateWrite stateWrite(SliceNodeKey sliceKey,
                                      SliceNodeValue value,
                                      List<KVCommand<AetherKey>> extraCommands) {
            var commands = new ArrayList<KVCommand<AetherKey>>();

            commands.add(new KVCommand.Put<>(NodeArtifactKey.nodeArtifactKey(ctx.self(), sliceKey.artifact()),
                                             nodeArtifactValueFor(sliceKey.artifact(), value)));
            commands.addAll(extraCommands);

            return StateWrite.stateWrite(sliceKey, value.state(), ctx.startedAttempt(sliceKey), commands);
        }

        private Promise<SliceNodeKey> writeState(StateWrite write) {
            return attemptStateWrite(write, 0).map(_ -> write.sliceKey())
                                    .onSuccess(_ -> log.debug("State write succeeded: {} -> {}",
                                                              write.sliceKey().artifact(),
                                                              write.state()));
        }

        private Promise<Unit> attemptStateWrite(StateWrite write, int attempt) {
            log.debug("State write: {} -> {} (attempt {}, {} commands)",
                      write.sliceKey(),
                      write.state(),
                      attempt,
                      write.commands().size());

            return retriedUnlessSettled(submitStateWrite(write, attempt).timeout(CONSENSUS_OPERATION_TIMEOUT)
                                                        .mapToUnit(),
                                        () -> retryStateWrite(write, attempt));
        }

        private Promise<Unit> retryStateWrite(StateWrite write, int attempt) {
            if (attempt >= CONSENSUS_MAX_RETRIES) {
                log.warn("Consensus operation failed after {} retries for {} -> {}",
                         CONSENSUS_MAX_RETRIES,
                         write.sliceKey().artifact(),
                         write.state());

                return Causes.cause("Consensus operation timed out after " + CONSENSUS_MAX_RETRIES + " retries").promise();
            }

            return attemptStateWrite(write, attempt + 1);
        }

        /// The one submission point of this node's own slice-state writes. [ActivationWriteFault] is a TEST-ONLY fault,
        /// inert unless a test arms it (#1117 tracer): an armed submission is never handed to consensus and the promise
        /// never resolves, which is what an unanswered submission looks like to the caller's timeout and retry.
        private <R> Promise<List<R>> submitStateWrite(StateWrite write, int attempt) {
            if (ActivationWriteFault.leavesUnanswered(ctx.self(),
                                                      write.sliceKey().artifact(),
                                                      write.state(),
                                                      attempt)) {
                return Promise.promise();
            }

            return ctx.cluster()
                      .apply(write.submissionId(),
                             write.commands());
        }

        /// One submission, attempted up to `1 + CONSENSUS_MAX_RETRIES` times (#4333): every attempt carries the same submission
        /// id and the same commands, so an attempt that timed out and commits late cannot overwrite a later write.
        Promise<Unit> applyWithRetry(List<KVCommand<AetherKey>> commands) {
            return attemptApply(CorrelationId.randomCorrelationId(), List.copyOf(commands), 0);
        }

        private Promise<Unit> attemptApply(CorrelationId submissionId,
                                           List<KVCommand<AetherKey>> commands,
                                           int attempt) {
            return retriedUnlessSettled(ctx.cluster()
                                           .apply(submissionId, commands)
                                           .timeout(CONSENSUS_OPERATION_TIMEOUT)
                                           .mapToUnit(),
                                        () -> retryApply(submissionId, commands, attempt));
        }

        /// `attempt`'s own outcome, or the `retry` when it failed and a retry can change that. Three failures end the loop:
        /// a cause that confirms the submission was applied is success (#4333; the results are not used here); a write
        /// the lifetime's gate refused after the stop ([WriteRefused]) is the outcome itself, because the lifetime never
        /// restarts; and so is a [SubmissionRefusal] (#4334), because the same submission is refused every time. An unknown
        /// outcome is retried.
        private static Promise<Unit> retriedUnlessSettled(Promise<Unit> attempt, Supplier<Promise<Unit>> retry) {
            return attempt.fold(result -> result.fold(cause -> afterFailure(cause, attempt, retry), _ -> attempt));
        }

        private static Promise<Unit> afterFailure(Cause cause, Promise<Unit> attempt, Supplier<Promise<Unit>> retry) {
            if (ConsensusError.confirmsApplied(cause)) {
                return Promise.unitPromise();
            }

            return cause instanceof WriteRefused || cause instanceof SubmissionRefusal
                   ? refusedForGood(cause, attempt)
                   : retry.get();
        }

        private static <T> Promise<T> refusedForGood(Cause cause, Promise<T> attempt) {
            log.debug("Consensus write refused, not retried: {}", cause.message());

            return attempt;
        }

        private Promise<Unit> retryApply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands, int attempt) {
            if (attempt >= CONSENSUS_MAX_RETRIES) {
                log.warn("Consensus batch failed after {} retries ({} commands)", CONSENSUS_MAX_RETRIES, commands.size());

                return Causes.cause("Consensus batch timed out after " + CONSENSUS_MAX_RETRIES + " retries").promise();
            }

            log.debug("Retrying consensus batch ({} commands, attempt {}/{})",
                      commands.size(),
                      attempt + 1,
                      CONSENSUS_MAX_RETRIES);

            return attemptApply(submissionId, commands, attempt + 1);
        }

        private void logError(Fn1<Cause, SliceNodeKey> errorTemplate, SliceNodeKey sliceKey, Cause cause) {
            log.error(errorTemplate.apply(sliceKey).message() + ": {}",
                      cause.message());
        }

        /// #1452: deliberately writes NO transition. It runs on `QuorumDisappeared`, when
        /// `RabiaEngine.validateSubmission` rejects every `apply` with `QuorumPaused` / `NodeInactive`, so
        /// a write here could not commit. The committed ACTIVE therefore means "ACTIVE at this node's last
        /// committed write" for the length of the outage, and the suspension is bounded by the quorum
        /// return: [#reactivateSuspendedSlices] either restores the bridge, making the claim true again,
        /// or reaches [#handleReactivationFailure], which writes FAILED.
        public List<SuspendedSlice> suspendSlices() {
            log.warn("Suspending {} slices due to quorum loss (keeping loaded in memory)", deployments.size());
            var suspended = new ArrayList<SuspendedSlice>();

            for (var entry : deployments.entrySet()) {
                var sliceKey = entry.getKey();
                var deployment = entry.getValue();

                if (deployment.state() == SliceState.ACTIVE) {
                    log.debug("Suspending active slice {}", sliceKey.artifact());
                    suspendSlice(sliceKey);
                    suspended.add(SuspendedSlice.suspendedSlice(sliceKey, deployment));
                } else {
                    log.debug("Slice {} in state {} - not suspending", sliceKey.artifact(), deployment.state());
                }
            }

            log.debug("Suspended {} active slices, ready for reactivation", suspended.size());

            return suspended;
        }

        private void suspendSlice(SliceNodeKey sliceKey) {
            ctx.httpRoutePublisher().onPresent(publisher -> unpublishRoutesForSuspension(publisher, sliceKey));
            unregisterSliceFromInvocation(sliceKey);
        }

        private void unpublishRoutesForSuspension(HttpRoutePublisher publisher, SliceNodeKey sliceKey) {
            publisher.unpublishRoutes(sliceKey.artifact());
            log.debug("Unpublished HTTP routes for suspended slice {}", sliceKey.artifact());
        }

        @Contract
        public void reactivateSuspendedSlices(List<SuspendedSlice> suspended) {
            if (suspended.isEmpty()) {
                log.debug("No suspended slices to reactivate");

                return;
            }

            log.info("Reactivating {} suspended slices after quorum restored", suspended.size());
            for (var suspendedSlice : suspended) {
                reactivateSingleSuspendedSlice(suspendedSlice);
            }
        }

        private void reactivateSingleSuspendedSlice(SuspendedSlice suspendedSlice) {
            var sliceKey = suspendedSlice.key();
            var deployment = suspendedSlice.deployment();

            deployments.put(sliceKey, deployment);
            ctx.startAttempt(sliceKey);
            var loadedSlice = findLoadedSlice(sliceKey.artifact());

            if (loadedSlice.isEmpty()) {
                handleReactivationFailure(sliceKey,
                                          SLICE_NOT_FOUND_FOR_REACTIVATION.apply(sliceKey.artifact().asString()));

                return;
            }

            log.debug("Reactivating suspended slice {}", sliceKey.artifact());
            registerSliceForInvocation(sliceKey).flatMap(this::publishRoutesIfPresent)
                                      .flatMap(key -> publishEndpoints(key).map(_ -> key))
                                      .flatMap(this::publishTopicSubscriptions)
                                      .flatMap(this::publishScheduledTasks)
                                      .flatMap(this::registerAndNotifyConfig)
                                      .onSuccess(_ -> log.debug("Reactivated slice {}",
                                                                sliceKey.artifact()))
                                      .onFailure(cause -> handleReactivationFailure(sliceKey, cause));
        }

        /// #1660 / #1452: a failed reactivation leaves this node NOT hosting a slice the cluster KV still
        /// lists ACTIVE here — the suspension wrote nothing (it cannot, see [#suspendSlices]), so the
        /// committed `NodeArtifactKey` is the last ACTIVE this node wrote. Unregistering locally and
        /// forgetting the deployment, as this did before, left that claim standing: no reconcile saw a
        /// missing instance, nothing redeployed, and every reader of committed placement kept routing to
        /// a node with no bridge.
        ///
        /// Quorum is back (reactivation runs from `Active.onEntry`), so the true state is WRITTEN: FAILED,
        /// never fatal. The leader's `handleSliceFailure` then issues the unload and its transient-retry
        /// path re-drives the instance, and the committed FAILED put is what `ClusterEventAggregator`
        /// surfaces as a WARNING `DeploymentFailed` event — one per committed transition. Never fatal,
        /// whatever the cause's type: a slice that was ACTIVE before the quorum flap says nothing about
        /// whether the artifact can deploy, and a fatal flag would let the leader condemn the artifact.
        ///
        /// The deployment stays in the map until the leader's unload removes it. If quorum goes again
        /// before the FAILED write commits, the next [#suspendSlices] still finds it ACTIVE and the next
        /// quorum return re-drives the reactivation, rather than the node silently forgetting the slice.
        @Contract
        private void handleReactivationFailure(SliceNodeKey sliceKey, Cause cause) {
            log.error("Failed to reactivate slice {}: {} — recording FAILED so the cluster redeploys it",
                      sliceKey.artifact(),
                      cause.message());
            unregisterSliceFromInvocation(sliceKey);
            transitionToFailed(sliceKey,
                               REACTIVATION_FAILED.apply(cause.clientMessage()),
                               Unrecognised.RETRY);
            unpublishTopicSubscriptions(sliceKey).flatMap(this::unpublishScheduledTasks)
                                       .flatMap(this::unpublishHttpRoutes);
        }

        @Contract
        public void deactivateAllSlices() {
            log.warn("Deactivating all {} slices due to quorum loss", deployments.size());
            for (var entry : deployments.entrySet()) {
                var sliceKey = entry.getKey();
                var deployment = entry.getValue();

                if (deployment.state() == SliceState.ACTIVE) {
                    forceCleanupSlice(sliceKey);
                }
            }

            deployments.clear();
        }
    }

    record Leaving(NodeDeploymentContext ctx, DrainReason reason, List<SuspendedSlice> suspendedAtEntry) implements NodeDeploymentState {
        @Override
        public void onEntry() {
            LOG.info("Node {} entering Leaving state (reason={}); suspending {} slices",
                     ctx.self().id(),
                     reason,
                     suspendedAtEntry.size());
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<NodeDeploymentState, ClusterFsmEvent> tx) {
            switch (event) {
                case Shutdown _ -> tx.transitionTo(ctx.stopped());
                default -> tx.ignore();
            }
        }
    }
}
