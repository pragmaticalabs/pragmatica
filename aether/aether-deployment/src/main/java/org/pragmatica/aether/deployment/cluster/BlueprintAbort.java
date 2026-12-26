// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.deployment.cluster.fsm2.Outcomes;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.CommittedReads;
import org.pragmatica.aether.slice.kvstore.OpenApply;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.TargetWrite;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.deployment.cluster.AbortResult.Aborted.aborted;
import static org.pragmatica.aether.deployment.cluster.AbortResult.AlreadyAborted.alreadyAborted;
import static org.pragmatica.aether.deployment.cluster.AbortResult.NothingOpen.nothingOpen;
import static org.pragmatica.aether.deployment.cluster.AbortResult.Pending.pending;
import static org.pragmatica.aether.deployment.cluster.AbortResult.StaleAttempt.staleAttempt;
import static org.pragmatica.aether.deployment.cluster.AbortResult.UnknownBlueprint.unknownBlueprint;
import static org.pragmatica.aether.slice.kvstore.CommittedReads.committedReads;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.promise;


/// #4534: the operator's abort of an open deployment. It commits a mark on the open apply record, and the leader rolls the marked deployment back.
///
/// The mark is one [LeaderTransaction] that expects the apply record and witnesses the blueprint and the outcome it was judged open by. The
/// transaction that completes the deployment changes them too, so only one of the two commits.
sealed interface BlueprintAbort {
    /// How long an abort waits for the leader's rollback.
    TimeSpan WAIT = TimeSpan.timeSpan(5).seconds();
    TimeSpan POLL = TimeSpan.timeSpan(50).millis();
    Cause ATTEMPT_ENDED = Causes.cause("The deployment attempt ended before its abort was committed");

    /// Fails, with nothing changed, with [SliceTargetFenceError.NoCommittedLeader] when the mark is not committed yet and no leader is.
    static Promise<AbortResult> abort(ClusterNode<KVCommand<AetherKey>> cluster,
                                      KVStore<AetherKey, AetherValue> store,
                                      BlueprintId id,
                                      String attempt) {
        var reads = committedReads(store);

        return openAttempt(reads, id, attempt).fold(() -> Promise.success(notOpen(reads, id, attempt)),
                                                    open -> abortOpen(cluster, store, open));
    }

    private static Promise<AbortResult> abortOpen(ClusterNode<KVCommand<AetherKey>> cluster,
                                                  KVStore<AetherKey, AetherValue> store,
                                                  DeploymentApplyValue open) {
        return open.abortRequested()
               ? awaitRollback(store, open)
               : mark(cluster, store, open);
    }

    private static Promise<AbortResult> mark(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             DeploymentApplyValue open) {
        return SliceTargetFence.submit("blueprint-abort " + open.blueprintId().asString(),
                                       cluster::apply,
                                       () -> markTransaction(store, open))
                               .fold(marked -> marked.fold(cause -> notMarked(store, open, cause),
                                                           _ -> awaitRollback(store, open)));
    }

    private static Result<LeaderTransaction<AetherKey, AetherValue>> markTransaction(KVStore<AetherKey, AetherValue> store,
                                                                                     DeploymentApplyValue open) {
        var reads = committedReads(store);

        return openAttempt(reads,
                           open.blueprintId(),
                           open.attemptId()).toResult(ATTEMPT_ENDED)
                          .map(current -> markWrite(reads, current))
                          .flatMap(write -> SliceTargetFence.transaction(store,
                                                                         List.of(write),
                                                                         List.of()));
    }

    private static TargetWrite markWrite(CommittedReads reads, DeploymentApplyValue open) {
        var mark = reads.put(DeploymentApplyKey.deploymentApplyKey(open.blueprintId()),
                             open.withAbortRequested());

        return new TargetWrite(mark,
                               reads.witnessesBeside(List.of(mark)));
    }

    /// The attempt may have ended before the write, and the mark may be committed although the write reported a failure.
    private static Promise<AbortResult> notMarked(KVStore<AetherKey, AetherValue> store,
                                                  DeploymentApplyValue open,
                                                  Cause cause) {
        var reads = committedReads(store);
        var id = open.blueprintId();
        var attempt = open.attemptId();

        return openAttempt(reads, id, attempt).fold(() -> Promise.success(notOpen(reads, id, attempt)),
                                                    current -> stillOpen(store, current, cause));
    }

    private static Promise<AbortResult> stillOpen(KVStore<AetherKey, AetherValue> store,
                                                  DeploymentApplyValue open,
                                                  Cause cause) {
        return open.abortRequested()
               ? awaitRollback(store, open)
               : cause.promise();
    }

    private static Promise<AbortResult> awaitRollback(KVStore<AetherKey, AetherValue> store,
                                                      DeploymentApplyValue open) {
        return awaitRollback(store,
                             open,
                             System.nanoTime() + WAIT.nanos());
    }

    private static Promise<AbortResult> awaitRollback(KVStore<AetherKey, AetherValue> store,
                                                      DeploymentApplyValue open,
                                                      long deadline) {
        return answer(committedReads(store), open, deadline).fold(() -> pollAgain(store, open, deadline),
                                                                  Promise::success);
    }

    private static Promise<AbortResult> pollAgain(KVStore<AetherKey, AetherValue> store,
                                                  DeploymentApplyValue open,
                                                  long deadline) {
        return promise(POLL, Result::unitResult).flatMap(_ -> awaitRollback(store, open, deadline));
    }

    /// None while the call still waits. The end is read from the apply record, not from the outcome: a new publish of the version replaces the
    /// outcome, and may do so between two polls.
    private static Option<AbortResult> answer(CommittedReads reads, DeploymentApplyValue open, long deadline) {
        var id = open.blueprintId();

        if (!isRecorded(reads, open)) {
            return some(aborted(id,
                                open.attemptId(),
                                open.previous().map(value -> value.blueprint()
                                                                  .id())));
        }

        var rolling = rollingUpdates(reads, id);

        return rolling.isEmpty() && System.nanoTime() - deadline < 0
               ? none()
               : some(pending(id, open.attemptId(), rolling));
    }

    private static boolean isRecorded(CommittedReads reads, DeploymentApplyValue open) {
        return reads.get(DeploymentApplyKey.deploymentApplyKey(open.blueprintId()),
                         DeploymentApplyValue.class)
                    .filter(apply -> names(apply,
                                           open.blueprintId(),
                                           open.attemptId()))
                    .isPresent();
    }

    /// The slices of the version whose rolling update holds the rollback back.
    private static List<ArtifactBase> rollingUpdates(CommittedReads reads, BlueprintId id) {
        return blueprint(reads, id).stream()
                        .flatMap(value -> value.blueprint()
                                               .loadOrder()
                                               .stream())
                        .map(slice -> slice.artifact()
                                           .base())
                        .filter(base -> isRolling(reads, id, base))
                        .toList();
    }

    private static boolean isRolling(CommittedReads reads, BlueprintId id, ArtifactBase base) {
        return reads.get(VersionRoutingKey.versionRoutingKey(base))
                    .isPresent() && reads.target(base)
                                         .filter(target -> !SliceOwnership.mayChange(target, id))
                                         .isEmpty();
    }

    private static Option<DeploymentApplyValue> openAttempt(CommittedReads reads, BlueprintId id, String attempt) {
        return OpenApply.openApply(reads,
                                   id.base())
                        .filter(apply -> names(apply, id, attempt));
    }

    private static boolean names(DeploymentApplyValue apply, BlueprintId id, String attempt) {
        return apply.blueprintId()
                    .equals(id) && apply.attemptId()
                                        .equals(attempt);
    }

    private static AbortResult notOpen(CommittedReads reads, BlueprintId id, String attempt) {
        var ended = outcome(reads, id).filter(value -> value.describesAttempt(attempt))
                           .filter(value -> value.status() != DeploymentOutcomeStatus.IN_PROGRESS);

        return ended.filter(Outcomes::isAborted)
                    .fold(() -> notAborted(reads, id, ended),
                          _ -> alreadyAborted(id, attempt));
    }

    private static AbortResult notAborted(CommittedReads reads, BlueprintId id, Option<DeploymentOutcomeValue> ended) {
        return OpenApply.openApply(reads,
                                   id.base())
                        .fold(() -> nothingOpenOrUnknown(reads, id, ended),
                              other -> staleAttempt(other.blueprintId(),
                                                    other.attemptId()));
    }

    private static AbortResult nothingOpenOrUnknown(CommittedReads reads,
                                                    BlueprintId id,
                                                    Option<DeploymentOutcomeValue> ended) {
        return outcome(reads, id).isPresent() || blueprint(reads, id).isPresent()
               ? nothingOpen(ended)
               : unknownBlueprint(id);
    }

    private static Option<DeploymentOutcomeValue> outcome(CommittedReads reads, BlueprintId id) {
        return reads.get(DeploymentOutcomeKey.deploymentOutcomeKey(id), DeploymentOutcomeValue.class);
    }

    private static Option<AppBlueprintValue> blueprint(CommittedReads reads, BlueprintId id) {
        return reads.get(AppBlueprintKey.appBlueprintKey(id), AppBlueprintValue.class);
    }

    record unused() implements BlueprintAbort {}
}
