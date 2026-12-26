// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.OpenApply;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError.NoCommittedLeader;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.DeploymentError.BlueprintInRollout;
import org.pragmatica.aether.update.DeploymentError.BlueprintRegistrationInApply;
import org.pragmatica.aether.update.DeploymentError.BlueprintRegistrationWhileRunning;
import org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentState;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.update.DeploymentError.BlueprintApplyOpen.blueprintApplyOpen;
import static org.pragmatica.aether.update.DeploymentError.BlueprintInRollout.blueprintInRollout;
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
    private static final String SHOP_V3 = "org.example:shop:3.0.0";
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final Artifact STOCK = artifact("org.example:stock:1.0.0");
    private static final Artifact STOCK_V2 = artifact("org.example:stock:2.0.0");
    private static final String SHOP_WITH_STOCK = "org.example:shop:2.1.0";
    private static final String PAYMENTS_BEFORE = "org.example:payments:0.9.0";
    private static final String PAYMENTS = "org.example:payments:1.0.0";
    private static final Set<NodeId> CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final List<Artifact> SLICES = List.of(ORDERS, ORDERS_V2, BILLING);

    @TempDir
    Path tempDir;

    private FsmHarness h;
    private ClusterNode<KVCommand<AetherKey>> cluster;
    private BlueprintService service;

    /// What another node commits between the read and the write of the next batch.
    private Runnable beforeTheNextWrite = () -> {};

    /// The slices the nodes load when they follow their goals.
    private List<Artifact> loaded = SLICES;

    /// What reads the committed state after every batch, before any node is notified of it.
    private Runnable afterEveryWrite = () -> {};

    /// Resolved with the commit of the next batch, which stays in flight until that runs; none commits every batch at once.
    private Option<Promise<Runnable>> nextWriteInFlight = Option.none();

    @AfterEach
    void noTargetOwnerIsOnlyRegistered() {
        h.assertNoTargetOwnerIsOnlyRegistered();
    }

    @BeforeEach
    void setUp() throws IOException {
        emptyCluster();
        publish(SHOP, ORDERS);
        assertThat(targetOf(ORDERS)).as("control: the shop runs").isEqualTo(Option.some(ORDERS.version()));
    }

    private void emptyCluster() throws IOException {
        emptyCluster(LcSupport.active());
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

        jars.put(artifact(PAYMENTS), blueprintJar(PAYMENTS, BILLING));
        jars.put(artifact(SHOP_WITH_STOCK), blueprintJar(SHOP_WITH_STOCK, ORDERS_V2, STOCK_V2));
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
        assertThat(storedSlices(PAYMENTS)).as("control: both publishes passed the check")
                  .containsExactly(ORDERS, BILLING);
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

    /// A blueprint stored without deploying never passed the cluster's own check of a deploy. Red when: its rollout takes a slice another
    /// blueprint owns.
    @Test
    void rolloutStart_ofABlueprintOnlyRegistered_isRefused() {
        storePaymentsAsBeforeTheRule(true);
        assertConflict(start(PAYMENTS));
        assertNothingOfPaymentsRuns();
    }

    /// Red when: a rollout that deploys a slice for the first time leaves the slice without an owner, so any blueprint may take it.
    @Test
    void rolloutStart_ofANewSlice_makesItsBlueprintTheOwner() {
        nodesFollowTheirGoals();
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
               blueprint(SHOP_V2,
                         true,
                         "attempt-v2",
                         slice(ORDERS_V2, 3, 2, Set.of()),
                         slice(BILLING, 3, 2, Set.of(ORDERS_V2))));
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
        assertThat(running(ORDERS_V2)).as("control: the shop's rollout finished")
                  .containsExactlyInAnyOrderElementsOf(CORES);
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

    /// Red when: a new leader deploys a stored blueprint that declares another blueprint's slice, leaves its apply open, or says nothing.
    @Test
    void newLeader_closesTheOpenApplyOfABlueprintThatMayNotOwnItsSlices() {
        h.clearLog();
        changeLeader(() -> storeOpen(payments("attempt-p"), h.wallMs));
        assertNothingOfPaymentsRuns();
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(PAYMENTS)))).as("apply record")
                  .isEqualTo(Option.none());
        assertThat(outcomeOf(PAYMENTS).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.FAILED));
        assertThat(outcomeOf(PAYMENTS).map(DeploymentOutcomeValue::cause)).isEqualTo(Option.some("blueprint-rejected"));
        assertThat(h.warns("blueprint-rejected")).hasSize(1);
    }

    /// No target is committed, so the publish order decides, in both directions. Red when: the owner depends on the order in which
    /// the stored blueprints are read.
    @Test
    void newLeader_withNoTargetCommitted_givesTheSliceToTheFirstInPublishOrder() throws IOException {
        emptyCluster();
        changeLeader(() -> {
            storeOpen(publishedAt(payments("attempt-p"), 2L), 2L);
            storeOpen(publishedAt(shop("attempt-s", Set.of()), 1L), 1L);
        });
        assertThat(ownerOf(ORDERS)).as("the shop published first").isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(targetOf(BILLING)).isEqualTo(Option.none());
        emptyCluster();
        changeLeader(() -> {
            storeOpen(publishedAt(shop("attempt-s", Set.of()), 2L), 2L);
            storeOpen(publishedAt(payments("attempt-p"), 1L), 1L);
        });
        assertThat(ownerOf(ORDERS)).as("payments published first").isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(targetOf(BILLING)).isEqualTo(Option.some(BILLING.version()));
    }

    /// The refusal closed the apply, and the owner's target is not committed yet. Red when: a new leader forgets the refusal, so the refused
    /// blueprint takes the slice from its owner.
    @Test
    void newLeader_keepsARefusalThatIsAlreadyClosed() throws IOException {
        emptyCluster();
        changeLeader(() -> {
            h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
            h.seed(new DeploymentOutcomeKey(blueprintId(PAYMENTS)),
                   DeploymentOutcomeValue.failed(List.of(ORDERS.asString()),
                                                 "blueprint-rejected",
                                                 h.wallMs,
                                                 2L,
                                                 "attempt-p"));
            storeOpen(shop("attempt-s", Set.of()), h.wallMs);
        });
        assertNothingOfPaymentsRuns();
    }

    /// Red when: a blueprint that was only registered, so deploys nothing, keeps the slice from the blueprint that deploys it.
    @Test
    void publish_ofASliceAnotherBlueprintOnlyRegistered_deploysAndOwnsIt() throws IOException {
        emptyCluster();
        service.publishFromArtifact(PAYMENTS, true).await().onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        publish(SHOP, ORDERS);
        assertConflict(start(PAYMENTS));
        assertNothingOfPaymentsRuns();
    }

    /// The running version of the shop no longer declares ORDERS, whose target still names the version before. Red when: the slice counts as free
    /// while its target exists, or stays taken once the delete of the version the target names has removed the target.
    @Test
    void publish_ofASliceItsOwnerNoLongerDeclares_isRefusedUntilItsTargetIsGone() {
        nodesFollowTheirGoals();
        publish(SHOP_V2, STOCK);
        assertThat(ownerOf(ORDERS)).as("control: the target names the version before")
                  .isEqualTo(Option.some(blueprintId(SHOP)));
        assertRefusedAndNotStored(publishText(PAYMENTS, BILLING));
        delete(SHOP);
        assertThat(targetOf(ORDERS)).as("control: the target is gone").isEqualTo(Option.none());
        assertThat(storedSlices(SHOP_V2)).as("control: another version of the owner exists").containsExactly(STOCK);
        publish(PAYMENTS, BILLING);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(ownerOf(BILLING)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
    }

    /// Red when: the refusal leaves out how the slice becomes free without deleting the whole owner.
    @Test
    void publish_ofASliceAnotherBlueprintOwns_theRefusalNamesTheWayOut() {
        publishText(PAYMENTS, BILLING).onSuccess(_ -> Assertions.fail("not refused; goals: " + goals()))
                   .onFailure(cause -> assertThat(cause.message()).contains(ORDERS.base().asString(),
                                                                            SHOP)
                                                 .containsIgnoringCase("publish another version without the slice, then delete the version named by its target"));
    }

    /// The shop's target is still in flight when its next version is registered. Red when: the registration hides the shop's ownership, so
    /// the other blueprint deploys.
    @Test
    void registeringTheOwnersNextVersion_doesNotFreeTheSlice() throws IOException {
        emptyCluster();
        publishWithoutDraining(SHOP, ORDERS);
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
               blueprint(SHOP_V2, true, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())));
        publishWithoutDraining(PAYMENTS, BILLING);
        h.drain();
        assertThat(h.warns("blueprint-rejected")).hasSize(1);
        assertNothingOfPaymentsRuns();
    }

    /// Red when: deleting the owner does not free its slice, or the reconcile that runs between the notifications of the republish closes the
    /// new attempt with the refusal of the old one.
    @Test
    void ownerDeleted_thenTheOtherBlueprintPublishes_deploys() {
        storePaymentsAsBeforeTheRule();
        deleteShop();
        var version = Outcomes.successorVersion(outcomeOf(PAYMENTS));

        h.seed(new DeploymentOutcomeKey(blueprintId(PAYMENTS)),
               DeploymentOutcomeValue.inProgress(h.wallMs, version, "attempt-p2"));
        h.seed(new DeploymentApplyKey(blueprintId(PAYMENTS)),
               new DeploymentApplyValue("attempt-p2", Option.none(), h.wallMs));
        h.advanceBySeconds(10);
        h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p2"));
        h.advanceBySeconds(120);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(ownerOf(BILLING)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(outcomeOf(PAYMENTS).map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some("attempt-p2"));
        assertThat(outcomeOf(PAYMENTS).map(DeploymentOutcomeValue::cause)).isNotEqualTo(Option.some("blueprint-rejected"));
    }

    /// The refused blueprint stays stored; once the owner is gone a rollout may start it. A rollout needs its first slice to run already, so an
    /// earlier payments version runs BILLING and the refused one adds ORDERS. Red when: the cluster goes on treating it as refused (its slices
    /// lose their dependency order), before or after a leader change.
    @Test
    void ownerDeleted_thenTheRefusedBlueprintIsRolledOut_itsSlicesKeepTheirDependencies() {
        LcSupport.publish(h, blueprint(PAYMENTS_BEFORE, false, "attempt-p0", slice(BILLING, 3, 2, Set.of())));
        nodesFollowTheirGoals();
        LcSupport.publish(h,
                          blueprint(PAYMENTS,
                                    false,
                                    "attempt-p",
                                    slice(BILLING, 3, 2, Set.of()),
                                    slice(ORDERS, 3, 2, Set.of(BILLING))));
        h.advanceBySeconds(120);
        assertThat(ownerOf(ORDERS)).as("control: the shop keeps its slice").isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(dependenciesOf(ORDERS)).as("control: the payments blueprint is refused").isEmpty();
        deleteShop();
        start(PAYMENTS).onFailure(cause -> Assertions.fail(cause.message()));
        h.advanceBySeconds(120);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(dependenciesOf(ORDERS)).containsExactly(BILLING);
        changeLeader(() -> {});
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(dependenciesOf(ORDERS)).as("after a leader change").containsExactly(BILLING);
    }

    /// The target of the shop commits while the first targets of the payments blueprint are in flight, so the store refuses them and hands back
    /// both values. Red when: the mirror takes the blueprint back with its slices, or reads it before the target that names the owner.
    @Test
    void refusedTargets_ofASliceAnotherBlueprintOwnsByNow_takeTheClaimsBack() throws IOException {
        emptyCluster();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        LcSupport.publish(h, payments("attempt-p"));
        assertThat(dependenciesOf(BILLING)).as("control: the payments blueprint is admitted").containsExactly(ORDERS);
        var targets = List.copyOf(h.held.values());

        assertThat(targets).as("control: its targets are in flight").hasSize(1);
        h.seedQuietly(new SliceTargetKey(ORDERS.base()),
                      SliceTargetValue.sliceTargetValue(ORDERS.version(), 3, 2, blueprintId(SHOP)));
        h.seedQuietly(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p2"));
        var refused = h.applyHeld(targets.getFirst().correlationId());

        assertThat(refused).as("control: the targets are refused").isInstanceOf(Settlement.Refused.class);
        h.settle(targets.getFirst(), refused);
        h.drain();
        assertThat(h.model().blueprints.get(blueprintId(PAYMENTS)).map(AppBlueprintValue::attemptId)).as("control: the mirror is indexed again")
                  .isEqualTo(Option.some("attempt-p2"));
        assertThat(dependenciesOf(BILLING)).isEmpty();
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// Before the rule both blueprints deployed, so a target can name the refused one. Its goals are committed before the record arrives: a load
    /// goal witnesses the owner's record, so the refusal of a later one would bring the record into the mirror by itself. Red when: the cluster
    /// does not keep the record of a blueprint it refuses, so it removes that target as an orphan and unloads a running slice.
    /// A slice whose committed target names the refused blueprint belongs to it, so the mirror holds what the blueprint declares for that slice.
    @Test
    void refusedBlueprint_theTargetThatNamesIt_isNotRemovedAsAnOrphan() {
        h.seed(new SliceTargetKey(BILLING.base()),
               SliceTargetValue.sliceTargetValue(BILLING.version(), 3, 2, blueprintId(PAYMENTS)));
        h.drain();
        assertThat(goals(BILLING)).as("control: the goals of the target are committed").isNotEmpty();
        h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
        h.advanceBySeconds(120);
        assertThat(Blueprints.isRefused(h.model(),
                                        blueprintId(PAYMENTS))).as("control: the payments blueprint is refused")
                  .isTrue();
        assertThat(dependenciesOf(BILLING)).as("control: the slice its target gives it").containsExactly(ORDERS);
        assertThat(dependenciesOf(ORDERS)).as("control: the slice of the shop").isEmpty();
        assertThat(h.submits(ClusterModel.SubmitKind.ORPHAN_TARGET)).isEmpty();
        assertThat(ownerOf(BILLING)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
    }

    /// Red when: removing a refused blueprint erases what the cluster knows about the slice of its owner.
    @Test
    void removalOfTheRefusedBlueprint_changesNothingOfTheOwners() throws IOException {
        emptyCluster();
        LcSupport.publish(h, shop("attempt-s", Set.of(BILLING)));
        storePaymentsAsBeforeTheRule();
        h.seedRemove(new AppBlueprintKey(blueprintId(PAYMENTS)));
        h.advanceBySeconds(120);
        assertThat(dependenciesOf(ORDERS)).containsExactly(BILLING);
        assertThat(Idx.members(h.model().dependents, BILLING).toList()).containsExactly(ORDERS);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// Every slice of the refused blueprint runs, for its owner. Red when: the refused deployment is reported as a success.
    @Test
    void refusedBlueprint_whoseSlicesAllRunForTheirOwner_isNotReportedDeployed() {
        nodesFollowTheirGoals();
        assertThat(running(ORDERS)).as("control: the shop runs").isNotEmpty();
        LcSupport.publish(h, blueprint(PAYMENTS, false, "attempt-p", slice(ORDERS, 3, 2, Set.of())));
        h.advanceBySeconds(120);
        assertThat(outcomeOf(PAYMENTS).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.FAILED));
        assertThat(h.submits(ClusterModel.SubmitKind.SUCCEEDED)
                    .stream()
                    .flatMap(submit -> submit.transaction()
                                             .mutations()
                                             .stream())
                    .map(KVCommand.Mutation::key)).doesNotContain(new DeploymentOutcomeKey(blueprintId(PAYMENTS)));
    }

    /// Red when: a refused blueprint declares its routes, live or after a leader change.
    @Test
    void refusedBlueprint_declaresNoRoutes() {
        var route = DeclaredRoute.declaredRoute("GET", "/billing");
        var value = AppBlueprintValue.appBlueprintValue(payments("attempt-p").blueprint(),
                                                        false,
                                                        "attempt-p",
                                                        Map.of(BILLING, List.of(route)),
                                                        1L);
        var key = DeclaredRouteKey.declaredRouteKey(BILLING, route.httpMethod(), route.pathTemplate()).unwrap();

        LcSupport.publish(h, value);
        h.advanceBySeconds(120);
        assertThat(h.store.get(key)).as("live").isEqualTo(Option.none());
        changeLeader(() -> {});
        assertThat(h.store.get(key)).as("after a leader change").isEqualTo(Option.none());
    }

    private void twoVersionsRun(String older, String newer) throws IOException {
        emptyCluster();
        publish(older, ORDERS);
        nodesFollowTheirGoals();
        publish(newer, ORDERS_V2);
        nodesFollowTheirGoals();
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(older)))).as("control: older apply closed")
                  .isEqualTo(Option.none());
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(newer)))).as("control: newer apply closed")
                  .isEqualTo(Option.none());
        assertThat(ownerOf(ORDERS)).as("control: the target names the newer version")
                  .isEqualTo(Option.some(blueprintId(newer)));
        assertThat(running(ORDERS_V2)).as("control: the newer version runs").isNotEmpty();
    }

    private void deleteOlder(String older, String newer) {
        h.seedRemove(new AppBlueprintKey(blueprintId(older)));
        h.advanceBySeconds(30);
        nodesFollowTheirGoals();
        assertThat(ownerOf(ORDERS)).as("the newer version's target").isEqualTo(Option.some(blueprintId(newer)));
        assertThat(running(ORDERS_V2)).as("the newer version's instances").isNotEmpty();
    }

    @Test
    void deletingTheOlderVersion_underTheSameLeader_keepsTheNewerRunning() throws IOException {
        twoVersionsRun("org.example:shop:1.9.0", "org.example:shop:1.10.0");
        deleteOlder("org.example:shop:1.9.0", "org.example:shop:1.10.0");
    }

    @Test
    void deletingTheOlderVersion_afterALeaderChange_keepsTheNewerRunning() throws IOException {
        twoVersionsRun("org.example:shop:1.0.0", "org.example:shop:2.0.0");
        changeLeader(() -> {});
        deleteOlder("org.example:shop:1.0.0", "org.example:shop:2.0.0");
    }

    @Test
    void deletingVersion1_9_afterALeaderChange_keepsVersion1_10Running() throws IOException {
        twoVersionsRun("org.example:shop:1.9.0", "org.example:shop:1.10.0");
        changeLeader(() -> {});
        deleteOlder("org.example:shop:1.9.0", "org.example:shop:1.10.0");
    }

    @Test
    void deletingARegisteredNextVersion_keepsTheRunningVersion() {
        nodesFollowTheirGoals();
        assertThat(running(ORDERS)).as("control: the shop runs").isNotEmpty();
        LcSupport.publish(h, blueprint(SHOP_V2, true, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())));
        assertThat(ownerOf(ORDERS)).as("control: before the delete").isEqualTo(Option.some(blueprintId(SHOP)));
        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP_V2)));
        h.advanceBySeconds(30);
        nodesFollowTheirGoals();
        assertThat(ownerOf(ORDERS)).as("target of the running version").isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(running(ORDERS)).as("instances of the running version").isNotEmpty();
    }

    private void legacyRecords() throws IOException {
        var stock = artifact("org.example:stock:1.0.0");

        emptyCluster();
        changeLeader(() -> {
            h.seed(new SliceTargetKey(ORDERS.base()),
                   SliceTargetValue.sliceTargetValue(ORDERS.version(), 3, blueprintId(SHOP)));
            h.seed(new SliceTargetKey(stock.base()),
                   SliceTargetValue.sliceTargetValue(stock.version(), 3, blueprintId(SHOP)));
            h.seed(new AppBlueprintKey(blueprintId(SHOP)),
                   blueprint(SHOP, false, "attempt-s", slice(stock, 3, 2, Set.of()), slice(ORDERS, 3, 2, Set.of())));
            h.seed(new DeploymentOutcomeKey(blueprintId(SHOP)),
                   DeploymentOutcomeValue.succeeded(h.wallMs, 2L, "attempt-s"));
            h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), publishedAt(payments("attempt-p"), 2L));
            h.seed(new DeploymentOutcomeKey(blueprintId(PAYMENTS)),
                   DeploymentOutcomeValue.failed(List.of(BILLING.asString()),
                                                 "apply-deadline-exceeded",
                                                 h.wallMs,
                                                 2L,
                                                 "attempt-p"));
        });
    }

    @Test
    void newLeader_overStoredRecords_refusesTheFailedBlueprintOnly() throws IOException {
        legacyRecords();
        assertThat(Blueprints.isRefused(h.model(), blueprintId(SHOP))).as("shop refused").isFalse();
        assertThat(Blueprints.isRefused(h.model(), blueprintId(PAYMENTS))).as("payments refused").isTrue();
    }

    @Test
    void removalOfTheFailedBlueprint_keepsTheOwnersSlice() throws IOException {
        legacyRecords();
        h.seedRemove(new AppBlueprintKey(blueprintId(PAYMENTS)));
        h.advanceBySeconds(30);
        assertThat(targetOf(ORDERS)).as("the shop's slice target").isEqualTo(Option.some(ORDERS.version()));
    }

    // The outcome write of a refusal.
    private static AppBlueprintValue paymentsBefore() {
        return blueprint(PAYMENTS_BEFORE, false, "attempt-b", slice(BILLING, 3, 2, Set.of()));
    }

    /// The shop deployed (no apply record), its target names it; payments declares the shop's slice with an open apply over an older version.
    private void refusedOpenApply(boolean shopTarget, boolean paymentsApply) {
        h.seed(new AppBlueprintKey(blueprintId(SHOP)), shop("attempt-s", Set.of()));
        h.seed(new DeploymentOutcomeKey(blueprintId(SHOP)), DeploymentOutcomeValue.succeeded(h.wallMs, 2L, "attempt-s"));
        if (shopTarget) {
            h.seed(new SliceTargetKey(ORDERS.base()),
                   SliceTargetValue.sliceTargetValue(ORDERS.version(), 3, blueprintId(SHOP)));
        }

        if (paymentsApply) {
            h.seed(new DeploymentOutcomeKey(blueprintId(PAYMENTS)),
                   DeploymentOutcomeValue.inProgress(h.wallMs, 1L, "attempt-p"));
            h.seed(new DeploymentApplyKey(blueprintId(PAYMENTS)),
                   new DeploymentApplyValue("attempt-p", Option.some(paymentsBefore()), h.wallMs));
        }

        h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
    }

    private void leaderWithout(Set<ClusterModel.SubmitKind> lost,
                               Set<ClusterModel.SubmitKind> heldKinds,
                               Runnable records,
                               long seconds) {
        h.deliver(new ClusterInput.Deactivate());
        records.run();
        h.loseKinds = lost;
        h.holdKinds = heldKinds;
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        h.advanceBySeconds(seconds);
    }

    private String causeOfPayments() {
        return outcomeOf(PAYMENTS).map(value -> value.status() + "/" + value.cause())
                        .or("none");
    }

    private void assertClosedAsRejected() {
        assertThat(causeOfPayments()).as("outcome of payments").isEqualTo("FAILED/blueprint-rejected");
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(PAYMENTS)))).as("apply record")
                  .isEqualTo(Option.none());
        assertNothingOfPaymentsRuns();
    }

    private void assertStillOpen() {
        assertThat(causeOfPayments()).as("control: the outcome did not land").startsWith("IN_PROGRESS");
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(PAYMENTS))).isPresent()).as("control: apply open")
                  .isTrue();
    }

    @Test
    void lostOutcomeWrite_ofARefusal_isRepeatedAndCounted() throws IOException {
        emptyCluster();
        h.clearLog();
        leaderWithout(Set.of(ClusterModel.SubmitKind.OUTCOME), Set.of(), () -> refusedOpenApply(true, true), 120);
        assertStillOpen();
        assertThat(h.submits(ClusterModel.SubmitKind.OUTCOME).size()).as("outcome submissions while lost")
                  .isGreaterThan(1);
        assertThat(h.metricTotal("aether_deployment_fsm_submissions_total",
                                 tags -> tags.containsValue("lost"))).as("lost metric")
                  .isPositive();
        h.loseKinds = Set.of();
        h.advanceBySeconds(120);
        assertClosedAsRejected();
    }

    @Test
    void failedOutcomeWrite_ofARefusal_isRepeated() throws IOException {
        settledOnce(submit -> new Settlement.Failed("injected"));
    }

    @Test
    void refusedOutcomeWrite_ofARefusal_isRepeated() throws IOException {
        settledOnce(submit -> h.refused(submit));
    }

    private void settledOnce(java.util.function.Function<ClusterEffect.Submit, Settlement> settlement) throws IOException {
        emptyCluster();
        h.clearLog();
        leaderWithout(Set.of(), Set.of(ClusterModel.SubmitKind.OUTCOME), () -> refusedOpenApply(true, true), 5);
        assertStillOpen();
        assertThat(h.submits(ClusterModel.SubmitKind.OUTCOME)).as("control: one held outcome write").hasSize(1);
        h.holdKinds = Set.of();
        h.settleHeld(h.submits(ClusterModel.SubmitKind.OUTCOME).getFirst(),
                     settlement.apply(h.submits(ClusterModel.SubmitKind.OUTCOME).getFirst()));
        h.advanceBySeconds(33);
        assertClosedAsRejected();
    }

    @Test
    void lostOutcomeWrite_thenLeaderChange_isRefusedAgain() throws IOException {
        emptyCluster();
        leaderWithout(Set.of(ClusterModel.SubmitKind.OUTCOME), Set.of(), () -> refusedOpenApply(true, true), 60);
        assertStillOpen();
        h.clearLog();
        leaderWithout(Set.of(),
                      Set.of(),
                      () -> {},
                      120);
        assertClosedAsRejected();
        assertThat(h.warns("blueprint-rejected")).as("warned by the new leader").isNotEmpty();
    }

    @Test
    void noApplyNoOutcome_ownersTargetCommitted_refusesTheOtherBlueprint() throws IOException {
        emptyCluster();
        leaderWithout(Set.of(), Set.of(), () -> refusedOpenApply(true, false), 120);
        assertThat(Blueprints.isRefused(h.model(), blueprintId(PAYMENTS))).as("payments refused").isTrue();
        assertThat(Blueprints.isRefused(h.model(), blueprintId(SHOP))).as("shop refused").isFalse();
        assertNothingOfPaymentsRuns();
    }

    /// The owner's apply is open and its target is not committed yet; payments has neither an apply nor an outcome.
    @Test
    void noCommittedTarget_ownersOpenApply_keepsTheSlice() throws IOException {
        emptyCluster();
        leaderWithout(Set.of(),
                      Set.of(),
                      () -> {
                          storeOpen(shop("attempt-s", Set.of()), h.wallMs);
                          h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), publishedAt(payments("attempt-p"), 2L));
                      },
                      120);
        assertThat(Blueprints.isRefused(h.model(), blueprintId(SHOP))).as("shop refused").isFalse();
        assertThat(Blueprints.isRefused(h.model(), blueprintId(PAYMENTS))).as("payments refused").isTrue();
    }

    private static AppBlueprintValue shopWithStock() {
        return blueprint(SHOP, false, "attempt-s", slice(ORDERS, 3, 2, Set.of()), slice(STOCK, 3, 2, Set.of()));
    }

    /// Red when: a target put that was lost is dropped although the target that committed meanwhile names the same blueprint.
    @Test
    void lostTargetPut_isSentAgain_overAnotherTargetOfItsBlueprint() throws IOException {
        losePut(shop("attempt-s", Set.of()), Option.none(), blueprintId(SHOP));
        assertThat(ownerOf(ORDERS)).as("the owner of the target").isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(targetOf(ORDERS)).as("the version of the target").isEqualTo(Option.some(ORDERS.version()));
        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("the put is still watched").isFalse();
    }

    /// Red when: a target put that was lost is sent again over the target of another blueprint that committed meanwhile.
    @Test
    void lostTargetPut_isNotSentAgain_overTheTargetOfAnotherBlueprint() throws IOException {
        assertPutIsDropped(losePut(shop("attempt-s", Set.of()),
                                   Option.some(payments("attempt-p")),
                                   blueprintId(PAYMENTS)));
    }

    /// The shop has no open apply, so nothing but the awaited-target watch sends its put again. The other blueprint is published: the target of
    /// an owner that is not published is removed as an orphan.
    private SliceTargetValue losePut(AppBlueprintValue shop, Option<AppBlueprintValue> other, BlueprintId owner) throws IOException {
        var committed = SliceTargetValue.sliceTargetValue(ORDERS_V2.version(), 3, owner);

        emptyCluster();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.seed(new AppBlueprintKey(blueprintId(SHOP)), shop);
        h.drain();
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("control: the put is watched").isTrue();
        other.onPresent(value -> h.seed(new AppBlueprintKey(value.blueprint().id()),
                                        value));
        h.seed(new SliceTargetKey(ORDERS.base()), committed);
        h.drain();
        h.holdKinds = Set.of();
        h.settleHeld(put, new Settlement.Failed("injected"));
        h.advanceBySeconds(300);

        return committed;
    }

    private void assertPutIsDropped(SliceTargetValue committed) {
        assertThat(target(ORDERS)).as("the committed target").isEqualTo(Option.some(committed));
        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("the put is still watched").isFalse();
    }

    @Test
    void outcomeWritten_pastTheApplyDeadline_keepsTheOwnersTarget() throws IOException {
        emptyCluster();
        leaderWithout(Set.of(), Set.of(), () -> refusedOpenApply(true, true), 1_000);
        assertThat(targetOf(ORDERS)).as("the shop's target").isEqualTo(Option.some(ORDERS.version()));
        assertClosedAsRejected();
    }

    /// Every outcome write is lost until the apply deadline (15 min) passes.
    @Test
    void outcomeLostUntilTheApplyDeadline_keepsTheOwnersTarget() throws IOException {
        emptyCluster();
        leaderWithout(Set.of(ClusterModel.SubmitKind.OUTCOME), Set.of(), () -> refusedOpenApply(true, true), 1_000);
        assertThat(targetOf(ORDERS)).as("the shop's target; payments closed as " + causeOfPayments())
                  .isEqualTo(Option.some(ORDERS.version()));
    }

    /// The removal of the shop is in flight while the payments blueprint takes the slice, so the store refuses it. Red when: the removal is sent
    /// again at the target's new value, which removes the slice of its new owner.
    @Test
    void refusedRemoval_ofASliceAnotherBlueprintOwnsByNow_leavesItsTarget() {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.BLUEPRINT_REMOVAL);
        h.clearLog();
        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP)));
        h.drain();
        var removal = h.submits(ClusterModel.SubmitKind.BLUEPRINT_REMOVAL).getFirst();

        h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
        h.seed(new SliceTargetKey(ORDERS.base()),
               SliceTargetValue.sliceTargetValue(ORDERS.version(), 3, 2, blueprintId(PAYMENTS)));
        h.drain();
        h.holdKinds = Set.of();
        var refused = h.applyHeld(removal.correlationId());

        assertThat(refused).as("control: the removal is refused").isInstanceOf(Settlement.Refused.class);
        h.settle(removal, refused);
        h.drain();
        h.advanceBySeconds(30);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
    }

    /// The shop is deleted and published again while its removal is in flight, so the store refuses the removal. Red when: the removal is sent
    /// again at the values the second publish wrote, which removes the slice of a blueprint that is deployed.
    @Test
    void refusedRemoval_ofABlueprintPublishedAgain_leavesItsTarget() {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.BLUEPRINT_REMOVAL);
        h.clearLog();
        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP)));
        h.drain();
        var removal = h.submits(ClusterModel.SubmitKind.BLUEPRINT_REMOVAL).getFirst();
        var removed = target(ORDERS);

        h.advanceBySeconds(1);
        LcSupport.publish(h, blueprint(SHOP, false, "attempt-again", slice(ORDERS, 4, 2, Set.of())));
        h.drain();
        assertThat(target(ORDERS)).as("control: the second publish wrote the target").isNotEqualTo(removed);
        h.holdKinds = Set.of();
        var refused = h.applyHeld(removal.correlationId());

        assertThat(refused).as("control: the removal is refused").isInstanceOf(Settlement.Refused.class);
        h.settle(removal, refused);
        h.drain();
        h.advanceBySeconds(30);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// As above, and the second publish declares one slice fewer. Red when: the refused removal is dropped whole, which leaves the target of the
    /// slice nothing declares any more.
    @Test
    void refusedRemoval_ofABlueprintPublishedAgainWithFewerSlices_removesOnlyTheDroppedSlice() {
        LcSupport.publish(h,
                          blueprint(SHOP,
                                    false,
                                    "attempt-two",
                                    slice(ORDERS, 3, 2, Set.of()),
                                    slice(BILLING, 3, 2, Set.of())));
        h.drain();
        assertThat(ownerOf(BILLING)).as("control: the shop runs both slices").isEqualTo(Option.some(blueprintId(SHOP)));
        h.holdKinds = Set.of(ClusterModel.SubmitKind.BLUEPRINT_REMOVAL);
        h.clearLog();
        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP)));
        h.drain();
        var removal = h.submits(ClusterModel.SubmitKind.BLUEPRINT_REMOVAL).getFirst();

        h.advanceBySeconds(1);
        LcSupport.publish(h, blueprint(SHOP, false, "attempt-again", slice(ORDERS, 4, 2, Set.of())));
        h.drain();
        h.holdKinds = Set.of();
        var refused = h.applyHeld(removal.correlationId());

        assertThat(refused).as("control: the removal is refused").isInstanceOf(Settlement.Refused.class);
        h.settle(removal, refused);
        h.drain();
        h.advanceBySeconds(30);
        assertThat(ownerOf(ORDERS)).as("the slice declared again").isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(target(BILLING)).as("the slice no blueprint declares").isEqualTo(Option.none());
    }

    /// The shop's slice is in a rolling update when the refused payments blueprint, which declares it too, is deleted. Red when: the update of a
    /// slice another blueprint owns blocks the delete.
    @Test
    void rolloutActive_theDeleteOfABlueprintThatOnlyDeclaresTheSlice_isAccepted() {
        h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
        h.drain();
        h.seed(new VersionRoutingKey(ORDERS.base()),
               new VersionRoutingValue(ORDERS.version(), ORDERS_V2.version(), 1, 1, h.wallMs));
        h.drain();
        h.clearLog();
        h.seedRemove(new AppBlueprintKey(blueprintId(PAYMENTS)));
        h.drain();
        assertThat(h.warns("blueprint-delete-refused")).isEmpty();
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// The next version of the shop is published and its target is in flight when the running version is deleted. Red when: the delete removes the
    /// target the next version is about to take over, which unloads the slice in between.
    @Test
    void ownerDeleted_whileItsNextVersionsTargetIsInFlight_leavesTheTarget() {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        LcSupport.publish(h, blueprint(SHOP_V2, false, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())));
        var targets = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP)));
        h.drain();
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS.version()));
        h.settle(targets,
                 h.applyHeld(targets.correlationId()));
        h.drain();
        assertThat(ownerOf(ORDERS)).as("control: the next version takes the slice over")
                  .isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// The delete of the next version makes the store refuse its target. Red when: the delete removes the target of the version that runs.
    @Test
    void nextVersionDeleted_whileItsTargetIsInFlight_leavesTheTargetOfTheRunningVersion() {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        LcSupport.publish(h, blueprint(SHOP_V2, false, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())));
        var targets = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP_V2)));
        h.drain();
        h.holdKinds = Set.of();
        h.settle(targets,
                 h.applyHeld(targets.correlationId()));
        h.drain();
        h.advanceBySeconds(30);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS.version()));
    }

    /// The next version of the shop declares the orders slice at the version that runs, with another minimum. A publish that leaves the slice alone
    /// writes its target again while that put is in flight, so the store refuses the put. Red when: the refused put is forgotten, which leaves
    /// the slice with the owner and the bounds it had, or the slice is loaded again.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void targetWrittenAgain_besideAPutOfTheSameVersion_thePutLandsAndNothingIsLoadedAgain(boolean registerOnly) {
        nodesFollowTheirGoals();
        var loaded = goals(ORDERS);

        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        LcSupport.publish(h, blueprint(SHOP_V2, false, "attempt-v2", slice(ORDERS, 3, 1, Set.of())));
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();
        var published = registerOnly
                        ? publishArtifact(SHOP_V3, true)
                        : publishText(SHOP_V3, STOCK);

        published.onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        h.holdKinds = Set.of();
        var settlement = h.applyHeld(put.correlationId());

        assertThat(settlement).as("control: the store refuses the put").isInstanceOf(Settlement.Refused.class);
        h.settleHeld(put, settlement);
        nodesFollowTheirGoals();
        h.advanceBySeconds(120);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
        assertThat(target(ORDERS).map(SliceTargetValue::minInstances)).as("declared minimum").isEqualTo(Option.some(1));
        assertThat(goals(ORDERS)).as("goals").isEqualTo(loaded);
        assertThat(running(ORDERS)).containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// The slice is scaled down while that put is in flight, so the store refuses the put. Red when: the put is forgotten, or it is sent again
    /// with the count the slice had before.
    @Test
    void targetScaled_besideAPutOfTheSameVersion_thePutLandsWithTheNewCount() {
        nodesFollowTheirGoals();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        LcSupport.publish(h, blueprint(SHOP_V2, false, "attempt-v2", slice(ORDERS, 3, 1, Set.of())));
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        h.seed(new SliceTargetKey(ORDERS.base()),
               target(ORDERS).unwrap().withInstances(2));
        h.drain();
        h.holdKinds = Set.of();
        var settlement = h.applyHeld(put.correlationId());

        assertThat(settlement).as("control: the store refuses the put").isInstanceOf(Settlement.Refused.class);
        h.settleHeld(put, settlement);
        nodesFollowTheirGoals();
        h.advanceBySeconds(120);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
        assertThat(target(ORDERS).map(SliceTargetValue::targetInstances)).as("scaled count").isEqualTo(Option.some(2));
    }

    /// Red when: a publish of the content that runs unloads a slice or loads it again.
    @Test
    void runningBlueprint_publishedAgain_restartsNothing() {
        nodesFollowTheirGoals();
        var loaded = goals(ORDERS);

        assertThat(loaded).as("control: the slice is loaded").hasSize(3);
        publish(SHOP, ORDERS);
        nodesFollowTheirGoals();
        assertThat(goals(ORDERS)).isEqualTo(loaded);
        assertThat(running(ORDERS)).containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// The payments blueprint deploys `slice` while its target is not committed yet, so the publish of the shop is accepted and only the engine
    /// refuses it.
    private void publishTheShopRefusedByTheEngine(Artifact slice) {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        publish(PAYMENTS, slice);
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        publish(SHOP, slice);
        h.holdKinds = Set.of();
        h.settleHeld(put,
                     h.applyHeld(put.correlationId()));
        assertThat(ownerOf(slice)).as("control: owner of the slice").isEqualTo(Option.some(blueprintId(PAYMENTS)));
        assertThat(h.warns("blueprint-rejected")).as("control: refused by the engine").isNotEmpty();
    }

    private void assertTheShopIsClosedAsRejected(Artifact slice) {
        var outcome = outcomeOf(SHOP).unwrap();

        assertThat(outcome.status() + "/" + outcome.cause()).as("outcome of the shop")
                  .isEqualTo("FAILED/blueprint-rejected");
        assertThat(outcome.failingSlices()).as("refused slices").containsExactly(slice.base().asString());
        assertThat(applyOf(SHOP)).as("apply record").isEqualTo(Option.none());
        assertThat(OpenApply.openApplyOf(h.store, blueprintId(SHOP).base())).as("open apply").isEqualTo(Option.none());
    }

    /// Red when: the apply of a publish the engine refuses stays open because the engine keeps the registered blueprint
    /// instead of the stored one.
    @Test
    void registeredBlueprint_publishRefusedByTheEngine_itsApplyEndsFailed() throws IOException {
        emptyCluster();
        register(SHOP);
        publishTheShopRefusedByTheEngine(ORDERS);
        h.advanceBySeconds(5);
        assertTheShopIsClosedAsRejected(ORDERS);
        assertThat(h.model().blueprints.get(blueprintId(SHOP))).as("stored blueprint")
                  .isEqualTo(h.store.getTyped(new AppBlueprintKey(blueprintId(SHOP)),
                                              AppBlueprintValue.class));
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(PAYMENTS)));
    }

    private List<AetherKey> keysTheEngineWrote() {
        return h.submits()
                .stream()
                .flatMap(submit -> submit.transaction()
                                         .mutations()
                                         .stream())
                .map(mutation -> (AetherKey) mutation.key())
                .toList();
    }

    /// Red when: the refusal changes a target of the blueprint that runs, or a rollout of its next version stays refused. The publish itself
    /// writes the targets its blueprint owns again with a new time (`BlueprintPublish`), before the engine refuses it, so the time is not
    /// compared; the engine writes none of them.
    @Test
    void runningBlueprint_publishRefusedByTheEngine_keepsRunningAndItsRolloutStarts() {
        nodesFollowTheirGoals();
        register(SHOP_V2);
        var before = target(ORDERS).unwrap();

        publishTheShopRefusedByTheEngine(STOCK);
        h.advanceBySeconds(5);
        assertTheShopIsClosedAsRejected(STOCK);
        assertThat(target(ORDERS).unwrap()).as("target of the running slice")
                  .usingRecursiveComparison()
                  .ignoringFields("updatedAt")
                  .isEqualTo(before);
        assertThat(keysTheEngineWrote()).as("engine writes").doesNotContain(new SliceTargetKey(ORDERS.base()));
        assertThat(running(ORDERS)).containsExactlyInAnyOrderElementsOf(CORES);
        assertThat(rolloutActive(startAccepted(SHOP_V2))).as("rollout").isTrue();
    }

    /// Red when: the write that ends the apply is sent once only.
    @Test
    void registeredBlueprint_publishRefusedByTheEngine_theLostOutcomeWriteIsRepeated() throws IOException {
        emptyCluster();
        register(SHOP);
        h.loseKinds = Set.of(ClusterModel.SubmitKind.OUTCOME);
        publishTheShopRefusedByTheEngine(ORDERS);
        h.advanceBySeconds(120);
        assertThat(applyOf(SHOP).isPresent()).as("control: apply open while the write is lost").isTrue();
        assertThat(h.submits(ClusterModel.SubmitKind.OUTCOME).size()).as("outcome writes").isGreaterThan(1);
        h.loseKinds = Set.of();
        h.advanceBySeconds(120);
        assertTheShopIsClosedAsRejected(ORDERS);
    }

    /// Red when: a refused publish ends the apply of the accepted one that follows it.
    @Test
    void runningBlueprint_publishedAgainAfterARefusedPublish_itsApplySucceeds() {
        nodesFollowTheirGoals();
        publishTheShopRefusedByTheEngine(STOCK);
        publish(SHOP, ORDERS);
        nodesFollowTheirGoals();
        assertThat(outcomeOf(SHOP).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
        assertThat(applyOf(SHOP)).as("apply record").isEqualTo(Option.none());
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(running(ORDERS)).containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// The next version of the shop declares the orders slice at the version the target names already, so its put changes the owner only. No node
    /// runs the slice, so the apply stays open.
    private ClusterEffect.Submit heldPutOfTheNextOwner() {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        publish(SHOP_V2, ORDERS);
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        h.holdKinds = Set.of();
        assertThat(applyOf(SHOP_V2).isPresent()).as("control: apply open").isTrue();
        assertThat(ownerOf(ORDERS)).as("control: owner before the put").isEqualTo(Option.some(blueprintId(SHOP)));

        return put;
    }

    /// Red when: the failed put is released and the re-drive reads the version alone as the committed declaration.
    @Test
    void failedTargetPut_thatChangesTheOwnerOnly_isSentAgain() {
        var put = heldPutOfTheNextOwner();

        h.settleHeld(put, new Settlement.Failed("injected"));
        h.advanceBySeconds(120);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// Red when: a new leader, which holds no pending put, reads the version alone as the committed declaration.
    @Test
    void lostTargetPut_thatChangesTheOwnerOnly_isSentByTheNextLeader() {
        heldPutOfTheNextOwner();
        leaderWithout(Set.of(),
                      Set.of(),
                      () -> {},
                      120);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// The payments blueprint deploys BILLING after the start of the shop's rollout checked its slices and before it writes. Red when: the start
    /// takes the slice anyway.
    @Test
    void rolloutStart_ofASliceAnotherBlueprintTookAfterTheCheck_isRefused() {
        nodesFollowTheirGoals();
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
               blueprint(SHOP_V2,
                         true,
                         "attempt-v2",
                         slice(ORDERS_V2, 3, 2, Set.of()),
                         slice(BILLING, 5, 2, Set.of(ORDERS_V2))));
        h.drain();
        var manager = manager();

        beforeTheNextWrite = () -> {
            h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)),
                   blueprint(PAYMENTS, false, "attempt-p", slice(BILLING, 2, 1, Set.of())));
            h.seed(new SliceTargetKey(BILLING.base()),
                   SliceTargetValue.sliceTargetValue(BILLING.version(), 2, 1, blueprintId(PAYMENTS)));
        };
        var started = start(manager, SHOP_V2);

        started.onSuccess(deployment -> Assertions.fail("started: " + deployment))
               .onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(SliceOwnershipConflict.class,
                                                                            conflict -> assertThat(conflict.owners()).isEqualTo(Map.of(BILLING.base(),
                                                                                                                                       blueprintId(PAYMENTS)))));
        assertThat(target(BILLING).map(SliceTargetValue::targetInstances)).as("the payments blueprint's target")
                  .isEqualTo(Option.some(2));
        assertThat(targetOf(ORDERS)).as("nothing of the rollout is written").isEqualTo(Option.some(ORDERS.version()));
    }

    /// A new leader reads a refusal that is closed, while the target names another version of the refused blueprint. Red when: the refused
    /// version takes its slices back.
    @Test
    void newLeader_keepsAClosedRefusal_whenTheTargetNamesAnotherVersionOfTheBlueprint() throws IOException {
        var next = "org.example:payments:1.1.0";

        emptyCluster();
        changeLeader(() -> {
            h.seed(new SliceTargetKey(ORDERS.base()),
                   SliceTargetValue.sliceTargetValue(ORDERS.version(), 3, blueprintId(next)));
            h.seed(new AppBlueprintKey(blueprintId(next)),
                   blueprint(next, false, "attempt-n", slice(ORDERS, 3, 2, Set.of())));
            h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
            h.seed(new DeploymentOutcomeKey(blueprintId(PAYMENTS)),
                   DeploymentOutcomeValue.failed(List.of(BILLING.asString()),
                                                 "blueprint-rejected",
                                                 h.wallMs,
                                                 2L,
                                                 "attempt-p"));
        });
        assertThat(Blueprints.isRefused(h.model(),
                                        blueprintId(next))).as("control: the version the target names")
                  .isFalse();
        assertThat(Blueprints.isRefused(h.model(), blueprintId(PAYMENTS))).isTrue();
    }

    private Deployment startOfTheNextShop() {
        nodesFollowTheirGoals();
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
               blueprint(SHOP_V2, true, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())));
        h.drain();

        return start(SHOP_V2).onFailure(cause -> Assertions.fail(cause.message()))
                    .unwrap();
    }

    /// The delete request, which must be accepted, and what the cluster does about it.
    private void delete(String id) {
        requestDelete(id).onFailure(cause -> Assertions.fail(cause.message()));
        settle();
    }

    private Result<Unit> requestDelete(String id) {
        return service.delete(blueprintId(id))
                      .await();
    }

    /// The removal of the record alone, past the check of the delete request.
    private void removeRecord(String id) {
        h.seedRemove(new AppBlueprintKey(blueprintId(id)));
        settle();
    }

    private void settle() {
        h.advanceBySeconds(30);
        nodesFollowTheirGoals();
    }

    /// Red when: a completed rollout leaves the slice to the version it replaced, so that deleting that version removes the running one.
    @Test
    void rolloutCompleted_thenTheReplacedVersionIsDeleted_theRunningVersionStays() {
        finish(startOfTheNextShop());
        delete(SHOP);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(running(ORDERS_V2)).containsExactlyInAnyOrderElementsOf(CORES);
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// Red when: the version a completed rollout deployed keeps running after its delete.
    @Test
    void rolloutCompleted_thenItsVersionIsDeleted_theSliceIsRemoved() {
        finish(startOfTheNextShop());
        delete(SHOP_V2);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.none());
        assertThat(running(ORDERS_V2)).isEmpty();
    }

    /// Red when: a write of the completion ends the rollout while the target still names the replaced version.
    @Test
    void rolloutCompleted_theOwnerMovesInTheWriteThatEndsTheRollout() {
        var started = startOfTheNextShop();
        var owners = new HashMap<Boolean, List<Option<BlueprintId>>>();

        afterEveryWrite = () -> owners.computeIfAbsent(rolloutActive(started),
                                                       _ -> new ArrayList<>())
                                      .add(ownerOf(ORDERS));
        finish(started);
        assertThat(owners.get(true)).as("while the rollout is active").containsOnly(Option.some(blueprintId(SHOP)));
        assertThat(owners.get(false)).as("once it is not").containsOnly(Option.some(blueprintId(SHOP_V2)));
    }

    /// The leader changes right after the completing write. Red when: the new leader still removes the running version with the replaced one.
    @Test
    void rolloutCompleted_thenTheLeaderChanges_theDeleteOfTheReplacedVersionLeavesTheRunningOne() {
        var started = startOfTheNextShop();

        nodesFollowTheirGoals();
        complete(started);
        changeLeader(() -> {});
        nodesFollowTheirGoals();
        delete(SHOP);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
        assertThat(running(ORDERS_V2)).containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// The next version of the shop no longer declares the billing slice. The rollout does not touch it: it stays with the replaced version
    /// and goes with it. Red when: the completion gives it to a blueprint that does not declare it, or the delete leaves it behind.
    @Test
    void rolloutCompleted_aSliceTheNewVersionDoesNotDeclare_goesWithTheReplacedVersion() {
        LcSupport.publish(h,
                          blueprint(SHOP,
                                    false,
                                    "attempt-1b",
                                    slice(ORDERS, 3, 2, Set.of()),
                                    slice(BILLING, 3, 2, Set.of())));
        finish(startOfTheNextShop());
        assertThat(targetOf(ORDERS)).as("control: the rollout moved the orders")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(ownerOf(BILLING)).as("the owner after the completion").isEqualTo(Option.some(blueprintId(SHOP)));
        delete(SHOP);
        assertThat(targetOf(BILLING)).isEqualTo(Option.none());
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// The target put of 3.0.0 was lost and its best-effort apply ended, so the put is still pending when the rollout of 2.0.0 starts. Red when:
    /// the start forgets the put without telling the operator what was dropped, who published it and what to do, or tells it twice.
    @Test
    void rolloutStarted_overAPendingTargetPut_warnsOnceThatTheVersionIsDropped() throws IOException {
        var started = startOfTheNextShopOverTheLostPutOfV3();

        assertThat(h.warns("rollout-dropped-target")).as("at the start").hasSize(1);
        var warning = h.warns("rollout-dropped-target").getFirst();

        assertThat(warning.subject()).isEqualTo(ORDERS.base().asString());
        assertThat(warning.message()).contains("from " + ORDERS.asString() + " to " + ORDERS_V2.asString(),
                                               "drops " + ORDERS_V3.asString() + " with 3 instances",
                                               "org.example:shop published in version 3.0.0")
                  .endsWith("If version 3.0.0 of org.example:shop is still wanted, publish it again after the rolling update.");
        assertThat(h.effects(ClusterEffect.LogWarning.class)).as("the line in the leader's log")
                  .containsExactly(new ClusterEffect.LogWarning(warning.message()));
        h.loseKinds = Set.of();
        h.advanceBySeconds(180);
        assertThat(targetOf(ORDERS)).as("the dropped put is not sent again").isEqualTo(Option.some(ORDERS_V2.version()));
        finish(started);
        assertThat(rolloutActive(started)).as("control: the rollout is complete").isFalse();
        assertThat(h.warns("rollout-dropped-target")).as("after the completion").hasSize(1);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// The lost put is of the version the rollout then deploys. Red when: the operator is told that the start dropped the version it deploys.
    @Test
    void rolloutStarted_overThePendingPutOfItsOwnVersion_reportsNoDrop() throws IOException {
        loseTheTargetPutOf(SHOP_V2, ORDERS_V2);
        start(SHOP_V2).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(targetOf(ORDERS)).as("control: the rollout deploys the version")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(h.warns("rollout-dropped-target")).isEmpty();
        assertThat(h.effects(ClusterEffect.LogWarning.class)).isEmpty();
    }

    /// The committed target names the version of a newer blueprint while the rollout is active. The target is read before the engine sees the
    /// rollback. Red when: the rollback writes the version from before the rollout into the target the newer blueprint owns.
    @Test
    void rolloutRolledBack_afterAPublishMovedTheSliceOn_theSliceStaysWithTheNewerVersion() throws IOException {
        var started = startOfTheNextShopOverTheLostPutOfV3();

        nodesFollowTheirGoals();
        assertThat(targetOf(ORDERS)).as("control: the rollout moved the slice")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
        h.loseKinds = Set.of();
        h.seed(new SliceTargetKey(ORDERS.base()),
               SliceTargetValue.sliceTargetValue(ORDERS_V3.version(), 3, blueprintId(SHOP_V3)));
        h.drain();
        assertThat(rolloutActive(started)).as("control: the rollout is active").isTrue();
        assertThat(targetOf(ORDERS)).as("control: the publish moved the slice")
                  .isEqualTo(Option.some(ORDERS_V3.version()));
        manager().rollback(started.deploymentId()).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(targetOf(ORDERS)).as("as the rollback committed it").isEqualTo(Option.some(ORDERS_V3.version()));
        h.drain();
        nodesFollowTheirGoals();
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V3.version()));
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V3)));
        assertThat(running(ORDERS)).as("instances of the version from before the rollout").isEmpty();
    }

    /// 3.0.0 is published, its target put is lost and its apply ends at the deadline; then the rollout from 1.0.0 to 2.0.0 starts.
    private Deployment startOfTheNextShopOverTheLostPutOfV3() throws IOException {
        loseTheTargetPutOf(SHOP_V3, ORDERS_V3);

        return startOfTheNextShop();
    }

    /// The shop runs 1.0.0, and the put for the target of the next publish stays pending although the apply of that publish has ended.
    private void loseTheTargetPutOf(String lost, Artifact slice) throws IOException {
        emptyCluster(LcSupport.leader(DeploymentAtomicity.BEST_EFFORT, 0.5d, CORE_1, CORE_2, CORE_3).activate());
        publish(SHOP, ORDERS);
        nodesFollowTheirGoals();
        h.loseKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        publish(lost, slice);
        h.advanceBySeconds(16 * 60);
        assertThat(applyOf(lost)).as("control: the apply of the publish ended").isEqualTo(Option.none());
        assertThat(targetOf(ORDERS)).as("control: the put was lost").isEqualTo(Option.some(ORDERS.version()));
    }

    /// Red when: deleting the version a rollback took back removes the version it went back to.
    @Test
    void rolloutRolledBack_thenItsVersionIsDeleted_thePreviousVersionStays() {
        var started = startOfTheNextShop();

        nodesFollowTheirGoals();
        manager().rollback(started.deploymentId()).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        nodesFollowTheirGoals();
        delete(SHOP_V2);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS.version()));
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
        assertThat(running(ORDERS)).containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// The engine's own guard, for a removal that reached the store. Red when: either version of a rollout that is not finished can be deleted,
    /// although the target names only one of them.
    @Test
    void rolloutActive_theDeleteOfEitherVersionIsRefused() {
        startOfTheNextShop();
        h.clearLog();
        removeRecord(SHOP_V2);
        assertThat(h.warns("blueprint-delete-refused")).as("the new version").hasSize(1);
        removeRecord(SHOP);
        assertThat(h.warns("blueprint-delete-refused")).as("and the old version").hasSize(2);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// 3.0.0 is published for the first time between the read and the write of the start of 2.0.0. A publish writes every target its application
    /// owns again, also that of a slice it does not declare, so the start finds the target of ORDERS changed. Red when: both commit.
    @ParameterizedTest(name = "3.0.0 declares {0}")
    @ValueSource(strings = {"stock", "stock and the orders of the rollout", "stock and other orders"})
    void rolloutStart_whileTheFirstPublishOfAnotherVersionCommits_isRefused(String declared) throws IOException {
        emptyCluster();
        h.seed(new AppBlueprintKey(blueprintId(SHOP)), shop("attempt-s", Set.of()));
        h.seed(new DeploymentOutcomeKey(blueprintId(SHOP)), DeploymentOutcomeValue.succeeded(h.wallMs, 2L, "attempt-s"));
        h.seed(new SliceTargetKey(ORDERS.base()),
               SliceTargetValue.sliceTargetValue(ORDERS.version(), 3, blueprintId(SHOP)));
        h.drain();
        nodesFollowTheirGoals();
        publishArtifact(SHOP_V2, true).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
        var manager = manager();
        var next = switch (declared) {
            case "stock" -> dsl(SHOP_V3, STOCK);
            case "stock and the orders of the rollout" -> dsl(SHOP_V3, ORDERS_V2, STOCK);
            default -> dsl(SHOP_V3, ORDERS_V3, STOCK);
        };

        beforeTheNextWrite = () -> service.publish(next)
                                          .await()
                                          .onFailure(cause -> Assertions.fail(cause.message()));
        var started = startWithoutDraining(manager, SHOP_V2);

        assertThat(applyOf(SHOP_V3).isPresent()).as("control: the publish was accepted").isTrue();
        assertRefusedForTheApplyOf(SHOP_V3, started);
    }

    /// STOCK has no target, so the open apply of the shop is due for its batch again. Red when: that batch puts the replaced version of ORDERS
    /// back over the target of the rollout, or leaves STOCK out.
    @Test
    void rolloutActive_theOpenApplyOfTheReplacedVersion_leavesTheTargetOfTheRollout() throws IOException {
        var rollout = startOfTheNextShopWhileStockIsNotDeployed();

        h.seedRemove(new SliceTargetKey(STOCK.base()));
        h.advanceBySeconds(300);
        assertThat(rolloutActive(rollout)).as("control: the rollout is active").isTrue();
        assertThat(targetOf(ORDERS)).as("the rollout's target").isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(ownerOf(STOCK)).as("the slice without a target").isEqualTo(Option.some(blueprintId(SHOP)));
    }

    /// No node reports STOCK, so the apply of the shop is open. Red when: a rollout that replaces the shop starts, so that the open apply can put
    /// the replaced version back once the rollout completes.
    @Test
    void rolloutStart_whileTheReplacedVersionHasAnOpenApply_isRefused() throws IOException {
        emptyCluster();
        storeOpen(shopWithStock(), h.wallMs);
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        var before = recordsOf(SHOP);
        var started = start(SHOP_V2);

        assertRefusedForTheApplyOf(SHOP, started);
        assertThat(recordsOf(SHOP)).as("records of the open apply").isEqualTo(before);
    }

    /// Red when: only the apply of the replaced version is looked at, so that of the version rolled out, or of a third one, is overlooked.
    @ParameterizedTest
    @ValueSource(strings = {SHOP_V2, SHOP_V3})
    void rolloutStart_whileAnotherVersionHasAnOpenApply_isRefused(String applying) {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        storeOpen(blueprint(applying, false, "attempt-open", slice(ORDERS_V2, 3, 2, Set.of())), h.wallMs);
        assertRefusedForTheApplyOf(applying, startWithoutDraining(manager(), SHOP_V2));
    }

    /// Red when: the answer leaves out the open apply or its opening time, or is not a conflict.
    @Test
    void rolloutStart_overAnOpenApply_theRefusalNamesTheApplyAndWhenItOpened() {
        var refusal = blueprintApplyOpen(blueprintId(SHOP_V2), blueprintId(SHOP), 1_000L);

        assertThat(refusal.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refusal.message()).contains(SHOP_V2, SHOP, "1970-01-01T00:00:01Z");
    }

    /// The apply commits after the start read the committed state and before it writes. Red when: both commit.
    @Test
    void applyOpened_betweenTheReadAndTheWriteOfAStart_theStartIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        assertThat(applyOf(SHOP)).as("control: no apply is open before").isEqualTo(Option.none());
        var manager = manager();

        beforeTheNextWrite = () -> publishWithoutDraining(SHOP, ORDERS);
        var started = startWithoutDraining(manager, SHOP_V2);

        assertThat(applyOf(SHOP).isPresent()).as("control: the apply opened").isTrue();
        assertRefusedForTheApplyOf(SHOP, started);
    }

    /// As above, for the other publishes of a version the start can see. Red when: the start witnesses only the version it replaces, or
    /// nothing of a publish from an artifact.
    @ParameterizedTest
    @ValueSource(strings = {SHOP, SHOP_V2, SHOP_V3})
    void applyOpenedFromAnArtifact_betweenTheReadAndTheWriteOfAStart_theStartIsRefused(String published) {
        nodesFollowTheirGoals();
        register(SHOP_V2);
        register(SHOP_V3);
        var manager = manager();

        beforeTheNextWrite = () -> publishArtifact(published, false).onFailure(cause -> Assertions.fail(cause.message()));
        var started = startWithoutDraining(manager, SHOP_V2);

        assertThat(applyOf(published).isPresent()).as("control: the apply opened").isTrue();
        assertRefusedForTheApplyOf(published, started);
    }

    /// The first publish of a version commits after the start read the committed versions, so the start knows none of its keys. Red when: both
    /// commit, so that the slice has a running rollout and an open apply.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstPublishOfAVersion_betweenTheReadAndTheWriteOfAStart_theStartIsRefused(boolean fromArtifact) {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        assertThat(recordsOf(SHOP_V3)).as("control: the version is unknown before").containsOnly(Option.none());
        var manager = manager();

        beforeTheNextWrite = () -> publishAny(SHOP_V3, ORDERS_V3, fromArtifact).onFailure(cause -> Assertions.fail(cause.message()));
        var started = startWithoutDraining(manager, SHOP_V2);

        assertThat(applyOf(SHOP_V3).isPresent()).as("control: the apply opened").isTrue();
        assertRefusedForTheApplyOf(SHOP_V3, started);
    }

    /// An apply is open by three records together. The last of them commits after the start read the others, as the apply record does when
    /// the publisher writes it again. Red when: the start does not witness this record.
    @ParameterizedTest
    @ValueSource(strings = {"blueprint", "apply", "outcome"})
    void lastRecordOfAnApply_betweenTheReadAndTheWriteOfAStart_theStartIsRefused(String last) {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        var id = blueprintId(SHOP_V3);
        var slice = slice(ORDERS_V3, 3, 2, Set.of());

        storeOpen(blueprint(SHOP_V3, false, "attempt-v3", slice), h.wallMs);
        var open = recordsOf(SHOP_V3);

        switch (last) {
            case "blueprint" -> h.seed(new AppBlueprintKey(id), blueprint(SHOP_V3, true, "attempt-v3", slice));
            case "apply" -> h.seedRemove(new DeploymentApplyKey(id));
            default -> h.seed(new DeploymentOutcomeKey(id), DeploymentOutcomeValue.succeeded(h.wallMs, 1L, "attempt-v3"));
        }

        var manager = manager();

        beforeTheNextWrite = () -> storeOpen(blueprint(SHOP_V3, false, "attempt-v3", slice), h.wallMs);
        var started = startWithoutDraining(manager, SHOP_V2);

        assertThat(recordsOf(SHOP_V3)).as("control: the apply opened").isEqualTo(open);
        assertRefusedForTheApplyOf(SHOP_V3, started);
    }

    /// The rollout commits after the publish read the committed state and before it writes. Red when: both commit.
    @Test
    void rolloutStarted_betweenTheReadAndTheWriteOfAPublish_thePublishIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        var manager = manager();
        var started = new ArrayList<Deployment>();

        beforeTheNextWrite = () -> startWithoutDraining(manager, SHOP_V2).onSuccess(started::add);
        var before = recordsOf(SHOP);
        var published = publishText(SHOP, ORDERS);

        assertThat(started).as("control: the rollout started").hasSize(1);
        assertRefusedAndUnchanged(published, SHOP, before);
    }

    /// Red when: the replaced version, published again as text during the rollout, opens an apply.
    @Test
    void rolloutActive_thePublishOfTheReplacedVersion_isRefused() {
        startOfTheNextShop();
        assertRefusedAndUnchanged(SHOP, () -> publishText(SHOP, ORDERS));
    }

    /// Red when: the replaced version, deployed again from its artifact during the rollout, opens an apply.
    @Test
    void rolloutActive_theRepublishOfTheReplacedVersionFromItsArtifact_isRefused() {
        startOfTheNextShop();
        assertRefusedAndUnchanged(SHOP, () -> publishArtifact(SHOP, false));
    }

    /// Red when: the version being rolled out, published during its own rollout, opens an apply beside it.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rolloutActive_thePublishOfTheVersionRolledOut_isRefused(boolean fromArtifact) {
        var rollout = startOfTheNextShop();

        assertRefusedAndUnchanged(SHOP_V2, () -> publishAny(SHOP_V2, ORDERS_V2, fromArtifact));
        assertThat(rolloutActive(rollout)).as("control: the rollout is active").isTrue();
    }

    /// Red when: a third version of the blueprint opens an apply during the rollout and moves the slice under it.
    @Test
    void rolloutActive_thePublishOfAnotherVersion_isRefused() {
        startOfTheNextShop();
        assertRefusedAndUnchanged(SHOP_V3, () -> publishText(SHOP_V3, ORDERS_V3));
        h.drain();
        assertThat(targetOf(ORDERS)).as("the rollout's target").isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// The replaced version still owns the target, so registering the same content again is answered without a write. Red when: it replaces the
    /// record that the rollback runs from.
    @Test
    void rolloutActive_theRegisterOnlyPublishOfTheReplacedVersion_writesNothing() {
        var rollout = startOfTheNextShop();
        var before = Map.copyOf(h.store.snapshot());

        publishArtifact(SHOP, true).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(h.store.snapshot()).isEqualTo(before);
        assertThat(rolloutActive(rollout)).as("control: the rollout is active").isTrue();
    }

    /// Red when: the version being rolled out is registered again during the rollout. The registration opens no apply, but it replaces the
    /// record that the rollout runs from.
    @Test
    void rolloutActive_theRegisterOnlyPublishOfTheNewVersion_isRefused() {
        var rollout = startOfTheNextShop();
        var before = recordsOf(SHOP_V2);
        var published = publishArtifact(SHOP_V2, true);

        assertRefusedAndUnchanged(published, SHOP_V2, before);
        published.onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(BlueprintInRollout.class,
                                                                              refusal -> assertThat(refusal.deploymentId()).isEqualTo(rollout.deploymentId())));
        assertThat(rolloutActive(rollout)).as("control: the rollout is active").isTrue();
    }

    /// The leader changes after the publish read the committed state and before it writes. Red when: the publish opens an apply under the new
    /// leader, which knows the rollout only from the store.
    @Test
    void rolloutActive_aPublishThatCommitsUnderANewLeader_isRefused() {
        var rollout = startOfTheNextShop();

        beforeTheNextWrite = () -> changeLeader(() -> {});
        assertRefusedAndUnchanged(SHOP, () -> publishText(SHOP, ORDERS));
        assertThat(rolloutActive(rollout)).as("control: the rollout is active").isTrue();
    }

    /// Red when: a publish that deploys nothing leaves an apply record, which nothing ever closes.
    @Test
    void registerOnlyPublish_opensNoApply() {
        nodesFollowTheirGoals();
        register(SHOP_V2);
        assertThat(storedSlices(SHOP_V2)).as("control: the version is registered").containsExactly(ORDERS_V2);
        assertThat(applyOf(SHOP_V2)).isEqualTo(Option.none());
    }

    /// Red when: a publish that deploys nothing records that its attempt started, which nothing ever ends.
    @Test
    void registerOnlyPublish_leavesNoOutcomeInProgress() {
        nodesFollowTheirGoals();
        register(SHOP_V2);
        h.advanceBySeconds(16 * 60);
        assertThat(storedSlices(SHOP_V2)).as("control: the version is registered").containsExactly(ORDERS_V2);
        assertThat(outcomeOf(SHOP_V2)).isEqualTo(Option.none());
    }

    /// The version was deployed, its apply ended, and the next version took its slice. Red when: the outcome of that deployment is shown for the registration, or is replaced by one
    /// that nothing ends.
    @Test
    void registerOnlyPublish_overAnEndedDeployment_removesItsOutcome() {
        nodesFollowTheirGoals();
        assertThat(outcomeOf(SHOP).map(DeploymentOutcomeValue::status)).as("control: the apply ended")
                  .isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
        publish(SHOP_V2, ORDERS_V2);
        assertThat(ownerOf(ORDERS)).as("control: 1.0.0 owns no target").isEqualTo(Option.some(blueprintId(SHOP_V2)));
        assertThat(outcomeOf(SHOP).isPresent()).as("control: its outcome is stored").isTrue();
        publishArtifact(SHOP, true).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(outcomeOf(SHOP)).isEqualTo(Option.none());
    }

    /// Red when: the publish that registered 2.0.0 blocks the rollout from 2.0.0 to 3.0.0, or takes the slice back at the apply deadline.
    @Test
    void rolloutOfARegisteredVersion_thenTheNextRollout_isAllowedAndItsTargetStays() {
        nodesFollowTheirGoals();
        register(SHOP_V2);
        finish(startAccepted(SHOP_V2));
        register(SHOP_V3);
        finish(startAccepted(SHOP_V3));
        h.advanceBySeconds(16 * 60);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V3.version()));
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V3)));
    }

    /// Red when: a permanent failure of a slice after the rollout of a registered version restores the version from before the rollout.
    @Test
    void rolloutOfARegisteredVersion_thenAPermanentFailure_restoresNothing() {
        nodesFollowTheirGoals();
        register(SHOP_V2);
        assertAPermanentFailureAfterTheRolloutRestoresNothing();
    }

    /// A cluster can hold the apply record of a registered version, written by an earlier publish. Red when: a permanent failure after the
    /// rollout of that version rolls the record back.
    @Test
    void rolloutOfARegisteredVersionWithAnApplyRecord_thenAPermanentFailure_restoresNothing() {
        nodesFollowTheirGoals();
        registerWithAnApplyRecord();
        assertAPermanentFailureAfterTheRolloutRestoresNothing();
    }

    /// The apply record is older than the apply limit when the rollout starts, and the rollout makes its version a deployed one. Red when: the
    /// record blocks every later rollout, or its deadline takes the slice from the version that was rolled out.
    @Test
    void rolloutOfARegisteredVersionWithAnApplyRecord_thenTheNextRollout_isAllowed() {
        nodesFollowTheirGoals();
        registerWithAnApplyRecord();
        h.advanceBySeconds(16 * 60);
        assertThat(applyOf(SHOP_V2).isPresent()).as("control: the record is there when the rollout starts").isTrue();
        finish(startAccepted(SHOP_V2));
        h.advanceBySeconds(16 * 60);
        assertThat(targetOf(ORDERS)).as("the rolled-out version").isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP_V2)));
        register(SHOP_V3);
        assertThat(rolloutActive(startAccepted(SHOP_V3))).isTrue();
    }

    /// 1.0.0 is registered, then deployed, and ORDERS never starts. Red when: the target of ORDERS stays with a version that is only registered.
    @Test
    void registeredVersion_whoseDeploymentIsRolledBack_keepsNoTarget() throws IOException {
        emptyCluster();
        register(SHOP);
        publish(SHOP, ORDERS);
        assertThat(ownerOf(ORDERS)).as("control: the publish deploys").isEqualTo(Option.some(blueprintId(SHOP)));
        h.advanceBySeconds(16 * 60);
        assertThat(outcomeOf(SHOP).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.ROLLED_BACK));
        assertThat(h.store.getTyped(new AppBlueprintKey(blueprintId(SHOP)),
                                    AppBlueprintValue.class)
                          .map(AppBlueprintValue::registerOnly)).as("the registered version is restored")
                  .isEqualTo(Option.some(true));
        assertThat(target(ORDERS)).as("target of ORDERS").isEqualTo(Option.none());
    }

    /// The write of 3.0.0 is in flight while 1.0.0 deploys, and commits between the read and the write of the start of 2.1.0, which adds STOCK.
    /// 3.0.0 was read before its application owned a target, so the two share none. Red when: 3.0.0, which the rollout overtook, takes the
    /// target of a slice that is in the rolling update, or its deadline removes it.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishInFlight_whileARolloutOfAnotherVersionStarts_itsDeadlineRemovesNoTargetOfTheRollout(boolean publishStampedLast) throws IOException {
        var started = startOfShopWithStockBesideThePublishOfV3(publishStampedLast);

        h.drain();
        h.advanceBySeconds(60);
        assertThat(target(STOCK).isPresent()).as("control: STOCK has a target").isTrue();
        h.advanceBySeconds(5 * 60);
        assertThat(applyOf(SHOP_V3).isPresent()).as("control: the apply of 3.0.0 is open").isTrue();
        assertThat(targetOf(STOCK)).as("after the bound of the re-send").isEqualTo(Option.some(STOCK_V2.version()));
        h.advanceBySeconds(16 * 60);
        var state = "target of STOCK, 3.0.0 is " + outcomeOf(SHOP_V3).map(DeploymentOutcomeValue::status);

        assertThat(rolloutActive(started)).as("control: the rollout is active").isTrue();
        assertThat(targetOf(STOCK)).as(state).isEqualTo(Option.some(STOCK_V2.version()));
        assertThat(ownerOf(STOCK)).as(state).isEqualTo(Option.some(blueprintId(SHOP_WITH_STOCK)));
        assertThat(storedSlices(SHOP_WITH_STOCK)).containsExactly(ORDERS_V2, STOCK_V2);
    }

    /// As above with the earlier publish stamp on 3.0.0, but the rollout of 2.1.0 completes before 3.0.0, whose slice no node loads, reaches its
    /// deadline. Red when: the completed version does not own both slices afterwards, or its row still says only registered.
    @Test
    void publishInFlight_whileARolloutOfAnotherVersionStarts_failsAfterTheCompletion_theRolledOutVersionKeepsBothSlices() throws IOException {
        var started = startOfShopWithStockBesideThePublishOfV3(false);

        h.drain();
        loaded = List.of(ORDERS, ORDERS_V2, STOCK_V2);
        finish(started);
        h.advanceBySeconds(16 * 60);
        nodesFollowTheirGoals();
        var state = "3.0.0 is " + outcomeOf(SHOP_V3) + ", ORDERS " + target(ORDERS) + ", STOCK " + target(STOCK);

        assertThat(applyOf(SHOP_V3)).as("control: the publish ended, " + state).isEqualTo(Option.none());
        assertThat(ownerOf(ORDERS)).as(state).isEqualTo(Option.some(blueprintId(SHOP_WITH_STOCK)));
        assertThat(ownerOf(STOCK)).as(state).isEqualTo(Option.some(blueprintId(SHOP_WITH_STOCK)));
        assertThat(targetOf(STOCK)).as(state).isEqualTo(Option.some(STOCK_V2.version()));
        assertThat(h.store.getTyped(new AppBlueprintKey(blueprintId(SHOP_WITH_STOCK)),
                                    AppBlueprintValue.class)
                          .map(AppBlueprintValue::registerOnly)).as(state)
                  .isEqualTo(Option.some(false));
    }

    /// `publishStampedLast`: 2.1.0 is registered before 3.0.0 is published, so 3.0.0 carries the later publish stamp.
    private Deployment startOfShopWithStockBesideThePublishOfV3(boolean publishStampedLast) throws IOException {
        emptyCluster();
        if (publishStampedLast) {
            register(SHOP_WITH_STOCK);
        }

        var write = Promise.<Runnable> promise();

        nextWriteInFlight = Option.some(write);
        var published = service.publish(dsl(SHOP_V3, STOCK));
        var commit = write.await(timeSpan(10).seconds()).unwrap();

        publish(SHOP, ORDERS);
        nodesFollowTheirGoals();
        if (!publishStampedLast) {
            register(SHOP_WITH_STOCK);
        }

        var manager = manager();

        beforeTheNextWrite = commit;
        var started = startWithoutDraining(manager, SHOP_WITH_STOCK).onFailure(cause -> Assertions.fail("start: " + cause.message()))
                                          .unwrap();

        published.await().onFailure(cause -> Assertions.fail("publish: " + cause.message()));
        assertThat(applyOf(SHOP_V3).isPresent()).as("control: the publish was accepted").isTrue();

        return started;
    }

    private void registerWithAnApplyRecord() {
        LcSupport.publish(h,
                          blueprint(SHOP_V2, true, "attempt-v2", slice(ORDERS_V2, 3, 2, Set.of())),
                          Option.some(shop("attempt-1", Set.of())));
    }

    private void assertAPermanentFailureAfterTheRolloutRestoresNothing() {
        finish(startAccepted(SHOP_V2));
        LcSupport.node(h, goalHolderOf(ORDERS_V2), 11).fails(ORDERS_V2, true);
        h.drain();
        h.advanceBySeconds(60);
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("rollbacks").isEmpty();
        assertThat(storedSlices(SHOP_V2)).as("the running version is still stored").containsExactly(ORDERS_V2);
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// Red when: a publish that deploys nothing replaces or removes the record of an apply that is still open.
    @Test
    void registerOnlyPublish_overAnOpenApplyOfTheSameVersion_isRefused() {
        assertThat(outcomeOf(SHOP).map(DeploymentOutcomeValue::status)).as("control: the apply is open")
                  .isEqualTo(Option.some(DeploymentOutcomeStatus.IN_PROGRESS));
        assertThat(applyOf(SHOP).isPresent()).as("control: its record").isTrue();
        var before = recordsOf(SHOP);
        var openedAt = applyOf(SHOP).map(DeploymentApplyValue::openedAt).unwrap();
        var published = publishArtifact(SHOP, true);

        assertRefusedAndUnchanged(published, SHOP, before);
        published.onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(BlueprintRegistrationInApply.class,
                                                                              refusal -> {
                                                                                  assertThat(refusal.blueprint()).isEqualTo(blueprintId(SHOP));
                                                                                  assertThat(refusal.openedAt()).isEqualTo(openedAt);
                                                                                  assertThat(refusal.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
                                                                              }));
    }

    /// Red when: a publish that deploys is refused over the open apply of the same version, as a register-only one is.
    @Test
    void deployingPublish_overAnOpenApplyOfTheSameVersion_opensTheNextApply() {
        var first = applyOf(SHOP).map(DeploymentApplyValue::attemptId).unwrap();

        publishArtifact(SHOP, false).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(applyOf(SHOP).map(DeploymentApplyValue::attemptId).unwrap()).isNotEqualTo(first);
    }

    /// Red when: an open apply also blocks the registration of another version of its blueprint, or that registration touches the apply.
    @Test
    void registerOnlyPublish_besideAnOpenApplyOfAnotherVersion_isAccepted() {
        assertThat(applyOf(SHOP).isPresent()).as("control: the apply is open").isTrue();
        var before = recordsOf(SHOP);

        publishArtifact(SHOP_V2, true).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(recordsOf(SHOP)).as("records of the open apply").isEqualTo(before);
        assertThat(applyOf(SHOP_V2)).isEqualTo(Option.none());
    }

    /// The apply opens after the register-only publish read the committed state and before it writes. Red when: both commit.
    @Test
    void applyOpened_betweenTheReadAndTheWriteOfARegisterOnlyPublish_thePublishIsRefused() {
        nodesFollowTheirGoals();
        assertThat(applyOf(SHOP_V2)).as("control: no apply is open before").isEqualTo(Option.none());
        var opened = new ArrayList<Option<AetherValue>>();

        beforeTheNextWrite = () -> {
            publishWithoutDraining(SHOP_V2, ORDERS_V2);
            opened.addAll(recordsOf(SHOP_V2));
        };
        var published = publishArtifact(SHOP_V2, true);

        assertThat(opened).as("control: the apply opened").hasSize(3).doesNotContain(Option.none());
        assertRefusedAndUnchanged(published, SHOP_V2, opened);
    }

    /// A rolling update to the version starts and completes after its registration read that it owns no target and before it writes. Red when: the
    /// registration is stored over the version that runs.
    @Test
    void rolloutCompleted_betweenTheReadAndTheWriteOfARegisterOnlyPublish_thePublishIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        assertThat(ownerOf(ORDERS)).as("control: the version owns no target before")
                  .isEqualTo(Option.some(blueprintId(SHOP)));
        var stored = new ArrayList<Option<AetherValue>>();

        beforeTheNextWrite = () -> {
            finish(start(SHOP_V2).onFailure(cause -> Assertions.fail(cause.message())).unwrap());
            stored.addAll(recordsOf(SHOP_V2));
        };
        var published = publishArtifact(SHOP_V2, true);

        assertThat(ownerOf(ORDERS)).as("control: the version owns the target")
                  .isEqualTo(Option.some(blueprintId(SHOP_V2)));
        published.onFailure(cause -> assertThat(cause).isInstanceOf(BlueprintRegistrationWhileRunning.class));
        assertRefusedAndUnchanged(published, SHOP_V2, stored);
    }

    /// Another blueprint takes a slice the publish declares and writes no target for, after the publish read it. Red when: the publish is
    /// stored over the other blueprint's target.
    @Test
    void sliceTaken_betweenTheReadAndTheWriteOfAPublish_thePublishIsRefused() {
        nodesFollowTheirGoals();
        assertThat(targetOf(STOCK)).as("control: the slice has no target before").isEqualTo(Option.none());
        beforeTheNextWrite = () -> h.seed(new SliceTargetKey(STOCK.base()),
                                          SliceTargetValue.sliceTargetValue(STOCK.version(), 2, 1, blueprintId(PAYMENTS)));
        var before = recordsOf(SHOP);
        var published = publishText(SHOP, STOCK);

        published.onFailure(cause -> assertThat(cause).isInstanceOf(SliceOwnershipConflict.class));
        assertRefusedAndUnchanged(published, SHOP, before);
    }

    /// Red when: the record of an apply that has ended outlives a register-only publish of the same version, or blocks it.
    @Test
    void registerOnlyPublish_overAClosedApply_removesItsRecord() {
        nodesFollowTheirGoals();
        var ended = outcomeOf(SHOP).unwrap();

        assertThat(ended.status()).as("control: the apply ended").isEqualTo(DeploymentOutcomeStatus.SUCCEEDED);
        publish(SHOP_V2, ORDERS_V2);
        assertThat(ownerOf(ORDERS)).as("control: 1.0.0 owns no target").isEqualTo(Option.some(blueprintId(SHOP_V2)));
        h.seed(new DeploymentApplyKey(blueprintId(SHOP)),
               new DeploymentApplyValue(ended.attemptId(), Option.none(), h.wallMs));
        publishArtifact(SHOP, true).onFailure(cause -> Assertions.fail(cause.message()));
        assertThat(applyOf(SHOP)).isEqualTo(Option.none());
    }

    /// The record of a publish is gone after its write, and a newer publish commits before the first one answers. Red when: the first one writes
    /// again and replaces the record of the newer attempt.
    @Test
    void applyRecordGone_afterANewerPublish_theNewerRecordStays() {
        nodesFollowTheirGoals();
        var newer = shop("attempt-newer", Set.of());
        var writes = new ArrayList<String>();

        afterEveryWrite = () -> {
            writes.add(applyOf(SHOP).map(DeploymentApplyValue::attemptId).or("none"));
            h.seedRemove(new DeploymentApplyKey(blueprintId(SHOP)));
            storeOpen(newer, h.wallMs);
        };
        publishWithoutDraining(SHOP, ORDERS);
        assertThat(writes).as("control: the publish wrote once, and its own record")
                  .hasSize(1)
                  .doesNotContain("none",
                                  newer.attemptId());
        assertThat(applyOf(SHOP).map(DeploymentApplyValue::attemptId)).isEqualTo(Option.some(newer.attemptId()));
    }

    /// Red when: a record that an older attempt left behind blocks the rollout for good.
    @Test
    void rolloutStart_overAnApplyRecordOfAnOlderAttempt_isAllowed() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        h.seed(new DeploymentApplyKey(blueprintId(SHOP)),
               new DeploymentApplyValue("attempt-older", Option.none(), h.wallMs));
        assertThat(rolloutActive(startAccepted(SHOP_V2))).isTrue();
    }

    /// Red when: a rollout can complete before the apply of the replaced version passes its deadline, whose rollback then takes the slice back.
    @Test
    void openApplyPastItsDeadline_restoresThePreviousBlueprint_andNoRolloutStartedMeanwhile() throws IOException {
        assertTheRollbackRestoresThePrevious(() -> h.advanceBySeconds(16 * 60));
    }

    /// Red when: a rollout can complete before a slice of the replaced version fails, whose rollback then takes the slice back.
    @Test
    void openApplyThatFails_restoresThePreviousBlueprint_andNoRolloutStartedMeanwhile() throws IOException {
        assertTheRollbackRestoresThePrevious(() -> {
            LcSupport.node(h, goalHolderOf(STOCK), 11).fails(STOCK, true);
            h.drain();
            h.advanceBySeconds(60);
        });
    }

    /// The shop runs ORDERS, then is published again with STOCK, which no node reports. A rollout that is accepted runs to its end, so the
    /// assertions on the rollback show what it does to a completed rollout.
    private void assertTheRollbackRestoresThePrevious(Runnable endOfTheApply) throws IOException {
        var previous = shop("attempt-1", Set.of());

        emptyCluster();
        LcSupport.publish(h, previous);
        nodesFollowTheirGoals();
        LcSupport.publish(h,
                          blueprint(SHOP,
                                    false,
                                    "attempt-2",
                                    slice(ORDERS, 3, 2, Set.of()),
                                    slice(STOCK, 3, 2, Set.of())),
                          Option.some(previous));
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        assertThat(applyOf(SHOP).map(DeploymentApplyValue::attemptId)).as("control: the apply is open")
                  .isEqualTo(Option.some("attempt-2"));
        var started = start(SHOP_V2);

        started.onSuccess(this::finish);
        endOfTheApply.run();
        assertThat(outcomeOf(SHOP).map(DeploymentOutcomeValue::status)).as("outcome of the apply")
                  .isEqualTo(Option.some(DeploymentOutcomeStatus.ROLLED_BACK));
        assertThat(storedSlices(SHOP)).as("slices of the restored blueprint").containsExactly(ORDERS);
        assertThat(target(STOCK)).as("target of the slice the apply added").isEqualTo(Option.none());
        assertThat(targetOf(ORDERS)).as("target of the slice both declare").isEqualTo(Option.some(ORDERS.version()));
        started.onSuccess(rollout -> Assertions.fail("a rollout completed over the open apply, then the rollback took its slice back: " + rollout));
    }

    private void register(String id) {
        publishArtifact(id, true).onFailure(cause -> Assertions.fail(cause.message()));
        h.drain();
    }

    private Deployment startAccepted(String id) {
        return start(id).onFailure(cause -> Assertions.fail(cause.message()))
                    .unwrap();
    }

    private Result<?> publishText(String id, Artifact slice) {
        return service.publish(dsl(id, slice))
                      .await();
    }

    private Result<?> publishArtifact(String id, boolean registerOnly) {
        return service.publishFromArtifact(id, registerOnly)
                      .await();
    }

    private Result<?> publishAny(String id, Artifact slice, boolean fromArtifact) {
        return fromArtifact
               ? publishArtifact(id, false)
               : publishText(id, slice);
    }

    private Option<DeploymentApplyValue> applyOf(String id) {
        return h.store.getTyped(new DeploymentApplyKey(blueprintId(id)), DeploymentApplyValue.class);
    }

    /// The blueprint, its apply record and its outcome, as committed.
    private List<Option<AetherValue>> recordsOf(String id) {
        return List.of(h.store.get(new AppBlueprintKey(blueprintId(id))),
                       h.store.get(new DeploymentApplyKey(blueprintId(id))),
                       h.store.get(new DeploymentOutcomeKey(blueprintId(id))));
    }

    private void assertRefusedAndUnchanged(String id, Supplier<Result<?>> publish) {
        var before = recordsOf(id);

        assertRefusedAndUnchanged(publish.get(), id, before);
    }

    private void assertRefusedAndUnchanged(Result<?> published, String id, List<Option<AetherValue>> before) {
        published.onSuccess(_ -> Assertions.fail("accepted: " + id));
        assertThat(recordsOf(id)).as("records of " + id).isEqualTo(before);
    }

    private void assertRefusedForTheApplyOf(String applying, Result<Deployment> started) {
        var openedAt = applyOf(applying).map(DeploymentApplyValue::openedAt).unwrap();

        started.onSuccess(rollout -> Assertions.fail("started: " + rollout))
               .onFailure(cause -> assertThat(cause).isEqualTo(blueprintApplyOpen(blueprintId(SHOP_V2),
                                                                                  blueprintId(applying),
                                                                                  openedAt)));
        assertNoRolloutOfTheNextShop();
    }

    private void assertNoRolloutOfTheNextShop() {
        assertThat(targetOf(ORDERS)).as("target of the slice").isNotEqualTo(Option.some(ORDERS_V2.version()));
        h.store.forEach(DeploymentKey.class,
                        DeploymentValue.class,
                        (key, _) -> Assertions.fail("a rollout is recorded: " + key));
    }

    /// No node reports STOCK, so the apply of the shop stays open. A start over it is refused now, but a store can hold both from an earlier
    /// version: the store alone lacks the apply record while the rollout of ORDERS starts, the engine never sees that. The outcome record is
    /// left alone: the store refuses a second write of the same outcome version.
    private Deployment startOfTheNextShopWhileStockIsNotDeployed() throws IOException {
        emptyCluster();
        storeOpen(shopWithStock(), h.wallMs);
        h.drain();
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        var key = new DeploymentApplyKey(blueprintId(SHOP));
        var open = applyOf(SHOP).unwrap();

        h.notifying = false;
        h.seedRemove(key);
        h.notifying = true;
        var started = startWithoutDraining(manager(), SHOP_V2);

        h.seedQuietly(key, open);
        h.drain();

        return started.onFailure(cause -> Assertions.fail(cause.message()))
                      .unwrap();
    }

    private NodeId goalHolderOf(Artifact artifact) {
        return CORES.stream()
                    .filter(core -> h.store.get(new SliceDesiredKey(core, artifact))
                                           .isPresent())
                    .findFirst()
                    .orElseThrow();
    }

    /// Red when: a delete request during a rollout commits the removal of the replaced or of the new version.
    @Test
    void rolloutActive_theDeleteRequestOfEitherVersionIsRefused() {
        var started = startOfTheNextShop();

        assertInRollout(requestDelete(SHOP), SHOP, started);
        assertInRollout(requestDelete(SHOP_V2), SHOP_V2, started);
        var promoted = manager().promote(started.deploymentId())
                              .onFailure(cause -> Assertions.fail(cause.message()))
                              .unwrap();

        assertInRollout(requestDelete(SHOP), SHOP, promoted);
        assertInRollout(requestDelete(SHOP_V2), SHOP_V2, promoted);
        settle();
        assertThat(running(ORDERS_V2)).as("control: the rollout goes on").containsExactlyInAnyOrderElementsOf(CORES);
    }

    /// 3.0.0 is registered and shares no slice with the rollout. Red when: only the two versions of the rollout are protected.
    @Test
    void rolloutActive_theDeleteRequestOfAnotherVersionIsRefused() {
        registerAVersionWithOtherSlices();
        var started = startOfTheNextShop();

        assertInRollout(requestDelete(SHOP_V3), SHOP_V3, started);
    }

    /// Red when: the delete watches only the slices of its own version.
    @Test
    void rolloutStarted_betweenTheReadAndTheWriteOfADelete_theDeleteOfAnotherVersionIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        registerAVersionWithOtherSlices();
        assertRefusedByTheStartBeforeItsWrite(SHOP_V3,
                                              () -> {});
    }

    /// Red when: the refusal does not tell the operator which rollout holds the blueprint and how to end it.
    @Test
    void rolloutActive_theRefusalNamesTheRolloutAndTheWaysOut() {
        var started = startOfTheNextShop();
        var refusal = blueprintInRollout(blueprintId(SHOP),
                                         "deleted",
                                         started.deploymentId(),
                                         SHOP_V2,
                                         started.state().name());

        assertThat(refusal.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refusal.message()).contains(SHOP,
                                               started.deploymentId(),
                                               SHOP_V2,
                                               started.state().name(),
                                               "Complete",
                                               "roll it back");
        assertInRollout(requestDelete(SHOP), SHOP, started);
    }

    /// The rollout starts after the delete read the committed state and before it writes. Red when: both commit.
    @Test
    void rolloutStarted_betweenTheReadAndTheWriteOfADelete_theDeleteOfTheReplacedVersionIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        assertRefusedByTheStartBeforeItsWrite(SHOP,
                                              () -> {});
    }

    @Test
    void rolloutStarted_betweenTheReadAndTheWriteOfADelete_theDeleteOfTheNewVersionIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        assertRefusedByTheStartBeforeItsWrite(SHOP_V2,
                                              () -> {});
    }

    /// The shop, published again without the orders slice, still owns its target. Red when: the delete watches only the declared slices.
    @Test
    void rolloutStarted_ofASliceTheReplacedVersionOwnsAndNoLongerDeclares_theDeleteIsRefused() {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        h.seed(new AppBlueprintKey(blueprintId(SHOP)),
               blueprint(SHOP, true, "attempt-2", slice(BILLING, 3, 2, Set.of())));
        assertThat(ownerOf(ORDERS)).as("control: the owner of the slice").isEqualTo(Option.some(blueprintId(SHOP)));
        assertRefusedByTheStartBeforeItsWrite(SHOP,
                                              () -> {});
    }

    /// The delete read a blueprint that declares another slice than the one published again and rolled out. Red when: it removes the blueprint
    /// whatever is committed by then.
    @Test
    void rolloutStarted_ofABlueprintPublishedAgainSinceTheDeleteReadIt_theDeleteIsRefused() {
        registerTheNextShop(slice(BILLING, 3, 2, Set.of()));
        assertRefusedByTheStartBeforeItsWrite(SHOP_V2,
                                              () -> h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)),
                                                           blueprint(SHOP_V2,
                                                                     true,
                                                                     "attempt-v2b",
                                                                     slice(ORDERS_V2, 3, 2, Set.of()))));
    }

    /// The delete commits after the start read the committed state and before it writes. Red when: both commit.
    @Test
    void deleteOfTheNewVersion_betweenTheReadAndTheWriteOfAStart_theStartIsRefused() {
        assertStartRefusedByTheDeleteBeforeItsWrite(SHOP_V2);
    }

    @Test
    void deleteOfTheReplacedVersion_betweenTheReadAndTheWriteOfAStart_theStartIsRefused() {
        assertStartRefusedByTheDeleteBeforeItsWrite(SHOP);
    }

    /// Red when: a rollout blocks the delete of a blueprint that has no part in it.
    @Test
    void rolloutActive_theDeleteRequestOfABlueprintThatOnlyDeclaresTheSlice_isAccepted() {
        h.seed(new AppBlueprintKey(blueprintId(PAYMENTS)), payments("attempt-p"));
        h.drain();
        var started = startOfTheNextShop();

        delete(PAYMENTS);
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(PAYMENTS)))).isEqualTo(Option.none());
        assertThat(rolloutActive(started)).as("control: the rollout is active").isTrue();
    }

    /// Red when: the delete of a blueprint that is not there fails, or touches the rollout.
    @Test
    void rolloutActive_theDeleteOfAnAbsentBlueprintSucceeds() {
        var started = startOfTheNextShop();

        delete("org.example:shop:9.0.0");
        assertThat(rolloutActive(started)).isTrue();
        assertThat(targetOf(ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// Red when: a delete that no leader can authorize answers success, or removes the blueprint.
    @Test
    void noCommittedLeader_theDeleteIsUnavailableAndDeletesNothing() {
        h = FsmHarness.harness();
        service = BlueprintService.blueprintService(cluster,
                                                    h.store,
                                                    _ -> Causes.cause("no artifacts").promise(),
                                                    true);
        h.seed(new AppBlueprintKey(blueprintId(SHOP)), shop("attempt-1", Set.of()));
        requestDelete(SHOP).onSuccess(_ -> Assertions.fail("deleted without a leader"))
                     .onFailure(cause -> assertThat(cause).isEqualTo(NoCommittedLeader.INSTANCE));
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(SHOP)))).isNotEqualTo(Option.none());
    }

    private void registerAVersionWithOtherSlices() {
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V3)),
               blueprint(SHOP_V3, true, "attempt-v3", slice(BILLING, 3, 2, Set.of())));
        h.drain();
    }

    private void registerTheNextShop(ResolvedSlice slice) {
        nodesFollowTheirGoals();
        h.seed(new AppBlueprintKey(blueprintId(SHOP_V2)), blueprint(SHOP_V2, true, "attempt-v2", slice));
        h.drain();
    }

    private void assertRefusedByTheStartBeforeItsWrite(String deleted, Runnable beforeTheStart) {
        var manager = manager();
        var started = new ArrayList<Deployment>();

        beforeTheNextWrite = () -> {
            beforeTheStart.run();
            startWithoutDraining(manager, SHOP_V2).onSuccess(started::add);
        };
        var result = requestDelete(deleted);

        assertThat(started).as("control: the rollout started").hasSize(1);
        assertInRollout(result, deleted, started.getFirst());
    }

    private void assertStartRefusedByTheDeleteBeforeItsWrite(String deleted) {
        registerTheNextShop(slice(ORDERS_V2, 3, 2, Set.of()));
        var manager = manager();
        var accepted = new ArrayList<Unit>();

        beforeTheNextWrite = () -> requestDelete(deleted).onSuccess(accepted::add);
        var started = start(manager, SHOP_V2);

        assertThat(accepted).as("control: the delete was accepted").hasSize(1);
        started.onSuccess(deployment -> Assertions.fail("started: " + deployment));
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(deleted)))).isEqualTo(Option.none());
        assertThat(targetOf(ORDERS)).isNotEqualTo(Option.some(ORDERS_V2.version()));
        h.store.forEach(DeploymentKey.class,
                        DeploymentValue.class,
                        (key, _) -> Assertions.fail("a rollout is recorded: " + key));
    }

    private void assertInRollout(Result<Unit> deleted, String id, Deployment rollout) {
        deleted.onSuccess(_ -> Assertions.fail("deleted: " + id))
               .onFailure(cause -> assertThat(cause).isEqualTo(blueprintInRollout(blueprintId(id),
                                                                                  "deleted",
                                                                                  rollout.deploymentId(),
                                                                                  SHOP_V2,
                                                                                  rollout.state().name())));
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(id)))).as("still stored: " + id)
                  .isNotEqualTo(Option.none());
        assertThat(rolloutActive(rollout)).as("the rollout is active").isTrue();
    }

    private void changeLeader(Runnable whileThereIsNone) {
        h.deliver(new ClusterInput.Deactivate());
        whileThereIsNone.run();
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        h.advanceBySeconds(120);
    }

    private void deleteShop() {
        h.seedRemove(new AppBlueprintKey(blueprintId(SHOP)));
        h.advanceBySeconds(30);
        assertThat(targetOf(ORDERS)).as("control: the shop's target is removed").isEqualTo(Option.none());
    }

    /// The three records of a publish, with the apply opened at `openedAt`; the FSM is not drained.
    private void storeOpen(AppBlueprintValue value, long openedAt) {
        var id = value.blueprint().id();

        h.seed(new DeploymentOutcomeKey(id),
               DeploymentOutcomeValue.inProgress(openedAt, 1L, value.attemptId()));
        h.seed(new DeploymentApplyKey(id),
               new DeploymentApplyValue(value.attemptId(), Option.none(), openedAt));
        h.seed(new AppBlueprintKey(id), value);
    }

    private static AppBlueprintValue publishedAt(AppBlueprintValue value, long publishedAt) {
        return AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                   false,
                                                   value.attemptId(),
                                                   value.declaredRoutes(),
                                                   value.durableResources(),
                                                   publishedAt);
    }

    private static AppBlueprintValue payments(String attempt) {
        return blueprint(PAYMENTS, false, attempt, slice(ORDERS, 3, 2, Set.of()), slice(BILLING, 3, 2, Set.of(ORDERS)));
    }

    private static AppBlueprintValue shop(String attempt, Set<Artifact> dependencies) {
        return blueprint(SHOP, false, attempt, slice(ORDERS, 3, 2, dependencies));
    }

    private Option<DeploymentOutcomeValue> outcomeOf(String blueprint) {
        return h.store.getTyped(new DeploymentOutcomeKey(blueprintId(blueprint)), DeploymentOutcomeValue.class);
    }

    private List<Artifact> dependenciesOf(Artifact artifact) {
        return Idx.members(h.model().dependencies,
                           artifact)
                  .toList();
    }

    private void assertNothingOfPaymentsRuns() {
        assertThat(targetOf(BILLING)).as("target of the dependent; goals: " + goals()).isEqualTo(Option.none());
        assertThat(goals(BILLING)).isEmpty();
        assertThat(ownerOf(ORDERS)).isEqualTo(Option.some(blueprintId(SHOP)));
    }

    private void assertRefusedAndNotStored(Result<?> published) {
        h.drain();
        assertConflict(published);
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(PAYMENTS)))).as("blueprint record")
                  .isEqualTo(Option.none());
        assertThat(h.store.get(new DeploymentApplyKey(blueprintId(PAYMENTS)))).as("apply record")
                  .isEqualTo(Option.none());
        assertThat(h.store.get(new DeploymentOutcomeKey(blueprintId(PAYMENTS)))).as("outcome record")
                  .isEqualTo(Option.none());
        assertNothingOfPaymentsRuns();
    }

    private void assertConflict(Result<?> refused) {
        refused.onSuccess(_ -> Assertions.fail("not refused; goals: " + goals()))
               .onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(SliceOwnershipConflict.class,
                                                                            this::assertNamesOrdersAndTheShop));
    }

    private void assertNamesOrdersAndTheShop(SliceOwnershipConflict conflict) {
        assertThat(conflict.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.owners()).isEqualTo(Map.of(ORDERS.base(), blueprintId(SHOP)));
        assertThat(conflict.message()).contains(PAYMENTS,
                                                ORDERS.base().asString(),
                                                SHOP);
    }

    /// The payments records as a publish wrote them before publishes were refused: a cluster can hold them after an upgrade.
    private void storePaymentsAsBeforeTheRule() {
        storePaymentsAsBeforeTheRule(false);
    }

    private void storePaymentsAsBeforeTheRule(boolean registerOnly) {
        LcSupport.publish(h,
                          blueprint(PAYMENTS,
                                    registerOnly,
                                    "attempt-p",
                                    slice(ORDERS, 3, 2, Set.of()),
                                    slice(BILLING, 3, 2, Set.of(ORDERS))));
        assertThat(storedSlices(PAYMENTS)).as("control: the payments blueprint is stored")
                  .containsExactly(ORDERS, BILLING);
    }

    private void publish(String id, Artifact slice) {
        publishWithoutDraining(id, slice);
        h.drain();
    }

    private void publishWithoutDraining(String id, Artifact slice) {
        service.publish(dsl(id, slice)).await().onFailure(cause -> Assertions.fail(cause.message()));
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

    private void complete(Deployment started) {
        complete(manager(), started);
    }

    private static void complete(DeploymentManager manager, Deployment started) {
        manager.promote(started.deploymentId())
               .flatMap(_ -> manager.complete(started.deploymentId()))
               .onFailure(cause -> Assertions.fail(cause.message()));
    }

    private boolean rolloutActive(Deployment started) {
        return h.store.getTyped(new DeploymentKey(started.deploymentId()),
                                DeploymentValue.class)
                      .map(value -> DeploymentState.valueOf(value.state()).isActive())
                      .or(false);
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

        loaded.forEach(node::follows);
    }

    private void dropUnloaded(NodeId core) {
        loaded.stream()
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

    private Option<BlueprintId> ownerOf(Artifact artifact) {
        return target(artifact).map(SliceTargetValue::owningBlueprint);
    }

    private List<SliceGoal> goals(Artifact artifact) {
        return CORES.stream()
                    .flatMap(core -> h.store.getTyped(new SliceDesiredKey(core, artifact),
                                                      SliceDesiredValue.class)
                                            .stream())
                    .map(SliceDesiredValue::goal)
                    .toList();
    }

    private String goals() {
        return SLICES.stream()
                     .map(artifact -> artifact.asString() + "=" + goals(artifact))
                     .toList()
                     .toString();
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
        var target = tempDir.resolve("blueprint-" + artifact(id).artifactId().id()
                                    + "-" + artifact(id).version()
                                    + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target))) {
            out.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            out.write(dsl(id, slices).getBytes(StandardCharsets.UTF_8));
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
            var before = beforeTheNextWrite;

            beforeTheNextWrite = () -> {};
            before.run();
            var inFlight = nextWriteInFlight;

            nextWriteInFlight = Option.none();

            return inFlight.fold(() -> Promise.success(commit(batch)), held -> held(batch, held));
        }

        private <R> Promise<List<R>> held(List<KVCommand<AetherKey>> batch, Promise<Runnable> held) {
            var committed = Promise.<List<R>> promise();

            held.succeed(() -> committed.succeed(commit(batch)));

            return committed;
        }

        private <R> List<R> commit(List<KVCommand<AetherKey>> batch) {
            List<R> results = h.store.process(h.store.createBatch(batch));

            afterEveryWrite.run();

            return results;
        }
    }
}
