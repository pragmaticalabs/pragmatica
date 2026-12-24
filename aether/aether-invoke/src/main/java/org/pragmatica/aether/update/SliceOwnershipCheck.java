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
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.aether.update.DeploymentError.SliceOwnerUnknown.sliceOwnerUnknown;
import static org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict;


/// #4395: the [SliceOwnership] rule as a gate, for the callers that answer a request: the publish, before anything is stored, and the start
/// of a rollout. The start needs it for a blueprint stored without deploying (register-only) before another blueprint took the slice.
///
/// It reads the committed targets and is not part of the write that follows: two publishes at the same time can both pass, and the cluster
/// FSM then admits one of them.
public sealed interface SliceOwnershipCheck {
    /// The blueprint itself when it may own every slice it declares, otherwise [DeploymentError.SliceOwnershipConflict], or
    /// [DeploymentError.SliceOwnerUnknown] for the first declared slice whose committed target names no blueprint: nobody may take that slice.
    static Result<ExpandedBlueprint> ensureMayOwnSlices(KVStore<AetherKey, AetherValue> store,
                                                        ExpandedBlueprint blueprint) {
        var foreign = SliceOwnership.foreignOwners(store, blueprint);

        return foreign.isEmpty()
               ? ensureEveryTargetNamesAnOwner(store, blueprint)
               : sliceOwnershipConflict(blueprint.id(), foreign).result();
    }

    private static Result<ExpandedBlueprint> ensureEveryTargetNamesAnOwner(KVStore<AetherKey, AetherValue> store,
                                                                           ExpandedBlueprint blueprint) {
        return Option.from(blueprint.loadOrder()
                                    .stream()
                                    .map(slice -> slice.artifact()
                                                       .base())
                                    .filter(base -> targetNamesNoOwner(store, base))
                                    .findFirst()).fold(() -> Result.success(blueprint),
                                                       base -> sliceOwnerUnknown(blueprint.id(), base).result());
    }

    private static boolean targetNamesNoOwner(KVStore<AetherKey, AetherValue> store, ArtifactBase base) {
        return SliceTargetFence.committedTarget(store,
                                                SliceTargetKey.sliceTargetKey(base))
                               .filter(target -> target.owningBlueprint()
                                                       .isEmpty())
                               .isPresent();
    }

    record unused() implements SliceOwnershipCheck {}
}
