// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.CommittedReads;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.TargetWrite;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.aether.update.DeploymentError.BlueprintPublishInRollout.blueprintPublishInRollout;
import static org.pragmatica.aether.update.DeploymentError.BlueprintPublishUnavailable.blueprintPublishUnavailable;


/// #4395: the publish of a blueprint, refused when another blueprint owns one of its slices, and while any version of it is rolled out.
///
/// The publish is one [LeaderTransaction], built again from a fresh read while the applier refuses it ([SliceTargetFence#submit]), and the
/// commit checks every key the decision read ([CommittedReads]). It also writes every target the blueprint owns again, unchanged but for its
/// time: a rollout start expects the targets it read, so of a start and a publish decided side by side the later to commit is refused and
/// decided again.
///
/// Limit: a start and a publish that have no slice target and no blueprint record in common do not refuse each other.
/// An operator then sees the rollout and the apply of the publish active side by side. If the publish declares a slice of the rollout, its apply
/// is not rolled back before the rollout has ended: until then it stays IN_PROGRESS, also when one of its slices failed or its deadline passed.
public sealed interface BlueprintPublish {
    /// Commits the rows `rows` makes from the reads of one build, together with the targets. Fails, with nothing stored, with the cause of
    /// `rows`, [DeploymentError.SliceOwnershipConflict], [DeploymentError.BlueprintPublishInRollout],
    /// [DeploymentError.BlueprintPublishUnavailable] when no leader is committed, or [SliceTargetFenceError.Contended].
    static Promise<Unit> publish(ClusterNode<KVCommand<AetherKey>> cluster,
                                 KVStore<AetherKey, AetherValue> store,
                                 ExpandedBlueprint blueprint,
                                 Fn1<Result<List<Mutation<AetherKey, AetherValue>>>, CommittedReads> rows) {
        return SliceTargetFence.submit("blueprint-publish " + blueprint.id().asString(),
                                       cluster::apply,
                                       () -> publishTransaction(store, blueprint, rows))
                               .mapError(cause -> refusal(blueprint.id(),
                                                          cause));
    }

    private static Cause refusal(BlueprintId id, Cause cause) {
        return switch (cause) {
            case SliceTargetFenceError.NoCommittedLeader noLeader -> blueprintPublishUnavailable(id, noLeader);
            default -> cause;
        };
    }

    /// The targets are read before the rollouts are: a start that the reads of the targets do not see is then seen by the check.
    private static Result<LeaderTransaction<AetherKey, AetherValue>> publishTransaction(KVStore<AetherKey, AetherValue> store,
                                                                                        ExpandedBlueprint blueprint,
                                                                                        Fn1<Result<List<Mutation<AetherKey, AetherValue>>>, CommittedReads> rows) {
        var reads = CommittedReads.committedReads(store);
        var targets = rewrittenTargets(store, reads, blueprint.id());

        return SliceOwnershipCheck.ensureMayOwnSlices(store, reads::target, blueprint)
                                  .flatMap(_ -> ensureNotInRollout(store,
                                                                   blueprint.id()))
                                  .flatMap(_ -> rows.apply(reads))
                                  .flatMap(added -> transaction(store, reads, targets, added));
    }

    /// The targets go first: subscribers are notified in the order of the mutations, and what the cluster derives from the blueprint must be
    /// derived from the targets as this transaction leaves them.
    private static Result<LeaderTransaction<AetherKey, AetherValue>> transaction(KVStore<AetherKey, AetherValue> store,
                                                                                 CommittedReads reads,
                                                                                 List<Mutation<AetherKey, AetherValue>> targets,
                                                                                 List<Mutation<AetherKey, AetherValue>> added) {
        var mutations = Stream.concat(targets.stream(), added.stream()).toList();
        var first = new TargetWrite(mutations.getFirst(), reads.witnessesBeside(mutations));

        return SliceTargetFence.transaction(store,
                                            List.of(first),
                                            mutations.subList(1, mutations.size()));
    }

    /// The targets of dropped slices too: a blueprint published again with fewer slices owns them until they are removed.
    private static List<Mutation<AetherKey, AetherValue>> rewrittenTargets(KVStore<AetherKey, AetherValue> store,
                                                                           CommittedReads reads,
                                                                           BlueprintId id) {
        var owned = new ArrayList<SliceTargetKey>();

        store.forEach(SliceTargetKey.class,
                      SliceTargetValue.class,
                      (key, target) -> Option.some(target)
                                             .filter(value -> SliceOwnership.mayChange(value, id))
                                             .onPresent(_ -> owned.add(key)));

        return owned.stream()
                    .flatMap(key -> rewritten(reads, key, id).stream())
                    .toList();
    }

    private static Option<Mutation<AetherKey, AetherValue>> rewritten(CommittedReads reads,
                                                                      SliceTargetKey key,
                                                                      BlueprintId id) {
        return reads.target(key.artifactBase())
                    .filter(target -> SliceOwnership.mayChange(target, id))
                    .map(target -> reads.put(key,
                                             target.rewritten()));
    }

    private static Result<Unit> ensureNotInRollout(KVStore<AetherKey, AetherValue> store, BlueprintId id) {
        return BlueprintDelete.activeRollout(store, rollout -> rollsOutAVersionOf(rollout, id)).fold(Result::unitResult,
                                                                                                     rollout -> inRollout(id,
                                                                                                                          rollout));
    }

    private static Result<Unit> inRollout(BlueprintId id, DeploymentValue rollout) {
        return blueprintPublishInRollout(id, rollout.deploymentId(), rollout.blueprintId(), rollout.state()).result();
    }

    /// Any version, the replaced one included: a rollout changes only targets that a version of its own blueprint owns.
    private static boolean rollsOutAVersionOf(DeploymentValue rollout, BlueprintId id) {
        return BlueprintId.blueprintId(rollout.blueprintId())
                          .map(BlueprintId::base)
                          .map(id.base()::equals)
                          .or(false);
    }

    record unused() implements BlueprintPublish {}
}
