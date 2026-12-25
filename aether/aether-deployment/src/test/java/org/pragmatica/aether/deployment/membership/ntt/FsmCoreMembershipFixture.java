// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.Map;

import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;

/// Test fixture: a [`CoreMembershipSource`] over a test's real [`MembershipFsm`], with the same projection the node
/// assembly's production adapter (`TopologyAssembly.fsmBacked`) uses — core members from `coreCountedMembers`, all
/// members from `countedMembers`, ages from `memberAgeMs`, suspected cores from `coreHealth`. Reconciler tests keep driving the FSM; only construction
/// goes through the seam (membership W1 L8a).
public interface FsmCoreMembershipFixture {
    static CoreMembershipSource fsmCoreMembership(MembershipFsm fsm) {
        return CoreMembershipSource.coreMembershipSource(fsm::coreCountedMembers,
                                                         fsm::countedMembers,
                                                         fsm::memberAgeMs,
                                                         () -> suspectedCores(fsm));
    }

    /// The suspected cores of `fsm` now, by the production projection.
    static Map<NodeId, CoreHealth> suspectedCores(MembershipFsm fsm) {
        return CoreMembershipSource.suspectedAmong(fsm.coreHealth());
    }
}
