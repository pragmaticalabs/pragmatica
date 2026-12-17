// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterIdentity;
import org.pragmatica.aether.config.cluster.CoreTopology;
import org.pragmatica.aether.config.cluster.InfrastructureConfig;
import org.pragmatica.aether.config.cluster.LoadBalancerMode;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.OperationsConfig;
import org.pragmatica.aether.config.cluster.RoleSubTable;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.config.cluster.SourceType;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import java.io.IOException;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;

/// #4059 — a REFUSED `--resume` happens before any side effect: no refusal of a resume (missing state, an
/// unreadable ledger, a config-hash mismatch) may reach the failure-path cleanup that reaps every resource the
/// ledger records. One test per refusal site inside `ClusterBootstrapOrchestrator.resumeBootstrap`'s `fold`
/// (facts-f4059a.md, sites R1-R3), each driven through the real entry point with the cleanup hook observed.
///
/// Like `BootstrapExistingClusterGuardTest`, this runs against the real `~/.aether/clusters/<name>` (`AETHER_DIR`
/// is fixed at class load) under a per-run random name.
class BootstrapResumeRefusalTest {
    private ClusterName name;

    private Function<BootstrapState, Result<Unit>> originalHook;

    private final List<String> reaped = new ArrayList<>();

    @BeforeEach
    void captureCleanup() {
        name = randomName();
        originalHook = ClusterBootstrapOrchestrator.cleanupHook();
        ClusterBootstrapOrchestrator.setCleanupHook(state -> {
            reaped.add(state.clusterName().value());
            return Result.unitResult();
        });
    }

    @AfterEach
    @SuppressWarnings("JBCT-EX-01")
    void restoreAndRemove() throws IOException {
        ClusterBootstrapOrchestrator.setCleanupHook(originalHook);
        Files.deleteIfExists(BootstrapStatePersistence.statePath(name));
        Files.deleteIfExists(BootstrapStatePersistence.AETHER_DIR.resolve(name.value()));
    }

    /// R3 — the config-hash compare (`validateResumeState`). The ledger records a live VM.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithHashMismatch_refusesWithoutReapingTheLedger() throws IOException {
        var recorded = BootstrapState.initialState(name, "some-other-config-hash", "2026-10-16T00:00:00Z")
                                     .withClusterSecret("live-cluster-secret")
                                     .withResource(CreatedResource.ProvisionedVm.provisionedVm("hetzner", "4242", "src", "core"));

        assertThat(BootstrapStatePersistence.save(recorded).isSuccess()).isTrue();
        var stateFile = BootstrapStatePersistence.statePath(name);
        var bytesBefore = Files.readAllBytes(stateFile);

        var cause = resumeRefusal();

        assertThat(cause.message()).contains("Config has changed");
        assertThat(reaped).as("a refused resume must not reach the cleanup that reaps the recorded resources").isEmpty();
        assertThat(Files.readAllBytes(stateFile)).as("the ledger recording the VM is untouched").isEqualTo(bytesBefore);
        assertThat(BootstrapStatePersistence.read(name).unwrap().map(BootstrapState::createdResources))
            .as("the recorded resource is still present")
            .isEqualTo(Option.some(recorded.createdResources()));
    }

    /// R2 — no stored state for the cluster. Nothing is recorded, so the hook has nothing to be handed.
    @Test
    void bootstrap_resumeWithNoStoredState_refusesWithoutReaping() {
        var cause = resumeRefusal();

        assertThat(cause.message()).contains("No bootstrap state found for resume");
        assertThat(reaped).as("a refused resume must not reach the cleanup").isEmpty();
        assertThat(Files.exists(BootstrapStatePersistence.statePath(name))).as("a refusal creates no ledger").isFalse();
    }

    /// R1 — the ledger exists but cannot be parsed. Its bytes are the only record of what is billing.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithUnreadableState_refusesWithoutReapingAndKeepsTheBytes() throws IOException {
        var stateFile = BootstrapStatePersistence.statePath(name);

        Files.createDirectories(stateFile.getParent());
        Files.writeString(stateFile, "{ torn json");

        var cause = resumeRefusal();

        assertThat(cause).isNotNull();
        assertThat(reaped).as("a refused resume must not reach the cleanup").isEmpty();
        assertThat(Files.readString(stateFile)).as("the unreadable ledger is not overwritten").isEqualTo("{ torn json");
    }

    private Cause resumeRefusal() {
        return ClusterBootstrapOrchestrator.bootstrap(forgeConfig(name), true, false)
                                           .fold(c -> c, _ -> Assertions.<Cause>fail("expected the resume to be refused"));
    }

    private static ClusterName randomName() {
        var suffix = new byte[6];

        new SecureRandom().nextBytes(suffix);

        return ClusterName.clusterName("f4059-resume-" + HexFormat.of().formatHex(suffix)).unwrap();
    }

    private static ClusterBootstrapConfig forgeConfig(ClusterName cluster) {
        return ClusterBootstrapConfig.clusterBootstrapConfig(ClusterIdentity.clusterIdentity(cluster.value(), "1.0.0").unwrap(),
                                                             CoreTopology.defaultCoreTopology(),
                                                             Map.of("forge-1", forgeSource()),
                                                             Map.of(),
                                                             InfrastructureConfig.infrastructureConfig(),
                                                             OperationsConfig.defaultOperationsConfig(),
                                                             Map.of());
    }

    private static SourceProfile forgeSource() {
        return SourceProfile.sourceProfile(sourceNameOrDefault("forge-1"),
                                           SourceType.FORGE,
                                           Option.empty(),
                                           Option.empty(),
                                           Option.empty(),
                                           Option.empty(),
                                           Option.empty(),
                                           Option.empty(),
                                           Option.empty(),
                                           LoadBalancerMode.NONE,
                                           List.of(),
                                           Option.empty(),
                                           Map.of(),
                                           Map.of(NodeRole.CORE,
                                                  RoleSubTable.roleSubTable(Option.some(3),
                                                                            Option.empty(),
                                                                            Option.empty(),
                                                                            "default")),
                                           List.of());
    }
}
