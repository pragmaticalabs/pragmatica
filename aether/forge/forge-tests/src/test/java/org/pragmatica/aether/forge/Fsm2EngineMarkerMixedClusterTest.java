// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.deployment.EngineMarkerGuard;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.http.JdkHttpOperations.jdkHttpOperations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// W-29's late-genesis arm (phase-3 design 8.2 and 9.2; MT-29): FSM2 members that are up before the lineage mint commits (both marker keys
/// absent) wait and never refuse. The two mixed-engine arms (an FSM2 newcomer in a LEGACY cluster and the converse) went with the LEGACY engine
/// (#2768): a LEGACY node cannot be built. The FSM2 refusal of a LEGACY-marked cluster is pinned in `EngineMarkerGuardTest` (aether/node).
///
/// A sampler reads every live node's engine-marker guard every 25 ms for the whole arm.
@Tag("Heavy")
@Execution(ExecutionMode.SAME_THREAD)
class Fsm2EngineMarkerMixedClusterTest {
    private static final Duration WAIT = Duration.ofSeconds(240);

    private final HttpOperations http = jdkHttpOperations();
    private final ForgePorts portBlock = ForgePorts.forgePorts();
    private EmberCluster cluster;
    private Sampler sampler;

    @AfterEach
    void tearDown() {
        if (sampler != null) {
            sampler.stop();
        }

        if (cluster != null) {
            LifecycleAwait.bestEffort("cluster stop in tearDown()", cluster, cluster.stop());
        }
    }

    // W-29 late-genesis arm; MT-29 (both keys absent treated as LEGACY).
    // Red when: a member that is up while both keys are absent is ever in a mismatch state or refuses, or any member exits.
    @Test
    void fsm2Members_upBeforeTheMintCommits_waitAndNeverRefuse() {
        cluster = emberCluster(3, portBlock.cluster(), portBlock.mgmt(), portBlock.appHttp(), "w29g");
        sampler = Sampler.start(cluster);
        LifecycleAwait.settled("cluster start", cluster, cluster.start());
        awaitHealthyLeaderWithMarker();
        await().atMost(WAIT)
             .until(() -> cluster.allNodes()
                                 .stream()
                                 .allMatch(node -> guardOf(node) == EngineMarkerGuard.State.OPEN));
        sampler.stop();
        System.out.println("W29 late-genesis guard states seen: " + sampler.states());
        assertThat(sampler.states()).as("the arm saw a member waiting on both keys absent").contains("WAITING");
        assertThat(sampler.states()).as("no member was ever in a mismatch state or refused")
                  .containsOnly("WAITING", "OPEN");
        assertThat(cluster.allNodes()
                          .stream()
                          .map(node -> node.self()
                                           .id())
                          .filter(id -> cluster.exitCodeOf(id)
                                               .isPresent())
                          .toList()).as("no member exited")
                  .isEmpty();
    }

    private void awaitHealthyLeaderWithMarker() {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(500)).until(() -> cluster.currentLeader()
                                                                                     .isPresent());
        await().atMost(WAIT).pollInterval(Duration.ofMillis(500)).until(this::allNodesHealthy);
        await().atMost(WAIT)
             .pollInterval(Duration.ofMillis(250))
             .until(() -> markerOf(leader()).equals(Option.some(DeploymentEngine.FSM2)));
    }

    private static Option<DeploymentEngine> markerOf(AetherNode node) {
        return node.kvStore()
                   .getTyped(AetherKey.DeploymentEngineKey.deploymentEngineKey(),
                             AetherValue.DeploymentEngineValue.class)
                   .map(AetherValue.DeploymentEngineValue::engine);
    }

    private static EngineMarkerGuard.State guardOf(AetherNode node) {
        return node.deploymentWiring()
                   .guard()
                   .state();
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .or(() -> cluster.allNodes()
                                       .getFirst());
    }

    private boolean allNodesHealthy() {
        return cluster.status()
                      .nodes()
                      .stream()
                      .allMatch(node -> httpGet(node.mgmtPort(),
                                                "/api/v1/health").contains("\"quorum\":true"));
    }

    private String httpGet(int port, String path) {
        return send(HttpRequest.newBuilder()
                               .uri(URI.create("http://localhost:" + port + path))
                               .GET()
                               .timeout(Duration.ofSeconds(10))
                               .build());
    }

    private String send(HttpRequest request) {
        return http.sendString(request)
                   .await()
                   .map(HttpResult::body)
                   .or("{\"error\":\"request failed\"}");
    }

    /// A replacement is added by the test, never by auto-heal, so the cluster does not provision a node of its own. Used by
    /// `Fsm2E15RelaunchTest`.
    static final class BlockedProvisioning implements ComputeProvider {
        private final ComputeProvider delegate;

        BlockedProvisioning(ComputeProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public ProviderDefaults providerDefaults() {
            return delegate.providerDefaults();
        }

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.capacityUnavailable("", new RuntimeException("provisioning blocked by the test")).promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return delegate.terminate(instanceId);
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return delegate.listInstances();
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return delegate.instanceStatus(instanceId);
        }
    }

    /// Reads, every 25 ms, the engine-marker guard state of every live node.
    private static final class Sampler {
        private final EmberCluster cluster;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final Set<String> states = ConcurrentHashMap.newKeySet();
        private Thread thread;

        private Sampler(EmberCluster cluster) {
            this.cluster = cluster;
        }

        static Sampler start(EmberCluster cluster) {
            var sampler = new Sampler(cluster);

            sampler.thread = Thread.ofVirtual().name("w29-sampler").start(sampler::loop);

            return sampler;
        }

        private void loop() {
            while (running.get()) {
                sample();
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();

                    return;
                }
            }
        }

        private void sample() {
            for (var node : cluster.allNodes()) {
                states.add(node.deploymentWiring().guard().state().name());
            }
        }

        void stop() {
            running.set(false);
            if (thread != null) {
                try {
                    thread.join(5_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        Set<String> states() {
            return Set.copyOf(states);
        }
    }
}
