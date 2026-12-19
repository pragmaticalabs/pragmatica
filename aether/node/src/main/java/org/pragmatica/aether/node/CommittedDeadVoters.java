// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.lang.Option;


/// O-1219-R, C-RAB-R1.am3: the ONE reader through which the core voter reconciler's remove-first shrink learns of a dead voter. It
/// reads the committed drain ledger's `deadLives` and nothing else: each is a leader two-signal DEAD verdict (SWIM FAULTY plus liveness
/// gone) that `DrainLedgerWriter#gone` commits through consensus on the DEAD edge, so it is never a local suspicion and it survives a
/// leader change. A SWIM-FAULTY voter with no `deadLives` entry is therefore not removed. The ledger's `deadLives` only grows, and a
/// restart mints a fresh NodeId (#1543), so a recorded dead life retires its NodeId for good.
///
/// OBLIGATION (C-RAB-R1.am3): L5c, which deletes `DrainLedgerKey` (C-L5B-1 am.1), moves this reader to the committed membership dead set
/// in the same PR; the compile reference to `DrainLedgerKey` here makes that deletion fail loudly until it does.
public sealed interface CommittedDeadVoters {
    /// The reader over `store`'s committed drain ledger, read afresh on every call.
    public static Supplier<Set<NodeId>> committedDeadVoters(KVStore<AetherKey, AetherValue> store,
                                                           Supplier<Option<MembershipFsm>> membership) {
        return () -> deadTargets(store.getTyped(DrainLedgerKey.INSTANCE, DrainLedger.class), membership.get());
    }

    /// Every target of the committed ledger's `deadLives`; empty while no ledger is committed.
    static Set<NodeId> deadTargets(Option<DrainLedger> ledger, Option<MembershipFsm> membership) {
        return ledger.map(CommittedDeadVoters::targetsOf)
                     .or(Set.of());
    }

    private static Set<NodeId> targetsOf(DrainLedger ledger) {
        return ledger.deadLives()
                     .stream()
                     .map(DeadLife::target)
                     .collect(Collectors.toUnmodifiableSet());
    }

    record unused() implements CommittedDeadVoters {}
}
