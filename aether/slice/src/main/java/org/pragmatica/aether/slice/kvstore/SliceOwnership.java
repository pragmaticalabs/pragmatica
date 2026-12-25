// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;


/// #4395: a slice has at most one owning blueprint, compared on the blueprint's `ArtifactBase` (version stripped), and a blueprint deploys
/// only when it may own every slice it declares. A blueprint declares the slices its own slices call, so without the rule two blueprints
/// deploy one slice, and a rollout of the first unloads the version the second is compiled against.
///
/// The owner is the blueprint the slice's committed target names, never the one whose record happens to be read first. Who holds a target
/// that names none: [#holder].
public sealed interface SliceOwnership {
    /// The order of two publishes: by time, equal times by id.
    Comparator<AppBlueprintValue> PUBLISH_ORDER = Comparator.comparingLong(AppBlueprintValue::publishedAt).thenComparing(value -> value.blueprint()
                                                                                                                                       .id()
                                                                                                                                       .asString());

    /// The blueprint that holds the slice of a committed `target`: the one the target names or, when it names none, the first application in
    /// publish order whose published blueprint declares the slice, so that one application keeps it. None when no published blueprint does: any
    /// may take it. `records` are the ones stored before the publish that asks ([#withReplaced]); they are read only for a target without an owner.
    static Option<BlueprintId> holder(SliceTargetValue target,
                                      ArtifactBase base,
                                      Supplier<Stream<AppBlueprintValue>> records) {
        return target.owningBlueprint()
                     .orElse(() -> firstDeclarer(base,
                                                 records.get()));
    }

    private static Option<BlueprintId> firstDeclarer(ArtifactBase base, Stream<AppBlueprintValue> records) {
        return Option.from(records.filter(value -> !value.registerOnly())
                                  .sorted(PUBLISH_ORDER.reversed())
                                  .collect(Collectors.groupingBy(value -> value.blueprint()
                                                                               .id()
                                                                               .base()))
                                  .values()
                                  .stream()
                                  .flatMap(newestFirst -> declaringSince(newestFirst, base))
                                  .min(PUBLISH_ORDER)).map(first -> first.blueprint()
                                                                         .id());
    }

    /// The version since which an application declares `base` without a break; none when its last version does not declare it.
    private static Stream<AppBlueprintValue> declaringSince(List<AppBlueprintValue> newestFirst, ArtifactBase base) {
        return newestFirst.stream()
                          .takeWhile(version -> declares(version, base))
                          .reduce((_, older) -> older)
                          .stream();
    }

    private static boolean declares(AppBlueprintValue value, ArtifactBase base) {
        return value.blueprint()
                    .loadOrder()
                    .stream()
                    .anyMatch(slice -> slice.artifact()
                                            .base()
                                            .equals(base));
    }

    /// The `stored` blueprints with the records they replaced: a version published again replaced its record, and the apply it opened still has
    /// the replaced one.
    static Stream<AppBlueprintValue> withReplaced(Stream<AppBlueprintValue> stored,
                                                  Fn1<Option<DeploymentApplyValue>, BlueprintId> applyOf) {
        return stored.flatMap(value -> Stream.concat(Stream.of(value),
                                                     applyOf.apply(value.blueprint().id())
                                                            .flatMap(DeploymentApplyValue::previous)
                                                            .stream()));
    }

    /// [#withReplaced] over everything the store holds now.
    static Stream<AppBlueprintValue> storedRecords(KVStore<AetherKey, AetherValue> store) {
        var stored = new ArrayList<AppBlueprintValue>();

        store.forEach(AppBlueprintKey.class, AppBlueprintValue.class, (_, value) -> stored.add(value));

        return withReplaced(stored.stream(),
                            id -> store.getTyped(new DeploymentApplyKey(id), DeploymentApplyValue.class));
    }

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

    /// The `owner` when it is another application than `declarer`; none when nobody owns the slice or a version of the same blueprint does.
    static Option<BlueprintId> foreignOwner(BlueprintId declarer, Option<BlueprintId> owner) {
        return owner.filter(current -> !sameBlueprint(current, declarer));
    }

    private static boolean sameBlueprint(BlueprintId owner, BlueprintId acting) {
        return owner.base()
                    .equals(acting.base());
    }

    /// Whether `acting` may write another version or count into `target`: the target names a version of the same blueprint. A target that names
    /// no blueprint answers false: its owner is unknown, so no blueprint may claim it here.
    static boolean mayChange(SliceTargetValue target, BlueprintId acting) {
        return target.owningBlueprint()
                     .filter(owner -> sameBlueprint(owner, acting))
                     .isPresent();
    }

    /// Whether the removal of `acting` may remove `target`: the target names exactly this version of the blueprint. Another version may be the
    /// one that runs, so the same base is not enough. A target that names no blueprint answers false.
    static boolean mayRemove(SliceTargetValue target, BlueprintId acting) {
        return target.owningBlueprint()
                     .filter(acting::equals)
                     .isPresent();
    }

    record unused() implements SliceOwnership {}
}
