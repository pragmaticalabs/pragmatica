// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.pragmatica.aether.cli.CliJson;
import org.pragmatica.aether.cli.NonBlankTarget;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.management.route.DisruptionBudgetRefusal;
import org.pragmatica.aether.management.route.LeaderRefusal;
import org.pragmatica.aether.environment.NodeAddress;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.JsonNode;

import static org.pragmatica.aether.management.route.ManagementRoute.NODE_DRAIN;
import static org.pragmatica.aether.management.route.ManagementRoute.NODE_ENDPOINT_GET;
import static org.pragmatica.aether.management.route.ManagementRoute.NODE_LIFECYCLE_GET;
import static org.pragmatica.aether.management.route.ManagementRoute.NODE_LIFECYCLE_LIST;
import static org.pragmatica.aether.management.route.ManagementRoute.NODE_SHUTDOWN;
import static org.pragmatica.lang.Option.option;


@Command(name = "destroy", description = "Destroy the active cluster (drain + shutdown all nodes)")
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01", "JBCT-SEQ-01"})
class ClusterDestroyCommand implements Callable<Integer> {
    /// Package-visible so a test asserts the announced ceiling against **the constant that enforces it**
    /// rather than against a restated literal — the same arrangement as
    /// [BootstrapCleanup#FIREWALL_DELETE_ATTEMPTS], and the reason #994's "servers are still detaching" is
    /// the cautionary case: an announcement that can drift from the code is a false diagnostic waiting to
    /// happen.
    static final int DRAIN_POLL_INTERVAL_MS = 2000;
    static final int DRAIN_TIMEOUT_SECONDS = 120;

    /// Lifecycle states of a node that has accepted a drain or a shutdown and not yet left.
    private static final java.util.Set<String> DRAINING_STATES = java.util.Set.of("DRAINING", "SETTLED");

    /// #994 verification finding SF-1 — carries `Result<Option<…>>` rather than `Option<…>`, so
    /// **an UNREADABLE ledger is distinguishable from an ABSENT one.** Under the old `Option` seam a torn
    /// `bootstrap-state.json` arrived as empty, which `cleanupCloudResources` read as "no bootstrap state
    /// — skipping resource cleanup", returned `true` for, and then removed the registry entry and exited 0
    /// over servers that were still billing. That is reachable by exactly the failure the incidents ended
    /// in: the operator killing bootstrap mid-write.
    ///
    /// `org.pragmatica.lang.Option` is spelled out because the simple name `Option` in this file is
    /// picocli's `@Option` annotation — the same reason the previous declaration was fully qualified.
    static Function<ClusterName, Result<org.pragmatica.lang.Option<BootstrapState>>> stateLoader = BootstrapStatePersistence::read;

    /// #997 — points at [#cleanupLedgerAroundVmSweep], not `BootstrapCleanup::cleanup`, so the
    /// cluster-labelled VM sweep runs INSIDE the ledger walk (between the last VM delete and the firewall
    /// delete) instead of after it. The seam's TYPE is unchanged, so every test that injects a
    /// `state -> Result` cleaner still does.
    static Function<BootstrapState, Result<Unit>> resourceCleaner = ClusterDestroyCommand::cleanupLedgerAroundVmSweep;

    /// #481 — cluster-scoped ssh-key sweep seam, called AFTER the state-based cleanup so recorded keys
    /// already deleted are tolerated. Deletes account keys named `aether-bootstrap-<cluster>-*` (the
    /// delimiter boundary) that `resourceCleaner` misses (reused / unrecorded keys). Injectable like
    /// `resourceCleaner`/`stateLoader` so tests exercise it without a real cloud call.
    static BiFunction<BootstrapState, ClusterName, Result<Unit>> sshKeySweeper = BootstrapCleanup::sweepClusterSshKeys;

    /// RFC-0017 stage 6 / C3 — cluster-scoped VM sweep seam. Reaps the cluster-labelled VMs the
    /// bootstrap state never recorded (stage-5 cluster-provisioned workers, auto-heal
    /// replacements); selector is built from the cluster name, never a bare filter.
    static BiFunction<BootstrapState, ClusterName, Result<Unit>> vmSweeper = BootstrapCleanup::sweepClusterVms;

    /// #521 — registry-removal seam, injectable like `resourceCleaner`/`stateLoader` so a test can assert
    /// that a FAILED cloud cleanup leaves the entry in place (the operator's only remaining handle on VMs
    /// that are still billing) without writing to the real `~/.aether/clusters.toml`.
    static BiFunction<ClusterRegistry, ClusterName, Result<ClusterRegistry>> registryRemover = ClusterDestroyCommand::removeRegistryEntry;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Option(names = "--yes", description = "Skip interactive confirmation")
    private boolean skipConfirmation;

    @Option(names = "--keep-resources", description = "Skip cloud resource termination (registry only)")
    private boolean keepResources;

    /// Raw picocli-bound text, deliberately NOT a [ClusterName]: picocli assigns it before any Aether
    /// code runs, so the parse happens in [#isOverrideAcceptable] / [#destroyCluster] where a rejection
    /// can be reported as a usage error.
    @Option(names = "--cluster", converter = NonBlankTarget.class, description = "Override active cluster — destroy named cluster instead (CLI > active-context)")
    private String clusterNameOverride;

    /// #998 — the opt-in for a destroy that CANNOT reach its own cluster. Enumeration failure used to be
    /// absorbed into an empty node list, which silently skipped DRAIN_NODES and SHUTDOWN_NODES and deleted
    /// the VMs anyway; an undrained destroy is now a refusal the operator has to override by name.
    @Option(names = "--force-undrained", description = "Destroy even if the cluster's nodes cannot be enumerated — VMs are deleted WITHOUT a graceful drain")
    private boolean forceUndrained;

    @Contract
    void setKeepResources(boolean value) {
        this.keepResources = value;
    }

    @Contract
    void setForceUndrained(boolean value) {
        this.forceUndrained = value;
    }

    @Contract
    void setClusterNameOverride(String value) {
        this.clusterNameOverride = value;
    }

    @Override
    public Integer call() {
        if (!isOverrideAcceptable()) {
            System.err.println("Invalid --cluster value: '" + clusterNameOverride
                              + "': must match ^[a-z]([a-z0-9-]{0,61}[a-z0-9])?$");

            return ExitCode.USAGE;
        }

        return ClusterRegistry.load()
                              .flatMap(this::executeDestroy)
                              .fold(ClusterDestroyCommand::onFailure, v -> v);
    }

    private boolean isOverrideAcceptable() {
        if (clusterNameOverride == null || clusterNameOverride.isBlank()) {
            return true;
        }

        return ClusterName.PATTERN.matcher(clusterNameOverride).matches();
    }

    private Result<Integer> executeDestroy(ClusterRegistry registry) {
        return requireOneTarget().flatMap(_ -> requireConfigAgrees())
                               .flatMap(_ -> resolveTarget(registry))
                               .flatMap(entry -> destroyCluster(registry, entry));
    }

    /// A command built without a parent is not part of a CLI session and has no session endpoint to conflict with.
    private Result<Unit> requireOneTarget() {
        return option(parent).map(cluster -> cluster.requireOneTarget(namedCluster()))
                     .or(Result::unitResult);
    }

    private Result<Unit> requireConfigAgrees() {
        return option(parent).map(cluster -> cluster.requireConfigAgrees(namedCluster()))
                     .or(Result::unitResult);
    }

    private org.pragmatica.lang.Option<String> namedCluster() {
        return option(clusterNameOverride).filter(Verify.Is::present);
    }

    private Result<ClusterRegistry.ClusterEntry> resolveTarget(ClusterRegistry registry) {
        if (clusterNameOverride == null || clusterNameOverride.isBlank()) {
            return registry.current()
                           .toResult(ClusterHttpClient.HttpError.NO_ACTIVE_CLUSTER);
        }

        return Result.success(findOrSynthesizeEntry(registry, clusterNameOverride));
    }

    private static ClusterRegistry.ClusterEntry findOrSynthesizeEntry(ClusterRegistry registry, String name) {
        return registry.entries()
                       .stream()
                       .filter(e -> e.name()
                                     .equals(name))
                       .findFirst()
                       .orElseGet(() -> new ClusterRegistry.ClusterEntry(name,
                                                                         "",
                                                                         org.pragmatica.lang.Option.none()));
    }

    /// The registry entry's name is the LAST place a raw `String` cluster name survives on this path —
    /// `ClusterRegistry` is a persisted TOML index whose section keys are the names, and it stays
    /// `String`-typed. It is parsed HERE, immediately before it becomes a destroy selector, because
    /// everything downstream (`aether-cluster=<name>` VM sweep, `aether-bootstrap-<name>-` key sweep,
    /// the state-file path) is a scoping decision that must not run on an unparseable name.
    private Result<Integer> destroyCluster(ClusterRegistry registry, ClusterRegistry.ClusterEntry entry) {
        return ClusterName.clusterName(entry.name()).flatMap(clusterName -> destroyNamed(registry, entry, clusterName));
    }

    private Result<Integer> destroyNamed(ClusterRegistry registry,
                                         ClusterRegistry.ClusterEntry entry,
                                         ClusterName clusterName) {
        if (!skipConfirmation && !confirmDestruction(clusterName)) {
            System.out.println("Aborted.");

            return Result.success(ExitCode.CANCELLED);
        }

        return unregisteredLedger(registry, clusterName).fold(() -> destroyRegistered(registry, entry, clusterName),
                                                              state -> Result.success(reapUnregisteredLedger(state)));
    }

    /// #2745 — a broken key file ends the destroy here, before the first request and before anything is deleted,
    /// `--force-undrained` included.
    private Result<Integer> destroyRegistered(ClusterRegistry registry,
                                              ClusterRegistry.ClusterEntry entry,
                                              ClusterName clusterName) {
        return installTargetApiKey(entry).flatMap(_ -> performDestruction(registry,
                                                                          clusterName,
                                                                          installTargetEndpoint(entry)));
    }

    /// C-4074-2 — a cluster whose bootstrap never reached `BootstrapPhasePost.registerAndActivate` has no registry
    /// entry, so it has no endpoint to enumerate and nothing to drain or deregister; what it has is this machine's
    /// readable ledger. That is the state a refused `--resume` leaves, and the refusal advises this destroy. Without
    /// this branch the synthesized blank-endpoint entry failed enumeration and destroy refused, so the advice led
    /// into a second refusal.
    ///
    /// The explicit flags keep their own meaning: `--keep-resources` reaps nothing, and `--force-undrained` asks for
    /// the undrained teardown with its sweeps. An unreadable ledger reads as absent here and takes the existing
    /// path, which refuses: it cannot say what is billing.
    private org.pragmatica.lang.Option<BootstrapState> unregisteredLedger(ClusterRegistry registry,
                                                                          ClusterName clusterName) {
        if (keepResources || forceUndrained || isRegistered(registry, clusterName)) {
            return org.pragmatica.lang.Option.none();
        }

        return recordedState(clusterName);
    }

    private static boolean isRegistered(ClusterRegistry registry, ClusterName clusterName) {
        return registry.entries()
                       .stream()
                       .anyMatch(entry -> entry.name()
                                               .equals(clusterName.value()));
    }

    /// Reaps exactly the resources the ledger records, through the same cleanup a failed bootstrap runs
    /// ([ClusterBootstrapOrchestrator#cleanupHook], `BootstrapCleanup::cleanup`): the old implicit reap, now an
    /// explicit operator choice. It deletes the ledger only on full success and never falls back to the
    /// cluster-labelled VM or SSH-key sweeps, which select by name and could reach resources this machine never
    /// recorded.
    ///
    /// #4531 — a ledger that records nothing leaves the reap nothing to do and names no server, whatever its sources: no
    /// provider is asked here, so destroy refuses and keeps the ledger.
    private static int reapUnregisteredLedger(BootstrapState state) {
        if (state.createdResources().isEmpty()) {
            return refuseEmptyUnregisteredLedger(state.clusterName());
        }

        System.out.printf("Cluster '%s' has no registry entry (its bootstrap never registered it), so there is nothing"
                         + " to drain or deregister. Reaping the %d resource(s) its bootstrap state records.%n",
                          state.clusterName(),
                          state.createdResources().size());

        return ClusterBootstrapOrchestrator.cleanupHook()
                                           .apply(state)
                                           .fold(cause -> reportLedgerKept(state, cause),
                                                 _ -> reportLedgerReaped(state));
    }

    private static int refuseEmptyUnregisteredLedger(ClusterName clusterName) {
        System.err.printf("  REFUSING to report '%s' destroyed: it has no registry entry and its bootstrap ledger records no"
                         + " resources, so NOTHING was looked for or deleted at the provider and the ledger is kept.%n",
                          clusterName);
        System.err.printf("  Check the provider for its servers, label aether-cluster=%s: from a repository checkout,"
                         + " tools/cloud-reaper.sh --cluster %s lists them (Hetzner) and --destroy deletes them.%n",
                          clusterName,
                          clusterName);
        System.err.printf("  Only when there are none, or they are gone, remove the ledger: rm '%s'%n",
                          BootstrapStatePersistence.statePath(clusterName));

        return ExitCode.CLEANUP_FAILED;
    }

    private static int reportLedgerReaped(BootstrapState state) {
        System.out.printf("Cluster '%s' destroyed: every recorded resource is gone and its bootstrap state is"
                         + " removed. It can be bootstrapped again.%n",
                          state.clusterName());

        return ExitCode.SUCCESS;
    }

    private static int reportLedgerKept(BootstrapState state, Cause cause) {
        System.err.printf("  Cleanup of cluster '%s' failed: %s%n  Its bootstrap state is kept as the record of what"
                         + " may still be billing; re-run: aether cluster destroy --cluster %s --yes%n",
                          state.clusterName(),
                          cause.message(),
                          state.clusterName());

        return ExitCode.CLEANUP_FAILED;
    }

    /// #998 — with [#installTargetApiKey], points EVERY management call this destroy makes at the cluster being
    /// destroyed; returns that target endpoint (or the refusal) so node enumeration can be skipped rather than
    /// misdirected.
    ///
    /// Both halves were cross-cluster leaks through [ClusterHttpClient]'s registry fallbacks, and the
    /// endpoint half is why fixing the missing port alone would NOT have made the observed command work:
    ///
    /// - **Endpoint.** A `--cluster X` whose registry entry is absent or blank got no override installed at
    ///   all, so `resolveEndpoint()` fell through to `registry.current()` — the ACTIVE cluster. Destroy
    ///   would then enumerate, DRAIN and SHUT DOWN a different, healthy cluster's nodes while reaping X's
    ///   cloud resources. `findOrSynthesizeEntry` exists so a cluster whose entry is already gone can still
    ///   have its resources reaped; it must not also borrow somebody else's nodes.
    /// - **API key.** `resolveApiKey()` reads `registry.current()`'s `api_key_env` too, so a
    ///   `--cluster X` destroy presented the ACTIVE cluster's credential to X and earned a 401. The target's
    ///   own key is installed here, file first (the same `~/.aether/clusters/<name>/api-key` path
    ///   [ClusterTargetMixin] installs) then its recorded `api_key_env`.
    ///
    /// A target with neither a key file nor an `api_key_env` gets no key but the one the operator typed: the endpoint
    /// installed here is not the context's, so the active cluster's key is not looked up for it (#584).
    private static Result<String> installTargetEndpoint(ClusterRegistry.ClusterEntry entry) {
        return targetEndpoint(entry).onSuccess(ClusterHttpClient::setEndpointOverride);
    }

    private static Result<String> targetEndpoint(ClusterRegistry.ClusterEntry entry) {
        return option(entry.endpoint()).filter(endpoint -> !endpoint.isBlank())
                     .toResult(DestroyError.General.NO_TARGET_ENDPOINT);
    }

    /// With no recorded endpoint nothing is dialled, so the key file is not read.
    private static Result<Unit> installTargetApiKey(ClusterRegistry.ClusterEntry entry) {
        return targetEndpoint(entry).fold(_ -> Result.unitResult(), _ -> ClusterTargetMixin.installApiKey(entry));
    }

    /// #995 — against a healthy 3-node cloud cluster this emitted NOTHING for ~2.5 minutes and deleted
    /// nothing, and the operator killed it with three paid servers still running. Nothing here was
    /// announced: the first statement is a node-list HTTP request that can block for the whole
    /// [ClusterHttpClient#REQUEST_TIMEOUT] (130s by default) and whose failure was discarded by
    /// `.or(List.of())`; with an empty node list the drain and shutdown loops then print nothing either.
    /// So the command's entire observable output could begin more than two minutes in.
    ///
    /// Every phase now announces itself BEFORE it blocks, names the ceiling it may wait for, and reports
    /// its own failure. Silence is what invited the intervention that produced a half-destroyed cluster;
    /// an operator must be able to tell "working" from "wedged" without reading this file.
    ///
    /// #994 verification finding SF-3 — package-visible because **no test reached this method at all.**
    /// The three phase methods were each driven individually and every test entering through `call()`
    /// returned early (invalid `--cluster`, or an aborted confirmation), so deleting
    /// `announceDestroyPlan(clusterName)` from here — #995's entire "say so before the wait begins"
    /// deliverable — left all 724 tests green (measured, probe V3). The PHASE SEQUENCE was unpinned for the
    /// same reason: the order these five run in is the property the announcement describes, and nothing
    /// checked it.
    ///
    /// #998 — enumeration is now a GATE, not a best-effort first step. A failure routes to
    /// [#onEnumerationFailed] instead of being flattened into an empty node list, because the two states it
    /// used to merge have opposite consequences: a cluster that genuinely has no nodes needs no drain, and a
    /// cluster that cannot be reached needs one it cannot get.
    /// #1023 — the bootstrap ledger is read HERE, before the first management request, because both of the
    /// two observed failures are answered by data it already holds: every node's address (the endpoint
    /// SPOF) and the cluster secret (the trust anchor). Neither is new state; destroy already loaded this
    /// same ledger, but only in [#cleanupCloudResources], three phases too late to reach the cluster with.
    Result<Integer> performDestruction(ClusterRegistry registry, ClusterName clusterName, Result<String> endpoint) {
        announceDestroyPlan(clusterName);
        var state = recordedState(clusterName);

        prepareClusterTrust(endpoint, state);

        return fetchNodeIds(endpoint, siblingEndpoints(endpoint, state), clusterName).fold(_ -> onEnumerationFailed(registry,
                                                                                                                    clusterName,
                                                                                                                    endpoint),
                                                                                           nodeIds -> destroyEnumerated(registry,
                                                                                                                        clusterName,
                                                                                                                        nodeIds));
    }

    /// An unreadable ledger arrives here as ABSENT, which is deliberate and is NOT a softening of #994's
    /// SF-1: [#cleanupCloudResources] re-reads the same file and still refuses to report cleanup done when
    /// it cannot be read. The two decisions are different. "I cannot derive a trust anchor or a fallback
    /// address" costs an enumeration attempt and ends in the #998 refusal; "I cannot tell which resources
    /// are still billing" must never end in a removed registry entry.
    private static org.pragmatica.lang.Option<BootstrapState> recordedState(ClusterName clusterName) {
        return stateLoader.apply(clusterName)
                          .or(org.pragmatica.lang.Option.none());
    }

    Result<Integer> destroyEnumerated(ClusterRegistry registry, ClusterName clusterName, List<String> nodeIds) {
        var state = recordedState(clusterName);
        var accounting = reconcile(nodeIds, state);

        reportUnlisted(accounting);
        var outcome = drainAndShutdown(nodeIds, isDockerCluster(state), destroyRequests(state, clusterName));
        var drainResults = outcome.drains();
        var shutdownResults = outcome.shutdowns();

        if (!forceUndrained && hasFailures(drainResults, shutdownResults)) {
            return Result.success(refuseFailedOperations(clusterName, drainResults, shutdownResults));
        }

        var cleanupOk = cleanupCloudResources(clusterName);

        return finalizeDestruction(registry,
                                   clusterName,
                                   cleanupOk,
                                   nodeIds,
                                   drainResults,
                                   shutdownResults,
                                   forceUndrained,
                                   accounting);
    }

    /// `docker port` runs only for a cluster the bootstrap ledger records as docker containers: a loopback endpoint alone proves nothing (a
    /// Forge or local cluster is on loopback too), and a hung docker daemon would add its timeout to every node of a cluster that has no docker.
    static boolean isDockerCluster(org.pragmatica.lang.Option<BootstrapState> state) {
        return state.map(value -> value.createdResources()
                                       .stream()
                                       .anyMatch(resource -> "docker".equals(resource.provider())))
                    .or(false);
    }

    static boolean hasFailures(List<NodeResult> drainResults, List<NodeResult> shutdownResults) {
        return drainResults.stream()
                           .anyMatch(NodeResult::failure) || shutdownResults.stream()
                                                                            .anyMatch(NodeResult::failure);
    }

    /// A drain or shutdown that failed is not a teardown that succeeded (#2089): reporting "destroyed successfully" with exit 0 over
    /// failed operations told a script the cluster was gone gracefully when its nodes were never drained. Like an enumeration failure, it stops
    /// BEFORE anything is deleted, so nothing is lost and the destroy can be re-run, and it names the explicit way through.
    private static int refuseFailedOperations(ClusterName clusterName,
                                              List<NodeResult> drainResults,
                                              List<NodeResult> shutdownResults) {
        System.err.printf("  REFUSING to delete the VMs of '%s': %s. NOTHING has been deleted and the registry entry is kept.%n",
                          clusterName,
                          failureSummary(drainResults, shutdownResults));
        System.err.printf("  Re-run once the cluster answers, or accept an undrained teardown explicitly:"
                         + " aether cluster destroy --cluster %s --yes --force-undrained%n",
                          clusterName);

        return ExitCode.ERROR;
    }

    private static String failureSummary(List<NodeResult> drainResults, List<NodeResult> shutdownResults) {
        return java.util.stream.Stream.of(failedList("drain", drainResults),
                                          failedList("shutdown", shutdownResults))
                                      .filter(part -> !part.isEmpty())
                                      .collect(java.util.stream.Collectors.joining("; "));
    }

    private static String failedList(String operation, List<NodeResult> results) {
        var failed = results.stream()
                            .filter(NodeResult::failure)
                            .map(result -> result.nodeId() + ": " + result.reason())
                            .toList();

        return failed.isEmpty()
               ? ""
               : String.format("%d of %d %s operations failed (%s)",
                               failed.size(),
                               results.size(),
                               operation,
                               String.join("; ", failed));
    }

    /// #998 expectation 2 — an enumeration failure stops the destroy BEFORE anything is deleted, so the
    /// cluster, its VMs and its registry entry all survive for a retry. `--force-undrained` is the operator
    /// saying the undrained teardown is what they want; it is not the default, because the default used to
    /// delete three paid VMs without draining any of them and report `Drains succeeded: 0/0`.
    private Result<Integer> onEnumerationFailed(ClusterRegistry registry,
                                                ClusterName clusterName,
                                                Result<String> endpoint) {
        if (forceUndrained && !keepResources && hasNoLedger(clusterName)) {
            return Result.success(refuseWithoutLedger(registry, clusterName));
        }

        if (forceUndrained) {
            System.out.printf("  --force-undrained: The cluster did not confirm its name '%s' and list its nodes, so NOTHING was"
                             + " drained or shut down. The destroy goes on anyway, as requested.%n",
                              clusterName);

            return destroyEnumerated(registry, clusterName, List.of());
        }

        return Result.success(refuseUndrainedDestroy(clusterName, endpoint));
    }

    private static boolean hasNoLedger(ClusterName clusterName) {
        return stateLoader.apply(clusterName)
                          .map(org.pragmatica.lang.Option::isEmpty)
                          .or(false);
    }

    /// With nothing drained and no ledger, nothing is deleted and the provider is not asked. A renamed entry and a re-run after a
    /// failed registry save look alike from here, so one refusal covers both and keeps the entry.
    private static int refuseWithoutLedger(ClusterRegistry registry, ClusterName clusterName) {
        System.err.printf("  REFUSING to report '%s' destroyed: this machine has no record of the cluster's servers (no bootstrap ledger)"
                         + " and the provider was not asked, so NOTHING was deleted and the registry entry is kept.%n",
                          clusterName);
        System.err.printf("  If the cluster was renamed, restore the old name: rename [clusters.%s] in %s back to it (ledgers are"
                         + " kept by name in %s), then re-run.%n",
                          clusterName,
                          registry.registryPath(),
                          BootstrapStatePersistence.aetherDir());
        System.err.printf("  Check the provider console for its servers before --keep-resources; only if they are already gone: aether"
                         + " cluster destroy --cluster %s --yes --force-undrained --keep-resources%n",
                          clusterName);

        return ExitCode.ERROR;
    }

    private static int refuseUndrainedDestroy(ClusterName clusterName, Result<String> endpoint) {
        System.err.printf("  REFUSING to destroy '%s': its nodes could not be enumerated, so nothing can be"
                         + " drained or shut down. NOTHING has been deleted and the registry entry is kept —"
                         + " no VM, firewall, key or ledger was touched.%n",
                          clusterName);
        endpointDiagnostic(endpoint).onPresent(hint -> System.err.println("  " + hint));
        System.err.printf("  Repair the endpoint and re-run, or accept an undrained teardown explicitly:"
                         + " aether cluster destroy --cluster %s --yes --force-undrained%n",
                          clusterName);

        return ExitCode.ERROR;
    }

    /// #995 expectation 3 — "if it can take minutes, say so before the wait begins". The figures are read
    /// from the constants that actually bound the waits, so the estimate cannot drift away from the code.
    @Contract
    private void announceDestroyPlan(ClusterName clusterName) {
        System.out.printf("Destroying cluster '%s' in %d phases. This can take minutes: node enumeration"
                         + " waits up to %ds, each node's drain up to %ds, and cloud resource deletion is"
                         + " paced by the provider.%n",
                          clusterName,
                          DestroyPhase.values().length,
                          requestTimeoutSeconds(),
                          DRAIN_TIMEOUT_SECONDS);
    }

    /// #995 — the destroy pipeline's phases, printed in the same `[Phase n/m: NAME]` shape
    /// [ClusterBootstrapOrchestrator#logPhase] uses for bootstrap, so an operator reading a bootstrap
    /// transcript and a destroy transcript reads one format rather than two.
    enum DestroyPhase {
        ENUMERATE_NODES,
        DRAIN_NODES,
        SHUTDOWN_NODES,
        CLOUD_CLEANUP,
        REGISTRY
    }

    @Contract
    static void logPhase(DestroyPhase phase, String message) {
        System.out.printf("[Phase %d/%d: %s] %s%n",
                          phase.ordinal() + 1,
                          DestroyPhase.values().length,
                          phase.name(),
                          message);
    }

    /// The real ceiling on a single management request, read from [ClusterHttpClient#REQUEST_TIMEOUT]
    /// rather than restated: an announced timeout that does not match the one in force is the same class
    /// of false diagnostic as #994's "servers are still detaching".
    private static long requestTimeoutSeconds() {
        return option(ClusterHttpClient.REQUEST_TIMEOUT.get()).map(Duration::toSeconds)
                     .or(0L);
    }

    /// #521 — registry honesty. The registry entry is the operator's only handle on a cluster whose VMs may
    /// still be billing, so it is removed ONLY once cloud cleanup has actually succeeded; a failed cleanup
    /// keeps it so `aether cluster destroy` can simply be re-run. `--keep-resources` routes `cleanupOk` to
    /// true by design — skipping termination is the explicitly acknowledged path there, and removing the
    /// entry is correct.
    static Result<Integer> finalizeDestruction(ClusterRegistry registry,
                                               ClusterName clusterName,
                                               boolean cleanupOk,
                                               List<String> nodeIds,
                                               List<NodeResult> drainResults,
                                               List<NodeResult> shutdownResults) {
        return finalizeDestruction(registry, clusterName, cleanupOk, nodeIds, drainResults, shutdownResults, false);
    }

    static Result<Integer> finalizeDestruction(ClusterRegistry registry,
                                               ClusterName clusterName,
                                               boolean cleanupOk,
                                               List<String> nodeIds,
                                               List<NodeResult> drainResults,
                                               List<NodeResult> shutdownResults,
                                               boolean undrainedAccepted) {
        return finalizeDestruction(registry,
                                   clusterName,
                                   cleanupOk,
                                   nodeIds,
                                   drainResults,
                                   shutdownResults,
                                   undrainedAccepted,
                                   Accounting.NONE);
    }

    static Result<Integer> finalizeDestruction(ClusterRegistry registry,
                                               ClusterName clusterName,
                                               boolean cleanupOk,
                                               List<String> nodeIds,
                                               List<NodeResult> drainResults,
                                               List<NodeResult> shutdownResults,
                                               boolean undrainedAccepted,
                                               Accounting accounting) {
        if (!cleanupOk) {
            logPhase(DestroyPhase.REGISTRY,
                     "Keeping the registry entry — cloud cleanup was not completed, and the entry is the operator's"
                    + " remaining handle on resources that may still be billing");

            return Result.success(printSummary(clusterName,
                                               nodeIds,
                                               drainResults,
                                               shutdownResults,
                                               false,
                                               false,
                                               undrainedAccepted,
                                               accounting));
        }

        logPhase(DestroyPhase.REGISTRY, "Removing the registry entry for '" + clusterName + "'");

        return registryRemover.apply(registry, clusterName)
                              .map(_ -> printSummary(clusterName,
                                                     nodeIds,
                                                     drainResults,
                                                     shutdownResults,
                                                     true,
                                                     true,
                                                     undrainedAccepted,
                                                     accounting));
    }

    boolean cleanupCloudResources(ClusterName clusterName) {
        logPhase(DestroyPhase.CLOUD_CLEANUP,
                 "Deleting cloud resources recorded at bootstrap, then sweeping cluster-labelled VMs and"
                + " SSH keys. Each delete is reported as it is issued; a firewall still in use is retried"
                + " up to " + BootstrapCleanup.FIREWALL_DELETE_ATTEMPTS
                + " times, " + (BootstrapCleanup.FIREWALL_DELETE_RETRY_MILLIS / 1000)
                + "s apart");
        if (keepResources) {
            System.out.println("--keep-resources: skipping cloud resource termination.");

            return true;
        }

        return stateLoader.apply(clusterName)
                          .map(state -> state.fold(() -> warnNoState(clusterName),
                                                   this::runCleanup))
                          .onFailure(cause -> warnUnreadableState(clusterName, cause))
                          .or(false);
    }

    /// #994 verification finding SF-1 — an unreadable ledger is a cleanup FAILURE, not an empty cluster.
    /// Returning `false` is what keeps the registry entry (#521's property: the entry is the operator's
    /// remaining handle on resources that may still be billing) and exits non-zero, so `destroy` can be
    /// re-run once the file is repaired or the reaper has finished the job. The alternative — the previous
    /// behaviour — was "destroyed successfully", exit 0, entry gone, servers running.
    @Contract
    private static void warnUnreadableState(ClusterName clusterName, Cause cause) {
        System.err.printf("  WARN: the bootstrap state file for cluster '%s' exists but cannot be read: %s%n",
                          clusterName,
                          cause.message());
        System.err.printf("  REFUSING to report cleanup as done: an unreadable ledger is NOT an empty one, and every"
                         + " resource it recorded may still be billing. The registry entry is kept so this can be"
                         + " retried. Finish teardown with: tools/cloud-reaper.sh --cluster %s --destroy%n",
                          clusterName);
    }

    /// #4531 — no ledger is not an empty cluster: nothing here says what the cluster rented, so nothing is looked for and nothing is
    /// deleted. Returning `false` keeps the registry entry and exits non-zero; only `--keep-resources` removes it without a ledger.
    private static boolean warnNoState(ClusterName clusterName) {
        System.err.printf("  REFUSING to report cleanup as done: this machine has no bootstrap ledger for cluster '%s', so NOTHING was"
                         + " looked for or deleted at the provider and the registry entry is kept.%n",
                          clusterName);
        System.err.printf("  Its servers, if it rented any, carry the label aether-cluster=%s: from a repository checkout,"
                         + " tools/cloud-reaper.sh --cluster %s lists them (Hetzner) and --destroy deletes them.%n",
                          clusterName,
                          clusterName);
        System.err.printf("  If it rented none, or they are gone, remove the entry: aether cluster destroy --cluster %s --yes"
                         + " --force-undrained --keep-resources%n",
                          clusterName);

        return false;
    }

    /// #4531 — both sweeps search Hetzner only, so a ledger that records nothing and names no Hetzner source leaves
    /// this command nothing to search.
    private static boolean nothingToLookFor(BootstrapState state) {
        return state.createdResources()
                    .isEmpty() && state.sources()
                                       .values()
                                       .stream()
                                       .noneMatch(handle -> BootstrapCleanup.HETZNER_PROVIDER.equals(handle.provider()));
    }

    private static boolean warnNothingToLookFor(ClusterName clusterName) {
        System.err.printf("  REFUSING to report cleanup as done: the bootstrap ledger for cluster '%s' records no resources and"
                         + " names no Hetzner source, the only provider swept, so NOTHING was looked for or deleted at the"
                         + " provider and the registry entry is kept.%n",
                          clusterName);
        System.err.printf("  Check the provider for servers of this cluster; if there are none, remove the entry: aether cluster"
                         + " destroy --cluster %s --yes --force-undrained --keep-resources%n",
                          clusterName);

        return false;
    }

    /// #4531 — a second run reads the same ledger: with none, or with one that leaves nothing to search, it cannot
    /// complete the cleanup. An unreadable one may be repaired first.
    private static boolean retryCanSucceed(ClusterName clusterName) {
        return stateLoader.apply(clusterName)
                          .map(state -> state.map(ledger -> !nothingToLookFor(ledger))
                                             .or(false))
                          .or(true);
    }

    private static String keptEntryNote(ClusterName clusterName) {
        return retryCanSucceed(clusterName)
               ? "KEPT (cloud cleanup not completed, see above — then retry 'aether cluster destroy --cluster " + clusterName
                + " --yes')"
               : "KEPT (cloud cleanup not completed, see above; a plain retry cannot complete it)";
    }

    /// #997 — the VM sweep is no longer a step that follows the ledger cleanup; it runs INSIDE it, between
    /// the last VM-rank delete and the firewall delete (see [#cleanupLedgerAroundVmSweep]). It therefore no
    /// longer contributes its own boolean here: a sweep failure fails the cleanup it is part of.
    private boolean runCleanup(BootstrapState state) {
        if (nothingToLookFor(state)) {
            return warnNothingToLookFor(state.clusterName());
        }

        var cleanupOk = runResourceCleanup(state);
        var sweepOk = runSshKeySweep(state);

        return cleanupOk && sweepOk;
    }

    /// #997 — the ledger walk with the cluster-labelled VM sweep wired into it, which is the whole fix:
    /// `resourceCleaner` deleted the firewall and the sweep ran afterwards, so a VM the ledger never
    /// recorded held the firewall through all 6 delete attempts, failed them, and was then swept away —
    /// stranding the firewall, the one resource the ordering existed to protect.
    ///
    /// RFC-0017 stage 6 / C3's constraint is preserved and is the reason the hook fires where it does
    /// rather than first: the ledger's VMs (the CORES among them) are deleted before it, so the leader's
    /// worker reconciler is already dead and cannot re-provision what the sweep reaps. Order is now
    /// cores -> label-swept VMs -> firewall -> keys, satisfying both constraints at once.
    private static Result<Unit> cleanupLedgerAroundVmSweep(BootstrapState state) {
        return BootstrapCleanup.cleanupWithVmSweep(state, () -> sweepClusterLabelledVms(state));
    }

    private static Result<Unit> sweepClusterLabelledVms(BootstrapState state) {
        return vmSweeper.apply(state,
                               state.clusterName())
                        .onFailure(c -> System.err.println("VM sweep failed: " + c.message()))
                        .onSuccess(_ -> System.out.println("VM sweep complete."));
    }

    private boolean runResourceCleanup(BootstrapState state) {
        if (state.createdResources().isEmpty()) {
            // #997 — the sweep still runs. An empty ledger is EXACTLY the state in which unrecorded VMs are
            // billing (#994's observed failure), so skipping the label sweep here would skip it in the one
            // case it was built for. There is no firewall in an empty ledger to order it against.
            System.out.println("Bootstrap state has no created resources — nothing to clean up from the"
                              + " ledger; the cluster-labelled VM sweep still runs.");

            return sweepClusterLabelledVms(state).isSuccess();
        }

        System.out.printf("Cleaning up %d created resources from bootstrap state...%n",
                          state.createdResources().size());

        return resourceCleaner.apply(state)
                              .onFailure(c -> System.err.println("Resource cleanup failed: " + c.message()))
                              .onSuccess(_ -> System.out.println("Resource cleanup complete."))
                              .isSuccess();
    }

    private boolean runSshKeySweep(BootstrapState state) {
        return sshKeySweeper.apply(state,
                                   state.clusterName())
                            .onFailure(c -> System.err.println("SSH-key sweep failed: " + c.message()))
                            .onSuccess(_ -> System.out.println("SSH-key sweep complete."))
                            .isSuccess();
    }

    private static boolean confirmDestruction(ClusterName clusterName) {
        System.out.printf("This will destroy cluster '%s' and shut down all nodes.%n", clusterName);
        var input = new org.pragmatica.aether.cli.Prompt().prompt("Type the cluster name to confirm", "");

        return clusterName.value()
                          .equals(input);
    }

    /// #1023 failure 2 — `SSLHandshakeException … PKIX path building failed`, observed live on a
    /// `[operations.tls] auto_generate = true` cluster, so drain and shutdown could not run at all.
    ///
    /// TRACED, not inferred: [ClusterHttpClient#enableClusterTrust] had exactly ONE caller,
    /// [ClusterBootstrapOrchestrator#configureClusterHttpClient], on the bootstrap path. Destroy never
    /// installed any `SSLContext`, so every request it made used the JDK default trust store — and the
    /// cluster's leaf certificates are signed by a CA derived from `cluster_secret` via HKDF
    /// ([ClusterTrust], [SelfSignedCertificateProvider]), which is not an anchor in that store. The thing
    /// that REFUSES the connection is the default `X509TrustManager`, not the cluster: there is no path
    /// from the presented leaf to any anchor it holds.
    ///
    /// The fix installs the SAME anchor bootstrap installs — the cluster's own CA and nothing else. This is
    /// not a relaxation: verification is strictly narrower than the JDK default, not wider, and
    /// [ClusterHttpClient#enableTlsSkipVerify] (trust-all) is deliberately NOT used here: only the operator's own `-k` installs it. #209 removed that
    /// shortcut from the bootstrap path for the same reason it must not reappear on this one — destroy
    /// presents the operator API key and issues shutdown commands over this channel.
    @Contract
    static void prepareClusterTrust(Result<String> endpoint, org.pragmatica.lang.Option<BootstrapState> state) {
        // Under `-k` no anchor is installed, so neither message below would be true.
        httpsEndpoint(endpoint).filter(_ -> !ClusterHttpClient.tlsSkipVerify())
                     .onPresent(_ -> installTrustForHttps(state));
    }

    /// `https` is the signal, and it is the one bootstrap itself writes:
    /// [BootstrapPhasePost#managementScheme] returns `https` exactly when `auto_generate` is true. An
    /// `http` endpoint needs no anchor, so the whole decision is skipped rather than guessed at.
    private static org.pragmatica.lang.Option<String> httpsEndpoint(Result<String> endpoint) {
        return endpoint.option()
                       .filter(value -> "https".equals(ClusterHttpClient.schemeOf(value)));
    }

    @Contract
    private static void installTrustForHttps(org.pragmatica.lang.Option<BootstrapState> state) {
        recordedClusterSecret(state).onPresent(ClusterDestroyCommand::installDerivedTrust)
                             .onEmpty(ClusterDestroyCommand::warnNoRecordedClusterSecret);
    }

    private static org.pragmatica.lang.Option<String> recordedClusterSecret(org.pragmatica.lang.Option<BootstrapState> state) {
        return state.map(BootstrapState::clusterSecret)
                    .filter(secret -> !secret.isBlank());
    }

    @Contract
    private static void installDerivedTrust(String clusterSecret) {
        System.out.println("  Trusting this cluster's own CA, derived from the cluster_secret recorded at"
                          + " bootstrap — the same derivation the nodes used to sign their certificates."
                          + " No other issuer is trusted for this connection.");
        ClusterHttpClient.enableClusterTrust(clusterSecret);
    }

    /// The honest half, and the reason this is a NOTE rather than a silent fallback: with no recorded
    /// secret there is no anchor to derive, and the alternative — trusting whatever certificate is
    /// presented — is what #209 removed. An operator reading a bare `PKIX path building failed` cannot
    /// tell those two states apart, so this names which one they are in BEFORE the request fails.
    @Contract
    private static void warnNoRecordedClusterSecret() {
        System.err.println("  NOTE: this cluster's endpoint is https, but no cluster_secret is recorded in its"
                          + " bootstrap state, so the CA that signed its certificates cannot be derived. If"
                          + " TLS was auto-generated, the next request will fail to build a trust path"
                          + " (PKIX). Certificate verification is deliberately NOT disabled to work around"
                          + " this.");
    }

    /// #1023 failure 1 — the registry records ONE node's address as the cluster endpoint
    /// ([BootstrapPhasePost#managementEndpoint] takes `addresses().getFirst()`), and teardown is exactly
    /// when that node is most likely to be the one that is already gone. Observed live on 2026-09-11: the
    /// entry named a node the operator had deliberately killed, enumeration got a `ConnectException`, and
    /// destroy refused — while three healthy nodes were serving the very same route.
    ///
    /// The addresses are NOT a new field. [BootstrapPhaseCollect] already records every provisioned node's
    /// public IP in `BootstrapState.collectedAddresses`, and destroy already loads that ledger. Only the
    /// scheme and port are borrowed from the recorded endpoint, so a deliberately port-less or proxied
    /// entry is REPRODUCED rather than second-guessed — #998's reason for refusing to default a port
    /// applies unchanged to the siblings built from it.
    ///
    /// Any live node can answer, and this is checked at the code that enforces it rather than at a
    /// docstring: [ManagementRoute#NODE_LIFECYCLE_LIST] is `LEADER`-targeted, and
    /// `ManagementServer.tryForwardIfNotLeader` FORWARDS the request when the receiving node is not the
    /// leader. `NODE_DRAIN` and `NODE_SHUTDOWN` forward the same way, which is why the endpoint that
    /// answers is kept as the override for the rest of the destroy.
    static List<String> siblingEndpoints(Result<String> endpoint, org.pragmatica.lang.Option<BootstrapState> state) {
        return endpoint.option()
                       .map(primary -> hostSubstitutedEndpoints(primary,
                                                                collectedAddresses(state)))
                       .or(List.of());
    }

    private static List<String> collectedAddresses(org.pragmatica.lang.Option<BootstrapState> state) {
        return state.map(BootstrapState::collectedAddresses)
                    .or(List.of());
    }

    private static List<String> hostSubstitutedEndpoints(String primary, List<String> addresses) {
        return parseEndpoint(primary).filter(ClusterDestroyCommand::hasHttpScheme)
                            .map(uri -> substituteHosts(uri, primary, addresses))
                            .or(List.of());
    }

    private static org.pragmatica.lang.Option<URI> parseEndpoint(String endpoint) {
        return Result.lift(Causes::fromThrowable,
                           () -> URI.create(endpoint))
                     .option();
    }

    private static boolean hasHttpScheme(URI uri) {
        return "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
    }

    private static List<String> substituteHosts(URI uri, String primary, List<String> addresses) {
        return addresses.stream()
                        .filter(address -> !address.isBlank())
                        .map(address -> endpointForHost(uri, address))
                        .filter(candidate -> !candidate.equals(primary))
                        .distinct()
                        .toList();
    }

    /// An address carrying its OWN management port (`127.0.0.1:38913`, a docker node's published port, #2089) is used as is: grafting the
    /// recorded endpoint's port on top would build `host:port:port`, and every sibling fallback would dial nothing.
    private static String endpointForHost(URI uri, String address) {
        var parsed = NodeAddress.fromPersisted("", address);

        return parsed.managementPort()
                     .isPresent()
               ? uri.getScheme() + "://" + parsed.managementHostPort(0)
               : bareHostEndpoint(uri, address);
    }

    private static String bareHostEndpoint(URI uri, String address) {
        return uri.getPort() < 0
               ? uri.getScheme() + "://" + NodeAddress.urlHost(address)
               : uri.getScheme() + "://" + NodeAddress.urlHost(address) + ":" + uri.getPort();
    }

    /// #995 — this is the call that produced the observed silence: one management request, up to
    /// [#requestTimeoutSeconds] before it gives up, and its failure was swallowed by `.or(List.of())`
    /// with no message at all. It now says what it is about to wait for and for how long, and reports a
    /// failure instead of continuing as if the cluster had no nodes.
    /// #998 — takes the destroy TARGET's endpoint rather than re-reading
    /// [ClusterHttpClient#resolveEndpoint], so the endpoint announced is the one the request will use and a
    /// target with no recorded endpoint short-circuits here instead of silently querying the active
    /// cluster. The `Result` is returned rather than flattened by `.or(List.of())`: that flattening is what
    /// made an unreachable cluster indistinguishable from an empty one.
    Result<List<String>> fetchNodeIds(Result<String> endpoint, ClusterName clusterName) {
        return fetchNodeIds(endpoint, List.of(), clusterName);
    }

    /// #1023 — the recorded endpoint first, then each sibling address in turn.
    Result<List<String>> fetchNodeIds(Result<String> endpoint, List<String> siblings, ClusterName clusterName) {
        logPhase(DestroyPhase.ENUMERATE_NODES, enumerationAnnouncement(endpoint, siblings));

        return endpoint.flatMap(primary -> firstSuccessfulEnumeration(primary, siblings, clusterName))
                       .onFailure(cause -> warnNodeEnumerationFailed(cause, endpoint))
                       .onSuccess(ClusterDestroyCommand::reportNodesFound);
    }

    /// The first candidate that passes [DestroyRequests#requireServes] and lists the nodes KEEPS the endpoint override,
    /// so DRAIN and SHUTDOWN follow the node that proved reachable instead of the one the registry happens to name.
    /// Enumerating from a live node and then draining against a dead one would be a fix in name only.
    ///
    /// When none does, the failure names every address tried and what each answered, and the override goes back to the
    /// endpoint the operator recorded: the siblings are a recovery path, not a redefinition of the target.
    private static Result<List<String>> firstSuccessfulEnumeration(String primary,
                                                                   List<String> siblings,
                                                                   ClusterName clusterName) {
        var answers = new ArrayList<String>();
        var recorded = enumerateFrom(primary, clusterName, answers);

        if (recorded.isSuccess()) {
            return recorded;
        }

        if (!siblings.isEmpty()) {
            announceSiblingFallback(recorded, siblings);
        }

        for (var candidate : siblings) {
            System.out.printf("  Trying recorded node address %s...%n", candidate);
            var attempt = enumerateFrom(candidate, clusterName, answers);

            if (attempt.isSuccess()) {
                reportSiblingSucceeded(candidate);

                return attempt;
            }
        }

        ClusterHttpClient.setEndpointOverride(primary);

        return DestroyError.NoAddressOfCluster.noAddressOfCluster(clusterName, answers).result();
    }

    private static Result<List<String>> enumerateFrom(String candidate, ClusterName clusterName, List<String> answers) {
        ClusterHttpClient.setEndpointOverride(candidate);

        return DestroyRequests.requireServes(clusterName)
                              .flatMap(_ -> listNodes())
                              .onFailure(cause -> answers.add(candidate + ": " + cause.message()));
    }

    @Contract
    private static void announceSiblingFallback(Result<List<String>> recorded, List<String> siblings) {
        System.out.printf("  The recorded endpoint is not used (%s). Trying %d other node address(es)"
                         + " recorded at bootstrap — any live node forwards this request to the leader.%n",
                          recorded.fold(Cause::message, _ -> "no failure"),
                          siblings.size());
    }

    @Contract
    private static void reportSiblingSucceeded(String candidate) {
        System.out.printf("  %s answered. The rest of this destroy — drain and shutdown — will use it"
                         + " instead of the recorded endpoint.%n",
                          candidate);
    }

    private static String enumerationAnnouncement(Result<String> endpoint, List<String> siblings) {
        return siblings.isEmpty()
               ? String.format("Listing cluster nodes from %s (timeout %ds per request)",
                               endpoint.or("<no endpoint resolved>"),
                               requestTimeoutSeconds())
               : String.format("Listing cluster nodes from %s (timeout %ds per request), falling back to %d other node"
                              + " address(es) recorded at bootstrap if it does not answer",
                               endpoint.or("<no endpoint resolved>"),
                               requestTimeoutSeconds(),
                               siblings.size());
    }

    private static Result<List<String>> listNodes() {
        return ClusterHttpClient.fetch(NODE_LIFECYCLE_LIST)
                                .flatMap(CliJson.mapper()::readTree)
                                .map(ClusterDestroyCommand::extractNodeIds);
    }

    @Contract
    private static void reportNodesFound(List<String> nodeIds) {
        System.out.printf("  %d node(s) reported by the cluster.%n", nodeIds.size());
    }

    /// Names the consequence, not just the error: with no node list the drain and shutdown phases have
    /// nothing to act on, so continuing would destroy the nodes WITHOUT a graceful drain.
    ///
    /// #998 — it no longer says "Proceeding to cloud resource cleanup", because that is no longer what
    /// happens: the caller refuses unless `--force-undrained` was given. A diagnostic that narrates the
    /// wrong next step is the class #994 ended.
    @Contract
    private static void warnNodeEnumerationFailed(Cause cause, Result<String> endpoint) {
        System.err.println("  WARN: could not list cluster nodes: " + cause.message());
        System.err.println("  Without a node list there is nothing to drain and nothing to shut down, so"
                          + " continuing would delete this cluster's VMs without a graceful drain.");
        endpointDiagnostic(endpoint).onPresent(hint -> System.err.println("  " + hint));
    }

    /// #998 — the OBSERVED shape of the endpoint, offered only when it is genuinely port-less. An endpoint
    /// with no explicit port sends the request to the scheme default — 443 under `https`, 80 under `http` —
    /// and an Aether management API listens on `operations.ports.management`, 8080 by default. Every entry
    /// written before the [BootstrapPhasePost#managementEndpoint] fix is port-less, so this is the line that
    /// turns a bare `ConnectException` into something an operator can act on. It reports what the endpoint
    /// IS and does not assert that the port is the cause.
    private static org.pragmatica.lang.Option<String> endpointDiagnostic(Result<String> endpoint) {
        return endpoint.option()
                       .flatMap(ClusterDestroyCommand::portlessEndpointNote);
    }

    private static org.pragmatica.lang.Option<String> portlessEndpointNote(String endpoint) {
        return Result.lift(Causes::fromThrowable,
                           () -> URI.create(endpoint).getPort())
                     .option()
                     .filter(port -> port < 0)
                     .map(_ -> "NOTE: the endpoint '" + endpoint
                              + "' carries NO explicit port, so the request"
                              + " went to this scheme's default (443 for https, 80 for http). An Aether"
                              + " management API listens on operations.ports.management, 8080 by default."
                              + " Clusters registered before the #998 fix have a port-less entry: add the port"
                              + " to ~/.aether/clusters.toml and re-run.");
    }

    static List<String> extractNodeIds(JsonNode root) {
        var result = new ArrayList<String>();

        if (!root.isArray()) {
            return List.of();
        }

        for (var node : root) {
            var nodeId = node.path("nodeId").asText("");

            if (!nodeId.isEmpty()) {
                result.add(nodeId);
            }
        }

        return List.copyOf(result);
    }

    record DrainShutdownOutcome(List<NodeResult> drains, List<NodeResult> shutdowns) {}

    /// The drain and shutdown phases as one unit: the node serving these requests is drained LAST, and a node whose
    /// departure the drain wait observed is not sent a shutdown through an endpoint that may be that halted node.
    DrainShutdownOutcome drainAndShutdown(List<String> nodeIds) {
        return drainAndShutdown(nodeIds, false);
    }

    DrainShutdownOutcome drainAndShutdown(List<String> nodeIds, boolean dockerCluster) {
        return drainAndShutdown(nodeIds, dockerCluster, DestroyRequests.currentEndpointOnly());
    }

    private static DestroyRequests destroyRequests(org.pragmatica.lang.Option<BootstrapState> state,
                                                   ClusterName clusterName) {
        var endpoint = ClusterHttpClient.resolveEndpoint();

        return DestroyRequests.destroyRequests(endpoint, siblingEndpoints(endpoint, state), clusterName);
    }

    private DrainShutdownOutcome drainAndShutdown(List<String> nodeIds,
                                                  boolean dockerCluster,
                                                  DestroyRequests requests) {
        var servingNode = servingNodeId(requests, nodeIds, dockerCluster);
        // With other addresses to move to, losing the serving node early does not fail the requests after it.
        if (!requests.hasSiblings()) {
            warnServingNodeUnidentified(nodeIds, servingNode);
        }

        var ordered = servingNodeLast(nodeIds, servingNode);
        var drainResults = drainAllNodes(requests, ordered, servingNode);

        return new DrainShutdownOutcome(drainResults,
                                        shutdownAllNodes(requests,
                                                         ordered,
                                                         departedNodes(drainResults),
                                                         heldNodes(drainResults)));
    }

    /// With several nodes and no host match, the node relaying these requests may be drained mid-list, and every later
    /// drain and shutdown then goes to a halted process while cloud cleanup still deletes the VMs. The usual cause is a
    /// transport address that differs from the management endpoint (a private IP behind a public endpoint, e.g. AWS).
    /// Never silent: say so and name the consequence.
    @Contract
    static void warnServingNodeUnidentified(List<String> nodeIds, org.pragmatica.lang.Option<String> servingNode) {
        if (nodeIds.size() > 1 && servingNode.isEmpty()) {
            System.err.println("  WARNING: the node serving this destroy's requests could not be identified (no node's"
                              + " transport host matches the management endpoint, e.g. a private transport address behind"
                              + " a public endpoint). Nodes are drained in enumerated order, so that node may be drained"
                              + " before the others: later drain and shutdown requests can then fail while cloud cleanup"
                              + " still deletes the VMs. Verify the cluster is gone, or re-run with --cluster pointing at"
                              + " an endpoint whose host matches a node's transport host.");
        }
    }

    private static java.util.Set<String> heldNodes(List<NodeResult> drainResults) {
        return drainResults.stream()
                           .filter(NodeResult::heldForQuorum)
                           .map(NodeResult::nodeId)
                           .collect(java.util.stream.Collectors.toSet());
    }

    private static java.util.Set<String> departedNodes(List<NodeResult> drainResults) {
        return drainResults.stream()
                           .filter(NodeResult::success)
                           .map(NodeResult::nodeId)
                           .collect(java.util.stream.Collectors.toSet());
    }

    /// The node the destroy's requests are being served by, if it can be told. Every drain and shutdown is
    /// relayed through the current endpoint, so draining THAT node first would send every later request to a halted
    /// process (#1868, v1872). Its host is matched against each node's cluster-transport host
    /// (`NODE_ENDPOINT_GET`); a failed lookup or a host that matches nothing yields `none()`, and the order is then
    /// left as enumerated — best effort, stated, never a guess.
    private static org.pragmatica.lang.Option<String> servingNodeId(DestroyRequests requests,
                                                                    List<String> nodeIds,
                                                                    boolean dockerCluster) {
        var endpointHost = ClusterHttpClient.resolveEndpoint()
                                            .option()
                                            .flatMap(ClusterDestroyCommand::parseEndpoint)
                                            .map(URI::getHost);

        return endpointHost.flatMap(host -> nodeIds.stream()
                                                   .filter(id -> nodeTransportHost(requests, id).map(host::equals)
                                                                                  .or(false))
                                                   .findFirst()
                                                   .map(org.pragmatica.lang.Option::some)
                                                   .orElse(org.pragmatica.lang.Option.none()))
                           .orElse(() -> dockerCluster
                                         ? servingNodeByPublishedPort(nodeIds)
                                         : org.pragmatica.lang.Option.none());
    }

    /// A docker cluster is reached through its nodes' PUBLISHED host ports (`127.0.0.1:<mapped>`, #2089), while a node's cluster-transport
    /// address is its container name, so the host match above can never identify the serving node there and the destroy drained it first:
    /// the endpoint died under the remaining drain and shutdown requests ("Connection refused" for every one). The same published-port
    /// form the bootstrap polls use identifies it: the node whose container publishes the endpoint's own port. A container is named by its
    /// node id, so `docker port <node id>` answers; any other endpoint (not loopback, or no such container) identifies nothing.
    private static org.pragmatica.lang.Option<String> servingNodeByPublishedPort(List<String> nodeIds) {
        return ClusterHttpClient.resolveEndpoint()
                                .option()
                                .flatMap(ClusterDestroyCommand::parseEndpoint)
                                .filter(uri -> isLoopback(uri.getHost()))
                                .flatMap(uri -> nodeIds.stream()
                                                       .filter(id -> DockerHostPorts.managementPort(id)
                                                                                    .map(port -> port == portOf(uri))
                                                                                    .or(false))
                                                       .findFirst()
                                                       .map(org.pragmatica.lang.Option::some)
                                                       .orElse(org.pragmatica.lang.Option.none()));
    }

    private static boolean isLoopback(String host) {
        return "127.0.0.1".equals(host) || "localhost".equals(host);
    }

    private static org.pragmatica.lang.Option<String> nodeTransportHost(DestroyRequests requests, String nodeId) {
        return requests.fetch(NODE_ENDPOINT_GET, nodeId)
                       .flatMap(CliJson.mapper()::readTree)
                       .map(node -> node.path("address")
                                        .asText(""))
                       .option()
                       .filter(address -> address.contains(":"))
                       .map(address -> address.substring(0,
                                                         address.lastIndexOf(':')));
    }

    /// The serving node goes LAST; every other node keeps its enumerated order.
    static List<String> servingNodeLast(List<String> nodeIds, org.pragmatica.lang.Option<String> servingNode) {
        var ordered = new ArrayList<String>(nodeIds);

        servingNode.onPresent(id -> {
            if (ordered.remove(id)) {
                ordered.add(id);
            }
        });

        return List.copyOf(ordered);
    }

    /// The serving node is the cluster endpoint itself, so its own address is the target's own address: the
    /// process halting is observed as that address refusing connections.
    private static boolean waitForServingNodeToHalt(String nodeId) {
        return ClusterHttpClient.resolveEndpoint()
                                .option()
                                .flatMap(ClusterDestroyCommand::parseEndpoint)
                                .map(uri -> ClusterHttpClient.awaitDrainComplete(uri.getScheme(),
                                                                                 uri.getHost(),
                                                                                 portOf(uri),
                                                                                 nodeId,
                                                                                 DRAIN_TIMEOUT_SECONDS * 1000L,
                                                                                 DRAIN_POLL_INTERVAL_MS)
                                                             .isSuccess())
                                .or(false);
    }

    private static int portOf(URI uri) {
        return uri.getPort() >= 0
               ? uri.getPort()
               : "https".equals(uri.getScheme())
                 ? 443
                 : 80;
    }

    List<NodeResult> drainAllNodes(List<String> nodeIds) {
        return drainAllNodes(DestroyRequests.currentEndpointOnly(), nodeIds, org.pragmatica.lang.Option.none());
    }

    private List<NodeResult> drainAllNodes(DestroyRequests requests,
                                           List<String> nodeIds,
                                           org.pragmatica.lang.Option<String> servingNode) {
        logPhase(DestroyPhase.DRAIN_NODES, drainAnnouncement(nodeIds.size()));
        var results = new ArrayList<NodeResult>();

        for (var nodeId : nodeIds) {
            System.out.printf("Draining node %s (waiting up to %ds for the drain to complete, polling every %dms)...%n",
                              nodeId,
                              DRAIN_TIMEOUT_SECONDS,
                              DRAIN_POLL_INTERVAL_MS);
            var result = drainSingleNode(requests, nodeId, servingNode);

            results.add(result);
        }

        return List.copyOf(results);
    }

    private static String drainAnnouncement(int nodeCount) {
        return nodeCount == 0
               ? "Nothing to drain — the node list is empty"
               : String.format("Draining %d node(s), up to %ds each (worst case %ds total)",
                               nodeCount,
                               DRAIN_TIMEOUT_SECONDS,
                               (long) nodeCount * DRAIN_TIMEOUT_SECONDS);
    }

    private NodeResult drainSingleNode(DestroyRequests requests,
                                       String nodeId,
                                       org.pragmatica.lang.Option<String> servingNode) {
        var sent = requests.post(NODE_DRAIN, nodeId);

        return sent.answer()
                   .fold(cause -> sent.mayHaveBeenAccepted()
                                  ? afterRefusedDrainRetry(requests, nodeId, servingNode, cause)
                                  : classifyRefusal(nodeId, "drain", cause),
                         _ -> awaitDeparture(requests,
                                             nodeId,
                                             servingNode,
                                             NodeResult.succeeded(nodeId)));
    }

    /// An earlier attempt may have been accepted and the retry was refused: the node's own lifecycle is read, and the
    /// refusal's wording is not. A node seen draining is waited for as drained. A node already gone says nothing about
    /// whether a drain was ever accepted, so it is reported as departed.
    private static NodeResult afterRefusedDrainRetry(DestroyRequests requests,
                                                     String nodeId,
                                                     org.pragmatica.lang.Option<String> servingNode,
                                                     Cause refusal) {
        var poll = requests.fetch(NODE_LIFECYCLE_GET, nodeId);

        if (isDraining(poll)) {
            return awaitDeparture(requests, nodeId, servingNode, NodeResult.succeeded(nodeId));
        }

        return DrainCompletion.isDeparted(poll)
               ? awaitDeparture(requests, nodeId, servingNode, NodeResult.departed(nodeId))
               : classifyRefusal(nodeId, "drain", refusal);
    }

    /// The serving node's halt is polled at its own address only while that address is still the one in use; once the
    /// destroy has moved to another node, its departure is read through the cluster like any other node's.
    private static NodeResult awaitDeparture(DestroyRequests requests,
                                             String nodeId,
                                             org.pragmatica.lang.Option<String> servingNode,
                                             NodeResult onDeparture) {
        var success = servingNode.filter(nodeId::equals).isPresent() && requests.onFirstEndpoint()
                      ? waitForServingNodeToHalt(nodeId)
                      : waitForDrainComplete(requests, nodeId);

        if (success) {
            System.out.printf("  Node %s %s.%n",
                              nodeId,
                              onDeparture.drainUnconfirmed()
                              ? "departed"
                              : "drained");

            return onDeparture;
        }

        System.err.printf("  Node %s did not finish draining in time.%n", nodeId);

        return NodeResult.failed(nodeId,
                                 "timed out after " + DRAIN_TIMEOUT_SECONDS + "s waiting for the drain to complete");
    }

    private static boolean isDraining(Result<String> poll) {
        return poll.flatMap(CliJson.mapper()::readTree)
                   .map(node -> node.path("state")
                                    .asText(""))
                   .fold(_ -> false, DRAINING_STATES::contains);
    }

    /// The reason the summary warning carries per node (#587 review NIT-2): a refusal keeps its HTTP
    /// status (a 409 is the cluster's disruption budget or a non-READY node, a 401/403 the credential),
    /// anything else its cause text — the transcript above has the full body, the one-line summary
    /// has enough to tell "refused" from "unreachable".
    /// The disruption budget's refusal is an HTTP 409 whose problem document carries [DisruptionBudgetRefusal#PROBLEM_TYPE].
    /// Its wording is not read (#1032); any other 409, any 5xx, a timeout or an unreachable node is a failure.
    static boolean isDisruptionBudgetRefusal(Cause cause) {
        return cause instanceof ClusterHttpClient.HttpError.ApiError apiError
               && apiError.statusCode() == 409
               && DisruptionBudgetRefusal.PROBLEM_TYPE.equals(problemType(apiError.body()));
    }

    private static String problemType(String body) {
        return CliJson.mapper()
                      .readTree(body)
                      .map(problem -> problem.path("type")
                                             .asText(""))
                      .or("");
    }

    /// The typed refusal of a drain or a shutdown of the current leader: HTTP 409 whose problem body carries the wording
    /// the server builds from [LeaderRefusal]. The API has no stop-without-drain for the leader, so a destroy cannot drain
    /// it; like a node held for quorum, it is left to the instance deletion that follows.
    private static final String LEADER_HELD_REASON = "held: current leader or request-handling node (not drained through the API)";

    static boolean isLeaderRefusal(Cause cause) {
        return cause instanceof ClusterHttpClient.HttpError.ApiError apiError
               && apiError.statusCode() == 409
               && LeaderRefusal.isLeaderRefusal(apiError.body());
    }

    private static NodeResult classifyRefusal(String nodeId, String operation, Cause cause) {
        if (isLeaderRefusal(cause)) {
            System.out.printf("  Node %s is the current leader or the node handling the request: the %s was refused, such a node is not drained or shut down through the API."
                             + " It is not shut down by this command; its instance is deleted below.%n",
                              nodeId,
                              operation);

            return NodeResult.held(nodeId, LEADER_HELD_REASON);
        }

        if (isDisruptionBudgetRefusal(cause)) {
            System.out.printf("  Node %s held for quorum: the %s was refused by the disruption budget, which a destroy can never satisfy for a majority of the cores."
                             + " It is not shut down; its VM is deleted below.%n",
                              nodeId,
                              operation);

            return NodeResult.held(nodeId, "held for quorum (disruption budget)");
        }

        System.err.printf("  Failed to %s %s: %s%n", operation, nodeId, cause.message());

        return NodeResult.failed(nodeId, refusalReason(cause));
    }

    private static String refusalReason(Cause cause) {
        return cause instanceof ClusterHttpClient.HttpError.ApiError apiError
               ? "refused with HTTP " + apiError.statusCode()
               : "error: " + cause.message();
    }

    /// Polls through the cluster endpoint, a member OTHER than the target (the serving node is drained last), so
    /// the lifecycle GET's 404 — membership's committed departure — is the completion signal; see
    /// [DrainCompletion#isDeparted].
    private static boolean waitForDrainComplete(DestroyRequests requests, String nodeId) {
        var deadline = System.currentTimeMillis() + (long) DRAIN_TIMEOUT_SECONDS * 1000;

        while (System.currentTimeMillis() < deadline) {
            if (DrainCompletion.isDeparted(requests.fetch(NODE_LIFECYCLE_GET, nodeId))) {
                return true;
            }

            sleepQuietly();
        }

        return false;
    }

    List<NodeResult> shutdownAllNodes(List<String> nodeIds) {
        return shutdownAllNodes(DestroyRequests.currentEndpointOnly(), nodeIds, java.util.Set.of(), java.util.Set.of());
    }

    /// A node whose departure the drain wait observed has halted: there is nothing left to shut down, and the
    /// request would go to an endpoint that may itself be that halted node.
    private List<NodeResult> shutdownAllNodes(DestroyRequests requests,
                                              List<String> nodeIds,
                                              java.util.Set<String> alreadyDeparted,
                                              java.util.Set<String> held) {
        logPhase(DestroyPhase.SHUTDOWN_NODES,
                 nodeIds.isEmpty()
                 ? "Nothing to shut down — the node list is empty"
                 : String.format("Shutting down %d node(s)", nodeIds.size()));
        var results = new ArrayList<NodeResult>();

        for (var nodeId : nodeIds) {
            if (alreadyDeparted.contains(nodeId)) {
                System.out.printf("Node %s already departed; nothing to shut down.%n", nodeId);
                results.add(NodeResult.succeeded(nodeId));
                continue;
            }

            if (held.contains(nodeId)) {
                System.out.printf("Node %s is held (not drained: quorum budget or current leader); not shut down, its VM is deleted below.%n",
                                  nodeId);
                results.add(NodeResult.held(nodeId, "held for quorum (disruption budget)"));
                continue;
            }

            System.out.printf("Shutting down node %s...%n", nodeId);
            results.add(shutdownSingleNode(requests, nodeId));
        }

        return List.copyOf(results);
    }

    private static NodeResult shutdownSingleNode(DestroyRequests requests, String nodeId) {
        var sent = requests.post(NODE_SHUTDOWN, nodeId);

        return sent.answer()
                   .fold(cause -> sent.mayHaveBeenAccepted()
                                  ? afterRefusedShutdownRetry(requests, nodeId, cause)
                                  : classifyRefusal(nodeId, "shutdown", cause),
                         _ -> NodeResult.succeeded(nodeId));
    }

    /// A node that has gone needs no shutdown. A node still draining proves nothing about this one: an earlier drain
    /// leaves the same state, so the shutdown is reported unconfirmed.
    private static NodeResult afterRefusedShutdownRetry(DestroyRequests requests, String nodeId, Cause refusal) {
        var poll = requests.fetch(NODE_LIFECYCLE_GET, nodeId);

        if (DrainCompletion.isDeparted(poll)) {
            return NodeResult.succeeded(nodeId);
        }

        if (isDraining(poll)) {
            System.err.printf("  Node %s: shutdown unconfirmed. An attempt got no answer and the retry was refused.%n",
                              nodeId);

            return NodeResult.failed(nodeId,
                                     "shutdown unconfirmed: the node is draining, as an earlier drain also leaves it");
        }

        return classifyRefusal(nodeId, "shutdown", refusal);
    }

    private static Result<ClusterRegistry> removeRegistryEntry(ClusterRegistry registry, ClusterName name) {
        if (!registryContains(registry, name.value())) {
            return Result.success(registry);
        }

        return registry.remove(name.value())
                       .flatMap(updated -> updated.save()
                                                  .map(_ -> updated));
    }

    private static boolean registryContains(ClusterRegistry registry, String name) {
        return registry.entries()
                       .stream()
                       .anyMatch(e -> e.name()
                                       .equals(name));
    }

    private static int printSummary(ClusterName clusterName,
                                    List<String> nodeIds,
                                    List<NodeResult> drainResults,
                                    List<NodeResult> shutdownResults,
                                    boolean cleanupSucceeded,
                                    boolean registryEntryRemoved,
                                    boolean undrainedAccepted,
                                    Accounting accounting) {
        System.out.println();
        System.out.printf("Cluster '%s' destruction summary:%n", clusterName);
        System.out.printf("  Nodes processed: %d%n", nodeIds.size());
        System.out.printf("  Drains succeeded: %d/%d%s%n",
                          countDrained(drainResults),
                          drainResults.size(),
                          skippedNote(nodeIds));
        System.out.printf("  Shutdowns succeeded: %d/%d%s%n",
                          countSuccesses(shutdownResults),
                          shutdownResults.size(),
                          skippedNote(nodeIds));
        System.out.printf("  Outcome: drained %d%s, held for quorum %d%s, failed %d%s%s%n",
                          countDrained(drainResults),
                          departedSuffix(drainResults),
                          heldNames(drainResults).size(),
                          heldSuffix(heldNames(drainResults)),
                          failureCount(drainResults),
                          leaderHeldTail(drainResults),
                          accounting.summaryTail(nodeIds.size()));
        System.out.printf("  Cloud resource cleanup: %s%n",
                          cleanupSucceeded
                          ? "ok"
                          : "not completed");
        System.out.printf("  Registry entry: %s%n",
                          registryEntryRemoved
                          ? "removed"
                          : keptEntryNote(clusterName));
        if (!cleanupSucceeded) {
            System.err.println("Warning: cloud resource cleanup was not completed; orphan resources may remain. "
                              + "Run 'tools/cloud-reaper.sh --cluster " + clusterName
                              + " --destroy' to clean up.");

            return ExitCode.CLEANUP_FAILED;
        }

        if (undrainedAccepted) {
            reportNotDrained(drainResults, shutdownResults);
        } else {
            warnIncomplete("drain", drainResults);
            warnIncomplete("shutdown", shutdownResults);
        }

        System.out.printf("Cluster '%s' destroyed successfully.%n", clusterName);

        return ExitCode.SUCCESS;
    }

    /// `--force-undrained` proceeded (#2089): say which nodes were NOT drained or shut down, because the VMs were deleted regardless and
    /// the operator asked for exactly that, but the transcript must still say what it cost.
    private static void reportNotDrained(List<NodeResult> drainResults, List<NodeResult> shutdownResults) {
        var summary = failureSummary(drainResults, shutdownResults);

        if (!summary.isEmpty()) {
            System.err.printf("--force-undrained: proceeded over failed operations. NOT DRAINED / NOT SHUT DOWN: %s the VMs were deleted anyway.%n",
                              summary);
        }
    }

    /// #587 — the exit code is a retry signal and must agree with the registry: non-zero means the
    /// entry was KEPT and a re-run has work to do (#521). Cleanup is complete and the entry is gone by
    /// the time this runs, so drain/shutdown failures are reported by name and do not change the exit
    /// code — a script that retried on it would be retrying a cluster that no longer exists.
    private static void warnIncomplete(String operation, List<NodeResult> results) {
        var failed = results.stream()
                            .filter(NodeResult::failure)
                            .map(result -> result.nodeId() + ": " + result.reason())
                            .toList();

        if (failed.isEmpty()) {
            return;
        }

        System.err.printf("Warning: %d of %d %s operations failed (%s) before the VMs were deleted;"
                         + " cloud cleanup is complete and nothing is left to retry.%n",
                          failed.size(),
                          results.size(),
                          operation,
                          String.join("; ", failed));
    }

    /// #1023 — `Drains succeeded: 0/0` was the ENTIRE observable outcome of a destroy that drained nothing,
    /// and a ratio whose denominator is zero reads like a pass. It is a SKIP. The number is unchanged and
    /// still honest; what was missing is which of the two it describes, so the summary now says so rather
    /// than leaving the reader to notice that `0/0` is not `3/3`.
    private static String skippedNote(List<String> nodeIds) {
        return nodeIds.isEmpty()
               ? "  (SKIPPED — no nodes were enumerated, so nothing was drained or shut down)"
               : "";
    }

    /// Every node the bootstrap ledger recorded is accounted for (#2089): the lifecycle list is the leader's view of its peers and can omit a
    /// node (run8 listed 2 of 3), and a node it omits is deleted with the VMs without ever being drained. Those nodes are named, never omitted.
    /// `ledgerNodes` is 0 when the ledger records none (nothing to reconcile); `unlisted` holds the names that could be recovered.
    record Accounting(int ledgerNodes, int unlistedCount, List<String> unlisted, List<String> ledgerLabels) {
        static final Accounting NONE = new Accounting(0, 0, List.of(), List.of());

        String summaryTail(int listed) {
            if (ledgerNodes == 0) {
                return "";
            }

            return String.format(", not listed by the cluster %d; accounted %d of %d recorded in the bootstrap ledger%s",
                                 unlistedCount,
                                 listed + unlistedCount,
                                 ledgerNodes,
                                 listed > ledgerNodes
                                 ? " (the cluster listed " + (listed - ledgerNodes) + " node(s) beyond the ledger)"
                                 : "");
        }
    }

    static Accounting reconcile(List<String> listedIds, org.pragmatica.lang.Option<BootstrapState> state) {
        return state.map(value -> reconcile(listedIds, value))
                    .or(Accounting.NONE);
    }

    private static Accounting reconcile(List<String> listedIds, BootstrapState state) {
        var vms = state.createdResources()
                       .stream()
                       .filter(CreatedResource.ProvisionedVm.class::isInstance)
                       .map(CreatedResource.ProvisionedVm.class::cast)
                       .toList();
        var ledgerNodes = state.provisionedNodeIds().isEmpty()
                          ? vms.size()
                          : state.provisionedNodeIds().size();
        var unlistedCount = Math.max(0, ledgerNodes - listedIds.size());
        var named = vms.stream()
                       .filter(vm -> "docker".equals(vm.provider()))
                       .flatMap(vm -> DockerHostPorts.containerName(vm.resourceId()).fold(_ -> java.util.stream.Stream.<String> empty(),
                                                                                          java.util.stream.Stream::of))
                       .filter(name -> !listedIds.contains(name))
                       .toList();

        return new Accounting(ledgerNodes,
                              unlistedCount,
                              named.size() == unlistedCount
                              ? named
                              : List.of(),
                              state.provisionedNodeIds());
    }

    @Contract
    private static void reportUnlisted(Accounting accounting) {
        if (accounting.unlistedCount() == 0) {
            return;
        }

        if (!accounting.unlisted().isEmpty()) {
            accounting.unlisted()
                      .forEach(name -> System.out.printf("  Not listed by the cluster: %s — removed without drain.%n",
                                                         name));

            return;
        }

        System.out.printf("  %d node(s) recorded in the bootstrap ledger were not listed by the cluster — removed without drain (names not recoverable;"
                         + " the ledger records %s).%n",
                          accounting.unlistedCount(),
                          String.join(", ", accounting.ledgerLabels()));
    }

    private static List<String> heldNames(List<NodeResult> results) {
        return results.stream()
                      .filter(NodeResult::heldForQuorum)
                      .filter(r -> !isLeaderHold(r))
                      .map(NodeResult::nodeId)
                      .toList();
    }

    private static boolean isLeaderHold(NodeResult result) {
        return result.heldForQuorum() && LEADER_HELD_REASON.equals(result.reason());
    }

    /// The leader is held for a different reason than quorum, so the summary names it apart: `, leader held (<id>)`.
    private static String leaderHeldTail(List<NodeResult> results) {
        var leaders = results.stream().filter(ClusterDestroyCommand::isLeaderHold).map(NodeResult::nodeId).toList();

        return leaders.isEmpty()
               ? ""
               : ", leader held (" + String.join(", ", leaders) + ")";
    }

    private static String heldSuffix(List<String> held) {
        return held.isEmpty()
               ? ""
               : " (" + String.join(", ", held) + ")";
    }

    private static long failureCount(List<NodeResult> results) {
        return results.stream()
                      .filter(NodeResult::failure)
                      .count();
    }

    private static long countSuccesses(List<NodeResult> results) {
        return results.stream()
                      .filter(NodeResult::success)
                      .count();
    }

    private static long countDrained(List<NodeResult> drainResults) {
        return countSuccesses(drainResults) - countDeparted(drainResults);
    }

    private static long countDeparted(List<NodeResult> drainResults) {
        return drainResults.stream()
                           .filter(NodeResult::drainUnconfirmed)
                           .count();
    }

    private static String departedSuffix(List<NodeResult> drainResults) {
        var departed = countDeparted(drainResults);

        return departed == 0
               ? ""
               : ", departed " + departed + " (drain not confirmed)";
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void sleepQuietly() {
        try {
            Thread.sleep(DRAIN_POLL_INTERVAL_MS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static int onFailure(Cause cause) {
        System.err.println("Error: " + cause.message());

        return ExitCode.ERROR;
    }

    /// `reason` is empty for a success and names why otherwise (refused with a status, timed out,
    /// error) — it travels into the summary warning so the one-line outcome says more than a count.
    record NodeResult(String nodeId, boolean success, String reason, boolean heldForQuorum, boolean drainUnconfirmed) {
        NodeResult(String nodeId, boolean success) {
            this(nodeId, success, "", false, false);
        }

        NodeResult(String nodeId, boolean success, String reason) {
            this(nodeId, success, reason, false, false);
        }

        static NodeResult succeeded(String nodeId) {
            return new NodeResult(nodeId, true, "", false, false);
        }

        /// The node has gone and no shutdown is owed, but no drain of it is known to have been accepted.
        static NodeResult departed(String nodeId) {
            return new NodeResult(nodeId, true, "", false, true);
        }

        static NodeResult failed(String nodeId, String reason) {
            return new NodeResult(nodeId, false, reason, false, false);
        }

        /// Refused by the cluster's disruption budget: a destroy can never drain a majority of the cores, so this is EXPECTED, not a failure.
        /// The node is not shut down; the VM deletion that follows removes it.
        static NodeResult held(String nodeId, String reason) {
            return new NodeResult(nodeId, false, reason, true, false);
        }

        boolean failure() {
            return ! success && !heldForQuorum;
        }
    }

    /// #998 — destroy's own refusals, as causes rather than as printed text, so the enumeration gate can
    /// FAIL for a reason instead of producing an empty list that looks like a healthy empty cluster.
    sealed interface DestroyError extends Cause {
        /// No address passed [DestroyRequests#requireServes] and listed the nodes. `answers` holds one `address: what it
        /// answered` entry per address tried.
        record NoAddressOfCluster(ClusterName clusterName, List<String> answers) implements DestroyError {
            static NoAddressOfCluster noAddressOfCluster(ClusterName clusterName, List<String> answers) {
                return new NoAddressOfCluster(clusterName, List.copyOf(answers));
            }

            @Override
            public String message() {
                return "no address answered as a node of cluster '" + clusterName.value()
                     + "' and listed its nodes. " + String.join("; ", answers);
            }
        }

        enum General implements DestroyError {
            NO_TARGET_ENDPOINT("no endpoint is recorded for this cluster, so its nodes cannot be enumerated."
                              + " The active cluster's endpoint is deliberately NOT used as a fallback:"
                              + " draining and shutting down a different cluster's nodes is worse than not"
                              + " draining this one's");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }
    }
}
