// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.LoadBalancerMode;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.RuntimeType;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.config.cluster.SourceType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import picocli.CommandLine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.pragmatica.aether.config.cluster.ClusterBootstrapConfig.clusterBootstrapConfig;
import static org.pragmatica.aether.config.cluster.ClusterIdentity.clusterIdentity;
import static org.pragmatica.aether.config.cluster.CoreTopology.defaultCoreTopology;
import static org.pragmatica.aether.config.cluster.InfrastructureConfig.infrastructureConfig;
import static org.pragmatica.aether.config.cluster.OperationsConfig.defaultOperationsConfig;
import static org.pragmatica.aether.config.cluster.RoleSubTable.roleSubTable;
import static org.pragmatica.aether.config.cluster.RuntimeProfile.runtimeProfile;
import static org.pragmatica.aether.config.cluster.SourceProfile.sourceProfile;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

class ClusterBootstrapCommandTest {

    private static final String RUNTIME_REF = "default";

    private static SourceProfile forgeSource(int coreCount) {
        return sourceProfile(sourceNameOrDefault("forge"),
                             SourceType.FORGE,
                             none(),
                             none(),
                             none(),
                             none(),
                             none(),
                             none(),
                             none(),
                             LoadBalancerMode.NONE,
                             List.of(),
                             none(),
                             Map.of(),
                             Map.of(NodeRole.CORE,
                                    roleSubTable(some(coreCount), none(), none(), RUNTIME_REF)),
                             List.of());
    }

    private static ClusterBootstrapConfig configWithName(String name) {
        return clusterBootstrapConfig(clusterIdentity(name, "1.0.0").unwrap(),
                                      defaultCoreTopology(),
                                      Map.of("forge", forgeSource(3)),
                                      Map.of(RUNTIME_REF, runtimeProfile(RuntimeType.JVM, none(), none())),
                                      infrastructureConfig(),
                                      defaultOperationsConfig(), java.util.Map.of());
    }

    @Nested
    class WithClusterNameOverride {
        @Test
        void withClusterName_overridesIdentityName_whenInvoked() {
            var config = configWithName("from-toml");
            var overridden = config.withClusterName("cli-name").unwrap();

            assertEquals("cli-name", overridden.cluster().name().value());
            assertEquals(config.cluster().version(), overridden.cluster().version());
            assertEquals(config.coreTopology(), overridden.coreTopology());
            assertEquals(config.sources(), overridden.sources());
            assertEquals(config.runtimes(), overridden.runtimes());
            assertEquals(config.infrastructure(), overridden.infrastructure());
            assertEquals(config.operations(), overridden.operations());
        }

        @Test
        void withName_overridesClusterIdentityName_keepsVersion() {
            var identity = clusterIdentity("from-toml", "2.5.0").unwrap();
            var renamed = identity.withName("cli-name").unwrap();

            assertEquals("cli-name", renamed.name().value());
            assertEquals("2.5.0", renamed.version());
        }
    }

    @Nested
    class CommandLineParsing {
        @Test
        void bootstrap_clusterFlagOverridesTomlName_whenProvided() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--cluster", "cli-name", "--yes");

            assertEquals("cli-name", readField(cmd, "clusterNameOverride"));
        }

        @Test
        void bootstrap_noClusterFlag_usesTomlName() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--yes");

            assertEquals(null, readField(cmd, "clusterNameOverride"));
        }

        @Test
        void bootstrap_emptyClusterFlag_treatedAsAbsent() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--cluster", "", "--yes");

            // Field is empty string, but applyClusterNameOverride / isOverrideAcceptable both treat it as absent.
            assertEquals("", readField(cmd, "clusterNameOverride"));
        }

        @Test
        void bootstrap_keepOnFailureFlag_parsesAsTrue_whenPassed() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--keep-on-failure", "--yes");

            assertEquals(Boolean.TRUE, readField(cmd, "keepOnFailure"));
        }

        @Test
        void bootstrap_keepOnFailureFlag_defaultsToFalse_whenAbsent() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--yes");

            assertEquals(Boolean.FALSE, readField(cmd, "keepOnFailure"));
        }

        @Test
        void bootstrap_keepOnFailureFlag_appearsInHelp() {
            var help = new CommandLine(new ClusterBootstrapCommand()).getUsageMessage();

            assertNotEquals(-1, help.indexOf("--keep-on-failure"),
                            "expected --keep-on-failure in help output, got: " + help);
        }

        @Test
        void bootstrap_waitWithoutTimeout_defaultsToThreeHundredSeconds() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--wait", "--yes");

            assertEquals(Boolean.TRUE, readField(cmd, "waitForCompletion"));
            assertEquals(300, readField(cmd, "timeoutSeconds"));
        }

        @Test
        void bootstrap_waitWithExplicitTimeout_keepsExplicitValue() throws Exception {
            var tomlPath = writeMinimalToml("from-toml");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--wait", "--timeout", "60", "--yes");

            assertEquals(Boolean.TRUE, readField(cmd, "waitForCompletion"));
            assertEquals(60, readField(cmd, "timeoutSeconds"));
        }

        @Test
        void bootstrap_invalidClusterValue_returnsUsageError() throws Exception {
            var tomlPath = writeMissingToml();
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString(), "--cluster", "has spaces", "--yes");

            var originalErr = System.err;
            var captured = new ByteArrayOutputStream();
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            try {
                var exit = cmd.call();
                assertEquals(ExitCode.USAGE, exit);
                var msg = captured.toString(StandardCharsets.UTF_8);
                assertNotEquals(-1, msg.indexOf("Invalid --cluster value"), "expected USAGE error message, got: " + msg);
            } finally {
                System.setErr(originalErr);
            }
        }
    }

    /// #521 — a bootstrap aborted at the interactive `Continue? [y/N]` prompt used to exit 0, which is
    /// indistinguishable from a provisioned cluster to any wrapper script. A non-interactive shell reads
    /// EOF at that prompt, so this is precisely the case CI hits.
    @Nested
    class AbortedBootstrapExitCode {

        @Test
        void bootstrap_abortedAtConfirmationPrompt_returnsNonZeroExitCode() throws Exception {
            var tomlPath = writeCanonicalForgeToml("abort-test");
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString());

            var originalIn = System.in;
            var originalOut = System.out;
            var originalErr = System.err;
            var captured = new ByteArrayOutputStream();

            System.setIn(new ByteArrayInputStream(new byte[0]));
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            try {
                var exit = cmd.call();
                var out = captured.toString(StandardCharsets.UTF_8);

                assertNotEquals(-1, out.indexOf("Aborted."),
                                "expected the confirmation-prompt abort path, got: " + out);
                assertEquals(ExitCode.ERROR, exit,
                             "an aborted bootstrap must exit non-zero — nothing was provisioned");
            } finally {
                System.setIn(originalIn);
                System.setOut(originalOut);
                System.setErr(originalErr);
            }
        }
    }

    /// `[cluster.core] max_unavailable` was removed: a bootstrap file carrying it is refused before the confirmation prompt.
    @Nested
    class RemovedMaxUnavailableKey {

        @Test
        void bootstrap_fileWithTheKey_isRefusedNamingTheLine() throws Exception {
            var tomlPath = writeCanonicalForgeToml("removed-key");
            Files.writeString(tomlPath,
                              Files.readString(tomlPath) + "\n[cluster.core]\nmax_unavailable = 1\n",
                              StandardCharsets.UTF_8);
            var cmd = new ClusterBootstrapCommand();
            new CommandLine(cmd).parseArgs(tomlPath.toString());

            var originalIn = System.in;
            var originalOut = System.out;
            var originalErr = System.err;
            var captured = new ByteArrayOutputStream();

            System.setIn(new ByteArrayInputStream(new byte[0]));
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            try {
                var exit = cmd.call();
                var out = captured.toString(StandardCharsets.UTF_8);

                assertNotEquals(ExitCode.SUCCESS, exit);
                assertNotEquals(-1, out.indexOf("Delete the max_unavailable line"), "expected the refusal, got: " + out);
                assertEquals(-1, out.indexOf("Aborted."), "the file must be refused before the prompt: " + out);
            } finally {
                System.setIn(originalIn);
                System.setOut(originalOut);
                System.setErr(originalErr);
            }
        }
    }

    /// Canonical singular `[source.<name>]` spelling — the only form `ClusterBootstrapConfigParser`
    /// recognises, so this fixture actually parses and reaches the confirmation prompt.
    private static Path writeCanonicalForgeToml(String clusterName) throws Exception {
        var toml = """
                   config_version = "1.0.0"

                   [cluster]
                   name = "%s"
                   version = "1.0.0"

                   [source.forge]
                   type = "forge"

                   [source.forge.core]
                   count = 3
                   """.formatted(clusterName);
        var path = Files.createTempFile("aether-bootstrap-abort-test-", ".toml");

        path.toFile().deleteOnExit();
        Files.writeString(path, toml, StandardCharsets.UTF_8);

        return path;
    }

    private static Path writeMinimalToml(String clusterName) throws Exception {
        var toml = """
                   config_version = "1"

                   [cluster]
                   name = "%s"
                   version = "1.0.0"

                   [sources.forge]
                   type = "forge"

                   [sources.forge.roles.core]
                   count = 3
                   runtime_ref = "ember"
                   """.formatted(clusterName);
            var path = Files.createTempFile("aether-bootstrap-test-", ".toml");
            path.toFile().deleteOnExit();
            Files.writeString(path, toml, StandardCharsets.UTF_8);
            return path;
    }

    private static Path writeMissingToml() {
        // Path that does not exist; parseConfig will fail before downstream consumers.
        // Used for invalidClusterValue test where USAGE error must short-circuit before parse.
        return Path.of("/tmp/aether-bootstrap-test-nonexistent-" + System.nanoTime() + ".toml");
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Object readField(Object target, String fieldName) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(target);
    }
}
