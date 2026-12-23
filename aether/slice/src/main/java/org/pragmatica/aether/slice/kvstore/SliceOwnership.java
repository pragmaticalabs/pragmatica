// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;


/// #4395: a slice has at most one owning blueprint, compared on the blueprint's `ArtifactBase` (version stripped), and a blueprint deploys
/// only when it may own every slice it declares. A blueprint declares the slices its own slices call, so without the rule two blueprints
/// deploy one slice, and a rollout of the first unloads the version the second is compiled against.
///
/// The owner is the blueprint the slice's committed target names, never the one whose record happens to be read first.
public sealed interface SliceOwnership {
    /// The slices `blueprint` declares and may not own, each with its owner as `ownerOf` answers it. Empty when the blueprint may deploy:
    /// nobody owns its slices, or a version of the same blueprint does.
    static Map<ArtifactBase, BlueprintId> foreignOwners(ExpandedBlueprint blueprint,
                                                        Fn1<Option<BlueprintId>, ArtifactBase> ownerOf) {
        var foreign = new TreeMap<ArtifactBase, BlueprintId>(Comparator.comparing(ArtifactBase::asString));

        for (var slice : blueprint.loadOrder()) {
            var base = slice.artifact().base();

            foreignOwner(blueprint.id(), ownerOf.apply(base)).onPresent(owner -> foreign.put(base, owner));
        }

        return foreign;
    }

    private static Option<BlueprintId> foreignOwner(BlueprintId declarer, Option<BlueprintId> owner) {
        return owner.filter(current -> !current.base()
                                               .equals(declarer.base()));
    }

    /// As above, with the owner the committed target of each slice names.
    static Map<ArtifactBase, BlueprintId> foreignOwners(KVStore<AetherKey, AetherValue> store,
                                                        ExpandedBlueprint blueprint) {
        return foreignOwners(blueprint, base -> committedOwner(store, base));
    }

    /// Whether `acting` may write another version or count into `target`: the target names a version of the same blueprint. A target that names
    /// no blueprint answers false: its owner is unknown, so no blueprint may claim it here.
    static boolean mayChange(SliceTargetValue target, BlueprintId acting) {
        return target.owningBlueprint()
                     .map(BlueprintId::base)
                     .filter(acting.base()::equals)
                     .isPresent();
    }

    /// Whether the removal of `acting` may remove `target`: the target names exactly this version of the blueprint. Another version may be the
    /// one that runs, so the same base is not enough. A target that names no blueprint answers false.
    static boolean mayRemove(SliceTargetValue target, BlueprintId acting) {
        return target.owningBlueprint()
                     .filter(acting::equals)
                     .isPresent();
    }

    private static Option<BlueprintId> committedOwner(KVStore<AetherKey, AetherValue> store, ArtifactBase base) {
        return SliceTargetFence.committedTarget(store,
                                                SliceTargetKey.sliceTargetKey(base))
                               .flatMap(SliceTargetValue::owningBlueprint);
    }

    record unused() implements SliceOwnership {}
}
