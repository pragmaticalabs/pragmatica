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
import org.pragmatica.aether.update.DeploymentError.BlueprintRegistrationWhileRunning;
import org.pragmatica.aether.update.DeploymentError.DurableUseUnknown;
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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// A blueprint row that owns a slice target is never only registered, because a version that is only registered runs nothing.
class RegisteredVersionRolloutTest {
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

    @AfterEach
    void noTargetOwnerIsOnlyRegistered() {
        h.assertNoTargetOwnerIsOnlyRegistered();
    }

    @Test
    void registeredThenRolledOut_nextPublishMeetsItsDeadline_theRunningVersionKeepsItsTarget() {
        registerAndRollOut(SHOP_V2);
        publishV3AndLetItFail(this::deadlineOfV3);
        assertV2Runs();
    }

    @Test
    void registeredThenRolledOut_nextPublishFails_theRunningVersionKeepsItsTarget() {
        registerAndRollOut(SHOP_V2);
        publishV3AndLetItFail(this::ordersOfV3Fail);
        assertV2Runs();
    }

    @Test
    void rolledBackToARegisteredVersion_theFollowingPublishFails_theRunningVersionKeepsItsTarget() {
        registerAndRollOut(SHOP_V2);
        publishV3AndLetItFail(this::deadlineOfV3);
        assertThat(isRegisterOnly(SHOP_V2)).isFalse();
        publishV3AndLetItFail(this::deadlineOfV3);
        assertV2Runs();
    }

    /// 2.0.0 was rolled out and rolled back, so 1.0.0 runs although 2.0.0 was registered later. Red when: the rollback of the next publish leaves
    /// the slice to 2.0.0, which does not run.
    @Test
    void rolloutThatAddsASliceRolledBack_nextPublishFails_theRunningVersionKeepsItsTarget() throws IOException {
        blueprintJar(SHOP_V2, ORDERS_V2, STOCK_V2);
        register(SHOP_V2);
        var started = startAccepted(SHOP_V2);

        nodesFollowTheirGoals();
        manager().rollback(started.deploymentId()).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        nodesFollowTheirGoals();
        assertV1Runs("control: after the rollback of the rolling update");
        publishV3AndLetItFail(this::deadlineOfV3);
        assertV1Runs("after the failure of 3.0.0");
    }

    /// Red when: the rollback of the next publish leaves the slice to 2.0.0, which was rolled out before 1.0.0 was rolled out again.
    @Test
    void rolledOutBackToTheOlderVersion_nextPublishFails_theOlderVersionKeepsItsTarget() {
        registerAndRollOut(SHOP_V2);
        finish(startAccepted(SHOP));
        assertV1Runs("control: 1.0.0 is rolled out again");
        publishV3AndLetItFail(this::deadlineOfV3);
        assertV1Runs("after the failure of 3.0.0");
    }

    @Test
    void runningVersionRegisteredAgain_nextPublishMeetsItsDeadline_theRunningVersionKeepsItsTarget() {
        register(SHOP);
        nodesFollowTheirGoals();
        publishV3AndLetItFail(this::deadlineOfV3);
        assertThat(targetOf(ORDERS)).as(state()).isEqualTo(Option.some(ORDERS.version()));
        assertThat(running(ORDERS)).as(state()).isNotEmpty();
    }

    @Test
    void runningVersionRegisteredAgain_sameContent_writesNothing() {
        var before = Map.copyOf(h.store.snapshot());

        publishArtifact(SHOP, true).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(h.store.snapshot()).isEqualTo(before);
        assertThat(isRegisterOnly(SHOP)).isFalse();
    }

    @Test
    void runningVersionRegisteredAgain_otherContent_isRefusedAndWritesNothing() {
        publishText(dsl(SHOP, ORDERS) + security("strengthen_only", "role:admin"));
        var before = Map.copyOf(h.store.snapshot());
        var registered = publishArtifact(SHOP, true);

        assertThat(registered.isFailure()).as("refused").isTrue();
        registered.onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(BlueprintRegistrationWhileRunning.class,
                                                                               refusal -> {
                                                                                   assertThat(refusal.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
                                                                                   assertThat(refusal.message()).contains(SHOP)
                                                                                             .contains("Publish it");
                                                                               }));
        assertThat(h.store.snapshot()).isEqualTo(before);
    }

    /// The stored row says only registered although it owns a target. The publish writes the row itself, so what it publishes is stored.
    @Test
    void publishOverATargetOwnerThatIsOnlyRegistered_storesThePublishedContent() {
        var key = new AppBlueprintKey(blueprintId(SHOP));
        var row = h.store.getTyped(key, AppBlueprintValue.class).unwrap();

        h.seedQuietly(key,
                      new AppBlueprintValue(row.blueprint(),
                                            true,
                                            row.attemptId(),
                                            row.declaredRoutes(),
                                            row.durableResources(),
                                            row.publishedAt()));
        publishText(dsl(SHOP, ORDERS) + security("strengthen_only", "role:admin"));
        assertThat(isRegisterOnly(SHOP)).isFalse();
        assertThat(securityOfTheRoute()).isEqualTo(Option.some("role:admin"));
    }

    /// The record of the running version does not say what its slice uses, so no rollout may replace it until it is published again.
    @Test
    void publishOfTheSameContent_recordsTheMissingDurableUse_andTheNextVersionRollsOut() {
        register(SHOP_V2);
        forgetTheDurableUseOf(SHOP);
        var refused = start(SHOP_V2);

        assertThat(refused.isFailure()).as("control: refused while the use is not recorded").isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(DurableUseUnknown.class));
        publishArtifact(SHOP, false).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        nodesFollowTheirGoals();
        assertThat(rowOf(SHOP).durableResourcesOf(ORDERS)).isEqualTo(Option.some(List.of()));
        finish(startAccepted(SHOP_V2));
        assertV2Runs();
    }

    @Test
    void registrationOverTheRunningVersion_withTheDurableUseMissing_isRefusedAndWritesNothing() {
        forgetTheDurableUseOf(SHOP);
        var before = Map.copyOf(h.store.snapshot());
        var registered = publishArtifact(SHOP, true);

        assertThat(registered.isFailure()).as("refused").isTrue();
        registered.onFailure(cause -> assertThat(cause).isInstanceOf(BlueprintRegistrationWhileRunning.class));
        assertThat(h.store.snapshot()).isEqualTo(before);
    }

    @Test
    void registeredOnly_runsNothingAndOwnsNoTarget() {
        register(SHOP_V2);
        nodesFollowTheirGoals();
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS.version()));
        assertThat(running(ORDERS_V2)).isEmpty();
        assertThat(isRegisterOnly(SHOP_V2)).isTrue();
    }

    @Test
    void registeredThenPublished_isNotOnlyRegistered() {
        register(SHOP_V2);
        publish(SHOP_V2, ORDERS_V2);
        assertThat(target(ORDERS).map(SliceTargetValue::owningBlueprint)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
        assertThat(isRegisterOnly(SHOP_V2)).isFalse();
    }

    /// The rollout creates the target of the added slice, so its blueprint owns that target from the start; the slice both versions have keeps
    /// its owner until the completion.
    @Test
    void rolloutAddsASlice_theNewVersionOwnsItFromTheStart_theSharedSliceKeepsItsOwner() throws IOException {
        blueprintJar(SHOP_V2, ORDERS_V2, STOCK_V2);
        register(SHOP_V2);
        startAccepted(SHOP_V2);
        assertThat(target(STOCK).map(SliceTargetValue::owningBlueprint)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
        assertThat(isRegisterOnly(SHOP_V2)).isFalse();
        assertThat(target(ORDERS).map(SliceTargetValue::owningBlueprint)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// Registering the version again during its rollout starts nothing, also for the slice it does not own yet.
    @Test
    void rolloutAddsASlice_theNewVersionRegisteredAgain_theSharedSliceKeepsItsOwner() throws IOException {
        blueprintJar(SHOP_V2, ORDERS_V2, STOCK_V2);
        register(SHOP_V2);
        startAccepted(SHOP_V2);
        publishArtifact(SHOP_V2, true);
        h.drain();
        assertThat(isRegisterOnly(SHOP_V2)).isFalse();
        assertThat(target(ORDERS).map(SliceTargetValue::owningBlueprint)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// The replaced version is deleted, so only the setting of the rolled-out one can apply.
    @Test
    void registeredThenRolledOut_aStricterSecuritySettingOfTheVersionApplies() throws IOException {
        rollOutV2With(security("strengthen_only", "role:admin"));
        assertThat(securityOfTheRoute()).as(state()).isEqualTo(Option.some("role:admin"));
    }

    @Test
    void registeredThenRolledOut_aLooserSecuritySettingOfTheVersionApplies() throws IOException {
        rollOutV2With(security("full", "public"));
        assertThat(securityOfTheRoute()).as(state()).isEqualTo(Option.some("public"));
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
        return "\n[security]\noverride_policy = \"" + policy
             + "\"\n\n[security.overrides]\n\"GET /orders\" = \"" + level
             + "\"\n";
    }

    private Option<String> securityOfTheRoute() {
        return SecurityOverrideSynchronizer.deriveOverrides(h.store).findMatch("GET", "/orders");
    }

    private void registerAndRollOut(String id) {
        register(id);
        finish(startAccepted(id));
        assertThat(targetOf(ORDERS)).as("control: the rolled-out version is the target")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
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

    private void assertV1Runs(String when) {
        assertThat(targetOf(ORDERS)).as(when + " " + state()).isEqualTo(Option.some(ORDERS.version()));
        assertThat(running(ORDERS)).as(when + " " + state()).isNotEmpty();
    }

    private void assertV2Runs() {
        assertThat(targetOf(ORDERS)).as(state()).isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(running(ORDERS_V2)).as(state()).isNotEmpty();
    }

    private AppBlueprintValue rowOf(String id) {
        return h.store.getTyped(new AppBlueprintKey(blueprintId(id)),
                                AppBlueprintValue.class)
                      .unwrap();
    }

    private void forgetTheDurableUseOf(String id) {
        var row = rowOf(id);

        h.seedQuietly(new AppBlueprintKey(blueprintId(id)),
                      new AppBlueprintValue(row.blueprint(),
                                            row.registerOnly(),
                                            row.attemptId(),
                                            row.declaredRoutes(),
                                            Map.of(),
                                            row.publishedAt()));
    }

    private boolean isRegisterOnly(String id) {
        return h.store.getTyped(new AppBlueprintKey(blueprintId(id)),
                                AppBlueprintValue.class)
                      .map(AppBlueprintValue::registerOnly)
                      .or(false);
    }

    private String state() {
        return "target=" + targetOf(ORDERS)
             + " owner=" + target(ORDERS).map(SliceTargetValue::owningBlueprint)
             + " running1=" + running(ORDERS)
             + " running2=" + running(ORDERS_V2)
             + " running3=" + running(ORDERS_V3)
             + " stored1=" + storedSlices(SHOP)
             + " stored2=" + storedSlices(SHOP_V2)
             + " stored3=" + storedSlices(SHOP_V3);
    }

    private void emptyCluster(FsmHarness harness) throws IOException {
        var jars = new HashMap<Artifact, Path>(Map.of(ORDERS,
                                                      jar(ORDERS, ""),
                                                      ORDERS_V2,
                                                      jar(ORDERS_V2, ""),
                                                      ORDERS_V3,
                                                      jar(ORDERS_V3, ""),
                                                      STOCK,
                                                      jar(STOCK, ""),
                                                      STOCK_V2,
                                                      jar(STOCK_V2, "[slices]\n" + ORDERS_V2.asString() + "\n"),
                                                      BILLING,
                                                      jar(BILLING, "[slices]\n" + ORDERS.asString() + "\n"),
                                                      artifact(SHOP),
                                                      blueprintJar(SHOP, ORDERS),
                                                      artifact(SHOP_V2),
                                                      blueprintJar(SHOP_V2, ORDERS_V2),
                                                      artifact(SHOP_V3),
                                                      blueprintJar(SHOP_V3, ORDERS_V3)));
        Repository repository = artifact -> Result.lift(Causes::fromThrowable,
                                                        () -> jars.get(artifact)
                                                                  .toUri()
                                                                  .toURL())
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
        return start(id).onFailure(cause -> Assertions.fail(cause.message()))
                    .unwrap();
    }

    private Result<?> publishArtifact(String id, boolean registerOnly) {
        return service.publishFromArtifact(id, registerOnly)
                      .await();
    }

    private NodeId goalHolderOf(Artifact artifact) {
        return CORES.stream()
                    .filter(core -> h.store.get(new SliceDesiredKey(core, artifact))
                                           .isPresent())
                    .findFirst()
                    .orElseThrow();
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
        return "id = \"" + id
             + "\"\n" + Stream.of(slices)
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
        return CORES.stream()
                    .filter(core -> observed(core, artifact).equals(Option.some(SliceObservedState.ACTIVE)))
                    .toList();
    }

    private Option<SliceObservedState> observed(NodeId core, Artifact artifact) {
        return h.store.getTyped(new SliceObservedKey(core, artifact),
                                SliceObservedValue.class)
                      .map(SliceObservedValue::state);
    }

    private List<Artifact> storedSlices(String blueprint) {
        return h.store.getTyped(new AppBlueprintKey(blueprintId(blueprint)),
                                AppBlueprintValue.class)
                      .map(value -> value.blueprint()
                                         .loadOrder()
                                         .stream()
                                         .map(ResolvedSlice::artifact)
                                         .toList())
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
            // A slice manifest that names no resource: the publish records that the slice uses nothing durable.
            out.putNextEntry(new ZipEntry("META-INF/slice/Slice.manifest"));
            out.write("slice.name=Slice\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        return target;
    }

    private Path blueprintJar(String id, Artifact... slices) throws IOException {
        return blueprintJar(id, dsl(id, slices));
    }

    private Path blueprintJar(String id, String text) throws IOException {
        var target = tempDir.resolve("blueprint-" + artifact(id).artifactId().id()
                                    + "-" + artifact(id).version()
                                    + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target))) {
            out.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        return target;
    }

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
            List<R> results = h.store.process(h.store.createBatch(batch));

            return Promise.success(results);
        }
    }
}
