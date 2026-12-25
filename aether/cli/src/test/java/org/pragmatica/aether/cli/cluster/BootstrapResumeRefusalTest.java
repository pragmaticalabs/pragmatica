// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;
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
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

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

    /// R3 — the config-hash compare (`validateResumeState`). The ledger records a live VM and a `b1:` identity of another
    /// config, so this is a plain mismatch.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithHashMismatch_refusesWithoutReapingTheLedger() throws IOException {
        assertRefusedWithoutReaping(recordedWithHash(OTHER_CONFIG_IDENTITY));
    }

    /// R3, variant (b) — the stored hash is empty: untagged, so R-TAG refuses it before the compare.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithEmptyStoredHash_refusesWithoutReapingTheLedger() throws IOException {
        assertForeignLedgerRefusedWithoutReaping(recordedWithHash(""), "untagged");
    }

    /// R3, variant (b) — the ledger carries no `configHash` field at all (it reads back as empty).
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithUntaggedStoredHash_refusesWithoutReapingTheLedger() throws IOException {
        var recorded = recordedWithHash("to-be-removed");
        var untagged = recorded.toJson().replaceAll("(?m)^\\s*\"configHash\": \"to-be-removed\",\\R",
                                                    "");

        assertThat(untagged).doesNotContain("configHash");
        assertRefusedWithoutReaping(recorded, untagged, this::resumeRefusal, foreignLedgerText("untagged"));
    }

    /// R3, variant (c) — the stored hash is the current one with a single byte replaced by a space.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithStoredHashOneByteOff_refusesWithoutReapingTheLedger() throws IOException {
        var current = ConfigDigest.configDigest(storedToml());
        var oneByteOff = current.substring(0, current.length() - 1) + " ";

        assertThat(oneByteOff).hasSameSizeAs(current).isNotEqualTo(current);
        assertRefusedWithoutReaping(recordedWithHash(oneByteOff));
    }

    // ---------------------------------------------------------------- TimeSpan PR0 (#4059), R-BOOT and R-TAG

    /// A `b1:` identity of another config: a plain mismatch, not a foreign ledger.
    private static final String OTHER_CONFIG_IDENTITY = ConfigDigest.configDigest("another config");

    private static final String PHASE_CHAIN_REACHED = "TS PR0: the resumed phase chain was reached";

    /// The config text the ledger was written from.
    private String storedToml() {
        return """
               config_version = "1.0.0"
               [cluster]
               name = "%s"
               version = "1.0.0"
               [source.local]
               type = "docker"
               [source.local.core]
               count = 1
               """.formatted(name.value());
    }

    /// Byte-different from [#storedToml] and parse-equal to it: one added space, and one added comment line.
    private List<String> parseEqualEdits() {
        return List.of(storedToml().replace("count = 1", "count =  1"), storedToml() + "# an added comment\n");
    }

    private Cause resumeWithText(String rawToml) {
        return ClusterBootstrapOrchestrator.bootstrap(ClusterBootstrapConfigParser.parse(rawToml).unwrap(), true, false, List.of(), false, rawToml)
                                           .fold(c -> c, _ -> Assertions.<Cause> fail("expected the resume to stop"));
    }

    /// R-BOOT: the ledger records the identity of the raw TOML text, so a resume with a byte-different file is refused
    /// pre-flight: no cleanup call, ledger bytes unchanged.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithParseEqualButByteDifferentFile_refusesWithoutReapingTheLedger() throws IOException {
        ClusterBootstrapOrchestrator.setResumedPhaseChain(_ -> Causes.cause(PHASE_CHAIN_REACHED).result());

        for (var edited : parseEqualEdits()) {
            var recorded = recordedWithHash(ConfigIdentityFixtures.ledgerIdentityOf(storedToml()));

            assertRefusedWithoutReaping(recorded, recorded.toJson(), () -> resumeWithText(edited));
        }
    }

    /// R-TAG: a stored hash under another identity format (another tag, today's untagged SHA-256 hex, the `hashCode`
    /// fallback) is incomparable, so the resume is refused pre-flight with "destroy, then bootstrap", before the compare.
    @Test
    @SuppressWarnings("JBCT-EX-01")
    void bootstrap_resumeWithForeignTaggedStoredHash_refusesWithoutReapingTheLedger() throws IOException {
        assertForeignLedgerRefusedWithoutReaping(recordedWithHash("c9:abc"), "c9");
        assertForeignLedgerRefusedWithoutReaping(recordedWithHash("9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"),
                                                 "untagged");
        assertForeignLedgerRefusedWithoutReaping(recordedWithHash("7f3a9c01"), "untagged");
    }

    /// The hash-mismatch refusal keeps the ledger, so a plain fresh bootstrap would trip the existing-cluster guard:
    /// the message must send the operator through `aether cluster destroy` first.
    @Test
    void bootstrap_resumeWithHashMismatch_tellsTheOperatorToDestroyThenBootstrap() {
        assertThat(BootstrapStatePersistence.save(recordedWithHash(OTHER_CONFIG_IDENTITY)).isSuccess()).isTrue();
        assertThat(resumeRefusal().message()).contains("aether cluster destroy --cluster " + name.value())
                  .contains("and then bootstrap it again");
    }

    /// R4 — not a refusal: a phase failure after side effects begin still reaps what the ledger records.
    @Test
    void runResumedPhases_phaseFailureAfterSideEffects_stillCleansUpTheLedger() {
        var config = forgeConfig(name);
        var recorded = recordedWithHash(ConfigDigest.configDigest(storedToml()));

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

        assertThat(BootstrapStatePersistence.save(recordedWithHash(ConfigDigest.configDigest(storedToml())))
                                            .isSuccess()).isTrue();
        ClusterBootstrapOrchestrator.setResumedPhaseChain(_ -> Causes.cause("provision failed after the VM was created")
                                                                     .result());

        var cause = ClusterBootstrapOrchestrator.bootstrap(config, true, false, List.of(), false, storedToml())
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

        assertThat(BootstrapStatePersistence.save(recordedWithHash(OTHER_CONFIG_IDENTITY)).isSuccess()).isTrue();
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

    /// C-4074-2 verifier round 3 (M1-M3) — what pins the three lines of `ClusterDestroyCommand` that route and
    /// fold the unregistered-ledger reap: a failed reap is not reported as success (`reapUnregisteredLedger`'s
    /// fold), a REGISTERED cluster never takes the ledger-only reap (`isRegistered`), and `--keep-resources` is
    /// honoured on a cluster with a readable ledger and no registry entry (`keepResources ||`). Each drives
    /// `call()` through the real entry point and observes the cleanup hook, the ledger file and the output.
    ///
    /// `--force-undrained` has no twin here: it routes to the existing undrained teardown, which reaps through the
    /// resource cleaner and is meant to reap, so "zero hook calls" is not its contract.
    @Nested
    class UnregisteredLedgerRouting {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private final ByteArrayOutputStream err = new ByteArrayOutputStream();

        private PrintStream originalOut;

        private PrintStream originalErr;

        private HttpOperations originalHttpOps;

        private String originalEndpoint;

        private boolean registryExisted;

        private byte[] registryBytes = new byte[0];

        @BeforeEach
        @SuppressWarnings("JBCT-EX-01")
        void isolateOutputHttpAndRegistry() throws IOException {
            originalOut = System.out;
            originalErr = System.err;
            originalHttpOps = ClusterHttpClient.HTTP_OPS_REF.get();
            originalEndpoint = ClusterHttpClient.ENDPOINT_OVERRIDE.get();
            registryExisted = Files.exists(registryPath());
            registryBytes = registryExisted ? Files.readAllBytes(registryPath()) : registryBytes;
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            ClusterHttpClient.HTTP_OPS_REF.set(RequestCountingFailure.requestCountingFailure(requests));
        }

        @AfterEach
        @SuppressWarnings("JBCT-EX-01")
        void restoreOutputHttpAndRegistry() throws IOException {
            System.setOut(originalOut);
            System.setErr(originalErr);
            ClusterHttpClient.HTTP_OPS_REF.set(originalHttpOps);
            ClusterHttpClient.ENDPOINT_OVERRIDE.set(originalEndpoint);
            if (registryExisted) {
                Files.write(registryPath(), registryBytes);
            } else {
                Files.deleteIfExists(registryPath());
            }
        }

        private final List<String> requests = new ArrayList<>();

        /// va — the cleanup hook fails, so the reap is partial. The ledger is the only record of what may still be
        /// billing: destroy exits CLEANUP_FAILED, keeps the ledger and never claims the cluster is gone.
        @Test
        void destroy_ofAnUnregisteredLedger_whoseReapFails_exitsCleanupFailedAndKeepsTheLedger() {
            assertThat(BootstrapStatePersistence.save(recordedWithHash("some-other-config-hash")).isSuccess()).isTrue();
            ClusterBootstrapOrchestrator.setCleanupHook(this::failingReap);

            var exitCode = destroy("--cluster", name.value(), "--yes");

            assertThat(reaped).as("the ledger reap ran the cleanup hook once").containsExactly(name.value());
            assertThat(exitCode).as("a failed reap is not a success").isEqualTo(ExitCode.CLEANUP_FAILED);
            assertThat(Files.exists(BootstrapStatePersistence.statePath(name))).as("the ledger survives a failed reap")
                      .isTrue();
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("destroyed")
                                                             .doesNotContain("every recorded resource");
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("reap failed").contains("is kept");
        }

        /// #4531 — a ledger that records nothing gives the reap nothing to do, and no provider is asked on this path.
        /// The real cleanup hook runs here: it deletes a ledger it has nothing to delete for.
        @Test
        void destroy_ofAnUnregisteredLedger_recordingNothing_exitsCleanupFailedAndKeepsTheLedger() {
            assertEmptyLedgerRefused(emptyLedger());
        }

        @Test
        void destroy_ofAnUnregisteredLedger_recordingNothingButAHetznerSource_exitsCleanupFailedAndKeepsTheLedger() {
            var hetzner = SourceCleanupHandle.sourceCleanupHandle("hetzner", Option.none(), Map.of());

            assertEmptyLedgerRefused(emptyLedger().withSource("core-source", hetzner));
        }

        private BootstrapState emptyLedger() {
            return BootstrapState.initialState(name, "some-config-hash", "2026-10-16T00:00:00Z");
        }

        private void assertEmptyLedgerRefused(BootstrapState ledger) {
            assertThat(BootstrapStatePersistence.save(ledger).isSuccess()).isTrue();
            ClusterBootstrapOrchestrator.setCleanupHook(originalHook);

            var exitCode = destroy("--cluster", name.value(), "--yes");

            assertThat(exitCode).as("nothing was searched or reaped, so this is not a success")
                      .isEqualTo(ExitCode.CLEANUP_FAILED);
            assertThat(Files.exists(BootstrapStatePersistence.statePath(name))).as("the ledger is kept").isTrue();
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("destroyed");
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("REFUSING")
                                                             .contains("tools/cloud-reaper.sh --cluster " + name.value())
                                                             .contains("rm '" + BootstrapStatePersistence.statePath(name) + "'");
        }

        /// vb — a REGISTERED cluster with a readable ledger is not reaped from the ledger alone: it takes the
        /// enumeration path (drain, shutdown, deregistration) and, here, is refused because enumeration fails.
        /// The cleanup hook is never reached, and the HTTP request proves the enumeration path is what ran.
        @Test
        @SuppressWarnings("JBCT-EX-01")
        void destroy_ofARegisteredCluster_takesTheEnumerationPath_notTheLedgerOnlyReap() throws IOException {
            assertThat(BootstrapStatePersistence.save(recordedWithHash("some-other-config-hash")).isSuccess()).isTrue();
            register(name, "http://10.255.255.1:8080");

            var exitCode = destroy("--cluster", name.value(), "--yes");

            assertThat(reaped).as("a registered cluster never takes the ledger-only reap").isEmpty();
            assertThat(requests).as("the enumeration path issued its node-list request").isNotEmpty();
            assertThat(exitCode).as("enumeration failed, so the undrained destroy is refused").isEqualTo(ExitCode.ERROR);
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("REFUSING to destroy '" + name.value() + "'");
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("has no registry entry");
            assertThat(Files.exists(BootstrapStatePersistence.statePath(name))).as("the ledger is untouched").isTrue();
        }

        /// vc — `--keep-resources` is a safety flag: over a readable ledger with no registry entry it reaps nothing,
        /// instead of being routed to the ledger reap and ignored.
        @Test
        void destroy_withKeepResources_overAnUnregisteredLedger_reapsNothingAndKeepsTheLedger() {
            assertThat(BootstrapStatePersistence.save(recordedWithHash("some-other-config-hash")).isSuccess()).isTrue();

            destroy("--cluster", name.value(), "--yes", "--keep-resources");

            assertThat(reaped).as("--keep-resources must reach no cleanup").isEmpty();
            assertThat(Files.exists(BootstrapStatePersistence.statePath(name))).as("the ledger is kept").isTrue();
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("has no registry entry")
                                                             .doesNotContain("Reaping the");
        }

        private int destroy(String... args) {
            var command = new ClusterDestroyCommand();

            new CommandLine(command).parseArgs(args);

            return command.call();
        }

        private Result<Unit> failingReap(BootstrapState state) {
            reaped.add(state.clusterName().value());

            return Causes.cause("reap failed: the provider refused the termination").result();
        }
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void register(ClusterName cluster, String endpoint) throws IOException {
        var registry = ClusterRegistry.load().unwrap().add(cluster.value(), endpoint, Option.none());

        Files.createDirectories(registry.registryPath().getParent());
        assertThat(registry.save().isSuccess()).as("the isolated registry is written").isTrue();
    }

    private static Path registryPath() {
        return ClusterRegistry.load().unwrap().registryPath();
    }

    /// Fails every management request immediately and records that it was issued.
    private record RequestCountingFailure(List<String> requests) implements HttpOperations {
        static RequestCountingFailure requestCountingFailure(List<String> requests) {
            return new RequestCountingFailure(requests);
        }

        @Override
        public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
            requests.add(request.uri().toString());

            return Causes.cause("connection refused").promise();
        }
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
        assertRefusedWithoutReaping(recorded, ledgerJson, this::resumeRefusal);
    }

    @SuppressWarnings("JBCT-EX-01")
    private void assertRefusedWithoutReaping(BootstrapState recorded, String ledgerJson, Supplier<Cause> resume) throws IOException {
        assertRefusedWithoutReaping(recorded, ledgerJson, resume, "Config has changed");
    }

    @SuppressWarnings("JBCT-EX-01")
    private void assertForeignLedgerRefusedWithoutReaping(BootstrapState recorded, String tag) throws IOException {
        assertRefusedWithoutReaping(recorded, recorded.toJson(), this::resumeRefusal, foreignLedgerText(tag));
    }

    /// The R-TAG refusal for a ledger under `tag`: it names the tag and this CLI's format, and the way forward.
    private static String foreignLedgerText(String tag) {
        return "ledger written by another CLI version (identity format " + tag + ", this CLI writes b1:); nothing was changed;"
               + " destroy the cluster, then bootstrap";
    }

    @SuppressWarnings("JBCT-EX-01")
    private void assertRefusedWithoutReaping(BootstrapState recorded,
                                             String ledgerJson,
                                             Supplier<Cause> resume,
                                             String expectedText) throws IOException {
        var stateFile = BootstrapStatePersistence.statePath(name);

        Files.createDirectories(stateFile.getParent());
        Files.writeString(stateFile, ledgerJson, StandardCharsets.UTF_8);
        var bytesBefore = Files.readAllBytes(stateFile);
        var cause = resume.get();

        assertThat(cause.message()).contains(expectedText);
        assertThat(reaped).as("a refused resume must not reach the cleanup that reaps the recorded resources").isEmpty();
        assertThat(Files.readAllBytes(stateFile)).as("the ledger recording the VM is untouched").isEqualTo(bytesBefore);
        assertThat(BootstrapStatePersistence.read(name).unwrap().map(BootstrapState::createdResources)).as("the recorded resource is still present")
                  .isEqualTo(Option.some(recorded.createdResources()));
    }

    private Cause resumeRefusal() {
        return ClusterBootstrapOrchestrator.bootstrap(forgeConfig(name), true, false, List.of(), false, storedToml())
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
