// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;


/// What a worker source/role has against its committed count (#2360). The provider listing never counts by itself: a worker is capacity only
/// while it has joined or is within the join limit, and a create that may have happened is capacity until the ledger releases it.
/// [WorkerJoinWatch#observe] is the only producer and the enforcer of that rule.
///
/// @param serving   joined workers, and those another workflow owns (a node replacement in flight)
/// @param waiting   workers that never joined and are within the join limit
/// @param uncertain workers with a provider call that has no answer or was refused in this chain, and creates the ledger has not confirmed
/// @param expired   workers that never joined within the limit and replaced none: terminated, then replaced once
/// @param kept      replacement to the original it replaced, neither of which joined: not capacity, but it holds the slot
/// @param lost      replacement to the original it replaced, where the replacement disappeared before it joined: it holds the slot like a kept one
/// @param newlyHeld the entries of `kept` and `lost` the operator has not been told about
/// @param noLongerHeld workers the operator was told about and which hold no slot any more
record WorkerCapacity(Set<NodeId> serving,
                      Set<NodeId> waiting,
                      Set<NodeId> uncertain,
                      Set<NodeId> expired,
                      Map<NodeId, NodeId> kept,
                      Map<NodeId, NodeId> lost,
                      Map<NodeId, NodeId> newlyHeld,
                      Set<NodeId> noLongerHeld) {
    static WorkerCapacity workerCapacity(Set<NodeId> serving,
                                         Set<NodeId> waiting,
                                         Set<NodeId> uncertain,
                                         Set<NodeId> expired,
                                         Map<NodeId, NodeId> kept,
                                         Map<NodeId, NodeId> lost,
                                         Map<NodeId, NodeId> newlyHeld,
                                         Set<NodeId> noLongerHeld) {
        return new WorkerCapacity(Set.copyOf(serving),
                                  Set.copyOf(waiting),
                                  Set.copyOf(uncertain),
                                  Set.copyOf(expired),
                                  Map.copyOf(kept),
                                  Map.copyOf(lost),
                                  Map.copyOf(newlyHeld),
                                  Set.copyOf(noLongerHeld));
    }

    /// The workers that count.
    int counted() {
        return serving.size() + waiting.size() + uncertain.size();
    }

    /// Slots to fill for `target`; negative for a surplus. A slot held by a kept or a lost worker is not filled.
    int missing(int target) {
        return target - counted() - kept.size() - lost.size();
    }

    /// Slots a create may fill now: the slot of an expired worker opens only when its termination is accepted.
    int open(int target) {
        return missing(target) - expired.size();
    }

    /// The workers of a surplus that never joined, newest first: they go before any joined worker. An unconfirmed create may still resolve to
    /// nothing, so it shrinks the surplus instead of costing a worker, and so does the surge of a node replacement (#1543).
    List<NodeId> neverJoinedVictims(int surplus, NodeReplacementIndex replacements) {
        var surge = serving.stream().filter(replacements.surgeReplacements()::contains).count();

        return Stream.concat(kept.keySet().stream(),
                             waiting.stream())
                     .sorted(Comparator.comparing(NodeId::id).reversed())
                     .limit(Math.max(0,
                                     surplus - uncertain.size() - surge))
                     .toList();
    }

    /// The joined workers a surplus still costs after `neverJoined` are gone.
    List<String> joinedVictims(int surplus, List<NodeId> neverJoined, NodeReplacementIndex replacements) {
        return ClusterTopologyManagerRecord.surplusWorkerVictims(serving.stream().map(NodeId::id).toList(),
                                                                 surplus - uncertain.size() - neverJoined.size(),
                                                                 replacements);
    }
}
