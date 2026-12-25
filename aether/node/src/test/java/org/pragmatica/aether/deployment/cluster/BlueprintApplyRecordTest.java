// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// W-28a (phase-3 design 9.2, 8.3 B17; spec Q8, R-4.1.1..R-4.1.3, NT-86, NT-118): the publish batch carries the apply record **under FSM2 only**,
/// with `previous` captured as R-4.1.2 says, and the publish confirms the record landed instead of reporting a publish that can never complete
/// (without an open apply no SUCCEEDED is ever written). MT-14p. Against the real fenced `KVStore`, as `BlueprintOutcomeStartFenceTest` does.
class BlueprintApplyRecordTest {
    private static final BlueprintId ID = BlueprintId.blueprintId("org.example:app:1.0.0").unwrap();
    private static final BlueprintId PRIOR_ID = BlueprintId.blueprintId("org.example:app:0.9.0").unwrap();
    private static final BlueprintId OTHER_ID = BlueprintId.blueprintId("org.example:other:1.0.0").unwrap();
    private static final long ONE_HOUR_MS = 3_600_000L;
    private static final Artifact SLICE = Artifact.artifact("org.example:app-slice:1.0.0").unwrap();
    /// The slice version that runs before the publish.
    private static final Artifact PRIOR_SLICE = Artifact.artifact("org.example:app-slice:0.9.0").unwrap();
    private static final Artifact NEW_SLICE = Artifact.artifact("org.example:added-slice:1.0.0").unwrap();
    private static final AetherKey APPLY = AetherKey.DeploymentApplyKey.deploymentApplyKey(ID);
    private static final AetherKey PRIOR_APPLY = AetherKey.DeploymentApplyKey.deploymentApplyKey(PRIOR_ID);
    private static final AetherKey BLUEPRINT = AetherKey.AppBlueprintKey.appBlueprintKey(ID);
    /// Mirrors `BlueprintServiceInstance.MAX_OUTCOME_START_ATTEMPTS` (an instance field there, so not referenceable): a drift turns the budget test red.
    private static final int APPLY_RECORD_BUDGET = 5;
    private static final Serializer NO_WRITES = new Serializer() {
        @Override
        public <T> void write(ByteBuf b, T o) {}
    };
    private static final Deserializer NO_READS = new Deserializer() {
        @Override
        public <T> T read(ByteBuf b) {
            return null;
        }
    };
    private static final String DSL = """
            id = "org.example:app:1.0.0"

            [[slices]]
            artifact = "org.example:app-slice:1.0.0"
            instances = 3
            """;
    private static final String TWO_SLICES_DSL = """
            id = "org.example:app:1.0.0"

            [[slices]]
            artifact = "org.example:added-slice:1.0.0"
            instances = 3

            [[slices]]
            artifact = "org.example:app-slice:1.0.0"
            instances = 3
            """;

    @TempDir
    Path tempDir;

    private KVStore<AetherKey, AetherValue> store;
    private Repository repository;

    @BeforeEach
    void setUp() throws IOException {
        store = new KVStore<>(MessageRouter.mutable(), NO_WRITES, NO_READS);
        writeJar(SLICE);
        writeJar(NEW_SLICE);

        repository = artifact -> Result.lift(Causes::fromThrowable, () -> jarOf(artifact).toUri().toURL()).flatMap(url -> Location.location(artifact, url)).async();
    }

    /// A cluster that applies into the REAL store; `drop` removes the commands it matches before they are applied (a write that does not land).
    private final class Node implements ClusterNode<KVCommand<AetherKey>> {
        final List<List<KVCommand<AetherKey>>> batches = new ArrayList<>();
        Predicate<KVCommand<AetherKey>> drop = _ -> false;
        Consumer<Integer> after = _ -> {};

        @Override
        public NodeId self() {
            return NodeId.nodeId("n").unwrap();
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
            var index = batches.size();

            batches.add(List.copyOf(batch));
            store.process(store.createBatch(batch.stream().filter(drop.negate()).toList()));
            after.accept(index);

            return Promise.success(Collections.emptyList());
        }
    }

    private Option<DeploymentApplyValue> apply() {
        return store.get(APPLY).filter(v -> v instanceof DeploymentApplyValue).map(v -> (DeploymentApplyValue) v);
    }

    private String committedAttempt() {
        return store.get(BLUEPRINT).map(v -> ((AppBlueprintValue) v).attemptId()).or("<none>");
    }

    private boolean batchWritesApplyRecord(Node node) {
        return node.batches.stream().flatMap(List::stream).anyMatch(command -> command.key() instanceof AetherKey.DeploymentApplyKey);
    }

    // -- W-28a: gated by the engine ----------------------------------------------------------------------------------------
    @Test
    void underLegacy_thePublishBatchHasNoApplyRecord() {
        var node = new Node();

        BlueprintService.blueprintService(node, store, repository, false).publish(DSL).await().onFailure(cause -> assertThat(cause.message()).isNull());

        assertThat(batchWritesApplyRecord(node)).as("MT-14p: the record is written under LEGACY").isFalse();
        assertThat(apply().isEmpty()).isTrue();
    }

    @Test
    void underFsm2_thePublishBatchOpensTheApplyRecord_ofItsOwnAttempt() {
        var node = new Node();

        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await().onFailure(cause -> assertThat(cause.message()).isNull());

        assertThat(batchWritesApplyRecord(node)).as("NT-86: the publish batch lacks the apply record").isTrue();
        assertThat(apply().map(DeploymentApplyValue::attemptId)).isEqualTo(Option.some(committedAttempt()));
        assertThat(apply().map(DeploymentApplyValue::previous)).as("a first publish restores nothing: previous = none, which means delete").isEqualTo(Option.some(Option.none()));
    }

    /// The record rides the SAME batch as the blueprint and the IN_PROGRESS outcome, so a reader never sees a blueprint with no open apply.
    @Test
    void theApplyRecord_ridesTheSameBatchAsTheBlueprintAndItsOutcome() {
        var node = new Node();

        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        var first = node.batches.getFirst();

        assertThat(first).anyMatch(command -> command.key() instanceof AetherKey.AppBlueprintKey);
        assertThat(first).anyMatch(command -> command.key() instanceof AetherKey.DeploymentOutcomeKey);
        assertThat(first).anyMatch(command -> command.key() instanceof AetherKey.DeploymentApplyKey);
    }

    /// The ARTIFACT publish path builds its batch in `buildAllCommands`, a different builder from the DSL path's: the apply record must ride that
    /// batch too (F1 survivor adep-BlueprintService-12: dropping `record.onPresent(commands::add)` there left every DSL-path test green).
    @Test
    void publishFromArtifact_underFsm2_theApplyRecordRidesTheSameBatchAsTheBlueprint() throws IOException {
        var node = new Node();

        publishFromArtifact(node);

        var first = node.batches.getFirst();

        assertThat(first).anyMatch(command -> command.key() instanceof AetherKey.AppBlueprintKey);
        assertThat(first).as("the artifact path's batch carries the apply record").anyMatch(command -> command.key() instanceof AetherKey.DeploymentApplyKey);
        assertThat(apply().map(DeploymentApplyValue::attemptId)).isEqualTo(Option.some(committedAttempt()));
    }

    // -- C-4395-OWNER am10: the publish time follows the stored records ------------------------------------------------------
    @Test
    void publish_storedRecordAheadOfTheClock_isStampedAfterIt() {
        var ahead = storeOtherPublishedAt(System.currentTimeMillis() + ONE_HOUR_MS);

        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await().onFailure(cause -> assertThat(cause.message()).isNull());

        assertThat(committedPublishedAt()).isEqualTo(ahead + 1);
    }

    @Test
    void publishFromArtifact_storedRecordAheadOfTheClock_isStampedAfterIt() throws IOException {
        var ahead = storeOtherPublishedAt(System.currentTimeMillis() + ONE_HOUR_MS);

        publishFromArtifact(new Node());

        assertThat(committedPublishedAt()).isEqualTo(ahead + 1);
    }

    @Test
    void publish_storedRecordBehindTheClock_isStampedWithTheClock() {
        var before = System.currentTimeMillis();

        storeOtherPublishedAt(1L);
        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await().onFailure(cause -> assertThat(cause.message()).isNull());

        assertThat(committedPublishedAt()).isBetween(before, System.currentTimeMillis());
    }

    private long storeOtherPublishedAt(long publishedAt) {
        var other = AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(OTHER_ID, List.of()), publishedAt);

        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.AppBlueprintKey.appBlueprintKey(OTHER_ID), other))));

        return publishedAt;
    }

    private long committedPublishedAt() {
        return store.get(BLUEPRINT).map(v -> ((AppBlueprintValue) v).publishedAt()).unwrap();
    }

    private void publishFromArtifact(Node node) throws IOException {
        var blueprintArtifact = Artifact.artifact("org.example:app-blueprint:1.0.0").unwrap();
        var blueprintJar = tempDir.resolve("app-blueprint-1.0.0.jar");

        try (var out = new JarOutputStream(Files.newOutputStream(blueprintJar))) {
            out.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            out.write(DSL.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        Repository artifactRepository = requested -> requested.equals(blueprintArtifact)
                                                     ? Result.lift(Causes::fromThrowable, () -> blueprintJar.toUri().toURL()).flatMap(url -> Location.location(requested, url)).async()
                                                     : repository.locate(requested);

        BlueprintService.blueprintService(node, store, artifactRepository, true)
                        .publishFromArtifact(blueprintArtifact.asString())
                        .await()
                        .onFailure(cause -> assertThat(cause.message()).isNull());
    }

    // -- R-4.1.2: previous ---------------------------------------------------------------------------------------------------
    /// The same-id overwritten value is what a rollback restores.
    @Test
    void aRepublishOfTheSameId_capturesTheOverwrittenBlueprint() {
        var node = new Node();
        var service = BlueprintService.blueprintService(node, store, repository, true);

        service.publish(DSL).await();
        var first = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

        closeApply(DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), first.attemptId()));

        service.publish(DSL).await();

        assertThat(apply().map(DeploymentApplyValue::previous)).as("NT-86: a same-id previous is wrong").isEqualTo(Option.some(Option.some(first)));
    }

    /// Otherwise the blueprint of the committed target's prior version.
    @Test
    void aNewVersion_capturesTheBlueprintOfTheCommittedTargetsPriorVersion() {
        var prior = priorBlueprint("completed", false);

        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.AppBlueprintKey.appBlueprintKey(PRIOR_ID), prior))));
        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.SliceTargetKey.sliceTargetKey(SLICE.base()),
                                                                    SliceTargetValue.sliceTargetValue(PRIOR_SLICE.version(), 2, 1)))));

        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await();

        assertThat(apply().map(DeploymentApplyValue::previous)).isEqualTo(Option.some(Option.some(prior)));
    }

    // -- #4534: an open version is not recorded, what it recorded is ------------------------------------------------------------
    /// Three publishes in a row while the one before is open: each records the version that completed before the first of them.
    @Test
    void aChainOfOpenPublishes_recordsTheLastVersionThatCompleted() {
        var service = BlueprintService.blueprintService(new Node(), store, repository, true);

        service.publish(DSL).await();
        var completed = committed();

        closeApply(DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), completed.attemptId()));
        for (var publish = 1; publish <= 3; publish++) {
            service.publish(DSL).await();
            assertThat(previous()).as("open publish " + publish).isEqualTo(Option.some(completed));
        }
    }

    /// With no completed version before them, every publish of the chain records none.
    @Test
    void aPublishOverAnOpenFirstPublish_recordsNone() {
        var service = BlueprintService.blueprintService(new Node(), store, repository, true);

        service.publish(DSL).await();
        service.publish(DSL).await();
        service.publish(DSL).await();

        assertThat(previous()).isEqualTo(Option.none());
    }

    /// The prior version the target names is still open: what its apply recorded is recorded, unchanged.
    @Test
    void aNewVersionOverAnOpenOne_recordsWhatThatApplyRecorded() {
        var completed = priorBlueprint("completed", false);

        targetPriorVersion(priorBlueprint("open", false), new DeploymentApplyValue("open", Option.some(completed), 1L));
        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await();

        assertThat(previous()).isEqualTo(Option.some(completed));
    }

    /// An apply row whose attempt has a terminal outcome is closed.
    @Test
    void aNewVersionOverAnApplyWithATerminalOutcome_recordsThatVersion() {
        var prior = priorBlueprint("closed", false);

        targetPriorVersion(prior, new DeploymentApplyValue("closed", Option.none(), 1L));
        put(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(PRIOR_ID), DeploymentOutcomeValue.succeeded(2L, 1L, "closed"));
        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await();

        assertThat(previous()).isEqualTo(Option.some(prior));
    }

    // -- #4534: which earlier version is the predecessor ------------------------------------------------------------------------
    /// #4534: the version of the application and the version of its slice have nothing in common: the slice finds the application version.
    @Test
    void aSliceVersionThatDiffersFromTheApplicationVersion_recordsTheVersionThatDeclaresIt() {
        var ran = stored(appVersion("0.5.0", "ran", false, 1L, PRIOR_SLICE));

        run(PRIOR_SLICE);

        assertThat(predecessorOf(DSL)).isEqualTo(Option.some(ran));
    }

    /// #4534: the new version has two slices and only one of them ran before. The load order of independent slices is arbitrary, so each is the one that ran once.
    @ParameterizedTest
    @ValueSource(strings = {"org.example:app-slice:0.9.0", "org.example:added-slice:0.9.0"})
    void aVersionWithANewSlice_recordsTheVersionThatRanTheOther(String slice) {
        var running = Artifact.artifact(slice).unwrap();
        var ran = stored(appVersion("0.9.0", "ran", false, 1L, running));

        run(running);

        assertThat(predecessorOf(TWO_SLICES_DSL)).isEqualTo(Option.some(ran));
    }

    /// #4534: application 0.9.0 is not what runs, although slice 0.9.0 is: application 0.9.5 declares that slice.
    @Test
    void anOlderApplicationVersionEqualToTheRunningSliceVersion_isNotTaken() {
        stored(appVersion("0.9.0", "older", false, 1L, sliceVersion("0.5.0")));
        var ran = stored(appVersion("0.9.5", "ran", false, 2L, PRIOR_SLICE));

        run(PRIOR_SLICE);

        assertThat(predecessorOf(DSL)).isEqualTo(Option.some(ran));
    }

    /// #4534: a version published later that declares the slice at another version than the running one is not what runs.
    @Test
    void aNewerVersionThatDeclaresTheSliceAtAnotherVersion_isNotTaken() {
        var ran = stored(appVersion("0.5.0", "ran", false, 1L, PRIOR_SLICE));

        stored(appVersion("0.9.0", "newer", false, 2L, sliceVersion("0.6.0")));
        run(PRIOR_SLICE);

        assertThat(predecessorOf(DSL)).isEqualTo(Option.some(ran));
    }

    /// #4534: two versions declare the running slice: the one published last is taken, also when its version is the lower one.
    @Test
    void twoVersionsThatDeclareTheRunningSlice_theOnePublishedLastIsRecorded() {
        stored(appVersion("0.6.0", "first", false, 1L, PRIOR_SLICE));
        var last = stored(appVersion("0.5.0", "last", false, 2L, PRIOR_SLICE));

        run(PRIOR_SLICE);

        assertThat(predecessorOf(DSL)).isEqualTo(Option.some(last));
    }

    /// #4534: a version that was only registered never ran: the version before it that did is taken.
    @Test
    void aRegisteredVersionThatDeclaresTheRunningSlice_isNotTaken() {
        var ran = stored(appVersion("0.5.0", "ran", false, 1L, PRIOR_SLICE));

        stored(appVersion("0.9.0", "registered", true, 2L, PRIOR_SLICE));
        run(PRIOR_SLICE);

        assertThat(predecessorOf(DSL)).isEqualTo(Option.some(ran));
    }

    /// #4534: with nothing but a registration before it, a publish records none.
    @Test
    void aPublishAfterOnlyARegistrationOfAnotherVersion_recordsNone() {
        targetPriorVersion(priorBlueprint("registered", true), new DeploymentApplyValue("registered", Option.none(), 1L));

        assertThat(predecessorOf(DSL)).isEqualTo(Option.none());
    }

    /// Control: no earlier version of the application declares a slice of the new one, and what runs belongs to another application.
    @Test
    void aVersionThatSharesNoSliceWithAnEarlierOne_recordsNone() {
        stored(appVersion("0.5.0", "ran", false, 1L, NEW_SLICE));
        stored(AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(OTHER_ID, List.of(resolved(PRIOR_SLICE))), false, "other", 2L));
        run(PRIOR_SLICE);
        run(NEW_SLICE);

        assertThat(predecessorOf(DSL)).isEqualTo(Option.none());
    }

    private Option<AppBlueprintValue> predecessorOf(String dsl) {
        BlueprintService.blueprintService(new Node(), store, repository, true)
                        .publish(dsl)
                        .await()
                        .onFailure(cause -> assertThat(cause.message()).isNull());

        return previous();
    }

    private AppBlueprintValue stored(AppBlueprintValue value) {
        put(AetherKey.AppBlueprintKey.appBlueprintKey(value.blueprint().id()), value);

        return value;
    }

    private void run(Artifact slice) {
        put(AetherKey.SliceTargetKey.sliceTargetKey(slice.base()), SliceTargetValue.sliceTargetValue(slice.version(), 2, 1));
    }

    private static AppBlueprintValue appVersion(String version, String attempt, boolean registerOnly, long publishedAt, Artifact slice) {
        var id = BlueprintId.blueprintId("org.example:app:" + version).unwrap();

        return AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(id, List.of(resolved(slice))), registerOnly, attempt, publishedAt);
    }

    private static ResolvedSlice resolved(Artifact slice) {
        return ResolvedSlice.resolvedSlice(slice, 2, 1, false, Set.of()).unwrap();
    }

    private static Artifact sliceVersion(String version) {
        return Artifact.artifact("org.example:app-slice:" + version).unwrap();
    }

    /// The rollback of the open version commits while the publish reads: the publish takes the version and its apply from one state of the store,
    /// so it does not take the failed version for a closed one.
    @Test
    void aRollbackCommittedWhileThePublishReads_doesNotMakeTheFailedVersionThePredecessor() {
        var node = new Node();
        var racing = new RacingStore();

        store = racing;
        var completed = priorBlueprint("completed", false);

        targetPriorVersion(priorBlueprint("open", false), new DeploymentApplyValue("open", Option.some(completed), 1L));
        racing.beforeApplyRead = () -> store.process(store.createBatch(List.of(new KVCommand.Remove<AetherKey>(PRIOR_APPLY),
                                                                              new KVCommand.Remove<AetherKey>(AetherKey.AppBlueprintKey.appBlueprintKey(PRIOR_ID)))));
        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(previous()).isEqualTo(Option.some(completed));
    }

    private static final class RacingStore extends KVStore<AetherKey, AetherValue> {
        Runnable beforeApplyRead = () -> {};

        RacingStore() {
            super(MessageRouter.mutable(), NO_WRITES, NO_READS);
        }

        @Override
        public Option<AetherValue> get(AetherKey key) {
            if (key.equals(PRIOR_APPLY)) {
                beforeApplyRead.run();
            }

            return super.get(key);
        }
    }

    private AppBlueprintValue committed() {
        return store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();
    }

    private Option<AppBlueprintValue> previous() {
        return apply().flatMap(DeploymentApplyValue::previous);
    }

    private static AppBlueprintValue priorBlueprint(String attempt, boolean registerOnly) {
        return appVersion("0.9.0", attempt, registerOnly, 1L, PRIOR_SLICE);
    }

    /// `prior` is stored with `apply`, and the committed target runs its version.
    private void targetPriorVersion(AppBlueprintValue prior, DeploymentApplyValue apply) {
        put(AetherKey.AppBlueprintKey.appBlueprintKey(PRIOR_ID), prior);
        put(PRIOR_APPLY, apply);
        put(AetherKey.SliceTargetKey.sliceTargetKey(SLICE.base()),
            SliceTargetValue.sliceTargetValue(PRIOR_SLICE.version(), 2, 1));
    }

    private void put(AetherKey key, AetherValue value) {
        store.process(store.createBatch(List.of(new KVCommand.Put<>(key, value))));
    }

    /// The attempt ends: its apply record goes and its terminal outcome is committed.
    private void closeApply(DeploymentOutcomeValue terminal) {
        store.process(store.createBatch(List.of(new KVCommand.Remove<AetherKey>(APPLY))));
        put(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID), terminal);
    }

    // -- NT-118: the record is confirmed ---------------------------------------------------------------------------------------
    /// A publish whose apply record did not land is not reported confirmed: with no open apply the FSM never writes SUCCEEDED.
    @Test
    void aPublishWhoseApplyRecordNeverLands_isNotReportedConfirmed() {
        var node = new Node();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey;

        var result = BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(result.isFailure()).as("NT-118").isTrue();
        result.onSuccess(published -> assertThat(published).isNull()).onFailure(cause -> assertThat(cause.message()).contains("apply record did not land"));
        assertThat(node.batches.size()).as("the confirmation retried within its budget").isGreaterThan(2);
    }

    /// The confirmation's retry budget is exact: the publish batch plus `MAX_OUTCOME_START_ATTEMPTS` re-applications of the record, then the
    /// failure (F1 survivor adep-BlueprintService-05: `>` instead of `>=` allowed one re-application more).
    @Test
    void aPublishWhoseApplyRecordNeverLands_retriesExactlyTheBudget_thenFails() {
        var node = new Node();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey;

        var result = BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(result.isFailure()).isTrue();
        assertThat(node.batches.size()).as("the publish batch plus the budgeted re-applications").isEqualTo(1 + APPLY_RECORD_BUDGET);
    }

    /// The ARTIFACT publish path confirms its apply record through its own call site (`applyAllCommands`), separate from the DSL path's: its retry
    /// budget is the same exact one (F1 survivor adep-BlueprintService-13: the artifact path's initial attempt `0` -> `1` cost one re-application and
    /// every DSL-path budget test stayed green).
    @Test
    void publishFromArtifact_whoseApplyRecordNeverLands_retriesExactlyTheBudget_thenFails() throws IOException {
        var blueprintArtifact = Artifact.artifact("org.example:app-blueprint:1.0.0").unwrap();
        var blueprintJar = tempDir.resolve("app-blueprint-1.0.0.jar");

        try (var out = new JarOutputStream(Files.newOutputStream(blueprintJar))) {
            out.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            out.write(DSL.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        Repository artifactRepository = requested -> requested.equals(blueprintArtifact)
                                                     ? Result.lift(Causes::fromThrowable, () -> blueprintJar.toUri().toURL()).flatMap(url -> Location.location(requested, url)).async()
                                                     : repository.locate(requested);
        var node = new Node();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey;

        var result = BlueprintService.blueprintService(node, store, artifactRepository, true).publishFromArtifact(blueprintArtifact.asString()).await();

        assertThat(result.isFailure()).isTrue();
        assertThat(node.batches.size()).as("the artifact publish batch plus the budgeted re-applications").isEqualTo(1 + APPLY_RECORD_BUDGET);
    }

    /// The positive control, and the case where the apply already closed: the cluster FSM finished before the confirmation read, so the record is
    /// gone and this attempt's terminal outcome is committed. That is a landed record, not a missing one.
    @Test
    void aPublishWhoseApplyAlreadyClosed_isConfirmed() {
        var node = new Node();

        node.after = index -> {
            if (index == 0) {
                var attempt = committedAttempt();

                store.process(store.createBatch(List.of(new KVCommand.Remove<AetherKey>(APPLY))));
                store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID),
                                                                            DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), attempt)))));
            }
        };

        var result = BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(node.batches).as("no retry of a record that already did its job").hasSize(1);
    }

    /// A terminal outcome that describes ANOTHER attempt is not this attempt's closure: only the outcome of this attempt means the apply did its job.
    /// It lands after the outcome start was confirmed (the first retry of the record), so the failure is the record's, not the outcome's.
    @Test
    void aTerminalOutcomeOfAnotherAttempt_isNotThisAttemptsClosure() {
        var node = new Node();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey;
        node.after = index -> {
            if (index == 1) {
                store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID),
                                                                            DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), "an-earlier-attempt")))));
            }
        };

        var result = BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(result.isFailure()).as("the other attempt's SUCCEEDED does not confirm this publish").isTrue();
        result.onFailure(cause -> assertThat(cause.message()).contains("apply record did not land"));
    }

    /// A newer publish owns the id: the blueprint now carries its attempt, so this attempt's record is superseded, not missing, and is not retried.
    @Test
    void aNewerPublishOfTheId_supersedesThisAttempt_andIsNotRetried() {
        var node = new Node();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey;
        node.after = index -> {
            if (index == 0) {
                var mine = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

                store.process(store.createBatch(List.of(new KVCommand.Put<>(BLUEPRINT, AppBlueprintValue.appBlueprintValue(mine.blueprint(), mine.registerOnly(), "a-newer-attempt", 1L)))));
            }
        };

        var result = BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(node.batches).as("superseded: no retry").hasSize(1);
    }

    /// R-4.1.2 on the confirmation retry: a same-id republish whose apply record misses its first batch is retried; the retried record's `previous` must still be the
    /// blueprint the republish overwrote (R-4.1.2), not the republish itself.
    @Test
    void aRetriedRecord_keepsThePreviousThePublishOverwrote() {
        var node = new Node();
        var service = BlueprintService.blueprintService(node, store, repository, true);

        service.publish(DSL).await();
        var first = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

        closeApply(DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), first.attemptId()));
        var firstBatches = node.batches.size();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey && node.batches.size() == firstBatches + 1;
        service.publish(DSL).await();
        var second = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

        assertThat(node.batches.size()).as("the record was retried").isGreaterThan(firstBatches + 1);
        assertThat(apply().map(DeploymentApplyValue::previous)).as("R-4.1.2 on the retry").isEqualTo(Option.some(Option.some(first)));
    }

    private long outcomeVersion() {
        return store.get(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID)).map(v -> ((DeploymentOutcomeValue) v).outcomeVersion() + 1).or(1L);
    }

    private Path jarOf(Artifact slice) {
        return tempDir.resolve(slice.artifactId().id() + "-" + slice.version().withQualifier() + ".jar");
    }

    private void writeJar(Artifact slice) throws IOException {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, slice.asString());
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, "org.example.app.AppSlice");
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, "1000");

        try (var out = new JarOutputStream(Files.newOutputStream(jarOf(slice)), manifest)) {
            out.putNextEntry(new ZipEntry("org/example/app/"));
            out.closeEntry();
        }
    }
}
