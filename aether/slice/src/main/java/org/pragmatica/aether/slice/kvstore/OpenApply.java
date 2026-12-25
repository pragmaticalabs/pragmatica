// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.ArtifactBase;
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


/// #4395: the one rule for "an apply of this application is open", for every reader of the apply record.
public sealed interface OpenApply {
    /// Whether `apply` is open, given the blueprint and the outcome record committed under the id it names: the blueprint deploys (it is not only
    /// registered), it is at the attempt the record names, and no terminal outcome of that attempt closed it ([#isClosed]). A record that a deleted
    /// version or an ended attempt left behind is not open, so it drives nothing and blocks nothing.
    static boolean isOpen(Option<AppBlueprintValue> blueprint,
                          DeploymentApplyValue apply,
                          Option<DeploymentOutcomeValue> outcome) {
        return blueprint.filter(value -> !value.registerOnly())
                        .filter(value -> value.attemptId()
                                              .equals(apply.attemptId()))
                        .isPresent() && !isClosed(apply, outcome);
    }

    /// The open apply of the application `base`, as `reads` holds it. There is at most one: all versions share the key (#4534).
    static Option<DeploymentApplyValue> openApply(CommittedReads reads, ArtifactBase base) {
        return reads.get(DeploymentApplyKey.deploymentApplyKey(base),
                         DeploymentApplyValue.class)
                    .filter(apply -> isOpen(reads.get(AppBlueprintKey.appBlueprintKey(apply.blueprintId()),
                                                      AppBlueprintValue.class),
                                            apply,
                                            reads.get(DeploymentOutcomeKey.deploymentOutcomeKey(apply.blueprintId()),
                                                      DeploymentOutcomeValue.class)));
    }

    /// What [#openApply] reads, at the values committed now: the apply record of the application, absent or not, and the blueprint and outcome
    /// record of the version it names. A transaction guarded by them is refused when any of them changed, so also when a version that was not
    /// committed at the read opened an apply.
    static List<ReadWitness<AetherKey>> witnesses(KVStore<AetherKey, AetherValue> store, ArtifactBase base) {
        var apply = witness(store, DeploymentApplyKey.deploymentApplyKey(base));
        var named = apply.expected()
                         .filter(DeploymentApplyValue.class::isInstance)
                         .map(DeploymentApplyValue.class::cast)
                         .stream()
                         .flatMap(OpenApply::namedRecords)
                         .map(key -> witness(store, key));

        return Stream.concat(Stream.of(apply),
                             named)
                     .toList();
    }

    private static Stream<AetherKey> namedRecords(DeploymentApplyValue apply) {
        return Stream.of(AppBlueprintKey.appBlueprintKey(apply.blueprintId()),
                         DeploymentOutcomeKey.deploymentOutcomeKey(apply.blueprintId()));
    }

    /// The value committed under `key` now: a transaction guarded by it is refused when another value is committed by then.
    static ReadWitness<AetherKey> witness(KVStore<AetherKey, AetherValue> store, AetherKey key) {
        return new ReadWitness<>(key,
                                 store.get(key).map(Object.class::cast));
    }

    /// An apply the operator aborted is closed by no outcome: a failure submitted before the mark commits after it without reading the record, and
    /// the rollback that ends the apply removes the record in its own transaction (#4534).
    private static boolean isClosed(DeploymentApplyValue apply, Option<DeploymentOutcomeValue> outcome) {
        return ! apply.abortRequested() && outcome.filter(value -> value.describesAttempt(apply.attemptId()))
                                                  .filter(value -> value.status() != DeploymentOutcomeStatus.IN_PROGRESS)
                                                  .isPresent();
    }

    record unused() implements OpenApply {}
}
