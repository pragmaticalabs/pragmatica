// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;
import org.pragmatica.aether.config.cluster.CommunityPlacement;
import org.pragmatica.aether.config.cluster.CommunityPolicy;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.SourceFallback;
import org.pragmatica.aether.deployment.cluster.fsm2.RetirementUnit;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PlacementOperationPhase;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.deployment.cluster.fsm2.RetirementUnit.retirementUnit;


/// Serial leader-side placement workflow. The durable phase precedes every provider effect;
/// replacement readiness precedes drain, and drain acknowledgement precedes termination.
public interface CommunityPlacementReconciler {
    Promise<Unit> reconcile();
    Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry expectedTopology);
    Promise<Boolean> onDrainCompleted(NodeId sender, String operationId);

    /// Spec §8.4: where the reconciler asks whether auto-heal holds it back. `held` answers for a subject (the community) and says whether it may
    /// NOT begin a new operation on its own now; it also tells the operator, once per run of holds. Late-wired, like [#protectReplacements]; until
    /// it is wired nothing is held. An operation already begun, and an operator-directed retirement, are never held: a half-run
    /// replace-drain-terminate would strand capacity, and a retirement is operator intent.
    default Unit holdAutonomy(Predicate<String> held) {
        return Unit.unit();
    }

    /// The subject the auto-heal hold of a community is asked and raised for; the disable record keys the community's `target_size` by it.
    static String holdSubject(String communityId) {
        return "community " + communityId;
    }

    /// #1543 E2: a worker replacement pairing brings a surge worker into a community on purpose. `protectedNodes` (a live
    /// pairing's original before it retires, and its replacement throughout) are never chosen as the node a reduction removes.
    /// Without it the surge reads as an excess and the placement removes whichever member sorts first, which can be the
    /// replacement itself.
    ///
    /// `surgeNodes` are the pairings' replacements: capacity added on purpose, so they are not counted when deciding whether a
    /// community holds an excess. Without it the shield alone moves the excess onto the first UNSHIELDED member, an innocent one.
    default Unit protectReplacements(Supplier<java.util.Set<NodeId>> protectedNodes,
                                     Supplier<java.util.Set<NodeId>> surgeNodes) {
        return Unit.unit();
    }

    /// The nodes a reduction must not remove now. Read-only, for the boot test that pins the node's wiring.
    default java.util.Set<NodeId> protectedView() {
        return java.util.Set.of();
    }

    /// The pairings' replacements not counted as an excess now. Read-only, for the boot test that pins the node's wiring.
    default java.util.Set<NodeId> surgeView() {
        return java.util.Set.of();
    }

    /// #241: where the parked-operation events go. Late-wired, like [#protectReplacements]: the node binds its own sink after the reconciler is
    /// built, and until then the log line is the whole report.
    default Unit operatorWarnings(OperatorWarningSink sink) {
        return Unit.unit();
    }

    /// The sink the parked-operation events go to. Read-only, for the boot test that pins the node's wiring.
    default OperatorWarningSink operatorWarningSink() {
        return OperatorWarningSink.logOnly();
    }

    /// #241: the operator clears ONE parked operation of `communityId` (DRAIN_UNCERTAIN, or BLOCKED with a target the reconciler has not observed)
    /// after looking at the nodes it names. The operation is closed
    /// without effect: the previous worker is NOT removed, drained or terminated by the clear, and neither is the replacement. The next pass
    /// recomputes the community from what is there. Refused for a community with no operation, for an operation that is not parked, and
    /// by a node that is not the active leader.
    default Promise<ParkedClear> clearParked(String communityId, String operator, String reason) {
        return new ParkedClearRefusal.NotActive().promise();
    }

    /// What a clear closed.
    record ParkedClear(String communityId,
                       String operationId,
                       PlacementOperationPhase phase,
                       NodeId targetNode,
                       Option<NodeId> previousNode) {
        public static ParkedClear parkedClear(CommunityPlacementOperationValue operation) {
            return new ParkedClear(operation.communityId(),
                                   operation.operationId(),
                                   operation.phase(),
                                   operation.targetNode(),
                                   operation.previousNode());
        }
    }

    /// Why [#clearParked] cleared nothing.
    sealed interface ParkedClearRefusal extends org.pragmatica.lang.Cause {
        record NotActive() implements ParkedClearRefusal {
            @Override
            public String message() {
                return "Only the active leader clears a parked community placement operation";
            }
        }

        record NoOperation(String communityId) implements ParkedClearRefusal {
            @Override
            public String message() {
                return "Community " + communityId + " has no placement operation";
            }
        }

        record NotParked(String communityId, PlacementOperationPhase phase) implements ParkedClearRefusal {
            @Override
            public String message() {
                return "The placement operation of community " + communityId
                     + " is " + phase
                     + ", not parked: it is either progressing or resumes by itself, so there is nothing to clear";
            }
        }

        record Changed(String communityId) implements ParkedClearRefusal {
            @Override
            public String message() {
                return "The placement operation of community " + communityId
                     + " changed or the clear was not confirmed committed; read the operation again before retrying";
            }
        }
    }

    interface Actuator {
        org.pragmatica.lang.Result<String> sourceBinding(org.pragmatica.aether.environment.SourceName source);

        Promise<Unit> create(CommunityPlacementOperationValue operation);
        Promise<Boolean> retirementSafe(CommunityPlacementOperationValue operation);
        Promise<Unit> drain(CommunityPlacementOperationValue operation);
        /// The terminate gate the topology manager bumps on every join (#4284, design-4226 2.1). It must be that very instance: a ticket of
        /// another gate never sees a join.
        IncarnationGate gate();
        /// Terminates the previous node under `ticket`: the provider is asked only while the ticket is still the gate's (I-T).
        Promise<Unit> terminate(CommunityPlacementOperationValue operation, ReapTicket ticket);
        Promise<Boolean> previousInstanceExists(CommunityPlacementOperationValue operation);
    }

    static CommunityPlacementReconciler communityPlacementReconciler(NodeId self,
                                                                     KVStore<AetherKey, AetherValue> store,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                                     BooleanSupplier activeLeader,
                                                                     Predicate<NodeId> ready,
                                                                     Supplier<java.util.Set<NodeId>> admittedNodes,
                                                                     IntSupplier fleetLimit,
                                                                     Actuator actuator,
                                                                     Consumer<CommunityPlacementOperationValue> escalation,
                                                                     java.util.function.BiConsumer<NodeId, org.pragmatica.lang.Cause> retirementRefusal,
                                                                     org.pragmatica.lang.io.TimeSpan drainTimeout) {
        return communityPlacementReconciler(self,
                                            store,
                                            apply,
                                            activeLeader,
                                            ready,
                                            admittedNodes,
                                            fleetLimit,
                                            actuator,
                                            escalation,
                                            retirementRefusal,
                                            drainTimeout,
                                            System::currentTimeMillis);
    }

    /// As above, with the wall clock injected (#1535): the drain deadline, the readiness timeout and the
    /// availability retry read `clock` (epoch milliseconds), so a test can step them deterministically.
    /// Wall-clock, not monotonic, on purpose: the stamps are written to the replicated KV and compared by
    /// whichever leader reads them next.
    static CommunityPlacementReconciler communityPlacementReconciler(NodeId self,
                                                                     KVStore<AetherKey, AetherValue> store,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                                     BooleanSupplier activeLeader,
                                                                     Predicate<NodeId> ready,
                                                                     Supplier<java.util.Set<NodeId>> admittedNodes,
                                                                     IntSupplier fleetLimit,
                                                                     Actuator actuator,
                                                                     Consumer<CommunityPlacementOperationValue> escalation,
                                                                     java.util.function.BiConsumer<NodeId, org.pragmatica.lang.Cause> retirementRefusal,
                                                                     org.pragmatica.lang.io.TimeSpan drainTimeout,
                                                                     java.util.function.LongSupplier clock) {
        return new PlacementReconciler(self,
                                       store,
                                       apply,
                                       activeLeader,
                                       ready,
                                       admittedNodes,
                                       fleetLimit,
                                       actuator,
                                       escalation,
                                       retirementRefusal,
                                       new java.util.concurrent.ConcurrentHashMap<>(),
                                       drainTimeout,
                                       new AtomicBoolean(),
                                       new java.util.concurrent.atomic.AtomicReference<>(java.util.Set::of),
                                       new java.util.concurrent.atomic.AtomicReference<>(java.util.Set::of),
                                       clock,
                                       new java.util.concurrent.ConcurrentHashMap<>(),
                                       new java.util.concurrent.atomic.AtomicReference<>(OperatorWarningSink.logOnly()),
                                       new java.util.concurrent.atomic.AtomicReference<>(_ -> false),
                                       new java.util.concurrent.ConcurrentHashMap<>());
    }
}

record PlacementReconciler(NodeId self,
                           KVStore<AetherKey, AetherValue> store,
                           Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                           BooleanSupplier activeLeader,
                           Predicate<NodeId> ready,
                           Supplier<java.util.Set<NodeId>> admittedNodes,
                           IntSupplier fleetLimit,
                           CommunityPlacementReconciler.Actuator actuator,
                           Consumer<CommunityPlacementOperationValue> escalation,
                           java.util.function.BiConsumer<NodeId, org.pragmatica.lang.Cause> retirementRefusal,
                           java.util.concurrent.ConcurrentHashMap<NodeId, String> reportedRetirementRefusals,
                           org.pragmatica.lang.io.TimeSpan drainTimeout,
                           AtomicBoolean running,
                           java.util.concurrent.atomic.AtomicReference<Supplier<java.util.Set<NodeId>>> protectedNodes,
                           java.util.concurrent.atomic.AtomicReference<Supplier<java.util.Set<NodeId>>> surgeNodes,
                           java.util.function.LongSupplier clock,
                           java.util.concurrent.ConcurrentHashMap<String, Long> emptySince,
                           java.util.concurrent.atomic.AtomicReference<OperatorWarningSink> warnings,
                           java.util.concurrent.atomic.AtomicReference<Predicate<String>> autonomyHold,
                           java.util.concurrent.ConcurrentHashMap<String, ReapTicket> drainTickets) implements CommunityPlacementReconciler {
    private static final Logger LOG = LoggerFactory.getLogger(CommunityPlacementReconciler.class);

    @Override
    public java.util.Set<NodeId> protectedView() {
        return protectedNodes.get()
                             .get();
    }

    @Override
    public java.util.Set<NodeId> surgeView() {
        return surgeNodes.get()
                         .get();
    }

    @Override
    public Unit operatorWarnings(OperatorWarningSink sink) {
        warnings.set(sink);

        return Unit.unit();
    }

    @Override
    public OperatorWarningSink operatorWarningSink() {
        return warnings.get();
    }

    @Override
    public Unit holdAutonomy(Predicate<String> held) {
        autonomyHold.set(held);

        return Unit.unit();
    }

    @Override
    public Unit protectReplacements(Supplier<java.util.Set<NodeId>> protectedSupplier,
                                    Supplier<java.util.Set<NodeId>> surgeSupplier) {
        protectedNodes.set(protectedSupplier);
        surgeNodes.set(surgeSupplier);

        return Unit.unit();
    }

    @Override
    public Promise<Unit> reconcile() {
        if (!activeLeader.getAsBoolean() || !running.compareAndSet(false, true)) {
            return Promise.unitPromise();
        }

        var snapshot = aetherSnapshot();

        dropSettledTickets(snapshot);

        return configuration(snapshot).fold(Promise::unitPromise,
                                            config -> reconcileConfiguration(config, snapshot))
                            .withResult(_ -> running.set(false));
    }

    private Map<AetherKey, AetherValue> aetherSnapshot() {
        Map<?, ?> raw = store.snapshot();
        var snapshot = new java.util.HashMap<AetherKey, AetherValue>();

        raw.forEach((key, value) -> {
            if (key instanceof AetherKey aetherKey && value instanceof AetherValue aetherValue) {
                snapshot.put(aetherKey, aetherValue);
            }
        });

        return snapshot;
    }

    private Option<ClusterBootstrapConfig> configuration(Map<AetherKey, AetherValue> snapshot) {
        return Option.option(snapshot.get(AetherKey.ClusterConfigKey.CURRENT))
                     .filter(AetherValue.ClusterConfigValue.class::isInstance)
                     .map(AetherValue.ClusterConfigValue.class::cast)
                     .flatMap(AetherValue.ClusterConfigValue::tomlContent)
                     .flatMap(toml -> ClusterBootstrapConfigParser.parseStored(toml).option());
    }

    @Override
    public Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry expectedTopology) {
        return requestImplicitRetirement(node, expectedTopology).onFailure(cause -> reportRetirementRefusal(node, cause))
                                        .onSuccess(_ -> reportedRetirementRefusals.remove(node));
    }

    @Contract
    private synchronized void reportRetirementRefusal(NodeId node, org.pragmatica.lang.Cause cause) {
        if (reportedRetirementRefusals.size() >= 1024 && !reportedRetirementRefusals.containsKey(node)) {
            return;
        }

        var previous = Option.option(reportedRetirementRefusals.put(node, cause.message()));

        if (previous.filter(cause.message()::equals).isEmpty()) {
            retirementRefusal.accept(node, cause);
        }
    }

    private Promise<Unit> requestImplicitRetirement(NodeId node, AetherValue.TopologyEntry expectedTopology) {
        var snapshot = aetherSnapshot();
        var config = store.getTyped(AetherKey.ClusterConfigKey.CURRENT, AetherValue.ClusterConfigValue.class);
        var directive = store.getTyped(new AetherKey.ActivationDirectiveKey(node),
                                       AetherValue.ActivationDirectiveValue.class);
        var placement = store.getTyped(new AetherKey.NodePlacementKey(node), AetherValue.NodePlacementValue.class);

        if (config.filter(value -> value.desiredTopology()
                                        .contains(expectedTopology)).isEmpty() || configuration(snapshot).filter(value -> value.communities()
                                                                                                                               .isEmpty())
                                                                                               .isEmpty() || directive.filter(value -> value.role()
                                                                                                                                            .equals(AetherValue.ActivationDirectiveValue.WORKER))
                                                                                                                      .isEmpty() || placement.filter(value -> value.sourceName()
                                                                                                                                                                   .equals(expectedTopology.sourceName()))
                                                                                                                                             .isEmpty()) {
            return org.pragmatica.lang.utils.Causes.cause("Implicit retirement requires unchanged capacity intent and committed worker placement")
                                                   .promise();
        }

        var community = directive.unwrap().communityId();
        var existing = operation(community);

        if (existing.filter(CommunityPlacementOperationValue::active).isPresent()) {
            return Promise.unitPromise();
        }

        var observed = placement.unwrap();

        return currentLeader().fold(() -> HierarchyStateWriter.Refusal.CONFLICT.promise(),
                                    leader -> actuator.sourceBinding(org.pragmatica.aether.environment.SourceName.sourceNameOrDefault(observed.sourceName()))
                                                      .async()
                                                      .flatMap(binding -> commitImplicitRetirement(node,
                                                                                                   community,
                                                                                                   observed,
                                                                                                   binding,
                                                                                                   leader,
                                                                                                   existing,
                                                                                                   snapshot)));
    }

    private Promise<Unit> commitImplicitRetirement(NodeId node,
                                                   String community,
                                                   AetherValue.NodePlacementValue placement,
                                                   String binding,
                                                   LeaderValue leader,
                                                   Option<CommunityPlacementOperationValue> existing,
                                                   Map<AetherKey, AetherValue> snapshot) {
        var value = new CommunityPlacementOperationValue(UUID.randomUUID().toString(),
                                                         community,
                                                         node,
                                                         placement.sourceName(),
                                                         placement.observedZone(),
                                                         binding,
                                                         Option.some(node),
                                                         placement.sourceName(),
                                                         PlacementOperationPhase.AWAITING_READY,
                                                         leader,
                                                         clock.getAsLong(),
                                                         clock.getAsLong(),
                                                         "Implicit source capacity reduction");
        var guards = new ArrayList<>(reservationGuardsFromSnapshot(snapshot));
        var directiveKey = new AetherKey.ActivationDirectiveKey(node);
        var placementKey = new AetherKey.NodePlacementKey(node);

        guards.add(new KVCommand.ReadWitness<>(directiveKey,
                                               Option.option(snapshot.get(directiveKey))));
        guards.add(new KVCommand.ReadWitness<>(placementKey,
                                               Option.option(snapshot.get(placementKey))));

        return commit(value, existing, guards).flatMap(accepted -> accepted
                                                                   ? Promise.unitPromise()
                                                                   : HierarchyStateWriter.Refusal.CONFLICT.promise());
    }

    private Promise<Unit> reconcileConfiguration(ClusterBootstrapConfig config, Map<AetherKey, AetherValue> snapshot) {
        var identities = new java.util.TreeSet<>(config.communities().keySet());

        snapshot.values()
                .stream()
                .filter(CommunityPlacementOperationValue.class::isInstance)
                .map(CommunityPlacementOperationValue.class::cast)
                .filter(CommunityPlacementOperationValue::active)
                .map(CommunityPlacementOperationValue::communityId)
                .forEach(identities::add);

        return ReconciliationBatch.reconcile(List.copyOf(identities),
                                             4,
                                             org.pragmatica.lang.io.TimeSpan.timeSpan(30).seconds(),
                                             this::reconcileIdentity,
                                             (identity, cause) -> org.slf4j.LoggerFactory.getLogger(CommunityPlacementReconciler.class)
                                                                                         .warn("Community {} reconciliation deferred: {}",
                                                                                               identity,
                                                                                               cause.message()))
                                  .flatMap(_ -> reconcileDerived(config));
    }

    /// #241: the derived communities (`<source>-w-N`) of a cluster that declares no `[community.*]` follow the committed
    /// `[community_policy]`: their target size is re-stamped to `max_size`, and with growth on an empty one is dissolved after the
    /// grace. Declared communities are never touched here. Needs a committed policy: without one there is nothing to follow.
    private Promise<Unit> reconcileDerived(ClusterBootstrapConfig config) {
        return config.communities()
                     .isEmpty()
               ? config.communityPolicy()
                       .fold(Promise::unitPromise, this::reconcileDerivedCommunities)
               : Promise.unitPromise();
    }

    private Promise<Unit> reconcileDerivedCommunities(CommunityPolicy policy) {
        var snapshot = aetherSnapshot();
        var views = derivedViews(snapshot);
        var since = timeEmptiness(views);
        var actions = DerivedCommunityPlan.plan(views, policy, since, clock.getAsLong());

        return currentLeader().fold(Promise::unitPromise, leader -> applyDerivedActions(actions, leader, snapshot));
    }

    private static List<DerivedCommunityPlan.View> derivedViews(Map<AetherKey, AetherValue> snapshot) {
        var members = snapshot.values()
                              .stream()
                              .filter(AetherValue.ActivationDirectiveValue.class::isInstance)
                              .map(AetherValue.ActivationDirectiveValue.class::cast)
                              .collect(Collectors.groupingBy(AetherValue.ActivationDirectiveValue::communityId,
                                                             Collectors.counting()));

        return snapshot.entrySet()
                       .stream()
                       .flatMap(entry -> derivedView(entry, members).stream())
                       .toList();
    }

    private static Option<DerivedCommunityPlan.View> derivedView(Map.Entry<AetherKey, AetherValue> entry,
                                                                 Map<String, Long> members) {
        return entry.getKey() instanceof AetherKey.CommunityKey key && entry.getValue() instanceof AetherValue.CommunityValue community
               ? derivedView(key.communityId(), community, members)
               : Option.none();
    }

    private static Option<DerivedCommunityPlan.View> derivedView(String id,
                                                                 AetherValue.CommunityValue community,
                                                                 Map<String, Long> members) {
        return CommunityGrowthPolicy.derivedIndex(community.sourceName(),
                                                  id)
                                    .map(_ -> DerivedCommunityPlan.View.view(id,
                                                                             community.sourceName(),
                                                                             community.state(),
                                                                             community.targetSize(),
                                                                             members.getOrDefault(id, 0L).intValue()));
    }

    /// Emptiness is timed in this leader's memory: a community first seen empty now starts its grace now, a community seen
    /// with a member is forgotten. A new leader restarts every grace, which delays a dissolve and never hastens one.
    private Map<String, Long> timeEmptiness(List<DerivedCommunityPlan.View> views) {
        var empty = DerivedCommunityPlan.emptyOpen(views);

        emptySince.keySet().retainAll(empty);
        empty.forEach(id -> emptySince.putIfAbsent(id, clock.getAsLong()));

        return Map.copyOf(emptySince);
    }

    private Promise<Unit> applyDerivedActions(List<DerivedCommunityPlan.Action> actions,
                                              LeaderValue leader,
                                              Map<AetherKey, AetherValue> snapshot) {
        return actions.stream()
                      .reduce(Promise.unitPromise(),
                              (previous, action) -> previous.flatMap(_ -> applyDerived(action, leader, snapshot)),
                              (_, later) -> later);
    }

    // FER (degrade forward): a refused or failed write for one derived community is dropped, and the pass carries on to the next. Guarantee: the
    // community is left exactly as committed, because every write is an expected-value transaction; nothing is half-applied. Mechanism: the
    // next pass (every 10 s) recomputes the actions from the committed state, so a dropped write is retried by construction.
    private Promise<Unit> applyDerived(DerivedCommunityPlan.Action action,
                                       LeaderValue leader,
                                       Map<AetherKey, AetherValue> snapshot) {
        return (switch (action) {
            case DerivedCommunityPlan.Action.Restamp restamp -> rewriteCommunity(restamp.communityId(),
                                                                                 community -> community.withTargetSize(restamp.targetSize()),
                                                                                 leader,
                                                                                 snapshot);
            case DerivedCommunityPlan.Action.BeginDissolve begin -> rewriteCommunity(begin.communityId(),
                                                                                     community -> community.withState(CommunityState.DISSOLVING),
                                                                                     leader,
                                                                                     snapshot);
            case DerivedCommunityPlan.Action.Reopen reopen -> rewriteCommunity(reopen.communityId(),
                                                                               community -> community.withState(CommunityState.FORMING),
                                                                               leader,
                                                                               snapshot);
            case DerivedCommunityPlan.Action.CompleteDissolve complete -> markDissolved(complete.communityId(),
                                                                                        leader,
                                                                                        snapshot);
        }).recover(_ -> Unit.unit());
    }

    private Promise<Unit> rewriteCommunity(String communityId,
                                           Function<AetherValue.CommunityValue, AetherValue.CommunityValue> change,
                                           LeaderValue leader,
                                           Map<AetherKey, AetherValue> snapshot) {
        var key = new AetherKey.CommunityKey(communityId);

        return store.getTyped(key, AetherValue.CommunityValue.class)
                    .fold(Promise::unitPromise,
                          before -> commitRewrite(key,
                                                  before,
                                                  change.apply(before),
                                                  leader,
                                                  snapshot));
    }

    private Promise<Unit> commitRewrite(AetherKey.CommunityKey key,
                                        AetherValue.CommunityValue before,
                                        AetherValue.CommunityValue after,
                                        LeaderValue leader,
                                        Map<AetherKey, AetherValue> snapshot) {
        var id = UUID.randomUUID().toString();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                              id,
                                                                              leader,
                                                                              reservationGuardsFromSnapshot(snapshot),
                                                                              List.of(new KVCommand.Mutation<>(key,
                                                                                                               Option.some(before),
                                                                                                               Option.some(after))));

        return apply.apply(List.of(command))
                    .map(results -> accepted(results, id))
                    .mapToUnit();
    }

    private Promise<Unit> reconcileIdentity(String identity) {
        var snapshot = aetherSnapshot();

        return configuration(snapshot).fold(Promise::unitPromise,
                                            config -> Option.option(config.communities().get(identity)).fold(() -> currentLeader().fold(Promise::unitPromise,
                                                                                                                                        leader -> operation(identity).filter(CommunityPlacementOperationValue::active)
                                                                                                                                                           .fold(Promise::unitPromise,
                                                                                                                                                                 value -> advance(config,
                                                                                                                                                                                  value,
                                                                                                                                                                                  leader))),
                                                                                                             policy -> reconcileCommunity(config,
                                                                                                                                          policy,
                                                                                                                                          snapshot)));
    }

    private Promise<Unit> reconcileCommunity(ClusterBootstrapConfig config,
                                             CommunityPlacement policy,
                                             Map<AetherKey, AetherValue> snapshot) {
        return currentLeader().fold(Promise::unitPromise,
                                    leader -> alignCommunity(policy, leader, snapshot).flatMap(accepted -> {
                                        if (!accepted) {
                                            return Promise.unitPromise();
                                        }

                                        return operation(policy.id()).filter(CommunityPlacementOperationValue::active)
                                                        .fold(() -> reserveUnlessHeld(config, policy, leader, snapshot),
                                                              value -> advance(config, value, leader));
                                    }));
    }

    private Promise<Boolean> alignCommunity(CommunityPlacement policy,
                                            LeaderValue leader,
                                            Map<AetherKey, AetherValue> snapshot) {
        var key = new AetherKey.CommunityKey(policy.id());
        var existing = store.getTyped(key, AetherValue.CommunityValue.class);

        if (existing.filter(value -> value.state() == org.pragmatica.aether.slice.kvstore.CommunityState.DISSOLVING || value.state() == org.pragmatica.aether.slice.kvstore.CommunityState.DISSOLVED)
                    .isPresent()) {
            return Promise.success(false);
        }

        if (existing.filter(value -> value.targetSize() == policy.targetSize()).isPresent()) {
            return Promise.success(true);
        }

        var desired = existing.map(value -> new AetherValue.CommunityValue(value.sourceName(),
                                                                           value.role(),
                                                                           policy.targetSize(),
                                                                           value.state(),
                                                                           value.createdAt(),
                                                                           value.dissolvedAt()))
                              .or(() -> AetherValue.CommunityValue.communityValue("",
                                                                                  AetherValue.ActivationDirectiveValue.WORKER,
                                                                                  policy.targetSize()));
        var id = UUID.randomUUID().toString();
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                      existing.map(value -> value),
                                                                      Option.some(desired));
        var guards = List.of(new KVCommand.ReadWitness<AetherKey>(AetherKey.ClusterConfigKey.CURRENT,
                                                                  Option.option(snapshot.get(AetherKey.ClusterConfigKey.CURRENT)).map(value -> (Object) value)));
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key, id, leader, guards, List.of(mutation));

        return apply.apply(List.of(command))
                    .map(results -> accepted(results, id));
    }

    private static boolean accepted(List<Object> results, String id) {
        return results.stream()
                      .filter(KVCommand.TransactionResult.class::isInstance)
                      .map(KVCommand.TransactionResult.class::cast)
                      .anyMatch(result -> result.transactionId()
                                                .equals(id) && result.accepted());
    }

    private Option<LeaderValue> currentLeader() {
        return store.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                    .filter(leader -> activeLeader.getAsBoolean() && leader.leader()
                                                                           .equals(self));
    }

    private Option<CommunityPlacementOperationValue> operation(String community) {
        return store.getTyped(new AetherKey.CommunityPlacementOperationKey(community),
                              CommunityPlacementOperationValue.class);
    }

    private Promise<Unit> advance(ClusterBootstrapConfig config,
                                  CommunityPlacementOperationValue operation,
                                  LeaderValue leader) {
        if (!operation.issuer().equals(leader)) {
            var adopted = operation.withIssuer(leader);

            return transition(operation, adopted).flatMap(accepted -> accepted && currentLeader().filter(leader::equals)
                                                                                               .isPresent()
                                                                      ? advance(config, adopted, leader)
                                                                      : Promise.unitPromise());
        }

        var source = Option.option(config.sources().get(operation.targetSource()));

        if (source.filter(profile -> actuator.sourceBinding(profile.name())
                                             .option()
                                             .filter(operation.sourceBinding()::equals)
                                             .isPresent())
                  .isEmpty()) {
            return uncertain(operation,
                             leader,
                             operation.phase(),
                             "Source identity changed or disappeared; restore the recorded binding to resume");
        }

        return switch (operation.phase()) {
            case RESERVED -> beginCreate(config, operation, leader);
            case CREATE_REQUESTED -> refusedTarget(operation)
                                     ? capacityRefused(config, operation, leader)
                                     : observedTarget(operation).isPresent()
                                       ? createAccepted(config, operation, leader)
                                       : uncertain(operation,
                                                   leader,
                                                   PlacementOperationPhase.CREATE_UNCERTAIN,
                                                   "Create outcome was not committed; reconcile provider inventory before resuming");
            case AWAITING_READY -> targetReady(operation)
                                   ? beginDrain(operation, leader)
                                   : readinessExpired(config, operation)
                                     ? uncertain(operation,
                                                 leader,
                                                 PlacementOperationPhase.READINESS_DELAYED,
                                                 "Reserved replacement did not become ready; reservation retained")
                                     : Promise.unitPromise();
            case DRAIN_REQUESTED -> clock.getAsLong() - operation.phaseChangedAt() > drainTimeout.millis()
                                    ? uncertain(operation,
                                                leader,
                                                PlacementOperationPhase.DRAIN_UNCERTAIN,
                                                "Drain acknowledgement deadline expired")
                                    : targetReady(operation)
                                      ? actuator.drain(operation)
                                      : Promise.unitPromise();
            case DRAINED -> beginTerminate(operation, leader);
            case TERMINATING -> finishTermination(operation, leader);
            case CREATE_UNCERTAIN -> refusedTarget(operation)
                                     ? capacityRefused(config, operation, leader)
                                     : observedTarget(operation).isPresent()
                                       ? createAccepted(config, operation, leader)
                                       : Promise.unitPromise();
            case READINESS_DELAYED -> targetReady(operation)
                                      ? beginDrain(operation, leader)
                                      : Promise.unitPromise();
            case BLOCKED -> observedTarget(operation).isPresent()
                            ? createAccepted(config, operation, leader)
                            : Promise.unitPromise();
            case COMPLETE, DRAIN_UNCERTAIN, UNKNOWN -> Promise.unitPromise();
        };
    }

    /// What the placement reads of capacity (O3-3): the reservation of a node, through the view over the live store.
    private CapacityView capacity() {
        return CapacityView.overStore(store);
    }

    private boolean refusedTarget(CommunityPlacementOperationValue operation) {
        return capacity().reservation(operation.targetNode())
                       .filter(value -> value.phase() == AetherValue.CapacityReservationPhase.RELEASED
                                        && value.sourceName()
                                                .equals(operation.targetSource())
                                        && value.sourceBinding()
                                                .equals(operation.sourceBinding()))
                       .isPresent();
    }

    private boolean readinessExpired(ClusterBootstrapConfig config, CommunityPlacementOperationValue operation) {
        var timeout = config.sources()
                            .get(operation.targetSource())
                            .replacementCeiling()
                            .or(org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING)
                            .millis();

        return clock.getAsLong() - operation.phaseChangedAt() > timeout;
    }

    private Promise<Unit> beginCreate(ClusterBootstrapConfig config,
                                      CommunityPlacementOperationValue operation,
                                      LeaderValue leader) {
        if (store.get(new AetherKey.NodePlacementKey(operation.targetNode())).isPresent()) {
            return observedTarget(operation).isPresent()
                   ? createAccepted(config, operation, leader)
                   : uncertain(operation,
                               leader,
                               PlacementOperationPhase.BLOCKED,
                               "Reserved identity observed in a different location");
        }

        var requested = operation.withPhase(PlacementOperationPhase.CREATE_REQUESTED,
                                            leader,
                                            operation.detail(),
                                            clock.getAsLong());

        return transition(operation, requested).flatMap(accepted -> accepted && currentLeader().filter(leader::equals)
                                                                                             .isPresent()
                                                                    ? actuator.create(requested)
                                                                              .flatMap(_ -> createAccepted(config,
                                                                                                           requested,
                                                                                                           leader))
                                                                              .fold(result -> result.fold(cause -> cause instanceof CapacityControlledLifecycle.AdmissionFailure
                                                                                                                   ? deferCapacity(requested,
                                                                                                                                   leader,
                                                                                                                                   OperatorWarnings.recordedText(cause))
                                                                                                                   : definitiveRefusal(cause)
                                                                                                                     ? capacityRefused(config,
                                                                                                                                       requested,
                                                                                                                                       leader)
                                                                                                                     : uncertain(requested,
                                                                                                                                 leader,
                                                                                                                                 PlacementOperationPhase.CREATE_UNCERTAIN,
                                                                                                                                 OperatorWarnings.recordedText(cause)),
                                                                                                          Promise::success))
                                                                    : Promise.unitPromise());
    }

    private static boolean definitiveRefusal(org.pragmatica.lang.Cause cause) {
        return cause instanceof org.pragmatica.aether.environment.EnvironmentError.CapacityUnavailable || cause instanceof org.pragmatica.aether.environment.EnvironmentError.NodeCapExceeded;
    }

    /// rc6 f5c: the first location of `candidates` by [SourceRanking] (no deadline, no `max_nodes` counts: Lane B).
    /// With every new profile field at its default this is today's [#locationOrder()] first element.
    private Option<CommunityPlacement.Location> bestRanked(ClusterBootstrapConfig config,
                                                           List<CommunityPlacement.Location> candidates) {
        return Option.from(SourceRanking.rank(candidates,
                                              config.sources(),
                                              NodeRole.WORKER,
                                              SelectionRequest.selectionRequest(Option.none(),
                                                                                clock.getAsLong()),
                                              Option.none())
                                        .stream()
                                        .findFirst());
    }

    /// rc6 f5c §2.4: the unavailable locations whose discretionary share may spill to the others. A location whose
    /// source says `fallback = "forbid"` keeps its full share (it is provisioned only by its probe), so it is not spilled.
    private static java.util.Set<CommunityPlacement.Location> spillSet(ClusterBootstrapConfig config,
                                                                       java.util.Set<CommunityPlacement.Location> unavailable) {
        return unavailable.stream()
                          .filter(location -> !forbidsFallback(config, location))
                          .collect(Collectors.toSet());
    }

    private static boolean forbidsFallback(ClusterBootstrapConfig config, CommunityPlacement.Location location) {
        return Option.option(config.sources().get(location.source()))
                     .map(profile -> profile.fallback() == SourceFallback.FORBID)
                     .or(false);
    }

    static Comparator<CommunityPlacement.Location> locationOrder() {
        return Comparator.comparing(CommunityPlacement.Location::source).thenComparing(location -> location.zone()
                                                                                                           .or(""));
    }

    private static AetherKey.CommunityPlacementAvailabilityKey availabilityKey(String community,
                                                                               String source,
                                                                               Option<String> zone) {
        return new AetherKey.CommunityPlacementAvailabilityKey(community, source, zone);
    }

    private static Option<AetherValue.CommunityPlacementAvailabilityValue> availability(CommunityPlacement policy,
                                                                                        CommunityPlacement.Location location,
                                                                                        Map<AetherKey, AetherValue> snapshot) {
        return Option.option(snapshot.get(availabilityKey(policy.id(),
                                                          location.source(),
                                                          location.zone())))
                     .filter(AetherValue.CommunityPlacementAvailabilityValue.class::isInstance)
                     .map(AetherValue.CommunityPlacementAvailabilityValue.class::cast)
                     .filter(value -> value.policyIdentity()
                                           .equals(CommunityPlacementAvailability.policyIdentity(policy)));
    }

    private static boolean releasedRefusal(AetherValue.CommunityPlacementAvailabilityValue refusal,
                                           String source,
                                           Map<AetherKey, AetherValue> snapshot) {
        var capacity = CapacityView.overSnapshot(snapshot);

        return capacity.isAbsent(refusal.refusedNode()) || capacity.reservation(refusal.refusedNode())
                                                                   .filter(allocation -> allocation.phase() == AetherValue.CapacityReservationPhase.RELEASED
                                                                                         && allocation.sourceName()
                                                                                                      .equals(source)
                                                                                         && allocation.sourceBinding()
                                                                                                      .equals(refusal.sourceBinding()))
                                                                   .isPresent();
    }

    private static boolean unavailable(CommunityPlacement policy,
                                       CommunityPlacement.Location location,
                                       Option<String> binding,
                                       Map<AetherKey, AetherValue> snapshot) {
        return availability(policy, location, snapshot).filter(value -> binding.isEmpty() || binding.filter(value.sourceBinding()::equals)
                                                                                                    .isPresent() || !releasedRefusal(value,
                                                                                                                                     location.source(),
                                                                                                                                     snapshot))
                           .isPresent();
    }

    private boolean probeDue(CommunityPlacement policy,
                             CommunityPlacement.Location location,
                             Option<String> binding,
                             Map<AetherKey, AetherValue> snapshot) {
        return availability(policy, location, snapshot).filter(value -> clock.getAsLong() - value.refusedAt() >= CommunityPlacementAvailability.retryDelay(value.attempts()).millis())
                           .filter(value -> binding.filter(value.sourceBinding()::equals)
                                                   .isPresent())
                           .filter(value -> releasedRefusal(value,
                                                            location.source(),
                                                            snapshot))
                           .isPresent();
    }

    private Promise<Unit> capacityRefused(ClusterBootstrapConfig config,
                                          CommunityPlacementOperationValue operation,
                                          LeaderValue leader) {
        var reservation = capacity().reservation(operation.targetNode());

        if (reservation.filter(value -> value.phase() != AetherValue.CapacityReservationPhase.RELEASED || !value.sourceName()
                                                                                                                .equals(operation.targetSource()) || !value.sourceBinding()
                                                                                                                                                           .equals(operation.sourceBinding()))
                       .isPresent()) {
            return uncertain(operation,
                             leader,
                             PlacementOperationPhase.CREATE_UNCERTAIN,
                             "Definitive refusal has unresolved capacity accounting");
        }

        var policy = Option.option(config.communities().get(operation.communityId()));

        if (policy.isEmpty()) return Promise.unitPromise();

        var key = availabilityKey(operation.communityId(), operation.targetSource(), operation.targetZone());
        var before = store.getTyped(key, AetherValue.CommunityPlacementAvailabilityValue.class);
        var identity = CommunityPlacementAvailability.policyIdentity(policy.unwrap());
        int attempts = before.filter(value -> value.policyIdentity()
                                                   .equals(identity) && value.sourceBinding()
                                                                             .equals(operation.sourceBinding()))
                             .map(value -> Math.min(31,
                                                    value.attempts() + 1))
                             .or(1);
        var refused = new AetherValue.CommunityPlacementAvailabilityValue(identity,
                                                                          operation.sourceBinding(),
                                                                          operation.targetNode(),
                                                                          clock.getAsLong(),
                                                                          attempts);
        var completed = operation.withPhase(PlacementOperationPhase.COMPLETE,
                                            leader,
                                            "Provider definitively refused capacity; eligible discretionary capacity may fall back",
                                            clock.getAsLong());

        return commitAvailability(operation,
                                  completed,
                                  key,
                                  before,
                                  Option.some(refused),
                                  List.of(capacity().witness(operation.targetNode(),
                                                             reservation),
                                          new KVCommand.ReadWitness<AetherKey>(AetherKey.ClusterConfigKey.CURRENT,
                                                                               store.get(AetherKey.ClusterConfigKey.CURRENT)
                                                                                    .map(value -> (Object) value)))).onSuccess(accepted -> {
                                                                                                                                   if (accepted) escalation.accept(completed);
                                                                                                                               })
                                 .mapToUnit();
    }

    private Promise<Unit> createAccepted(ClusterBootstrapConfig config,
                                         CommunityPlacementOperationValue operation,
                                         LeaderValue leader) {
        var snapshot = aetherSnapshot();
        var key = availabilityKey(operation.communityId(), operation.targetSource(), operation.targetZone());
        var before = Option.option(snapshot.get(key))
                           .filter(AetherValue.CommunityPlacementAvailabilityValue.class::isInstance)
                           .map(AetherValue.CommunityPlacementAvailabilityValue.class::cast);
        var next = operation.withPhase(PlacementOperationPhase.AWAITING_READY, leader, "", clock.getAsLong());

        if (before.isEmpty()) return transition(operation, next).mapToUnit();

        if (before.filter(value -> releasedRefusal(value, operation.targetSource(), snapshot)).isEmpty()) {
            return uncertain(operation,
                             leader,
                             PlacementOperationPhase.BLOCKED,
                             "Earlier refused attempt has unresolved capacity accounting");
        }

        return commitAvailability(operation,
                                  next,
                                  key,
                                  before,
                                  Option.none(),
                                  List.of(CapacityView.overSnapshot(snapshot).witness(before.unwrap().refusedNode()))).mapToUnit();
    }

    private Promise<Boolean> commitAvailability(CommunityPlacementOperationValue before,
                                                CommunityPlacementOperationValue after,
                                                AetherKey.CommunityPlacementAvailabilityKey availabilityKey,
                                                Option<AetherValue.CommunityPlacementAvailabilityValue> expected,
                                                Option<AetherValue.CommunityPlacementAvailabilityValue> replacement,
                                                List<KVCommand.ReadWitness<AetherKey>> guards) {
        var key = new AetherKey.CommunityPlacementOperationKey(before.communityId());
        var id = UUID.randomUUID().toString();
        var mutations = List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                               Option.some(before),
                                                                               Option.some(after)),
                                new KVCommand.Mutation<AetherKey, AetherValue>(availabilityKey,
                                                                               expected.map(value -> value),
                                                                               replacement.map(value -> value)));
        // A failed create must never run COMPLETE's normal previous-worker removal side effect.
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key, id, after.issuer(), guards, mutations);

        return apply.apply(List.of(command))
                    .map(results -> accepted(results, id));
    }

    private Promise<Unit> deferCapacity(CommunityPlacementOperationValue operation, LeaderValue leader, String detail) {
        var deferred = operation.withPhase(PlacementOperationPhase.RESERVED, leader, detail, clock.getAsLong());

        return transition(operation, deferred).onSuccess(accepted -> {
                                                             if (accepted && !operation.detail()
                                                                                       .equals(detail)) {
                                                                 escalation.accept(deferred);
                                                             }
                                                         })
                         .mapToUnit();
    }

    private Promise<Unit> beginDrain(CommunityPlacementOperationValue operation, LeaderValue leader) {
        if (operation.previousNode().isEmpty()) {
            return transition(operation,
                              operation.withPhase(PlacementOperationPhase.COMPLETE, leader, "", clock.getAsLong())).mapToUnit();
        }

        if (operation.previousNode()
                     .filter(node -> store.getTyped(new AetherKey.ActivationDirectiveKey(node),
                                                    AetherValue.ActivationDirectiveValue.class)
                                          .filter(value -> value.role()
                                                                .equals(AetherValue.ActivationDirectiveValue.WORKER) && value.communityId()
                                                                                                                             .equals(operation.communityId()))
                                          .isPresent())
                     .isEmpty()) {
            return uncertain(operation,
                             leader,
                             PlacementOperationPhase.BLOCKED,
                             "Previous worker assignment changed before drain");
        }

        return actuator.retirementSafe(operation)
                       .flatMap(safe -> safe && targetReady(operation) && currentLeader().filter(leader::equals)
                                                                                       .isPresent()
                                        ? commitDrain(operation, leader)
                                        : retirementDelayed(operation, leader));
    }

    private Promise<Unit> retirementDelayed(CommunityPlacementOperationValue operation, LeaderValue leader) {
        return clock.getAsLong() - operation.phaseChangedAt() > drainTimeout.millis()
               ? uncertain(operation,
                           leader,
                           PlacementOperationPhase.READINESS_DELAYED,
                           "Previous worker evacuation is delayed; retirement safety proof is still required")
               : Promise.unitPromise();
    }

    /// The decision to retire the previous worker, and so the mint of its terminate ticket (#4284, design-4226 2.2): minted BEFORE the
    /// transition, because a mint after it would absorb a join learned while the decision commits.
    private Promise<Unit> commitDrain(CommunityPlacementOperationValue operation, LeaderValue leader) {
        var draining = operation.withPhase(PlacementOperationPhase.DRAIN_REQUESTED, leader, "", clock.getAsLong());
        var ticket = operation.previousNode().map(node -> actuator.gate()
                                                                  .decide(node,
                                                                          Option.none()));

        return transition(operation, draining).withSuccess(accepted -> holdTicket(accepted, operation, ticket))
                         .flatMap(accepted -> accepted && targetReady(operation) && currentLeader().filter(leader::equals)
                                                                                                 .isPresent()
                                              ? actuator.drain(draining)
                                              : Promise.unitPromise());
    }

    /// Held only for the accepted decision, under the operation's id: no other operation can use it, a later one of the same node included.
    @Contract
    private void holdTicket(boolean accepted, CommunityPlacementOperationValue operation, Option<ReapTicket> ticket) {
        ticket.filter(_ -> accepted).onPresent(minted -> drainTickets.put(operation.operationId(), minted));
    }

    /// The one place a held ticket is dropped: its operation is no longer active (completed, cleared by an operator, or superseded).
    @Contract
    private void dropSettledTickets(Map<AetherKey, AetherValue> snapshot) {
        drainTickets.keySet()
                    .retainAll(snapshot.values()
                                       .stream()
                                       .filter(CommunityPlacementOperationValue.class::isInstance)
                                       .map(CommunityPlacementOperationValue.class::cast)
                                       .filter(CommunityPlacementOperationValue::active)
                                       .map(CommunityPlacementOperationValue::operationId)
                                       .collect(Collectors.toSet()));
    }

    /// The ticket minted at the decision while its tenure lasts, otherwise the baseline of the current tenure (design-4226 2.2): a ticket of
    /// an ended tenure is refused for good and would wedge the operation. The baseline is not a new decision: it is incarnation `0`, so any
    /// join this tenure learned refuses it, one before a decision whose commit answer was lost included. A join learned only by an earlier
    /// tenure is not seen here; that needs the persisted incarnation pair (design-4226 P4).
    private ReapTicket terminateTicket(CommunityPlacementOperationValue operation, NodeId previous) {
        var baseline = actuator.gate().baseline(previous, Option.none());

        return Option.option(drainTickets.get(operation.operationId()))
                     .filter(held -> held.tenure() == baseline.tenure())
                     .or(baseline);
    }

    private Promise<Unit> terminatePrevious(CommunityPlacementOperationValue operation) {
        return operation.previousNode()
                        .fold(Promise::unitPromise,
                              previous -> actuator.terminate(operation,
                                                             terminateTicket(operation, previous)));
    }

    private Promise<Unit> beginTerminate(CommunityPlacementOperationValue operation, LeaderValue leader) {
        var terminating = operation.withPhase(PlacementOperationPhase.TERMINATING, leader, "", clock.getAsLong());

        return transition(operation, terminating).flatMap(accepted -> accepted && currentLeader().filter(leader::equals)
                                                                                               .isPresent()
                                                                      ? finishTermination(terminating, leader)
                                                                      : Promise.unitPromise());
    }

    private Promise<Unit> finishTermination(CommunityPlacementOperationValue operation, LeaderValue leader) {
        return actuator.previousInstanceExists(operation)
                       .flatMap(exists -> {
                                    if (currentLeader().filter(leader::equals)
                                                     .isEmpty()) {
                                        return Promise.unitPromise();
                                    }

                                    return exists
                                           ? terminateIfSafe(operation, leader)
                                           : transition(operation,
                                                        operation.withPhase(PlacementOperationPhase.COMPLETE,
                                                                            leader,
                                                                            "",
                                                                            clock.getAsLong())).mapToUnit();
                                });
    }

    /// A refused ticket fails the pass of this community only: the batch logs it and goes on, and the operation stays TERMINATING. Each later
    /// pass asks once more, until the previous instance is gone or a new tenure mints its baseline (until design-4226 P4 completes it).
    private Promise<Unit> terminateIfSafe(CommunityPlacementOperationValue operation, LeaderValue leader) {
        if (!targetReady(operation)) {
            return Promise.unitPromise();
        }

        return actuator.retirementSafe(operation)
                       .flatMap(safe -> safe && targetReady(operation) && currentLeader().filter(leader::equals)
                                                                                       .isPresent()
                                        ? terminatePrevious(operation)
                                        : Promise.unitPromise());
    }

    private Promise<Unit> uncertain(CommunityPlacementOperationValue operation,
                                    LeaderValue leader,
                                    PlacementOperationPhase phase,
                                    String reason) {
        if (operation.phase() == phase && operation.detail().equals(reason)) return Promise.unitPromise();

        var uncertain = operation.withPhase(phase, leader, reason, clock.getAsLong());

        return transition(operation, uncertain).onSuccess(accepted -> {
                                                              if (accepted) {
                                                                  escalation.accept(uncertain);
                                                                  reportParked(uncertain);
                                                              }
                                                          })
                         .mapToUnit();
    }

    private Option<AetherValue.NodePlacementValue> observedTarget(CommunityPlacementOperationValue operation) {
        return store.getTyped(new AetherKey.NodePlacementKey(operation.targetNode()),
                              AetherValue.NodePlacementValue.class)
                    .filter(value -> value.sourceName()
                                          .equals(operation.targetSource()))
                    .filter(value -> operation.targetZone()
                                              .fold(() -> true,
                                                    zone -> value.observedZone()
                                                                 .filter(zone::equals)
                                                                 .isPresent()));
    }

    private boolean targetReady(CommunityPlacementOperationValue operation) {
        if (operation.previousNode().filter(operation.targetNode()::equals).isPresent()) {
            return true;
        }

        return ready.test(operation.targetNode())
               && observedTarget(operation).isPresent()
               && store.getTyped(new AetherKey.ActivationDirectiveKey(operation.targetNode()),
                                 AetherValue.ActivationDirectiveValue.class)
                       .filter(value -> value.role()
                                             .equals(AetherValue.ActivationDirectiveValue.WORKER) && value.communityId()
                                                                                                          .equals(operation.communityId()))
                       .isPresent();
    }

    @Override
    public Promise<Boolean> onDrainCompleted(NodeId sender, String operationId) {
        return currentLeader().fold(() -> Promise.success(false),
                                    leader -> matchingDrain(sender, operationId).fold(() -> Promise.success(false),
                                                                                      operation -> switch (operation.phase()) {
                                                                                          case DRAINED, TERMINATING, COMPLETE -> Promise.success(true);
                                                                                          case DRAIN_REQUESTED, DRAIN_UNCERTAIN -> transition(operation,
                                                                                                                                              operation.withPhase(PlacementOperationPhase.DRAINED,
                                                                                                                                                                  leader,
                                                                                                                                                                  "",
                                                                                                                                                                  clock.getAsLong()));
                                                                                          default -> Promise.success(false);
                                                                                      }));
    }

    private Option<CommunityPlacementOperationValue> matchingDrain(NodeId sender, String operationId) {
        return Option.from(aetherSnapshot().values()
                                         .stream()
                                         .filter(CommunityPlacementOperationValue.class::isInstance)
                                         .map(CommunityPlacementOperationValue.class::cast)
                                         .filter(value -> value.operationId()
                                                               .equals(operationId) && value.previousNode()
                                                                                            .filter(sender::equals)
                                                                                            .isPresent())
                                         .findFirst());
    }

    private Promise<Boolean> transition(CommunityPlacementOperationValue before,
                                        CommunityPlacementOperationValue after) {
        return commit(after, Option.some(before), List.of()).onSuccess(accepted -> reportResumed(accepted, before, after));
    }

    /// #241: phases that need an operator unless the reconciler sees them resolve by itself. A drain acknowledgement that never came
    /// (DRAIN_UNCERTAIN, ended by a late acknowledgement) and a conflict the reconciler cannot resolve (BLOCKED, ended when the target is
    /// observed). The other uncertain phases wait on the provider and are not parked here.
    private static boolean isParkedPhase(PlacementOperationPhase phase) {
        return phase == PlacementOperationPhase.DRAIN_UNCERTAIN || phase == PlacementOperationPhase.BLOCKED;
    }

    @Contract
    private void reportParked(CommunityPlacementOperationValue operation) {
        if (isParkedPhase(operation.phase())) {
            OperatorWarnings.raise(LOG,
                                   warnings.get(),
                                   OperatorWarningCode.COMMUNITY_PLACEMENT_PARKED,
                                   operation.communityId(),
                                   "Community placement operation {} of community {} is parked in {} ({}). Target node {}, previous node {}. {}",
                                   operation.operationId(),
                                   operation.communityId(),
                                   operation.phase(),
                                   operation.detail(),
                                   operation.targetNode().id(),
                                   operation.previousNode().map(NodeId::id).or("none"),
                                   parkedAdvice(operation));
        }
    }

    private static String parkedAdvice(CommunityPlacementOperationValue operation) {
        var clear = "Verify both nodes at the provider, then clear it with: aether cluster clear-placement " + operation.communityId()
                  + " --reason <what you verified>. The clear removes and terminates nothing.";

        return operation.phase() == PlacementOperationPhase.DRAIN_UNCERTAIN
               ? "The previous node may or may not be drained; a late drain acknowledgement resumes the operation by itself. " + clear
               : "The operation resumes by itself when its target node is observed. " + clear;
    }

    @Contract
    private void reportResumed(boolean accepted,
                               CommunityPlacementOperationValue before,
                               CommunityPlacementOperationValue after) {
        if (accepted && isParkedPhase(before.phase()) && !isParkedPhase(after.phase())) {
            OperatorWarnings.raise(LOG,
                                   warnings.get(),
                                   OperatorWarningCode.COMMUNITY_PLACEMENT_RESUMED,
                                   before.communityId(),
                                   "Community placement operation {} of community {} left {} for {}",
                                   before.operationId(),
                                   before.communityId(),
                                   before.phase(),
                                   after.phase());
        }
    }

    @Override
    public Promise<ParkedClear> clearParked(String communityId, String operator, String reason) {
        return currentLeader().fold(() -> new ParkedClearRefusal.NotActive().<ParkedClear> promise(),
                                    leader -> operation(communityId).fold(() -> new ParkedClearRefusal.NoOperation(communityId).<ParkedClear> promise(),
                                                                          operation -> clearOn(operation,
                                                                                               leader,
                                                                                               operator,
                                                                                               reason)));
    }

    private Promise<ParkedClear> clearOn(CommunityPlacementOperationValue operation,
                                         LeaderValue leader,
                                         String operator,
                                         String reason) {
        return isParkedNow(operation)
               ? commitClear(operation, leader, operator, reason)
               : new ParkedClearRefusal.NotParked(operation.communityId(), operation.phase()).promise();
    }

    /// Parked now: in a parked phase and, for BLOCKED, with a target the reconciler has not observed (an observed target resumes by itself).
    private boolean isParkedNow(CommunityPlacementOperationValue operation) {
        return isParkedPhase(operation.phase()) && (operation.phase() != PlacementOperationPhase.BLOCKED || observedTarget(operation).isEmpty());
    }

    // The close is a single expected-value transaction on the operation: COMPLETE, with the operator and reason in its detail. It does not use
    // [#commit], whose COMPLETE removes the previous worker's directive and placement: a clear attests nothing about that worker, so it stays.
    private Promise<ParkedClear> commitClear(CommunityPlacementOperationValue operation,
                                             LeaderValue leader,
                                             String operator,
                                             String reason) {
        var cleared = operation.withPhase(PlacementOperationPhase.COMPLETE,
                                          leader,
                                          "Cleared by operator " + operator + ": " + reason,
                                          clock.getAsLong());
        var key = new AetherKey.CommunityPlacementOperationKey(operation.communityId());
        var id = UUID.randomUUID().toString();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                              id,
                                                                              leader,
                                                                              List.of(),
                                                                              List.of(new KVCommand.Mutation<>(key,
                                                                                                               Option.some(operation),
                                                                                                               Option.some(cleared))));

        return apply.apply(List.of(command))
                    .map(results -> accepted(results, id))
                    .flatMap(accepted -> accepted
                                         ? Promise.success(reportCleared(operation, operator, reason))
                                         : new ParkedClearRefusal.Changed(operation.communityId()).promise());
    }

    private ParkedClear reportCleared(CommunityPlacementOperationValue operation, String operator, String reason) {
        OperatorWarnings.raise(LOG,
                               warnings.get(),
                               OperatorWarningCode.COMMUNITY_PLACEMENT_CLEARED,
                               operation.communityId(),
                               "Community placement operation {} of community {} was cleared by operator {} ({}); it was {}, target node {}, previous node {}, both left as they were",
                               operation.operationId(),
                               operation.communityId(),
                               operator,
                               reason,
                               operation.phase(),
                               operation.targetNode().id(),
                               operation.previousNode().map(NodeId::id).or("none"));

        return ParkedClear.parkedClear(operation);
    }

    private Promise<Boolean> commit(CommunityPlacementOperationValue value,
                                    Option<CommunityPlacementOperationValue> expected,
                                    List<KVCommand.ReadWitness<AetherKey>> guards) {
        var key = new AetherKey.CommunityPlacementOperationKey(value.communityId());
        var id = UUID.randomUUID().toString();
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                      expected.map(previous -> previous),
                                                                      Option.some(value));
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        mutations.add(mutation);
        if (value.phase() == PlacementOperationPhase.COMPLETE) {
            value.previousNode().onPresent(node -> addCompletionRemovals(mutations, node));
        }

        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key, id, value.issuer(), guards, mutations);

        return apply.apply(List.of(command))
                    .map(results -> accepted(results, id));
    }

    /// 12 item 4b, #3828: the departure record leaves in the same transaction as the directive and the receipt (both absent under LEGACY, the
    /// receipt absent before its first issue), the record first, so the cluster FSM never sees a directive removed under a still-mirrored
    /// DEPARTED record. A COMPLETE refused once is retried by the next pass. The unit is read once by `retirementUnit`, and it is retired
    /// whole only while its record is DEPARTED (CTO rulings `4c533461f`, `5ca85aa4e`): an ADMITTED record belongs to a process that came back
    /// after the decision, so the record, the directive and the receipt stay. With NO record the COMPLETE carries no departure verdict: it
    /// removes the directive as before and leaves the receipt, and that worker's recorded departure retires record and receipt through the
    /// sweep (R3). The placement row leaves in every case.
    ///
    /// A departed WORKER's unit stays too (#3374): C17b is its one remover, with the observed rows, once the worker's stop bound has passed.
    ///
    /// State alone, not the first-read identity the B18/B19 retirement compares: the operation carries no read of the departure record to
    /// compare against, and the property protected is that no live identity is retired. A DEPARTED record of a newer epoch is still a departed
    /// identity (a process re-admitted and departed again between two passes), so retiring it removes nothing live, and its own authority
    /// stops once the unit is gone.
    @Contract
    private void addCompletionRemovals(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations, NodeId node) {
        var unit = retirementUnit(store::get, node);

        if (isDeparted(unit) && !unit.isDepartedWorker()) {
            mutations.addAll(unit.removals());
        } else if (unit.record().isEmpty()) {
            addRemoval(mutations, new AetherKey.ActivationDirectiveKey(node));
        }

        addRemoval(mutations, new AetherKey.NodePlacementKey(node));
    }

    private static boolean isDeparted(RetirementUnit unit) {
        return unit.record()
                   .filter(AetherValue.NodeDepartureValue.class::isInstance)
                   .map(AetherValue.NodeDepartureValue.class::cast)
                   .map(record -> record.state() == AetherValue.DepartureState.DEPARTED)
                   .or(false);
    }

    @Contract
    private void addRemoval(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations, AetherKey key) {
        store.get(key)
             .onPresent(value -> mutations.add(new KVCommand.Mutation<>(key,
                                                                        Option.some(value),
                                                                        Option.none())));
    }

    /// Beginning an operation is the autonomous act: the target size or a loss starts it. While auto-heal holds the community, none begins.
    private Promise<Unit> reserveUnlessHeld(ClusterBootstrapConfig config,
                                            CommunityPlacement policy,
                                            LeaderValue leader,
                                            Map<AetherKey, AetherValue> snapshot) {
        return autonomyHold.get()
                           .test(CommunityPlacementReconciler.holdSubject(policy.id()))
               ? Promise.unitPromise()
               : reserve(config, policy, leader, snapshot);
    }

    private Promise<Unit> reserve(ClusterBootstrapConfig config,
                                  CommunityPlacement policy,
                                  LeaderValue leader,
                                  Map<AetherKey, AetherValue> snapshot) {
        var members = communityMembers(snapshot, policy.id());

        if (policy.targetSize() == 0) {
            return Option.from(members.entrySet()
                                      .stream()
                                      .sorted(Map.Entry.comparingByKey(Comparator.comparing(NodeId::id)))
                                      .findFirst()).fold(() -> markDissolved(policy.id(), leader, snapshot),
                                                         member -> reserveRetirement(config,
                                                                                     policy,
                                                                                     leader,
                                                                                     snapshot,
                                                                                     member));
        }

        var bindings = policy.locations()
                             .stream()
                             .collect(Collectors.toMap(Function.identity(),
                                                       location -> actuator.sourceBinding(config.sources()
                                                                                                .get(location.source())
                                                                                                .name())));
        var unavailable = policy.locations()
                                .stream()
                                .filter(location -> unavailable(policy,
                                                                location,
                                                                bindings.get(location).option(),
                                                                snapshot))
                                .collect(Collectors.toSet());
        var spill = spillSet(config, unavailable);
        var effective = CommunityPlacementAvailability.effectiveCounts(policy, spill);
        var ordinary = bestRanked(config,
                                  policy.locations()
                                        .stream()
                                        .filter(location -> !unavailable.contains(location))
                                        .filter(location -> matching(members, location).size() < effective.get(location))
                                        .toList()).toOptional();
        var probe = ordinary.isPresent()
                    ? java.util.Optional.<CommunityPlacement.Location> empty()
                    : bestRanked(config,
                                 policy.locations()
                                       .stream()
                                       .filter(unavailable::contains)
                                       .filter(location -> probeDue(policy,
                                                                    location,
                                                                    bindings.get(location).option(),
                                                                    snapshot))
                                       .filter(location -> matching(members, location).size() < policy.desiredCounts()
                                                                                                      .get(location))
                                       .toList()).toOptional();
        var probingSpill = new HashSet<>(spill);

        probe.ifPresent(probingSpill::remove);
        var desired = CommunityPlacementAvailability.effectiveCounts(policy, probingSpill);
        var deficit = ordinary.isPresent()
                      ? ordinary
                      : probe;
        var shielded = protectedNodes.get().get();
        var surge = surgeNodes.get().get();
        var counted = members.entrySet()
                             .stream()
                             .filter(entry -> !surge.contains(entry.getKey()))
                             .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        var previous = members.entrySet()
                              .stream()
                              .filter(entry -> !shielded.contains(entry.getKey()))
                              .filter(entry -> policy.locations()
                                                     .stream()
                                                     .noneMatch(location -> matches(entry.getValue(),
                                                                                    location)) || policy.locations()
                                                                                                        .stream()
                                                                                                        .filter(location -> matches(entry.getValue(),
                                                                                                                                    location))
                                                                                                        .anyMatch(location -> matching(counted,
                                                                                                                                       location).size() > desired.get(location)))
                              .sorted(Map.Entry.comparingByKey(Comparator.comparing(NodeId::id)))
                              .findFirst();

        if (deficit.isEmpty()) {
            if (!unavailable.isEmpty()) return Promise.unitPromise();

            return previous.map(entry -> reserveReduction(config, policy, leader, snapshot, members, entry))
                           .orElseGet(Promise::unitPromise);
        }

        if (!hasCapacity(config, snapshot)) {
            return Promise.unitPromise();
        }

        var destination = deficit.get();
        var id = UUID.randomUUID().toString();
        var target = new NodeId("placement-" + id);

        return bindings.get(destination)
                       .fold(cause -> cause.promise(),
                             binding -> reserveOperation(config,
                                                         policy,
                                                         leader,
                                                         snapshot,
                                                         destination,
                                                         Option.from(previous),
                                                         id,
                                                         target,
                                                         binding));
    }

    private Promise<Unit> reserveRetirement(ClusterBootstrapConfig config,
                                            CommunityPlacement policy,
                                            LeaderValue leader,
                                            Map<AetherKey, AetherValue> snapshot,
                                            Map.Entry<NodeId, AetherValue.NodePlacementValue> previous) {
        var source = org.pragmatica.aether.environment.SourceName.sourceNameOrDefault(previous.getValue().sourceName());

        return actuator.sourceBinding(source)
                       .fold(cause -> cause.promise(),
                             binding -> {
                                 var value = new CommunityPlacementOperationValue(UUID.randomUUID().toString(),
                                                                                  policy.id(),
                                                                                  previous.getKey(),
                                                                                  source.value(),
                                                                                  previous.getValue().observedZone(),
                                                                                  binding,
                                                                                  Option.some(previous.getKey()),
                                                                                  source.value(),
                                                                                  PlacementOperationPhase.AWAITING_READY,
                                                                                  leader,
                                                                                  clock.getAsLong(),
                                                                                  clock.getAsLong(),
                                                                                  "Community retirement");

                                 return commit(value,
                                               operation(policy.id()),
                                               reservationGuards(config, snapshot)).mapToUnit();
                             });
    }

    private Promise<Unit> markDissolved(String communityId, LeaderValue leader, Map<AetherKey, AetherValue> snapshot) {
        var key = new AetherKey.CommunityKey(communityId);

        return store.getTyped(key, AetherValue.CommunityValue.class)
                    .fold(Promise::unitPromise,
                          before -> {
                              var after = new AetherValue.CommunityValue(before.sourceName(),
                                                                         before.role(),
                                                                         0,
                                                                         org.pragmatica.aether.slice.kvstore.CommunityState.DISSOLVED,
                                                                         before.createdAt(),
                                                                         Option.some(clock.getAsLong()));
                              var id = UUID.randomUUID().toString();
                              var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                                    id,
                                                                                                    leader,
                                                                                                    reservationGuardsFromSnapshot(snapshot),
                                                                                                    List.of(new KVCommand.Mutation<>(key,
                                                                                                                                     Option.some(before),
                                                                                                                                     Option.some(after))));

                              return apply.apply(List.of(command))
                                          .flatMap(results -> results.stream()
                                                                     .filter(KVCommand.TransactionResult.class::isInstance)
                                                                     .map(KVCommand.TransactionResult.class::cast)
                                                                     .anyMatch(result -> result.transactionId()
                                                                                               .equals(id) && result.accepted())
                                                              ? Promise.unitPromise()
                                                              : HierarchyStateWriter.Refusal.CONFLICT.promise());
                          });
    }

    private List<KVCommand.ReadWitness<AetherKey>> reservationGuardsFromSnapshot(Map<AetherKey, AetherValue> snapshot) {
        var guards = new ArrayList<KVCommand.ReadWitness<AetherKey>>();

        guards.add(new KVCommand.ReadWitness<>(AetherKey.ClusterConfigKey.CURRENT,
                                               Option.option(snapshot.get(AetherKey.ClusterConfigKey.CURRENT))));
        snapshot.forEach((key, value) -> {
            if (key instanceof AetherKey.CommunityPlacementOperationKey) {
                guards.add(new KVCommand.ReadWitness<>(key, Option.some(value)));
            }
        });

        return guards;
    }

    private Promise<Unit> reserveReduction(ClusterBootstrapConfig config,
                                           CommunityPlacement policy,
                                           LeaderValue leader,
                                           Map<AetherKey, AetherValue> snapshot,
                                           Map<NodeId, AetherValue.NodePlacementValue> members,
                                           Map.Entry<NodeId, AetherValue.NodePlacementValue> previous) {
        var survivor = members.entrySet()
                              .stream()
                              .filter(entry -> !entry.getKey()
                                                     .equals(previous.getKey())
                                               && ready.test(entry.getKey())
                                               && policy.locations()
                                                        .stream()
                                                        .anyMatch(location -> matches(entry.getValue(),
                                                                                      location)))
                              .sorted(Map.Entry.comparingByKey(Comparator.comparing(NodeId::id)))
                              .findFirst();

        if (survivor.isEmpty()) {
            return Promise.unitPromise();
        }

        var target = survivor.get();

        return actuator.sourceBinding(config.sources().get(target.getValue().sourceName()).name())
                       .fold(cause -> cause.promise(),
                             binding -> {
                                 var value = new CommunityPlacementOperationValue(UUID.randomUUID().toString(),
                                                                                  policy.id(),
                                                                                  target.getKey(),
                                                                                  target.getValue().sourceName(),
                                                                                  target.getValue().observedZone(),
                                                                                  binding,
                                                                                  Option.some(previous.getKey()),
                                                                                  previous.getValue().sourceName(),
                                                                                  PlacementOperationPhase.AWAITING_READY,
                                                                                  leader,
                                                                                  clock.getAsLong(),
                                                                                  clock.getAsLong(),
                                                                                  "Scale down");

                                 return commit(value,
                                               operation(policy.id()),
                                               reservationGuards(config, snapshot)).mapToUnit();
                             });
    }

    private Promise<Unit> reserveOperation(ClusterBootstrapConfig config,
                                           CommunityPlacement policy,
                                           LeaderValue leader,
                                           Map<AetherKey, AetherValue> snapshot,
                                           CommunityPlacement.Location destination,
                                           Option<Map.Entry<NodeId, AetherValue.NodePlacementValue>> previous,
                                           String id,
                                           NodeId target,
                                           String binding) {
        var value = new CommunityPlacementOperationValue(id,
                                                         policy.id(),
                                                         target,
                                                         destination.source(),
                                                         destination.zone(),
                                                         binding,
                                                         previous.map(Map.Entry::getKey),
                                                         previous.map(entry -> entry.getValue()
                                                                                    .sourceName()).or(""),
                                                         PlacementOperationPhase.RESERVED,
                                                         leader,
                                                         clock.getAsLong(),
                                                         clock.getAsLong(),
                                                         "");
        var guards = reservationGuards(config, snapshot);

        value.previousNode()
             .onPresent(node -> {
                            var activation = new AetherKey.ActivationDirectiveKey(node);
                            var placement = new AetherKey.NodePlacementKey(node);

                            guards.add(new KVCommand.ReadWitness<>(activation,
                                                                   Option.option(snapshot.get(activation))));
                            guards.add(new KVCommand.ReadWitness<>(placement,
                                                                   Option.option(snapshot.get(placement))));
                        });

        return commit(value, operation(policy.id()), guards).mapToUnit();
    }

    private List<KVCommand.ReadWitness<AetherKey>> reservationGuards(ClusterBootstrapConfig config,
                                                                     Map<AetherKey, AetherValue> snapshot) {
        var guards = new ArrayList<KVCommand.ReadWitness<AetherKey>>();

        guards.add(new KVCommand.ReadWitness<>(AetherKey.ClusterConfigKey.CURRENT,
                                               Option.option(snapshot.get(AetherKey.ClusterConfigKey.CURRENT))));
        for (var community : config.communities().keySet()) {
            var key = new AetherKey.CommunityPlacementOperationKey(community);

            guards.add(new KVCommand.ReadWitness<>(key,
                                                   Option.option(snapshot.get(key))));
            for (var location : config.communities().get(community).locations()) {
                var availabilityKey = availabilityKey(community, location.source(), location.zone());

                guards.add(new KVCommand.ReadWitness<>(availabilityKey,
                                                       Option.option(snapshot.get(availabilityKey)).map(value -> (Object) value)));
                if (snapshot.get(availabilityKey) instanceof AetherValue.CommunityPlacementAvailabilityValue refusal) {
                    guards.add(CapacityView.overSnapshot(snapshot).witness(refusal.refusedNode()));
                }
            }
        }

        return guards;
    }

    private boolean hasCapacity(ClusterBootstrapConfig config, Map<AetherKey, AetherValue> snapshot) {
        var nodes = new HashSet<>(admittedNodes.get());
        var capacity = CapacityView.overSnapshot(snapshot);

        snapshot.keySet()
                .stream()
                .filter(_ -> !capacity.hasLedger())
                .filter(AetherKey.NodePlacementKey.class::isInstance)
                .map(AetherKey.NodePlacementKey.class::cast)
                .map(AetherKey.NodePlacementKey::nodeId)
                .forEach(nodes::add);
        capacity.reservedNodes().forEach(nodes::add);
        snapshot.values()
                .stream()
                .filter(CommunityPlacementOperationValue.class::isInstance)
                .map(CommunityPlacementOperationValue.class::cast)
                .filter(CommunityPlacementOperationValue::active)
                .map(CommunityPlacementOperationValue::targetNode)
                .forEach(nodes::add);

        return nodes.size() < fleetLimit.getAsInt();
    }

    private static Map<NodeId, AetherValue.NodePlacementValue> communityMembers(Map<AetherKey, AetherValue> snapshot,
                                                                                String community) {
        return snapshot.entrySet()
                       .stream()
                       .filter(entry -> entry.getKey() instanceof AetherKey.ActivationDirectiveKey
                                        && entry.getValue() instanceof AetherValue.ActivationDirectiveValue directive
                                        && directive.role()
                                                    .equals(AetherValue.ActivationDirectiveValue.WORKER)
                                        && directive.communityId()
                                                    .equals(community))
                       .map(entry -> ((AetherKey.ActivationDirectiveKey) entry.getKey()).nodeId())
                       .filter(node -> snapshot.get(new AetherKey.NodePlacementKey(node)) instanceof AetherValue.NodePlacementValue)
                       .collect(Collectors.toMap(Function.identity(),
                                                 node -> (AetherValue.NodePlacementValue) snapshot.get(new AetherKey.NodePlacementKey(node))));
    }

    private static List<NodeId> matching(Map<NodeId, AetherValue.NodePlacementValue> members,
                                         CommunityPlacement.Location location) {
        return members.entrySet()
                      .stream()
                      .filter(entry -> matches(entry.getValue(),
                                               location))
                      .map(Map.Entry::getKey)
                      .toList();
    }

    private static boolean matches(AetherValue.NodePlacementValue observed, CommunityPlacement.Location desired) {
        return observed.sourceName()
                       .equals(desired.source()) && desired.zone()
                                                           .fold(() -> true,
                                                                 zone -> observed.observedZone()
                                                                                 .filter(zone::equals)
                                                                                 .isPresent());
    }
}
