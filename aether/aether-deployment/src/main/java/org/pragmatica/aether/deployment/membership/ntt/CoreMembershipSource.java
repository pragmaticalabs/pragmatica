// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// The membership reads [`LeaderReconciler`] consults, behind one narrow seam (membership W1 L8a, ruling C-L8-1), so the
/// reconciler names no concrete membership component. Every read is a live supplier, evaluated per call.
///
/// - `coreMembers`: the counted CORE member set (MEMBER + SUSPECT, CORE role only), the counting denominator for the
///   deficit, quorum-safety and in-flight fulfillment reads.
/// - `allMembers`: the role-blind counted member set, the drain-victim liveness pool. Its worker half stays on the local
///   membership state machine (Q7).
/// - `memberAgeMs`: time since first reachability evidence for `id`; empty for an untracked id. Stays on local
///   reachability evidence (Q3).
/// - `suspectedCores`: the counted CORE members in doubt now ([`#suspectedAmong`]). A suspicion expires with its hint, unlike the raw
///   SUSPECT state, so one that nothing renews stops blocking a surplus drain (#1055); a confirmed death stays until the member leaves
///   the count or recovers.
///
/// The node assembly builds the production instance from the local membership state machine; L7 swaps that one object.
public record CoreMembershipSource(Supplier<Set<NodeId>> coreMembers,
                                   Supplier<Set<NodeId>> allMembers,
                                   Function<NodeId, Option<Long>> memberAgeMs,
                                   Supplier<Map<NodeId, CoreHealth>> suspectedCores) {
    public static CoreMembershipSource coreMembershipSource(Supplier<Set<NodeId>> coreMembers,
                                                            Supplier<Set<NodeId>> allMembers,
                                                            Function<NodeId, Option<Long>> memberAgeMs,
                                                            Supplier<Map<NodeId, CoreHealth>> suspectedCores) {
        return new CoreMembershipSource(coreMembers, allMembers, memberAgeMs, suspectedCores);
    }

    /// The members of one `MembershipFsm.coreHealth` sample that are in doubt, each with what is known about it.
    public static Map<NodeId, CoreHealth> suspectedAmong(Map<NodeId, CoreHealth> sample) {
        return sample.entrySet()
                     .stream()
                     .filter(entry -> entry.getValue()
                                           .inDoubt())
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
