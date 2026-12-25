// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static java.util.stream.Collectors.joining;


/// #1055: why a surplus core must not be drained now. A drain cannot be undone once delivered, so a surplus judged while the
/// membership is still changing is not acted on: a replacement is in flight, or a counted core is suspected (it still counts as
/// capacity, and draining a healthy member and then losing the suspect leaves the cluster one below its target).
///
/// Both surplus-drain sites ask it, each once per pass: [`LeaderReconciler`]'s surplus drain and the voter-excluded core retirement.
/// `replacementsInFlight` is the reconciler's in-flight map, whose entries expire at their replacement ceiling, not the durable
/// allocations, whose uncertain ones have no time limit. `suspectedCores` comes from the health hints, which expire.
public record SurplusDrainBlock(int replacementsInFlight, Set<NodeId> suspectedCores) {
    /// What blocks a surplus drain, or none when nothing does.
    public static Option<SurplusDrainBlock> surplusDrainBlock(int replacementsInFlight, Set<NodeId> suspectedCores) {
        return Option.some(new SurplusDrainBlock(replacementsInFlight, Set.copyOf(suspectedCores))).filter(SurplusDrainBlock::blocks);
    }

    /// The operator's text: what blocks, and which member is suspected.
    String describe() {
        return Stream.of(inFlightText(),
                         suspectedText())
                     .flatMap(List::stream)
                     .collect(joining(" and "));
    }

    private boolean blocks() {
        return replacementsInFlight > 0 || !suspectedCores.isEmpty();
    }

    private List<String> inFlightText() {
        return replacementsInFlight > 0
               ? List.of(replacementsInFlight + " replacement(s) in flight")
               : List.of();
    }

    private List<String> suspectedText() {
        return suspectedCores.isEmpty()
               ? List.of()
               : List.of("suspected core member(s) " + suspectedIds());
    }

    private String suspectedIds() {
        return suspectedCores.stream()
                             .map(NodeId::id)
                             .sorted(Comparator.naturalOrder())
                             .collect(joining(", "));
    }
}
