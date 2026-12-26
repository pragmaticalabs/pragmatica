// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;

import static org.pragmatica.aether.slice.kvstore.CommittedReads.committedReads;


/// #4395: the one rule for "the apply of this blueprint is open", for every reader of the apply record.
public sealed interface OpenApply {
    /// Whether `apply` is open, given the blueprint and the outcome record committed under the same id: the blueprint deploys (it is not only
    /// registered), it is at the attempt the record names, and no terminal outcome of that attempt is committed. A record that a newer publish
    /// or a registration left behind is not open, so it drives nothing and blocks nothing.
    static boolean isOpen(Option<AppBlueprintValue> blueprint,
                          DeploymentApplyValue apply,
                          Option<DeploymentOutcomeValue> outcome) {
        return blueprint.filter(value -> !value.registerOnly())
                        .filter(value -> value.attemptId()
                                              .equals(apply.attemptId()))
                        .isPresent() && !isClosed(apply, outcome);
    }

    /// An open apply as committed, and the blueprint it deploys.
    record CommittedApply(BlueprintId blueprint, DeploymentApplyValue apply) {
        static CommittedApply committedApply(BlueprintId blueprint, DeploymentApplyValue apply) {
            return new CommittedApply(blueprint, apply);
        }
    }

    /// An open apply of any committed version of the blueprint `base`; one of them when several are open.
    static Option<CommittedApply> openApplyOf(KVStore<AetherKey, AetherValue> store, ArtifactBase base) {
        return Option.from(committedVersions(store, base).stream()
                                            .flatMap(id -> openApply(committedReads(store),
                                                                     id).stream())
                                            .findFirst());
    }

    /// What [#openApplyOf] reads, at the values committed now: the blueprint, apply and outcome record of every committed version of `base`. A
    /// transaction guarded by them is refused when any of the three changed. Two limits: a version that is not committed yet is not among
    /// them, and each guard carries the whole committed value, so the transaction grows with the number of committed versions.
    static List<ReadWitness<AetherKey>> witnesses(KVStore<AetherKey, AetherValue> store, ArtifactBase base) {
        return committedVersions(store, base).stream()
                                .flatMap(OpenApply::recordKeys)
                                .map(key -> witness(store, key))
                                .toList();
    }

    /// The value committed under `key` now: a transaction guarded by it is refused when another value is committed by then.
    static ReadWitness<AetherKey> witness(KVStore<AetherKey, AetherValue> store, AetherKey key) {
        return new ReadWitness<>(key,
                                 store.get(key).map(Object.class::cast));
    }

    private static List<BlueprintId> committedVersions(KVStore<AetherKey, AetherValue> store, ArtifactBase base) {
        var ids = new ArrayList<BlueprintId>();

        store.forEach(AppBlueprintKey.class,
                      AppBlueprintValue.class,
                      (key, _) -> ids.add(key.blueprintId()));

        return ids.stream()
                  .filter(id -> id.base()
                                  .equals(base))
                  .toList();
    }

    /// The open apply of exactly the version `id`, as `reads` holds it.
    static Option<CommittedApply> openApply(CommittedReads reads, BlueprintId id) {
        return reads.get(DeploymentApplyKey.deploymentApplyKey(id),
                         DeploymentApplyValue.class)
                    .filter(apply -> isOpen(reads.get(AppBlueprintKey.appBlueprintKey(id),
                                                      AppBlueprintValue.class),
                                            apply,
                                            reads.get(DeploymentOutcomeKey.deploymentOutcomeKey(id),
                                                      DeploymentOutcomeValue.class)))
                    .map(apply -> CommittedApply.committedApply(id, apply));
    }

    private static Stream<AetherKey> recordKeys(BlueprintId id) {
        return Stream.of(AppBlueprintKey.appBlueprintKey(id),
                         DeploymentApplyKey.deploymentApplyKey(id),
                         DeploymentOutcomeKey.deploymentOutcomeKey(id));
    }

    private static boolean isClosed(DeploymentApplyValue apply, Option<DeploymentOutcomeValue> outcome) {
        return outcome.filter(value -> value.describesAttempt(apply.attemptId()))
                      .filter(value -> value.status() != DeploymentOutcomeStatus.IN_PROGRESS)
                      .isPresent();
    }

    record unused() implements OpenApply {}
}
