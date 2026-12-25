// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.config.ConfigNotificationManager;
import org.pragmatica.aether.deployment.node.machine.LegCommand;
import org.pragmatica.aether.deployment.node.machine.LocalOutcome;
import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.deployment.node.machine.NodeFsmEffect;
import org.pragmatica.aether.http.HttpRoutePublisher;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.slice.ConfigFacade;
import org.pragmatica.aether.slice.DefaultSliceBridge;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.SliceLoadingFailure.Intermittent.SliceNotInStore;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Executes each `LocalStep` of the node FSM against the real slice runtime (phase-3 design 4.3 step map): the slice store, the invocation
/// bridge, the HTTP route publisher and the config-update notifier. It runs a step and says how it ended; it decides nothing.
///
/// | Step | Collaborator | Outcome |
/// |---|---|---|
/// | `LOAD`, `ACTIVATE` | `SliceStore.loadSlice` / `activateSlice` | `Done`, or `Failed(cause)` with the store's own cause |
/// | `REGISTER_BRIDGE` | the invocation bridge | `Done`; a slice absent from the store is `Failed(SliceNotInStore)` |
/// | `BUILD_LEGS` | the copied builders (`SliceLegBuilders`) | `Done(legs)`; an invalid schedule string fails the step |
/// | `REGISTER_CONFIG` | `ConfigNotificationManager` | `Done` |
/// | `PUBLISH_ROUTES` | `HttpRoutePublisher.publishRoutes`, after the artifact's pending `SUSPEND` removal settles (bounded) | `Done`; a failure fails the chain |
/// | `DESCRIBE_ACTIVE` | the slice's methods; the stream-ref ACQUIRE builder | `Done(methods, ACQUIRE commands)` |
/// | `PREPARE_TEARDOWN` | the copied teardown builders (`SliceLegBuilders.teardown`) | `Done(removes and releases)`; builds, severs nothing |
/// | `UNPUBLISH` | routes, bridge, config registration | `Done`, always (best effort) |
/// | `DEACTIVATE` | `SliceStore.deactivateSlice` | `Done`, or `Failed(cause)` with the store's own cause |
/// | `UNLOAD` | `SliceStore.unloadSlice` | `Done`, or `Failed(cause)` with the store's own cause |
/// | `SUSPEND` | routes, bridge | `Done`, always (a quorum loss writes nothing) |
/// | `EVICT` | `SliceStore.unloadSlice` for an entry that is not a loaded slice | `Done`, always |
/// | `FORCED_CLEANUP` | the node-scoped legs through the cluster, routes, bridge, config, `deactivateSlice`, `unloadSlice` | `Done`, or the first `Failed` of the deactivation and the unload |
/// | `NOTIFY_CONFIG` | `ConfigNotificationManager.notifyChange` | `Done`; carries no artifact, a key |
///
/// **Every step is wired.** The switch over `LocalStep` is exhaustive, so a step added to the enum is a compile error here and not a step that
/// fails at run time. A step handed no artifact (or `NOTIFY_CONFIG` handed no key) fails loudly rather than being skipped.
///
/// **`UNLOAD` and the store.** `SliceStore.unloadSlice` takes the entry out of its map, then releases the config watches, stops the slice and
/// cleans up (unregister, close the class loader) whatever the earlier steps did, and returns the first failure (#3933). So an unload that
/// fails (a failed or timed-out `stop()`, a failed release) leaves neither a registered slice nor an open class loader, and never a slice the
/// store still lists. That is what makes the node FSM's "not loaded" after any UNLOAD true of the store (pinned by `SliceStoreTest` and
/// `SliceStoreUnloadFailureTest`).
///
/// **`EVICT` and the store.** `SliceStore.loadSlice` removes its own entry when the load fails (`SliceStore.java:254`), but the removal is a
/// promise callback and may trail the FSM's `EVICT` by a moment, so a failed entry can still be there when `EVICT` arrives. `unloadSlice`
/// drops such an entry and reports nothing to unload; applied to a loaded slice it would unload it, so `EVICT` leaves a loaded slice alone.
public final class SliceRuntimeAdapter implements LocalOpExecutor.StepRunner {
    private static final Logger log = LoggerFactory.getLogger(SliceRuntimeAdapter.class);

    /// A step handed no artifact: the node FSM never builds such an op, so this names a wiring defect, not a condition to handle.
    private record NeedsArtifact(LocalStep step, String message) implements Cause {
        static final Fn1<NeedsArtifact, LocalStep> FACTORY = Causes.forOneValue("local step %s needs an artifact",
                                                                                NeedsArtifact::new);
    }

    private static final Cause NO_CONFIG_KEY = Causes.cause("local step NOTIFY_CONFIG carries no config key");

    /// What the adapter drives.
    public record Collaborators(NodeId self,
                                SliceStore sliceStore,
                                InvocationHandler invocationHandler,
                                SliceCodec nodeCodec,
                                Option<HttpRoutePublisher> routePublisher,
                                Option<SliceInvokerFacade> invokerFacade,
                                ConfigNotificationManager configNotifications,
                                KVStore<AetherKey, AetherValue> kvStore,
                                Supplier<ClusterNode<KVCommand<AetherKey>>> cluster,
                                LongSupplier clock,
                                Supplier<OperatorWarningSink> warnings) {}

    /// The longest a `PUBLISH_ROUTES` waits for a `SUSPEND`'s route removal of the same artifact: the publisher's own retry chain (3 attempts
    /// of 30 s, `HttpRoutePublisherImpl`) plus a margin. The chain settles by itself within 90 s, so the bound only matters for a publisher
    /// whose promise never settles.
    static final TimeSpan UNPUBLISH_AWAIT_BOUND = TimeSpan.timeSpan(100).seconds();

    private final Collaborators c;
    private final SliceLegBuilders builders;
    /// The cluster half of each `SUSPEND`'s route removal that has not settled yet, per artifact. Written by `suspend` (put or merge) and by the
    /// settle callback (remove of that same instance), read by `publishRoutes`; a `ConcurrentHashMap`, so the three are safe from any thread
    /// (the op lane serialises ops of one artifact, but the settle callback runs on whichever thread resolves the removal).
    private final ConcurrentMap<Artifact, Promise<Unit>> pendingUnpublish = new ConcurrentHashMap<>();
    /// The removals whose bound expiry has been reported and that have not settled yet, so the expiry is raised once per removal.
    private final Set<Promise<Unit>> warned = ConcurrentHashMap.newKeySet();
    private final TimeSpan unpublishAwaitBound;
    /// Whether the node's interpreter was asked to close; bound once at assembly, before the first op, and read on the op threads.
    private volatile BooleanSupplier closeRequested = () -> false;

    private SliceRuntimeAdapter(Collaborators collaborators, TimeSpan unpublishAwaitBound) {
        this.c = collaborators;
        this.unpublishAwaitBound = unpublishAwaitBound;
        this.builders = new SliceLegBuilders(new SliceLegBuilders.Sources(collaborators.self(),
                                                                          collaborators.sliceStore(),
                                                                          collaborators.kvStore(),
                                                                          collaborators.cluster(),
                                                                          collaborators.clock(),
                                                                          collaborators.warnings()));
    }

    /// What this adapter was actually given, for a test that reads the node's real collaborators where they are used.
    public Collaborators collaborators() {
        return c;
    }

    public static SliceRuntimeAdapter sliceRuntimeAdapter(Collaborators collaborators) {
        return new SliceRuntimeAdapter(collaborators, UNPUBLISH_AWAIT_BOUND);
    }

    /// A shorter bound, so a test can reach the expiry without waiting 100 s. Production code uses [#UNPUBLISH_AWAIT_BOUND] only.
    static SliceRuntimeAdapter sliceRuntimeAdapter(Collaborators collaborators, TimeSpan unpublishAwaitBound) {
        return new SliceRuntimeAdapter(collaborators, unpublishAwaitBound);
    }

    /// The interpreter exists after the adapter it drives; this binds its close request, after which a forced cleanup submits no release.
    public Unit bindCloseRequested(BooleanSupplier requested) {
        closeRequested = requested;

        return Unit.unit();
    }

    @Override
    public Promise<LocalOutcome> run(NodeFsmEffect.LocalOp op) {
        return switch (op.step()) {
            case LOAD -> onArtifact(op, this::load);
            case ACTIVATE -> onArtifact(op, this::activate);
            case REGISTER_BRIDGE -> onArtifact(op, artifact -> settled(registerBridge(artifact)));
            case BUILD_LEGS -> onArtifact(op, artifact -> settled(buildLegs(artifact)));
            case REGISTER_CONFIG -> onArtifact(op, artifact -> settled(registerConfig(artifact)));
            case PUBLISH_ROUTES -> onArtifact(op, this::publishRoutes);
            case DESCRIBE_ACTIVE -> onArtifact(op, artifact -> settled(describeActive(artifact)));
            case PREPARE_TEARDOWN -> onArtifact(op, artifact -> Promise.success(prepareTeardown(artifact)));
            case UNPUBLISH -> onArtifact(op, artifact -> unpublish(artifact, true));
            case DEACTIVATE -> onArtifact(op, this::deactivate);
            case UNLOAD -> onArtifact(op, this::unload);
            case EVICT -> onArtifact(op, this::evict);
            case FORCED_CLEANUP -> onArtifact(op, this::forcedCleanup);
            case SUSPEND -> onArtifact(op, this::suspend);
            case NOTIFY_CONFIG -> settled(notifyConfig(op.argument()));
        };
    }

    private static Promise<LocalOutcome> onArtifact(NodeFsmEffect.LocalOp op,
                                                    Fn1<Promise<LocalOutcome>, Artifact> step) {
        return op.artifact()
                 .fold(() -> Promise.success(LocalOutcome.failed(NeedsArtifact.FACTORY.apply(op.step()))),
                       step::apply);
    }

    private Promise<LocalOutcome> load(Artifact artifact) {
        return outcomeOf(c.sliceStore().loadSlice(artifact));
    }

    private Promise<LocalOutcome> activate(Artifact artifact) {
        return outcomeOf(c.sliceStore().activateSlice(artifact));
    }

    /// design-out: nothing is absorbed. A store operation that fails is the step's own `Failed` outcome, carrying the store's cause, and the node FSM
    /// records it; the recovery only moves the failure from the promise's channel into the outcome the executor delivers.
    private static Promise<LocalOutcome> outcomeOf(Promise<?> operation) {
        // design-out: the failure keeps its cause and reaches the FSM as the step's Failed outcome.
        return operation.map(_ -> LocalOutcome.done())
                        .recover(LocalOutcome::failed);
    }

    private static Promise<LocalOutcome> settled(Result<LocalOutcome> outcome) {
        return Promise.success(outcome.fold(LocalOutcome::failed, done -> done));
    }

    private Option<SliceStore.LoadedSlice> loaded(Artifact artifact) {
        return Option.from(c.sliceStore()
                            .loaded()
                            .stream()
                            .filter(slice -> slice.artifact()
                                                  .equals(artifact))
                            .findFirst());
    }

    // -- the chain ---------------------------------------------------------------------------------------------------
    private Result<LocalOutcome> registerBridge(Artifact artifact) {
        return loaded(artifact).toResult(SliceNotInStore.sliceNotInStore(artifact.asString(),
                                                                         "invocation registration"))
                     .map(slice -> bridgeRegistered(artifact,
                                                    slice.slice()));
    }

    private LocalOutcome bridgeRegistered(Artifact artifact, Slice slice) {
        c.invocationHandler()
         .registerSlice(artifact,
                        DefaultSliceBridge.defaultSliceBridge(artifact,
                                                              slice,
                                                              slice.codec(c.nodeCodec())));
        log.debug("Registered slice {} for invocation", artifact);

        return LocalOutcome.done();
    }

    private Result<LocalOutcome> buildLegs(Artifact artifact) {
        return loaded(artifact).fold(() -> Result.success(LocalOutcome.done()),
                                     slice -> builders.legs(artifact,
                                                            slice.slice())
                                                      .map(legs -> LocalOutcome.done(legs)));
    }

    private Result<LocalOutcome> registerConfig(Artifact artifact) {
        loaded(artifact).onPresent(slice -> registerForConfigUpdates(artifact, slice.slice()));

        return Result.success(LocalOutcome.done());
    }

    private void registerForConfigUpdates(Artifact artifact, Slice slice) {
        var entries = builders.configUpdates(artifact, slice);

        if (!entries.isEmpty()) {
            c.configNotifications()
             .register(artifact,
                       slice,
                       slice.getClass().getClassLoader(),
                       entries.factoryClassName(),
                       entries.sections());
            c.configNotifications().notifyInitial(artifact, entries.sections(), configFacade(artifact));
            log.debug("Registered slice {} for config updates on sections: {}", artifact, entries.sections());
        }
    }

    private ConfigFacade configFacade(Artifact artifact) {
        return c.sliceStore()
                .sliceComposite(artifact)
                .map(ProviderBasedConfigService::providerBasedConfigService)
                .<ConfigService> map(service -> service)
                .orElse(ConfigService::instance)
                .map(DeploymentConfigFacades::configServiceToFacade)
                .or(DeploymentConfigFacades.NO_OP_CONFIG);
    }

    private Promise<LocalOutcome> publishRoutes(Artifact artifact) {
        return awaitPendingUnpublish(artifact).flatMap(_ -> publishRoutesNow(artifact));
    }

    private Promise<LocalOutcome> publishRoutesNow(Artifact artifact) {
        return c.routePublisher()
                .flatMap(publisher -> c.invokerFacade()
                                       .flatMap(facade -> loaded(artifact).filter(slice -> hasRoutes(publisher,
                                                                                                     slice.slice()))
                                                                .map(slice -> publisher.publishRoutes(artifact,
                                                                                                      slice.slice()
                                                                                                           .getClass()
                                                                                                           .getClassLoader(),
                                                                                                      slice.slice(),
                                                                                                      facade))))
                .or(Promise.unitPromise())
                .map(_ -> LocalOutcome.done())
                .recover(LocalOutcome::failed);
    }

    private static boolean hasRoutes(HttpRoutePublisher publisher, Slice slice) {
        return publisher.hasRoutes(slice.getClass().getClassLoader(),
                                   slice);
    }

    private Result<LocalOutcome> describeActive(Artifact artifact) {
        return Result.success(loaded(artifact).map(slice -> LocalOutcome.described(methodsOf(slice.slice()),
                                                                                   builders.streamReferences(artifact,
                                                                                                             slice.slice())))
                                    .or(LocalOutcome.done()));
    }

    private static List<String> methodsOf(Slice slice) {
        return slice.methods()
                    .stream()
                    .map(method -> method.name()
                                         .name())
                    .toList();
    }

    // -- teardown ------------------------------------------------------------------------------------------------------
    /// The removes and releases of the teardown batch, built from the slice as it stands. A slice absent from the store has nothing to build from
    /// and the batch carries only the row.
    private LocalOutcome prepareTeardown(Artifact artifact) {
        return loaded(artifact).map(slice -> LocalOutcome.done(builders.teardown(artifact,
                                                                                 slice.slice())))
                     .or(LocalOutcome.done());
    }

    private Promise<LocalOutcome> deactivate(Artifact artifact) {
        return outcomeOf(c.sliceStore().deactivateSlice(artifact));
    }

    private Promise<LocalOutcome> unload(Artifact artifact) {
        return outcomeOf(c.sliceStore().unloadSlice(artifact));
    }

    /// N17 (B-148, with B-166's change): the goal is gone while the slice is loaded. The node-scoped legs are released through the cluster,
    /// everything is severed (routes, bridge and, unlike legacy, the config registration), and the slice is deactivated and unloaded.
    ///
    /// **Only the node-scoped legs.** The cluster-scoped ones (stream registration, scheduled task and its pause key) are kept: whether this
    /// node was the last replica is the FSM's knowledge (`Rows.hostedElsewhere`), a forced cleanup carries no batch the FSM could filter, and
    /// removing them while another replica hosts the artifact would destroy a live registration and an operator's pause, where leaving them
    /// behind costs a stale row. `[guess: the direction of the error; settled by the CTO, or by the FSM naming the last replica on the op]`
    ///
    /// A deactivation that fails must not keep the slice in the store, which the FSM has already recorded as not loaded: the unload runs
    /// regardless (it stops an ACTIVE slice itself) and the step reports the deactivation's failure if the unload succeeded.
    private Promise<LocalOutcome> forcedCleanup(Artifact artifact) {
        return releaseLegs(artifact).flatMap(_ -> severing(artifact, true))
                          .flatMap(_ -> deactivate(artifact))
                          .flatMap(deactivated -> unloadAfter(artifact, deactivated));
    }

    private Promise<LocalOutcome> unloadAfter(Artifact artifact, LocalOutcome deactivated) {
        return unload(artifact).map(unloaded -> firstFailure(deactivated, unloaded))
                     .onSuccess(outcome -> warnOfFailure(artifact, outcome));
    }

    /// The FSM has already recorded the slice as not loaded and does not retry a forced cleanup, so this line is what tells the operator.
    @Contract
    private void warnOfFailure(Artifact artifact, LocalOutcome outcome) {
        if (outcome instanceof LocalOutcome.Failed failed) {
            log.warn("Forced cleanup of {} on {} failed: {}",
                     artifact,
                     c.self().id(),
                     failed.cause().message());
        }
    }

    private static LocalOutcome firstFailure(LocalOutcome first, LocalOutcome second) {
        return first instanceof LocalOutcome.Failed
               ? first
               : second;
    }

    /// FER (degrade forward): a release the cluster refuses is logged and the cleanup goes on, because the slice has to leave either way. The
    /// guarantee earned is that the slice is gone; the cost is a topic-subscription row or this node's stream reference holder key left behind until
    /// the next goal for the pair or the departure sweep of the node. The mechanism is a single attempt, with no retry (legacy retried three times).
    /// Once the node was asked to close, no release is submitted at all and the cleanup goes on: the departure sweep clears the rows.
    private Promise<Unit> releaseLegs(Artifact artifact) {
        var commands = loaded(artifact).map(slice -> nodeScoped(builders.teardown(artifact,
                                                                                  slice.slice())))
                             .or(List.of());

        return commands.isEmpty() || closeRequested.getAsBoolean()
               ? Promise.unitPromise()
               : submitReleases(artifact, commands);
    }

    private Promise<Unit> submitReleases(Artifact artifact, List<KVCommand<AetherKey>> commands) {
        var cluster = c.cluster().get();
        // FER: a refused release is logged and the cleanup goes on; see releaseLegs.
        return cluster.<Object> apply(commands)
                      .onFailure(cause -> log.warn("Could not release the legs of {} on forced cleanup, keys {}: {}",
                                                   artifact,
                                                   commands.stream().map(KVCommand::key).toList(),
                                                   cause.message()))
                      .mapToUnit()
                      .recover(_ -> Unit.unit());
    }

    static List<KVCommand<AetherKey>> nodeScoped(List<LegCommand> legs) {
        return legs.stream()
                   .filter(leg -> leg.kind() == LegCommand.LegKind.TOPIC_SUBSCRIPTION || leg.kind() == LegCommand.LegKind.STREAM_REF)
                   .map(LegCommand::command)
                   .toList();
    }

    // -- config -------------------------------------------------------------------------------------------------------
    /// NI-5: a committed config key changed; every registered slice whose declared section the key falls under is told, through its own
    /// composite facade (#381). The op carries the key and no artifact.
    private Result<LocalOutcome> notifyConfig(Option<String> key) {
        return key.toResult(NO_CONFIG_KEY)
                  .flatMap(changed -> c.configNotifications()
                                       .notifyChange(changed, this::configFacade))
                  .map(_ -> LocalOutcome.done());
    }

    // -- severing ------------------------------------------------------------------------------------------------------
    /// Routes, the bridge and, for `UNPUBLISH`, the config registration. FER (degrade forward): the step reports `Done` even if the publisher
    /// fails, because the FSM has nothing to do about a route that would not go away. The guarantee earned is that the bridge is gone (it is
    /// unregistered first and cannot fail) and that the chain proceeds; the route may linger. The mechanism is the publisher's own WARN
    /// below, and the next `PUBLISH_ROUTES` of the artifact, which replaces what is there.
    private Promise<LocalOutcome> unpublish(Artifact artifact, boolean includingConfig) {
        return severing(artifact, includingConfig).map(_ -> LocalOutcome.done());
    }

    /// `SUSPEND` runs on a quorum loss, the stop drain included (design 7, 2a), and it does not wait for the cluster half of the unpublish
    /// (#3174): that is a consensus write, and without quorum it can only fail when the engine stops, which is after the drain, so awaiting it
    /// held every stop for the whole drain bound. The op is done at once and the drain's idle check does not wait on the write. The local half
    /// (the route table, the bridge) is removed before the publisher returns, so the node stops serving the slice at once.
    ///
    /// **Ordering (H3b).** The pending removal is kept per artifact and the next `PUBLISH_ROUTES` of that artifact awaits it (bounded, see
    /// [#awaitPendingUnpublish]), so a reactivation's `Put` cannot be overtaken by the late `Remove` of the old incarnation. A timed-out
    /// consensus attempt is not cancelled in Rabia: that residual predates this and is not closed here.
    private Promise<LocalOutcome> suspend(Artifact artifact) {
        var pending = pendingUnpublish.merge(artifact,
                                             severing(artifact, false),
                                             (earlier, later) -> earlier.flatMap(_ -> later));

        pending.onResultRun(() -> pendingUnpublish.remove(artifact, pending));

        return Promise.success(LocalOutcome.done());
    }

    /// Waits for the artifact's unsettled `SUSPEND` removal, if any, for at most [#UNPUBLISH_AWAIT_BOUND]. On expiry it logs and proceeds
    /// rather than re-issuing the `Put`: the removal's own retry chain ends within the bound, so past it the removal is settled or abandoned
    /// by the publisher, and a second `Put` would add nothing the proceeding one does not. A gate promise carries the timeout, so the
    /// bound never resolves the shared removal promise.
    private Promise<Unit> awaitPendingUnpublish(Artifact artifact) {
        var pending = pendingUnpublish.get(artifact);

        if (pending == null) {
            return Promise.unitPromise();
        }

        var gate = Promise.<Unit> promise();

        pending.onResultRun(() -> gate.succeed(Unit.unit()));

        return gate.timeout(unpublishAwaitBound)
                   .onFailure(_ -> boundExpired(artifact, pending))
                   .recover(_ -> Unit.unit());
    }

    /// The transition into the degraded condition: raised once per unsettled removal, however many publishes expire on it, and closed by the
    /// recovery event when that removal settles. `warned` holds the removals with an open warning; the settle callback removes its own entry.
    private void boundExpired(Artifact artifact, Promise<Unit> pending) {
        if (!warned.add(pending)) {
            return;
        }

        var subject = c.self().id() + " " + artifact;

        OperatorWarnings.raise(log,
                               c.warnings().get(),
                               OperatorWarningCode.ROUTE_UNPUBLISH_AWAIT_EXPIRED,
                               subject,
                               "Publishing routes of {} proceeds, the earlier unpublish did not settle within {}: it may still remove the fresh routes",
                               artifact,
                               unpublishAwaitBound);
        pending.onResultRun(() -> settledAfterExpiry(artifact, pending, subject));
    }

    private void settledAfterExpiry(Artifact artifact, Promise<Unit> pending, String subject) {
        warned.remove(pending);
        OperatorWarnings.raise(log,
                               c.warnings().get(),
                               OperatorWarningCode.ROUTE_UNPUBLISH_AWAIT_SETTLED,
                               subject,
                               "The earlier unpublish of {} that outlived the publish bound has settled",
                               artifact);
    }

    private Promise<Unit> severing(Artifact artifact, boolean includingConfig) {
        c.invocationHandler().unregisterSlice(artifact);
        if (includingConfig) {
            c.configNotifications().unregister(artifact);
        }

        return c.routePublisher()
                .map(publisher -> publisher.unpublishRoutes(artifact))
                .or(Promise.unitPromise())
                .onFailure(cause -> log.warn("Could not unpublish routes of {}: {}",
                                             artifact,
                                             cause.message()))
                .recover(_ -> Unit.unit());
    }

    /// FER: a failing `unloadSlice` is not reported. The step is fire and forget (token 0), and what it clears is an entry a failed load already
    /// left unusable; the next load of the artifact replaces it.
    private Promise<LocalOutcome> evict(Artifact artifact) {
        return loaded(artifact).isPresent()
               ? Promise.success(LocalOutcome.done())
               : c.sliceStore()
                  .unloadSlice(artifact)
                  .map(_ -> LocalOutcome.done())
                  .recover(_ -> LocalOutcome.done());
    }
}
