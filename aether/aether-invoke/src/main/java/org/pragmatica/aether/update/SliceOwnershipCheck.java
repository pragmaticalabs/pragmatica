// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Result;

import static org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict;


/// #4395: the [SliceOwnership] rule as a gate, for the callers that answer a request: the publish, before anything is stored, and the start
/// of a rollout. The start needs it for a blueprint stored without deploying (register-only) before another blueprint took the slice.
///
/// It reads the committed targets and is not part of the write that follows: two publishes at the same time can both pass, and the cluster
/// FSM then admits one of them.
public sealed interface SliceOwnershipCheck {
    /// The blueprint itself when it may own every slice it declares, otherwise [DeploymentError.SliceOwnershipConflict].
    static Result<ExpandedBlueprint> ensureMayOwnSlices(KVStore<AetherKey, AetherValue> store,
                                                        ExpandedBlueprint blueprint) {
        var foreign = SliceOwnership.foreignOwners(store, blueprint);

        return foreign.isEmpty()
               ? Result.success(blueprint)
               : sliceOwnershipConflict(blueprint.id(), foreign).result();
    }

    record unused() implements SliceOwnershipCheck {}
}
