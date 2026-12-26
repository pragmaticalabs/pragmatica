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
import java.util.HashSet;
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

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.AbortResult;
import org.pragmatica.aether.deployment.cluster.AbortResult.Aborted;
import org.pragmatica.aether.deployment.cluster.AbortResult.AlreadyAborted;
import org.pragmatica.aether.deployment.cluster.AbortResult.NothingOpen;
import org.pragmatica.aether.deployment.cluster.AbortResult.Pending;
import org.pragmatica.aether.deployment.cluster.AbortResult.StaleAttempt;
import org.pragmatica.aether.deployment.cluster.AbortResult.UnknownBlueprint;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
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
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4534: a publish of an application is refused while a deployment of the same application is open, and a deployment that fails or is refused
/// by the engine gives the application back the version it ran before.
///
/// Faked: consensus, and the nodes that would run the slices. The blueprints go through the production `BlueprintService`, the rollout through
/// the production `DeploymentManager`, both over the store the production cluster FSM reads. The FSM tests of an abort write its
/// marked row themselves ([#abort]); the tests of the service's answers request it ([#requestAbort]) and read the row.
class SecondPublishTest {
    private static final String SHOP = "org.example:shop:1.0.0";
    private static final String SHOP_V2 = "org.example:shop:2.0.0";
    private static final String SHOP_V3 = "org.example:shop:3.0.0";
    private static final String PAYMENTS_BEFORE = "org.example:payments:0.9.0";
    private static final String PAYMENTS = "org.example:payments:1.0.0";
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final Artifact STOCK = artifact("org.example:stock:1.0.0");
    private static final Set<NodeId> CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final List<Artifact> SLICES = List.of(ORDERS, ORDERS_V2, ORDERS_V3, BILLING, STOCK);

    @TempDir
    Path tempDir;

    private FsmHarness h;
    private ClusterNode<KVCommand<AetherKey>> cluster;
    private BlueprintService service;
    private Repository repository;

    /// The slices no node ever starts, so their deployment misses its deadline.
    private final Set<Artifact> stuck = new HashSet<>();

    /// What another client commits between the read and the write of the next batch.
    private Runnable beforeTheNextWrite = () -> {};

    /// What happens between the commit of the next batch and the answer to its writer.
    private Runnable afterTheNextWrite = SecondPublishTest::nothing;

    @BeforeEach
    void setUp() throws IOException {
        var jars = Map.of(ORDERS,
                          jar(ORDERS, ""),
                          ORDERS_V2,
                          jar(ORDERS_V2, ""),
                          ORDERS_V3,
                          jar(ORDERS_V3, ""),
                          STOCK,
                          jar(STOCK, ""),
                          BILLING,
                          jar(BILLING, ""),
                          artifact(SHOP),
                          blueprintJar(SHOP, ORDERS),
                          artifact(SHOP_V2),
                          blueprintJar(SHOP_V2, ORDERS_V2),
                          artifact(SHOP_V3),
                          blueprintJar(SHOP_V3, ORDERS_V3),
                          artifact(PAYMENTS),
                          blueprintJar(PAYMENTS, BILLING, STOCK));

        repository = artifact -> Result.lift(Causes::fromThrowable,
                                             () -> jars.get(artifact)
                                                       .toUri()
                                                       .toURL())
                                       .flatMap(url -> Location.location(artifact, url))
                                       .async();
        serve(LcSupport.active());
    }

    /// The blueprint service and the cluster FSM of the test work on the store of `harness`.
    private void serve(FsmHarness harness) {
        h = harness;
        cluster = new StoreNode();
        service = BlueprintService.blueprintService(cluster, h.store, repository, true);
    }

    // -- the refusal ------------------------------------------------------------------------------------------------------
    /// Neither version was published before, so neither publish reads a record the other one writes. Red when: both commit.
    @ParameterizedTest(name = "from an artifact: {0}")
    @ValueSource(booleans = {false, true})
    void firstPublishesOfTwoVersions_atOnce_exactlyOneCommits(boolean fromArtifact) {
        var accepted = new ArrayList<String>();

        beforeTheNextWrite = () -> publishAny(SHOP, ORDERS, fromArtifact).onSuccess(_ -> accepted.add(SHOP));
        publishAny(SHOP_V2, ORDERS_V2, fromArtifact).onSuccess(_ -> accepted.add(SHOP_V2));
        assertThat(accepted).as("accepted publishes").containsExactly(SHOP);
        assertThat(Stream.of(SHOP, SHOP_V2).filter(id -> !storedSlices(id).isEmpty())).as("stored versions")
                  .containsExactly(SHOP);
    }

    /// 1.0.0 has completed, 2.0.0 is open, 3.0.0 was never published. Red when: one of them is registered, or the answer does not name the open
    /// deployment.
    @ParameterizedTest
    @ValueSource(strings = {SHOP, SHOP_V2, SHOP_V3})
    void registerOnlyPublish_whileADeploymentIsOpen_isRefused(String id) {
        openTheSecondVersion();
        assertRefusedForTheOpenDeployment(() -> service.publishFromArtifact(id, true)
                                                       .await());
    }

    /// Red when: a second deployment of the application starts beside or over the open one, or the answer does not name the open one.
    @ParameterizedTest
    @ValueSource(strings = {SHOP, SHOP_V2, SHOP_V3})
    void deployingPublish_whileADeploymentIsOpen_isRefused(String id) {
        openTheSecondVersion();
        assertRefusedForTheOpenDeployment(() -> service.publishFromArtifact(id, false)
                                                       .await());
    }

    /// Red when: a registration that read the state before another version's deployment opened is stored beside it.
    @Test
    void deploymentOpened_betweenTheReadAndTheWriteOfARegistration_theRegistrationIsRefused() {
        runs(SHOP, ORDERS);
        beforeTheNextWrite = () -> accepted(publishAny(SHOP_V2, ORDERS_V2, false));
        var registered = service.publishFromArtifact(SHOP_V3, true).await();

        assertOpen(SHOP_V2);
        assertThat(registered.isSuccess()).as("3.0.0 was registered beside the open deployment of 2.0.0").isFalse();
        assertThat(storedSlices(SHOP_V3)).isEmpty();
    }

    /// Red when: the registration of the version the open deployment would go back to is taken for a newer publish, so nothing comes back.
    @Test
    void registrationOfThePredecessor_whileADeploymentIsOpen_thePredecessorStillComesBack() {
        openTheSecondVersion();
        service.publishFromArtifact(SHOP, true).await();
        h.drain();
        fail(ORDERS_V2);
        assertThat(runningOrders()).as("orders after 2.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// Red when: an ended deployment, completed or rolled back, goes on refusing the publishes of its application.
    @Test
    void publish_afterTheDeploymentEnded_isAccepted() {
        openTheSecondVersion();
        fail(ORDERS_V2);
        assertThat(statusOf(SHOP_V2)).as("control: 2.0.0 ended").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 2.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        runs(SHOP_V3, ORDERS_V3);
        runs(SHOP_V3, ORDERS_V3);
        assertThat(runningOrders()).isEqualTo("3.0.0 of " + SHOP_V3 + " on 3 nodes");
    }

    /// Red when: an open deployment refuses the publish of another application.
    @Test
    void publishOfAnotherApplication_whileADeploymentIsOpen_isAccepted() {
        openTheSecondVersion();
        runs(PAYMENTS_BEFORE, BILLING);
        assertThat(ownerOf(BILLING)).isEqualTo(Option.some(blueprintId(PAYMENTS_BEFORE)));
    }

    // -- the version that comes back --------------------------------------------------------------------------------------
    /// 1.0.0 and then 2.0.0 completed, so 2.0.0 runs when 1.0.0 is published again. Red when: the failure of that publish brings back the
    /// earlier record of 1.0.0, or nothing, and not 2.0.0.
    @Test
    void olderVersionPublishedAgain_thatFails_theVersionThatRanComesBack() {
        runs(SHOP, ORDERS);
        runs(SHOP_V2, ORDERS_V2);
        assertThat(runningOrders()).as("control: 2.0.0 runs").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
        publish(SHOP, ORDERS);
        fail(ORDERS);
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 1.0.0 failed").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
    }

    /// Blueprint 2.0.0 deploys orders 1.0.0, so a look-up of the predecessor by the version of the slice finds no blueprint. The target of orders
    /// names 2.0.0 as its owner. Red when: the failure of 3.0.0 leaves the application without the version it ran.
    @Test
    void versionThatFails_afterABlueprintNumberedUnlikeItsSlice_theOwnerOfTheTargetComesBack() {
        runs(SHOP_V2, ORDERS);
        assertThat(runningOrders()).as("control: 2.0.0 runs").isEqualTo("1.0.0 of " + SHOP_V2 + " on 3 nodes");
        publish(SHOP_V3, ORDERS_V3);
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("1.0.0 of " + SHOP_V2 + " on 3 nodes");
    }

    /// 2.0.0 declares no slice 1.0.0 runs, so no target of a slice it declares names a predecessor. Red when: the failure of 2.0.0 takes the
    /// running version away.
    @Test
    void versionThatFails_withoutASliceOfTheRunningVersion_theRunningVersionStays() {
        runs(SHOP, ORDERS);
        publish(SHOP_V2, STOCK);
        fail(STOCK);
        assertThat(statusOf(SHOP_V2)).as("control: 2.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(targetOf(STOCK)).as("target of the slice only 2.0.0 declares").isEqualTo(Option.none());
        assertThat(runningOrders()).as("orders after 2.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// The publish of 3.0.0 reads an application that runs nothing, and commits after 1.0.0 was deployed and has completed. Red when: 3.0.0
    /// commits with the predecessor of its first read, none, so its failure leaves the application without 1.0.0.
    @ParameterizedTest(name = "from an artifact: {0}")
    @ValueSource(booleans = {false, true})
    void firstVersionCompleted_betweenTheReadAndTheWriteOfAPublish_thatVersionComesBack(boolean fromArtifact) {
        beforeTheNextWrite = () -> runs(SHOP, ORDERS);
        accepted(publishAny(SHOP_V3, ORDERS_V3, fromArtifact));
        h.drain();
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// The publish of 3.0.0 reads that 1.0.0 runs, and commits after 2.0.0 was deployed and has completed. Red when: the failure of 3.0.0 brings
    /// back 1.0.0, the predecessor of its first read.
    @ParameterizedTest(name = "from an artifact: {0}")
    @ValueSource(booleans = {false, true})
    void nextVersionCompleted_betweenTheReadAndTheWriteOfAPublish_thatVersionComesBack(boolean fromArtifact) {
        runs(SHOP, ORDERS);
        beforeTheNextWrite = () -> runs(SHOP_V2, ORDERS_V2);
        accepted(publishAny(SHOP_V3, ORDERS_V3, fromArtifact));
        h.drain();
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
    }

    /// Accepted limit, #4505 changes it: a publish records one predecessor. 1.0.0 runs orders and billing, 2.0.0 replaces orders only, so two
    /// versions run when 1.0.0 is published again. Its failure brings back the newer one, 2.0.0, and removes billing.
    @Test
    void olderVersionPublishedAgain_thatFails_besideASliceOnlyItDeclares_thatSliceIsRemoved() {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, ORDERS_V2);
        assertThat(runningOrders()).as("control: 2.0.0 runs").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
        assertThat(ownerOf(BILLING)).as("control: billing still runs for 1.0.0")
                  .isEqualTo(Option.some(blueprintId(SHOP)));
        publish(SHOP, ORDERS, BILLING);
        fail(ORDERS);
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 1.0.0 failed").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
        assertThat(targetOf(BILLING)).as("target of billing, #4505 changes it").isEqualTo(Option.none());
    }

    /// 1.0.0 runs orders and billing, 2.0.0 takes billing over and 3.0.0 declares orders only, so its failure brings back 1.0.0. Red when:
    /// the rollback gives billing back to 1.0.0.
    @Test
    void failedVersion_rollingBackToAnOlderOne_leavesTheSliceALaterVersionRuns() {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        assertThat(ownerOf(BILLING)).as("control: 2.0.0 runs billing").isEqualTo(Option.some(blueprintId(SHOP_V2)));
        publish(SHOP_V3, ORDERS_V3);
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(ownerOf(BILLING)).as("billing stays with 2.0.0").isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// 3.0.0 takes orders from 1.0.0 and billing from 2.0.0. Red when: the rollback gives both to one version, or reads the owners after 3.0.0
    /// took the slices.
    @Test
    void failedVersion_withSlicesOfTwoVersions_givesEachBackToItsOwner() {
        openTheThirdVersionOverTwo();
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(ownerOf(BILLING)).as("owner of billing").isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// 3.0.0 runs the very orders of 1.0.0, and they fail for good under it. The version that comes back is 2.0.0, which does not declare orders.
    /// Red when: the mark of 3.0.0 stays on the slice given back to 1.0.0, so it is never placed again, or goes in a later write than the rollback.
    @Test
    void failedVersion_whoseFailedSliceGoesBackToAnOlderOwner_takesItsMarkAlong() {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        publish(SHOP_V3, ORDERS, BILLING, STOCK);
        assertOpen(SHOP_V3);
        fail(ORDERS);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK).getLast().transaction().mutations()).as("the rollback removes the mark")
                  .anyMatch(mutation -> mutation.key().equals(new ArtifactJudgmentKey(ORDERS)) && mutation.replacement().isEmpty());
        assertThat(h.store.get(new ArtifactJudgmentKey(ORDERS))).as("mark of orders").isEqualTo(Option.none());
    }

    /// 2.0.0 keeps the orders of 1.0.0 and adds stock, and orders fails for good under it. The leader is lost right after the rollback committed, with
    /// everything it would write next. Red when: the mark goes in a later write than the rollback, so it stays and orders is never placed again.
    @ParameterizedTest(name = "the leader is lost after the rollback: {0}")
    @ValueSource(booleans = {false, true})
    void failedVersion_whoseFailedSliceGoesBackToTheSameOwner_takesItsMarkAlong(boolean leaderLost) {
        runs(SHOP, ORDERS);
        publish(SHOP_V2, ORDERS, STOCK);
        assertOpen(SHOP_V2);
        if (leaderLost) {
            h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        }
        reportFailure(ORDERS);
        h.drain();
        assertThat(statusOf(SHOP_V2)).as("control: 2.0.0 failed").isEqualTo("ROLLED_BACK");
        if (leaderLost) {
            h.held.clear();
            h.holdKinds = Set.of();
            changeLeader();
        }
        assertOrdersRunsUnmarked();
    }

    /// Stock fails first, and orders fails while the rollback is on its way: its failure is written after the rollback. Red when: that write marks
    /// the slice the rollback gave back to 1.0.0.
    @Test
    void sliceFailingWhileTheRollbackIsInFlight_isGivenBackWithoutAMark() {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        publish(SHOP_V3, ORDERS, BILLING, STOCK);
        assertOpen(SHOP_V3);
        h.holdKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK);
        reportFailure(STOCK);
        h.drain();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK, ClusterModel.SubmitKind.FAILURE);
        reportFailure(ORDERS);
        h.drain();
        assertThat(heldOf(ClusterModel.SubmitKind.ROLLBACK)).as("control: rollbacks in flight").hasSize(1);
        assertThat(heldOf(ClusterModel.SubmitKind.FAILURE)).as("control: the failure of orders in flight").isNotEmpty();
        h.holdKinds = Set.of();
        commitTogether(ClusterModel.SubmitKind.ROLLBACK, ClusterModel.SubmitKind.FAILURE);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertOrdersRunsUnmarked();
    }

    /// Orders fails, unmarked, while the rollback for stock is on its way, and that rollback does not commit: it is refused, or its leader is lost.
    /// Red when: no further rollback is derived, or the ones derived do not end, or a later failure of orders under 1.0.0 is not marked.
    @ParameterizedTest(name = "the leader is lost: {0}")
    @ValueSource(booleans = {false, true})
    void sliceFailingWhileTheRollbackIsInFlight_andTheRollbackDoesNotCommit_isRolledBackAndMarkedLater(boolean leaderLost) {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        publish(SHOP_V3, ORDERS, BILLING, STOCK);
        assertOpen(SHOP_V3);
        h.holdKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK);
        reportFailure(STOCK);
        h.drain();
        reportFailure(ORDERS);
        h.drain();
        assertThat(h.store.get(new ArtifactJudgmentKey(ORDERS))).as("control: orders is not marked").isEqualTo(Option.none());
        var inFlight = heldOf(ClusterModel.SubmitKind.ROLLBACK);
        assertThat(inFlight).as("control: rollbacks in flight").hasSize(1);
        h.holdKinds = Set.of();
        h.held.clear();
        if (leaderLost) {
            changeLeader();
        } else {
            inFlight.forEach(submission -> h.settleHeld(submission, h.refused(submission)));
        }
        assertOrdersRunsUnmarked();
        assertThat(statusOf(SHOP_V3)).as("3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("rollbacks sent").hasSize(2);
        reportFailure(ORDERS);
        h.drain();
        assertThat(h.store.getTyped(new ArtifactJudgmentKey(ORDERS), ArtifactJudgmentValue.class)
                          .filter(ArtifactJudgmentValue::permanentFailure)
                          .isPresent()).as("a failure under 1.0.0 is marked").isTrue();
    }

    /// The rollback reaches the committed state ahead of the mark that caused it. Red when: it commits there, and the mark follows it.
    @Test
    void rollbackAheadOfItsMark_doesNotCommitBeforeIt() {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        publish(SHOP_V3, ORDERS, BILLING, STOCK);
        assertOpen(SHOP_V3);
        h.holdKinds = Set.of(ClusterModel.SubmitKind.FAILURE);
        reportFailure(ORDERS);
        h.drain();
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("control: the rollback was sent").isNotEmpty();
        h.holdKinds = Set.of();
        heldOf(ClusterModel.SubmitKind.FAILURE).forEach(this::settleLate);
        assertOrdersRunsUnmarked();
        assertThat(statusOf(SHOP_V3)).as("3.0.0 failed").isEqualTo("ROLLED_BACK");
    }

    /// Best effort: the mark of orders is on its way when the operator aborts, and commits first. Red when: the rollback commits without the mark.
    @Test
    void abort_whileAMarkIsInFlight_givesTheSliceBackWithoutIt() {
        serve(DeploymentAtomicity.BEST_EFFORT);
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        publish(SHOP_V3, ORDERS, BILLING, STOCK);
        assertOpen(SHOP_V3);
        h.holdKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK, ClusterModel.SubmitKind.FAILURE);
        reportFailure(ORDERS);
        h.drain();
        abort(SHOP_V3);
        h.advanceBySeconds(10);
        assertThat(heldOf(ClusterModel.SubmitKind.ROLLBACK)).as("control: rollbacks in flight").hasSize(1);
        h.holdKinds = Set.of();
        commitTogether(ClusterModel.SubmitKind.FAILURE, ClusterModel.SubmitKind.ROLLBACK);
        assertOrdersRunsUnmarked();
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 is aborted").isEqualTo("ROLLED_BACK");
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("rollbacks sent: the refused one and the next").hasSize(2);
    }

    /// The same under a leader that never saw the publish. Red when: a new leader does not have the record of the open deployment.
    @Test
    void failedVersion_withSlicesOfTwoVersions_theNextLeaderGivesEachBackToItsOwner() {
        openTheThirdVersionOverTwo();
        changeLeader();
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(runningOrders()).as("orders after 3.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(ownerOf(BILLING)).as("owner of billing").isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// Red when: the rollback gives a slice to a version that is deleted, or leaves it to the version it removes.
    @Test
    void failedVersion_whoseSliceCameFromAVersionDeletedMeanwhile_leavesThatSliceWithoutATarget() {
        openTheThirdVersionOverTwo();
        deleteWhileOpen(SHOP);
        fail(ORDERS_V3);
        assertThat(statusOf(SHOP_V3)).as("control: 3.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(target(ORDERS)).as("target of orders, whose owner is gone").isEqualTo(Option.none());
        assertThat(ownerOf(BILLING)).as("owner of billing").isEqualTo(Option.some(blueprintId(SHOP_V2)));
    }

    /// Red when: the delete of the predecessor leaves nothing to go back to. The open deployment recorded that version, so it comes back.
    @Test
    void predecessorDeleted_whileADeploymentIsOpen_comesBackWithItsSlices() {
        openTheSecondVersion();
        deleteWhileOpen(SHOP);
        fail(ORDERS_V2);
        assertThat(statusOf(SHOP_V2)).as("control: 2.0.0 failed").isEqualTo("ROLLED_BACK");
        assertThat(storedBlueprint(SHOP).isPresent()).as("1.0.0 is committed again").isTrue();
        assertThat(runningOrders()).as("orders after 2.0.0 failed").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// 1.0.0 is only registered, is published, and is aborted before its first target commits. The reconcile that the end of
    /// the attempt asks for forgets its put. Red when: that put goes on holding orders for 1.0.0, so the engine refuses the next application.
    @Test
    void registeredVersion_abortedBeforeItsTargetCommits_leavesTheSliceFree() {
        accepted(service.publishFromArtifact(SHOP, true).await());
        h.drain();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        publish(SHOP, ORDERS);
        assertThat(target(ORDERS)).as("control: no target committed").isEqualTo(Option.none());
        abort(SHOP);
        h.drain();
        assertAborted(SHOP);
        assertThat(storedBlueprint(SHOP).map(AppBlueprintValue::registerOnly)).as("control: 1.0.0 is only registered again")
                  .isEqualTo(Option.some(true));
        h.holdKinds = Set.of();
        publish(PAYMENTS_BEFORE, ORDERS);
        assertThat(h.warns("blueprint-rejected")).as("refusals").isEmpty();
        assertThat(ownerOf(ORDERS)).as("owner of orders").isEqualTo(Option.some(blueprintId(PAYMENTS_BEFORE)));
    }

    private void openTheThirdVersionOverTwo() {
        runs(SHOP, ORDERS, BILLING);
        runs(SHOP_V2, BILLING);
        publish(SHOP_V3, ORDERS_V3, BILLING);
        assertOpen(SHOP_V3);
        assertThat(ownerOf(ORDERS)).as("control: 3.0.0 took orders").isEqualTo(Option.some(blueprintId(SHOP_V3)));
        assertThat(ownerOf(BILLING)).as("control: 3.0.0 took billing").isEqualTo(Option.some(blueprintId(SHOP_V3)));
    }

    private void changeLeader() {
        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
    }

    private void deleteWhileOpen(String id) {
        accepted(service.delete(blueprintId(id)).await());
        h.drain();
        assertThat(storedBlueprint(id).isPresent()).as("control: %s is deleted", id).isFalse();
    }

    // -- two publishes that overlap ---------------------------------------------------------------------------------------
    /// Both publishes reach the store before the leader acts on either, so the refusal is the service's alone. With `raced`, the first one commits
    /// between the read and the write of the second. No node ever starts the second version. Red when: the second is accepted, or the first does not
    /// run once the deadline has passed.
    @ParameterizedTest(name = "{0} first, raced: {2}")
    @CsvSource({"1.0.0, 2.0.0, false", "1.0.0, 2.0.0, true", "2.0.0, 1.0.0, false", "2.0.0, 1.0.0, true"})
    void secondPublish_beforeTheLeaderActsOnTheFirst_isRefused_andTheFirstRuns(String first, String second, boolean raced) throws IOException {
        ordersServeTheirRoute();
        stuck.add(orders(second));
        var answer = publishOver(first, second, raced, SecondPublishTest::nothing);

        assertThat(target(ORDERS)).as("control: the leader has not acted on a publish").isEqualTo(Option.none());
        h.drain();
        theDeadlinePasses();
        assertOnlyTheFirstRuns(first, second, answer);
    }

    /// 2.0.0 commits first and the leader acts on it, then 1.0.0 is published, which no node ever starts. The deadlines of two open deployments
    /// would expire in one sweep: no time between the publishes, or a new leader, which counts every deadline anew. Red when: 1.0.0 is accepted, or
    /// 2.0.0 does not run once the deadline has passed.
    @ParameterizedTest(name = "gap {0} s, raced: {1}, leader lost: {2}")
    @CsvSource({"0, false, false", "0, true, false", "60, false, true", "60, true, true"})
    void secondPublish_afterTheLeaderActsOnTheFirst_isRefused_andTheFirstRuns(int gap, boolean raced, boolean leaderLost) throws IOException {
        ordersServeTheirRoute();
        stuck.add(ORDERS);
        var answer = publishOver("2.0.0", "1.0.0", raced, () -> theLeaderActs(gap));

        h.drain();
        assertOpen(SHOP_V2);
        if (leaderLost) {
            changeLeader();
        }

        theDeadlinePasses();
        assertOnlyTheFirstRuns("2.0.0", "1.0.0", answer);
    }

    /// The answer to the publish of `second`; `between` runs after the commit of `first`.
    private Result<?> publishOver(String first, String second, boolean raced, Runnable between) {
        if (raced) {
            beforeTheNextWrite = () -> commit(first, between);
        } else {
            commit(first, between);
        }

        return publishAny(shop(second), orders(second), false);
    }

    private void commit(String version, Runnable then) {
        accepted(publishAny(shop(version), orders(version), false));
        then.run();
    }

    private void theLeaderActs(int seconds) {
        h.drain();
        h.advanceBySeconds(seconds);
    }

    private void theDeadlinePasses() {
        nodesServeWhatTheyRun();
        h.advanceBySeconds(16 * 60);
        nodesServeWhatTheyRun();
    }

    private void nodesServeWhatTheyRun() {
        nodesFollowTheirGoals();
        CORES.forEach(core -> List.of(ORDERS, ORDERS_V2).forEach(slice -> serveRoute(core, slice)));
        nodesFollowTheirGoals();
    }

    /// A node publishes the routes of a slice while it runs it.
    private void serveRoute(NodeId core, Artifact slice) {
        var key = new NodeRoutesKey(core, slice);

        if (running(slice).contains(core)) {
            RouteFixtures.publishRoutes(h, core, slice);
        } else if (h.store.get(key).isPresent()) {
            h.seedRemove(key);
        }
    }

    private void assertOnlyTheFirstRuns(String first, String second, Result<?> answer) {
        var attempt = attemptOf(shop(first));

        Assertions.assertAll(() -> assertThat(runningOrders()).as("what runs")
                                             .isEqualTo(first + " of " + shop(first) + " on 3 nodes"),
                             () -> assertThat(routeOfOrders()).as("the route")
                                             .isEqualTo("Published at " + attempt + ", served by 3 nodes"),
                             () -> assertThat(statusOf(shop(first))).as("the first deployment").isEqualTo("SUCCEEDED"),
                             () -> assertThat(statusOf(shop(second))).as("the second deployment").isEqualTo("none"),
                             () -> assertThat(storedSlices(shop(second))).as("the second version").isEmpty(),
                             () -> assertRefusedForTheOpenDeployment(answer, shop(first), attempt));
    }

    /// The route row of the version the target names, and how many nodes publish that version's routes.
    private String routeOfOrders() {
        return target(ORDERS).map(target -> routeOf(orders(target.currentVersion().withQualifier())))
                     .or("no target");
    }

    private String routeOf(Artifact slice) {
        var key = DeclaredRouteKey.declaredRouteKey(slice,
                                                    RouteFixtures.LIST.httpMethod(),
                                                    RouteFixtures.LIST.pathTemplate())
                                  .unwrap();
        var row = h.store.getTyped(key, DeclaredRouteValue.class)
                         .map(value -> value.state().getClass().getSimpleName() + " at " + value.attemptId())
                         .or("none");
        var serving = CORES.stream()
                           .filter(core -> h.store.get(new NodeRoutesKey(core, slice))
                                                  .isPresent())
                           .count();

        return row + ", served by " + serving + " nodes";
    }

    private void ordersServeTheirRoute() throws IOException {
        routedJar(ORDERS);
        routedJar(ORDERS_V2);
    }

    private static String shop(String version) {
        return "org.example:shop:" + version;
    }

    private static Artifact orders(String version) {
        return artifact("org.example:orders:" + version);
    }

    // -- the running version published again without the slices it runs ------------------------------------------------------
    /// 1.0.0 runs orders and is published again declaring only stock, so no target of a declared slice names a predecessor. Red when: the
    /// failure of stock takes the running orders away, or 1.0.0 comes back with other content than it had.
    @Test
    void runningVersionPublishedAgain_withoutItsSlice_thatFails_keepsRunning() {
        runs(SHOP, ORDERS);
        var before = storedBlueprint(SHOP);

        publish(SHOP, STOCK);
        fail(STOCK);
        assertTheFirstVersionRunsAgain(before);
    }

    /// Red when: the deadline of the publish takes the running orders away.
    @Test
    void runningVersionPublishedAgain_withoutItsSlice_pastItsDeadline_keepsRunning() {
        runs(SHOP, ORDERS);
        var before = storedBlueprint(SHOP);

        publish(SHOP, STOCK);
        assertOpen(SHOP);
        h.advanceBySeconds(16 * 60);
        nodesFollowTheirGoals();
        assertTheFirstVersionRunsAgain(before);
    }

    /// Red when: the version a rollback put back is no predecessor of the next publish.
    @Test
    void runningVersionPublishedAgain_afterARolledBackAttempt_keepsRunning() {
        runs(SHOP, ORDERS);
        var before = storedBlueprint(SHOP);

        publish(SHOP, STOCK);
        fail(STOCK);
        assertTheFirstVersionRunsAgain(before);
        publish(SHOP, STOCK);
        assertOpen(SHOP);
        fail(STOCK);
        assertTheFirstVersionRunsAgain(before);
    }

    /// The rollback of the refused publish is lost with its leader. Red when: the next leader does not know the version that ran, or removes
    /// the target no stored blueprint declares.
    @Test
    void runningVersionPublishedAgain_refusedByTheEngine_theNextLeaderRollsBack() {
        runs(SHOP, ORDERS);
        var before = storedBlueprint(SHOP);

        h.loseKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK);
        publishRefusedByTheEngine(SHOP, STOCK, STOCK);
        assertOpen(SHOP);
        assertThat(storedSlices(SHOP)).as("control: the refused content is stored").containsExactly(STOCK);
        h.deliver(new ClusterInput.Deactivate());
        h.loseKinds = Set.of();
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        h.advanceBySeconds(10);
        nodesFollowTheirGoals();
        assertRolledBackAsRefused(SHOP);
        assertTheContentIs(before);
        assertThat(runningOrders()).as("orders after the refusal").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(ownerOf(STOCK)).as("the slice of payments").isEqualTo(Option.some(blueprintId(PAYMENTS_BEFORE)));
    }

    /// Orders declares 3 instances and the autoscaler set 2. Red when: the rollback puts the declared count back.
    @ParameterizedTest(name = "published again with orders: {0}")
    @ValueSource(booleans = {false, true})
    void runningVersionPublishedAgain_thatFails_keepsTheScaledCount(boolean withOrders) {
        runs(SHOP, ORDERS);
        h.seed(new SliceTargetKey(ORDERS.base()),
               target(ORDERS).unwrap().withInstances(2));
        h.drain();
        nodesFollowTheirGoals();
        assertThat(runningOrders()).as("control: scaled down").isEqualTo("1.0.0 of " + SHOP + " on 2 nodes");
        publish(SHOP,
                withOrders
                ? new Artifact[]{ORDERS, STOCK}
                : new Artifact[]{STOCK});
        fail(STOCK);
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        assertThat(target(ORDERS).map(SliceTargetValue::targetInstances)).as("scaled count").isEqualTo(Option.some(2));
        assertThat(runningOrders()).as("orders after the failure").isEqualTo("1.0.0 of " + SHOP + " on 2 nodes");
    }

    /// A named limit (ruling C-4505-DROP am2): the scaled count lives in the target only, so an attempt with a maximum below it loses it.
    /// Red when: the rollback keeps the attempt's maximum, or leaves a count other than the narrowed one.
    @Test
    void runningVersionPublishedAgain_withALowerMaximum_thatFails_getsItsBoundsBack_andKeepsTheLoweredCount() {
        publishDocument(dsl(SHOP, ORDERS) + "maxInstances = 7\n");
        nodesFollowTheirGoals();
        assertThat(statusOf(SHOP)).as("control: completed").isEqualTo("SUCCEEDED");
        h.seed(new SliceTargetKey(ORDERS.base()),
               target(ORDERS).unwrap().withInstances(5));
        h.drain();
        nodesFollowTheirGoals();
        assertThat(target(ORDERS).unwrap().targetInstances()).as("control: scaled up").isEqualTo(5);
        publishDocument(dsl(SHOP, STOCK, ORDERS) + "maxInstances = 3\n");
        assertThat(target(ORDERS).unwrap().targetInstances()).as("control: lowered by the attempt").isEqualTo(3);
        fail(STOCK);
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        var restored = target(ORDERS).unwrap();

        assertThat(restored.maxInstances().or(0)).as("old maximum").isEqualTo(7);
        assertThat(restored.minInstances()).as("old minimum").isEqualTo(2);
        assertThat(restored.targetInstances()).as("count").isEqualTo(3);
    }

    /// 1.0.0 completed with billing, whose target is gone, and 2.0.0 runs orders. Red when: the failure of 1.0.0, published again with other
    /// content, puts billing back beside 2.0.0.
    @Test
    void replacedVersionPublishedAgain_withOtherContent_thatFails_doesNotComeBack() {
        theFirstVersionIsReplaced();
        publish(SHOP, STOCK);
        fail(STOCK);
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        assertThat(targetOf(BILLING)).as("target of the slice 1.0.0 ran once").isEqualTo(Option.none());
        assertThat(targetOf(STOCK)).as("target of the slice that failed").isEqualTo(Option.none());
        assertThat(storedBlueprint(SHOP)).as("1.0.0 is gone").isEqualTo(Option.none());
        assertThat(runningOrders()).as("orders of 2.0.0").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
    }

    /// The publish reads that no target names 1.0.0, and commits after the target of billing names it. Red when: the commit does not check the
    /// target the predecessor was decided from, so the failure removes 1.0.0 as if it did not run.
    @Test
    void targetOfTheSameVersionCommitted_betweenTheReadAndTheWriteOfAPublish_thatVersionComesBack() {
        runs(SHOP, BILLING);
        var before = storedBlueprint(SHOP);
        var running = target(BILLING).unwrap();

        h.seedRemove(new SliceTargetKey(BILLING.base()));
        beforeTheNextWrite = () -> h.seed(new SliceTargetKey(BILLING.base()), running);
        publish(SHOP, STOCK);
        fail(STOCK);
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        assertTheContentIs(before);
        assertThat(ownerOf(BILLING)).as("owner of the slice that ran").isEqualTo(Option.some(blueprintId(SHOP)));
    }

    // -- a publish the engine refuses after its commit ------------------------------------------------------------------------
    /// Payments deploys STOCK while its target is not committed yet, so the publish of 2.0.0 is accepted and only the engine refuses it. Red
    /// when: that ends 2.0.0 in another way than a rollback, or its blueprint stays stored.
    @Test
    void publishRefusedByTheEngine_isRolledBackToItsPredecessor_withTheRefusalAsCause() {
        runs(SHOP, ORDERS);
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        publish(PAYMENTS_BEFORE, STOCK);
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        publish(SHOP_V2, ORDERS_V2, STOCK);
        h.holdKinds = Set.of();
        h.settleHeld(put,
                     h.applyHeld(put.correlationId()));
        nodesFollowTheirGoals();
        assertThat(ownerOf(STOCK)).as("control: payments owns the slice")
                  .isEqualTo(Option.some(blueprintId(PAYMENTS_BEFORE)));
        assertThat(h.warns("blueprint-rejected")).as("control: refused by the engine").isNotEmpty();
        assertThat(statusOf(SHOP_V2)).as("end of the refused publish").isEqualTo("ROLLED_BACK");
        assertThat(outcomeOf(SHOP_V2).map(DeploymentOutcomeValue::cause).or("")).as("its cause")
                  .contains("blueprint-rejected");
        assertThat(storedSlices(SHOP_V2)).as("slices of the refused blueprint still stored").isEmpty();
        assertThat(runningOrders()).as("orders after the refusal").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// 1.0.0 runs and is published again with a slice payments deploys. The engine keeps the earlier value of 1.0.0 beside the committed one.
    /// Red when: the rollback expects the earlier value, so the store refuses it.
    @Test
    void runningVersionPublishedAgain_refusedByTheEngine_isRolledBackAtTheFirstAttempt() {
        runs(SHOP, ORDERS);
        publishRefusedByTheEngine(SHOP, STOCK, ORDERS, STOCK);
        nodesFollowTheirGoals();
        assertRolledBackAsRefused(SHOP);
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).as("rollbacks sent").hasSize(1);
        assertThat(storedSlices(SHOP)).as("slices of the blueprint that ran").containsExactly(ORDERS);
        assertThat(runningOrders()).as("orders after the refusal").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(ownerOf(STOCK)).as("the slice of payments").isEqualTo(Option.some(blueprintId(PAYMENTS_BEFORE)));
    }

    /// The registered 1.0.0 declares the slice payments took meanwhile. Red when: the engine takes the row its rollback puts back for one more
    /// publish and refuses it, so it goes on with a value that is not the committed one.
    @Test
    void registeredVersion_publishRefusedByTheEngine_theEngineAcceptsTheRowPutBack() {
        registeredVersionRefusedByTheEngine();
        assertThat(h.warns("blueprint-rejected")).as("refusals").hasSize(1);
        assertThat(h.model().blueprints.get(blueprintId(SHOP))).as("1.0.0 in the engine")
                  .isEqualTo(storedBlueprint(SHOP));
    }

    /// Payments is deleted after the refused publish of the registered 1.0.0 was rolled back. Red when: a new leader reads the cause of that
    /// rollback as a refusal of the row it put back.
    @Test
    void registeredVersion_publishRefusedByTheEngine_aNewLeaderDoesNotRefuseTheRowPutBack() {
        registeredVersionRefusedByTheEngine();
        h.seedRemove(new AppBlueprintKey(blueprintId(PAYMENTS_BEFORE)));
        h.advanceBySeconds(30);
        nodesFollowTheirGoals();
        assertThat(targetOf(ORDERS)).as("control: nobody holds the slice").isEqualTo(Option.none());
        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        h.advanceBySeconds(10);
        assertThat(h.model().blueprints.get(blueprintId(SHOP))).as("control: the new leader read 1.0.0")
                  .isEqualTo(storedBlueprint(SHOP));
        assertThat(Blueprints.isRefused(h.model(), blueprintId(SHOP))).as("1.0.0 is refused").isFalse();
    }

    /// Payments 0.9.0 runs STOCK. The start of payments 1.0.0 adds BILLING, and 2.0.0 of the shop, which declares BILLING too, is published
    /// between the read and the write of that start: neither refuses the other. Red when: the shop waits for the rollout of payments before it
    /// goes back to 1.0.0, or its rollback changes a record of that rollout.
    @Test
    void rollback_whileAnotherApplicationRollsOutASliceItDeclares_doesNotWait() {
        runs(SHOP, ORDERS);
        runs(PAYMENTS_BEFORE, STOCK);
        accepted(service.publishFromArtifact(PAYMENTS, true).await());
        h.drain();
        var manager = manager();

        beforeTheNextWrite = () -> accepted(service.publish(dsl(SHOP_V2, ORDERS_V2, BILLING)).await());
        var rollout = startWithoutDraining(manager, PAYMENTS).onFailure(cause -> Assertions.fail(cause.message()))
                                          .unwrap();
        var before = recordsOfTheRollout(rollout);

        assertOpen(SHOP_V2);
        assertThat(before).as("control: target, routing, blueprint and record of the rollout")
                  .doesNotContain(Option.none());
        assertThat(ownerOf(BILLING)).as("control: payments holds the slice")
                  .isEqualTo(Option.some(blueprintId(PAYMENTS)));
        h.drain();
        h.advanceBySeconds(16 * 60);
        assertThat(rolloutActive(rollout)).as("control: the rollout still runs").isTrue();
        assertThat(statusOf(SHOP_V2)).as("end of 2.0.0 during the rollout of payments, engine warnings %s",
                                         warnings())
                  .isEqualTo("ROLLED_BACK");
        assertThat(recordsOfTheRollout(rollout)).as("records of the rollout").isEqualTo(before);
        nodesFollowTheirGoals();
        assertThat(runningOrders()).as("orders after the rollback").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    // -- the operator's abort --------------------------------------------------------------------------------------------
    /// No node reports 2.0.0. Red when: the mark does not end the deployment, or the end does not give 1.0.0 back, under either mode.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abortedDeployment_thePredecessorComesBack(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        abort(SHOP_V2);
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(storedSlices(SHOP_V2)).as("slices of the aborted version").isEmpty();
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// Red when: the abort of a deployment with no predecessor leaves its blueprint or its target.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abortedFirstDeployment_isRemoved(DeploymentAtomicity atomicity) {
        serve(atomicity);
        publish(SHOP, ORDERS);
        assertOpen(SHOP);
        assertThat(targetOf(ORDERS).unwrap()).as("control: target of the open deployment").isEqualTo(ORDERS.version());
        abort(SHOP);
        nodesFollowTheirGoals();
        assertAborted(SHOP);
        assertThat(storedBlueprint(SHOP).isEmpty()).as("the blueprint of the aborted version is gone").isTrue();
        assertThat(targetOf(ORDERS).isEmpty()).as("the target of its slice is gone").isTrue();
        assertThat(running(ORDERS)).as("nodes that run its slice").isEmpty();
    }

    /// The nodes run 2.0.0 and its completion is submitted when the mark commits. Red when: that completion, or one derived after it, ends the
    /// deployment.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abortedDeployment_whileItsCompletionIsInFlight_isNotCompleted(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        h.clearLog();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.SUCCEEDED);
        nodesFollowTheirGoals();
        assertOpen(SHOP_V2);
        assertThat(running(ORDERS_V2)).as("control: nodes that run 2.0.0").hasSize(3);
        var completion = h.submits(ClusterModel.SubmitKind.SUCCEEDED).getLast();

        h.holdKinds = Set.of();
        abort(SHOP_V2);
        h.settleHeld(completion,
                     h.applyHeld(completion.correlationId()));
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// The rollback is lost with the leader that sent it. Red when: the next leader does not derive the abort from the committed mark.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abortedDeployment_whoseLeaderIsLost_theNextLeaderRollsBack(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        h.loseKinds = Set.of(ClusterModel.SubmitKind.ROLLBACK);
        abort(SHOP_V2);
        h.drain();
        assertOpen(SHOP_V2);
        h.deliver(new ClusterInput.Deactivate());
        h.loseKinds = Set.of();
        h.commitLeader(FsmHarness.SELF, 2L);
        h.drain();
        h.activate();
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// The rolling update outlasts the apply deadline. Red when: the abort, or the deadline of the aborted deployment, ends it before the rolling
    /// update has ended, or the abort is forgotten by then.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abortedDeployment_duringARollingUpdateOfItsSlice_isRolledBackOnceThatHasEnded(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        rollingUpdateOfOrders();
        var before = recordsOfTheShop();

        abort(SHOP_V2);
        h.drain();
        h.advanceBySeconds(16 * 60);
        assertThat(recordsOfTheShop()).as("records of the application during the rolling update").isEqualTo(before);
        assertThat(targetOf(ORDERS).unwrap()).as("target during the rolling update").isEqualTo(ORDERS_V2.version());
        assertThat(warnings()).doesNotContain(Deadlines.EXCEEDED);
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// The failure of the slice was submitted before the mark and commits after it; it does not touch the marked row. Red when: the FAILED it
    /// writes closes the aborted deployment, so nothing rolls back.
    @Test
    void abortedDeployment_whoseEarlierFailureCommitsLater_isRolledBack() {
        serve(DeploymentAtomicity.BEST_EFFORT);
        openTheSecondVersion();
        h.clearLog();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.FAILURE);
        reportFailure(ORDERS_V2);
        h.drain();
        var failure = h.submits(ClusterModel.SubmitKind.FAILURE).getLast();

        h.holdKinds = Set.of();
        assertOpen(SHOP_V2);
        abort(SHOP_V2);
        var settlement = h.applyHeld(failure.correlationId());

        assertThat(statusOf(SHOP_V2)).as("control: the failure committed after the mark").isEqualTo("FAILED");
        h.settleHeld(failure, settlement);
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// The slice fails after the mark, before the tick that acts on it. Red when: the rollback names the failure and not the abort.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abortedDeployment_whoseSliceFailsAfterTheMark_endsAsAborted(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        abort(SHOP_V2);
        reportFailure(ORDERS_V2);
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// Red when: an aborted deployment goes on refusing the publishes of its application, or ends the next one.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void publish_afterTheDeploymentWasAborted_isDeployed(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        abort(SHOP_V2);
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        runs(SHOP_V2, ORDERS_V2);
        assertThat(runningOrders()).isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
        runs(SHOP_V3, ORDERS_V3);
        assertThat(runningOrders()).isEqualTo("3.0.0 of " + SHOP_V3 + " on 3 nodes");
    }

    // -- the abort of the service: what it answers, and who wins ------------------------------------------------------------
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abort_ofTheOpenDeployment_answersTheVersionThatCameBack(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        var attempt = attemptOf(SHOP_V2);

        afterTheNextWrite = h::drain;
        assertThat(requestAbort(SHOP_V2, attempt)).isEqualTo(new Aborted(blueprintId(SHOP_V2),
                                                                         attempt,
                                                                         some(blueprintId(SHOP))));
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    @Test
    void abort_ofAFirstDeployment_answersThatNothingCameBack() {
        publish(SHOP, ORDERS);
        assertOpen(SHOP);
        var attempt = attemptOf(SHOP);

        afterTheNextWrite = h::drain;
        assertThat(requestAbort(SHOP, attempt)).isEqualTo(new Aborted(blueprintId(SHOP), attempt, none()));
        assertAborted(SHOP);
        assertThat(storedBlueprint(SHOP).isPresent()).as("the aborted blueprint is committed").isFalse();
    }

    /// No leader acts on the mark. Red when: the call does not end at its limit, or does not say that only the leader is missing.
    @Test
    void abort_thatNoLeaderRollsBack_answersPendingAfterItsWait() {
        openTheSecondVersion();
        var attempt = attemptOf(SHOP_V2);
        var started = System.nanoTime();

        assertThat(requestAbort(SHOP_V2, attempt)).isEqualTo(new Pending(blueprintId(SHOP_V2), attempt, List.of()));
        assertThat(secondsSince(started)).as("seconds the call waited").isBetween(4.0, 8.0);
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
    }

    /// The first call answers while the rolling update runs, the second finds the mark of the first. Red when: either waits for the rolling
    /// update, or does not name its slice, or the second is taken for the end of the deployment.
    @Test
    void abort_duringARollingUpdate_answersPendingAtOnce_andSoDoesItsRepeat() {
        openTheSecondVersion();
        rollingUpdateOfOrders();
        var attempt = attemptOf(SHOP_V2);
        var pending = new Pending(blueprintId(SHOP_V2),
                                  attempt,
                                  List.of(ORDERS.base()));
        var started = System.nanoTime();

        afterTheNextWrite = h::drain;
        assertThat(requestAbort(SHOP_V2, attempt)).isEqualTo(pending);
        var marked = recordOfTheOpenApply();

        assertThat(requestAbort(SHOP_V2, attempt)).as("the repeat").isEqualTo(pending);
        assertThat(recordOfTheOpenApply()).as("the open apply after the repeat").isEqualTo(marked);
        assertThat(secondsSince(started)).as("seconds both calls took").isLessThan(3.0);
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        nodesFollowTheirGoals();
        assertAborted(SHOP_V2);
    }

    @Test
    void abort_ofAnAbortedDeployment_answersAlreadyAborted() {
        openTheSecondVersion();
        var attempt = attemptOf(SHOP_V2);

        afterTheNextWrite = h::drain;
        requestAbort(SHOP_V2, attempt);
        assertAborted(SHOP_V2);
        assertChangesNothing(SHOP_V2, attempt, new AlreadyAborted(blueprintId(SHOP_V2), attempt));
    }

    /// Red when: an attempt that is not the open one aborts it, for the open version and for the one it replaces.
    @Test
    void abort_ofAnAttemptThatIsNotTheOpenOne_answersTheOpenOne() {
        openTheSecondVersion();
        var open = new StaleAttempt(blueprintId(SHOP_V2), attemptOf(SHOP_V2));

        assertChangesNothing(SHOP_V2, "another", open);
        assertChangesNothing(SHOP, attemptOf(SHOP), open);
    }

    @Test
    void abort_afterTheDeploymentEnded_answersHowTheAttemptEnded() {
        runs(SHOP, ORDERS);
        assertChangesNothing(SHOP, attemptOf(SHOP), new NothingOpen(outcomeOf(SHOP)));
        assertChangesNothing(SHOP, "another", new NothingOpen(none()));
    }

    @Test
    void abort_ofABlueprintThatIsNotCommitted_answersUnknown() {
        runs(SHOP, ORDERS);
        assertChangesNothing(PAYMENTS, "any", new UnknownBlueprint(blueprintId(PAYMENTS)));
    }

    @Test
    void abort_withoutACommittedLeader_failsAndChangesNothing() {
        openTheSecondVersion();
        assertThat(h.removeLeader().isPresent()).as("control: a leader is committed").isFalse();
        var before = recordOfTheOpenApply();

        service.abort(blueprintId(SHOP_V2),
                      attemptOf(SHOP_V2))
               .await()
               .onSuccess(answer -> Assertions.fail("answered without a leader: " + answer))
               .onFailure(cause -> assertThat(cause).isEqualTo(SliceTargetFenceError.NoCommittedLeader.INSTANCE));
        assertThat(recordOfTheOpenApply()).as("the open apply").isEqualTo(before);
    }

    /// The nodes complete 2.0.0 between the read and the write of the abort. Red when: the abort still marks it, or reports it aborted.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abort_whoseDeploymentSucceedsBeforeItsWrite_answersThatItSucceeded(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        beforeTheNextWrite = this::nodesFollowTheirGoals;
        var answer = requestAbort(SHOP_V2, attemptOf(SHOP_V2));

        assertThat(statusOf(SHOP_V2)).as("control: 2.0.0 completed first").isEqualTo("SUCCEEDED");
        assertThat(answer).isEqualTo(new NothingOpen(outcomeOf(SHOP_V2)));
        nodesFollowTheirGoals();
        assertThat(statusOf(SHOP_V2)).as("end of 2.0.0").isEqualTo("SUCCEEDED");
        assertThat(runningOrders()).as("orders").isEqualTo("2.0.0 of " + SHOP_V2 + " on 3 nodes");
    }

    /// The completion of 2.0.0 is submitted before the abort and commits after it. Red when: the mark does not refuse it.
    @ParameterizedTest(name = "{0}")
    @EnumSource(DeploymentAtomicity.class)
    void abort_thatCommitsBeforeTheCompletion_wins(DeploymentAtomicity atomicity) {
        serve(atomicity);
        openTheSecondVersion();
        var attempt = attemptOf(SHOP_V2);

        h.clearLog();
        h.holdKinds = Set.of(ClusterModel.SubmitKind.SUCCEEDED);
        nodesFollowTheirGoals();
        var completion = h.submits(ClusterModel.SubmitKind.SUCCEEDED).getLast();

        h.holdKinds = Set.of();
        afterTheNextWrite = () -> settleLate(completion);
        assertThat(requestAbort(SHOP_V2, attempt)).isEqualTo(new Aborted(blueprintId(SHOP_V2),
                                                                         attempt,
                                                                         some(blueprintId(SHOP))));
        assertAborted(SHOP_V2);
        assertThat(runningOrders()).as("orders after the abort").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// Under BEST_EFFORT a failure ends the deployment and leaves its apply record unchanged. Red when: the abort that read the deployment open
    /// marks that record, which opens the ended deployment again and rolls it back.
    @Test
    void abort_whoseDeploymentFailsBeforeItsWrite_marksNothing() {
        serve(DeploymentAtomicity.BEST_EFFORT);
        openTheSecondVersion();
        var before = recordOfTheOpenApply();

        beforeTheNextWrite = this::theSecondVersionFails;
        afterTheNextWrite = h::drain;
        var answer = requestAbort(SHOP_V2, attemptOf(SHOP_V2));

        assertThat(statusOf(SHOP_V2)).as("the failure stays the end of 2.0.0").isEqualTo("FAILED");
        assertThat(answer).isEqualTo(new NothingOpen(outcomeOf(SHOP_V2)));
        assertThat(recordOfTheOpenApply()).as("the apply record").isEqualTo(before);
    }

    // -- helpers ----------------------------------------------------------------------------------------------------------
    private void serve(DeploymentAtomicity atomicity) {
        serve(LcSupport.leader(atomicity, 0.5, CORE_1, CORE_2, CORE_3).activate());
    }

    private List<ClusterEffect.Submit> heldOf(ClusterModel.SubmitKind kind) {
        return h.held.values()
                     .stream()
                     .filter(submission -> submission.kind() == kind)
                     .toList();
    }

    /// The held submissions reach the committed state in this order, before any node or the FSM sees the first of them.
    private void commitTogether(ClusterModel.SubmitKind first, ClusterModel.SubmitKind second) {
        Stream.of(first, second)
              .flatMap(kind -> heldOf(kind).stream())
              .toList()
              .forEach(submission -> h.settle(submission, h.applyHeld(submission.correlationId())));
        h.drain();
        nodesFollowTheirGoals();
    }

    /// Orders 1.0.0 has all its instances again, and no mark, a minute later.
    private void assertOrdersRunsUnmarked() {
        h.advanceBySeconds(60);
        nodesFollowTheirGoals();
        assertThat(runningOrders()).as("orders after the rollback").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
        assertThat(h.store.get(new ArtifactJudgmentKey(ORDERS))).as("mark of orders").isEqualTo(Option.none());
    }

    /// What an abort commits: the open apply row of the application with the mark. The FSM reads it at the next drain.
    private void abort(String id) {
        var key = DeploymentApplyKey.deploymentApplyKey(blueprintId(id));

        h.seed(key,
               h.store.getTyped(key, DeploymentApplyValue.class).unwrap().withAbortRequested());
    }

    /// The operator's request, as the service answers it.
    private AbortResult requestAbort(String id, String attempt) {
        return service.abort(blueprintId(id),
                             attempt)
                      .await()
                      .onFailure(cause -> Assertions.fail(cause.message()))
                      .unwrap();
    }

    private void assertChangesNothing(String id, String attempt, AbortResult expected) {
        var records = recordsOfTheShop();
        var apply = recordOfTheOpenApply();

        assertThat(requestAbort(id, attempt)).isEqualTo(expected);
        h.drain();
        assertThat(recordsOfTheShop()).as("records of the application").isEqualTo(records);
        assertThat(recordOfTheOpenApply()).as("the apply record").isEqualTo(apply);
    }

    /// The held submission reaches the committed state now.
    private void settleLate(ClusterEffect.Submit submission) {
        h.settleHeld(submission,
                     h.applyHeld(submission.correlationId()));
        nodesFollowTheirGoals();
    }

    private void theSecondVersionFails() {
        reportFailure(ORDERS_V2);
        h.drain();
    }

    private static void nothing() {}

    private Option<AetherValue> recordOfTheOpenApply() {
        return h.store.get(DeploymentApplyKey.deploymentApplyKey(blueprintId(SHOP)));
    }

    private String attemptOf(String id) {
        return outcomeOf(id).map(DeploymentOutcomeValue::attemptId)
                        .unwrap();
    }

    private static double secondsSince(long started) {
        return (System.nanoTime() - started) / 1e9;
    }

    private void assertAborted(String id) {
        assertThat(statusOf(id)).as("end of the aborted deployment").isEqualTo("ROLLED_BACK");
        var outcome = outcomeOf(id).unwrap();

        assertThat(outcome.cause()).as("its cause").isEqualTo("aborted by operator");
        assertThat(Outcomes.isAborted(outcome)).as("recognised as ended by an abort").isTrue();
        assertThat(outcome.failingSlices()).as("its failing slices").isEmpty();
    }

    private void rollingUpdateOfOrders() {
        h.seed(new VersionRoutingKey(ORDERS.base()),
               new VersionRoutingValue(ORDERS.version(), ORDERS_V2.version(), 1, 1, h.wallMs));
        h.drain();
    }

    /// 1.0.0 has completed and 2.0.0 is open: no node reports its slice.
    private void openTheSecondVersion() {
        runs(SHOP, ORDERS);
        publish(SHOP_V2, ORDERS_V2);
        assertOpen(SHOP_V2);
    }

    /// 1.0.0 has completed with billing, 2.0.0 runs orders, and no target names 1.0.0.
    private void theFirstVersionIsReplaced() {
        runs(SHOP, BILLING);
        runs(SHOP_V2, ORDERS_V2);
        h.seedRemove(new SliceTargetKey(BILLING.base()));
        h.drain();
        nodesFollowTheirGoals();
        assertThat(targetOf(BILLING)).as("control: no target of billing").isEqualTo(Option.none());
        assertThat(storedSlices(SHOP)).as("control: 1.0.0 is stored").containsExactly(BILLING);
    }

    private void assertTheFirstVersionRunsAgain(Option<AppBlueprintValue> before) {
        assertThat(statusOf(SHOP)).as("control: the publish failed").isEqualTo("ROLLED_BACK");
        assertTheContentIs(before);
        assertThat(targetOf(STOCK)).as("target of the slice that failed").isEqualTo(Option.none());
        assertThat(runningOrders()).as("orders after the failure").isEqualTo("1.0.0 of " + SHOP + " on 3 nodes");
    }

    /// A rollback puts the content back under the attempt it rolls back.
    private void assertTheContentIs(Option<AppBlueprintValue> before) {
        assertThat(storedBlueprint(SHOP).unwrap()).as("content of 1.0.0")
                  .usingRecursiveComparison()
                  .ignoringFields("attemptId")
                  .isEqualTo(before.unwrap());
    }

    private void runs(String id, Artifact... slices) {
        publish(id, slices);
        nodesFollowTheirGoals();
        assertThat(statusOf(id)).as("control: %s completed", id).isEqualTo("SUCCEEDED");
    }

    private void publish(String id, Artifact... slices) {
        publishDocument(dsl(id, slices));
    }

    private void publishDocument(String document) {
        accepted(service.publish(document).await());
        h.drain();
    }

    /// Payments deploys `taken` while its target is not committed yet, so the publish is accepted and only the engine refuses it.
    private void publishRefusedByTheEngine(String id, Artifact taken, Artifact... slices) {
        h.holdKinds = Set.of(ClusterModel.SubmitKind.TARGETS);
        h.clearLog();
        publish(PAYMENTS_BEFORE, taken);
        var put = h.submits(ClusterModel.SubmitKind.TARGETS).getFirst();

        publish(id, slices);
        h.holdKinds = Set.of();
        h.settleHeld(put,
                     h.applyHeld(put.correlationId()));
        assertThat(h.warns("blueprint-rejected")).as("control: refused by the engine").isNotEmpty();
    }

    private void registeredVersionRefusedByTheEngine() {
        accepted(service.publishFromArtifact(SHOP, true).await());
        h.drain();
        publishRefusedByTheEngine(SHOP, ORDERS, ORDERS);
        nodesFollowTheirGoals();
        assertRolledBackAsRefused(SHOP);
        assertThat(storedBlueprint(SHOP).map(AppBlueprintValue::registerOnly)).as("1.0.0 is only registered again")
                  .isEqualTo(Option.some(true));
    }

    private void assertRolledBackAsRefused(String id) {
        assertThat(statusOf(id)).as("end of the refused publish").isEqualTo("ROLLED_BACK");
        assertThat(outcomeOf(id).map(DeploymentOutcomeValue::cause)).as("its cause")
                  .isEqualTo(Option.some("blueprint-rejected"));
    }

    private Result<?> publishAny(String id, Artifact slice, boolean fromArtifact) {
        return fromArtifact
               ? service.publishFromArtifact(id, false)
                        .await()
               : service.publish(dsl(id, slice))
                        .await();
    }

    private static void accepted(Result<?> published) {
        published.onFailure(cause -> Assertions.fail("control: not accepted: " + cause.message()));
    }

    /// A node reports that it can never run the slice.
    private void fail(Artifact slice) {
        reportFailure(slice);
        h.drain();
        h.advanceBySeconds(60);
        nodesFollowTheirGoals();
    }

    /// The FSM reads the report at the next drain.
    private void reportFailure(Artifact slice) {
        var holder = CORES.stream()
                          .filter(core -> h.store.get(new SliceDesiredKey(core, slice))
                                                 .isPresent())
                          .findFirst()
                          .orElseThrow();

        LcSupport.node(h, holder, 11).fails(slice, true);
    }

    private void assertOpen(String id) {
        assertThat(statusOf(id)).as("control: the deployment of %s is open", id).isEqualTo("IN_PROGRESS");
    }

    private void assertRefusedForTheOpenDeployment(Supplier<Result<?>> publish) {
        var attempt = outcomeOf(SHOP_V2).map(DeploymentOutcomeValue::attemptId).unwrap();
        var before = recordsOfTheShop();

        assertRefusedForTheOpenDeployment(publish.get(), SHOP_V2, attempt);
        assertThat(recordsOfTheShop()).as("records of the application").isEqualTo(before);
    }

    private static void assertRefusedForTheOpenDeployment(Result<?> published, String open, String attempt) {
        published.onSuccess(_ -> Assertions.fail("accepted while the deployment of " + open + " is open"))
                 .onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(HttpStatusAware.class,
                                                                              refusal -> assertThat(refusal.httpStatus()).isEqualTo(HttpStatus.CONFLICT)))
                 .onFailure(cause -> assertThat(cause.message()).as("open blueprint and attempt in the answer")
                                               .contains(open,
                                                         attempt,
                                                         "aether blueprints abort " + open + " --attempt " + attempt));
    }

    /// The blueprint and the outcome of every version, as committed.
    private List<Option<AetherValue>> recordsOfTheShop() {
        return Stream.of(SHOP, SHOP_V2, SHOP_V3)
                     .map(Fixtures::blueprintId)
                     .flatMap(id -> Stream.of(h.store.get(new AppBlueprintKey(id)),
                                              h.store.get(new DeploymentOutcomeKey(id))))
                     .toList();
    }

    private List<Option<AetherValue>> recordsOfTheRollout(Deployment rollout) {
        return List.of(h.store.get(new SliceTargetKey(BILLING.base())),
                       h.store.get(new VersionRoutingKey(BILLING.base())),
                       h.store.get(new AppBlueprintKey(blueprintId(PAYMENTS))),
                       h.store.get(new DeploymentKey(rollout.deploymentId())));
    }

    private Set<String> warnings() {
        return h.effects(ClusterEffect.Warn.class)
                .stream()
                .map(ClusterEffect.Warn::code)
                .collect(Collectors.toSet());
    }

    private String statusOf(String id) {
        return outcomeOf(id).map(outcome -> outcome.status()
                                                   .name())
                        .or("none");
    }

    /// The version and the owner the target of orders names, and how many nodes run that version.
    private String runningOrders() {
        return target(ORDERS).map(this::describe)
                     .or("no target");
    }

    private String describe(SliceTargetValue target) {
        var version = target.currentVersion().withQualifier();
        var owner = target.owningBlueprint().asString();

        return version + " of " + owner + " on " + running(artifact("org.example:orders:" + version)).size() + " nodes";
    }

    private DeploymentManager manager() {
        var manager = DeploymentManager.deploymentManager(cluster, h.store);

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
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

        SLICES.stream()
              .filter(artifact -> !stuck.contains(artifact))
              .forEach(node::follows);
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

    private Option<AppBlueprintValue> storedBlueprint(String blueprint) {
        return h.store.getTyped(new AppBlueprintKey(blueprintId(blueprint)), AppBlueprintValue.class);
    }

    private List<Artifact> storedSlices(String blueprint) {
        return storedBlueprint(blueprint).map(value -> value.blueprint()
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

    private Option<DeploymentOutcomeValue> outcomeOf(String blueprint) {
        return h.store.getTyped(new DeploymentOutcomeKey(blueprintId(blueprint)), DeploymentOutcomeValue.class);
    }

    private static String dsl(String id, Artifact... slices) {
        return "id = \"" + id
             + "\"\n" + Stream.of(slices)
                              .map(slice -> "\n[[slices]]\nartifact = \"" + slice.asString() + "\"\ninstances = 3\n")
                              .collect(Collectors.joining());
    }

    private Path jar(Artifact artifact, String dependencies) throws IOException {
        return jar(artifact, Map.of("META-INF/dependencies/org.example.Slice", dependencies));
    }

    /// The jar of `artifact` again, declaring the route [RouteFixtures#LIST].
    private void routedJar(Artifact artifact) throws IOException {
        var topology = """
            slice.name=Orders
            routes.count=1
            route.0.method=GET
            route.0.path=/orders
            route.0.handler=list
            route.0.version=0
            """;

        jar(artifact,
            Map.of("META-INF/dependencies/org.example.Slice", "", "META-INF/slice/Orders.manifest", topology));
    }

    private Path jar(Artifact artifact, Map<String, String> entries) throws IOException {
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
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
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
            Promise<List<R>> committed = Promise.success(h.store.process(h.store.createBatch(batch)));
            var after = afterTheNextWrite;

            afterTheNextWrite = SecondPublishTest::nothing;
            after.run();

            return committed;
        }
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
}
