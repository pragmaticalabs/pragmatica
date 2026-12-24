// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

/// Shared states for the committed-membership tests: a ready leader `L1` (ACTIVE in ring 0, term 1) plus whatever
/// records a test adds.
sealed interface Fixture {
    RingId RING = RingId.ringId(0);
    RingId OTHER_RING = RingId.ringId(1);
    NodeId L1 = node("l1");
    NodeId L2 = node("l2");
    NodeId N = node("n");
    NodeId M = node("m");
    long BOOT = 0xB1L;
    long OTHER_BOOT = 0xB2L;
    long TERM = 1;

    static NodeId node(String id) {
        return NodeId.nodeId(id)
                     .unwrap();
    }

    static NodeRecord record(NodePhase phase, long ep, long boot) {
        return record(phase, ep, boot, RING, 0);
    }

    static NodeRecord record(NodePhase phase, long ep, long boot, RingId ring, long drainSeq) {
        return NodeRecord.nodeRecord(phase, ep, TERM, boot, ring, drainSeq, DrainOutcome.NONE, Option.none(), Set.of());
    }

    /// `L1` is the ready leader at term 1; `others` are the remaining records.
    static MembershipState ledBy(Map<NodeId, NodeRecord> others) {
        var records = new HashMap<>(others);

        records.putIfAbsent(L1, record(NodePhase.ACTIVE, 2, BOOT));

        return MembershipState.membershipState(records,
                                               Set.of(),
                                               Option.some(L1),
                                               TERM,
                                               Map.of(),
                                               Map.of(),
                                               Map.of(),
                                               0,
                                               Map.of(),
                                               Set.of());
    }

    static MembershipState ledBy(NodeId node, NodeRecord record) {
        return ledBy(Map.of(node, record));
    }

    record unused() implements Fixture {}
}
