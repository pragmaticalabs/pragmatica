// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.consensus.NodeId;


/// A reading of one committed KV snapshot for the FSM2 tests that count slice instances. An instance is a `SliceObservedKey` row (the LEGACY
/// `NodeArtifactKey` family is no longer written by any node, #2768).
record EquivalenceKv(Map<AetherKey, AetherValue> entries) {
    EquivalenceKv {
        entries = Map.copyOf(entries);
    }

    /// One instance row, reduced to what the tests compare.
    record Instance(NodeId node, ArtifactBase base, String state) {}

    List<Instance> instances() {
        return entries.entrySet()
                      .stream()
                      .<Instance> mapMulti(EquivalenceKv::acceptObserved)
                      .toList();
    }

    private static void acceptObserved(Map.Entry<AetherKey, AetherValue> entry, Consumer<Instance> sink) {
        if (entry.getKey() instanceof AetherKey.SliceObservedKey key && entry.getValue() instanceof AetherValue.SliceObservedValue value) {
            sink.accept(new Instance(key.nodeId(),
                                     key.artifact().base(),
                                     value.state().name()));
        }
    }

    Map<ArtifactBase, Long> count(Predicate<String> state) {
        var counts = new TreeMap<ArtifactBase, Long>(EquivalenceKv::compareBase);

        instances().stream()
                 .filter(instance -> state.test(instance.state()))
                 .forEach(instance -> counts.merge(instance.base(),
                                                   1L,
                                                   Long::sum));

        return counts;
    }

    Map<ArtifactBase, Long> active() {
        return count("ACTIVE"::equals);
    }

    static int compareBase(ArtifactBase left, ArtifactBase right) {
        return left.asString()
                   .compareTo(right.asString());
    }
}
