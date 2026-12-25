// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static java.util.stream.Collectors.joining;


/// #1055: why a surplus core must not be drained now. A drain cannot be undone once delivered, so a surplus judged while the
/// membership is still changing is not acted on: a replacement is in flight, or a counted core is suspected (it still counts as
/// capacity, and draining a healthy member and then losing the suspect leaves the cluster one below its target).
///
/// Both surplus-drain sites ask it: [`LeaderReconciler`]'s surplus drain once per pass, the voter-excluded core retirement before every
/// victim. `replacementsInFlight` is the reconciler's in-flight map, whose entries expire at their replacement ceiling, not the durable
/// allocations, whose uncertain ones have no time limit. `suspectedCores` is [`CoreMembershipSource#suspectedAmong`]: a health hint
/// expires, a confirmed death ends when the member is removed or recovers.
public record SurplusDrainBlock(int replacementsInFlight, Map<NodeId, CoreHealth> suspectedCores) {
    /// What blocks a surplus drain, or none when nothing does.
    public static Option<SurplusDrainBlock> surplusDrainBlock(int replacementsInFlight,
                                                              Map<NodeId, CoreHealth> suspectedCores) {
        return Option.some(new SurplusDrainBlock(replacementsInFlight, Map.copyOf(suspectedCores))).filter(SurplusDrainBlock::blocks);
    }

    /// The union of the suspects read before the members and those read at the gate. The first half keeps a suspect that died in between
    /// and is still counted in the members read; the second keeps a doubt that arrived in between, and is the newer word on both.
    public static Map<NodeId, CoreHealth> suspectedInEither(Map<NodeId, CoreHealth> beforeMembers,
                                                            Map<NodeId, CoreHealth> atGate) {
        var union = new HashMap<>(beforeMembers);

        union.putAll(atGate);

        return union;
    }

    /// The operator's text: what blocks, and which member is suspected or confirmed dead.
    String describe() {
        return Stream.of(inFlightText(),
                         coresText("suspected core member(s) ",
                                   health -> !health.confirmedDead()),
                         coresText("core member(s) confirmed dead, not yet removed: ",
                                   CoreHealth::confirmedDead))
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

    private List<String> coresText(String label, Predicate<CoreHealth> which) {
        var ids = suspectedCores.entrySet()
                                .stream()
                                .filter(entry -> which.test(entry.getValue()))
                                .map(entry -> entry.getKey()
                                                   .id())
                                .sorted()
                                .collect(joining(", "));

        return ids.isEmpty()
               ? List.of()
               : List.of(label + ids);
    }
}
