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
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DurableResource;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.update.Deployment.SliceVersions;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.aether.update.DeploymentError.DurableResourceInRollout.durableResourceInRollout;
import static org.pragmatica.aether.update.DeploymentError.DurableUseUnknown.durableUseUnknown;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// #3919: a rollout runs two versions of the slices it changes, so it must not change a slice that uses a durable resource, before or after the
/// change. The one check of a start and of a promote, decided from committed records only: the slice targets and the blueprint records.
///
/// A slice is unchanged when its target is owned by another version of the blueprint, its version stays, and the records of both blueprints name
/// the same durable resources at the same addresses for it. A slice is changed in every other case: another version, declared only by the new
/// blueprint, declared only by the one that runs, or bound to another address. A record that does not say what a slice uses refuses too.
public sealed interface DurableRolloutCheck {
    static Result<Unit> ensureMayStart(KVStore<AetherKey, AetherValue> store, Deployment deployment) {
        return ensureNoneChanged(store, deployment, none());
    }

    static Result<Unit> ensureMayPromote(KVStore<AetherKey, AetherValue> store, Deployment deployment) {
        return ensureNoneChanged(store, deployment, some(deployment.deploymentId()));
    }

    /// `promoted` is the id of the deployment to promote, none for a start.
    private static Result<Unit> ensureNoneChanged(KVStore<AetherKey, AetherValue> store,
                                                  Deployment deployment,
                                                  Option<String> promoted) {
        return BlueprintId.blueprintId(deployment.blueprintId()).flatMap(blueprint -> refuseDurable(changedUses(store,
                                                                                                                deployment,
                                                                                                                blueprint),
                                                                                                    blueprint,
                                                                                                    promoted));
    }

    /// A known use is reported before a missing record: publishing again would not lift it.
    private static Result<Unit> refuseDurable(List<SliceUse> uses, BlueprintId blueprint, Option<String> promoted) {
        var known = uses.stream().flatMap(use -> knownUse(use, blueprint, promoted));
        var unknown = uses.stream().flatMap(use -> unknownUse(use, blueprint, promoted));

        return Option.from(Stream.concat(known, unknown).findFirst())
                     .map(DeploymentError::<Unit> result)
                     .or(Result.unitResult());
    }

    private static Stream<DeploymentError> knownUse(SliceUse use, BlueprintId blueprint, Option<String> promoted) {
        return use.resources()
                  .stream()
                  .flatMap(List::stream)
                  .map(resource -> durableResourceInRollout(blueprint,
                                                            promoted,
                                                            use.slice(),
                                                            resource));
    }

    private static Stream<DeploymentError> unknownUse(SliceUse use, BlueprintId blueprint, Option<String> promoted) {
        return use.resources()
                  .fold(() -> Stream.of(durableUseUnknown(blueprint,
                                                          promoted,
                                                          use.slice(),
                                                          use.declaredBy())),
                        _ -> Stream.empty());
    }

    private static List<SliceUse> changedUses(KVStore<AetherKey, AetherValue> store,
                                              Deployment deployment,
                                              BlueprintId blueprint) {
        var named = deployment.artifacts()
                              .stream()
                              .distinct()
                              .flatMap(base -> changedUses(store, deployment, blueprint, base));

        return Stream.concat(named, droppedUses(store, deployment, blueprint)).toList();
    }

    /// What the new and the replaced side of a changed slice use; nothing for an unchanged slice. A slice whose versions are not known has a
    /// new side that nothing is known of.
    private static Stream<SliceUse> changedUses(KVStore<AetherKey, AetherValue> store,
                                                Deployment deployment,
                                                BlueprintId blueprint,
                                                ArtifactBase base) {
        return deployment.versionsOf(base)
                         .fold(() -> Stream.of(SliceUse.sliceUse(base,
                                                                 blueprint,
                                                                 none())),
                               versions -> changedUses(store, blueprint, base, versions));
    }

    private static Stream<SliceUse> changedUses(KVStore<AetherKey, AetherValue> store,
                                                BlueprintId blueprint,
                                                ArtifactBase base,
                                                SliceVersions versions) {
        var newSide = use(store,
                          blueprint,
                          base.withVersion(versions.newVersion()));
        var oldSide = replaced(store, blueprint, base).map(running -> use(store,
                                                                          running.owner(),
                                                                          running.replacedBy(versions)));
        var unchanged = !versions.isChanged() && oldSide.filter(old -> old.isSameAs(newSide)).isPresent();

        return unchanged
               ? Stream.empty()
               : Stream.concat(oldSide.stream(), Stream.of(newSide));
    }

    /// The slice the rollout replaces, as the blueprint that owns the target declares it. A target the rollout itself created, or none,
    /// replaces nothing: the slice is declared by the new blueprint only.
    private static Option<RunningSlice> replaced(KVStore<AetherKey, AetherValue> store,
                                                 BlueprintId blueprint,
                                                 ArtifactBase base) {
        return SliceTargetFence.committedTarget(store,
                                                SliceTargetKey.sliceTargetKey(base))
                               .filter(target -> !target.owningBlueprint()
                                                        .equals(blueprint))
                               .map(target -> RunningSlice.runningSlice(base, target));
    }

    /// The slices a version of the blueprint runs and the new one does not declare.
    private static Stream<SliceUse> droppedUses(KVStore<AetherKey, AetherValue> store,
                                                Deployment deployment,
                                                BlueprintId blueprint) {
        var running = new ArrayList<RunningSlice>();

        store.forEach(SliceTargetKey.class,
                      SliceTargetValue.class,
                      (key, target) -> running.add(RunningSlice.runningSlice(key.artifactBase(), target)));

        return running.stream()
                      .filter(slice -> slice.owner()
                                            .base()
                                            .equals(blueprint.base()))
                      .filter(slice -> !deployment.artifacts()
                                                  .contains(slice.base()))
                      .map(slice -> use(store,
                                        slice.owner(),
                                        slice.artifact()));
    }

    private static SliceUse use(KVStore<AetherKey, AetherValue> store, BlueprintId blueprint, Artifact artifact) {
        var resources = store.getTyped(AppBlueprintKey.appBlueprintKey(blueprint),
                                       AppBlueprintValue.class)
                             .flatMap(value -> value.durableResourcesOf(artifact));

        return SliceUse.sliceUse(artifact.base(), blueprint, resources);
    }

    /// The durable resources `slice` uses as the record of `declaredBy` has them; none when the record does not say.
    record SliceUse(ArtifactBase slice, BlueprintId declaredBy, Option<List<DurableResource>> resources) {
        static SliceUse sliceUse(ArtifactBase slice, BlueprintId declaredBy, Option<List<DurableResource>> resources) {
            return new SliceUse(slice, declaredBy, resources);
        }

        /// Two records that both say nothing are not known to be the same.
        boolean isSameAs(SliceUse other) {
            return resources.isPresent() && resources.equals(other.resources());
        }
    }

    record RunningSlice(ArtifactBase base, SliceTargetValue target) {
        static RunningSlice runningSlice(ArtifactBase base, SliceTargetValue target) {
            return new RunningSlice(base, target);
        }

        BlueprintId owner() {
            return target.owningBlueprint();
        }

        Artifact artifact() {
            return base.withVersion(target.currentVersion());
        }

        /// The rollout writes its new version into the target, so the replaced one is then the rollout's old version. Any other version the
        /// target names is the one running: a publish can move a slice on while a rollout of it is open.
        Artifact replacedBy(SliceVersions versions) {
            return target.currentVersion()
                         .equals(versions.newVersion())
                   ? base.withVersion(versions.oldVersion())
                   : artifact();
        }
    }

    record unused() implements DurableRolloutCheck {}
}
