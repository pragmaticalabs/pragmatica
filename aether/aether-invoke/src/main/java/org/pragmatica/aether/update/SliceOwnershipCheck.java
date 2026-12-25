// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.Map;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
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

import static org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict;


/// #4395: the [SliceOwnership] rule as a gate, for the callers that answer a request: the publish and the start of a rollout. The start needs
/// it for a blueprint stored without deploying (register-only) before another blueprint took the slice.
///
/// The answer holds for the targets and the blueprints it was given. A caller that writes afterwards must have the commit check the same targets;
/// a blueprint stored in between is judged by the engine.
public sealed interface SliceOwnershipCheck {
    /// As [#ensureMayOwnSlices(KVStore, Fn1, ExpandedBlueprint)], over the targets committed now.
    static Result<ExpandedBlueprint> ensureMayOwnSlices(KVStore<AetherKey, AetherValue> store,
                                                        ExpandedBlueprint blueprint) {
        return ensureMayOwnSlices(store,
                                  base -> SliceTargetFence.committedTarget(store, SliceTargetKey.sliceTargetKey(base)),
                                  blueprint);
    }

    /// The blueprint itself when no other application holds a slice it declares ([SliceOwnership#holder]), otherwise
    /// [DeploymentError.SliceOwnershipConflict].
    static Result<ExpandedBlueprint> ensureMayOwnSlices(KVStore<AetherKey, AetherValue> store,
                                                        Fn1<Option<SliceTargetValue>, ArtifactBase> targetOf,
                                                        ExpandedBlueprint blueprint) {
        var foreign = SliceOwnership.foreignOwners(blueprint, base -> holder(store, targetOf, base));

        return foreign.isEmpty()
               ? Result.success(blueprint)
               : sliceOwnershipConflict(blueprint.id(), foreign).result();
    }

    /// The committed `target` of `base` itself when no other application than the one of `acting` holds it ([SliceOwnership#holder]), otherwise
    /// [DeploymentError.SliceOwnershipConflict].
    static Result<SliceTargetValue> ensureMayWrite(KVStore<AetherKey, AetherValue> store,
                                                   ArtifactBase base,
                                                   SliceTargetValue target,
                                                   BlueprintId acting) {
        return SliceOwnership.foreignOwner(acting,
                                           holder(store,
                                                  _ -> Option.some(target),
                                                  base))
                             .map(holder -> sliceOwnershipConflict(acting,
                                                                   Map.of(base, holder)).<SliceTargetValue> result())
                             .or(() -> Result.success(target));
    }

    private static Option<BlueprintId> holder(KVStore<AetherKey, AetherValue> store,
                                              Fn1<Option<SliceTargetValue>, ArtifactBase> targetOf,
                                              ArtifactBase base) {
        return targetOf.apply(base)
                       .flatMap(target -> SliceOwnership.holder(target,
                                                                base,
                                                                () -> SliceOwnership.storedRecords(store)));
    }

    record unused() implements SliceOwnershipCheck {}
}
