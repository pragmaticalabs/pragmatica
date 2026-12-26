// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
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

import io.netty.buffer.ByteBuf;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// BlueprintService.publish against the REAL fenced KVStore (BlueprintServiceTest's TestKVStore
/// applies every Put unconditionally, so it cannot show the version fence at work).
class BlueprintOutcomeStartFenceTest {
    private static final BlueprintId ID = BlueprintId.blueprintId("org.example:redeploy-app:1.0.0").unwrap();
    private static final Artifact SLICE = Artifact.artifact("org.example:redeploy-slice:1.0.0").unwrap();
    private static final AetherKey OUTCOME = AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(ID);
    private static final AetherKey BLUEPRINT = AetherKey.AppBlueprintKey.appBlueprintKey(ID);
    private static final String DSL = """
            id = "org.example:redeploy-app:1.0.0"

            [[slices]]
            artifact = "org.example:redeploy-slice:1.0.0"
            instances = 3
            """;

    @TempDir Path tempDir;
    private KVStore<AetherKey, AetherValue> store;
    private Repository repository;

    @BeforeEach
    void setUp() throws IOException {
        store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override public <T> void write(ByteBuf b, T o) {}
        }, new Deserializer() {
            @Override public <T> T read(ByteBuf b) {return null;}
        });
        commitLeader();
        var jar = writeJar();
        repository = artifact -> SLICE.equals(artifact)
                                 ? Result.lift(Causes::fromThrowable, () -> jar.toUri().toURL()).flatMap(url -> Location.location(artifact, url)).async()
                                 : ((Repository.Absent) () -> "absent").promise();
    }

    /// A cluster that applies into the REAL store and runs a hook before each apply (index = 0-based apply call).
    private class Node implements ClusterNode<KVCommand<AetherKey>> {
        final List<List<KVCommand<AetherKey>>> batches = new ArrayList<>();
        Consumer<Integer> before = i -> {};
        Consumer<Integer> after = i -> {};

        @Override public NodeId self() {return NodeId.nodeId("n").unwrap();}
        @Override public TopologyManager topologyManager() {return null;}
        @Override public Promise<Unit> start() {return Promise.unitPromise();}
        @Override public Promise<Unit> stop() {return Promise.unitPromise();}

        @Override public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> batch) {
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

    private static Option<DeploymentOutcomeValue> outcome(KVStore<AetherKey, AetherValue> s) {
        return s.get(OUTCOME).filter(v -> v instanceof DeploymentOutcomeValue).map(v -> (DeploymentOutcomeValue) v);
    }

    private static String committedAttempt(KVStore<AetherKey, AetherValue> s) {
        return s.get(BLUEPRINT).map(v -> ((AppBlueprintValue) v).attemptId()).or("<none>");
    }

    private void put(AetherKey key, AetherValue value) {
        store.process(store.createBatch(List.of(new KVCommand.Put<>(key, value))));
    }

    /// Seeds the terminal v6 of an earlier attempt, whose late terminal v7 commits between the read and the write of the publish.
    private Node nodeWithALateTerminal() {
        put(OUTCOME, DeploymentOutcomeValue.failed(List.of("x"), "old", 1L, 6L, "old-attempt"));
        var node = new Node();

        node.before = i -> {
            if (i == 0) {
                put(OUTCOME, DeploymentOutcomeValue.failed(List.of("x"), "late old terminal", 2L, 7L, "old-attempt"));
            }
        };
        return node;
    }

    /// B1: the first submission is refused by the late terminal; the rebuilt one commits, and the apply it opened finishes before the publish
    /// answers. Red when: the publish writes IN_PROGRESS over the SUCCEEDED of its own attempt.
    @Test
    void ownApplyFinishedBeforeTheAnswer_endsOnOwnSucceeded() {
        var node = nodeWithALateTerminal();

        node.after = i -> {
            if (i == 1) {
                put(OUTCOME, DeploymentOutcomeValue.succeeded(3L, 9L, committedAttempt(store)));
            }
        };
        BlueprintService.blueprintService(node, store, repository).publish(DSL).await().onFailure(c -> fail("publish failed: " + c.message()));

        assertThat(outcome(store).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
        assertThat(outcome(store).map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some(committedAttempt(store)));
        assertThat(node.batches.size()).as("one refused submission, the accepted one, then nothing").isEqualTo(2);
    }

    /// B2: the publish commits on its second submission, and a NEWER publish (attempt B) commits before the first one answers. Red when: the
    /// older attempt writes again over the blueprint or the outcome of B.
    @Test
    void olderAttempt_afterANewerPublish_writesNothing() {
        var node = nodeWithALateTerminal();

        node.after = i -> {
            if (i == 1) {
                var published = (AppBlueprintValue) store.get(BLUEPRINT).unwrap();

                put(BLUEPRINT, AppBlueprintValue.appBlueprintValue(published.blueprint(), false, "attempt-B", 1L));
                put(OUTCOME, DeploymentOutcomeValue.inProgress(3L, 9L, "attempt-B"));
            }
        };
        BlueprintService.blueprintService(node, store, repository).publish(DSL).await().onFailure(c -> fail("publish failed: " + c.message()));

        assertThat(node.batches.size()).as("one refused submission, the accepted one, then nothing").isEqualTo(2);
        assertThat(committedAttempt(store)).isEqualTo("attempt-B");
        assertThat(outcome(store).map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some("attempt-B"));
    }

    /// B4: the first submission is refused by the late terminal and leaves nothing behind; the rebuilt one lands one version above that terminal
    /// and carries the attempt of the blueprint committed with it. Red when: a refused submission stores its blueprint without its outcome.
    @Test
    void rebuiltPublish_carriesTheCommittedAttempt() {
        var node = nodeWithALateTerminal();
        var storedByTheRefused = new ArrayList<String>();

        node.after = i -> {
            if (i == 0) {
                storedByTheRefused.add(committedAttempt(store));
            }
        };
        BlueprintService.blueprintService(node, store, repository).publish(DSL).await().onFailure(c -> fail("publish failed: " + c.message()));

        assertThat(storedByTheRefused).containsExactly("<none>");
        assertThat(node.batches.size()).as("one refused submission, then the accepted one").isEqualTo(2);
        assertThat(outcome(store).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.IN_PROGRESS));
        assertThat(outcome(store).map(DeploymentOutcomeValue::outcomeVersion)).isEqualTo(Option.some(8L));
        assertThat(outcome(store).map(DeploymentOutcomeValue::attemptId)).isEqualTo(Option.some(committedAttempt(store)));
    }

    private Path writeJar() throws IOException {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, SLICE.asString());
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, "org.example.redeploy.RedeploySlice");
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, "1000");

        var target = tempDir.resolve("redeploy-slice-1.0.0.jar");

        try (var out = new JarOutputStream(Files.newOutputStream(target), manifest)) {
            out.putNextEntry(new ZipEntry("org/example/redeploy/"));
            out.closeEntry();
        }

        return target;
    }
}
