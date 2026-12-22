// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigDiff;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.config.cluster.DiffAction;
import org.pragmatica.aether.config.cluster.DiffPlan;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn4;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.aether.cli.cluster.ApplyResult.applyResult;
import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_CONFIG_GET;
import static org.pragmatica.lang.Result.success;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02", "JBCT-EX-01"})
public final class ApplyOrchestrator {
    private ApplyOrchestrator() {}

    /// `desiredText` is the committed config text, the exact string the commit request carries: the ledger's identity is its
    /// [ConfigDigest] (R-APPLY).
    public static Result<ApplyResult> apply(ClusterBootstrapConfig desired,
                                            String desiredText,
                                            ClusterBootstrapConfig currentStored,
                                            boolean skipConfirmation) {
        return checkClusterHealth(currentStored).flatMap(_ -> computeValidPlan(desired, currentStored))
                                 .flatMap(plan -> presentPlanAndConfirm(plan, currentStored, desired, skipConfirmation))
                                 .flatMap(plan -> executeWithState(plan, currentStored, desired, desiredText));
    }

    public static Result<ApplyResult> apply(ClusterBootstrapConfig desired,
                                            String desiredText,
                                            ClusterBootstrapConfig currentStored) {
        return apply(desired, desiredText, currentStored, true);
    }

    public static Result<String> dryRun(ClusterBootstrapConfig desired, ClusterBootstrapConfig currentStored) {
        return computeValidPlan(desired, currentStored).map(plan -> ClusterBootstrapConfigDiff.formatPlan(plan,
                                                                                                          currentStored,
                                                                                                          desired));
    }

    /// Continues a halted apply from its ledger (spec 4.3): the cluster's commit state decides whether `--resume` may run,
    /// every INTENDED row is looked up at its provider (adopted when found, created never twice), DONE actions are skipped,
    /// a partly done action creates only the remainder, and the apply-label audit runs before the ledger is closed.
    /// `desiredText` is the text `--resume` read: its [ConfigDigest] must equal the ledger's (R-APPLY).
    public static Result<ApplyResult> resume(ClusterBootstrapConfig desired,
                                             String desiredText,
                                             ClusterBootstrapConfig currentStored) {
        return resume(desired,
                      desiredText,
                      currentStored,
                      productionComputes(desired.cluster().name()),
                      WaveExecutor::execute,
                      ApplyOrchestrator::clusterView);
    }

    static Result<ApplyResult> resume(ClusterBootstrapConfig desired,
                                      String desiredText,
                                      ClusterBootstrapConfig currentStored,
                                      Function<String, Result<ComputeProvider>> computeFor,
                                      Fn4<Result<ApplyResult>, DiffPlan, ClusterBootstrapConfig, ClusterBootstrapConfig, ApplyRecorder> executor,
                                      Supplier<Result<Option<ApplyCommitRecovery.ClusterConfigView>>> view) {
        var clusterName = desired.cluster().name();

        return loadRequiredState(clusterName).flatMap(state -> validateResumeState(state, desiredText))
                                .flatMap(state -> gate(state, ApplyCommitRecovery.Verb.RESUME, view))
                                .flatMap(state -> continueApply(state, desired, currentStored, computeFor, executor));
    }

    private static Result<ApplyResult> continueApply(ApplyState state,
                                                     ClusterBootstrapConfig desired,
                                                     ClusterBootstrapConfig currentStored,
                                                     Function<String, Result<ComputeProvider>> computeFor,
                                                     Fn4<Result<ApplyResult>, DiffPlan, ClusterBootstrapConfig, ClusterBootstrapConfig, ApplyRecorder> executor) {
        var clusterName = desired.cluster().name();
        var recorder = ApplyRecorder.applyRecorder(state);

        if (state.phase() == ApplyPhase.COMMITTED) {
            return ApplyState.delete(clusterName).map(_ -> applyResult(DiffPlan.diffPlan(List.of(),
                                                                                         List.of(),
                                                                                         List.of(),
                                                                                         List.of()),
                                                                       0,
                                                                       0,
                                                                       0));
        }

        return ApplyReconciler.reconcileIntents(recorder, computeFor)
                              .flatMap(_ -> computeValidPlan(desired, currentStored))
                              .flatMap(plan -> executor.apply(plan, currentStored, desired, recorder))
                              .flatMap(result -> ApplyReconciler.audit(recorder, clusterName, computeFor).map(audit -> reported(audit,
                                                                                                                                result)))
                              .onSuccess(_ -> clearFinishedState(clusterName));
    }

    private static ApplyResult reported(ApplyReconciler.AuditReport audit, ApplyResult result) {
        reportAudit(audit);

        return result;
    }

    @Contract
    private static void reportAudit(ApplyReconciler.AuditReport audit) {
        audit.adopted()
             .forEach(item -> System.out.println("Adopted a VM found under the apply label that the ledger did not list: " + item));
        audit.gone().forEach(item -> System.out.println("Recorded as gone (no longer at the provider): " + item));
        audit.relabelled()
             .forEach(item -> System.out.println("WARNING: exists at the provider but no longer carries the apply label (relabelled or foreign), left in the ledger: " + item));
    }

    /// `--rollback`: terminates what the ledger recorded (spec 4.5). The ledger is kept, and the result is a failure, when
    /// any VM is still standing.
    public static Result<ApplyRollback.Report> rollback(ClusterName cluster) {
        return ClusterHttpClient.requireUsableApiKey().flatMap(_ -> rollback(cluster,
                                                                             productionComputes(cluster),
                                                                             ApplyDrain::drainThroughTheCluster,
                                                                             ApplyOrchestrator::clusterView,
                                                                             System.out::println));
    }

    static Result<ApplyRollback.Report> rollback(ClusterName cluster,
                                                 Function<String, Result<ComputeProvider>> computeFor,
                                                 ApplyRollback.Drain drain,
                                                 Supplier<Result<Option<ApplyCommitRecovery.ClusterConfigView>>> view,
                                                 Consumer<String> out) {
        return ApplyState.read(cluster)
                         .mapError(cause -> unreadableState(cluster, cause))
                         .flatMap(state -> state.toResult(new ApplyAborted("No apply state found for cluster '" + cluster
                                                                          + "'. Nothing to roll back.")))
                         .flatMap(state -> gate(state, ApplyCommitRecovery.Verb.ROLLBACK, view))
                         .flatMap(state -> ApplyRollback.orIncomplete(ApplyRollback.rollback(ApplyRecorder.applyRecorder(state),
                                                                                             cluster,
                                                                                             computeFor,
                                                                                             drain,
                                                                                             out)))
                         .flatMap(report -> ApplyState.delete(cluster).map(_ -> report));
    }

    /// Which verb the ledger allows (4.6). A phase the decision moves the ledger to (COMMITTED, ABORTED) is written BEFORE
    /// anything runs or is refused, so the next call starts from the proven state.
    private static Result<ApplyState> gate(ApplyState state,
                                           ApplyCommitRecovery.Verb verb,
                                           Supplier<Result<Option<ApplyCommitRecovery.ClusterConfigView>>> view) {
        // The cluster is consulted only when the ledger is COMMITTING; a view that cannot be built refuses before any verb runs.
        return (state.phase() == ApplyPhase.COMMITTING
                ? view.get()
                : success(Option.<ApplyCommitRecovery.ClusterConfigView> none())).flatMap(seen -> gateOn(state,
                                                                                                         verb,
                                                                                                         ApplyCommitRecovery.decide(state,
                                                                                                                                    seen)));
    }

    private static Result<ApplyState> gateOn(ApplyState state,
                                             ApplyCommitRecovery.Verb verb,
                                             ApplyCommitRecovery.Decision decision) {
        var moved = decision.phase() == state.phase()
                    ? success(state)
                    : ApplyState.save(state.withPhase(decision.phase())).map(_ -> state.withPhase(decision.phase()));

        return moved.flatMap(current -> decision.allows(verb)
                                        ? success(current)
                                        : new ApplyAborted("Refused: " + decision.explanation()).result());
    }

    /// The providers the apply's own lookups, audit and rollback use (credentials from the environment): package-visible so the
    /// paid run builds its lookup provider through this very function.
    static Function<String, Result<ComputeProvider>> productionComputes(ClusterName cluster) {
        return provider -> "docker".equals(provider)
                           ? ProviderResolver.resolveDockerComputeWithoutBackup(cluster)
                           : ProviderResolver.resolveCloudComputeForCleanup(provider);
    }

    /// What the cluster holds: empty when it cannot be reached (retry later), a typed failure when its answer cannot be read.
    /// R-APPLY: the identity is the [ConfigDigest] of the exact `tomlContent` string the cluster returns, the string the commit
    /// request carried, so no parse and no reference resolution: a landed commit whose config holds a `${env:...}` reference is
    /// recognised as landed whatever the recovering host's environment holds.
    static Result<Option<ApplyCommitRecovery.ClusterConfigView>> clusterView() {
        return ClusterHttpClient.fetch(CLUSTER_CONFIG_GET).fold(_ -> success(Option.none()), ApplyOrchestrator::viewOf);
    }

    private static Result<Option<ApplyCommitRecovery.ClusterConfigView>> viewOf(String body) {
        return JsonMapper.defaultJsonMapper()
                         .readTree(body)
                         .map(node -> new ApplyCommitRecovery.ClusterConfigView(ConfigDigest.configDigest(node.path("tomlContent")
                                                                                                              .asText("")),
                                                                                node.path("configVersion").asLong(0)))
                         .map(Option::some)
                         .mapError(cause -> ApplyAborted.framing(cause,
                                                                 text -> "Refused: cannot determine the commit state, the cluster's stored config cannot be compared with this apply's: " + text
                                                                        + ". Nothing was changed."));
    }

    /// Absent state is "nothing to resume"; a state that is present but refused (see
    /// [ApplyState#read]) fails naming the refusal, so the operator is told why rather than that
    /// there was nothing.
    private static Result<ApplyState> loadRequiredState(ClusterName clusterName) {
        return ApplyState.read(clusterName)
                         .mapError(cause -> unreadableState(clusterName, cause))
                         .flatMap(state -> state.toResult(new ApplyAborted("No apply state found for cluster '" + clusterName
                                                                          + "'. Nothing to resume.")));
    }

    private static Cause unreadableState(ClusterName clusterName, Cause cause) {
        return ApplyAborted.framing(cause,
                                    text -> "The apply state for cluster '" + clusterName + "' is unreadable: " + text);
    }

    private static Result<DiffPlan> computeValidPlan(ClusterBootstrapConfig desired,
                                                     ClusterBootstrapConfig currentStored) {
        return rejectImmutableChanges(ClusterBootstrapConfigDiff.diff(currentStored, desired));
    }

    private static Result<DiffPlan> rejectImmutableChanges(DiffPlan plan) {
        return plan.hasImmutableChanges()
               ? new ClusterConfigError.ImmutableFieldChange(immutableFieldName(plan.immutable().getFirst())).result()
               : success(plan);
    }

    // #578 review Issue 2: field() names the config key, description() is a full sentence —
    // description() here made the message read "Field 'cluster.name is immutable and cannot be
    // changed' is immutable after bootstrap." See ClusterConfigRoutes.buildImmutableChangeError
    // for the matching fix on the route side.
    private static String immutableFieldName(DiffAction action) {
        return action instanceof DiffAction.ImmutableFieldChange(var field)
               ? field
               : action.description();
    }

    private static Result<Unit> checkClusterHealth(ClusterBootstrapConfig stored) {
        var addresses = collectKnownAddresses(stored);

        if (addresses.isEmpty()) {
            return Result.unitResult();
        }

        var address = addresses.getFirst();
        var managementPort = stored.operations().ports().management();

        ClusterHttpClient.checkClusterHealth(address, managementPort).onFailure(cause -> warnHealthCheckFailed(cause));

        return Result.unitResult();
    }

    private static List<String> collectKnownAddresses(ClusterBootstrapConfig stored) {
        return stored.sources()
                     .values()
                     .stream()
                     .flatMap(s -> s.roles()
                                    .values()
                                    .stream())
                     .flatMap(r -> r.hosts()
                                    .stream()
                                    .flatMap(List::stream))
                     .toList();
    }

    @Contract
    private static void warnHealthCheckFailed(Cause cause) {
        System.err.println("Warning: could not verify cluster health: " + cause.message()
                          + ". Run 'aether cluster status' for details.");
    }

    private static Result<DiffPlan> presentPlanAndConfirm(DiffPlan plan,
                                                          ClusterBootstrapConfig stored,
                                                          ClusterBootstrapConfig desired,
                                                          boolean skipConfirmation) {
        if (plan.isEmpty()) {
            return success(plan);
        }

        var planText = ClusterBootstrapConfigDiff.formatPlan(plan, stored, desired);

        printPlan(planText);
        if (skipConfirmation) {
            return success(plan);
        }

        return readConfirmation()
               ? success(plan)
               : new ApplyAborted("Apply cancelled by user.").result();
    }

    @Contract
    private static void printPlan(String planText) {
        System.out.println();
        System.out.println("Apply plan:");
        System.out.println(planText);
        System.out.println();
    }

    private static boolean readConfirmation() {
        return new org.pragmatica.aether.cli.Prompt().confirm("Apply these changes?", false);
    }

    private static Result<ApplyResult> executeWithState(DiffPlan plan,
                                                        ClusterBootstrapConfig stored,
                                                        ClusterBootstrapConfig desired,
                                                        String desiredText) {
        return plan.isEmpty()
               ? success(applyResult(plan, 0, 0, 0))
               : executeAndPersist(plan, stored, desired, desiredText, WaveExecutor::execute);
    }

    /// A fresh apply replaces a halted apply's state, but only one it could READ: an unreadable file may
    /// hold a newer CLI's handles on resources, and overwriting it would erase them, so the apply is
    /// refused before the file is touched or anything is executed.
    static Result<ApplyResult> executeAndPersist(DiffPlan plan,
                                                 ClusterBootstrapConfig stored,
                                                 ClusterBootstrapConfig desired,
                                                 String desiredText,
                                                 Fn4<Result<ApplyResult>, DiffPlan, ClusterBootstrapConfig, ClusterBootstrapConfig, ApplyRecorder> executor) {
        var clusterName = desired.cluster().name();

        return ApplyState.read(clusterName)
                         .mapError(cause -> unreadableState(clusterName, cause))
                         .flatMap(_ -> persistInitialAndExecute(plan, stored, desired, desiredText, executor));
    }

    /// The ledger is written BEFORE the executor runs and a failed write stops the apply: VMs created with no
    /// ledger behind them cannot be resumed, rolled back or even named. A failed executor leaves the state in
    /// place (phase RUNNING) for `--resume`/`--rollback`.
    private static Result<ApplyResult> persistInitialAndExecute(DiffPlan plan,
                                                                ClusterBootstrapConfig stored,
                                                                ClusterBootstrapConfig desired,
                                                                String desiredText,
                                                                Fn4<Result<ApplyResult>, DiffPlan, ClusterBootstrapConfig, ClusterBootstrapConfig, ApplyRecorder> executor) {
        var clusterName = desired.cluster().name();
        var started = startedState(plan, desired, desiredText);
        // Plan time: a cluster name whose minted node ids cannot be provider labels refuses the whole apply before the ledger exists.
        return ApplyLabels.requireMintable(desired,
                                           started.applyId())
                          .flatMap(_ -> ApplyState.save(started))
                          .flatMap(_ -> executor.apply(plan,
                                                       stored,
                                                       desired,
                                                       ApplyRecorder.applyRecorder(started)))
                          .onSuccess(_ -> clearFinishedState(clusterName));
    }

    // R-APPLY: the ledger digest is computed from the same `String` that is put in the commit request body.
    private static ApplyState startedState(DiffPlan plan, ClusterBootstrapConfig desired, String desiredText) {
        return ApplyState.startedApply(desired.cluster().name(),
                                       ConfigDigest.configDigest(desiredText),
                                       0L,
                                       Instant.now().toString(),
                                       ApplyAction.fromPlan(plan));
    }

    // FER: the apply already succeeded, so a state file that cannot be removed is reported, not failed. Guarantee
    // earned: the exit status tells the truth about the VMs. Mechanism: the leftover file is readable, and the
    // next apply replaces it (executeAndPersist refuses only an UNREADABLE one).
    @Contract
    private static void clearFinishedState(ClusterName clusterName) {
        ApplyState.delete(clusterName).onFailure(cause -> System.err.println("Warning: the apply succeeded but its state file could not be removed: " + cause.message()));
    }

    /// R-TAG: a ledger under another identity format is refused before the compare.
    private static Result<ApplyState> validateResumeState(ApplyState state, String desiredText) {
        return ConfigDigest.foreignLedgerRefusal(state.configHash())
                           .map(refusal -> new ApplyAborted(refusal).<ApplyState> result())
                           .or(() -> validateSameDigest(state, desiredText));
    }

    private static Result<ApplyState> validateSameDigest(ApplyState state, String desiredText) {
        var currentHash = ConfigDigest.configDigest(desiredText);

        if (!currentHash.equals(state.configHash())) {
            return new ApplyAborted("Config has changed since last apply (hash mismatch). Use fresh apply or restore the original config.").result();
        }

        return success(state);
    }

    /// `clientDetail` is the client-safe text of `detail` (#2108): a detail framed around another cause is built with
    /// [#framing], which derives it from that cause's `clientMessage()`, never its `message()`.
    public record ApplyAborted(String detail, String clientDetail) implements Cause {
        public ApplyAborted(String detail) {
            this(detail, detail);
        }

        public static ApplyAborted framing(Cause cause, Fn1<String, String> frame) {
            return new ApplyAborted(frame.apply(cause.message()),
                                    frame.apply(cause.clientMessage()));
        }

        @Override
        public String message() {
            return detail;
        }

        @Override
        public String clientMessage() {
            return clientDetail;
        }
    }
}
