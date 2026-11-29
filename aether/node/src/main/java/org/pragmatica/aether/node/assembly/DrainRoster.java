// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Set;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.NodeId;


/// The leader's reads an ACCEPT carries (#3413 P11a, NLR's disruption-budget inputs): the installed voters and the cores the membership
/// state machine counts. Both are read on every call, so a re-run of a lost race judges the current electorate.
///
/// The role is a marked guess: a target is a CORE when it is a voter or a counted core, otherwise a WORKER, to which the budget does not
/// apply. A provisioned core that is neither a voter nor counted reads as a WORKER here; the route's own role check (NLR) still runs first,
/// and moving that check into the writer is P11a B5. What would settle it: a committed activation role the writer can read.
record DrainRoster(Supplier<Set<NodeId>> voters, Supplier<Set<NodeId>> counted) {
    static DrainRoster drainRoster(Supplier<Set<NodeId>> voters, Supplier<Set<NodeId>> counted) {
        return new DrainRoster(voters, counted);
    }

    Budget budget() {
        return Budget.budget(voters.get(), counted.get());
    }

    TargetRole roleOf(NodeId target) {
        return voters.get()
                     .contains(target) || counted.get()
                                                 .contains(target)
               ? TargetRole.CORE
               : TargetRole.WORKER;
    }
}
