// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

/// The core membership read over committed node records (membership W1 L8b, ruling C-L8-1), pure over the records map.
///
/// Invariant `CountedEqualsCommittedActiveCores`: a node is counted exactly when its record is a `CORE`-role voter, that
/// is [NodePhase#isVoter] (`ACTIVE` or `DRAINING`). `RESERVED`, `PROVISIONING`, `ADMITTED`, `DEPARTED`, `TERMINATED`,
/// `FREED` and the wire sentinel `UNKNOWN` are never counted.
///
/// Ring: the discriminator is the record's `role` alone. Wave 1 writes only core-default records (no community), which sit
/// on the global ring, the ring [MembershipState#readView] reads; a community record is not a Wave 1 core record.
public final class RecordBackedMembership {
    private RecordBackedMembership() {}

    /// The ids whose record is a `CORE`-role voter: the committed counted-core set.
    public static Set<NodeId> coreMembers(Map<NodeId, NodeRecordValue> records) {
        return idsWhere(records, record -> isCore(record) && isVoter(record));
    }

    /// The ids that have a `CORE` record in any phase: the nodes whose role the records, not the local state machine, decide.
    public static Set<NodeId> coreRecordIds(Map<NodeId, NodeRecordValue> records) {
        return idsWhere(records, RecordBackedMembership::isCore);
    }

    private static Set<NodeId> idsWhere(Map<NodeId, NodeRecordValue> records,
                                        Predicate<NodeRecordValue> test) {
        return records.entrySet()
                      .stream()
                      .filter(entry -> test.test(entry.getValue()))
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean isCore(NodeRecordValue record) {
        return record.role() == NodeRecordRole.CORE;
    }

    private static boolean isVoter(NodeRecordValue record) {
        return committedPhase(record.phase()).map(NodePhase::isVoter)
                                             .or(false);
    }

    private static Option<NodePhase> committedPhase(org.pragmatica.aether.slice.kvstore.NodePhase wire) {
        return switch (wire) {
            case RESERVED -> Option.some(NodePhase.RESERVED);
            case PROVISIONING -> Option.some(NodePhase.PROVISIONING);
            case ADMITTED -> Option.some(NodePhase.ADMITTED);
            case ACTIVE -> Option.some(NodePhase.ACTIVE);
            case DRAINING -> Option.some(NodePhase.DRAINING);
            case DEPARTED -> Option.some(NodePhase.DEPARTED);
            case TERMINATED -> Option.some(NodePhase.TERMINATED);
            case FREED -> Option.some(NodePhase.FREED);
            case UNKNOWN -> Option.none();
        };
    }
}
