// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.DiscoveryProvider;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.EnvironmentIntegrationFactory;
import org.pragmatica.aether.environment.PeerInfo;
import org.pragmatica.aether.node.ClusterTestPorts;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// #799: the boot gates as `Main.run` calls them. The decisions are pinned as pure functions by `MainGuardTest`, `ClusterSizeGateTest` and
/// `MainClusterSizeTest`; this class pins that `run` calls them, and with which inputs, as real `Main` in a child JVM (a refusal is a
/// process exit).
///
/// `[storage.streams] wal_path` points under a regular FILE, so the WAL gate, which comes after the name and size gates, refuses on
/// every machine: a child that stops there was let through by the gates before it, and no child ever boots a node.
public class MainBootGatesTest {
    private static final int REFUSED_EXIT = 1;
    private static final long DEADLINE_SECONDS = 90;
    private static final String NAME_GATE = "AETHER_CLUSTER_NAME is not set";
    private static final String SIZE_GATE = "is not a supported topology";
    private static final String WAL_GATE = "The configured wal_path";
    private static final String THREE_NODES = "[cluster]\nenvironment = \"docker\"\nnodes = 3\n";
    private static final String DISCOVERY = "[cloud]\nprovider = \"" + TwoOfThreeCores.PROVIDER + "\"\n";

    private record Run(int exit, String output) {}

    @Test
    void aMissingClusterName_refusesTheBoot(@TempDir Path dir) throws Exception {
        var run = boot(dir, THREE_NODES, Map.of());

        assertStoppedAt(run, NAME_GATE);
        assertThat(run.output()).contains("FATAL").doesNotContain(WAL_GATE);
    }

    /// The configuration says three, the static list names two: the list is the topology, so it is refused.
    @Test
    void aStaticListOfTwoNodes_refusesTheBoot(@TempDir Path dir) throws Exception {
        var peers = "--peers=node-1:127.0.0.1:" + freePort() + ",node-2:127.0.0.1:" + freePort();
        var run = boot(dir, THREE_NODES, named(), peers);

        assertStoppedAt(run, SIZE_GATE);
        assertThat(run.output()).contains("FATAL").contains("Expected cluster size 2").doesNotContain(WAL_GATE);
    }

    /// Discovery of a configured three-node cluster ends with a majority of two (#798): the gate is given the configured three, so the
    /// boot goes on. Fed the resolved count it would refuse exactly this boot.
    @Test
    void aMajorityFoundByDiscovery_passesTheSizeGate(@TempDir Path dir) throws Exception {
        var run = boot(dir, THREE_NODES + DISCOVERY, named());

        assertThat(run.output()).as("control: the boot went through discovery and ended it with two of three")
                                .contains("Discovery timed out with 2/3 core peers");
        assertThat(run.output()).doesNotContain(SIZE_GATE);
        assertStoppedAt(run, WAL_GATE);
    }

    private static void assertStoppedAt(Run run, String gate) {
        assertThat(run.exit()).as("exit code; output:\n%s", run.output()).isEqualTo(REFUSED_EXIT);
        assertThat(run.output()).contains(gate);
    }

    private static Map<String, String> named() {
        return Map.of("AETHER_CLUSTER_NAME", "test-cluster");
    }

    /// Everything the child sees is stated: no `AETHER_*` / `CLUSTER_*` variable is inherited, and the ports are free ones.
    private static Run boot(Path dir, String nodeToml, Map<String, String> environment, String... arguments) throws Exception {
        var file = Files.writeString(dir.resolve("node.toml"), nodeToml + walUnderAFile(dir));
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var command = new ArrayList<>(List.of(java, "-XX:+UseCompactObjectHeaders", "-Xmx256m", "-XX:-UseBASE64Intrinsics",
                                              "-cp", classpathWithDiscovery(dir), Main.class.getName(),
                                              "--config=" + file, "--node-id=node-1", "--port=" + freePort(), "--management-port=" + freePort()));

        command.addAll(List.of(arguments));
        var output = dir.resolve("output.txt");
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());

        builder.environment().keySet().removeIf(name -> name.startsWith("AETHER_") || name.startsWith("CLUSTER_"));
        builder.environment().put("AETHER_CLUSTER_SECRET", "test-cluster-secret-for-799");
        builder.environment().putAll(environment);
        var child = builder.start();

        if (!child.waitFor(DEADLINE_SECONDS, TimeUnit.SECONDS)) {
            child.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            return new Run(-1, Files.readString(output) + "\n[TIMED OUT: the child kept running]");
        }

        return new Run(child.exitValue(), Files.readString(output));
    }

    /// The provider is registered on the child's classpath only, so no other test of this module can load it.
    private static String classpathWithDiscovery(Path dir) throws Exception {
        var services = Files.createDirectories(dir.resolve("discovery/META-INF/services"));

        Files.writeString(services.resolve(EnvironmentIntegrationFactory.class.getName()), TwoOfThreeCores.class.getName() + "\n");

        return dir.resolve("discovery") + File.pathSeparator + System.getProperty("java.class.path");
    }

    private static String walUnderAFile(Path dir) throws Exception {
        var blocker = Files.writeString(dir.resolve("blocker"), "x");

        return "[storage.streams]\nwal_path = \"" + blocker.resolve("wal") + "\"\n";
    }

    private static int freePort() {
        return ClusterTestPorts.freeTcpAndUdpPort();
    }

    /// Runs in the child: a cloud where two of the three cores are visible. `Main` polls for five minutes before it settles for a
    /// majority and ends the poll early when its thread is interrupted, so the lookup interrupts its caller instead of the test waiting.
    public record TwoOfThreeCores() implements EnvironmentIntegrationFactory, DiscoveryProvider {
        static final String PROVIDER = "two-of-three";

        @Override
        public String providerName() {
            return PROVIDER;
        }

        @Override
        public Result<EnvironmentIntegration> create(CloudConfig config) {
            return Result.success(EnvironmentIntegration.environmentIntegration(Option.none(), Option.none(), Option.none(), Option.some(this)));
        }

        @Override
        public Promise<List<PeerInfo>> discoverPeers() {
            Thread.currentThread().interrupt();

            return Promise.success(List.of(core("node-1"), core("node-2")));
        }

        @Override
        public Promise<Unit> watchPeers(Consumer<List<PeerInfo>> onChange) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stopWatching() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> registerSelf(PeerInfo self) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> deregisterSelf() {
            return Promise.success(Unit.unit());
        }

        private static PeerInfo core(String nodeId) {
            return PeerInfo.peerInfo("127.0.0.1", 8090, Map.of("aether-role", "core", "aether-node-id", nodeId)).unwrap();
        }
    }
}
