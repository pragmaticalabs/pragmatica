// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.api.routes.SliceRoutesScaleFloorTest.BLUEPRINT_ID;
import static org.pragmatica.aether.api.routes.SliceRoutesScaleFloorTest.SLICE;

/// #2662: the scale route's read-modify-write of a slice target is correct whatever order consensus commits it in.
///
/// The route reads the target and writes the scaled value. The write is held here while a racing change commits into the real
/// `KVStore`, then the held write commits after it — the reverse of the order the two were decided in. A plain put lands either way:
/// after a blueprint delete it re-creates the deleted blueprint's target (an orphan), after a republish it reverts the target to the
/// version it read (the stale value wins), and over a target the blueprint wrote meanwhile its creation drops the owner. The fenced
/// write is refused in each case, and its rebuild reads what committed.
class SliceRoutesScaleOrderingTest {
    private static final Artifact V2 = Artifact.artifact("org.example:svc-a:2.0.0").unwrap();
    private static final SliceTargetKey TARGET_KEY = SliceTargetKey.sliceTargetKey(SLICE.base());
    private static final AppBlueprintKey BLUEPRINT_KEY = AppBlueprintKey.appBlueprintKey(BLUEPRINT_ID);

    private KVStore<AetherKey, AetherValue> store;
    private final List<Held> held = new ArrayList<>();

    private record Held(List<KVCommand<AetherKey>> batch, Promise<List<Object>> promise) {}

    @BeforeEach
    void leaderAndBlueprint() {
        store = SliceRoutesScaleFloorTest.fencedStore();
    }

    /// Control of the instrument: with nothing racing, the scale commits.
    @Test
    void scale_nothingRaces_scaledTargetCommits() {
        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(SLICE, 2)));

        var response = scaleTo(4);

        commitAllAsTheyArrive();

        assertThat(status(response)).isEqualTo(HttpStatus.OK);
        assertThat(committedTarget().map(SliceTargetValue::targetInstances)).isEqualTo(Option.some(4));
    }

    /// The blueprint is deleted and its target removed after the read; the scale commits last. It must not re-create the target.
    @Test
    void scale_deleteCommitsFirst_doesNotRecreateTheTarget() {
        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(SLICE, 2)));

        var response = scaleTo(4);

        commit(new KVCommand.Remove<>(BLUEPRINT_KEY));
        commit(new KVCommand.Remove<>(TARGET_KEY));
        commitAllAsTheyArrive();

        assertThat(committedTarget()).as("no target is re-created for a deleted blueprint").isEqualTo(Option.none());
        assertThat(status(response)).as("the request lost to the delete").isEqualTo(HttpStatus.CONFLICT);
    }

    /// A republish moves the target to v2 after the read; the scale commits last. The v1 value it read must not win.
    @Test
    void scale_republishCommitsFirst_doesNotRevertTheVersion() {
        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(SLICE, 2)));

        var response = scaleTo(4);

        commit(new KVCommand.Put<>(BLUEPRINT_KEY, blueprintOf(V2)));
        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(V2, 2)));
        commitAllAsTheyArrive();

        var committed = committedTarget().unwrap();

        assertThat(committed.currentVersion()).as("the republished version is not reverted").isEqualTo(V2.version());
        assertThat(committed.targetInstances()).as("the rebuilt write scales the moved target").isEqualTo(4);
        assertThat(status(response)).isEqualTo(HttpStatus.OK);
    }

    /// A republish raises the slice's minimum above the requested count after the first submission. The rebuild scales the moved target, so
    /// it is held to that target's minimum: refused as if the minimum had been there from the start, and nothing is written.
    @Test
    void scale_republishRaisesTheMinimumFirst_refusedAndTargetUnchanged() {
        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(SLICE, 3)));

        var response = scaleTo(4);
        var republished = ownedTarget(V2, 5, 5);

        commit(new KVCommand.Put<>(BLUEPRINT_KEY, blueprintOf(V2)));
        commit(new KVCommand.Put<>(TARGET_KEY, republished));
        commitAllAsTheyArrive();

        assertThat(committedTarget()).as("the republished target is unchanged").isEqualTo(Option.some(republished));
        assertBelowMinimum(response.join());
    }

    /// Nothing races: a count below the committed minimum is refused and nothing is submitted.
    @Test
    void scale_belowTheMinimum_refusedAndNothingSubmitted() {
        var target = ownedTarget(SLICE, 5, 5);

        commit(new KVCommand.Put<>(TARGET_KEY, target));

        var response = SliceRoutesScaleFloorTest.scale(node(), 4);

        assertBelowMinimum(response);
        assertThat(heldCount()).as("submissions").isZero();
        assertThat(committedTarget()).isEqualTo(Option.some(target));
    }

    /// The blueprint is deleted after the read while its target is still committed (its removal has not committed yet). The scale is
    /// refused by the owner witness, and its rebuild refuses to write the orphan: the request answers 409 and the target is unchanged.
    @Test
    void scale_blueprintDeleteCommitsFirst_targetStillCommitted_refusedWithConflict() {
        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(SLICE, 2)));

        var response = scaleTo(4);

        commit(new KVCommand.Remove<>(BLUEPRINT_KEY));
        commitAllAsTheyArrive();

        assertThat(committedTarget().map(SliceTargetValue::targetInstances)).as("the orphan is not scaled").isEqualTo(Option.some(2));
        assertThat(status(response)).as("the request lost to the delete").isEqualTo(HttpStatus.CONFLICT);
    }

    /// No target yet, so the route creates one (a register-only blueprint's slice). The blueprint is deleted before the creation commits:
    /// the creation must not leave an unowned target that no delete will ever sweep.
    @Test
    void scaleCreate_deleteCommitsFirst_createsNoTarget() {
        var response = scaleTo(4);

        commit(new KVCommand.Remove<>(BLUEPRINT_KEY));
        commitAllAsTheyArrive();

        assertThat(committedTarget()).as("no unowned target outlives the deleted blueprint").isEqualTo(Option.none());
        assertThat(status(response)).isEqualTo(HttpStatus.CONFLICT);
    }

    /// No target yet; the blueprint's own target put commits before the creation. The creation must not replace it (dropping its owner):
    /// its rebuild scales the committed target instead.
    @Test
    void scaleCreate_blueprintTargetCommitsFirst_scalesItAndKeepsTheOwner() {
        var response = scaleTo(4);

        commit(new KVCommand.Put<>(TARGET_KEY, ownedTarget(SLICE, 3)));
        commitAllAsTheyArrive();

        var committed = committedTarget().unwrap();

        assertThat(committed.owningBlueprint()).as("the blueprint's ownership survives").isEqualTo(Option.some(BLUEPRINT_ID));
        assertThat(committed.targetInstances()).isEqualTo(4);
        assertThat(status(response)).isEqualTo(HttpStatus.OK);
    }

    /// With nothing racing, the slice's first target is created and names the blueprint that declares the slice. Red when: it names no owner,
    /// so another blueprint may take the slice (#4395).
    @Test
    void scaleCreate_nothingRaces_createsTheTargetOwnedByItsBlueprint() {
        var response = scaleTo(4);

        commitAllAsTheyArrive();

        assertThat(status(response)).isEqualTo(HttpStatus.OK);
        assertThat(committedTarget().map(SliceTargetValue::owningBlueprint)).isEqualTo(Option.some(Option.some(BLUEPRINT_ID)));
    }

    /// Two blueprints declare the slice and no target says which one owns it. A target created here would name no owner, and no blueprint
    /// could change or remove it afterwards. Red when: the scale creates it, or picks one of the blueprints by read order.
    @Test
    void scaleCreate_twoBlueprintsDeclareTheSlice_isRefusedAndCreatesNoTarget() {
        var other = BlueprintId.blueprintId("org.example:other-app:1.0.0").unwrap();

        commit(new KVCommand.Put<>(AppBlueprintKey.appBlueprintKey(other), blueprintOf(other, SLICE)));
        var response = answeredOrSubmitted(4);

        commitAllAsTheyArrive();

        assertThat(status(response)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.join().body()).contains(BLUEPRINT_ID.asString(), other.asString());
        assertThat(committedTarget()).as("no target without an owner").isEqualTo(Option.none());
    }

    /// Versions of one blueprint are one owner. Red when: the refusal counts blueprint records instead of blueprints.
    @Test
    void scaleCreate_twoVersionsOfOneBlueprintDeclareTheSlice_createsATargetOwnedByTheBlueprint() {
        var next = BlueprintId.blueprintId(BLUEPRINT_ID.base().asString() + ":9.0.0").unwrap();

        commit(new KVCommand.Put<>(AppBlueprintKey.appBlueprintKey(next), blueprintOf(next, SLICE)));
        var response = answeredOrSubmitted(4);

        commitAllAsTheyArrive();

        assertThat(status(response)).isEqualTo(HttpStatus.OK);
        assertThat(committedTarget().flatMap(SliceTargetValue::owningBlueprint).map(BlueprintId::base)).isEqualTo(Option.some(BLUEPRINT_ID.base()));
    }

    /// The next versions are registered only, so 1.0.0 is the one that deploys. Red when: the owner depends on the order the records are read
    /// in, or a registered version is preferred.
    @Test
    void scaleCreate_oneVersionDeploysAndOthersAreRegistered_namesTheDeployingVersion() {
        List.of("2.0.0", "3.0.0", "4.0.0", "5.0.0", "6.0.0")
            .forEach(version -> commitVersion(version, SLICE, true));

        assertThat(ownerNamedByTheFirstScale()).isEqualTo(Option.some(BLUEPRINT_ID));
    }

    /// Every version deploys and only 1.0.0 declares the scaled version of the slice. Red when: the owner is a version that declares another one.
    @Test
    void scaleCreate_oneVersionDeclaresTheScaledArtifact_namesThatVersion() {
        List.of("2.0.0", "3.0.0", "4.0.0", "5.0.0", "6.0.0")
            .forEach(version -> commitVersion(version, V2, false));

        assertThat(ownerNamedByTheFirstScale()).isEqualTo(Option.some(BLUEPRINT_ID));
    }

    /// Nothing else tells the versions apart. Red when: they are compared as text (9.0.0 above 10.0.0) or a pre-release is above its release.
    @Test
    void scaleCreate_versionsDeclareTheSameArtifact_namesTheHighestVersion() {
        List.of("2.0.0", "9.0.0", "10.0.0-rc1", "10.0.0", "3.0.0")
            .forEach(version -> commitVersion(version, SLICE, false));

        assertThat(ownerNamedByTheFirstScale()).isEqualTo(Option.some(versionOfTheBlueprint("10.0.0")));
    }

    private Option<BlueprintId> ownerNamedByTheFirstScale() {
        var response = answeredOrSubmitted(4);

        commitAllAsTheyArrive();
        assertThat(status(response)).isEqualTo(HttpStatus.OK);

        return committedTarget().flatMap(SliceTargetValue::owningBlueprint);
    }

    private void commitVersion(String version, Artifact slice, boolean registerOnly) {
        var id = versionOfTheBlueprint(version);

        commit(new KVCommand.Put<>(AppBlueprintKey.appBlueprintKey(id),
                                   AppBlueprintValue.appBlueprintValue(blueprintOf(id, slice).blueprint(), registerOnly, 1L)));
    }

    private static BlueprintId versionOfTheBlueprint(String version) {
        return BlueprintId.blueprintId(BLUEPRINT_ID.base().asString() + ":" + version).unwrap();
    }

    /// A refusal answers without a submission, so waiting for one would time out.
    private CompletableFuture<SliceRoutesScaleFloorTest.RecordingResponseWriter> answeredOrSubmitted(int instances) {
        var response = CompletableFuture.supplyAsync(() -> SliceRoutesScaleFloorTest.scale(node(), instances));

        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> response.isDone() || heldCount() > 0);

        return response;
    }

    private CompletableFuture<SliceRoutesScaleFloorTest.RecordingResponseWriter> scaleTo(int instances) {
        var response = CompletableFuture.supplyAsync(() -> SliceRoutesScaleFloorTest.scale(node(), instances));

        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> heldCount() > 0);

        return response;
    }

    private SliceRoutesScaleFloorTest.ScaleManageableNode node() {
        return new SliceRoutesScaleFloorTest.ScaleManageableNode(SliceRoutesScaleFloorTest.listingBlueprintService(), store, this::hold);
    }

    private static void assertBelowMinimum(SliceRoutesScaleFloorTest.RecordingResponseWriter response) {
        assertThat(response.status.get()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.body()).contains("Requested 4 instances but the slice's minAvailable is 5");
    }

    private synchronized Promise<List<Object>> hold(List<KVCommand<AetherKey>> batch) {
        var promise = Promise.<List<Object>> promise();

        held.add(new Held(List.copyOf(batch), promise));

        return promise;
    }

    private synchronized int heldCount() {
        return held.size();
    }

    private synchronized void commitOldest() {
        var entry = held.removeFirst();

        entry.promise().succeed(store.<Object> process(store.createBatch(entry.batch())));
    }

    /// Commits the held write, then each rebuild the refusal submits, until none arrives for a while.
    private void commitAllAsTheyArrive() {
        var quietUntil = System.currentTimeMillis() + 300;

        while (System.currentTimeMillis() < quietUntil) {
            if (heldCount() > 0) {
                commitOldest();
                quietUntil = System.currentTimeMillis() + 300;
            } else {
                Thread.onSpinWait();
            }
        }
    }

    private static HttpStatus status(CompletableFuture<SliceRoutesScaleFloorTest.RecordingResponseWriter> response) {
        return response.join().status.get();
    }

    private Option<SliceTargetValue> committedTarget() {
        return store.get(TARGET_KEY).filter(SliceTargetValue.class::isInstance).map(SliceTargetValue.class::cast);
    }

    private void commit(KVCommand<AetherKey> command) {
        store.process(store.createBatch(List.of(command)));
    }

    private static SliceTargetValue ownedTarget(Artifact slice, int instances) {
        return ownedTarget(slice, instances, 1);
    }

    private static SliceTargetValue ownedTarget(Artifact slice, int instances, int minimum) {
        return SliceTargetValue.sliceTargetValue(slice.version(), instances, minimum, Option.some(BLUEPRINT_ID), Option.none(), Option.none(), Option.none());
    }

    private static AppBlueprintValue blueprintOf(Artifact slice) {
        return blueprintOf(BLUEPRINT_ID, slice);
    }

    private static AppBlueprintValue blueprintOf(BlueprintId id, Artifact slice) {
        var resolved = ResolvedSlice.resolvedSlice(slice, 3, false).unwrap();

        return AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(id, List.of(resolved)), 1L);
    }
}
