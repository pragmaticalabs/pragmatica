// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.invoke.InvocationAdmission;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.assembly.ServingGate;
import org.pragmatica.aether.node.deployment.DeploymentWiring;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;

import static org.assertj.core.api.Assertions.assertThat;


/// What the serving-gate Ember tests share (#4271): five cores whose provider refuses to terminate, a probe slice called through the
/// admission every local slice call passes, and the gate's edges as its own log lines record them. A cut-off core cannot publish a
/// cluster event, so its log is the only record of an edge taken during the cut.
final class ServingGateRig {
    static final int CORES = 5;
    static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    static final Duration POLL_INTERVAL = Duration.ofMillis(100);
    /// Auto-heal may start replacements beside the original cores.
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan PROBE_BOUND = TimeSpan.timeSpan(5).seconds();
    private static final Artifact PROBE = Artifact.artifact("org.example:serving-gate-probe:1.0.0").unwrap();
    private static final Cause NOT_REGISTERED = Causes.cause("the probe slice is not registered");
    private static final String CLOSED = "[quorum-serving-gate-closed]";
    private static final String REOPENED = "[quorum-serving-gate-reopened]";
    private static final String REMOVED = "[node-removed-by-majority]";

    private ServingGateRig() {}

    static EmberCluster startedCluster(String prefix) {
        return EmberTestPorts.startedCluster(PORTS, basePort -> guardedCluster(basePort, prefix), START_BOUND);
    }

    private static EmberCluster guardedCluster(int basePort, String prefix) {
        var cluster = EmberCluster.emberCluster(CORES,
                                                basePort,
                                                basePort + MGMT_OFFSET,
                                                basePort + APP_HTTP_OFFSET,
                                                prefix);

        cluster.withComputeProviderDecorator(BlockedTermination::new);

        return cluster;
    }

    @Contract
    static void stopHealed(EmberCluster cluster) {
        cluster.allNodes().forEach(node -> node.blackhole(false));
        cluster.stop().await(STOP_BOUND);
    }

    @Contract
    static void registerProbe(AetherNode node) {
        node.invocationHandler().registerSlice(PROBE, new ProbeSlice());
    }

    /// One call of the probe slice through the admission every slice call on `node` passes.
    static Result<byte[]> probe(AetherNode node) {
        return node.invocationHandler()
                   .localSlice(PROBE)
                   .map(slice -> slice.invoke("probe", new byte[0])
                                      .await(PROBE_BOUND))
                   .or(NOT_REGISTERED::result);
    }

    /// The first core that is not the leader.
    static AetherNode follower(EmberCluster cluster) {
        var leader = cluster.currentLeader().unwrap();

        return Option.from(cluster.allNodes().stream().filter(node -> !node.self()
                                                                           .id()
                                                                           .equals(leader)).findFirst()).unwrap();
    }

    static boolean refusedByGate(Result<byte[]> outcome) {
        return outcome.fold(InvocationAdmission.Error.QUORUM_UNAVAILABLE::equals, _ -> false);
    }

    static Map<NodeId, NodeRecordValue> records(AetherNode node) {
        return node.kvStore()
                   .snapshot()
                   .entrySet()
                   .stream()
                   .filter(entry -> entry.getKey() instanceof NodeRecordKey)
                   .filter(entry -> entry.getValue() instanceof NodeRecordValue)
                   .collect(Collectors.toUnmodifiableMap(entry -> ((NodeRecordKey) entry.getKey()).nodeId(),
                                                         entry -> (NodeRecordValue) entry.getValue()));
    }

    @Contract
    static void awaitTrue(String what, Duration deadline, BooleanSupplier condition) {
        var report = PollUntil.pollUntil(condition::getAsBoolean, met -> met, deadline, POLL_INTERVAL);

        assertThat(report.met()).as("%s within %s: %s", what, deadline, report).isTrue();
    }

    static long elapsedMs(long sinceNanos) {
        return Duration.ofNanos(System.nanoTime() - sinceNanos).toMillis();
    }

    /// The gate edges and the removal exits of every node in this JVM, from the log lines their one raising site writes.
    static final class GateLog implements AutoCloseable {
        private final LogCapture gates = LogCapture.capture(ServingGate.class, Level.INFO, true);
        private final LogCapture wiring = LogCapture.capture(DeploymentWiring.class, Level.INFO, true);

        List<Long> closedAt(NodeId node) {
            return edges(gates, CLOSED, node);
        }

        List<Long> reopenedAt(NodeId node) {
            return edges(gates, REOPENED, node);
        }

        List<Long> removedAt(NodeId node) {
            return edges(wiring, REMOVED, node);
        }

        private static List<Long> edges(LogCapture capture, String code, NodeId node) {
            return capture.events()
                          .stream()
                          .filter(event -> isEdge(event.getMessage().getFormattedMessage(),
                                                  code,
                                                  node))
                          .map(LogEvent::getTimeMillis)
                          .toList();
        }

        private static boolean isEdge(String line, String code, NodeId node) {
            return line.contains(code) && line.contains("Node " + node.id() + " ");
        }

        @Contract
        @Override
        public void close() {
            gates.close();
            wiring.close();
        }
    }

    private static final class ProbeSlice implements SliceBridge {
        @Override
        public Promise<byte[]> invoke(String methodName, byte[] input) {
            return Promise.success("ok".getBytes(StandardCharsets.UTF_8));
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
        public ClassLoader classLoader() {
            return ServingGateRig.class.getClassLoader();
        }

        @Override
        public List<String> methodNames() {
            return List.of("probe");
        }
    }

    /// Refuses to terminate instances and delegates the rest, so no reap by the majority removes the core under test.
    static final class BlockedTermination implements ComputeProvider {
        private static final Cause BLOCKED = Causes.cause("termination blocked by the test");

        private final ComputeProvider delegate;

        BlockedTermination(ComputeProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public ProviderDefaults providerDefaults() {
            return delegate.providerDefaults();
        }

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return delegate.createFrom(request);
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return BLOCKED.promise();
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
}
