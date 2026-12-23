// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentStrategy;
import org.pragmatica.aether.update.HealthThresholds;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4395: a slice of one blueprint never runs against a slice version that another blueprint owns, because every way to start it is
/// refused. BILLING is compiled against ORDERS 1.0.0, which the shop blueprint deploys.
///
/// Faked: consensus, and the nodes that would run the slices. The blueprints go through the production `BlueprintService` (slice jars with
/// a dependency file), the rollouts through the production `DeploymentManager`, both over the store the production cluster FSM reads.
class CrossBlueprintDependencyTest {
    private static final String SHOP = "org.example:shop:1.0.0";
    private static final String SHOP_V2 = "org.example:shop:2.0.0";
    private static final String PAYMENTS = "org.example:payments:1.0.0";
    private static final Set<NodeId> CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final List<Artifact> SLICES = List.of(ORDERS, ORDERS_V2, BILLING);

    @TempDir
    Path tempDir;

    private FsmHarness h;
    private ClusterNode<KVCommand<AetherKey>> cluster;
    private BlueprintService service;

    @BeforeEach
    void setUp() throws IOException {
        emptyCluster();
        publish(SHOP, ORDERS);
        assertThat(targetOf(ORDERS)).as("control: the shop runs").isEqualTo(Option.some(ORDERS.version()));
    }

    private void emptyCluster() throws IOException {
        var jars = new HashMap<Artifact, Path>(Map.of(ORDERS, jar(ORDERS, ""),
                                                      ORDERS_V2, jar(ORDERS_V2, ""),
                                                      BILLING, jar(BILLING, "[slices]\n" + ORDERS.asString() + "\n"),
                                                      artifact(PAYMENTS), blueprintJar(PAYMENTS, BILLING)));
        Repository repository = artifact -> Result.lift(Causes::fromThrowable, () -> jars.get(artifact).toUri().toURL())
                                                  .flatMap(url -> Location.location(artifact, url))
                                                  .async();

        h = LcSupport.active();
        cluster = new StoreNode();
        service = BlueprintService.blueprintService(cluster, h.store, repository, true);
    }

    /// Red when: a publish of the blueprint text stores a blueprint that declares a slice another blueprint owns.
    @Test
    void publish_ofASliceCompiledAgainstAnotherBlueprintsSlice_isRefusedAndStoresNothing() {
        assertRefusedAndNotStored(service.publish(dsl(PAYMENTS, BILLING)).await());
    }

    /// Red when: a publish of a blueprint artifact stores a blueprint that declares a slice another blueprint owns.
    @Test
    void publishFromArtifact_ofASliceCompiledAgainstAnotherBlueprintsSlice_isRefusedAndStoresNothing() {
        assertRefusedAndNotStored(service.publishFromArtifact(PAYMENTS).await());
    }

    /// Both publishes read the store before either target exists, so both are stored. Red when: the slice ends up with no owner, or the
    /// second blueprint deploys.
    @Test
    void twoPublishesAtOnce_leaveTheSliceWithOneOwner() throws IOException {
        emptyCluster();
        publishWithoutDraining(SHOP, ORDERS);
        publishWithoutDraining(PAYMENTS, BILLING);
        h.drain();

        assertThat(storedSlices(PAYMENTS)).as("control: both publishes passed the check").containsExactly(ORDERS, BILLING);
        assertThat(h.warns("blueprint-rejected")).hasSize(1);
        assertNothingOfPaymentsRuns();
    }

    /// Red when: a rollout starts the slices of the blueprint the cluster refused at publish.
    @Test
    void rolloutStart_ofTheRefusedBlueprint_isRefused() {
        storePaymentsAsBeforeTheRule();

        assertConflict(start(PAYMENTS));
        assertNothingOfPaymentsRuns();
    }

    /// A blueprint stored without deploying declares its slices but owns none. Red when: its rollout takes the slice another blueprint
    /// deployed in the meantime.
    @Test
    void rolloutStart_ofABlueprintOnlyRegistered_isRefusedOnceAnotherBlueprintOwnsItsSlice() throws IOException {
        emptyCluster();
        service.publishFromArtifact(PAYMENTS, true).await().onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        publish(SHOP, ORDERS);
        assertThat(ownerOf(ORDERS)).as("control: the shop owns ORDERS").isEqualTo(Option.some(blueprintId(SHOP)));

        assertConflict(start(PAYMENTS));
        assertNothingOfPaymentsRuns();
    }

    /// Red when: a rollout that deploys a slice for the first time leaves the slice without an owner, so any blueprint may take it.
    @Test
    void rolloutStart_ofANewSlice_makesItsBlueprintTheOwner() {
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
               blueprint(SHOP_V2, true, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of()), slice(BILLING, 3, 2, Set.of(ORDERS_V2))));
        h.drain();

        start(SHOP_V2).onFailure(cause -> Assertions.fail(cause.message()));

        assertThat(ownerOf(BILLING)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// The ticket's failure, end to end. Red when: completing the shop's rollout unloads ORDERS 1.0.0 while BILLING still runs against it.
    @Test
    void rolloutCompletion_neverUnloadsAVersionARunningSliceIsCompiledAgainst() {
        storePaymentsAsBeforeTheRule();
        nodesFollowTheirGoals();
        assertThat(running(ORDERS)).as("control: the shop runs").containsExactlyInAnyOrderElementsOf(CORES);
        start(PAYMENTS).onSuccess(this::finish);
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
               blueprint(SHOP_V2, true, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())));
        h.drain();
        start(SHOP_V2).onSuccess(this::finish).onFailure(cause -> Assertions.fail("control: " + cause.message()));

        assertThat(running(ORDERS)).as("nodes running ORDERS 1.0.0, which must include every node running BILLING; goals: " + goals())
                  .containsAll(running(BILLING));
        assertThat(running(ORDERS_V2)).as("control: the shop's rollout finished").containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// Red when: a new leader deploys the blueprint the previous leader refused.
    @Test
    void leaderChange_doesNotDeployTheRefusedBlueprint() {
        storePaymentsAsBeforeTheRule();
        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        h.advanceBySeconds(120);

        assertNothingOfPaymentsRuns();
    }

    private void assertNothingOfPaymentsRuns() {
        assertThat(targetOf(BILLING)).as("target of the dependent; goals: " + goals()).isEqualTo(Option.none());
        assertThat(goals(BILLING)).isEmpty();
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    private void assertRefusedAndNotStored(Result<?> published) {
        h.drain();
        assertConflict(published);
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(PAYMENTS)))).as("blueprint record").isEqualTo(Option.none());
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(PAYMENTS)))).as("apply record").isEqualTo(Option.none());
        assertThat(h.store.get(new DeploymentOutcomeKey(blueprintId(PAYMENTS)))).as("outcome record").isEqualTo(Option.none());
        assertNothingOfPaymentsRuns();
    }

    private void assertConflict(Result<?> refused) {
        refused.onSuccess(_ -> Assertions.fail("not refused; goals: " + goals()))
               .onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(SliceOwnershipConflict.class, this::assertNamesOrdersAndTheShop));
    }

    private void assertNamesOrdersAndTheShop(SliceOwnershipConflict conflict) {
        assertThat(conflict.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.owners()).isEqualTo(Map.of(ORDERS.base(), blueprintId(SHOP)));
        assertThat(conflict.message()).contains(PAYMENTS, ORDERS.base().asString(), SHOP);
    }

    /// The payments records as a publish wrote them before publishes were refused: a cluster can hold them after an upgrade.
    private void storePaymentsAsBeforeTheRule() {
        LcSupport.publish(h,
                          blueprint(PAYMENTS, false, "attempt-p", slice(ORDERS, 3, 2, Set.of()), slice(BILLING, 3, 2, Set.of(ORDERS))));
        assertThat(storedSlices(PAYMENTS)).as("control: the payments blueprint is stored").containsExactly(ORDERS, BILLING);
    }

    private void publish(String id, Artifact slice) {
        publishWithoutDraining(id, slice);
        h.drain();
    }

    private void publishWithoutDraining(String id, Artifact slice) {
        service.publish(dsl(id, slice)).await().onFailure(cause -> Assertions.fail(cause.message()));
    }

    private static String dsl(String id, Artifact slice) {
        return "id = \"" + id + "\"\n\n[[slices]]\nartifact = \"" + slice.asString() + "\"\ninstances = 3\n";
    }

    private DeploymentManager manager() {
        var manager = DeploymentManager.deploymentManager(cluster, h.store);

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }

    private Result<Deployment> start(String blueprint) {
        var started = manager().start(blueprint,
                                      artifact(blueprint).version(),
                                      DeploymentStrategy.BLUE_GREEN,
                                      new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()),
                                      HealthThresholds.DEFAULT,
                                      CleanupPolicy.IMMEDIATE,
                                      3);

        h.drain();

        return started;
    }

    private void finish(Deployment started) {
        var manager = manager();

        nodesFollowTheirGoals();
        manager.promote(started.deploymentId())
               .flatMap(_ -> manager.complete(started.deploymentId()))
               .onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        nodesFollowTheirGoals();
    }

    /// The nodes execute their goals and drop their observed row once it reports UNLOADED. Without them the FSM collects the goal of an
    /// unloaded slice at once, and an unload leaves no trace to assert on.
    private void nodesFollowTheirGoals() {
        for (var round = 0; round < 10; round++) {
            CORES.forEach(this::followGoals);
            h.drain();
            CORES.forEach(this::dropUnloaded);
            h.drain();
            h.advanceBySeconds(5);
        }
    }

    private void followGoals(NodeId core) {
        var node = LcSupport.node(h, core, 11);

        SLICES.forEach(node::follows);
    }

    private void dropUnloaded(NodeId core) {
        SLICES.stream()
              .filter(artifact -> observed(core, artifact).equals(Option.some(SliceObservedState.UNLOADED)))
              .forEach(artifact -> h.seedRemove(new SliceObservedKey(core, artifact)));
    }

    private List<NodeId> running(Artifact artifact) {
        return CORES.stream().filter(core -> observed(core, artifact).equals(Option.some(SliceObservedState.ACTIVE))).toList();
    }

    private Option<SliceObservedState> observed(NodeId core, Artifact artifact) {
        return h.store.getTyped(new SliceObservedKey(core, artifact), SliceObservedValue.class).map(SliceObservedValue::state);
    }

    private List<Artifact> storedSlices(String blueprint) {
        return h.store.getTyped(new AppBlueprintKey(blueprintId(blueprint)), AppBlueprintValue.class)
                      .map(value -> value.blueprint().loadOrder().stream().map(ResolvedSlice::artifact).toList())
                      .or(List.of());
    }

    private Option<SliceTargetValue> target(Artifact artifact) {
        return h.store.getTyped(new SliceTargetKey(artifact.base()), SliceTargetValue.class);
    }

    private Option<Version> targetOf(Artifact artifact) {
        return target(artifact).map(SliceTargetValue::currentVersion);
    }

    private Option<BlueprintId> ownerOf(Artifact artifact) {
        return target(artifact).flatMap(SliceTargetValue::owningBlueprint);
    }

    private List<SliceGoal> goals(Artifact artifact) {
        return CORES.stream()
                    .flatMap(core -> h.store.getTyped(new SliceDesiredKey(core, artifact), SliceDesiredValue.class).stream())
                    .map(SliceDesiredValue::goal)
                    .toList();
    }

    private String goals() {
        return SLICES.stream().map(artifact -> artifact.asString() + "=" + goals(artifact)).toList().toString();
    }

    private Path jar(Artifact artifact, String dependencies) throws IOException {
        var name = artifact.artifactId().id() + "-" + artifact.version().withQualifier();
        var sliceClass = "org.example.Slice";
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, artifact.asString());
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, sliceClass);
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, "1000");

        var target = tempDir.resolve(name + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target), manifest)) {
            out.putNextEntry(new ZipEntry("META-INF/dependencies/" + sliceClass));
            out.write(dependencies.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        return target;
    }

    private Path blueprintJar(String id, Artifact slice) throws IOException {
        var target = tempDir.resolve("blueprint-" + artifact(id).artifactId().id() + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target))) {
            out.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            out.write(dsl(id, slice).getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        return target;
    }

    /// Applies each batch into the harness's store; the FSM reads the notifications at the next drain.
    private final class StoreNode implements ClusterNode<KVCommand<AetherKey>> {
        @Override
        public NodeId self() {
            return FsmHarness.SELF;
        }

        @Override
        public TopologyManager topologyManager() {
            return null;
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> batch) {
            return Promise.success(h.store.process(h.store.createBatch(batch)));
        }
    }
}
