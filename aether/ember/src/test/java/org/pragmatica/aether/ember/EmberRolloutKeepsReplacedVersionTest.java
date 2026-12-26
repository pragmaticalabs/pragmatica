// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.RepositoryType;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.StreamTripwireSupport.awaitUntil;
import static org.pragmatica.aether.ember.StreamTripwireSupport.sleepQuietly;
import static org.assertj.core.api.Assertions.assertThat;


/// #4328: the version a rollout replaces stays loaded and answers every request until the rollout completes, on a real three-node cluster
/// (real consensus, real leader engine, real slice loading), also when the leader is lost right after the start.
///
/// The invariant is held by the order of the start transaction's mutations: the version routing ahead of the slice target. The leader engine is
/// notified in that order, and a target change of a slice without a known routing unloads every other version of it.
///
/// Requests name version 1.0.0, so one is answered only while a node has that version loaded. The slice declares no HTTP route: how HTTP
/// requests are split between the two versions is not covered here.
@PortBudget
class EmberRolloutKeepsReplacedVersionTest {
    private static final int CORES = 3;
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan CALL_BOUND = TimeSpan.timeSpan(10).seconds();
    private static final long STATE_BOUND_MS = 120_000L;
    /// Several reconcile intervals (5 s here) with both versions loaded: a late unload of the replaced version would fall into it.
    private static final long SETTLED_MS = 15_000L;
    private static final Artifact OLD = Artifact.artifact("org.example:rollout-slice:1.0.0").unwrap();
    private static final Artifact NEW = Artifact.artifact("org.example:rollout-slice:2.0.0").unwrap();
    private static final BlueprintId OLD_APP = BlueprintId.blueprintId("org.example:rollout-app:1.0.0").unwrap();
    private static final BlueprintId NEW_APP = BlueprintId.blueprintId("org.example:rollout-app:2.0.0").unwrap();
    private static final MethodName SERVED_BY = MethodName.methodName("servedBy").unwrap();

    private static final TypeToken<String> TEXT = new TypeToken<>() {};

    private static final Pattern DEPLOYMENT_ID = Pattern.compile("\"deploymentId\"\\s*:\\s*\"([^\"]+)\"");

    @TempDir
    Path repository;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    static Promise<Slice> answering(String version) {
        return SliceMethod.sliceMethod(SERVED_BY,
                                       (String _) -> Promise.success(version),
                                       TEXT,
                                       TEXT)
                          .map(EmberRolloutKeepsReplacedVersionTest::sliceOf)
                          .async();
    }

    private static Slice sliceOf(SliceMethod<String, String> method) {
        return () -> List.<SliceMethod<?, ?>> of(method);
    }

    @Test
    @Timeout(600)
    void replacedVersion_answersEveryRequest_untilTheRolloutCompletes() throws IOException {
        startWithOldVersion();
        try (var requests = Requests.started(() -> cluster.allNodes(), EmberRolloutKeepsReplacedVersionTest::callOld)) {
            var deploymentId = startRollout();

            awaitUntil(() -> activeOn(NEW) == CORES,
                       STATE_BOUND_MS,
                       "version 2.0.0 is ACTIVE on every node; " + placement());
            sleepQuietly(SETTLED_MS);
            post("/api/v1/deploy/promote/" + deploymentId, "{}");
            sleepQuietly(SETTLED_MS);
            requests.assertAllAnswered("1.0.0");
            assertThat(activeOn(OLD)).as("version 1.0.0 is ACTIVE on every node before the rollout completes; %s",
                                         placement())
                      .isEqualTo(CORES);
            requests.close();
            post("/api/v1/deploy/complete/" + deploymentId, "{}");
        }

        awaitUntil(() -> loadedOn(OLD) == 0,
                   STATE_BOUND_MS,
                   "control: the completed rollout unloads version 1.0.0; " + placement());
        assertThat(activeOn(NEW)).as("version 2.0.0 stays ACTIVE; %s", placement()).isEqualTo(CORES);
    }

    /// The start is one transaction, so the next leader finds routing, target and record together and rebuilds with the routing known. The
    /// requests go to each surviving node's own instance: a request routed to the lost node may fail for that reason alone.
    @Test
    @Timeout(600)
    void leaderLostRightAfterTheStart_nextLeaderKeepsTheReplacedVersion() throws IOException {
        startWithOldVersion();
        var lost = cluster.currentLeader().unwrap();
        var survivors = cluster.allNodes().stream().filter(node -> !node.self()
                                                                        .id()
                                                                        .equals(lost)).toList();

        try (var requests = Requests.started(() -> survivors, EmberRolloutKeepsReplacedVersionTest::callOwnOld)) {
            startRollout();
            cluster.killNode(lost, false)
                   .await(STOP_BOUND)
                   .onFailure(cause -> failed("the leader must stop: " + cause.message()));
            awaitUntil(() -> cluster.currentLeader()
                                    .filter(id -> !id.equals(lost))
                                    .isPresent(),
                       STATE_BOUND_MS,
                       "a next leader");
            awaitUntil(() -> survivors.stream()
                                      .allMatch(node -> loaded(node, NEW)),
                       STATE_BOUND_MS,
                       "the next leader finishes the start: 2.0.0 on both survivors");
            sleepQuietly(SETTLED_MS);
            requests.assertAllAnswered("1.0.0");
        }

        survivors.forEach(EmberRolloutKeepsReplacedVersionTest::assertRolloutCommitted);
    }

    private static void assertRolloutCommitted(AetherNode node) {
        var target = node.kvStore()
                         .getTyped(AetherKey.SliceTargetKey.sliceTargetKey(OLD.base()),
                                   AetherValue.SliceTargetValue.class);
        var routing = node.kvStore()
                          .getTyped(AetherKey.VersionRoutingKey.versionRoutingKey(OLD.base()),
                                    AetherValue.VersionRoutingValue.class);

        assertThat(target.map(AetherValue.SliceTargetValue::currentVersion)).as("target on %s",
                                                                                node.self())
                  .isEqualTo(Option.some(NEW.version()));
        assertThat(routing.isPresent()).as("the version routing is committed with the target on %s",
                                           node.self())
                  .isTrue();
        assertThat(loaded(node, OLD)).as("1.0.0 is loaded on %s", node.self()).isTrue();
    }

    private void startWithOldVersion() throws IOException {
        WorkerConsumerSlice.stageJarUsingNothingDurable(repository, OLD, RolloutOldFactory.class.getName());
        WorkerConsumerSlice.stageJarUsingNothingDurable(repository, NEW, RolloutNewFactory.class.getName());
        cluster = EmberTestPorts.startedCluster(PORTS, this::stagedCluster, START_BOUND);
        awaitUntil(() -> cluster.currentLeader()
                                .isPresent(),
                   STATE_BOUND_MS,
                   "a leader");
        var applied = StreamTripwireSupport.post(leaderPort(),
                                                 "/api/v1/blueprints",
                                                 "application/toml",
                                                 """
            id = "%s"
            [[slices]]
            artifact = "%s"
            instances = %d
            """.formatted(OLD_APP.asString(), OLD.asString(), CORES));

        assertThat(applied.acked()).as("the blueprint of 1.0.0 is applied: %s", applied).isTrue();
        awaitUntil(() -> activeOn(OLD) == CORES, STATE_BOUND_MS, "version 1.0.0 is ACTIVE on every node; " + placement());
        awaitUntil(() -> cluster.allNodes()
                                .stream()
                                .allMatch(node -> "1.0.0".equals(callOld(node))),
                   STATE_BOUND_MS,
                   "every node reaches 1.0.0");
    }

    private EmberCluster stagedCluster(int basePort) {
        var created = EmberCluster.emberCluster(CORES, basePort, basePort + MGMT_OFFSET, basePort + APP_OFFSET, "t4328");

        created.withReconciliationIntervalForNewNodes(TimeSpan.timeSpan(5).seconds());
        assertThat(created.withSliceRepositories(List.of(RepositoryType.Staged.staged(repository,
                                                                                      Set.of(OLD, NEW))))
                          .isSuccess()).isTrue();

        return created;
    }

    /// Registers the blueprint of 2.0.0 (the value a register-only publish commits) and starts its rollout through the management API.
    private String startRollout() {
        var slice = ResolvedSlice.resolvedSlice(NEW, CORES, CORES, false, Set.of()).unwrap();
        var expanded = ExpandedBlueprint.expandedBlueprint(NEW_APP, List.of(slice), Option.none());
        List<KVCommand<AetherKey>> registration = List.of(new KVCommand.Put<AetherKey, AetherValue>(AetherKey.AppBlueprintKey.appBlueprintKey(NEW_APP),
                                                                                                    registeredUsingNothingDurable(expanded)));

        leader().<Object> apply(registration)
              .await(CALL_BOUND)
              .onFailure(cause -> failed("the blueprint of 2.0.0 must commit: " + cause.message()));
        var body = post("/api/v1/deploy",
                        "{\"blueprint\":\"" + NEW_APP.asString()
                       + "\",\"strategy\":\"BLUE_GREEN\",\"instances\":" + CORES
                       + "}");
        var id = DEPLOYMENT_ID.matcher(body);

        assertThat(id.find()).as("the start answers the deployment id: %s", body).isTrue();

        return id.group(1);
    }

    private static AetherValue registeredUsingNothingDurable(ExpandedBlueprint blueprint) {
        return AetherValue.AppBlueprintValue.appBlueprintValue(blueprint,
                                                               true,
                                                               AetherValue.AppBlueprintValue.NO_ATTEMPT,
                                                               Map.of(),
                                                               Map.of(NEW, List.of()),
                                                               1L);
    }

    private String post(String path, String json) {
        var response = StreamTripwireSupport.post(leaderPort(), path, json);

        assertThat(response.acked()).as("POST %s: %s", path, response).isTrue();

        return response.body();
    }

    private int leaderPort() {
        return cluster.getLeaderManagementPort()
                      .unwrap();
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .unwrap();
    }

    private long activeOn(Artifact version) {
        return leader().deploymentMap()
                     .byArtifact(version)
                     .values()
                     .stream()
                     .filter(state -> state == SliceState.ACTIVE)
                     .count();
    }

    private long loadedOn(Artifact version) {
        return cluster.allNodes()
                      .stream()
                      .filter(node -> loaded(node, version))
                      .count();
    }

    private static boolean loaded(AetherNode node, Artifact version) {
        return node.invocationHandler()
                   .localSlice(version)
                   .isPresent();
    }

    private String placement() {
        return "1.0.0=" + leader().deploymentMap()
                                .byArtifact(OLD)
             + ", 2.0.0=" + leader().deploymentMap()
                                  .byArtifact(NEW);
    }

    private static String callOld(AetherNode node) {
        return node.sliceInvoker()
                   .invoke(OLD, SERVED_BY, "who", TEXT)
                   .await(CALL_BOUND)
                   .fold(cause -> "failed: " + cause.message(),
                         answer -> answer);
    }

    private static String callOwnOld(AetherNode node) {
        return node.sliceInvoker()
                   .invokeLocal(OLD, SERVED_BY, "who", TEXT)
                   .await(CALL_BOUND)
                   .fold(cause -> "failed: " + cause.message(),
                         answer -> answer);
    }

    private static void failed(String message) {
        throw new AssertionError(message);
    }

    /// Calls every node in turn until closed and keeps every answer.
    private record Requests(AtomicBoolean running, AtomicInteger sent, Queue<String> answers, Thread caller) implements AutoCloseable {
        private static final int ENOUGH = 50;

        static Requests started(Supplier<List<AetherNode>> nodes, Function<AetherNode, String> call) {
            var running = new AtomicBoolean(true);
            var sent = new AtomicInteger();
            var answers = new ConcurrentLinkedQueue<String>();
            var caller = Thread.ofVirtual().start(() -> callWhile(running, sent, answers, nodes, call));

            return new Requests(running, sent, answers, caller);
        }

        private static void callWhile(AtomicBoolean running,
                                      AtomicInteger sent,
                                      Queue<String> answers,
                                      Supplier<List<AetherNode>> nodes,
                                      Function<AetherNode, String> call) {
            while (running.get()) {
                nodes.get().forEach(node -> answers.add(call.apply(node)));
                sent.addAndGet(nodes.get().size());
                sleepQuietly(50L);
            }
        }

        void assertAllAnswered(String version) {
            assertThat(sent.get()).as("control: requests ran during the rollout").isGreaterThan(ENOUGH);
            assertThat(answers.stream().filter(answer -> !version.equals(answer)).distinct().limit(5).toList()).as("answers other than %s among %d requests",
                                                                                                                   version,
                                                                                                                   sent.get())
                      .isEmpty();
        }

        @Override
        public void close() {
            running.set(false);
            StreamTripwireSupport.joinQuietly(caller);
        }
    }
}
