// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.pragmatica.aether.environment.*;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Every test here either returns at once or waits on a promise the test itself controls: a ceiling or guard that is missing must fail the test, not hang it.
@org.junit.jupiter.api.Timeout(20)
class CapacityControlledLifecycleTest {
    private static final NodeId CORE = new NodeId("core");
    private static final LeaderValue LEADER = new LeaderValue(CORE, 1);
    private static final SourceName EAST = SourceName.sourceName("east").unwrap();
    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });
    private final AtomicInteger creates = new AtomicInteger();
    private final AtomicInteger lookups = new AtomicInteger();
    private final AtomicInteger listings = new AtomicInteger();
    private final java.util.Set<String> queryFailures = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /// What the provider answers when it is asked for one instance by its id; an id absent here is not found.
    private final Map<String, Promise<InstanceInfo>> byId = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<String> byIdReads = new java.util.concurrent.CopyOnWriteArrayList<>();
    /// The source and the account binding of each by-id read.
    private final List<String> byIdAccounts = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Option<Promise<InstanceInfo>> createOutcome = Option.none();
    private java.util.function.Function<SourceName, String> bindingOf = _ -> "binding";
    /// What the provider's listing answers while a fleet inventory is being initialized; a test holds it pending to keep the initialization in flight.
    private final java.util.concurrent.atomic.AtomicReference<Promise<List<InstanceInfo>>> listing = new java.util.concurrent.atomic.AtomicReference<>(Promise.success(List.of()));
    /// What the provider lists for a source that has instances of its own; a source absent here answers with `listing`.
    /// Sources whose provider listing fails.
    private final java.util.Set<String> failingSources = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, List<InstanceInfo>> sourceInstances = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicReference<List<InstanceInfo>> inventory = new java.util.concurrent.atomic.AtomicReference<>(List.of());
    private final NodeLifecycleManager provider = new NodeLifecycleManager() {
        @Override public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            creates.incrementAndGet();
            assertThat(ledger().allocated()).as("the reservation is committed before the provider is asked").isGreaterThanOrEqualTo(creates.get());
            return createOutcome.or(() -> Causes.cause("Provider timed out after accepting request").promise());
        }
        @Override public Promise<InstanceInfo> provisionNode(ProvisionSpec spec, String binding) { return provisionNode(spec); }
        @Override public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source, String binding) { return instancesForNode(node, source); }
        @Override public Promise<Unit> terminateNode(NodeId node, SourceName source, String binding) { return terminateNode(node); }
        @Override public Promise<Unit> terminateNode(NodeId node) { return Promise.unitPromise(); }
        @Override public Promise<ActionResult> executeAction(NodeAction action) { return Causes.cause("unused").promise(); }
        @Override public org.pragmatica.lang.Result<String> sourceBinding(SourceName source) { return org.pragmatica.lang.Result.success(bindingOf.apply(source)); }
        @Override public boolean isCloudManaged() { return true; }
        @Override public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
            lookups.incrementAndGet();
            return queryFailures.contains(node.id()) ? Causes.cause("transient inventory failure").promise() : Promise.success(inventory.get());
        }
        @Override public Promise<InstanceInfo> instanceStatus(InstanceId instance, SourceName source) {
            byIdReads.add(instance.value());
            return Option.option(byId.get(instance.value())).or(() -> EnvironmentError.instanceNotFound(instance).promise());
        }
        @Override public Promise<InstanceInfo> instanceStatus(InstanceId instance, SourceName source, String binding) {
            byIdAccounts.add(source.value() + "/" + binding);
            return instanceStatus(instance, source);
        }
        @Override public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            listings.incrementAndGet();
            return listing.get();
        }
        @Override public Promise<List<InstanceInfo>> listInstances(Map<String, String> filter, SourceName source, String binding) {
            listings.incrementAndGet();
            if (failingSources.contains(source.value())) {
                return Causes.<List<InstanceInfo>>cause(source.value() + " credentials rejected").promise();
            }
            return Option.option(sourceInstances.get(source.value())).fold(listing::get, Promise::success);
        }
    };
    private final CapacityControlledLifecycle lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
        commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 1);

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void seed(KVCommand command) { store.process(store.createBatch(List.of(command))); }

    private static final String EAST_TOML = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.east]
        type = "forge"
        [source.east.core]
        count = 3
        """;

    private void commitEastConfig(String toml) {
        seed(new KVCommand.Put<>(AetherKey.ClusterConfigKey.CURRENT,
            new AetherValue.ClusterConfigValue(Option.some(toml), "test", "1.0.0", List.of(), 3, 3, "forge", 1, 0)));
    }

    /// A committed configuration is replaced by a leader transaction (a plain put is only the first commit).
    private void replaceEastConfig(String toml) {
        var key = AetherKey.ClusterConfigKey.CURRENT;
        var before = store.get(key);
        seed(new KVCommand.LeaderTransaction<>(key, java.util.UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, before, Option.some(
                new AetherValue.ClusterConfigValue(Option.some(toml), "test", "1.0.0", List.of(), 3, 3, "forge", 2, 0))))));
    }

    private void initialize(int allocated) {
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        commitEastConfig(EAST_TOML);
        seed(new KVCommand.LeaderTransaction<>(AetherKey.CapacityLedgerKey.INSTANCE, java.util.UUID.randomUUID().toString(), LEADER, List.of(), java.util.List.of(new KVCommand.Mutation<>(AetherKey.CapacityLedgerKey.INSTANCE, Option.none(), org.pragmatica.lang.Option.some(new AetherValue.CapacityLedgerValue(allocated, 1, true))))));
    }

    private AetherValue.CapacityLedgerValue ledger() {
        return store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, AetherValue.CapacityLedgerValue.class).unwrap();
    }

    private ProvisionSpec spec(String node, String source) {
        return ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "size", "worker",
            ProvisionContext.forBootstrap(ClusterName.clusterName("test").unwrap(), "worker", SourceName.sourceName(source).unwrap(), node)).unwrap();
    }

    @Test
    void unresolvedIdentityCannotBeReusedEvenWithSpareFleetCapacity() {
        initialize(0);
        lifecycle.provisionNode(spec("first", "east")).await();
        var recovered = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 10);
        var failure = recovered.provisionNode(spec("first", "east")).await().fold(cause -> cause.message(), _ -> "success");
        assertThat(failure).contains("Existing capacity reservation");
        assertThat(creates.get()).isEqualTo(1);
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    @Test
    void ambiguousCreate_retainsGlobalCapacityAcrossSourcesAndLeaderInstances() {
        initialize(0);
        assertThat(lifecycle.provisionNode(spec("first", "east")).await().isFailure()).isTrue();
        assertThat(lifecycle.provisionNode(spec("second", "west")).await().isFailure()).isTrue();
        var recovered = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 1);
        assertThat(recovered.provisionNode(spec("first", "east")).await().isFailure()).isTrue();
        assertThat(creates.get()).isEqualTo(1);
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    @Test
    void emptyInventory_doesNotReleaseAnUncertainCreate() {
        initialize(0);
        lifecycle.provisionNode(spec("first", "east")).await();
        lifecycle.instancesForNode(new NodeId("first"), SourceName.sourceName("east").unwrap()).await().unwrap();
        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isPresent()).isTrue();
    }

    @Test
    void confirmedAbsenceOfPreviouslyObservedNode_releasesExactlyOneSlot() {
        initialize(1);
        var key = new AetherKey.CapacityReservationKey(new NodeId("first"));
        observeReservation("first", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        lifecycle.instancesForNode(new NodeId("first"), SourceName.sourceName("east").unwrap()).await().unwrap();
        lifecycle.instancesForNode(new NodeId("first"), SourceName.sourceName("east").unwrap()).await().unwrap();
        assertThat(ledger().allocated()).isZero();
        assertThat(store.get(key).isEmpty()).isTrue();
    }
    @Test
    void intendedCoreRole_isCommittedBeforeProviderDispatchAndSurvivesUncertainty() {
        initialize(0);
        var coreSpec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "size", "core",
            ProvisionContext.forBootstrap(ClusterName.clusterName("test").unwrap(), "core",
                SourceName.sourceName("east").unwrap(), "new-core")).unwrap();
        lifecycle.provisionNode(coreSpec).await();
        var reservation = store.getTyped(new AetherKey.CapacityReservationKey(new NodeId("new-core")),
            AetherValue.CapacityReservationValue.class).unwrap();
        assertThat(reservation.intendedRole()).isEqualTo("core");
        assertThat(reservation.phase()).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        inventory.set(List.of(observedCore("new-core")));
        lifecycle.instancesForNode(new NodeId("new-core"), SourceName.sourceName("east").unwrap()).await().unwrap();
        var observed = store.getTyped(new AetherKey.CapacityReservationKey(new NodeId("new-core")),
            AetherValue.CapacityReservationValue.class).unwrap();
        assertThat(observed.intendedRole()).isEqualTo("core");
        assertThat(observed.phase()).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
    }

    /// AP-7 (G1-a): the provider refused the create because the server named for this NodeId already exists with this create's labels. The
    /// create HAS happened, so the reservation is OBSERVED with that instance, counted once, and no refusal is recorded.
    @Test
    void createRefusedBecauseTheServerAlreadyExists_adoptsItAsObservedAndRecordsNoRefusal() {
        initialize(0);
        var existing = observedCore("first");
        createOutcome = Option.some(EnvironmentError.alreadyExists(OperationId.operationId("first").unwrap(), existing).promise());

        var adopted = lifecycle.provisionNode(spec("first", "east")).await();

        assertThat(adopted.isSuccess()).as("an existing server is the answer, not a failure: %s", adopted).isTrue();
        assertThat(adopted.unwrap()).isEqualTo(existing);
        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(creates.get()).as("the provider was asked once and never again").isEqualTo(1);
    }

    /// The name is held by a server that is not this create's: nothing is adopted and the reservation stays an uncertain create, examined
    /// by lookup, never released as a refusal and never created again.
    @Test
    void createRefusedBecauseTheNameIsHeldByAnotherServer_adoptsNothingAndStaysUncertain() {
        initialize(0);
        createOutcome = Option.some(EnvironmentError.nameHeldByOther(OperationId.operationId("first").unwrap(),
                                                                     new org.pragmatica.aether.environment.InstanceId("foreign")).promise());

        var refused = lifecycle.provisionNode(spec("first", "east")).await();

        assertThat(refused.isFailure()).isTrue();
        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(creates.get()).isEqualTo(1);
    }

    @Test
    void discoveredProviderCoreLabel_doesNotCreateCoreAdmissionAuthority() {
        initialize(0);
        inventory.set(List.of(observedCore("unreserved")));
        lifecycle.instancesForNode(new NodeId("unreserved"), SourceName.sourceName("east").unwrap()).await().unwrap();
        var observed = store.getTyped(new AetherKey.CapacityReservationKey(new NodeId("unreserved")),
            AetherValue.CapacityReservationValue.class).unwrap();
        assertThat(observed.intendedRole()).isEmpty();
        assertThat(observed.phase()).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    /// A reservation as production leaves it: an observed one names the instance it was observed on.
    private void observeReservation(String node, String role, AetherValue.CapacityReservationPhase phase) {
        var reservation = new AetherValue.CapacityReservationValue("east", "binding", role, phase);
        seedReservation(node, phase == AetherValue.CapacityReservationPhase.OBSERVED ? reservation.withInstanceId("instance-" + node) : reservation);
    }

    private void seedReservation(String node, AetherValue.CapacityReservationValue reservation) {
        var key = new AetherKey.CapacityReservationKey(new NodeId(node));
        seed(new KVCommand.LeaderTransaction<>(key, node, LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.none(), Option.some(reservation)))));
    }

    /// #1404 / D1: what the leader reconciler counts as capacity. An uncertain create is DISPATCHED, a provider-listed one OBSERVED,
    /// and a released one is not capacity at all; roles are told apart.
    @Test
    void allocatedNodes_reportsEveryUnreleasedReservationOfTheRoleWithItsPhase() {
        initialize(0);
        observeReservation("dispatched-core", "core", AetherValue.CapacityReservationPhase.DISPATCHED);
        observeReservation("observed-core", "core", AetherValue.CapacityReservationPhase.OBSERVED);
        observeReservation("released-core", "core", AetherValue.CapacityReservationPhase.RELEASED);
        observeReservation("a-worker", "worker", AetherValue.CapacityReservationPhase.OBSERVED);

        assertThat(lifecycle.allocatedNodes("core")).containsOnly(
            Map.entry(new NodeId("dispatched-core"), AetherValue.CapacityReservationPhase.DISPATCHED),
            Map.entry(new NodeId("observed-core"), AetherValue.CapacityReservationPhase.OBSERVED));
        assertThat(lifecycle.allocatedNodes("worker")).containsOnlyKeys(new NodeId("a-worker"));
        assertThat(lifecycle.allocatedNodes("worker", lifecycle.sourceOf(new NodeId("a-worker")).unwrap())).containsOnlyKeys(new NodeId("a-worker"));
        assertThat(lifecycle.allocatedNodes("worker", SourceName.sourceName("another").unwrap())).isEmpty();
    }

    /// F6 (s25), the removal half: provider-confirmed absence deletes the dead worker's NodePlacement in the transaction that releases its slot.
    @Test
    void confirmedProviderAbsenceRemovesStalePlacementAlongsideReservation() {
        initialize(1);
        var node = new NodeId("dead-worker");
        var key = new AetherKey.CapacityReservationKey(node);
        observeReservation("dead-worker", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        seed(new KVCommand.Put<>(new AetherKey.NodePlacementKey(node), new AetherValue.NodePlacementValue("east", Option.none(), "instance")));

        lifecycle.instancesForNode(node, SourceName.sourceName("east").unwrap()).await().unwrap();

        assertThat(store.get(key).isEmpty()).isTrue();
        assertThat(store.get(new AetherKey.NodePlacementKey(node)).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isZero();
    }

    /// A refused create's RELEASED evidence is cleaned up through the ledger without a placement to remove.
    @Test
    void releaseOfRefusalEvidence_leavesAnUnrelatedPlacementAlone() {
        initialize(1);
        var node = new NodeId("refused");
        observeReservation("refused", "worker", AetherValue.CapacityReservationPhase.RELEASED);
        seed(new KVCommand.Put<>(new AetherKey.NodePlacementKey(node), new AetherValue.NodePlacementValue("east", Option.none(), "instance")));

        lifecycle.reconcileRefusals().await().unwrap();

        assertThat(store.get(new AetherKey.CapacityReservationKey(node)).isEmpty()).isTrue();
        assertThat(store.get(new AetherKey.NodePlacementKey(node)).isPresent()).isTrue();
    }

    /// The continuing inventory adopts what the provider lists and, once the provider has listed a node and then stops listing it, releases
    /// its slot. A DISPATCHED reservation (the create may have happened) is never released by an empty listing.
    @Test
    void continuingInventory_releasesObservedAbsenceButKeepsUncertainCreate() {
        initialize(0);
        lifecycle.provisionNode(spec("first", "east")).await();

        lifecycle.reconcileInventory().await().unwrap();
        assertThat(ledger().allocated()).as("an empty listing does not release a create that may have happened").isEqualTo(1);
        assertThat(lookups.get()).as("an uncertain create is not even looked up for absence").isZero();
        assertThat(store.getTyped(new AetherKey.CapacityReservationKey(new NodeId("first")), AetherValue.CapacityReservationValue.class)
            .unwrap().phase()).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);

        listing.set(Promise.success(List.of(observedCore("first"))));
        lifecycle.reconcileInventory().await().unwrap();
        assertThat(store.getTyped(new AetherKey.CapacityReservationKey(new NodeId("first")), AetherValue.CapacityReservationValue.class)
            .unwrap().phase()).as("the listing adopts the create").isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);

        listing.set(Promise.success(List.of()));
        inventory.set(List.of());
        lifecycle.reconcileInventory().await().unwrap();
        assertThat(ledger().allocated()).as("observed once, then confirmed absent").isZero();
    }

    /// Absence is confirmed against the listing of the allocation's own source: a node another source holds is not looked up, and a node the
    /// listing shows is not looked up either.
    @Test
    void continuingInventory_confirmsOnlyTheListedSourcesUnlistedAllocations() {
        initialize(2);
        observeReservation("listed", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        var elsewhere = new AetherKey.CapacityReservationKey(new NodeId("elsewhere"));
        seed(new KVCommand.LeaderTransaction<>(elsewhere, "elsewhere", LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(elsewhere, Option.none(), Option.some(
                new AetherValue.CapacityReservationValue("west", "binding", "worker", AetherValue.CapacityReservationPhase.OBSERVED))))));
        listing.set(Promise.success(List.of(observedCore("listed"))));

        lifecycle.reconcileInventory().await().unwrap();

        assertThat(lookups.get()).as("neither the listed node nor the other source's node is looked up").isZero();
        assertThat(ledger().allocated()).isEqualTo(2);
    }

    /// Sources reconcile in isolated lanes: one whose listing fails leaves its allocations for the next pass and does not stop the sources after it.
    @Test
    void continuingInventory_anUnavailableSourceDoesNotStopTheNextSource() {
        initialize(1);
        seed(new KVCommand.LeaderTransaction<>(AetherKey.ClusterConfigKey.CURRENT, "two-sources", LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(AetherKey.ClusterConfigKey.CURRENT, store.get(AetherKey.ClusterConfigKey.CURRENT), Option.some(
                new AetherValue.ClusterConfigValue(Option.some(EAST_TOML + """
                    [source.west]
                    type = "forge"
                    [source.west.worker]
                    count = 1
                    """), "test", "1.0.0", List.of(), 3, 3, "forge", 2, 0))))));
        var gone = new AetherKey.CapacityReservationKey(new NodeId("gone"));
        seed(new KVCommand.LeaderTransaction<>(gone, "gone", LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(gone, Option.none(), Option.some(
                new AetherValue.CapacityReservationValue("west", "binding", "worker", AetherValue.CapacityReservationPhase.OBSERVED).withInstanceId("instance-gone"))))));
        failingSources.add("east");
        listing.set(Promise.success(List.of()));

        lifecycle.reconcileInventory().await().unwrap();

        assertThat(store.get(gone).isEmpty()).as("west's absent allocation was confirmed and released although east's listing failed").isTrue();
        assertThat(ledger().allocated()).isZero();
    }

    /// A failed or partial listing establishes no absence.
    @Test
    void continuingInventory_aFailedListingReleasesNothing() {
        initialize(1);
        observeReservation("first", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        listing.set(Causes.cause("provider unavailable").promise());

        lifecycle.reconcileInventory().await();

        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isPresent()).isTrue();
    }

    @Test
    void continuingInventory_doesNothingWithoutLeadership() {
        initialize(1);
        observeReservation("first", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        var follower = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> false, () -> 1);

        follower.reconcileInventory().await().unwrap();

        assertThat(listings.get()).isZero();
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    /// A pass already in flight is not stacked: the provider is not asked twice while a listing is outstanding.
    @Test
    void continuingInventory_stacksNoSecondPassWhileOneIsOutstanding() {
        initialize(0);
        var pending = Promise.<List<InstanceInfo>>promise();
        listing.set(pending);

        var first = lifecycle.reconcileInventory();
        var before = listings.get();
        lifecycle.reconcileInventory().await().unwrap();

        assertThat(listings.get()).isEqualTo(before);
        pending.succeed(List.of());
        first.await().unwrap();
    }

    /// Source admission is bounded: one create per source binding at a time. The second request defers before it reserves capacity or
    /// reaches the provider, with the typed pre-dispatch refusal.
    @Test
    void busySource_defersBeforeAnotherReservationOrProviderCall() {
        initialize(0);
        var wide = roomy(2, org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING);
        var held = Promise.<InstanceInfo>promise();
        createOutcome = Option.some(held);
        var first = wide.provisionNode(spec("first", "east"));

        var refused = wide.provisionNode(spec("second", "east")).await();

        assertThat(refused.isFailure()).isTrue();
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE));
        assertThat(creates.get()).as("capacity for a second create exists; the busy source alone refused it").isEqualTo(1);
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("second"))).isEmpty()).isTrue();
        held.fail(Causes.cause("ambiguous result"));
        assertThat(first.await().isFailure()).isTrue();
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    /// At most thirty-two missing allocations are confirmed per pass, and the start rotates, so allocations whose lookup keeps failing
    /// cannot starve the ones behind them.
    @Test
    void boundedAbsencePass_rotatesPastFailuresInsteadOfStarvingLaterAllocations() {
        initialize(64);
        for (int index = 0; index < 64; index++) {
            var node = "node-%02d".formatted(index);
            observeReservation(node, "worker", AetherValue.CapacityReservationPhase.OBSERVED);
            if (index < 32) queryFailures.add(node);
        }

        lifecycle.reconcileInventory().await().unwrap();
        assertThat(lookups.get()).isEqualTo(32);
        assertThat(ledger().allocated()).isEqualTo(64);

        lifecycle.reconcileInventory().await().unwrap();
        assertThat(lookups.get()).isEqualTo(64);
        assertThat(ledger().allocated()).isEqualTo(32);

        queryFailures.clear();
        lifecycle.reconcileInventory().await().unwrap();
        assertThat(ledger().allocated()).isZero();
    }

    /// A ledger restored without the committed configuration it was inventoried under cannot admit creates.
    @Test
    void restoredLedgerWithoutConfiguration_cannotAdmitCreates() {
        initialize(0);
        seed(new KVCommand.Remove<>(AetherKey.ClusterConfigKey.CURRENT));

        var refused = lifecycle.provisionNode(spec("first", "east")).await();

        refused.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("admitted without configuration"));
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE));
        assertThat(creates.get()).isZero();
        assertThat(ledger().allocated()).isZero();
    }

    private static final String WEST_BLOCK = """
        [source.west]
        type = "forge"
        [source.west.worker]
        count = 1
        """;

    /// Inventory is per source (#2142): a configuration commit that names a source nobody has listed yet is inventoried before the next
    /// admission reserves, while an admission under an unchanged configuration reuses the inventory taken for the one before it.
    @Test
    void configurationNamingAnUninventoriedSource_isInventoriedAgainBeforeAdmission() {
        initialize(0);
        lifecycle.provisionNode(spec("first", "east")).await();
        var afterFirst = listings.get();

        lifecycle.provisionNode(spec("second", "east")).await();
        assertThat(listings.get()).as("same configuration: the inventory taken for the first admission serves the second").isEqualTo(afterFirst);

        replaceEastConfig(EAST_TOML + WEST_BLOCK);
        lifecycle.provisionNode(spec("third", "east")).await();

        assertThat(listings.get()).as("the newly named source is inventoried before admission").isGreaterThan(afterFirst);
    }

    /// The other half: a committed change that names no new source leaves nothing uninventoried, so it costs no listing.
    @Test
    void configurationChangeNamingNoNewSource_isNotInventoriedAgain() {
        initialize(0);
        var wide = roomy(5, org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING);
        wide.provisionNode(spec("first", "east")).await();
        var afterFirst = listings.get();

        replaceEastConfig(EAST_TOML.replace("count = 3", "count = 4"));
        wide.provisionNode(spec("second", "east")).await();

        assertThat(listings.get()).as("every committed source was already inventoried").isEqualTo(afterFirst);
        assertThat(creates.get()).isEqualTo(2);
    }

    /// A failure to inventory is the typed pre-dispatch refusal, not an opaque cause.
    @Test
    void failedAdmissionInventory_isTheTypedRefusal() {
        initialize(0);
        replaceEastConfig(EAST_TOML.replace("count = 3", "count = 5"));
        listing.set(Causes.cause("provider unavailable").promise());

        var refused = lifecycle.provisionNode(spec("first", "east")).await();

        assertThat(refused.isFailure()).isTrue();
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE));
        assertThat(creates.get()).isZero();
    }

    private CapacityControlledLifecycle roomy(int limit, org.pragmatica.lang.io.TimeSpan ceiling) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> limit, ceiling);
    }

    /// At most four source bindings create at once in a process; the fifth defers before it reserves or reaches the provider, and a
    /// slot freed by a completed create is available again.
    @Test
    void admission_isBoundedToFourSourceBindingsAtOnce() {
        initialize(0);
        bindingOf = source -> "binding-" + source.value();
        var wide = roomy(10, org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING);
        var held = Promise.<InstanceInfo>promise();
        createOutcome = Option.some(held);
        var pending = new java.util.ArrayList<Promise<InstanceInfo>>();
        for (var name : List.of("s1", "s2", "s3", "s4")) pending.add(wide.provisionNode(spec("node-" + name, name)));

        var refused = wide.provisionNode(spec("node-s5", "s5")).await();

        assertThat(creates.get()).isEqualTo(4);
        refused.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("a fifth binding was admitted"));
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE));
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("node-s5"))).isEmpty()).isTrue();
        held.fail(Causes.cause("ambiguous result"));
        pending.forEach(Promise::await);
        createOutcome = Option.none();
        assertThat(wide.provisionNode(spec("node-s5", "s5")).await().isFailure()).as("reached the provider, which timed out").isTrue();
        assertThat(creates.get()).isEqualTo(5);
    }

    /// A completed create frees its binding: the next admission on the same binding reaches the provider.
    @Test
    void completedCreate_freesItsSourceBinding() {
        initialize(0);
        var wide = roomy(2, org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING);

        wide.provisionNode(spec("first", "east")).await();
        wide.provisionNode(spec("second", "east")).await();

        assertThat(creates.get()).isEqualTo(2);
    }

    /// A create the provider never answers does not hold its binding for ever: at the ceiling it fails and the binding is free.
    @Test
    void hungCreate_releasesItsSourceBindingAtTheCeiling() {
        initialize(0);
        var wide = roomy(2, org.pragmatica.lang.io.TimeSpan.timeSpan(100).millis());
        createOutcome = Option.some(Promise.<InstanceInfo>promise());

        var hung = wide.provisionNode(spec("first", "east")).await();
        createOutcome = Option.none();
        wide.provisionNode(spec("second", "east")).await();

        assertThat(hung.isFailure()).isTrue();
        assertThat(creates.get()).as("the second admission reached the provider: the binding was free").isEqualTo(2);
    }

    /// An inventory the provider never answers does not hold the initialization for ever: at the ceiling it fails and the next
    /// admission initializes again instead of being told that initialization is in progress.
    @Test
    void hungInventory_releasesTheInitializationAtTheCeiling() {
        initialize(0);
        var wide = roomy(2, org.pragmatica.lang.io.TimeSpan.timeSpan(100).millis());
        listing.set(Promise.<List<InstanceInfo>>promise());

        assertThat(wide.provisionNode(spec("first", "east")).await().isFailure()).isTrue();
        listing.set(Promise.success(List.of()));
        var second = wide.provisionNode(spec("second", "east")).await();

        assertThat(creates.get()).as("the second admission initialized the inventory and reached the provider").isEqualTo(1);
        second.onFailure(cause -> assertThat(cause).isNotInstanceOf(FleetInventoryInitializing.class));
    }

    /// A configuration committed while the inventory was being taken is not the configuration it was taken under: the admission is refused
    /// before it reserves.
    @Test
    void configurationCommittedDuringInventory_refusesTheAdmission() {
        initialize(0);
        var pending = Promise.<List<InstanceInfo>>promise();
        listing.set(pending);

        var first = lifecycle.provisionNode(spec("first", "east"));
        replaceEastConfig(EAST_TOML.replace("count = 3", "count = 4"));
        pending.succeed(List.of());
        var refused = first.await();

        refused.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("admitted under a stale inventory"));
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE));
        assertThat(creates.get()).isZero();
        assertThat(ledger().allocated()).isZero();
    }

    /// The reservation commit witnesses the configuration it was admitted under: a configuration committed between the admission check and
    /// the commit rejects the transaction, so no reservation is written and the provider is not asked.
    @Test
    void configurationCommittedBeforeTheReservationCommit_rejectsTheReservation() {
        initialize(0);
        var raced = new java.util.concurrent.atomic.AtomicBoolean();
        var racing = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, commands -> {
            if (commands.stream().anyMatch(this::reservesCapacity) && raced.compareAndSet(false, true)) {
                replaceEastConfig(EAST_TOML.replace("count = 3", "count = 4"));
            }
            return Promise.success(store.process(store.createBatch(commands)));
        }, () -> true, () -> 1);

        var refused = racing.provisionNode(spec("first", "east")).await();

        assertThat(raced.get()).as("the race was staged").isTrue();
        refused.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("reserved under a stale configuration"));
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE));
        assertThat(creates.get()).isZero();
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private boolean reservesCapacity(KVCommand command) {
        return command instanceof KVCommand.LeaderTransaction transaction
               && ((List<KVCommand.Mutation<AetherKey, AetherValue>>) transaction.mutations()).stream()
                                                                                               .anyMatch(mutation -> mutation.key() instanceof AetherKey.CapacityReservationKey);
    }

    private void commitSourceConfig() {
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        seed(new KVCommand.Put<>(AetherKey.ClusterConfigKey.CURRENT,
                                 new AetherValue.ClusterConfigValue(Option.none(), "test", "1.0.0", List.of(), 3, 3, "", 1L, 0L)));
    }

    /// A second provision that arrives while the first is still initializing the fleet inventory fails with the TYPED transient cause, which is
    /// what lets a caller that can wait (the replacement reconciler) defer instead of treating it as a refusal (#2098). Once the initialization
    /// finishes the same call is not refused for it.
    @Test
    void aProvisionDuringInventoryInitialization_failsWithTheTypedTransientCause() {
        commitSourceConfig();
        var pending = Promise.<List<InstanceInfo>>promise();

        listing.set(pending);
        var first = lifecycle.provisionNode(spec("first", "east"));
        var second = lifecycle.provisionNode(spec("second", "east")).await();

        assertThat(second.isFailure()).isTrue();
        second.onFailure(cause -> assertThat(cause).isInstanceOf(FleetInventoryInitializing.class));
        assertThat(creates.get()).as("nothing was dispatched while the inventory was being initialized").isZero();

        pending.succeed(List.of());
        first.await();
        var third = lifecycle.provisionNode(spec("third", "east")).await();

        assertThat(ledger().inventoryComplete()).isTrue();
        third.onFailure(cause -> assertThat(cause).isNotInstanceOf(FleetInventoryInitializing.class));
    }

    private static String operatorConfig(String source) {
        return """
            config_version = "1.0.0"
            [cluster]
            name = "test"
            version = "1.0.0"
            [source.%s]
            type = "cloud"
            provider = "hetzner"
            credentials = "token"
            region = "region"
            [source.%s.core]
            count = 3
            instance_type = "small"
            """.formatted(source, source);
    }

    private long configVersion = 2L;

    private void commitOperatorConfig() {
        commitOperatorConfig("east");
    }

    private void commitOperatorConfig(String source) {
        seed(new KVCommand.Put<>(AetherKey.ClusterConfigKey.CURRENT,
                                 new AetherValue.ClusterConfigValue(Option.some(operatorConfig(source)), "test", "1.0.0", List.of(), 3, 3, "", configVersion++, 0L)));
    }

    /// #2142: the seed completes the inventory for the one implicit local source. An operator configuration committed afterwards names a source
    /// whose pre-existing labelled instance was never listed; admitting on that source before listing it under-counts the fleet and buys a
    /// paid instance past the limit. The source must be inventoried before the ledger admits on it, so the existing instance fills the last slot.
    @Test
    void sourceCommittedAfterTheSeed_isInventoriedBeforeTheLedgerAdmitsOnIt() {
        var twoSlots = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 2);

        commitSourceConfig();
        twoSlots.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        assertThat(ledger().inventoryComplete()).as("the seed completed the inventory").isTrue();
        assertThat(ledger().allocated()).isEqualTo(1);

        sourceInstances.put("east", List.of(observedCore("preexisting")));
        commitOperatorConfig();
        var refusal = twoSlots.provisionNode(spec("second", "east")).await();

        assertThat(creates.get()).as("no create was dispatched past the limit").isEqualTo(1);
        assertThat(ledger().allocated()).as("the pre-existing instance was counted").isEqualTo(2);
        refusal.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("admitted past the limit"))
               .onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE));
    }

    /// Positive control for the test above, and the cost bound of the fix: once a source is inventoried it is not listed again on later
    /// admissions, so the fix adds one listing per source, not one per provision.
    @Test
    void inventoriedSource_isNotListedAgainOnLaterAdmissions() {
        var twoSlots = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 5);

        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        commitOperatorConfig();
        twoSlots.provisionNode(spec("first", "east")).await();
        var afterFirst = listings.get();
        twoSlots.provisionNode(spec("second", "east")).await();

        assertThat(afterFirst).as("the committed source was listed on first admission").isEqualTo(1);
        assertThat(listings.get()).as("and not again on the second").isEqualTo(afterFirst);
        assertThat(creates.get()).isEqualTo(2);
    }

    /// Leader loss: a source listed while this instance is not the active leader is returned unobserved, so it must NOT
    /// be marked inventoried; once leadership is back the source is listed and counted before admission.
    @Test
    void sourceListedWithoutLeadership_isInventoriedAgainOnceLeaderAndNeverAdmittedUncounted() {
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var twoSlots = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), leading::get, () -> 2);

        commitSourceConfig();
        twoSlots.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        sourceInstances.put("east", List.of(observedCore("preexisting")));
        commitOperatorConfig();
        leading.set(false);
        var offLeader = twoSlots.provisionNode(spec("second", "east")).await();
        leading.set(true);
        var refusal = twoSlots.provisionNode(spec("third", "east")).await();

        assertThat(offLeader.isFailure()).as("nothing is admitted while not the leader").isTrue();
        assertThat(creates.get()).as("no create was dispatched past the limit").isEqualTo(1);
        assertThat(ledger().allocated()).as("the pre-existing instance was counted once leader again").isEqualTo(2);
        assertThat(refusal.isFailure()).isTrue();
    }

    /// Even a source with nothing on it is not "inventoried" by a listing taken while not the active leader: nothing was
    /// observed under a term, so the source is listed again when leadership returns.
    @Test
    void emptySourceListedWithoutLeadership_isListedAgainOnceLeader() {
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var twoSlots = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), leading::get, () -> 2);

        commitSourceConfig();
        twoSlots.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        commitOperatorConfig();
        var before = listings.get();
        leading.set(false);
        twoSlots.provisionNode(spec("second", "east")).await();
        leading.set(true);
        twoSlots.provisionNode(spec("third", "east")).await();

        assertThat(listings.get() - before).as("east listed once off-leader and once again as leader").isEqualTo(2);
    }

    /// Termination must not depend on listing an unrelated, newly committed source.
    @Test
    void terminate_succeeds_whenANewlyCommittedSourceCannotBeListed() {
        commitSourceConfig();
        lifecycle.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        commitOperatorConfig();
        failingSources.add("east");
        var node = new NodeId("seeded");

        var terminated = lifecycle.terminateNode(node, SourceName.DEFAULT).await();

        assertThat(terminated.isSuccess()).as("terminate: %s", terminated).isTrue();
        assertThat(listings.get()).as("east was never listed for a termination").isEqualTo(1);
    }

    /// The binding-checked overload carries the same contract: it must not list an unrelated, newly committed source.
    @Test
    void terminateWithBinding_succeeds_whenANewlyCommittedSourceCannotBeListed() {
        commitSourceConfig();
        lifecycle.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        commitOperatorConfig();
        failingSources.add("east");
        var node = new NodeId("seeded");

        var terminated = lifecycle.terminateNode(node, SourceName.DEFAULT, "binding").await();

        assertThat(terminated.isSuccess()).as("terminate with binding: %s", terminated).isTrue();
        assertThat(listings.get()).as("east was never listed for a termination").isEqualTo(1);
    }

    /// A source removed from the configuration and later committed again is listed again: instances created on it in
    /// between were never counted.
    @Test
    void sourceRemovedAndReAdded_isListedAgain() {
        var tenSlots = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 10);

        commitSourceConfig();
        tenSlots.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        commitOperatorConfig("east");
        tenSlots.provisionNode(spec("e1", "east")).await();
        commitOperatorConfig("west");
        tenSlots.provisionNode(spec("w1", "west")).await();
        sourceInstances.put("east", List.of(observedCore("created-while-east-was-absent")));
        commitOperatorConfig("east");
        tenSlots.provisionNode(spec("e2", "east")).await();

        assertThat(ledger().allocated()).as("seeded, e1, w1, the late instance, e2").isEqualTo(5);
    }

    /// The inventory mark can be lost after every source was listed (the commit is refused). The retry must still reach
    /// the mark: sources all seen is not the same as the ledger being complete.
    @Test
    void lostCompletionMark_isRetriedEvenWhenEverySourceWasAlreadyListed() {
        var refuseNext = new java.util.concurrent.atomic.AtomicBoolean(true);
        var flaky = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> refuseNext.getAndSet(false)
                        ? Promise.success(List.<Object>of())
                        : Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 2);

        commitSourceConfig();
        var first = flaky.provisionNode(spec("first", SourceName.DEFAULT.value())).await();
        var second = flaky.provisionNode(spec("second", SourceName.DEFAULT.value())).await();

        assertThat(first.isFailure()).as("the first attempt lost the completion mark").isTrue();
        assertThat(ledger().inventoryComplete()).as("the retry completed it: %s", second).isTrue();
        assertThat(creates.get()).as("and the retry was admitted").isEqualTo(1);
    }

    /// Termination needs only a ledger that is inventoried at all: a configuration committed afterwards, naming a source that cannot be
    /// listed, does not block the termination of a node.
    @Test
    void terminate_succeeds_whenTheConfigurationCommittedSinceCannotBeInventoried() {
        initialize(1);
        observeReservation("x", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        replaceEastConfig(EAST_TOML + WEST_BLOCK);
        failingSources.add("east");
        failingSources.add("west");

        var result = lifecycle.terminateNode(new NodeId("x"), SourceName.sourceName("east").unwrap()).await();

        assertThat(result.isSuccess()).as("terminate: %s", result).isTrue();
        assertThat(listings.get()).as("no source was listed for a termination").isZero();
    }

    /// A new leader instance (an empty inventoried set) terminates without listing the fleet first.
    @Test
    void terminate_onANewLeaderInstance_doesNotListTheFleet() {
        initialize(1);
        observeReservation("x", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
        var fresh = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 1);

        var result = fresh.terminateNode(new NodeId("x"), SourceName.sourceName("east").unwrap()).await();

        assertThat(result.isSuccess()).as("terminate: %s", result).isTrue();
        assertThat(listings.get()).as("provider listings caused by one termination on a fresh instance").isZero();
    }

    /// Leadership lost between the reservation commit and the provider call: the create provably never reached the provider, so its
    /// DISPATCHED reservation is not an uncertain allocation. It cannot be released without the lost leadership, so it is released through
    /// the refusal path once the instance leads again - and not before.
    @Test
    void leadershipLostBeforeDispatch_releasesTheReservationOnceLeaderAgain() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var key = new AetherKey.CapacityReservationKey(new NodeId("first"));
        var lost = new java.util.concurrent.atomic.AtomicBoolean();
        var losing = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, commands -> {
            var results = store.process(store.createBatch(commands));
            if (commands.stream().anyMatch(this::reservesCapacity) && lost.compareAndSet(false, true)) {
                leading.set(false);
            }
            return Promise.success(results);
        }, leading::get, () -> 1);

        var outcome = losing.provisionNode(spec("first", "east")).await();

        assertThat(outcome.isFailure()).isTrue();
        assertThat(creates.get()).as("the provider was never asked to create").isZero();
        losing.reconcileRefusals().await().unwrap();
        assertThat(store.get(key).isPresent()).as("not released while this instance is not the leader").isTrue();
        leading.set(true);
        losing.reconcileInventory().await().unwrap();
        losing.reconcileRefusals().await().unwrap();
        assertThat(losing.allocatedNodes("worker")).as("a create that never reached the provider is not capacity").isEmpty();
        assertThat(store.get(key).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isZero();
    }

    /// Control for the one above: a create that did reach the provider and timed out stays an uncertain allocation, whatever
    /// the reconciliation passes do.
    @Test
    void createReachingTheProvider_staysUncertain_throughRefusalReconciliation() {
        initialize(0);
        lifecycle.provisionNode(spec("first", "east")).await();

        lifecycle.reconcileInventory().await().unwrap();
        lifecycle.reconcileRefusals().await().unwrap();

        assertThat(creates.get()).isEqualTo(1);
        assertThat(lifecycle.allocatedNodes("worker")).containsOnlyKeys(new NodeId("first"));
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    /// Absence is confirmed only for allocations of the binding the listing was taken from: an allocation bound to another binding of
    /// the same source is not looked up at all.
    @Test
    void continuingInventory_doesNotLookUpAnAllocationBoundToAnotherBinding() {
        initialize(1);
        var other = new AetherKey.CapacityReservationKey(new NodeId("old"));
        seed(new KVCommand.LeaderTransaction<>(other, "old", LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(other, Option.none(), Option.some(
                new AetherValue.CapacityReservationValue("east", "old-binding", "worker", AetherValue.CapacityReservationPhase.OBSERVED))))));
        listing.set(Promise.success(List.of()));

        lifecycle.reconcileInventory().await().unwrap();

        assertThat(lookups.get()).as("the other binding's allocation is not looked up").isZero();
        assertThat(store.get(other).isPresent()).isTrue();
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    private static final NodeId SUCCESSOR = new NodeId("successor");

    /// A lifecycle whose leadership drops right after each of the next `flips` reservation commits.
    private CapacityControlledLifecycle losingLeadership(java.util.concurrent.atomic.AtomicBoolean leading, AtomicInteger flips) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, commands -> {
            var results = store.process(store.createBatch(commands));
            if (commands.stream().anyMatch(this::reservesCapacity) && flips.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                leading.set(false);
            }
            return Promise.success(results);
        }, leading::get, () -> 1);
    }

    /// Another node leads from term 2 on, with a lifecycle of its own over the same store.
    private CapacityControlledLifecycle successor(java.util.List<String> events) {
        return successor(events, commands -> Promise.success(store.process(store.createBatch(commands))));
    }

    private static final long GRACE_MS = 1_000L;
    private final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);

    /// A lifecycle with a stepped clock and a one-second create ceiling, which is also the grace an earlier-term allocation is given.
    private CapacityControlledLifecycle clocked(NodeId self, java.util.function.BooleanSupplier leading,
                                                java.util.function.Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(provider, self, store, apply, leading, () -> 1,
            org.pragmatica.lang.io.TimeSpan.timeSpan(GRACE_MS).millis(), now::get);
    }

    private CapacityControlledLifecycle successor(java.util.List<String> events,
                                                  java.util.function.Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply) {
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(SUCCESSOR, 2)));
        var next = clocked(SUCCESSOR, () -> true, apply);
        next.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> events.add(warning.code().code())));
        return next;
    }

    private AetherValue.CapacityReservationPhase phaseOf(String node) {
        return store.getTyped(new AetherKey.CapacityReservationKey(new NodeId(node)), AetherValue.CapacityReservationValue.class)
                    .unwrap().phase();
    }

    /// An allocation dispatched before this leader gained leadership is not released by the first pass that fails to see its instance:
    /// the new leader needs three consecutive misses AND the grace since it first found the allocation unmatched (a slow cloud boot is
    /// never released mid-boot). Then it releases it, with the no-create evidence and an operator event.
    @Test
    void dispatchOfAnEarlierTerm_isReleasedByAnotherLeaderOnlyAfterConsecutiveMissesAndTheGrace() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var abandoned = losingLeadership(leading, new AtomicInteger(1)).provisionNode(spec("first", "east")).await();
        var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var next = successor(events);
        var messages = new java.util.concurrent.CopyOnWriteArrayList<String>();
        next.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> {
            events.add(warning.code().code());
            messages.add(warning.message());
        }));

        assertThat(abandoned.isFailure()).isTrue();
        assertThat(creates.get()).as("the provider was never asked to create").isZero();
        for (int pass = 1; pass < CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            next.reconcileInventory().await().unwrap();
            assertThat(phaseOf("first")).as("pass %d: still uncertain", pass).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
            assertThat(ledger().allocated()).isEqualTo(1);
        }
        next.reconcileInventory().await().unwrap();
        assertThat(phaseOf("first")).as("three misses inside the grace: a slow boot is not released").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        now.addAndGet(GRACE_MS + 1);
        next.reconcileInventory().await().unwrap();

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isZero();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !events.isEmpty());
        assertThat(events).containsExactly("capacity-dispatch-released");
        assertThat(messages.getFirst()).contains("dispatch time unknown (earlier leader)");
    }

    /// An in-flight boot that shows up while the confirmation runs is matched to its allocation and never released.
    @Test
    void dispatchOfAnEarlierTerm_whoseInstanceAppearsDuringTheConfirmation_isAdoptedNotReleased() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        losingLeadership(leading, new AtomicInteger(1)).provisionNode(spec("first", "east")).await();
        var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var next = successor(events);

        next.reconcileInventory().await().unwrap();
        next.reconcileInventory().await().unwrap();
        inventory.set(List.of(observedCore("first")));
        for (int pass = 0; pass < 2 * CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            next.reconcileInventory().await().unwrap();
        }

        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(events).isEmpty();
    }

    /// A create this leader dispatched itself, in its own term, is in flight: it is never confirmed absent, however many passes run.
    @Test
    void dispatchOfTheCurrentTerm_isNeverConfirmedAbsent() {
        initialize(0);
        lifecycle.provisionNode(spec("first", "east")).await();

        for (int pass = 0; pass < 2 * CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            lifecycle.reconcileInventory().await().unwrap();
        }

        assertThat(phaseOf("first")).as("dispatched by this leader in this term: in flight, not abandoned").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(lookups.get()).isZero();
    }

    /// k02: the generation a stamp is compared against is the CURRENT one (the accessor's), not zero. A dispatch of this very instance,
    /// stamped under an earlier generation, is an earlier leadership's however young it is: after a lost-and-regained leadership both
    /// observed, it is examined (looked up) although it is far younger than the create ceiling, and, still young, is not released.
    @Test
    void ownDispatchStampedUnderAnEarlierGeneration_isExaminedAfterARegain_evenWhenYoung() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var own = clocked(CORE, leading::get, commands -> Promise.success(store.process(store.createBatch(commands))));
        own.provisionNode(spec("first", "east")).await();
        leading.set(false);
        own.activation();
        leading.set(true);
        own.activation();

        for (int pass = 0; pass < 2 * CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            own.reconcileInventory().await().unwrap();
        }

        assertThat(lookups.get()).as("the earlier generation's dispatch is looked up although young").isPositive();
        assertThat(phaseOf("first")).as("young: not released").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
    }

    /// An earlier term's allocation is examined only after the new leader has inventoried every committed source: a source it could not
    /// list yet may be holding the instance.
    @Test
    void dispatchOfAnEarlierTerm_isNotExaminedWhileACommittedSourceIsUninventoried() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        losingLeadership(leading, new AtomicInteger(1)).provisionNode(spec("first", "east")).await();
        replaceEastConfig(EAST_TOML + WEST_BLOCK);
        failingSources.add("west");
        var next = successor(new java.util.concurrent.CopyOnWriteArrayList<>());

        for (int pass = 0; pass < 2 * CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            next.reconcileInventory().await().unwrap();
        }

        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        assertThat(lookups.get()).as("no lookup while west is uninventoried").isZero();
    }

    /// A same-leader re-commit advances the view sequence while the node keeps leading: its own in-flight create is not an earlier term's.
    @Test
    void sameLeaderRecommit_doesNotMakeItsOwnInFlightCreateEarlierTerm() {
        initialize(0);
        var own = clocked(CORE, () -> true, commands -> Promise.success(store.process(store.createBatch(commands))));
        own.provisionNode(spec("first", "east")).await();
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(CORE, 2)));
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(CORE, 3)));

        for (int pass = 0; pass < 2 * CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            now.addAndGet(GRACE_MS / 10);
            own.reconcileInventory().await().unwrap();
        }

        assertThat(phaseOf("first")).as("young: inside the create ceiling").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    private void passesBeyondTheCeiling(CapacityControlledLifecycle lc, int passes) {
        for (int pass = 0; pass < passes; pass++) {
            now.addAndGet(2 * GRACE_MS);
            lc.reconcileInventory().await().unwrap();
        }
    }

    /// The leadership generation only says whose dispatch it is; the create ceiling bounds EVERY dispatch. A provider call that never
    /// resolves fails the admission at the ceiling and leaves the reservation DISPATCHED: once older than the ceiling it is confirmed absent
    /// and released like an earlier leadership's.
    @Test
    void ownDispatchWhoseCallNeverResolves_isBoundedByTheCreateCeiling() {
        initialize(0);
        var own = clocked(CORE, () -> true, commands -> Promise.success(store.process(store.createBatch(commands))));
        createOutcome = Option.some(Promise.<InstanceInfo>promise());

        var admission = own.provisionNode(spec("first", "east")).await();
        createOutcome = Option.none();

        assertThat(admission.isFailure()).as("failed at the ceiling").isTrue();
        passesBeyondTheCeiling(own, CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS - 1);
        assertThat(phaseOf("first")).as("two misses: not yet").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        passesBeyondTheCeiling(own, 1);
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isZero();
    }

    @Test
    void ownUncertainFailure_isBoundedByTheCreateCeiling_andTheEventSaysWhenItWasDispatched() {
        initialize(0);
        var own = clocked(CORE, () -> true, commands -> Promise.success(store.process(store.createBatch(commands))));
        var messages = new java.util.concurrent.CopyOnWriteArrayList<String>();
        own.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> messages.add(warning.message())));
        own.provisionNode(spec("first", "east")).await();

        passesBeyondTheCeiling(own, CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS);

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !messages.isEmpty());
        assertThat(messages.getFirst()).contains("dispatched at " + java.time.Instant.ofEpochMilli(1_000_000L)).doesNotContain("unknown");
    }

    /// The documented limit of the generation: another leader committed and then this node again, with no call in between, reads as
    /// continuous leadership. The ceiling still bounds the dispatch.
    @Test
    void unobservedInterlude_ownCreateStaysOwn_thenIsBoundedByTheCeiling() {
        initialize(0);
        var own = clocked(CORE, () -> true, commands -> Promise.success(store.process(store.createBatch(commands))));
        own.provisionNode(spec("first", "east")).await();
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(SUCCESSOR, 2)));
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(CORE, 3)));

        passesBeyondTheCeiling(own, CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS);

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    /// A sighting restarts both the count and the grace clock: the grace runs from when this leader last saw the allocation unmatched.
    @Test
    void aSighting_restartsTheGraceClockToo() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        losingLeadership(leading, new AtomicInteger(1)).provisionNode(spec("first", "east")).await();
        var refuseAdoption = new java.util.concurrent.atomic.AtomicBoolean();
        var next = successor(new java.util.concurrent.CopyOnWriteArrayList<>(),
            commands -> refuseAdoption.get() && commands.stream().anyMatch(this::reservesCapacity)
                        ? Promise.success(List.<Object>of())
                        : Promise.success(store.process(store.createBatch(commands))));

        next.reconcileInventory().await().unwrap();
        now.addAndGet(GRACE_MS * 6 / 10);
        inventory.set(List.of(observedCore("first")));
        refuseAdoption.set(true);
        next.reconcileInventory().await().unwrap();
        refuseAdoption.set(false);
        inventory.set(List.of());
        now.addAndGet(GRACE_MS / 10);
        next.reconcileInventory().await().unwrap();
        now.addAndGet(GRACE_MS / 10);
        next.reconcileInventory().await().unwrap();
        now.addAndGet(GRACE_MS * 3 / 10);
        next.reconcileInventory().await().unwrap();
        assertThat(phaseOf("first")).as("three misses since the sighting, but under a ceiling since it").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);

        now.addAndGet(GRACE_MS * 7 / 10);
        next.reconcileInventory().await().unwrap();

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    /// Leadership lost and regained (A -> B -> A): what the node dispatched before is now an earlier leadership's, and goes through the
    /// confirmation.
    @Test
    void leadershipRegained_makesWhatItDispatchedBeforeAnEarlierTermsDispatch() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var again = clocked(CORE, leading::get, commands -> Promise.success(store.process(store.createBatch(commands))));
        again.provisionNode(spec("first", "east")).await();
        leading.set(false);
        again.reconcileInventory().await().unwrap();
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(CORE, 3)));
        leading.set(true);

        for (int pass = 1; pass < CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            now.addAndGet(2 * GRACE_MS);
            again.reconcileInventory().await().unwrap();
            assertThat(phaseOf("first")).as("pass %d", pass).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        }
        now.addAndGet(2 * GRACE_MS);
        again.reconcileInventory().await().unwrap();

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    /// The counts are "this leader's": misses collected before leadership was lost do not carry into the next leadership.
    @Test
    void leadershipRegained_restartsTheAbsenceCount() {
        initialize(0);
        var losing = new java.util.concurrent.atomic.AtomicBoolean(true);
        losingLeadership(losing, new AtomicInteger(1)).provisionNode(spec("first", "east")).await();
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(SUCCESSOR, 2)));
        var next = clocked(SUCCESSOR, leading::get, commands -> Promise.success(store.process(store.createBatch(commands))));

        for (int pass = 1; pass < CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            now.addAndGet(2 * GRACE_MS);
            next.reconcileInventory().await().unwrap();
        }
        leading.set(false);
        next.reconcileInventory().await().unwrap();
        leading.set(true);
        now.addAndGet(2 * GRACE_MS);
        next.reconcileInventory().await().unwrap();

        assertThat(phaseOf("first")).as("one miss under the new leadership, not the third overall").isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
    }

    /// "Consecutive": a sighting between misses restarts the count, even when the adoption commit of that sighting is refused.
    @Test
    void earlierTermMisses_mustBeConsecutive_aSightingRestartsTheCount() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        losingLeadership(leading, new AtomicInteger(1)).provisionNode(spec("first", "east")).await();
        var refuseAdoption = new java.util.concurrent.atomic.AtomicBoolean();
        var next = successor(new java.util.concurrent.CopyOnWriteArrayList<>(),
            commands -> refuseAdoption.get() && commands.stream().anyMatch(this::reservesCapacity)
                        ? Promise.success(List.<Object>of())
                        : Promise.success(store.process(store.createBatch(commands))));

        now.addAndGet(2 * GRACE_MS);
        next.reconcileInventory().await().unwrap();
        inventory.set(List.of(observedCore("first")));
        refuseAdoption.set(true);
        now.addAndGet(2 * GRACE_MS);
        next.reconcileInventory().await().unwrap();
        refuseAdoption.set(false);
        inventory.set(List.of());
        for (int pass = 1; pass < CapacityControlledLifecycle.ABSENCE_CONFIRMATIONS; pass++) {
            now.addAndGet(2 * GRACE_MS);
            next.reconcileInventory().await().unwrap();
            assertThat(phaseOf("first")).as("miss %d since the sighting", pass).isEqualTo(AetherValue.CapacityReservationPhase.DISPATCHED);
        }
        now.addAndGet(2 * GRACE_MS);
        next.reconcileInventory().await().unwrap();

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    /// Fail-safe: only a readable configuration whose sources were all inventoried counts as "every source inventoried". A configuration
    /// that cannot be read (committed or changed while a pass runs) does not, so nothing earlier is examined against it.
    @Test
    void allSourcesInventoried_isFalseForAnUnreadableConfiguration_andForASourceNotYetListed() {
        initialize(0);
        assertThat(lifecycle.allSourcesInventoried()).as("east not listed yet").isFalse();
        lifecycle.provisionNode(spec("first", "east")).await();
        assertThat(lifecycle.allSourcesInventoried()).as("east listed by the admission").isTrue();

        replaceEastConfig("this is [not valid toml");
        assertThat(store.getTyped(AetherKey.ClusterConfigKey.CURRENT, AetherValue.ClusterConfigValue.class).unwrap().tomlContent().or("")).as("staged").contains("not valid");
        assertThat(org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser.parse("this is [not valid toml").isFailure()).as("parse").isTrue();
        assertThat(lifecycle.allSourcesInventoried()).as("the committed configuration cannot be read").isFalse();
    }

    /// The release step is fenced by leadership: losing it between the no-create evidence and the release leaves the evidence in place,
    /// and the ledger counted, until the instance leads again.
    @Test
    void releaseOfAnAbandonedDispatch_isFencedByLeadership() {
        initialize(0);
        var leading = new java.util.concurrent.atomic.AtomicBoolean(true);
        var flips = new AtomicInteger(1);
        var losing = losingLeadership(leading, flips);
        losing.provisionNode(spec("first", "east")).await();
        leading.set(true);
        flips.set(1);

        losing.reconcileRefusals().await().unwrap();

        assertThat(phaseOf("first")).as("evidence recorded, release fenced").isEqualTo(AetherValue.CapacityReservationPhase.RELEASED);
        assertThat(ledger().allocated()).isEqualTo(1);
        leading.set(true);
        losing.reconcileRefusals().await().unwrap();
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isZero();
    }

    /// Termination on a ledger that was never inventoried inventories first: the branch rc5 keeps for a restored, incomplete ledger.
    @Test
    void terminate_onALedgerNeverInventoried_inventoriesFirst() {
        commitSourceConfig();
        lifecycle.provisionNode(spec("seeded", SourceName.DEFAULT.value())).await();
        var current = ledger();
        seed(new KVCommand.LeaderTransaction<>(AetherKey.CapacityLedgerKey.INSTANCE, java.util.UUID.randomUUID().toString(), LEADER, List.of(),
            List.of(new KVCommand.Mutation<AetherKey, AetherValue>(AetherKey.CapacityLedgerKey.INSTANCE, Option.some(current),
                Option.some(new AetherValue.CapacityLedgerValue(current.allocated(), current.version() + 1, false))))));
        var fresh = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store,
            commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 1);
        var before = listings.get();

        var terminated = fresh.terminateNode(new NodeId("seeded"), SourceName.DEFAULT).await();

        assertThat(terminated.isSuccess()).as("terminate: %s", terminated).isTrue();
        assertThat(listings.get()).as("the source was listed before the termination").isGreaterThan(before);
        assertThat(ledger().inventoryComplete()).isTrue();
    }

    /// #2146: a confirmed node's capacity is returned only when the node-id label listing is empty AND the provider's read of the instance recorded for it
    /// says not found or terminated. A lost label empties the listing of a machine that still runs, and runs up a bill.
    @Test
    void emptyListing_whileTheRecordedInstanceRuns_releasesNothing() {
        observedThenUnlisted("first");
        byId.put("instance-first", Promise.success(observedCore("first")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(ledger().allocated()).as("the machine runs: only its label is gone").isEqualTo(1);
        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
    }

    @Test
    void emptyListing_whenTheRecordedInstanceIsNotFound_releasesTheSlot() {
        observedThenUnlisted("first");

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(ledger().allocated()).isZero();
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    @Test
    void emptyListing_whenTheRecordedInstanceIsTerminated_releasesTheSlot() {
        observedThenUnlisted("first");
        byId.put("instance-first", Promise.success(observedCore("first").withStatus(InstanceStatus.TERMINATED)));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(ledger().allocated()).isZero();
        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("first"))).isEmpty()).isTrue();
    }

    /// A read that failed says nothing about the machine: the slot stays, the caller still gets the listing it asked for, and a later read decides.
    @Test
    void emptyListing_whenTheReadOfTheRecordedInstanceFails_releasesNothingUntilALaterReadAnswers() {
        observedThenUnlisted("first");
        byId.put("instance-first", Causes.cause("provider unavailable").promise());

        assertThat(lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap()).isEmpty();
        assertThat(ledger().allocated()).as("a failed read is no answer").isEqualTo(1);

        byId.clear();
        lifecycle.reconcileInventory().await().unwrap();
        assertThat(ledger().allocated()).as("the next inventory pass reads it again").isZero();
    }

    /// Every status short of terminated is a machine that may still run.
    @Test
    void emptyListing_whileTheRecordedInstanceIsInAnyOtherStatus_releasesNothing() {
        observedThenUnlisted("first");

        for (var status : List.of(InstanceStatus.PROVISIONING, InstanceStatus.STOPPING, InstanceStatus.UNKNOWN)) {
            byId.put("instance-first", Promise.success(observedCore("first").withStatus(status)));
            lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();
            assertThat(ledger().allocated()).as("%s", status).isEqualTo(1);
        }
    }

    /// The first observation records the instance, and the read goes to the account the reservation was made in, not to the source's current one.
    @Test
    void emptyListing_readsTheRecordedInstanceInTheAccountOfTheReservation() {
        observedThenUnlisted("first");
        bindingOf = _ -> "rebound";

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(byIdReads).containsExactly("instance-first");
        assertThat(byIdAccounts).containsExactly("east/binding");
    }

    /// Nothing can prove the machine of a reservation without a recorded instance gone, so it is kept and nothing is asked.
    @Test
    void emptyListing_ofAReservationWithoutARecordedInstance_releasesNothing() {
        initialize(1);
        seedReservation("first", UNRECORDED);

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(byIdReads).isEmpty();
        assertThat(ledger().allocated()).isEqualTo(1);
        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
    }

    @Test
    void aListingRecordsTheMissingInstance_withoutCountingTheNodeAgain_andTheSlotIsReleasableAfterIt() {
        initialize(1);
        seedReservation("first", UNRECORDED);
        inventory.set(List.of(observedCore("first")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();
        assertThat(recordedInstance("first")).isEqualTo(Option.some("instance-first"));
        assertThat(ledger().allocated()).as("already counted").isEqualTo(1);

        inventory.set(List.of());
        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();
        assertThat(ledger().allocated()).isZero();
    }

    /// Two instances listed for one node must not make the transaction write one key twice: it would conflict with itself on every pass.
    @Test
    void aListingOfTwoInstancesOfOneNode_recordsOneOfThem() {
        initialize(1);
        seedReservation("first", UNRECORDED);
        inventory.set(List.of(observedCore("first"), instanceOf("first", "instance-second")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(recordedInstance("first")).isEqualTo(Option.some("instance-first"));
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    @Test
    void aRecordedInstance_isNotReplacedByAnotherListedOne() {
        observedThenUnlisted("first");
        inventory.set(List.of(instanceOf("first", "instance-second")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(recordedInstance("first")).isEqualTo(Option.some("instance-first"));
    }

    /// The proof is about the instance that was read, so it must not release a reservation that records another one by the time the read answers.
    @Test
    void aNotFoundAnswer_afterTheReservationNamesAnotherInstance_keepsTheSlot() {
        observedThenUnlisted("first");
        var read = Promise.<InstanceInfo>promise();
        byId.put("instance-first", read);
        var asked = lifecycle.instancesForNode(new NodeId("first"), EAST);
        awaitFirstByIdRead();
        assertThat(byIdReads).as("the read is in flight").containsExactly("instance-first");

        recordAnotherInstance("first", "instance-second");
        assertThat(recordedInstance("first")).as("the record changed").isEqualTo(Option.some("instance-second"));
        read.fail(EnvironmentError.instanceNotFound(new InstanceId("instance-first")));
        asked.await(timeSpan(5).seconds()).unwrap();

        assertThat(byIdReads).containsExactly("instance-first");
        assertThat(recordedInstance("first")).isEqualTo(Option.some("instance-second"));
        assertThat(ledger().allocated()).as("the proof is about another instance").isEqualTo(1);
    }

    /// The operator's clear returns capacity on the same evidence as an inventory pass.
    @Test
    void operatorClear_whileTheRecordedInstanceRuns_releasesNothing() {
        observedThenUnlisted("first");
        byId.put("instance-first", Promise.success(observedCore("first")));

        lifecycle.releaseAfterOperatorClear(new NodeId("first"), EAST).await().unwrap();
        assertThat(ledger().allocated()).as("the machine runs").isEqualTo(1);

        byId.clear();
        lifecycle.releaseAfterOperatorClear(new NodeId("first"), EAST).await().unwrap();
        assertThat(ledger().allocated()).as("the machine is gone").isZero();
    }

    @Test
    void operatorClear_whileTheNodeIsListed_releasesNothing() {
        observedThenUnlisted("first");
        inventory.set(List.of(observedCore("first")));

        lifecycle.releaseAfterOperatorClear(new NodeId("first"), EAST).await().unwrap();

        assertThat(byIdReads).isEmpty();
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    @Test
    void operatorClear_whoseListingFails_isRefusedAndKeepsTheSlot() {
        observedThenUnlisted("first");
        queryFailures.add("first");

        assertThat(lifecycle.releaseAfterOperatorClear(new NodeId("first"), EAST).await().isFailure()).isTrue();

        assertThat(byIdReads).isEmpty();
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    /// #4478: a machine that is stopping holds its slot until the provider says it is terminated, or no longer knows it.
    @Test
    void emptyListing_whileTheRecordedInstanceIsStopping_keepsTheSlot_untilItReadsTerminated() {
        stoppingThenUnlisted("first");

        byId.put("instance-first", Promise.success(observedCore("first").withStatus(InstanceStatus.TERMINATED)));
        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(ledger().allocated()).isZero();
    }

    @Test
    void emptyListing_whileTheRecordedInstanceIsStopping_keepsTheSlot_untilTheProviderForgetsIt() {
        stoppingThenUnlisted("first");

        byId.clear();
        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(ledger().allocated()).isZero();
    }

    private void stoppingThenUnlisted(String node) {
        observedThenUnlisted(node);
        byId.put("instance-" + node, Promise.success(observedCore(node).withStatus(InstanceStatus.STOPPING)));

        lifecycle.instancesForNode(new NodeId(node), EAST).await().unwrap();

        assertThat(ledger().allocated()).as("the guest may still run").isEqualTo(1);
    }

    /// C-2146-ID am2: an empty listing says nothing about a machine the provider does not manage, so it releases no reservation of a node the operator
    /// started. The operator's clear and the node's departure from the membership do.
    @Test
    void emptyListing_ofAnExternalNode_keepsItsReservation() {
        initialize(EXTERNAL_BINDINGS.size());

        for (var binding : EXTERNAL_BINDINGS) {
            externalReservation("ext" + binding, binding);

            lifecycle.instancesForNode(new NodeId("ext" + binding), EAST).await().unwrap();

            assertThat(phaseOf("ext" + binding)).as("kept, binding '%s'", binding).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
        }

        assertThat(ledger().allocated()).isEqualTo(EXTERNAL_BINDINGS.size());
        assertThat(byIdReads).isEmpty();
    }

    /// Whether production reaches the case above at all: it does not. The registry answers a source's binding with a digest, so it refuses an external binding
    /// before the provider is asked for a listing. The reservation with the source's own binding is the control: that one is listed.
    @Test
    void anExternalReservation_isRefusedByTheRegistryBeforeAnyListing_whateverTheSourceType() {
        initialize(EXTERNAL_BINDINGS.size() + 1);

        for (var toml : List.of(EAST_TOML, EAST_TOML.replace("\"forge\"", "\"docker\""),
                                EAST_TOML.replace("type = \"forge\"", "type = \"cloud\"\nprovider = \"hetzner\"\ncredentials = \"east-token\"\nregion = \"east-region\""))) {
            replaceEastConfig(toml);
            var asked = new AtomicInteger();
            var registry = countingRegistry(asked);
            var routed = CapacityControlledLifecycle.capacityControlledLifecycle(
                NodeLifecycleManager.nodeLifecycleManager(registry, _ -> org.pragmatica.lang.Result.success(EAST), Option.none(), Option.none()),
                CORE, store, commands -> Promise.success(store.process(store.createBatch(commands))), () -> true, () -> 1);

            for (var binding : EXTERNAL_BINDINGS) {
                var node = "ext-" + UUID.randomUUID();

                externalReservation(node, binding);

                assertThat(routed.instancesForNode(new NodeId(node), EAST).await().isFailure()).as("refused, binding '%s', %s", binding, toml).isTrue();
                assertThat(phaseOf(node)).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
            }
            assertThat(asked).as("the provider is not asked, %s", toml).hasValue(0);

            var own = "own-" + UUID.randomUUID();

            seedReservation(own, new AetherValue.CapacityReservationValue("east", registry.binding(EAST).unwrap(), "core", AetherValue.CapacityReservationPhase.OBSERVED));
            routed.instancesForNode(new NodeId(own), EAST).await().unwrap();
            assertThat(asked.get()).as("control: a node of ours is listed, %s", toml).isPositive();
        }
    }

    private SourceComputeRegistry countingRegistry(AtomicInteger asked) {
        var compute = new ComputeProvider() {
            @Override public Promise<InstanceInfo> createFrom(ProvisionRequest request) { return Causes.cause("unused").promise(); }
            @Override public Promise<Unit> terminate(InstanceId id) { return Causes.cause("unused").promise(); }
            @Override public Promise<List<InstanceInfo>> listInstances() {
                asked.incrementAndGet();
                return Promise.success(List.of());
            }
            @Override public Promise<InstanceInfo> instanceStatus(InstanceId id) { return Causes.cause("unused").promise(); }
        };

        return SourceComputeRegistry.sourceComputeRegistry(
            () -> store.getTyped(AetherKey.ClusterConfigKey.CURRENT, AetherValue.ClusterConfigValue.class),
            Option.some(compute), Option.none(),
            _ -> org.pragmatica.lang.Result.success(EnvironmentIntegration.withCompute(compute)));
    }

    @Test
    void aListingOfAnExternalNode_recordsNoInstance() {
        initialize(EXTERNAL_BINDINGS.size());

        for (var binding : EXTERNAL_BINDINGS) {
            externalReservation("ext" + binding, binding);
            inventory.set(List.of(observedCore("ext" + binding)));
            var before = ledger();

            lifecycle.instancesForNode(new NodeId("ext" + binding), EAST).await().unwrap();

            assertThat(recordedInstance("ext" + binding)).as("binding '%s'", binding).isEqualTo(Option.none());
            assertThat(ledger()).as("nothing is written, binding '%s'", binding).isEqualTo(before);
        }
    }

    /// The first listing of an external node still confirms its reservation, and still records no instance.
    @Test
    void aListingOfAnUnconfirmedExternalNode_confirmsItWithoutAnInstance() {
        initialize(1);
        seedReservation("ext", new AetherValue.CapacityReservationValue("east", "", "core", AetherValue.CapacityReservationPhase.DISPATCHED));
        inventory.set(List.of(observedCore("ext")));

        lifecycle.instancesForNode(new NodeId("ext"), EAST).await().unwrap();

        assertThat(phaseOf("ext")).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
        assertThat(recordedInstance("ext")).isEqualTo(Option.none());
    }

    /// The first listing writes a new reservation over the one of the create: every admission is carried over (#4778).
    @ParameterizedTest
    @EnumSource(AetherValue.AdmissionState.class)
    void theFirstListingOfACreate_keepsTheRecordedAdmission(AetherValue.AdmissionState admission) {
        initialize(1);
        seedReservationInState("first", AetherValue.CapacityReservationPhase.DISPATCHED, admission);
        inventory.set(List.of(observedCore("first")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(phaseOf("first")).isEqualTo(AetherValue.CapacityReservationPhase.OBSERVED);
        assertThat(admissionOf("first")).isEqualTo(admission);
    }

    @ParameterizedTest
    @EnumSource(AetherValue.AdmissionState.class)
    void aListingThatRecordsTheMissingInstance_keepsTheRecordedAdmission(AetherValue.AdmissionState admission) {
        initialize(1);
        seedReservationInState("first", AetherValue.CapacityReservationPhase.OBSERVED, admission);
        inventory.set(List.of(observedCore("first")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(recordedInstance("first")).isEqualTo(Option.some("instance-first"));
        assertThat(admissionOf("first")).isEqualTo(admission);
    }

    /// Nothing but the provider's listing speaks for this node, so its reservation does not say that it was never admitted.
    @Test
    void aReservationBuiltFromTheListingAlone_isNotNotAdmitted() {
        initialize(0);
        inventory.set(List.of(observedCore("first")));

        lifecycle.instancesForNode(new NodeId("first"), EAST).await().unwrap();

        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.UNKNOWN);
    }

    @Test
    void admit_recordsThatTheNodeIsLetIn() {
        initialize(1);
        seedReservationInState("first",
                               AetherValue.CapacityReservationPhase.OBSERVED,
                               AetherValue.AdmissionState.NOT_ADMITTED);
        lifecycle.admit(new NodeId("first")).await().unwrap();
        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.ADMITTED);
    }

    /// Without a reservation, or with one that does not record an admission, there is nothing to commit and the node is let in as before.
    @ParameterizedTest
    @EnumSource(value = AetherValue.AdmissionState.class, names = {"UNKNOWN", "ADMITTED", "DRAINED", "KEPT"})
    void admit_leavesEveryOtherAdmissionAsItIs(AetherValue.AdmissionState admission) {
        initialize(1);
        seedReservationInState("first", AetherValue.CapacityReservationPhase.OBSERVED, admission);
        lifecycle.admit(new NodeId("first")).await().unwrap();
        lifecycle.admit(new NodeId("without-reservation")).await().unwrap();
        assertThat(admissionOf("first")).isEqualTo(admission);
    }

    /// The operator released the node after its record became final. Under the same id it is not admitted again, however often it joins.
    @ParameterizedTest
    @EnumSource(value = AetherValue.AdmissionState.class, names = {"DRAINED", "DELETING"})
    void aRejoinAfterTheRelease_isRefusedWhenTheReleasedRecordWasFinal(AetherValue.AdmissionState released) {
        initialize(0);
        seedReleased("first", released);

        for (var join = 0; join < 2; join++) {
            var refusal = lifecycle.readmitExternal(new NodeId("first")).await();

            refusal.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("the node was admitted again"))
                   .onFailure(cause -> assertThat(cause).isInstanceOf(NodeLifecycleManager.ReadmissionRefused.class));
        }

        assertThat(store.getTyped(new AetherKey.CapacityReservationKey(new NodeId("first")), AetherValue.CapacityReservationValue.class)).isEqualTo(Option.none());
        assertThat(ledger().allocated()).isZero();
    }

    /// The control of the refusal above: the same rejoin after a release of a node that worked, or whose admission was not recorded.
    @ParameterizedTest
    @EnumSource(value = AetherValue.AdmissionState.class, names = {"ADMITTED", "UNKNOWN"})
    void aRejoinAfterTheRelease_isAdmittedAgainWhenTheReleasedRecordWasNotFinal(AetherValue.AdmissionState released) {
        initialize(0);
        seedReleased("first", released);

        lifecycle.readmitExternal(new NodeId("first")).await().unwrap();

        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.ADMITTED);
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    @Test
    void admit_isRefusedForADeletingReservation() {
        initialize(1);
        seedReservationInState("first",
                               AetherValue.CapacityReservationPhase.OBSERVED,
                               AetherValue.AdmissionState.DELETING);
        assertThat(lifecycle.admit(new NodeId("first")).await().isFailure()).isTrue();
        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.DELETING);
    }

    /// Both steps are built from the same NOT_ADMITTED reservation and DELETING reaches the store first.
    @Test
    void admittedAndDeletingFromOneRead_deletingFirst_onlyDeletingIsCommitted() {
        initialize(1);
        seedReservationInState("first",
                               AetherValue.CapacityReservationPhase.OBSERVED,
                               AetherValue.AdmissionState.NOT_ADMITTED);
        var read = reservationOf("first");
        var overtaken = committingAfter(() -> proposeAdmission("first",
                                                               read,
                                                               AetherValue.AdmissionState.DELETING,
                                                               LEADER));

        assertThat(overtaken.admit(new NodeId("first")).await().isFailure()).isTrue();
        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.DELETING);
    }

    /// The same two steps, ADMITTED first.
    @Test
    void admittedAndDeletingFromOneRead_admittedFirst_onlyAdmittedIsCommitted() {
        initialize(1);
        seedReservationInState("first",
                               AetherValue.CapacityReservationPhase.OBSERVED,
                               AetherValue.AdmissionState.NOT_ADMITTED);
        var read = reservationOf("first");

        lifecycle.admit(new NodeId("first")).await().unwrap();
        proposeAdmission("first", read, AetherValue.AdmissionState.DELETING, LEADER);
        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.ADMITTED);
    }

    /// The leader changes while ADMITTED is on its way, and the next leader commits DELETING.
    @Test
    void admittedOfThePreviousLeader_afterDeletingOfTheNext_isRefused() {
        initialize(1);
        seedReservationInState("first",
                               AetherValue.CapacityReservationPhase.OBSERVED,
                               AetherValue.AdmissionState.NOT_ADMITTED);
        var read = reservationOf("first");
        var next = new LeaderValue(SUCCESSOR, 2);
        var overtaken = committingAfter(() -> {
            seed(new KVCommand.Put<>(LeaderKey.INSTANCE, next));
            proposeAdmission("first", read, AetherValue.AdmissionState.DELETING, next);
        });

        assertThat(overtaken.admit(new NodeId("first")).await().isFailure()).isTrue();
        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.DELETING);
    }

    /// A step another pass of the leader committed first is the wanted one: not a refusal.
    @Test
    void admit_overtakenByTheSameStep_succeeds() {
        initialize(1);
        seedReservationInState("first",
                               AetherValue.CapacityReservationPhase.OBSERVED,
                               AetherValue.AdmissionState.NOT_ADMITTED);
        var read = reservationOf("first");

        committingAfter(() -> proposeAdmission("first", read, AetherValue.AdmissionState.ADMITTED, LEADER)).admit(new NodeId("first"))
                       .await()
                       .unwrap();
        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.ADMITTED);
    }

    /// A lifecycle whose commits reach the store after `before` ran.
    private CapacityControlledLifecycle committingAfter(Runnable before) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(provider,
                                                                       CORE,
                                                                       store,
                                                                       commands -> {
                                                                           before.run();

                                                                           return Promise.success(store.process(store.createBatch(commands)));
                                                                       },
                                                                       () -> true,
                                                                       () -> 1);
    }

    private void proposeAdmission(String node,
                                  AetherValue.CapacityReservationValue read,
                                  AetherValue.AdmissionState next,
                                  LeaderValue leader) {
        var key = new AetherKey.CapacityReservationKey(new NodeId(node));

        seed(new KVCommand.LeaderTransaction<>(key,
                                               UUID.randomUUID().toString(),
                                               leader,
                                               List.of(),
                                               List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                                                      Option.some(read),
                                                                                                      Option.some(read.withAdmission(next))))));
    }

    private AetherValue.CapacityReservationValue reservationOf(String node) {
        return store.getTyped(new AetherKey.CapacityReservationKey(new NodeId(node)),
                              AetherValue.CapacityReservationValue.class)
                    .unwrap();
    }

    private AetherValue.AdmissionState admissionOf(String node) {
        return store.getTyped(new AetherKey.CapacityReservationKey(new NodeId(node)), AetherValue.CapacityReservationValue.class)
                    .unwrap()
                    .admission();
    }

    @ParameterizedTest
    @EnumSource(value = AetherValue.AdmissionState.class, names = {"DRAINED", "DELETING"})
    void aRefusedRejoinOfAFinalRecord_takesNoWork(AetherValue.AdmissionState released) {
        var refused = afterReleaseOf("first", released).readmitExternal(new NodeId("first")).await();

        assertThat(refused.isFailure()).isTrue();
        assertThat(CapacityView.overStore(store).takesWork(new NodeId("first"))).as("the refused node may take work").isFalse();
    }

    @Test
    void aPresentDrainedReservation_takesNoWork() {
        initialize(1);
        seedReservationInState("first", AetherValue.CapacityReservationPhase.OBSERVED, AetherValue.AdmissionState.DRAINED);

        assertThat(CapacityView.overStore(store).takesWork(new NodeId("first"))).isFalse();
    }

    @Test
    void aReservationWhosePhaseIsReleased_isNotAdmitted() {
        initialize(1);
        seedReservationInState("first", AetherValue.CapacityReservationPhase.RELEASED, AetherValue.AdmissionState.NOT_ADMITTED);

        lifecycle.admit(new NodeId("first")).await().unwrap();

        assertThat(admissionOf("first")).isEqualTo(AetherValue.AdmissionState.NOT_ADMITTED);
    }

    /// The lifecycle over a store that remembers a released reservation of `node`.
    NodeLifecycleManager afterReleaseOf(String node, AetherValue.AdmissionState released) {
        initialize(0);
        seedReleased(node, released);

        return lifecycle;
    }

    /// The marker a release leaves behind: it remembers the operator's reservation it deleted.
    private void seedReleased(String node, AetherValue.AdmissionState admission) {
        var key = new AetherKey.CapacityAdmissionKey(new NodeId(node));
        var released = new AetherValue.CapacityReservationValue("east", "", "core", AetherValue.CapacityReservationPhase.OBSERVED).withAdmission(admission);

        seed(new KVCommand.LeaderTransaction<>(key, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.none(), Option.some(new AetherValue.CapacityAdmissionValue(1, Option.some(released)))))));
    }

    /// Reaches `admission` by the steps the store accepts: the first write is a reservation whose admission is not known, or NOT_ADMITTED itself.
    private void seedReservationInState(String node, AetherValue.CapacityReservationPhase phase, AetherValue.AdmissionState admission) {
        var unrecorded = new AetherValue.CapacityReservationValue("east", "binding", "core", phase);

        if (admission == AetherValue.AdmissionState.NOT_ADMITTED) {
            seedReservation(node, unrecorded.withAdmission(admission));
            return;
        }

        var key = new AetherKey.CapacityReservationKey(new NodeId(node));

        seedReservation(node, unrecorded);
        seed(new KVCommand.LeaderTransaction<>(key, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.some(unrecorded), Option.some(unrecorded.withAdmission(admission))))));
        assertThat(admissionOf(node)).as("the seeded admission").isEqualTo(admission);
    }

    /// The registry refuses an external binding, so the clear of an external node asks the provider nothing: a provider that is down does not hold its slot.
    @Test
    void operatorClear_ofAnExternalNode_releasesItsReservationWithoutAProviderCall() {
        initialize(EXTERNAL_BINDINGS.size());

        for (var binding : EXTERNAL_BINDINGS) {
            externalReservation("ext" + binding, binding);
            queryFailures.add("ext" + binding);

            lifecycle.releaseAfterOperatorClear(new NodeId("ext" + binding), EAST).await().unwrap();

            assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("ext" + binding))).isEmpty()).as("released, binding '%s'", binding).isTrue();
        }

        assertThat(ledger().allocated()).as("only the counted reservation returns a slot").isEqualTo(1);
        assertThat(lookups).hasValue(0);
        assertThat(byIdReads).isEmpty();
    }

    /// No ledger could count an [CapacityControlledLifecycle#UNCOUNTED_BINDING] reservation, so its release gives no slot back.
    @Test
    void operatorClear_ofAnUncountedExternalNode_leavesTheAllocatedCountUnchanged() {
        initialize(1);
        externalReservation("ext", CapacityControlledLifecycle.UNCOUNTED_BINDING);

        lifecycle.releaseAfterOperatorClear(new NodeId("ext"), EAST).await().unwrap();

        assertThat(store.get(new AetherKey.CapacityReservationKey(new NodeId("ext"))).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isEqualTo(1);
    }

    /// #2146 is about OBSERVED reservations: with any other one, or none, the clear has nothing to release and asks the provider nothing, so a provider that is
    /// down does not refuse the operator's clear.
    @Test
    void operatorClear_withoutAnObservedReservation_succeedsWithoutAProviderCall() {
        initialize(UNOBSERVED_PHASES.size());
        queryFailures.add("absent");

        lifecycle.releaseAfterOperatorClear(new NodeId("absent"), EAST).await().unwrap();

        for (var phase : UNOBSERVED_PHASES) {
            var node = "node-" + phase;
            seedReservation(node, new AetherValue.CapacityReservationValue("east", "binding", "core", phase));
            queryFailures.add(node);
            var before = ledger();

            lifecycle.releaseAfterOperatorClear(new NodeId(node), EAST).await().unwrap();

            assertThat(phaseOf(node)).as("kept, %s", phase).isEqualTo(phase);
            assertThat(ledger()).as("nothing is released, %s", phase).isEqualTo(before);
        }

        assertThat(lookups).hasValue(0);
        assertThat(byIdReads).isEmpty();
    }

    private static final List<AetherValue.CapacityReservationPhase> UNOBSERVED_PHASES = List.of(AetherValue.CapacityReservationPhase.DISPATCHED,
                                                                                                 AetherValue.CapacityReservationPhase.UNKNOWN,
                                                                                                 AetherValue.CapacityReservationPhase.RELEASED);

    private static final List<String> EXTERNAL_BINDINGS = List.of("", CapacityControlledLifecycle.UNCOUNTED_BINDING);

    /// Gives up after five seconds, so that a read that is never asked for fails the caller's assertion instead of hanging it.
    private void awaitFirstByIdRead() {
        for (var end = System.nanoTime() + timeSpan(5).seconds().nanos(); byIdReads.isEmpty() && System.nanoTime() < end; ) {
            Thread.onSpinWait();
        }
    }

    private void recordAnotherInstance(String node, String id) {
        var key = new AetherKey.CapacityReservationKey(new NodeId(node));
        var before = store.getTyped(key, AetherValue.CapacityReservationValue.class).unwrap();

        seed(new KVCommand.LeaderTransaction<>(key, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.some(before), Option.some(before.withInstanceId(id))))));
    }

    /// An OBSERVED reservation of a node the operator started.
    private void externalReservation(String node, String binding) {
        seedReservation(node, new AetherValue.CapacityReservationValue("east", binding, "core", AetherValue.CapacityReservationPhase.OBSERVED));
    }

    private static final AetherValue.CapacityReservationValue UNRECORDED =
        new AetherValue.CapacityReservationValue("east", "binding", "worker", AetherValue.CapacityReservationPhase.OBSERVED);

    private Option<String> recordedInstance(String node) {
        return store.getTyped(new AetherKey.CapacityReservationKey(new NodeId(node)), AetherValue.CapacityReservationValue.class)
                    .flatMap(AetherValue.CapacityReservationValue::instanceId);
    }

    /// The node was listed once (so its instance is known) and its label listing is empty now.
    private void observedThenUnlisted(String node) {
        initialize(0);
        inventory.set(List.of(observedCore(node)));
        lifecycle.instancesForNode(new NodeId(node), EAST).await().unwrap();
        assertThat(ledger().allocated()).isEqualTo(1);
        inventory.set(List.of());
    }

    private static InstanceInfo observedCore(String node) {
        return instanceOf(node, "instance-" + node);
    }

    private static InstanceInfo instanceOf(String node, String id) {
        return new InstanceInfo(new org.pragmatica.aether.environment.InstanceId(id),
            org.pragmatica.aether.environment.InstanceStatus.RUNNING, List.of(), InstanceType.ON_DEMAND,
            java.util.Map.of("aether-role", "core"), Option.some(node), Option.none());
    }

}
