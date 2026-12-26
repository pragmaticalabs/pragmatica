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
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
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
import static org.assertj.core.api.Assertions.fail;

/// W-28a (phase-3 design 9.2, 8.3 B17; spec Q8, R-4.1.1..R-4.1.3, NT-86, NT-118): the publish batch carries the apply record **under FSM2 only**,
/// with `previous` captured as R-4.1.2 says. The record commits in the one transaction that stores the blueprint and its outcome, so a publish
/// that answers success has it (without an open apply no SUCCEEDED is ever written). MT-14p. Against the real fenced `KVStore`, as
/// `BlueprintOutcomeStartFenceTest` does.
class BlueprintApplyRecordTest {
    private static final BlueprintId ID = BlueprintId.blueprintId("org.example:app:1.0.0").unwrap();
    private static final BlueprintId PRIOR_ID = BlueprintId.blueprintId("org.example:app:0.9.0").unwrap();
    private static final BlueprintId OTHER_ID = BlueprintId.blueprintId("org.example:other:1.0.0").unwrap();
    private static final long ONE_HOUR_MS = 3_600_000L;
    private static final Artifact SLICE = Artifact.artifact("org.example:app-slice:1.0.0").unwrap();
    private static final AetherKey APPLY = AetherKey.DeploymentApplyKey.deploymentApplyKey(ID);
    private static final AetherKey BLUEPRINT = AetherKey.AppBlueprintKey.appBlueprintKey(ID);
    private static final AetherKey OUTCOME = AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID);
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
        store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override
            public <T> void write(ByteBuf b, T o) {}
        }, new Deserializer() {
            @Override
            public <T> T read(ByteBuf b) {
                return null;
            }
        });
        commitLeader();
        var jar = writeJar(SLICE);

        repository = artifact -> Result.lift(Causes::fromThrowable, () -> jar.toUri().toURL()).flatMap(url -> Location.location(artifact, url)).async();
    }

    /// A cluster that applies into the REAL store and answers what the store answered, with a hook around each write (index = 0-based write).
    private final class Node implements ClusterNode<KVCommand<AetherKey>> {
        final List<List<KVCommand<AetherKey>>> batches = new ArrayList<>();
        Consumer<Integer> before = _ -> {};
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
            before.accept(index);

            Promise<List<R>> committed = Promise.success(store.process(store.createBatch(batch)));

            after.accept(index);

            return committed;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader() {
        var untyped = (KVStore<StructuredKey, Object>) (KVStore) store;

        untyped.process(untyped.createBatch(List.of(new KVCommand.Put<StructuredKey, Object>(LeaderKey.INSTANCE,
                                                                                             LeaderValue.leaderValue(NodeId.nodeId("n").unwrap(), 1L)))));
    }

    private void put(AetherKey key, AetherValue value) {
        store.process(store.createBatch(List.of(new KVCommand.Put<>(key, value))));
    }

    /// A terminal of an earlier attempt commits: the publish read the outcome before it, so its transaction is refused.
    private void commitEarlierTerminal() {
        put(OUTCOME, DeploymentOutcomeValue.failed(List.of("x"), "late", 2L, outcomeVersion(), "an-earlier-attempt"));
    }

    /// The committed attempt succeeds: a publish over an open deployment is refused.
    /// The deployment completes as the engine leaves it: the target of the slice names the version, and the outcome is terminal.
    private void endTheDeployment() {
        put(AetherKey.SliceTargetKey.sliceTargetKey(SLICE.base()), SliceTargetValue.sliceTargetValue(SLICE.version(), 2, ID));
        endTheAttempt();
    }

    private void endTheAttempt() {
        put(OUTCOME, DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), committedAttempt()));
    }

    private Option<DeploymentOutcomeValue> outcome() {
        return store.get(OUTCOME).map(v -> (DeploymentOutcomeValue) v);
    }

    private Option<DeploymentApplyValue> apply() {
        return store.get(APPLY).filter(v -> v instanceof DeploymentApplyValue).map(v -> (DeploymentApplyValue) v);
    }

    private String committedAttempt() {
        return store.get(BLUEPRINT).map(v -> ((AppBlueprintValue) v).attemptId()).or("<none>");
    }

    private boolean batchWritesApplyRecord(Node node) {
        return node.batches.stream().flatMap(List::stream).flatMap(BlueprintApplyRecordTest::writtenKeys).anyMatch(APPLY::equals);
    }

    private static Stream<Object> writtenKeys(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               ? transaction.mutations().stream().map(mutation -> mutation.key())
               : Stream.of(command.key());
    }

    /// Every submission of the publish wrote the three records together, in one command.
    private static void assertThreeRecordsInEveryWrite(Node node) {
        assertThat(node.batches).allSatisfy(batch -> assertThat(batch).singleElement()
                                                                      .satisfies(command -> assertThat(writtenKeys(command).toList()).contains(BLUEPRINT, OUTCOME, APPLY)));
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

    /// The record commits in the SAME transaction as the blueprint and the IN_PROGRESS outcome, so a reader never sees a blueprint with no open
    /// apply, and nothing is written after it.
    @Test
    void theApplyRecord_ridesTheSameTransactionAsTheBlueprintAndItsOutcome() {
        var node = new Node();

        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await();

        assertThat(node.batches).hasSize(1);
        assertThreeRecordsInEveryWrite(node);
    }

    /// The ARTIFACT publish path: its apply record commits in the blueprint's transaction too (F1 survivor adep-BlueprintService-12: dropping the
    /// record there left every DSL-path test green).
    @Test
    void publishFromArtifact_underFsm2_theApplyRecordRidesTheSameTransactionAsTheBlueprint() throws IOException {
        var node = new Node();

        publishFromArtifact(node);

        assertThat(node.batches).hasSize(1);
        assertThreeRecordsInEveryWrite(node);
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
    /// The target names the same version, so its overwritten value is what a rollback restores.
    @Test
    void aRepublishOfTheSameId_capturesTheOverwrittenBlueprint() {
        var node = new Node();
        var service = BlueprintService.blueprintService(node, store, repository, true);

        service.publish(DSL).await();
        var first = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

        endTheDeployment();
        service.publish(DSL).await().onFailure(cause -> fail(cause.message()));

        assertThat(apply().map(DeploymentApplyValue::previous)).as("NT-86: a same-id previous is wrong").isEqualTo(Option.some(Option.some(first)));
    }

    /// Red when: a version that was deployed once, and that no target names any more, is recorded as the one that runs.
    @Test
    void aRepublishOfTheSameId_thatNoTargetNames_restoresNothing() {
        var service = BlueprintService.blueprintService(new Node(), store, repository, true);

        service.publish(DSL).await().onFailure(cause -> fail(cause.message()));
        endTheAttempt();
        service.publish(DSL).await().onFailure(cause -> fail(cause.message()));

        assertThat(apply().map(DeploymentApplyValue::previous)).isEqualTo(Option.some(Option.none()));
    }

    /// The blueprint the committed target names as its owner.
    @Test
    void aNewVersion_capturesTheBlueprintOfTheCommittedTargetsPriorVersion() {
        var prior = AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(PRIOR_ID, List.of()), 1L);

        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.AppBlueprintKey.appBlueprintKey(PRIOR_ID), prior))));
        store.process(store.createBatch(List.of(new KVCommand.Put<>(AetherKey.SliceTargetKey.sliceTargetKey(SLICE.base()),
                                                                    SliceTargetValue.sliceTargetValue(Artifact.artifact("org.example:app-slice:0.9.0").unwrap().version(), 2, PRIOR_ID)))));

        BlueprintService.blueprintService(new Node(), store, repository, true).publish(DSL).await().onFailure(cause -> assertThat(cause.message()).isNull());

        assertThat(apply().map(DeploymentApplyValue::previous)).isEqualTo(Option.some(Option.some(prior)));
    }

    // -- #4534: targetsBefore ------------------------------------------------------------------------------------------------
    /// Red when: the record misses a slice that only the published version or only its predecessor declares, or it holds a target that changed
    /// before the commit: the predecessor-only target moves between the read and the write, so the first submission is refused.
    @Test
    void aNewVersion_recordsTheOwnerAndVersionOfEverySliceOfBothVersions() {
        var before = Artifact.artifact("org.example:app-slice:0.9.0").unwrap();
        var onlyBefore = Artifact.artifact("org.example:app-retired:0.9.0").unwrap();
        var onlyNow = Artifact.artifact("org.example:app-added:1.0.0").unwrap();
        var prior = AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(PRIOR_ID,
                                                                                           List.of(ResolvedSlice.resolvedSlice(before, 2, false).unwrap(),
                                                                                                   ResolvedSlice.resolvedSlice(onlyBefore, 2, false).unwrap())),
                                                        1L);
        var shared = SliceTargetValue.sliceTargetValue(before.version(), 2, PRIOR_ID);
        var moved = SliceTargetValue.sliceTargetValue(onlyBefore.version(), 5, PRIOR_ID);
        var node = new Node();

        put(AetherKey.AppBlueprintKey.appBlueprintKey(PRIOR_ID), prior);
        put(AetherKey.SliceTargetKey.sliceTargetKey(before.base()), shared);
        put(AetherKey.SliceTargetKey.sliceTargetKey(onlyBefore.base()), SliceTargetValue.sliceTargetValue(onlyBefore.version(), 2, PRIOR_ID));
        node.before = index -> {
            if (index == 0) {
                put(AetherKey.SliceTargetKey.sliceTargetKey(onlyBefore.base()), moved);
            }
        };
        BlueprintService.blueprintService(node, store, this::locateOwnJar, true)
                        .publish(DSL + """

                            [[slices]]
                            artifact = "org.example:app-added:1.0.0"
                            instances = 3
                            """)
                        .await()
                        .onFailure(cause -> fail(cause.message()));

        assertThat(node.batches).as("one refused submission, the rebuilt one").hasSize(2);
        assertThat(apply().map(DeploymentApplyValue::targetsBefore)).isEqualTo(Option.some(Map.of(before.base(),
                                                                                                  Option.some(shared),
                                                                                                  onlyBefore.base(),
                                                                                                  Option.some(moved),
                                                                                                  onlyNow.base(),
                                                                                                  Option.none())));
    }

    private Promise<Location> locateOwnJar(Artifact artifact) {
        return Result.lift(Causes::fromThrowable, () -> writeJar(artifact).toUri().toURL()).flatMap(url -> Location.location(artifact, url)).async();
    }

    // -- NT-118: a publish that answers success has its record ----------------------------------------------------------------
    /// Red when: a publish answers success although its transaction was never accepted, or leaves a part of it behind. Without an open apply the
    /// FSM never writes SUCCEEDED, so such a deployment would never end.
    @Test
    void aPublishWhoseTransactionIsNeverAccepted_fails_andStoresNothing() {
        var node = new Node();

        node.before = _ -> commitEarlierTerminal();

        assertRefusedEveryTime(node, BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await());
    }

    /// The same for the ARTIFACT publish path.
    @Test
    void publishFromArtifact_whoseTransactionIsNeverAccepted_fails_andStoresNothing() throws IOException {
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

        node.before = _ -> commitEarlierTerminal();

        assertRefusedEveryTime(node,
                               BlueprintService.blueprintService(node, store, artifactRepository, true).publishFromArtifact(blueprintArtifact.asString()).await());
    }

    /// The submissions are exactly the first one and the allowed rebuilds, each with all three records; none of them landed.
    private void assertRefusedEveryTime(Node node, Result<?> result) {
        result.onSuccess(published -> fail("published: " + published))
              .onFailure(cause -> assertThat(cause).isInstanceOf(SliceTargetFenceError.Contended.class));
        assertThat(node.batches).hasSize(1 + SliceTargetFence.MAX_REBUILDS);
        assertThreeRecordsInEveryWrite(node);
        assertThat(store.get(BLUEPRINT)).isEqualTo(Option.none());
        assertThat(store.get(APPLY)).isEqualTo(Option.none());
        assertThat(outcome().map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some("an-earlier-attempt"));
    }

    /// The apply ends before the publish answers: its record is gone and the outcome of this attempt is terminal. Red when: the publish writes
    /// again and opens the ended apply a second time, or replaces its outcome.
    @Test
    void aPublishWhoseApplyAlreadyClosed_succeeds_andWritesNothingMore() {
        var node = new Node();

        node.after = _ -> {
            store.process(store.createBatch(List.of(new KVCommand.Remove<AetherKey>(APPLY))));
            put(OUTCOME, DeploymentOutcomeValue.succeeded(2L, outcomeVersion(), committedAttempt()));
        };

        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await().onFailure(cause -> fail(cause.message()));

        assertThat(node.batches).hasSize(1);
        assertThat(apply()).isEqualTo(Option.none());
        assertThat(outcome().map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
    }

    /// A terminal of ANOTHER attempt commits between the read and the write. Red when: the publish takes it for the end of its own apply and
    /// answers without its records, or commits a part of them beside it.
    @Test
    void aTerminalOutcomeOfAnotherAttempt_isNotThisAttemptsClosure() {
        var node = new Node();

        node.before = index -> {
            if (index == 0) {
                commitEarlierTerminal();
            }
        };

        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await().onFailure(cause -> fail(cause.message()));

        assertThat(node.batches).as("one refused submission, then the rebuilt one").hasSize(2);
        assertThat(apply().map(DeploymentApplyValue::attemptId)).isEqualTo(Option.some(committedAttempt()));
        assertThat(outcome().map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.IN_PROGRESS));
        assertThat(outcome().map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some(committedAttempt()));
    }

    /// A newer publish commits before this one answers. Red when: this one writes again and replaces a record of the newer attempt.
    @Test
    void aNewerPublishOfTheId_keepsItsRecords() {
        var node = new Node();
        var newer = DeploymentApplyValue.deploymentApplyValue(ID, "a-newer-attempt", Option.none(), 3L, Map.of());

        node.after = _ -> {
            var mine = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();

            put(BLUEPRINT, AppBlueprintValue.appBlueprintValue(mine.blueprint(), mine.registerOnly(), "a-newer-attempt", 1L));
            put(OUTCOME, DeploymentOutcomeValue.inProgress(3L, outcomeVersion(), "a-newer-attempt"));
            put(APPLY, newer);
        };

        BlueprintService.blueprintService(node, store, repository, true).publish(DSL).await().onFailure(cause -> fail(cause.message()));

        assertThat(node.batches).hasSize(1);
        assertThat(committedAttempt()).isEqualTo("a-newer-attempt");
        assertThat(apply()).isEqualTo(Option.some(newer));
        assertThat(outcome().map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some("a-newer-attempt"));
    }

    /// R-4.1.2 on a rebuild: another publish of the id commits between the read and the write of this one. Red when: the rebuilt record still
    /// names the blueprint of the first read, which a rollback would then restore over the one this publish replaced.
    @Test
    void aRebuiltPublish_recordsThePreviousItReallyOverwrote() {
        var node = new Node();
        var service = BlueprintService.blueprintService(node, store, repository, true);

        service.publish(DSL).await().onFailure(cause -> fail(cause.message()));
        var first = store.get(BLUEPRINT).map(v -> (AppBlueprintValue) v).unwrap();
        var between = AppBlueprintValue.appBlueprintValue(first.blueprint(), false, "attempt-between", 1L);

        endTheDeployment();
        node.before = index -> {
            if (index == 1) {
                put(BLUEPRINT, between);
            }
        };
        service.publish(DSL).await().onFailure(cause -> fail(cause.message()));

        assertThat(node.batches).as("the first publish, one refused submission, the rebuilt one").hasSize(3);
        assertThat(apply().map(DeploymentApplyValue::previous)).isEqualTo(Option.some(Option.some(between)));
    }

    private long outcomeVersion() {
        return store.get(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID)).map(v -> ((DeploymentOutcomeValue) v).outcomeVersion() + 1).or(1L);
    }

    private Path writeJar(Artifact slice) throws IOException {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, slice.asString());
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, "org.example.app.AppSlice");
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, "1000");

        var target = tempDir.resolve(slice.asString().replace(':', '-') + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target), manifest)) {
            out.putNextEntry(new ZipEntry("org/example/app/"));
            out.closeEntry();
        }

        return target;
    }
}
