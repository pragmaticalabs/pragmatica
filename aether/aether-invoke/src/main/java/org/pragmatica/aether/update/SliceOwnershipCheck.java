// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.aether.update.DeploymentError.SliceOwnerUnknown.sliceOwnerUnknown;
import static org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict;


/// #4395: the [SliceOwnership] rule as a gate, for the callers that answer a request: the publish and the start of a rollout. The start needs
/// it for a blueprint stored without deploying (register-only) before another blueprint took the slice.
///
/// The answer holds for the targets it was given. A caller that writes afterwards must have the commit check the same targets.
public sealed interface SliceOwnershipCheck {
    /// As [#ensureMayOwnSlices(Fn1, ExpandedBlueprint)], over the targets committed now.
    static Result<ExpandedBlueprint> ensureMayOwnSlices(KVStore<AetherKey, AetherValue> store,
                                                        ExpandedBlueprint blueprint) {
        return ensureMayOwnSlices(base -> SliceTargetFence.committedTarget(store, SliceTargetKey.sliceTargetKey(base)),
                                  blueprint);
    }

    /// The blueprint itself when it may own every slice it declares, otherwise [DeploymentError.SliceOwnershipConflict], or
    /// [DeploymentError.SliceOwnerUnknown] for the first declared slice whose committed target names no blueprint: nobody may take that slice.
    static Result<ExpandedBlueprint> ensureMayOwnSlices(Fn1<Option<SliceTargetValue>, ArtifactBase> targetOf,
                                                        ExpandedBlueprint blueprint) {
        return Option.from(blueprint.loadOrder()
                                    .stream()
                                    .map(slice -> slice.artifact()
                                                       .base())
                                    .filter(base -> !SliceOwnership.mayWriteTarget(targetOf.apply(base),
                                                                                   blueprint.id()))
                                    .findFirst()).fold(() -> Result.success(blueprint),
                                                       base -> refused(targetOf, blueprint, base));
    }

    private static Result<ExpandedBlueprint> refused(Fn1<Option<SliceTargetValue>, ArtifactBase> targetOf,
                                                     ExpandedBlueprint blueprint,
                                                     ArtifactBase first) {
        var foreign = SliceOwnership.foreignOwners(blueprint,
                                                   base -> targetOf.apply(base)
                                                                   .flatMap(SliceTargetValue::owningBlueprint));

        return foreign.isEmpty()
               ? sliceOwnerUnknown(blueprint.id(), first).result()
               : sliceOwnershipConflict(blueprint.id(), foreign).result();
    }

    record unused() implements SliceOwnershipCheck {}
}
