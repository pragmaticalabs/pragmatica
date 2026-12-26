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
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.http.SecurityOverrideSynchronizer;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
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

/// #4534: the rollback of a failed publish gives every slice back to the version that owned its target when the publish was accepted.
class RollbackSliceOwnersTest {
    private static final String SHOP = "org.example:shop:1.0.0";
    private static final String SHOP_V2 = "org.example:shop:2.0.0";
    private static final String SHOP_V3 = "org.example:shop:3.0.0";
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final Artifact STOCK = artifact("org.example:stock:1.0.0");
    private static final Artifact STOCK_V2 = artifact("org.example:stock:2.0.0");
    private static final Set<NodeId> CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final List<Artifact> SLICES = List.of(ORDERS, ORDERS_V2, STOCK, STOCK_V2, BILLING);

    @TempDir
    Path tempDir;

    private FsmHarness h;
    private ClusterNode<KVCommand<AetherKey>> cluster;
    private BlueprintService service;

    @BeforeEach
    void setUp() throws IOException {
        emptyCluster(LcSupport.active());
        publishArtifact(SHOP, false).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        assertThat(targetOf(ORDERS)).as("control: the shop runs").isEqualTo(Option.some(ORDERS.version()));
        nodesFollowTheirGoals();
    }

    @Test
    void rolloutThatAddsASliceIsRolledBack_nextPublishFails_theRunningVersionKeepsItsTarget() throws IOException {
        blueprintJar(SHOP_V2, ORDERS_V2, STOCK_V2);
        register(SHOP_V2);

        var started = startAccepted(SHOP_V2);

        nodesFollowTheirGoals();
        manager().rollback(started.deploymentId()).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        nodesFollowTheirGoals();
        assertV1Runs("control: 1.0.0 runs after the rollback of the rollout");
        h.advanceBySeconds(20 * 60);
        assertV1Runs("control: it still does 20 min later");
        publishV3AndLetItFail(this::deadlineOfV3);

        assertV1Runs("after the failure of 3.0.0");
    }

    @Test
    void rolledOutThenRolledOutBackToTheOlderVersion_nextPublishFails_theOlderVersionKeepsItsTarget() {
        registerAndRollOut(SHOP_V2);
        finish(startAccepted(SHOP));
        assertV1Runs("control: 1.0.0 is rolled out again");
        h.advanceBySeconds(20 * 60);
        assertV1Runs("control: it still runs 20 min later");
        publishV3AndLetItFail(this::deadlineOfV3);

        assertV1Runs("after the failure of 3.0.0");
    }

    @Test
    void publishedThenRolledOutBackToTheOlderVersion_nextPublishFails_theOlderVersionKeepsItsTarget() {
        publish(SHOP_V2, ORDERS_V2);
        nodesFollowTheirGoals();
        assertThat(outcomeOf(SHOP_V2).map(DeploymentOutcomeValue::status)).as("control: " + state())
                                                                         .isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
        assertThat(running(ORDERS_V2)).as("control: 2.0.0 runs").isNotEmpty();
        finish(startAccepted(SHOP));
        assertV1Runs("control: 1.0.0 is rolled out again");
        h.advanceBySeconds(20 * 60);
        assertV1Runs("control: it still runs 20 min later");
        publishV3AndLetItFail(this::deadlineOfV3);

        assertV1Runs("after the failure of 3.0.0");
    }

    @Test
    void registeredThenPublished_thePublishFails_theRunningVersionKeepsItsTarget() {
        register(SHOP_V2);
        publish(SHOP_V2, ORDERS_V2);
        assertThat(targetOf(ORDERS)).as("control: 2.0.0 took the slice").isEqualTo(Option.some(ORDERS_V2.version()));
        deadlineOfV3();
        assertThat(outcomeOf(SHOP_V2).map(DeploymentOutcomeValue::status)).as("control: " + state())
                                                                         .isEqualTo(Option.some(DeploymentOutcomeStatus.ROLLED_BACK));
        nodesFollowTheirGoals();

        assertV1Runs("after the failure of 2.0.0");
    }

    @Test
    void publishedOnly_thePublishFails_theRunningVersionKeepsItsTarget() {
        publish(SHOP_V2, ORDERS_V2);
        deadlineOfV3();
        assertThat(outcomeOf(SHOP_V2).map(DeploymentOutcomeValue::status)).as("control: " + state())
                                                                         .isEqualTo(Option.some(DeploymentOutcomeStatus.ROLLED_BACK));
        nodesFollowTheirGoals();

        assertV1Runs("after the failure of 2.0.0");
    }

    private void assertV1Runs(String when) {
        assertThat(targetOf(ORDERS)).as(when + " " + state()).isEqualTo(Option.some(ORDERS.version()));
        assertThat(running(ORDERS)).as(when + " " + state()).isNotEmpty();
    }

    private void rollOutV2With(String security) throws IOException {
        blueprintJar(SHOP_V2, dsl(SHOP_V2, ORDERS_V2) + security);
        registerAndRollOut(SHOP_V2);
        service.delete(blueprintId(SHOP)).await().onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        nodesFollowTheirGoals();

        assertThat(running(ORDERS_V2)).as("control: 2.0.0 runs").isNotEmpty();
    }

    private static String security(String policy, String level) {
        return "\n[security]\noverride_policy = \"" + policy + "\"\n\n[security.overrides]\n\"GET /orders\" = \"" + level + "\"\n";
    }

    private Option<String> securityOfTheRoute() {
        return SecurityOverrideSynchronizer.deriveOverrides(h.store).findMatch("GET", "/orders");
    }

    private void registerAndRollOut(String id) {
        register(id);
        finish(startAccepted(id));
        assertThat(targetOf(ORDERS)).as("control: the rolled-out version is the target").isEqualTo(Option.some(ORDERS_V2.version()));
    }

    private void publishV3AndLetItFail(Runnable endOfTheApply) {
        publish(SHOP_V3, ORDERS_V3);
        assertThat(targetOf(ORDERS)).as("control: 3.0.0 took the slice").isEqualTo(Option.some(ORDERS_V3.version()));
        endOfTheApply.run();
        assertThat(outcomeOf(SHOP_V3).map(DeploymentOutcomeValue::status)).as("control: " + state())
                                                                         .isEqualTo(Option.some(DeploymentOutcomeStatus.ROLLED_BACK));
        nodesFollowTheirGoals();
    }

    private void deadlineOfV3() {
        h.advanceBySeconds(16 * 60);
    }

    private void ordersOfV3Fail() {
        LcSupport.node(h, goalHolderOf(ORDERS_V3), 11).fails(ORDERS_V3, true);
        h.drain();
        h.advanceBySeconds(60);
    }

    private void assertV2Runs() {
        assertThat(targetOf(ORDERS)).as(state()).isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(running(ORDERS_V2)).as(state()).isNotEmpty();
    }

    private boolean isRegisterOnly(String id) {
        return h.store.getTyped(new AppBlueprintKey(blueprintId(id)), AppBlueprintValue.class).map(AppBlueprintValue::registerOnly).or(false);
    }

    private String state() {
        return "target=" + targetOf(ORDERS) + " owner=" + target(ORDERS).map(SliceTargetValue::owningBlueprint)
               + " running1=" + running(ORDERS) + " running2=" + running(ORDERS_V2) + " running3=" + running(ORDERS_V3)
               + " stored1=" + storedSlices(SHOP) + " stored2=" + storedSlices(SHOP_V2) + " stored3=" + storedSlices(SHOP_V3);
    }

    private void emptyCluster(FsmHarness harness) throws IOException {
        var jars = new HashMap<Artifact, Path>(Map.of(ORDERS, jar(ORDERS, ""),
                                                      ORDERS_V2, jar(ORDERS_V2, ""),
                                                      ORDERS_V3, jar(ORDERS_V3, ""),
                                                      STOCK, jar(STOCK, ""),
                                                      STOCK_V2, jar(STOCK_V2, "[slices]\n" + ORDERS_V2.asString() + "\n"),
                                                      BILLING, jar(BILLING, "[slices]\n" + ORDERS.asString() + "\n"),
                                                      artifact(SHOP), blueprintJar(SHOP, ORDERS),
                                                      artifact(SHOP_V2), blueprintJar(SHOP_V2, ORDERS_V2),
                                                      artifact(SHOP_V3), blueprintJar(SHOP_V3, ORDERS_V3)));

        Repository repository = artifact -> Result.lift(Causes::fromThrowable, () -> jars.get(artifact).toUri().toURL())
                                                  .flatMap(url -> Location.location(artifact, url))
                                                  .async();

        h = harness;
        cluster = new StoreNode();
        service = BlueprintService.blueprintService(cluster, h.store, repository, true);
    }

    private void register(String id) {
        publishArtifact(id, true).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
    }

    private Deployment startAccepted(String id) {
        return start(id).onFailure(cause -> Assertions.fail(cause.message())).unwrap();
    }

    private Result<?> publishArtifact(String id, boolean registerOnly) {
        return service.publishFromArtifact(id, registerOnly).await();
    }

    private NodeId goalHolderOf(Artifact artifact) {
        return CORES.stream().filter(core -> h.store.get(new SliceDesiredKey(core, artifact)).isPresent()).findFirst().orElseThrow();
    }

    private Option<DeploymentOutcomeValue> outcomeOf(String blueprint) {
        return h.store.getTyped(new DeploymentOutcomeKey(blueprintId(blueprint)), DeploymentOutcomeValue.class);
    }

    private void publish(String id, Artifact slice) {
        publishText(dsl(id, slice));
    }

    private void publishText(String text) {
        service.publish(text).await().onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
    }

    private static String dsl(String id, Artifact... slices) {
        return "id = \"" + id + "\"\n" + Stream.of(slices)
                                               .map(slice -> "\n[[slices]]\nartifact = \"" + slice.asString() + "\"\ninstances = 3\n")
                                               .collect(Collectors.joining());
    }

    private DeploymentManager manager() {
        var manager = DeploymentManager.deploymentManager(cluster, h.store);

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }

    private Result<Deployment> start(String blueprint) {
        return start(manager(), blueprint);
    }

    private Result<Deployment> start(DeploymentManager manager, String blueprint) {
        var started = startWithoutDraining(manager, blueprint);

        h.drain();

        return started;
    }

    private static Result<Deployment> startWithoutDraining(DeploymentManager manager, String blueprint) {
        return manager.start(blueprint,
                             artifact(blueprint).version(),
                             DeploymentStrategy.BLUE_GREEN,
                             new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()),
                             HealthThresholds.DEFAULT,
                             CleanupPolicy.IMMEDIATE,
                             3);
    }

    private void finish(Deployment started) {
        var manager = manager();

        nodesFollowTheirGoals();
        complete(manager, started);
        h.drain();
        nodesFollowTheirGoals();
    }

    private static void complete(DeploymentManager manager, Deployment started) {
        manager.promote(started.deploymentId())
               .flatMap(_ -> manager.complete(started.deploymentId()))
               .onFailure(cause -> Assertions.fail(cause.message()));
    }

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

    private Path blueprintJar(String id, Artifact... slices) throws IOException {
        return blueprintJar(id, dsl(id, slices));
    }

    private Path blueprintJar(String id, String text) throws IOException {
        var target = tempDir.resolve("blueprint-" + artifact(id).artifactId().id() + "-" + artifact(id).version() + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target))) {
            out.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        return target;
    }

    private final class StoreNode implements ClusterNode<KVCommand<AetherKey>> {
        @Override
        public NodeId self() { return FsmHarness.SELF; }
        @Override
        public TopologyManager topologyManager() { return null; }
        @Override
        public Promise<Unit> start() { return Promise.unitPromise(); }
        @Override
        public Promise<Unit> stop() { return Promise.unitPromise(); }
        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> batch) {
            List<R> results = h.store.process(h.store.createBatch(batch));
            return Promise.success(results);
        }
    }
}
