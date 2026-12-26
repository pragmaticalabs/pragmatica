// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.config.cluster.SourceType;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeleteRefusal;
import org.pragmatica.aether.environment.*;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// One capacity admission boundary for core replacement, legacy scaling and community movement.
/// Provider failures retain their reservations: absence of an acknowledgement is not absence of a VM.
public record CapacityControlledLifecycle(NodeLifecycleManager delegate,
                                          NodeId self,
                                          KVStore<AetherKey, AetherValue> store,
                                          Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                          BooleanSupplier activeLeader,
                                          IntSupplier limit,
                                          AtomicBoolean initializing,
                                          Set<InventorySource> inventoried,
                                          AtomicBoolean inventoryReconciling,
                                          Set<String> activeSources,
                                          ConcurrentHashMap<String, AtomicInteger> inventoryCursors,
                                          ConcurrentHashMap<NodeId, SourceName> undispatched,
                                          ConcurrentHashMap<NodeId, DispatchStamp> dispatchStamps,
                                          ConcurrentHashMap<NodeId, AtomicInteger> dispatchMisses,
                                          ConcurrentHashMap<NodeId, Long> unmatchedSince,
                                          AtomicBoolean leading,
                                          LeadershipGeneration leadershipGeneration,
                                          Object monitor,
                                          AtomicReference<OperatorWarningSink> warningSink,
                                          AtomicReference<ClusterTopologyManager.OrderedDrains> orderedDrains,
                                          LongSupplier clock,
                                          TimeSpan ceiling,
                                          LongSupplier nanoClock,
                                          TimeSpan applyTimeout) implements NodeLifecycleManager, FencePort {
    private static final Logger log = LoggerFactory.getLogger(CapacityControlledLifecycle.class);

    public static CapacityControlledLifecycle capacityControlledLifecycle(NodeLifecycleManager delegate,
                                                                          NodeId self,
                                                                          KVStore<AetherKey, AetherValue> store,
                                                                          Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                                          BooleanSupplier activeLeader,
                                                                          IntSupplier limit) {
        return capacityControlledLifecycle(delegate,
                                           self,
                                           store,
                                           apply,
                                           activeLeader,
                                           limit,
                                           SourceProfile.DEFAULT_REPLACEMENT_CEILING);
    }

    /// `ceiling` bounds how long one admission, or one fleet inventory initialization, may hold its slot: the per-source default ceiling
    /// of a replacement, ten minutes. A hung provider call must not hold a source binding, or the initialization flag, for ever.
    static CapacityControlledLifecycle capacityControlledLifecycle(NodeLifecycleManager delegate,
                                                                   NodeId self,
                                                                   KVStore<AetherKey, AetherValue> store,
                                                                   Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                                   BooleanSupplier activeLeader,
                                                                   IntSupplier limit,
                                                                   TimeSpan ceiling) {
        return capacityControlledLifecycle(delegate,
                                           self,
                                           store,
                                           apply,
                                           activeLeader,
                                           limit,
                                           ceiling,
                                           System::currentTimeMillis);
    }

    /// `clock` (epoch milliseconds) times the grace an earlier-term allocation is given before it can be released.
    static CapacityControlledLifecycle capacityControlledLifecycle(NodeLifecycleManager delegate,
                                                                   NodeId self,
                                                                   KVStore<AetherKey, AetherValue> store,
                                                                   Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                                   BooleanSupplier activeLeader,
                                                                   IntSupplier limit,
                                                                   TimeSpan ceiling,
                                                                   LongSupplier clock) {
        return capacityControlledLifecycle(delegate,
                                           self,
                                           store,
                                           apply,
                                           activeLeader,
                                           limit,
                                           ceiling,
                                           clock,
                                           System::nanoTime,
                                           ProtocolConfig.DEFAULT_APPLY_TIMEOUT);
    }

    /// `nanoClock` is the monotonic clock of the fence's elapsed check: it is not `clock`, whose epoch milliseconds a wall-clock step
    /// could move backwards, disabling the check, or forwards, refusing healthy effects. `applyTimeout` is the consensus engine's own
    /// apply deadline: the fence refuses a witness accepted more than that after submit, so the node-side window equals the engine's.
    static CapacityControlledLifecycle capacityControlledLifecycle(NodeLifecycleManager delegate,
                                                                   NodeId self,
                                                                   KVStore<AetherKey, AetherValue> store,
                                                                   Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                                   BooleanSupplier activeLeader,
                                                                   IntSupplier limit,
                                                                   TimeSpan ceiling,
                                                                   LongSupplier clock,
                                                                   LongSupplier nanoClock,
                                                                   TimeSpan applyTimeout) {
        return new CapacityControlledLifecycle(delegate,
                                               self,
                                               store,
                                               apply,
                                               activeLeader,
                                               limit,
                                               new AtomicBoolean(),
                                               ConcurrentHashMap.newKeySet(),
                                               new AtomicBoolean(),
                                               new HashSet<>(),
                                               new ConcurrentHashMap<>(),
                                               new ConcurrentHashMap<>(),
                                               new ConcurrentHashMap<>(),
                                               new ConcurrentHashMap<>(),
                                               new ConcurrentHashMap<>(),
                                               new AtomicBoolean(),
                                               LeadershipGeneration.leadershipGeneration(),
                                               new Object(),
                                               new AtomicReference<>(OperatorWarningSink.logOnly()),
                                               new AtomicReference<>(ClusterTopologyManager.OrderedDrains.NONE),
                                               clock,
                                               ceiling,
                                               nanoClock,
                                               applyTimeout);
    }

    /// The same lifecycle, sharing every piece of state, with the consensus `applyTimeout` the fence's elapsed check uses: the node
    /// assembly passes the value the engine was built with (read once at boot, on both sides). The `monitor` is shared too, so every
    /// instance over one store serialises on one lock.
    public CapacityControlledLifecycle withApplyTimeout(TimeSpan timeout) {
        return new CapacityControlledLifecycle(delegate,
                                               self,
                                               store,
                                               apply,
                                               activeLeader,
                                               limit,
                                               initializing,
                                               inventoried,
                                               inventoryReconciling,
                                               activeSources,
                                               inventoryCursors,
                                               undispatched,
                                               dispatchStamps,
                                               dispatchMisses,
                                               unmatchedSince,
                                               leading,
                                               leadershipGeneration,
                                               monitor,
                                               warningSink,
                                               orderedDrains,
                                               clock,
                                               ceiling,
                                               nanoClock,
                                               timeout);
    }

    public enum AdmissionFailure implements org.pragmatica.lang.Cause {
        CAPACITY_UNAVAILABLE,
        INVENTORY_UNAVAILABLE,
        NO_READY_PEERS,
        INACTIVE_AUTHORITY,
        INVALID_CONFIGURATION;
        @Override
        public String message() {
            return switch (this) {
                case CAPACITY_UNAVAILABLE -> "Capacity or source admission unavailable; no provider create was dispatched";
                case INVENTORY_UNAVAILABLE -> "Complete inventory is unavailable; no provider create was dispatched";
                case NO_READY_PEERS -> "No ready core seed peers; no provider create was dispatched";
                case INACTIVE_AUTHORITY -> "Active core authority is unavailable; no provider create was dispatched";
                case INVALID_CONFIGURATION -> "Provisioning configuration is invalid; no provider create was dispatched";
            };
        }
    }

    /// One continuing-inventory pass over the configured sources, single-flight: adopts what each source lists and confirms the absence of
    /// allocations it listed before, releasing their capacity. A pass that cannot list a source leaves that source's allocations as they are.
    @Override
    public Promise<Unit> reconcileInventory() {
        if (leader().isEmpty() || !inventoryReconciling.compareAndSet(false, true)) return Promise.unitPromise();

        return configuredInventory().fold(this::releaseInventoryPass);
    }

    /// The flag is released BEFORE the pass's result is delivered: `onResultRun` runs its action after the result is visible to waiters, so
    /// a caller that retries at once could still find the pass in progress.
    private Promise<Unit> releaseInventoryPass(Result<Unit> result) {
        inventoryReconciling.set(false);
        forgetResolvedDispatches();

        return result.async();
    }

    /// The per-node dispatch memory outlives nothing: a node whose reservation is no longer DISPATCHED has nothing left to examine.
    @Contract
    private void forgetResolvedDispatches() {
        var current = reservations();

        dispatchStamps.keySet().removeIf(node -> !isDispatched(current, node));
        unmatchedSince.keySet().removeIf(node -> !isDispatched(current, node));
        dispatchMisses.keySet().removeIf(node -> !isDispatched(current, node));
    }

    private static boolean isDispatched(Map<NodeId, CapacityReservationValue> reservations, NodeId node) {
        return Option.option(reservations.get(node))
                     .filter(value -> value.phase() == CapacityReservationPhase.DISPATCHED)
                     .isPresent();
    }

    private Promise<Unit> configuredInventory() {
        return store.getTyped(AetherKey.ClusterConfigKey.CURRENT, AetherValue.ClusterConfigValue.class)
                    .fold(Promise::unitPromise,
                          config -> inventorySources(config).async()
                                                    .flatMap(this::reconcileSources));
    }

    private Promise<Unit> reconcileSources(List<InventorySource> sources) {
        return ReconciliationBatch.reconcile(sources,
                                             4,
                                             TimeSpan.timeSpan(30).seconds(),
                                             this::reconcileSource,
                                             (source, cause) -> log.warn("Capacity inventory for {} deferred: {}",
                                                                         source.source(),
                                                                         cause.message()));
    }

    /// The continuing pass lists the source under this instance's leadership and counts it inventoried (the same mark an admission's
    /// inventory sets): a new leader that has admitted nothing yet must still be able to tell which sources it has seen, or the
    /// allocations an earlier term left behind could never be examined.
    private Promise<Unit> reconcileSource(InventorySource inventory) {
        return SourceName.sourceName(inventory.source())
                         .async()
                         .flatMap(source -> delegate.sourceBinding(source)
                                                    .async()
                                                    .flatMap(binding -> listAndMark(inventory, source, binding).flatMap(instances -> confirmMissing(source,
                                                                                                                                                    binding,
                                                                                                                                                    instances))));
    }

    private Promise<Unit> confirmMissing(SourceName source, String binding, List<InstanceInfo> instances) {
        var observed = instances.stream()
                                .map(instance -> observedNode(instance, source))
                                .collect(Collectors.toUnmodifiableSet());
        var missing = reservations().entrySet()
                                  .stream()
                                  .filter(entry -> entry.getValue()
                                                        .sourceName()
                                                        .equals(source.value()))
                                  .filter(entry -> entry.getValue()
                                                        .sourceBinding()
                                                        .equals(binding))
                                  .filter(entry -> entry.getValue()
                                                        .phase() == CapacityReservationPhase.OBSERVED)
                                  .filter(entry -> !observed.contains(entry.getKey()))
                                  .map(Map.Entry::getKey)
                                  .sorted(Comparator.comparing(NodeId::id))
                                  .toList();

        return ReconciliationBatch.reconcile(nextMissing(binding, missing),
                                             4,
                                             TimeSpan.timeSpan(10).seconds(),
                                             node -> instancesForNode(node, source, binding).mapToUnit(),
                                             (node, cause) -> log.warn("Capacity absence confirmation for {} deferred: {}",
                                                                       node,
                                                                       cause.message()))
                                  .flatMap(_ -> confirmDispatches(source, binding, observed));
    }

    /// Consecutive provider answers that must show no instance before an earlier term's DISPATCHED allocation is released.
    static final int ABSENCE_CONFIRMATIONS = 3;

    /// A DISPATCHED allocation is an uncertain create. One this leader dispatched itself since it last gained leadership, and younger than
    /// the create ceiling, is in flight and is not touched. Any other (written before that, older than the ceiling, another node's, or from
    /// a restarted process) is examined once this instance has inventoried every committed source: its instance is adopted when a lookup
    /// shows it, and it is released only after [#ABSENCE_CONFIRMATIONS] consecutive misses AND a grace of the create ceiling since this
    /// leader first found it unmatched, so a slow cloud boot is never released mid-boot. The same bounded lanes as the OBSERVED absence
    /// confirmation.
    private Promise<Unit> confirmDispatches(SourceName source, String binding, Set<NodeId> observed) {
        return activation().filter(_ -> allSourcesInventoried())
                         .fold(Promise::unitPromise,
                               current -> confirmEarlierTermDispatches(source,
                                                                       binding,
                                                                       staleDispatches(source,
                                                                                       binding,
                                                                                       observed,
                                                                                       current.generation())));
    }

    /// Fail-safe: a configuration that cannot be read, or none committed with an incomplete ledger, is not "every source inventoried".
    boolean allSourcesInventoried() {
        return unseenSources(configuration()).fold(_ -> false, List::isEmpty);
    }

    private List<NodeId> staleDispatches(SourceName source, String binding, Set<NodeId> observed, long generation) {
        var now = clock.getAsLong();

        return reservations().entrySet()
                           .stream()
                           .filter(entry -> entry.getValue()
                                                 .sourceName()
                                                 .equals(source.value()))
                           .filter(entry -> entry.getValue()
                                                 .sourceBinding()
                                                 .equals(binding))
                           .filter(entry -> entry.getValue()
                                                 .phase() == CapacityReservationPhase.DISPATCHED)
                           .filter(entry -> !observed.contains(entry.getKey()))
                           .filter(entry -> isUnmatchedDispatch(entry.getKey(),
                                                                generation,
                                                                now))
                           .map(Map.Entry::getKey)
                           .sorted(Comparator.comparing(NodeId::id))
                           .toList();
    }

    /// When and under which leadership generation this process dispatched a create.
    public record DispatchStamp(long generation, long at) {}

    /// The leadership generation decides only whether a dispatch is this leadership's own; the create ceiling bounds EVERY dispatch. An
    /// allocation this process does not remember, one from an earlier generation, and an own one older than the ceiling (a provider call
    /// that never resolved, an uncertain failure, an interlude of another leader this instance never observed) all enter the absence
    /// confirmation.
    private boolean isUnmatchedDispatch(NodeId node, long generation, long now) {
        return Option.option(dispatchStamps.get(node)).fold(() -> true,
                                                            stamp -> stamp.generation() < generation || now - stamp.at() >= ceiling.millis());
    }

    private Promise<Unit> confirmEarlierTermDispatches(SourceName source, String binding, List<NodeId> stale) {
        return ReconciliationBatch.reconcile(nextMissing(binding + "#dispatched", stale),
                                             4,
                                             TimeSpan.timeSpan(10).seconds(),
                                             node -> confirmEarlierTermDispatch(node, source, binding),
                                             (node, cause) -> log.warn("Absence confirmation of earlier-term dispatch {} deferred: {}",
                                                                       node,
                                                                       cause.message()));
    }

    private Promise<Unit> confirmEarlierTermDispatch(NodeId node, SourceName source, String binding) {
        return delegate.instancesForNode(node, source, binding)
                       .flatMap(instances -> afterDispatchLookup(node, source, binding, instances));
    }

    private Promise<Unit> afterDispatchLookup(NodeId node,
                                              SourceName source,
                                              String binding,
                                              List<InstanceInfo> instances) {
        return instances.isEmpty()
               ? absentDispatch(node, source, binding)
               : seenDispatch(node, source, binding, instances);
    }

    /// A sighting restarts the count before the adoption is attempted, so "consecutive" holds even when the adoption commit is refused.
    private Promise<Unit> seenDispatch(NodeId node, SourceName source, String binding, List<InstanceInfo> instances) {
        dispatchMisses.remove(node);
        unmatchedSince.remove(node);

        return observeBound(instances, source, binding);
    }

    private Promise<Unit> absentDispatch(NodeId node, SourceName source, String binding) {
        var now = clock.getAsLong();
        var since = unmatchedSince.computeIfAbsent(node, _ -> now);
        var misses = dispatchMisses.computeIfAbsent(node, _ -> new AtomicInteger()).incrementAndGet();

        return misses >= ABSENCE_CONFIRMATIONS && now - since >= ceiling.millis()
               ? releaseAbsentDispatch(node, source, binding)
               : Promise.unitPromise();
    }

    /// Same release as a definitive provider refusal: the no-create evidence first, then the slot.
    private Promise<Unit> releaseAbsentDispatch(NodeId node, SourceName source, String binding) {
        return recordRefusal(node, source, binding).flatMap(_ -> releaseRefusal(node, source, binding))
                            .onSuccess(_ -> announceAbsentDispatch(node, source));
    }

    @Contract
    private void announceAbsentDispatch(NodeId node, SourceName source) {
        dispatchMisses.remove(node);
        unmatchedSince.remove(node);
        log.warn("Capacity allocation of {} on source {} released: no instance of its uncertain create was found ({})",
                 node.id(),
                 source.value(),
                 dispatchTime(node));
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.CAPACITY_DISPATCH_RELEASED,
                               node.id(),
                               "The uncertain create of {} on source {} ({}) was not confirmed: no provider listing or lookup showed an instance in {} consecutive passes over the create ceiling, so its allocation was released; a VM the provider created but that never joined may still exist: look for it at the provider",
                               node.id(),
                               source.value(),
                               dispatchTime(node),
                               ABSENCE_CONFIRMATIONS);
    }

    /// When this process dispatched the create, so that an operator knows the window to look in at the provider; unknown for an
    /// allocation an earlier leader (or a restarted process) dispatched.
    private String dispatchTime(NodeId node) {
        return Option.option(dispatchStamps.get(node))
                     .map(stamp -> "dispatched at " + Instant.ofEpochMilli(stamp.at()))
                     .or("dispatch time unknown (earlier leader)");
    }

    @Override
    public Unit setOperatorWarningSink(OperatorWarningSink sink) {
        warningSink.set(sink);

        return Unit.unit();
    }

    @Override
    public Unit setOrderedDrains(ClusterTopologyManager.OrderedDrains drains) {
        orderedDrains.set(drains);

        return Unit.unit();
    }

    private List<NodeId> nextMissing(String binding, List<NodeId> missing) {
        if (missing.size() <= 32) return missing;

        var cursor = inventoryCursors.computeIfAbsent(binding, _ -> new AtomicInteger());
        var start = Math.floorMod(cursor.getAndAdd(32), missing.size());

        return IntStream.range(0, 32)
                        .mapToObj(offset -> missing.get((start + offset) % missing.size()))
                        .toList();
    }

    @Override
    public Map<NodeId, CapacityReservationPhase> allocatedNodes(String role) {
        return allocatedNodes(role, _ -> true);
    }

    @Override
    public Map<NodeId, CapacityReservationPhase> allocatedNodes(String role, SourceName source) {
        return allocatedNodes(role,
                              value -> value.sourceName()
                                            .equals(source.value()));
    }

    private Map<NodeId, CapacityReservationPhase> allocatedNodes(String role,
                                                                 Predicate<CapacityReservationValue> included) {
        return reservations().entrySet()
                           .stream()
                           .filter(entry -> included.test(entry.getValue()))
                           .filter(entry -> entry.getValue()
                                                 .intendedRole()
                                                 .equalsIgnoreCase(role))
                           .filter(entry -> entry.getValue()
                                                 .phase() != CapacityReservationPhase.RELEASED)
                           .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                                 entry -> entry.getValue()
                                                                               .phase()));
    }

    @Override
    public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
        return delegate.sourceBinding(spec.context().sourceName())
                       .async()
                       .flatMap(binding -> provisionBound(spec, binding));
    }

    private Promise<InstanceInfo> provisionBound(ProvisionSpec spec, String binding) {
        return spec.context()
                   .nodeId()
                   .fold(() -> Causes.cause("Capacity reservation requires a stable node identity").promise(),
                         raw -> NodeId.nodeId(raw)
                                      .async()
                                      .flatMap(node -> existingAttempt(node).flatMap(_ -> admissionInventory())
                                                                      .flatMap(configuration -> admitSource(node,
                                                                                                            spec,
                                                                                                            binding,
                                                                                                            configuration))));
    }

    /// One create per source binding at a time, at most four bindings in a process: a busy source defers before it reserves capacity or
    /// reaches the provider. The slot is taken after the inventory is known complete, so a caller that arrives during an inventory
    /// initialization still receives its typed transient cause ([FleetInventoryInitializing]).
    private Promise<InstanceInfo> admitSource(NodeId node,
                                              ProvisionSpec spec,
                                              String binding,
                                              AetherValue.ClusterConfigValue inventoriedUnder) {
        if (!acquireSource(binding)) {
            return AdmissionFailure.CAPACITY_UNAVAILABLE.promise();
        }

        return reserveBound(node,
                            spec.context().sourceName(),
                            binding,
                            spec.context().role(),
                            inventoriedUnder).flatMap(committed -> committed.admitted()
                                                                            .fold(() -> AdmissionFailure.CAPACITY_UNAVAILABLE.promise(),
                                                                                  reserved -> dispatch(node,
                                                                                                       spec,
                                                                                                       reserved)))
                           .timeout(ceiling)
                           .fold(result -> releaseSourceBinding(binding, result));
    }

    private boolean acquireSource(String binding) {
        synchronized (monitor) {
            return activeSources.size() < 4 && activeSources.add(binding);
        }
    }

    /// As [#releaseInventoryPass]: the binding is free before the create's outcome reaches the caller.
    private Promise<InstanceInfo> releaseSourceBinding(String binding, Result<InstanceInfo> result) {
        synchronized (monitor) {
            activeSources.remove(binding);

            return result.async();
        }
    }

    private Promise<Unit> existingAttempt(NodeId node) {
        return records().holds(node)
               ? Causes.cause("Existing capacity reservation has an unresolved or already dispatched provider operation").promise()
               : Promise.unitPromise();
    }

    /// The create's sink (C1): the provider is asked only if a fresh read of the activation still pairs a present leader with the
    /// generation the reservation was committed under. The reserve is the commit that makes the create this node's; the re-read is the
    /// fence. A leadership lost, or lost and regained, in between takes [#abandonDispatch], because the reservation is committed.
    private Promise<InstanceInfo> dispatch(NodeId node, ProvisionSpec spec, Activation reserved) {
        return activation().filter(current -> current.generation() == reserved.generation())
                         .fold(() -> abandonDispatch(node,
                                                     spec.context().sourceName()),
                               current -> dispatchUnder(node, spec, current));
    }

    /// The leadership generation is remembered per node so that this instance can tell an allocation it dispatched itself since it last
    /// gained leadership, in flight, from one an earlier leadership left behind. Process-local on purpose: an instance that does not know a
    /// DISPATCHED allocation treats it as earlier, which is what a restarted or newly elected leader is. The generation advances only when
    /// this node GAINS leadership; a same-leader re-commit (new view sequence, no lost leadership) does not advance it.
    private Promise<InstanceInfo> dispatchUnder(NodeId node, ProvisionSpec spec, Activation current) {
        dispatchStamps.put(node,
                           new DispatchStamp(current.generation(), clock.getAsLong()));

        return records().reservation(node)
                      .toResult(Causes.cause("Missing committed capacity binding before create"))
                      .async()
                      .flatMap(reservation -> dispatchBound(node,
                                                            spec,
                                                            reservation.sourceBinding()));
    }

    /// The reservation is committed and the provider was never asked: leadership moved between the two, so this create provably did not
    /// happen and the DISPATCHED reservation must not stay an uncertain allocation. Releasing it needs the leader that was just lost, so the
    /// node is remembered and [#reconcileRefusals] releases it through the refusal path once this instance leads again. A new leader of
    /// another instance cannot know the create never happened and keeps counting it (D1): that is the cost of the lost term, not a leak.
    private Promise<InstanceInfo> abandonDispatch(NodeId node, SourceName source) {
        undispatched.put(node, source);

        return Causes.cause("Core leadership changed before provider dispatch").promise();
    }

    private Promise<InstanceInfo> dispatchBound(NodeId node, ProvisionSpec spec, String binding) {
        undispatched.remove(node);

        return delegate.provisionNode(spec, binding)
                       .fold(result -> result.fold(cause -> {
                                                       if (cause instanceof EnvironmentError.AlreadyExists existing) {
                                                           return adoptExisting(existing.existing(),
                                                                                spec.context().sourceName(),
                                                                                binding);
                                                       }

                                                       if (cause instanceof EnvironmentError.CapacityUnavailable || cause instanceof EnvironmentError.NodeCapExceeded) {
                                                           return recordRefusal(node,
                                                                                spec.context().sourceName(),
                                                                                binding).flatMap(_ -> releaseRefusal(node,
                                                                                                                     spec.context()
                                                                                                                         .sourceName(),
                                                                                                                     binding).fold(_ -> cause.promise()));
                                                       }

                                                       return cause.promise();
                                                   },
                                                   instance -> observeBound(List.of(instance),
                                                                            spec.context().sourceName(),
                                                                            binding).map(_ -> instance)));
    }

    /// G1-a: the provider refused the create because the server named for this NodeId already exists and carries this create's labels: an
    /// earlier attempt whose reply was lost made it. The create HAS happened, so the reservation is OBSERVED with that instance, exactly as
    /// after a 201, and no refusal is recorded: a refusal would release the capacity of a server that exists. No second create follows.
    private Promise<InstanceInfo> adoptExisting(InstanceInfo existing, SourceName source, String binding) {
        return observeBound(List.of(existing), source, binding).map(_ -> existing);
    }

    private Promise<Unit> releaseRefusal(NodeId node, SourceName source, String binding) {
        return hasActivePlacement(node)
               ? Promise.unitPromise()
               : release(node, source, binding, CapacityReservationPhase.RELEASED);
    }

    private boolean hasActivePlacement(NodeId node) {
        Map<?, ?> snapshot = store.snapshot();

        return snapshot.values()
                       .stream()
                       .filter(AetherValue.CommunityPlacementOperationValue.class::isInstance)
                       .map(AetherValue.CommunityPlacementOperationValue.class::cast)
                       .anyMatch(operation -> operation.active() && operation.targetNode()
                                                                             .equals(node));
    }

    /// Persist no-create evidence independently of the contended fleet counter.
    /// FER: a failed counter release retains RELEASED for the next inventory pass.
    private Promise<Unit> recordRefusal(NodeId node, SourceName source, String binding) {
        return records().reservation(node)
                      .filter(value -> value.phase() == CapacityReservationPhase.DISPATCHED
                                       && value.sourceName()
                                               .equals(source.value())
                                       && value.sourceBinding()
                                               .equals(binding))
                      .fold(() -> HierarchyStateWriter.Refusal.CONFLICT.promise(),
                            before -> persistRefusal(node, before));
    }

    private Promise<Unit> persistRefusal(NodeId node, CapacityReservationValue before) {
        return leader().fold(() -> HierarchyStateWriter.Refusal.CONFLICT.promise(),
                             current -> {
                                 var id = UUID.randomUUID().toString();
                                 var after = before.withPhase(CapacityReservationPhase.RELEASED);
                                 var mutation = records().replace(node, before, after);
                                 var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(records().recordKey(node),
                                                                                                       id,
                                                                                                       current,
                                                                                                       List.of(),
                                                                                                       List.of(mutation));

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

    @Override
    public Promise<Unit> reconcileRefusals() {
        if (leader().isEmpty()) return Promise.unitPromise();

        return refuseUndispatched().flatMap(_ -> releaseRefusals());
    }

    /// Records the no-create evidence of every dispatch abandoned before the provider call (see [#abandonDispatch]). An entry leaves the
    /// memory once its reservation is no longer the DISPATCHED one it was made for; a refusal that conflicts stays for the next pass.
    private Promise<Unit> refuseUndispatched() {
        return ReconciliationBatch.reconcile(List.copyOf(undispatched.entrySet()),
                                             4,
                                             TimeSpan.timeSpan(10).seconds(),
                                             entry -> refuseUndispatched(entry.getKey(), entry.getValue()),
                                             (entry, cause) -> log.warn("Refusal of abandoned dispatch for {} deferred: {}",
                                                                        entry.getKey(),
                                                                        cause.message()));
    }

    private Promise<Unit> refuseUndispatched(NodeId node, SourceName source) {
        return records().reservation(node)
                      .filter(reservation -> reservation.phase() == CapacityReservationPhase.DISPATCHED)
                      .fold(Promise::unitPromise,
                            reservation -> recordRefusal(node,
                                                         source,
                                                         reservation.sourceBinding()))
                      .onSuccess(_ -> undispatched.remove(node));
    }

    private Promise<Unit> releaseRefusals() {
        return ReconciliationBatch.reconcile(reservations().entrySet()
                                                         .stream()
                                                         .filter(entry -> entry.getValue()
                                                                               .phase() == CapacityReservationPhase.RELEASED && !hasActivePlacement(entry.getKey()))
                                                         .toList(),
                                             4,
                                             org.pragmatica.lang.io.TimeSpan.timeSpan(10).seconds(),
                                             entry -> SourceName.sourceName(entry.getValue().sourceName())
                                                                .async()
                                                                .flatMap(source -> release(entry.getKey(),
                                                                                           source,
                                                                                           entry.getValue()
                                                                                                .sourceBinding(),
                                                                                           CapacityReservationPhase.RELEASED)),
                                             (entry, cause) -> org.slf4j.LoggerFactory.getLogger(CapacityControlledLifecycle.class)
                                                                                      .warn("Refused capacity release for {} deferred: {}",
                                                                                            entry.getKey(),
                                                                                            cause.message()));
    }

    private Map<NodeId, CapacityReservationValue> reservations() {
        return records().reservations();
    }

    /// The leader this node holds, as the one accessor [#activation] answers it.
    private Option<LeaderValue> leader() {
        return activation().map(Activation::value);
    }

    /// The ONE accessor of C1: whether this node holds the stored leader, and the leadership generation that read pairs with it. It is
    /// It holds the shared `monitor` and covers the store read, the lose-to-gain observation and the read of the generation, so "present"
    /// is never paired with a generation older than the gain it follows. A fenced effect reads it at submit and again in its
    /// continuation. Nothing else reads the generation: [LeadershipGeneration] has no accessor for the count, so a second reader does not
    /// compile (the one remainder, a second call of its pairing method, is scanned by CapacityGenerationReaderScanTest).
    ///
    /// Lock order: the `monitor`, then the KVStore monitor (`getTyped`). Nothing that runs under the KVStore monitor, or under a lock
    /// `activeLeader` takes, calls back into this record (the lock-free `isLeader` reads two atomics).
    Option<Activation> activation() {
        synchronized (monitor) {
            return leadershipGeneration.pairedWith(observeLeadership(storedLeader()));
        }
    }

    private Option<LeaderValue> storedLeader() {
        return store.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                    .filter(value -> activeLeader.getAsBoolean() && value.leader()
                                                                         .equals(self));
    }

    /// Counts lose -> gain edges as the instance observes them (every reconcile and dispatch asks [#activation]). A gain also starts the
    /// absence counts afresh: they are "this leader's". [limit: an interlude of another leader that this instance never observed,
    /// with no call to it in between, reads as continuous leadership.]
    private Option<LeaderValue> observeLeadership(Option<LeaderValue> current) {
        if (leading.getAndSet(current.isPresent()) != current.isPresent() && current.isPresent()) {
            leadershipGeneration.gain();
            dispatchMisses.clear();
            unmatchedSince.clear();
        }

        return current;
    }

    private Option<CapacityLedgerValue> ledger() {
        return records().ledger();
    }

    /// Where the lifecycle keeps its reservations and the fleet counter (O3-2): every access to them goes through this port.
    private CapacityRecords records() {
        return CapacityRecords.overReservations(store);
    }

    /// Admission needs a committed configuration and every source it names inventoried: the returned configuration is the one the
    /// inventory is valid for, and [#reserveBound] admits only while it is still the committed one.
    private Promise<AetherValue.ClusterConfigValue> admissionInventory() {
        return configuration().fold(() -> AdmissionFailure.INVENTORY_UNAVAILABLE.promise(), this::inventoryUnder);
    }

    private Promise<AetherValue.ClusterConfigValue> inventoryUnder(AetherValue.ClusterConfigValue configuration) {
        return ensureInventory(Option.some(configuration)).onFailure(cause -> log.warn("Capacity admission awaits complete inventory: {}",
                                                                                       cause.message()))
                              .fold(result -> result.fold(this::inventoryRefusal, Promise::success))
                              .map(_ -> configuration);
    }

    /// Another caller's initialization in progress (#2098) stays the typed transient cause the node replacement reconciler waits on;
    /// every other inventory failure is the pre-dispatch refusal.
    private Promise<Unit> inventoryRefusal(Cause cause) {
        return cause instanceof FleetInventoryInitializing
               ? cause.promise()
               : AdmissionFailure.INVENTORY_UNAVAILABLE.promise();
    }

    private Option<AetherValue.ClusterConfigValue> configuration() {
        return store.getTyped(AetherKey.ClusterConfigKey.CURRENT, AetherValue.ClusterConfigValue.class);
    }

    private boolean inventoryComplete() {
        return ledger().filter(CapacityLedgerValue::inventoryComplete)
                     .isPresent();
    }

    /// Admission needs every source the committed configuration names to have been inventoried by this
    /// instance, not only a ledger that says "complete" (#2142). The ledger bit is set once, under the
    /// bootstrap seed, when only the implicit local source existed; an operator configuration committed
    /// later names sources whose pre-existing labelled instances were never listed, and admitting on them
    /// would under-count the fleet and over-provision.
    ///
    /// The inventoried set is deliberately instance-local rather than ledger state. A new leader starts
    /// with an empty set and re-inventories every committed source once; that is safe because
    /// [#observeBound] skips reservations already OBSERVED and counts only new ones, so the cost of
    /// losing the set is one extra provider listing per source, never a double count.
    private Promise<Unit> ensureInventory() {
        return ensureInventory(configuration());
    }

    private Promise<Unit> ensureInventory(Option<AetherValue.ClusterConfigValue> configuration) {
        return unseenSources(configuration).async()
                            .flatMap(this::inventoryUnseen);
    }

    /// Termination only needs a ledger that is inventoried at all (the pre-#2142 condition). It must not depend on
    /// listing a source it has nothing to do with: a newly committed source that cannot be listed would otherwise
    /// block a cost-saving termination of a node that belongs to another source.
    private Promise<Unit> ensureTerminationInventory() {
        return inventoryComplete()
               ? Promise.unitPromise()
               : ensureInventory();
    }

    private Result<List<InventorySource>> unseenSources(Option<AetherValue.ClusterConfigValue> configuration) {
        return configuration.fold(this::unseenWithoutConfig, config -> inventorySources(config).map(this::unseen));
    }

    private Result<List<InventorySource>> unseenWithoutConfig() {
        return inventoryComplete()
               ? Result.success(List.of())
               : Causes.cause("Committed source configuration required for fleet inventory").result();
    }

    /// A source that left the configuration is forgotten here (#2142): instances created on it while it was
    /// absent are not counted, so when it is committed again it must be listed again, not skipped as "seen".
    private List<InventorySource> unseen(List<InventorySource> sources) {
        inventoried.retainAll(sources);

        return sources.stream()
                      .filter(source -> !inventoried.contains(source))
                      .toList();
    }

    private Promise<Unit> inventoryUnseen(List<InventorySource> unseen) {
        if (unseen.isEmpty() && inventoryComplete()) {
            return Promise.unitPromise();
        }

        if (!initializing.compareAndSet(false, true)) {
            return new FleetInventoryInitializing().promise();
        }

        return inventory(unseen).timeout(ceiling)
                        .fold(this::releaseInitialization);
    }

    /// As [#releaseInventoryPass]: the initialization flag is released before the outcome is delivered.
    private Promise<Unit> releaseInitialization(Result<Unit> result) {
        initializing.set(false);

        return result.async();
    }

    public record InventorySource(String source, String cluster) {}

    /// The sources a fleet inventory lists. A committed configuration names them (SSH sources are not
    /// provisioned). The bootstrap seed declares none: its single implicit source is the local default it
    /// provisions through, which [SourceComputeRegistry] resolves only to an explicitly local provider.
    private static org.pragmatica.lang.Result<List<InventorySource>> inventorySources(AetherValue.ClusterConfigValue config) {
        return config.tomlContent()
                     .fold(() -> org.pragmatica.lang.Result.success(List.of(new InventorySource(SourceName.DEFAULT.value(),
                                                                                                config.clusterName()))),
                           toml -> ClusterBootstrapConfigParser.parseStored(toml).map(parsed -> parsed.sources()
                                                                                                      .values()
                                                                                                      .stream()
                                                                                                      .filter(value -> value.type() != SourceType.SSH)
                                                                                                      .sorted(java.util.Comparator.comparing(value -> value.name()
                                                                                                                                                           .value()))
                                                                                                      .map(value -> new InventorySource(value.name()
                                                                                                                                             .value(),
                                                                                                                                        parsed.cluster()
                                                                                                                                              .name()
                                                                                                                                              .value()))
                                                                                                      .toList()));
    }

    private Promise<Unit> inventory(List<InventorySource> sources) {
        var pass = Promise.unitPromise();

        for (var source : sources) {
            pass = pass.flatMap(_ -> inventorySource(source));
        }

        return pass.flatMap(_ -> markInventoryComplete());
    }

    /// A source counts as inventoried only when its instances were OBSERVED into the ledger under this
    /// instance's leadership (#2142). The public listing hands instances back unobserved when this instance
    /// is not the active leader; marking the source then would let admission skip it for good with nothing
    /// counted. Here a missing leader fails the inventory instead, and the observation's own commit is
    /// leader-fenced, so a term lost mid-listing fails it too.
    private Promise<Unit> inventorySource(InventorySource source) {
        return SourceName.sourceName(source.source())
                         .async()
                         .flatMap(name -> inventoryBound(source, name));
    }

    private Promise<Unit> inventoryBound(InventorySource source, SourceName name) {
        return delegate.sourceBinding(name)
                       .async()
                       .flatMap(binding -> listAndMark(source, name, binding))
                       .mapToUnit();
    }

    private Promise<List<InstanceInfo>> listAndMark(InventorySource source, SourceName name, String binding) {
        return delegate.listInstances(Map.of("aether-source",
                                             source.source(),
                                             "aether-cluster",
                                             source.cluster()),
                                      name,
                                      binding)
                       .flatMap(instances -> observeAsLeader(instances, name, binding))
                       .onSuccess(_ -> inventoried.add(source));
    }

    private Promise<List<InstanceInfo>> observeAsLeader(List<InstanceInfo> instances,
                                                        SourceName source,
                                                        String binding) {
        return leader().isEmpty()
               ? Causes.cause("Fleet inventory requires active core leadership").promise()
               : observeAll(instances, source, binding);
    }

    private Promise<List<InstanceInfo>> observeAll(List<InstanceInfo> instances, SourceName source, String binding) {
        var pass = Promise.unitPromise();

        for (int offset = 0; offset < instances.size(); offset += 128) {
            var batch = List.copyOf(instances.subList(offset,
                                                      Math.min(offset + 128, instances.size())));

            pass = pass.flatMap(_ -> observeBound(batch, source, binding));
        }

        return pass.map(_ -> instances);
    }

    private Promise<Unit> markInventoryComplete() {
        var current = ledger();
        var next = current.map(value -> new CapacityLedgerValue(value.allocated(),
                                                                value.version() + 1,
                                                                true))
                          .or(new CapacityLedgerValue(0, 1, true));

        return mutate(current, next, List.of()).flatMap(accepted -> accepted
                                                                    ? Promise.unitPromise()
                                                                    : Causes.cause("Fleet inventory commit lost core authority or concurrent reservation").promise());
    }

    /// Reserves only under the configuration the admission inventoried for: the commit carries a read witness of it, so a configuration
    /// committed since (while the inventory was being taken, or before the commit lands) rejects the reservation, and the next admission
    /// inventories again.
    private Promise<Committed> reserveBound(NodeId node,
                                            SourceName source,
                                            String binding,
                                            String intendedRole,
                                            AetherValue.ClusterConfigValue inventoriedUnder) {
        var current = ledger();
        var configuration = Option.some(inventoriedUnder);

        if (records().holds(node) || current.filter(value -> value.inventoryComplete() && value.allocated() < limit.getAsInt())
                                            .isEmpty()) {
            return Promise.success(Committed.refused());
        }

        return current.fold(() -> Promise.success(Committed.refused()),
                            value -> commit(current,
                                            new CapacityLedgerValue(value.allocated() + 1, value.version() + 1, true),
                                            List.of(new KVCommand.ReadWitness<AetherKey>(AetherKey.ClusterConfigKey.CURRENT,
                                                                                         configuration.map(config -> (Object) config))),
                                            List.of(records().create(node,
                                                                     new CapacityReservationValue(source.value(),
                                                                                                  binding,
                                                                                                  intendedRole.toLowerCase(java.util.Locale.ROOT),
                                                                                                  CapacityReservationPhase.DISPATCHED).withAdmission(AdmissionState.NOT_ADMITTED)))));
    }

    /// Confirms the reservation of every listed instance and records the instance's id in it (#2146). An OBSERVED reservation without an id gets it here and
    /// is not counted again; one that has an id keeps it, whatever else is listed for the node. The reservation of a node the operator started
    /// ([#isExternalBinding]) records no instance: its machine is not ours. The recorded admission is carried over; a reservation built here from the
    /// listing alone has none (UNKNOWN).
    private Promise<Unit> observeBound(List<InstanceInfo> instances, SourceName source, String binding) {
        var current = ledger();
        var before = current.or(new CapacityLedgerValue(0, 0, false));
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();
        var backfilled = new HashSet<NodeId>();
        int additions = 0;

        for (var instance : instances) {
            var node = observedNode(instance, source);
            var existing = records().reservation(node);

            if (existing.filter(value -> !value.sourceName()
                                               .equals(source.value()) || !value.sourceBinding()
                                                                                .equals(binding))
                        .isPresent()) {
                return Causes.cause("Provider node identity is duplicated across capacity sources").promise();
            }

            var confirmed = existing.filter(value -> value.phase() == CapacityReservationPhase.OBSERVED);

            if (confirmed.isPresent()) {
                // One mutation per key: a second instance listed for the node would make the transaction conflict with itself.
                confirmed.filter(value -> value.instanceId()
                                               .isEmpty())
                         .flatMap(value -> recordableInstance(instance, binding).map(value::withInstanceId))
                         .filter(_ -> backfilled.add(node))
                         .onPresent(value -> mutations.add(records().put(node, existing, value)));
                continue;
            }

            if (existing.isEmpty()) {
                additions++;
            }

            mutations.add(records().put(node,
                                        existing,
                                        new CapacityReservationValue(source.value(),
                                                                     binding,
                                                                     existing.map(CapacityReservationValue::intendedRole)
                                                                             .or(""),
                                                                     CapacityReservationPhase.OBSERVED,
                                                                     recordableInstance(instance, binding),
                                                                     existing.map(CapacityReservationValue::admission)
                                                                             .or(AdmissionState.UNKNOWN))));
        }

        if (mutations.isEmpty()) {
            return Promise.unitPromise();
        }

        return mutate(current,
                      new CapacityLedgerValue(before.allocated() + additions,
                                              before.version() + 1,
                                              before.inventoryComplete()),
                      mutations).flatMap(accepted -> accepted
                                                     ? Promise.unitPromise()
                                                     : Causes.cause("Fleet observation conflicted; retry inventory").promise());
    }

    private static Option<String> recordableInstance(InstanceInfo instance, String binding) {
        return isExternalBinding(binding)
               ? Option.none()
               : Option.some(instance.id().value());
    }

    private static NodeId observedNode(InstanceInfo instance, SourceName source) {
        return instance.nodeId()
                       .map(NodeId::new)
                       .or(() -> new NodeId("unlabelled-" + UUID.nameUUIDFromBytes((source.value()
                                                                                   + ":" + instance.id()
                                                                                                   .value()).getBytes(StandardCharsets.UTF_8))));
    }

    private Promise<Boolean> mutate(Option<CapacityLedgerValue> before,
                                    CapacityLedgerValue after,
                                    List<KVCommand.Mutation<AetherKey, AetherValue>> changes) {
        return mutate(before, after, List.of(), changes);
    }

    /// The ledger commit, answering only whether it was accepted. The five callers that need no [Activation] use it; the reserve of a
    /// create uses [#commit].
    private Promise<Boolean> mutate(Option<CapacityLedgerValue> before,
                                    CapacityLedgerValue after,
                                    List<KVCommand.ReadWitness<AetherKey>> guards,
                                    List<KVCommand.Mutation<AetherKey, AetherValue>> changes) {
        return commit(before, after, guards, changes).map(Committed::accepted);
    }

    /// The ledger commit together with the [Activation] it was built from: the generation is captured by the same read the transaction's
    /// leader comes from, so the first create after a regain carries the new generation.
    private Promise<Committed> commit(Option<CapacityLedgerValue> before,
                                      CapacityLedgerValue after,
                                      List<KVCommand.ReadWitness<AetherKey>> guards,
                                      List<KVCommand.Mutation<AetherKey, AetherValue>> changes) {
        return activation().fold(() -> Promise.success(Committed.refused()),
                                 used -> commitUnder(used, before, after, guards, changes));
    }

    private Promise<Committed> commitUnder(Activation used,
                                           Option<CapacityLedgerValue> before,
                                           CapacityLedgerValue after,
                                           List<KVCommand.ReadWitness<AetherKey>> guards,
                                           List<KVCommand.Mutation<AetherKey, AetherValue>> changes) {
        var mutations = new ArrayList<>(changes);

        mutations.add(records().ledgerChange(before, after));
        var id = UUID.randomUUID().toString();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(records().ledgerKey(),
                                                                              id,
                                                                              used.value(),
                                                                              guards,
                                                                              mutations);

        return apply.apply(List.of(command))
                    .map(results -> Committed.committed(isAccepted(results, id),
                                                        used));
    }

    private static boolean isAccepted(List<Object> results, String id) {
        return resultOf(results, id).filter(KVCommand.TransactionResult::accepted)
                       .isPresent();
    }

    private static Option<KVCommand.TransactionResult> resultOf(List<Object> results, String id) {
        return Option.from(results.stream()
                                  .filter(KVCommand.TransactionResult.class::isInstance)
                                  .map(KVCommand.TransactionResult.class::cast)
                                  .filter(result -> result.transactionId()
                                                          .equals(id))
                                  .findFirst());
    }

    /// A ledger commit's outcome with the [Activation] its transaction was built from; none when no leader was present to build it.
    private record Committed(boolean accepted, Option<Activation> activation) {
        static Committed committed(boolean accepted, Activation used) {
            return new Committed(accepted, Option.some(used));
        }

        static Committed refused() {
            return new Committed(false, Option.none());
        }

        /// The activation of an accepted commit.
        Option<Activation> admitted() {
            return activation.filter(_ -> accepted);
        }
    }

    /// The one release of an OBSERVED reservation of a machine of ours (#2146); [#releaseExternalHold] is the operator's. The proof is about one instance, so it releases only the reservation that records that instance.
    private Promise<Unit> releaseConfirmed(AbsenceProof proof, SourceName source, String binding) {
        return release(proof.node(),
                       heldReservation(proof.node(), source, binding, CapacityReservationPhase.OBSERVED).filter(value -> value.instanceId()
                                                                                                                              .filter(proof.instanceId()::equals)
                                                                                                                              .isPresent()));
    }

    /// The release of an OBSERVED reservation of a node the operator started, when [#releaseCleared] finds an external binding. The usual clear of such a node
    /// goes through [#releaseExternal]; this path is taken when the node turned external after the clear's first read. It records no instance, so there is
    /// nothing to read by id (#2146). A listing never releases it, an empty one included (#4478). A provider binding is never released here.
    private Promise<Unit> releaseExternalHold(NodeId node, SourceName source, String binding) {
        return heldReservation(node, source, binding, CapacityReservationPhase.OBSERVED).filter(value -> isExternalBinding(value.sourceBinding()))
                              .fold(Promise::unitPromise,
                                    reservation -> releaseExternal(node, reservation));
    }

    private Promise<Unit> release(NodeId node,
                                  SourceName source,
                                  String binding,
                                  CapacityReservationPhase expectedPhase) {
        return release(node, heldReservation(node, source, binding, expectedPhase));
    }

    private Option<CapacityReservationValue> heldReservation(NodeId node,
                                                             SourceName source,
                                                             String binding,
                                                             CapacityReservationPhase phase) {
        return records().reservation(node)
                      .filter(value -> value.sourceName()
                                            .equals(source.value())
                                       && value.sourceBinding()
                                               .equals(binding)
                                       && value.phase() == phase);
    }

    private Promise<Unit> release(NodeId node, Option<CapacityReservationValue> reservation) {
        return reservation.fold(Promise::unitPromise,
                                existing -> ledger().fold(Promise::unitPromise,
                                                          current -> current.allocated() <= 0
                                                                     ? Causes.cause("Capacity ledger is inconsistent with its reservation").promise()
                                                                     : mutate(Option.some(current),
                                                                              new CapacityLedgerValue(current.allocated() - 1,
                                                                                                      current.version() + 1,
                                                                                                      current.inventoryComplete()),
                                                                              releaseMutations(node, existing)).flatMap(accepted -> accepted
                                                                                                                                    ? Promise.unitPromise()
                                                                                                                                    : Causes.cause("Capacity release conflicted; retry absence confirmation").promise())));
    }

    private List<KVCommand.Mutation<AetherKey, AetherValue>> releaseMutations(NodeId node,
                                                                              CapacityReservationValue existing) {
        var changes = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        changes.add(records().remove(node, existing));
        if (existing.phase() != CapacityReservationPhase.RELEASED) {
            var placementKey = new AetherKey.NodePlacementKey(node);

            store.get(placementKey)
                 .onPresent(value -> changes.add(new KVCommand.Mutation<>(placementKey,
                                                                          Option.some(value),
                                                                          Option.none())));
        }

        return changes;
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> filter) {
        return Option.option(filter.get("aether-source"))
                     .orElse(() -> Option.option(filter.get("aether.source")))
                     .fold(() -> delegate.listInstances(filter),
                           source -> SourceName.sourceName(source)
                                               .async()
                                               .flatMap(name -> delegate.sourceBinding(name)
                                                                        .async()
                                                                        .flatMap(binding -> listInstances(filter,
                                                                                                          name,
                                                                                                          binding))));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> filter, SourceName source, String binding) {
        return delegate.listInstances(filter, source, binding)
                       .flatMap(instances -> observeIfLeader(instances, source, binding));
    }

    private Promise<List<InstanceInfo>> observeIfLeader(List<InstanceInfo> instances,
                                                        SourceName source,
                                                        String binding) {
        return leader().isEmpty()
               ? Promise.success(instances)
               : observeAll(instances, source, binding);
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
        var reservation = records().reservation(node);

        return reservation.fold(() -> delegate.sourceBinding(source),
                                value -> org.pragmatica.lang.Result.success(value.sourceBinding()))
                          .async()
                          .flatMap(binding -> delegate.instancesForNode(node, source, binding)
                                                      .flatMap(instances -> settleListing(instances,
                                                                                          node,
                                                                                          source,
                                                                                          binding)));
    }

    /// What a node's label listing does to its reservation under this instance's leadership; the listing itself is the answer either way.
    private Promise<List<InstanceInfo>> settleListing(List<InstanceInfo> instances,
                                                      NodeId node,
                                                      SourceName source,
                                                      String binding) {
        if (leader().isEmpty()) {
            return Promise.success(instances);
        }

        var settled = instances.isEmpty()
                      ? releaseUnlisted(node, source, binding, instances)
                      : observeBound(instances, source, binding);

        return settled.map(_ -> instances);
    }

    /// The labels list nothing for the node: its recorded instance is read by id, and the slot is returned only on an [AbsenceProof] (#2146).
    /// A node that is listed is not asked about, and a reservation with no recorded instance (an external node's among them) cannot be proven gone: both are
    /// kept (#4478).
    private Promise<Unit> releaseUnlisted(NodeId node, SourceName source, String binding, List<InstanceInfo> listing) {
        return heldReservation(node, source, binding, CapacityReservationPhase.OBSERVED).filter(_ -> listing.isEmpty())
                              .flatMap(CapacityReservationValue::instanceId)
                              .fold(Promise::unitPromise,
                                    recorded -> releaseIfGone(node, source, binding, listing, recorded));
    }

    /// FER: a read that failed, or found the machine in any status short of terminated, releases nothing and does not fail the caller, who asked for the
    /// listing. The reservation stays OBSERVED, so the slot is over-counted at worst, and [#confirmMissing] reads it again on the next inventory pass.
    private Promise<Unit> releaseIfGone(NodeId node,
                                        SourceName source,
                                        String binding,
                                        List<InstanceInfo> listing,
                                        String recorded) {
        return InstanceId.instanceId(recorded)
                         .async()
                         .flatMap(instance -> delegate.instanceStatus(instance, source, binding))
                         .fold(read -> AbsenceProof.absenceProof(node, recorded, listing, read)
                                                   .onEmpty(() -> logKept(node, recorded, read))
                                                   .fold(Promise::unitPromise,
                                                         proof -> releaseConfirmed(proof, source, binding)));
    }

    @Contract
    private static void logKept(NodeId node, String recorded, Result<InstanceInfo> read) {
        read.onFailure(cause -> log.warn("Capacity of {} kept: the read of its instance {} failed: {}",
                                         node,
                                         recorded,
                                         cause.message()))
            .onSuccess(instance -> log.warn("Capacity of {} kept: no instance carries its label, but its instance {} is {}",
                                            node,
                                            recorded,
                                            instance.status()));
    }

    @Override
    public Promise<List<InstanceInfo>> readInstancesForNode(NodeId node, SourceName source) {
        return reservationBinding(node, source).async()
                                 .flatMap(binding -> delegate.instancesForNode(node, source, binding));
    }

    @Override
    public Option<RecordedInstance> recordedInstance(NodeId node) {
        return records().reservation(node)
                      .filter(value -> value.phase() == CapacityReservationPhase.OBSERVED)
                      .flatMap(CapacityControlledLifecycle::recordedIn);
    }

    private static Option<RecordedInstance> recordedIn(CapacityReservationValue reservation) {
        return reservation.instanceId()
                          .map(id -> RecordedInstance.recordedInstance(id,
                                                                       reservation.sourceBinding()));
    }

    @Override
    public Promise<Unit> releaseAfterOperatorClear(NodeId node, SourceName source) {
        return leader().isEmpty()
               ? Promise.unitPromise()
               : reservationBinding(node, source).async()
                                   .flatMap(binding -> releaseCleared(node, source, binding));
    }

    /// A listing taken now, not the clear's own: a machine listed again since then keeps its slot. A node the operator started is not listed: the
    /// registry refuses its binding, and the clear is the operator's own word that it is gone. With no OBSERVED reservation held there is nothing to release, so
    /// the provider is not asked: a listing that fails must not refuse the clear.
    private Promise<Unit> releaseCleared(NodeId node, SourceName source, String binding) {
        return isExternalBinding(binding)
               ? releaseExternalHold(node, source, binding)
               : heldReservation(node, source, binding, CapacityReservationPhase.OBSERVED).fold(Promise::unitPromise,
                                                                                                _ -> releaseRelisted(node,
                                                                                                                     source,
                                                                                                                     binding));
    }

    private Promise<Unit> releaseRelisted(NodeId node, SourceName source, String binding) {
        return delegate.instancesForNode(node, source, binding)
                       .flatMap(listing -> releaseUnlisted(node, source, binding, listing));
    }

    private org.pragmatica.lang.Result<String> reservationBinding(NodeId node, SourceName source) {
        return records().reservation(node)
                      .fold(() -> delegate.sourceBinding(source),
                            value -> org.pragmatica.lang.Result.success(value.sourceBinding()));
    }

    @Override
    public Promise<org.pragmatica.aether.environment.InstanceInfo> instanceStatus(org.pragmatica.aether.environment.InstanceId instanceId,
                                                                                  SourceName source) {
        return delegate.instanceStatus(instanceId, source);
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source, String expectedBinding) {
        return delegate.instanceStatus(instanceId, source, expectedBinding);
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId node) {
        return source(node).fold(() -> delegate.instancesForNode(node), value -> instancesForNode(node, value));
    }

    private Option<SourceName> source(NodeId node) {
        return records().reservation(node)
                      .map(value -> SourceName.sourceNameOrDefault(value.sourceName()));
    }

    /// The binding an EXTERNAL admission's reservation carries when the fleet ledger could not count it.
    public static final String UNCOUNTED_BINDING = "external-uncounted";

    /// A reservation written by an EXTERNAL admission has no provider binding (`""`, or [#UNCOUNTED_BINDING]): its node was started by
    /// an operator, so there is no provider instance of ours to terminate, and the registry would refuse either binding anyway.
    public static boolean isExternalBinding(String binding) {
        return binding.isEmpty() || UNCOUNTED_BINDING.equals(binding);
    }

    @Override
    public boolean holdsReservation(NodeId node) {
        return records().reservation(node)
                      .isPresent();
    }

    @Override
    public boolean externalNode(NodeId node) {
        return records().reservation(node)
                      .filter(value -> isExternalBinding(value.sourceBinding()))
                      .isPresent();
    }

    @Override
    public Option<SourceName> sourceOf(NodeId node) {
        return source(node).orElse(() -> delegate.sourceOf(node));
    }

    @Override
    public Option<SourceName> committedSourceOf(NodeId node) {
        return source(node).orElse(() -> delegate.committedSourceOf(node));
    }

    /// Records that `node` is let in: its reservation goes from NOT_ADMITTED to ADMITTED. Any other reservation, one in phase RELEASED, or none, has nothing
    /// to commit and succeeds, except DELETING, which is refused. Success is not a permission to place work: [CapacityView#takesWork] is.
    public Promise<Unit> admit(NodeId node) {
        return records().reservation(node)
                      .fold(Promise::unitPromise,
                            read -> admit(node, read));
    }

    private Promise<Unit> admit(NodeId node, CapacityReservationValue read) {
        return switch (read.admission()) {
            case NOT_ADMITTED -> read.phase() == CapacityReservationPhase.RELEASED
                                 ? Promise.unitPromise()
                                 : commitAdmitted(node, read);
            case DELETING -> notAdmitted(node);
            case ADMITTED, DRAINED, KEPT, UNKNOWN -> Promise.unitPromise();
        };
    }

    /// The commit holds only while the reservation is still `read`. When another step came first, that step decides.
    private Promise<Unit> commitAdmitted(NodeId node, CapacityReservationValue read) {
        var admitted = records().replace(node, read, read.withAdmission(AdmissionState.ADMITTED));

        return transact(records().recordKey(node), List.of(admitted)).flatMap(done -> admissionOutcome(node, done));
    }

    private Promise<Unit> admissionOutcome(NodeId node, boolean committed) {
        return committed || tookWorkMeanwhile(node)
               ? Promise.unitPromise()
               : notAdmitted(node);
    }

    private boolean tookWorkMeanwhile(NodeId node) {
        return records().reservation(node)
                      .filter(current -> current.admission()
                                                .takesWork())
                      .isPresent();
    }

    private static Promise<Unit> notAdmitted(NodeId node) {
        return Causes.cause("The reservation of " + node.id() + " does not let the node in").promise();
    }

    private static final int READMISSION_ATTEMPTS = 3;

    @Override
    public Promise<Unit> readmitExternal(NodeId node) {
        return records().reservation(node)
                      .fold(() -> admitReleased(node),
                            reservation -> isExternalBinding(reservation.sourceBinding())
                                           ? restamp(node, reservation, READMISSION_ATTEMPTS)
                                           : Promise.unitPromise());
    }

    /// The node joined and has NO reservation. A node retired by a replacement is SUPERSEDED (its tombstone): it is refused. When a release deleted an EXTERNAL reservation
    /// (the marker remembers it, whoever released it) the node is admitted again as a new admission, never left a member without a reservation and a slot. Anything
    /// else - no marker, or a marker with neither - is reported to the manager ([NoReservationOnJoin]); it is never silently left alone.
    private Promise<Unit> admitReleased(NodeId node) {
        return admission(node).fold(() -> new NoReservationOnJoin(node.id()).<Unit> promise(),
                                    marker -> marker.supersededBy()
                                                    .fold(() -> marker.released()
                                                                      .fold(() -> new NoReservationOnJoin(node.id()).<Unit> promise(),
                                                                            released -> admitAgain(node, released)),
                                                          replacement -> new RetiredIdentityRejoined(node.id(),
                                                                                                     replacement).<Unit> promise()));
    }

    @Override
    public Promise<Unit> supersedeAdmission(NodeId node, NodeId replacement) {
        var key = new AetherKey.CapacityAdmissionKey(node);
        var before = marker(node);
        var admissions = before.map(AetherValue.CapacityAdmissionValue.class::cast)
                               .map(AetherValue.CapacityAdmissionValue::admissions)
                               .or(0L);
        var tombstone = new AetherValue.CapacityAdmissionValue(admissions,
                                                               Option.none(),
                                                               Option.some(replacement.id()));

        return transact(key,
                        List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key, before, Option.some(tombstone)))).flatMap(done -> done
                                                                                                                                      ? Promise.unitPromise()
                                                                                                                                      : Causes.cause("The retirement tombstone of " + node.id()
                                                                                                                                                    + " conflicted").promise());
    }

    @Override
    public Promise<Unit> forgetAdmission(NodeId node) {
        var key = new AetherKey.CapacityAdmissionKey(node);

        return marker(node).fold(Promise::unitPromise,
                                 present -> transact(key,
                                                     List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                                                            Option.some(present),
                                                                                                            Option.none()))).flatMap(done -> done
                                                                                                                                             ? Promise.unitPromise()
                                                                                                                                             : Causes.cause("The admission marker of " + node.id()
                                                                                                                                                           + " changed while it was being deleted").promise()));
    }

    private Option<AetherValue.CapacityAdmissionValue> admission(NodeId node) {
        return store.getTyped(new AetherKey.CapacityAdmissionKey(node), AetherValue.CapacityAdmissionValue.class);
    }

    private Option<AetherValue> marker(NodeId node) {
        return store.getTyped(new AetherKey.CapacityAdmissionKey(node),
                              AetherValue.CapacityAdmissionValue.class)
                    .map(value -> (AetherValue) value);
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> bumpMarker(NodeId node, Option<AetherValue> before) {
        var next = before.map(AetherValue.CapacityAdmissionValue.class::cast)
                         .map(AetherValue.CapacityAdmissionValue::admissions)
                         .or(0L) + 1;

        return new KVCommand.Mutation<>(new AetherKey.CapacityAdmissionKey(node),
                                        before,
                                        Option.some(new AetherValue.CapacityAdmissionValue(next,
                                                                                           Option.none(),
                                                                                           Option.none())));
    }

    /// The marker as the release leaves it: the same admission count, remembering the reservation it deleted.
    private static KVCommand.Mutation<AetherKey, AetherValue> rememberReleased(NodeId node,
                                                                               Option<AetherValue> before,
                                                                               CapacityReservationValue released) {
        var admissions = before.map(AetherValue.CapacityAdmissionValue.class::cast)
                               .map(AetherValue.CapacityAdmissionValue::admissions)
                               .or(0L);

        return new KVCommand.Mutation<>(new AetherKey.CapacityAdmissionKey(node),
                                        before,
                                        Option.some(new AetherValue.CapacityAdmissionValue(admissions,
                                                                                           Option.some(released))));
    }

    /// The node joined while its EXTERNAL reservation `reservation` is present: bump the admission marker, guarded by a read witness that the reservation is
    /// still exactly what was read. A release that read the marker earlier then fails; a release that committed first removed the reservation, which
    /// fails THIS transaction, and the node is then re-admitted as new ([#admitAgain]).
    private Promise<Unit> restamp(NodeId node, CapacityReservationValue reservation, int attemptsLeft) {
        var guard = records().witness(node, Option.some(reservation));

        return transact(records().recordKey(node), List.of(guard), List.of(bumpMarker(node, marker(node)))).flatMap(done -> done
                                                                                                                            ? Promise.unitPromise()
                                                                                                                            : afterRestampConflict(node,
                                                                                                                                                   reservation,
                                                                                                                                                   attemptsLeft));
    }

    private Promise<Unit> afterRestampConflict(NodeId node, CapacityReservationValue read, int attemptsLeft) {
        var current = records().reservation(node);

        if (current.isEmpty()) {
            return admission(node).flatMap(AetherValue.CapacityAdmissionValue::released)
                            .fold(() -> admitAgain(node, read),
                                  released -> admitAgain(node, released));
        }

        return attemptsLeft > 1
               ? restamp(node, current.unwrap(), attemptsLeft - 1)
               : Causes.cause("The re-stamp of the reservation of " + node.id() + " kept conflicting").promise();
    }

    /// The release of the previous incarnation committed first: the node is a member with no reservation and no slot. It is admitted again, as a new
    /// admission (an expected-absent reservation and, when counted, its slot in the ledger), keeping the invariant that the ledger counts the live
    /// reservations. A counted reservation the ledger cannot count again is a REFUSAL, and so is a released reservation that was DRAINED or DELETING:
    /// both are final for this node id, and the machine comes back under a new one. Otherwise the node has joined, so its new reservation is ADMITTED.
    private Promise<Unit> admitAgain(NodeId node, CapacityReservationValue released) {
        return switch (released.admission()) {
            case DRAINED, DELETING -> new ReadmissionRefused("The released reservation of " + node.id() + " was " + released.admission() + ", which is final for this node id").promise();
            case NOT_ADMITTED, ADMITTED, KEPT, UNKNOWN -> admitAsNew(node, released);
        };
    }

    private Promise<Unit> admitAsNew(NodeId node, CapacityReservationValue released) {
        var reservation = records().create(node, released.withAdmission(AdmissionState.ADMITTED));
        var bump = bumpMarker(node, marker(node));
        var counted = !UNCOUNTED_BINDING.equals(released.sourceBinding());
        var accepted = counted
                       ? ledger().filter(CapacityLedgerValue::inventoryComplete)
                               .fold(() -> new ReadmissionRefused("The capacity ledger cannot count the slot of " + node.id()).<Boolean> promise(),
                                     current -> mutate(Option.some(current),
                                                       new CapacityLedgerValue(current.allocated() + 1,
                                                                               current.version() + 1,
                                                                               current.inventoryComplete()),
                                                       List.of(reservation, bump)))
                       : transact(records().recordKey(node), List.of(), List.of(reservation, bump));

        return accepted.flatMap(done -> done
                                        ? Promise.unitPromise()
                                        : Causes.cause("The re-admission of " + node.id() + " conflicted").promise());
    }

    @Override
    public Promise<Unit> releaseExternal(NodeId node) {
        return records().reservation(node)
                      .filter(value -> isExternalBinding(value.sourceBinding()))
                      .fold(Promise::unitPromise,
                            reservation -> releaseExternal(node, reservation));
    }

    /// A counted reservation returns its slot with the delete; an uncounted one (no ledger could count it) is dropped without touching the
    /// counter, ledger or not.
    private Promise<Unit> releaseExternal(NodeId node, CapacityReservationValue reservation) {
        var key = records().recordKey(node);
        var drop = records().remove(node, reservation);
        // The release commits only if the admission marker is still what it read - the marker mutation is a compare-and-set - and it leaves the marker
        // remembering the reservation it deleted. A join since the read bumped the marker, so a release that began before a rejoin cannot delete what the
        // new incarnation holds; a rejoin that finds the reservation already gone admits the node again from the remembered one.
        var remember = rememberReleased(node, marker(node), reservation);
        var counted = !UNCOUNTED_BINDING.equals(reservation.sourceBinding());
        var accepted = counted
                       ? ledger().fold(() -> transact(key, List.of(drop, remember)),
                                       current -> current.allocated() <= 0
                                                  ? Causes.cause("Capacity ledger is inconsistent with its reservation").<Boolean> promise()
                                                  : mutate(Option.some(current),
                                                           new CapacityLedgerValue(current.allocated() - 1,
                                                                                   current.version() + 1,
                                                                                   current.inventoryComplete()),
                                                           List.of(drop, remember)))
                       : transact(key, List.of(drop, remember));

        return accepted.flatMap(done -> done
                                        ? Promise.unitPromise()
                                        : Causes.cause("The release of the reservation of " + node.id()
                                                      + " conflicted; retry").promise());
    }

    private Promise<Boolean> transact(AetherKey key, List<KVCommand.Mutation<AetherKey, AetherValue>> changes) {
        return transact(key, List.of(), changes);
    }

    private Promise<Boolean> transact(AetherKey key,
                                      List<KVCommand.ReadWitness<AetherKey>> guards,
                                      List<KVCommand.Mutation<AetherKey, AetherValue>> changes) {
        return leader().fold(() -> Promise.success(false),
                             currentLeader -> {
                                 var id = UUID.randomUUID().toString();
                                 var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                                       id,
                                                                                                       currentLeader,
                                                                                                       guards,
                                                                                                       changes);

                                 return apply.apply(List.of(command))
                                             .map(results -> results.stream()
                                                                    .filter(KVCommand.TransactionResult.class::isInstance)
                                                                    .map(KVCommand.TransactionResult.class::cast)
                                                                    .anyMatch(result -> result.transactionId()
                                                                                              .equals(id) && result.accepted()));
                             });
    }

    @Override
    public Promise<Unit> terminateNode(NodeId node) {
        if (externalNode(node)) {
            return Promise.unitPromise();
        }

        return source(node).fold(() -> Causes.cause("Cannot terminate without a committed capacity source binding").promise(),
                                 value -> terminateNode(node, value));
    }

    @Override
    public Promise<Unit> terminateNode(NodeId node, SourceName source) {
        if (externalNode(node)) {
            return Promise.unitPromise();
        }

        return ensureTerminationInventory().flatMap(_ -> records().reservation(node)
                                                                .toResult(Causes.cause("Cannot terminate without a committed capacity source binding"))
                                                                .async())
                                         .flatMap(reservation -> terminateBound(node,
                                                                                source,
                                                                                reservation.sourceBinding()));
    }

    /// The gated terminate (#4284, design-4226 2.1 "the sink"): the termination inventory, the committed binding, RESOLVE (the one provider
    /// lookup, made before the gate), the C1 witness, and only in its continuation the ticket's [ReapTicket#issue] of the provider terminate
    /// of the resolved instance. The gate compares the ticket with its tenure and the node's incarnation inside its monitor, so a join of the
    /// node learned at any point before the issue refuses the call (I-T). Additive in P1b: P1c moves the callers onto it.
    @Override
    public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
        if (externalNode(ticket.node())) {
            return Promise.unitPromise();
        }

        return ensureTerminationInventory().flatMap(_ -> records().reservation(ticket.node())
                                                                .toResult(Causes.cause("Cannot terminate without a committed capacity source binding"))
                                                                .async())
                                         .flatMap(reservation -> terminateTicketed(ticket,
                                                                                   source,
                                                                                   reservation.sourceBinding()));
    }

    private Promise<Unit> terminateTicketed(ReapTicket ticket, SourceName source, String binding) {
        if (leader().isEmpty()) {
            return Causes.cause("Core leadership required before provider termination").promise();
        }

        return records().reservation(ticket.node())
                      .filter(value -> value.sourceName()
                                            .equals(source.value()) && value.sourceBinding()
                                                                            .equals(binding))
                      .toResult(Causes.cause("Termination does not match the committed capacity source binding"))
                      .async()
                      .flatMap(reservation -> resolveAndIssue(ticket, source, binding, reservation))
                      .flatMap(_ -> instancesForNode(ticket.node(),
                                                     source,
                                                     binding).mapToUnit());
    }

    /// RESOLVE before the gate: [ProviderLifecycle#terminateInstance] takes an [InstanceId], so nothing after this point can list.
    private Promise<Unit> resolveAndIssue(ReapTicket ticket,
                                          SourceName source,
                                          String binding,
                                          CapacityReservationValue reservation) {
        return delegate.ownInstancesOf(ticket.node(),
                                       source,
                                       binding)
                       .flatMap(instances -> resolvedInstance(ticket.node(),
                                                              instances).async())
                       .flatMap(instance -> instance.fold(Promise::unitPromise,
                                                          id -> issueFenced(ticket, source, binding, reservation, id)));
    }

    /// None: already gone, the requested end state (the rule of NLM's matched-instance terminate, #1050). One: its id. More than one: the
    /// `operationNotSupported` answer NLM's matched-instance terminate gives, since no single instance is the node's.
    private static Result<Option<InstanceId>> resolvedInstance(NodeId node, List<InstanceInfo> instances) {
        if (instances.size() > 1) {
            log.warn("terminate of {} skipped: found {} instances for the node (expected 1)",
                     node.id(),
                     instances.size());

            return EnvironmentError.operationNotSupported("terminate: found " + instances.size()
                                                         + " instances for node " + node.id()
                                                         + " (expected 1)").result();
        }

        return Result.success(instances.isEmpty()
                              ? Option.none()
                              : Option.some(instances.getFirst().id()));
    }

    /// The gated terminate's sink (C1): the provider is asked only in the continuation of an accepted witness of the reservation as read
    /// here, and then only through the ticket's gate.
    private Promise<Unit> issueFenced(ReapTicket ticket,
                                      SourceName source,
                                      String binding,
                                      CapacityReservationValue reservation,
                                      InstanceId instance) {
        return fenced(List.of(records().witness(ticket.node(), Option.some(reservation))),
                      () -> unlessDraining(ticket.node(),
                                           () -> ticket.issue(() -> delegate.terminateInstance(instance, source, binding))));
    }

    /// #4761, C-RETIRE-AFTER-DRAIN am6: the one gate of every deletion of a node's machine. The two callers hold the only provider terminates
    /// a running node has, so a new way to a deletion cannot miss it. Asked after the witness, as late as possible; a ticket is not spent on a hold.
    private Promise<Unit> unlessDraining(NodeId node, Supplier<Promise<Unit>> terminate) {
        return orderedDrains.get()
                            .mayStillRun(node)
               ? FenceFailure.DrainMayStillRun.drainMayStillRun(node).promise()
               : terminate.get();
    }

    private Promise<Unit> terminateBound(NodeId node, SourceName source, String binding) {
        if (leader().isEmpty()) {
            return Causes.cause("Core leadership required before provider termination").promise();
        }

        return records().reservation(node)
                      .filter(value -> value.sourceName()
                                            .equals(source.value()) && value.sourceBinding()
                                                                            .equals(binding))
                      .toResult(Causes.cause("Termination does not match the committed capacity source binding"))
                      .async()
                      .flatMap(reservation -> terminateFenced(node, source, binding, reservation))
                      .flatMap(_ -> instancesForNode(node, source, binding).mapToUnit());
    }

    /// The terminate's sink (C1): the only `delegate.terminateNode` in this record. The provider is asked only in the continuation of an
    /// accepted witness of the reservation as it was read here, so a reservation released or replaced since, or a leader other than the
    /// stored one, refuses the terminate with a typed cause that reaches the caller's reap budget.
    private Promise<Unit> terminateFenced(NodeId node,
                                          SourceName source,
                                          String binding,
                                          CapacityReservationValue reservation) {
        return fenced(List.of(records().witness(node, Option.some(reservation))),
                      () -> unlessDraining(node, () -> delegate.terminateNode(node, source, binding)));
    }

    /// The operator's delete. DELETING is committed before the provider is asked, so from then on the node is not admitted under this reservation, and a repeat,
    /// also by the next leader, goes on from there. `allowed` runs before that commit and again in the continuation of the witness: what changed in between
    /// refuses the provider call.
    @Override
    public Promise<Unit> deleteMachine(NodeId node, Supplier<Promise<Unit>> allowed) {
        return ensureTerminationInventory().flatMap(_ -> allowed.get())
                                         .flatMap(_ -> reservedDeleting(node))
                                         .flatMap(deleting -> deleteReserved(node, deleting, allowed));
    }

    private Promise<CapacityReservationValue> reservedDeleting(NodeId node) {
        return records().reservation(node)
                      .toResult(MachineDeleteRefusal.NotReserved.notReserved(node))
                      .async()
                      .flatMap(read -> commitDeleting(node, read));
    }

    private Promise<CapacityReservationValue> commitDeleting(NodeId node, CapacityReservationValue read) {
        if (read.admission() == AdmissionState.DELETING) {
            return Promise.success(read);
        }

        var deleting = records().replace(node, read, read.withAdmission(AdmissionState.DELETING));

        return transact(records().recordKey(node), List.of(deleting)).flatMap(_ -> committedDeleting(node));
    }

    /// The store decides, not the answer of the commit: a commit refused because another delete came first finds DELETING here and goes on; any other refused
    /// commit ends the delete.
    private Promise<CapacityReservationValue> committedDeleting(NodeId node) {
        return records().reservation(node)
                      .filter(value -> value.admission() == AdmissionState.DELETING)
                      .toResult(MachineDeleteRefusal.Refused.refused(node, MachineDeleteRefusal.Reason.CHANGED))
                      .async();
    }

    /// The instance is resolved before the witness, as in [#resolveAndIssue]. None resolved: no provider call; the listing closes the reservation.
    private Promise<Unit> deleteReserved(NodeId node,
                                         CapacityReservationValue deleting,
                                         Supplier<Promise<Unit>> allowed) {
        var source = SourceName.sourceNameOrDefault(deleting.sourceName());
        var binding = deleting.sourceBinding();

        return delegate.ownInstancesOf(node, source, binding)
                       .flatMap(instances -> resolvedInstance(node, instances).async())
                       .flatMap(instance -> instance.fold(Promise::unitPromise,
                                                          id -> deleteFenced(node, source, deleting, id, allowed)))
                       .flatMap(_ -> instancesForNode(node, source, binding).mapToUnit());
    }

    private Promise<Unit> deleteFenced(NodeId node,
                                       SourceName source,
                                       CapacityReservationValue deleting,
                                       InstanceId instance,
                                       Supplier<Promise<Unit>> allowed) {
        return fenced(List.of(records().witness(node, Option.some(deleting))),
                      () -> allowed.get()
                                   .flatMap(_ -> delegate.terminateInstance(instance,
                                                                            source,
                                                                            deleting.sourceBinding())));
    }

    /// The port of C1 (see [FencePort]): submit a witness-only leader transaction, then, in its continuation, run `effect` only if the
    /// witness was accepted no more than `applyTimeout` after submit (this node's monotonic clock) and a fresh read of [#activation] still
    /// pairs a present leader with the generation submitted under. It always fails with a typed cause, never `false`: this differs from
    /// [#transact] on purpose, so every caller sees why the effect did not run.
    @Override
    public <T> Promise<T> fenced(List<KVCommand.ReadWitness<AetherKey>> guards, Supplier<Promise<T>> effect) {
        return activation().fold(() -> FenceFailure.NotLeader.notLeader().promise(),
                                 submitted -> witnessed(submitted, nanoClock.getAsLong(), guards, effect));
    }

    private <T> Promise<T> witnessed(Activation submitted,
                                     long submittedAt,
                                     List<KVCommand.ReadWitness<AetherKey>> guards,
                                     Supplier<Promise<T>> effect) {
        var id = UUID.randomUUID().toString();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(records().ledgerKey(),
                                                                              id,
                                                                              submitted.value(),
                                                                              guards,
                                                                              List.of());

        return apply.apply(List.of(command))
                    .flatMap(results -> witnessOutcome(results, id))
                    .flatMap(_ -> stillCurrent(submitted, submittedAt))
                    .flatMap(_ -> effect.get());
    }

    /// Accepted only on an accepted result of THIS transaction: a refusal, and an answer that does not carry the transaction at all, both
    /// refuse the witness.
    private static Promise<Unit> witnessOutcome(List<Object> results, String id) {
        var result = resultOf(results, id);

        return result.filter(KVCommand.TransactionResult::accepted)
                     .fold(() -> refusedWitness(result),
                           _ -> Promise.unitPromise());
    }

    private static Promise<Unit> refusedWitness(Option<KVCommand.TransactionResult> result) {
        return FenceFailure.LeadershipNotWitnessed.leadershipNotWitnessed(result.flatMap(KVCommand.TransactionResult::refusal)
                                                                                .map(KVCommand.Refusal::kind)
                                                                                .or(KVCommand.RefusalKind.UNKNOWN)).promise();
    }

    /// The continuation's checks, in order: the elapsed time since submit, then the activation re-read.
    private Promise<Unit> stillCurrent(Activation submitted, long submittedAt) {
        return nanoClock.getAsLong() - submittedAt > applyTimeout.nanos()
               ? FenceFailure.WitnessExpired.witnessExpired().promise()
               : unchanged(submitted);
    }

    private Promise<Unit> unchanged(Activation submitted) {
        return activation().filter(current -> current.generation() == submitted.generation())
                         .fold(() -> FenceFailure.ActivationChanged.activationChanged().promise(),
                               _ -> Promise.unitPromise());
    }

    @Override
    public Promise<InstanceInfo> provisionNode(ProvisionSpec spec, String expectedBinding) {
        return provisionBound(spec, expectedBinding);
    }

    @Override
    public Promise<Unit> terminateNode(NodeId node, SourceName source, String expectedBinding) {
        return ensureTerminationInventory().flatMap(_ -> terminateBound(node, source, expectedBinding));
    }

    @Override
    public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source, String expectedBinding) {
        return delegate.instancesForNode(node, source, expectedBinding)
                       .flatMap(instances -> settleListing(instances, node, source, expectedBinding));
    }

    @Override
    public org.pragmatica.lang.Result<String> sourceBinding(SourceName source) {
        return delegate.sourceBinding(source);
    }

    @Override
    public org.pragmatica.lang.Result<String> providerKindOf(SourceName source) {
        return delegate.providerKindOf(source);
    }

    @Override
    public boolean isCloudManaged() {
        return delegate.isCloudManaged();
    }

    @org.pragmatica.lang.Contract
    @Override
    public void resetProvisionerState(Option<ClusterName> name) {
        delegate.resetProvisionerState(name);
    }

    @Override
    public Promise<ActionResult> executeAction(NodeAction action) {
        return switch (action) {
            case NodeAction.StartNode start -> provisionNode(start.spec()).map(ActionResult.NodeStarted::new);
            case NodeAction.MigrateSlices _ -> EnvironmentError.operationNotSupported("migrateSlices").promise();
        };
    }
}
