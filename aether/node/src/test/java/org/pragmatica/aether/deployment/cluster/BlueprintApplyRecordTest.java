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
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.ULID;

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
    private static final AetherKey APPLY = AetherKey.DeploymentApplyKey.deploymentApplyKey(ID);
    private static final AetherKey BLUEPRINT = AetherKey.AppBlueprintKey.appBlueprintKey(ID);
    /// Mirrors `BlueprintServiceInstance.MAX_OUTCOME_START_ATTEMPTS` (an instance field there, so not referenceable): a drift turns the budget test red.
    private static final int APPLY_RECORD_BUDGET = 5;
    private static final AetherKey OUTCOME = AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID);
    /// `DecidedWrite.MAX_SUBMISSIONS`, as a literal: the bound is what the test pins.
    private static final int SUBMISSIONS = 3;
    private static final String DSL = """
            id = "org.example:app:1.0.0"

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
        store = newStore();
        var jar = writeJar();

        repository = artifact -> Result.lift(Causes::fromThrowable, () -> jar.toUri().toURL()).flatMap(url -> Location.location(artifact, url)).async();
    }

    private static KVStore<AetherKey, AetherValue> newStore() {
        return new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override
            public <T> void write(ByteBuf b, T o) {}
        }, new Deserializer() {
            @Override
            public <T> T read(ByteBuf b) {
                return null;
            }
        });
    }

    /// A cluster that applies into the REAL store; `drop` removes the commands it matches before they are applied (a write that does not land).
    /// `newer` refuses the submission of that index as older than the newer write it gives (#4334): the newer write is committed, nothing of the
    /// submission is applied, and the service's store sees the newer write only with the next applied batch. A read (`Get`) answers from `committed`.
    private final class Node implements ClusterNode<KVCommand<AetherKey>> {
        final List<List<KVCommand<AetherKey>>> batches = new ArrayList<>();
        Predicate<KVCommand<AetherKey>> drop = _ -> false;
        Consumer<Integer> after = _ -> {};
        IntFunction<Option<List<KVCommand<AetherKey>>>> newer = _ -> Option.none();
        final KVStore<AetherKey, AetherValue> committed = newStore();
        private final List<List<KVCommand<AetherKey>>> unseen = new ArrayList<>();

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
            if (batch.getFirst() instanceof KVCommand.Get<?>) {
                return Promise.success(committed.process(committed.createBatch(batch)));
            }

            var index = batches.size();

            batches.add(List.copyOf(batch));

            return newer.apply(index).fold(() -> applied(index, batch), winner -> refused(batch, winner));
        }

        private <R> Promise<List<R>> applied(int index, List<KVCommand<AetherKey>> batch) {
            var landing = batch.stream().filter(drop.negate()).toList();

            unseen.forEach(late -> store.process(store.createBatch(late)));
            unseen.clear();
            committed.process(committed.createBatch(landing));
            store.process(store.createBatch(landing));
            after.accept(index);

            return Promise.success(Collections.emptyList());
        }

        private <R> Promise<List<R>> refused(List<KVCommand<AetherKey>> late, List<KVCommand<AetherKey>> winner) {
            if (!winner.isEmpty()) {
                committed.process(committed.createBatch(winner));
                unseen.add(winner);
            }

            return StaleSubmission.staleSubmission(late.getFirst().key(), ULID.NIL, 7).promise();
        }

        /// A write of another node that every store has seen.
        void commit(List<KVCommand<AetherKey>> commands) {
            committed.process(committed.createBatch(commands));
            store.process(store.createBatch(commands));
        }

        <V extends AetherValue> Option<V> held(AetherKey key, Class<V> type) {
            return committed.get(key).filter(type::isInstance).map(type::cast);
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

        service.publish(DSL).await();

        assertThat(apply().map(DeploymentApplyValue::previous)).as("NT-86: a same-id previous is wrong").isEqualTo(Option.some(Option.some(first)));
    }

    /// Otherwise the blueprint of the committed target's prior version.
    @Test
    void aNewVersion_capturesTheBlueprintOfTheCommittedTargetsPriorVersion() {
        var prior = AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(PRIOR_ID, List.of()), 1L);

        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.AppBlueprintKey.appBlueprintKey(PRIOR_ID), prior))));
        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.SliceTargetKey.sliceTargetKey(SLICE.base()),
                                                                    SliceTargetValue.sliceTargetValue(Artifact.artifact("org.example:app-slice:0.9.0").unwrap().version(), 2, 1)))));

        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await();

        assertThat(apply().map(DeploymentApplyValue::previous)).isEqualTo(Option.some(Option.some(prior)));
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
        var firstBatches = node.batches.size();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey && node.batches.size() == firstBatches + 1;
        service.publish(DSL).await();
        var second = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

        assertThat(node.batches.size()).as("the record was retried").isGreaterThan(firstBatches + 1);
        assertThat(apply().map(DeploymentApplyValue::previous)).as("R-4.1.2 on the retry").isEqualTo(Option.some(Option.some(first)));
    }

    // -- #4334: a confirmation write refused as older than a newer write -------------------------------------------------------
    /// Batch 0 is the publish; an earlier attempt's terminal lands over its IN_PROGRESS, so batch 1 is the first repeat of the outcome start.
    private Node publishedUnderAnEarlierTerminal() {
        var node = new Node();

        node.after = index -> {
            if (index == 0) {
                node.commit(List.of(terminal("an-earlier-attempt")));
            }
        };

        return node;
    }

    /// Batch 0 is the publish without its apply record, so batch 1 is the first repeat of the record.
    private Node publishedWithoutItsApplyRecord() {
        var node = new Node();

        node.drop = command -> command.key() instanceof AetherKey.DeploymentApplyKey && node.batches.size() == 1;

        return node;
    }

    private Result<PublishedBlueprint> publish(Node node) {
        return BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();
    }

    private KVCommand<AetherKey> terminal(String attempt) {
        return new KVCommand.Put<>(OUTCOME, DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), attempt));
    }

    private KVCommand<AetherKey> newerPublish() {
        var mine = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

        return new KVCommand.Put<>(BLUEPRINT, AppBlueprintValue.appBlueprintValue(mine.blueprint(), mine.registerOnly(), "a-newer-attempt", mine.publishedAt() + 1L));
    }

    private static Option<List<KVCommand<AetherKey>>> overtaken(boolean refused, Supplier<KVCommand<AetherKey>> winner) {
        return refused ? Option.some(List.of(winner.get())) : Option.none();
    }

    /// The winner is one more terminal of the earlier attempt, which the service's own store has not seen: the repeat must be the successor of the
    /// value READ after the refusal, or the fence drops it.
    @Test
    void aRefusedOutcomeStart_isWrittenAgain_asTheSuccessorOfTheCommittedTerminal() {
        var node = publishedUnderAnEarlierTerminal();

        node.newer = index -> overtaken(index == 1, () -> terminal("an-earlier-attempt"));

        var result = publish(node);
        var outcome = node.held(OUTCOME, DeploymentOutcomeValue.class).unwrap();

        assertThat(result.isSuccess()).as("a committed publish must not answer failure").isTrue();
        assertThat(node.batches).as("publish, refused repeat, repeat").hasSize(3);
        assertThat(outcome.status()).isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        assertThat(outcome.describesAttempt(committedAttempt())).isTrue();
        assertThat(outcome.outcomeVersion()).as("publish 1, terminal 2, winner 3, repeat 4").isEqualTo(4L);
    }

    /// The apply finished meanwhile: its terminal is the newer write, and replacing it with IN_PROGRESS would erase the real outcome.
    @Test
    void aRefusedOutcomeStart_isNotWrittenOverThisAttemptsOwnTerminal() {
        var node = publishedUnderAnEarlierTerminal();

        node.newer = index -> overtaken(index == 1, () -> terminal(committedAttempt()));

        assertThat(publish(node).isSuccess()).isTrue();
        assertThat(node.batches).as("nothing is written after the refusal").hasSize(2);
        assertThat(node.held(OUTCOME, DeploymentOutcomeValue.class).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
    }

    @Test
    void aRefusedOutcomeStart_isNotWrittenForAnIdANewerPublishOwns() {
        var node = publishedUnderAnEarlierTerminal();

        node.newer = index -> overtaken(index == 1, this::newerPublish);

        assertThat(publish(node).isSuccess()).isTrue();
        assertThat(node.batches).as("nothing is written after the refusal").hasSize(2);
    }

    /// #972: an outcome start that never lands does not fail the publish, and refusals are no different. Bounded, and the terminal stays.
    @Test
    void anOutcomeStartRefusedEveryTime_endsBounded_andThePublishSucceeds() {
        var node = publishedUnderAnEarlierTerminal();

        node.newer = index -> index > 0 ? Option.some(List.of()) : Option.none();

        assertThat(publish(node).isSuccess()).isTrue();
        assertThat(node.batches).as("the publish batch plus the bounded submissions").hasSize(1 + SUBMISSIONS);
        assertThat(node.held(OUTCOME, DeploymentOutcomeValue.class).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
    }

    /// The winner is the record of an earlier attempt. The repeat is the SAME put: `previous` is what this publish overwrote (R-4.1.2).
    @Test
    void aRefusedApplyRecord_isWrittenAgain_asTheSamePut() {
        var node = publishedWithoutItsApplyRecord();

        node.newer = index -> overtaken(index == 1, () -> new KVCommand.Put<>(APPLY, new DeploymentApplyValue("an-earlier-attempt", Option.none(), 1L)));

        assertThat(publish(node).isSuccess()).as("a committed publish must not answer failure").isTrue();
        assertThat(node.batches).as("publish, refused repeat, repeat").hasSize(3);
        assertThat(node.batches.get(2)).isEqualTo(node.batches.get(1));
        assertThat(node.held(APPLY, DeploymentApplyValue.class).map(DeploymentApplyValue::attemptId)).isEqualTo(Option.some(committedAttempt()));
    }

    /// The apply closed meanwhile. Writing its record again would open it a second time.
    @Test
    void aRefusedApplyRecord_isNotWrittenAfterThisAttemptClosed() {
        var node = publishedWithoutItsApplyRecord();

        node.newer = index -> overtaken(index == 1, () -> terminal(committedAttempt()));

        assertThat(publish(node).isSuccess()).isTrue();
        assertThat(node.batches).as("nothing is written after the refusal").hasSize(2);
        assertThat(node.held(APPLY, DeploymentApplyValue.class).isEmpty()).as("the closed apply is not reopened").isTrue();
    }

    @Test
    void aRefusedApplyRecord_isNotWrittenForAnIdANewerPublishOwns() {
        var node = publishedWithoutItsApplyRecord();

        node.newer = index -> overtaken(index == 1, this::newerPublish);

        assertThat(publish(node).isSuccess()).isTrue();
        assertThat(node.batches).as("nothing is written after the refusal").hasSize(2);
        assertThat(node.held(APPLY, DeploymentApplyValue.class).isEmpty()).isTrue();
    }

    /// NT-118 holds for refusals too: the record is not there, so the publish says so, with the refusals as the source.
    @Test
    void anApplyRecordRefusedEveryTime_endsBounded_andIsReported() {
        var node = publishedWithoutItsApplyRecord();

        node.newer = index -> index > 0 ? Option.some(List.of()) : Option.none();

        var cause = publish(node).fold(Option::some, _ -> Option.<Cause> none()).unwrap();

        assertThat(cause.message()).contains("apply record did not land");
        assertThat(cause.source().map(Cause::message).or("<none>")).contains("each of " + SUBMISSIONS + " submissions was refused");
        assertThat(node.batches).as("the publish batch plus the bounded submissions").hasSize(1 + SUBMISSIONS);
    }

    private long outcomeVersion() {
        return store.get(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID)).map(v -> ((DeploymentOutcomeValue) v).outcomeVersion() + 1).or(1L);
    }

    private Path writeJar() throws IOException {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, SLICE.asString());
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, "org.example.app.AppSlice");
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, "1000");

        var target = tempDir.resolve("app-slice-1.0.0.jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target), manifest)) {
            out.putNextEntry(new ZipEntry("org/example/app/"));
            out.closeEntry();
        }

        return target;
    }
}
