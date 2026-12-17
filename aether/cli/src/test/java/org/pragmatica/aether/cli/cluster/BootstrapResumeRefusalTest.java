// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.ExitCode;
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
import org.pragmatica.lang.utils.Causes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;

/// #4059 — a REFUSED `--resume` happens before any side effect: no refusal of a resume (missing state, an
/// unreadable ledger, a config-hash mismatch) may reach the failure-path cleanup that reaps every resource the
/// ledger records. One test per refusal site inside `ClusterBootstrapOrchestrator.resumeBootstrap`'s `fold`
/// (facts-f4059a.md, sites R1-R3), each driven through the real entry point with the cleanup hook observed.
///
/// #4074 — the hash-compare refusal is pinned over every shape of a stored hash that differs from the current one
/// (another value, empty, absent from the ledger, one byte off), and its message names the way forward. The one
/// non-refusal, a phase failure after side effects begin (R4), keeps its cleanup.
///
/// Like `BootstrapExistingClusterGuardTest`, this runs against the real `~/.aether/clusters/<name>` (`AETHER_DIR`
/// is fixed at class load) under a per-run random name.
class BootstrapResumeRefusalTest {
    private ClusterName name;

    private Function<BootstrapState, Result<Unit>> originalHook;

    private Function<ClusterBootstrapOrchestrator.BootstrapContext, Result<ClusterBootstrapOrchestrator.BootstrapResult>> originalChain;

    private final List<String> reaped = new ArrayList<>();

    @BeforeEach
    void captureCleanup() {
        name = randomName();
        originalHook = ClusterBootstrapOrchestrator.cleanupHook();
        originalChain = ClusterBootstrapOrchestrator.resumedPhaseChain();
        ClusterBootstrapOrchestrator.setCleanupHook(state -> {
            reaped.add(state.clusterName().value());
            return Result.unitResult();
        });
    }

    @AfterEach
    @SuppressWarnings("JBCT-EX-01")
    void restoreAndRemove() throws IOException {
        ClusterBootstrapOrchestrator.setCleanupHook(originalHook);
        ClusterBootstrapOrchestrator.setResumedPhaseChain(originalChain);
        Files.deleteIfExists(BootstrapStatePersistence.statePath(name));
        Files.deleteIfExists(BootstrapStatePersistence.AETHER_DIR.resolve(name.value()));
    }

    /// R3 — the config-hash compare (`validateResumeState`). The ledger records a live VM.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithHashMismatch_refusesWithoutReapingTheLedger() throws IOException {
        assertRefusedWithoutReaping(recordedWithHash("some-other-config-hash"));
    }

    /// R3, variant (b) — the stored hash is empty.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithEmptyStoredHash_refusesWithoutReapingTheLedger() throws IOException {
        assertRefusedWithoutReaping(recordedWithHash(""));
    }

    /// R3, variant (b) — the ledger carries no `configHash` field at all (it reads back as empty).
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithUntaggedStoredHash_refusesWithoutReapingTheLedger() throws IOException {
        var recorded = recordedWithHash("to-be-removed");
        var untagged = recorded.toJson().replaceAll("(?m)^\\s*\"configHash\": \"to-be-removed\",\\R",
                                                    "");

        assertThat(untagged).doesNotContain("configHash");
        assertRefusedWithoutReaping(recorded, untagged);
    }

    /// R3, variant (c) — the stored hash is the current one with a single byte replaced by a space.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithStoredHashOneByteOff_refusesWithoutReapingTheLedger() throws IOException {
        var current = ClusterBootstrapOrchestrator.computeConfigHash(forgeConfig(name));
        var oneByteOff = current.substring(0, current.length() - 1) + " ";

        assertThat(oneByteOff).hasSameSizeAs(current).isNotEqualTo(current);
        assertRefusedWithoutReaping(recordedWithHash(oneByteOff));
    }

    /// The hash-mismatch refusal keeps the ledger, so a plain fresh bootstrap would trip the existing-cluster guard:
    /// the message must send the operator through `aether cluster destroy` first.
    @Test
    void bootstrap_resumeWithHashMismatch_tellsTheOperatorToDestroyThenBootstrap() {
        assertThat(BootstrapStatePersistence.save(recordedWithHash("some-other-config-hash")).isSuccess()).isTrue();
        assertThat(resumeRefusal().message()).contains("aether cluster destroy --cluster " + name.value())
                  .contains("and then bootstrap it again");
    }

    /// R4 — not a refusal: a phase failure after side effects begin still reaps what the ledger records.
    @Test
    void runResumedPhases_phaseFailureAfterSideEffects_stillCleansUpTheLedger() {
        var config = forgeConfig(name);
        var recorded = recordedWithHash(ClusterBootstrapOrchestrator.computeConfigHash(config));

        assertThat(BootstrapStatePersistence.save(recorded).isSuccess()).isTrue();
        var cause = ClusterBootstrapOrchestrator.runResumedPhases(config,
                                                                  recorded,
                                                                  List.of(),
                                                                  false,
                                                                  "",
                                                                  _ -> Causes.cause("provision failed after the VM was created").result())
                                                .fold(c -> c,
                                                      _ -> Assertions.<Cause> fail("expected the phase failure"));

        assertThat(cause.message()).contains("provision failed after the VM was created");
        assertThat(reaped).as("a failure after side effects reaps what the ledger records")
                  .containsExactly(name.value());
    }

    /// R4 through the production entry point: a phase failure on `bootstrap(..., resume=true, ...)` over a
    /// hash-matching ledger reaches the cleanup. Calling `runResumedPhases` directly cannot see an entry point that
    /// bypasses it.
    @Test
    void bootstrap_resumePhaseFailureAfterSideEffects_reachesTheCleanup() {
        var config = forgeConfig(name);

        assertThat(BootstrapStatePersistence.save(recordedWithHash(ClusterBootstrapOrchestrator.computeConfigHash(config)))
                                            .isSuccess()).isTrue();
        ClusterBootstrapOrchestrator.setResumedPhaseChain(_ -> Causes.cause("provision failed after the VM was created")
                                                                     .result());

        var cause = ClusterBootstrapOrchestrator.bootstrap(config, true, false)
                                                .fold(c -> c, _ -> Assertions.<Cause> fail("expected the phase failure"));

        assertThat(cause.message()).contains("provision failed after the VM was created");
        assertThat(reaped).as("a failure on the resume entry point reaps what the ledger records")
                  .containsExactly(name.value());
    }

    /// R2 — no stored state for the cluster. Nothing is recorded, so the hook has nothing to be handed.
    @Test
    void bootstrap_resumeWithNoStoredState_refusesWithoutReaping() {
        var cause = resumeRefusal();

        assertThat(cause.message()).contains("No bootstrap state found for resume")
                                   .contains("nothing was touched")
                                   .contains("run bootstrap without --resume");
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

        assertThat(cause).as("the pre-flight refusal, not a failure decorated by the cleanup path")
                         .isNotInstanceOf(ClusterBootstrapOrchestrator.BootstrapError.BootstrapFailedWithOrphans.class)
                         .isNotInstanceOf(ClusterBootstrapOrchestrator.BootstrapError.LedgerUnreadable.class);
        assertThat(cause.message()).contains("nothing was touched");
        assertThat(reaped).as("the cleanup hook is invoked zero times").isEmpty();
        assertThat(Files.readString(stateFile)).as("the unreadable ledger is not overwritten").isEqualTo("{ torn json");
    }

    /// R1's exit: every CLI path refuses while the unreadable file exists, so the message names the file and the two
    /// steps that end in a bootstrap the guard accepts.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithUnreadableState_namesTheLedgerAndTheExit() throws IOException {
        var stateFile = BootstrapStatePersistence.statePath(name);

        Files.createDirectories(stateFile.getParent());
        Files.writeString(stateFile, "{ torn json");

        assertThat(resumeRefusal().message()).contains(stateFile.toString())
                                             .contains("nothing was touched")
                                             .contains("tools/cloud-reaper.sh --cluster " + name.value() + " --destroy")
                                             .contains("remove " + stateFile);
    }

    /// C-4074-2 — the next step an R3 refusal names succeeds from the state it leaves (ledger kept, no registry
    /// entry): destroy reaps exactly what the ledger records through the real cleanup, removes the ledger, and a
    /// fresh bootstrap then passes the existing-cluster guard.
    @Test
    void refusedResume_thenAdvisedDestroy_reapsTheLedgerAndAFreshBootstrapPassesTheGuard() {
        var config = forgeConfig(name);
        var terminated = new ArrayList<String>();

        assertThat(BootstrapStatePersistence.save(recordedWithHash("some-other-config-hash")).isSuccess()).isTrue();
        assertThat(resumeRefusal().message()).contains("aether cluster destroy --cluster " + name.value());
        ClusterBootstrapOrchestrator.setCleanupHook(state -> BootstrapCleanup.cleanup(state,
                                                                                      _ -> Result.success(new BootstrapCleanupTest.RecordingComputeProvider(terminated))));
        var command = new ClusterDestroyCommand();

        new CommandLine(command).parseArgs("--cluster", name.value(), "--yes");

        assertThat(command.call()).as("the advised destroy is not refused").isEqualTo(ExitCode.SUCCESS);
        assertThat(terminated).as("exactly the recorded VM is reaped").containsExactly("4242");
        assertThat(Files.exists(BootstrapStatePersistence.statePath(name))).as("the ledger is gone").isFalse();
        assertThat(BootstrapExistingClusterGuard.refuseExisting(config).isSuccess()).as("a fresh bootstrap passes the guard")
                  .isTrue();
    }

    private BootstrapState recordedWithHash(String storedHash) {
        return BootstrapState.initialState(name, storedHash, "2026-10-16T00:00:00Z")
                             .withClusterSecret("live-cluster-secret")
                             .withResource(CreatedResource.ProvisionedVm.provisionedVm("hetzner", "4242", "src", "core"));
    }

    @SuppressWarnings("JBCT-EX-01")
    private void assertRefusedWithoutReaping(BootstrapState recorded) throws IOException {
        assertRefusedWithoutReaping(recorded, recorded.toJson());
    }

    @SuppressWarnings("JBCT-EX-01")
    private void assertRefusedWithoutReaping(BootstrapState recorded, String ledgerJson) throws IOException {
        var stateFile = BootstrapStatePersistence.statePath(name);

        Files.createDirectories(stateFile.getParent());
        Files.writeString(stateFile, ledgerJson, StandardCharsets.UTF_8);
        var bytesBefore = Files.readAllBytes(stateFile);
        var cause = resumeRefusal();

        assertThat(cause.message()).contains("Config has changed");
        assertThat(reaped).as("a refused resume must not reach the cleanup that reaps the recorded resources").isEmpty();
        assertThat(Files.readAllBytes(stateFile)).as("the ledger recording the VM is untouched").isEqualTo(bytesBefore);
        assertThat(BootstrapStatePersistence.read(name).unwrap().map(BootstrapState::createdResources)).as("the recorded resource is still present")
                  .isEqualTo(Option.some(recorded.createdResources()));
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
