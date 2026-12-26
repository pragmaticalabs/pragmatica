// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.OpenApply;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.TargetWrite;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.update.DeploymentError.BlueprintInRollout.blueprintInRollout;


/// #4395: the delete of a blueprint, refused while any version of it is rolled out: the rollout runs one version and its rollback another.
///
/// The delete is one [LeaderTransaction], built again from a fresh read while the applier refuses it ([SliceTargetFence#submit]). A start
/// writes the version routing of every slice it rolls out, and a version of its blueprint owns the target of the first of them, so the delete
/// witnesses the routing of every slice the blueprint declares or a version of it owns: a start that commits between the read and the write
/// refuses it, and the next build finds the rollout. A start that commits after the delete is refused by its own witnesses on the blueprints.
public sealed interface BlueprintDelete {
    /// Removes the blueprint and its outcome record together. A blueprint that is not committed is a success. Fails, with nothing deleted, with
    /// [DeploymentError.BlueprintInRollout], with [SliceTargetFenceError.NoCommittedLeader], or with
    /// [SliceTargetFenceError.Contended].
    static Promise<Unit> delete(ClusterNode<KVCommand<AetherKey>> cluster,
                                KVStore<AetherKey, AetherValue> store,
                                BlueprintId id) {
        return SliceTargetFence.submit("blueprint-delete " + id.asString(),
                                       cluster::apply,
                                       () -> deleteTransaction(store, id));
    }

    /// The witnesses are read before the rollouts are: a start that the witnesses do not see is then seen by the check.
    private static Result<LeaderTransaction<AetherKey, AetherValue>> deleteTransaction(KVStore<AetherKey, AetherValue> store,
                                                                                       BlueprintId id) {
        var key = AppBlueprintKey.appBlueprintKey(id);
        var committed = store.get(key);
        var blueprint = new TargetWrite(removal(key, committed), routingWitnesses(store, id, committed));
        var outcomeKey = DeploymentOutcomeKey.deploymentOutcomeKey(id);
        var outcome = removal(outcomeKey, store.get(outcomeKey));

        return committed.fold(Result::unitResult,
                              _ -> ensureNotInRollout(store, id, "deleted"))
                        .flatMap(_ -> SliceTargetFence.transaction(store,
                                                                   List.of(blueprint),
                                                                   List.of(outcome)));
    }

    private static Mutation<AetherKey, AetherValue> removal(AetherKey key, Option<AetherValue> read) {
        return new Mutation<>(key, read, Option.none());
    }

    /// Any version, the replaced one included: a rollout changes only targets that a version of its own blueprint owns.
    static Result<Unit> ensureNotInRollout(KVStore<AetherKey, AetherValue> store, BlueprintId id, String refused) {
        return activeRollout(store, id).fold(Result::unitResult, rollout -> inRollout(id, refused, rollout));
    }

    private static Result<Unit> inRollout(BlueprintId id, String refused, DeploymentValue rollout) {
        return blueprintInRollout(id, refused, rollout.deploymentId(), rollout.blueprintId(), rollout.state()).result();
    }

    private static List<ReadWitness<AetherKey>> routingWitnesses(KVStore<AetherKey, AetherValue> store,
                                                                 BlueprintId id,
                                                                 Option<AetherValue> committed) {
        return Stream.concat(declaredSlices(committed),
                             ownedSlices(store, id))
                     .distinct()
                     .map(base -> OpenApply.witness(store,
                                                    VersionRoutingKey.versionRoutingKey(base)))
                     .toList();
    }

    private static Stream<ArtifactBase> declaredSlices(Option<AetherValue> committed) {
        return committed.filter(AppBlueprintValue.class::isInstance)
                        .map(AppBlueprintValue.class::cast)
                        .stream()
                        .flatMap(value -> value.blueprint()
                                               .loadOrder()
                                               .stream())
                        .map(ResolvedSlice::artifact)
                        .map(Artifact::base);
    }

    /// The slices whose target a version of the blueprint owns, those it no longer declares included: it owns a target until that is removed.
    static Stream<ArtifactBase> ownedSlices(KVStore<AetherKey, AetherValue> store, BlueprintId id) {
        var owned = new ArrayList<ArtifactBase>();

        store.forEach(SliceTargetKey.class,
                      SliceTargetValue.class,
                      (key, target) -> Option.some(target)
                                             .filter(value -> SliceOwnership.mayChange(value, id))
                                             .onPresent(_ -> owned.add(key.artifactBase())));

        return owned.stream();
    }

    private static Option<DeploymentValue> activeRollout(KVStore<AetherKey, AetherValue> store, BlueprintId id) {
        var rollouts = new ArrayList<DeploymentValue>();

        store.forEach(DeploymentKey.class,
                      DeploymentValue.class,
                      (_, value) -> Option.some(value)
                                          .filter(BlueprintDelete::isActive)
                                          .filter(rollout -> rollsOutAVersionOf(rollout, id))
                                          .onPresent(rollouts::add));

        return Option.from(rollouts.stream().findFirst());
    }

    /// A state that does not parse is not active, as for the deployment manager: no command could end such a rollout.
    private static boolean isActive(DeploymentValue rollout) {
        return Result.lift(Causes::fromThrowable,
                           () -> DeploymentState.valueOf(rollout.state()))
                     .map(DeploymentState::isActive)
                     .or(false);
    }

    private static boolean rollsOutAVersionOf(DeploymentValue rollout, BlueprintId id) {
        return BlueprintId.blueprintId(rollout.blueprintId())
                          .map(BlueprintId::base)
                          .map(id.base()::equals)
                          .or(false);
    }

    record unused() implements BlueprintDelete {}
}
