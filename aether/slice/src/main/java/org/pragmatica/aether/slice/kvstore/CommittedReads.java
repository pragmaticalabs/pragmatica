// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;


/// The committed values one leader transaction is decided from. Each key is read once, so the decision and the commit see the same value, and
/// every key read is checked at the commit: a written key by the value its mutation expects, any other key by a witness
/// ([#witnessesBeside(List)]). A decision that reads the store past this record is not covered.
///
/// One instance serves one build of a transaction, on one thread; a rebuild starts from a new one.
public record CommittedReads(KVStore<AetherKey, AetherValue> store, Map<AetherKey, Option<AetherValue>> values) {
    public static CommittedReads committedReads(KVStore<AetherKey, AetherValue> store) {
        return new CommittedReads(store, new HashMap<>());
    }

    public Option<AetherValue> get(AetherKey key) {
        return values.computeIfAbsent(key, store::get);
    }

    public <V extends AetherValue> Option<V> get(AetherKey key, Class<V> type) {
        return get(key).filter(type::isInstance)
                  .map(type::cast);
    }

    public Option<SliceTargetValue> target(ArtifactBase base) {
        return get(SliceTargetKey.sliceTargetKey(base), SliceTargetValue.class);
    }

    /// The write of `value`, refused at the commit unless the key still holds what was read here.
    public Mutation<AetherKey, AetherValue> put(AetherKey key, AetherValue value) {
        return new Mutation<>(key, get(key), Option.some(value));
    }

    /// The removal of the key, refused at the commit unless it still holds what was read here; none when the key was absent.
    public Option<Mutation<AetherKey, AetherValue>> remove(AetherKey key) {
        return get(key).map(value -> new Mutation<>(key, Option.some(value), Option.none()));
    }

    /// A witness for every key read that none of `mutations` writes.
    public List<ReadWitness<AetherKey>> witnessesBeside(List<Mutation<AetherKey, AetherValue>> mutations) {
        var written = mutations.stream().map(Mutation::key).collect(Collectors.toSet());

        return values.entrySet()
                     .stream()
                     .filter(read -> !written.contains(read.getKey()))
                     .map(read -> new ReadWitness<>(read.getKey(),
                                                    read.getValue().map(Object.class::cast)))
                     .toList();
    }
}
