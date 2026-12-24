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


/// O-1219-R, C-RAB-R1.am3 and am5: the ONE reader through which the core voter reconciler's remove-first shrink learns of a dead voter.
/// The TRIGGER is the committed drain ledger's `deadLives` and nothing else: each is a leader two-signal DEAD verdict (SWIM FAULTY plus
/// liveness gone) that `DrainLedgerWriter#gone` commits through consensus on the DEAD edge, so it is never a local suspicion and it
/// survives a leader change. A SWIM-FAULTY voter with no `deadLives` entry is therefore not removed.
///
/// C-RAB-R1.am5: a recorded dead life does NOT retire its NodeId. The ledger's `deadLives` only grows, but a SWIM refutation at a higher
/// incarnation re-admits the SAME NodeId out of DEAD (`MembershipFsm`, DEAD to OBSERVED). So a committed DeadLife(c, i) applies only while
/// membership, read now, holds c Dead at a life of at least i (the `DrainLedgerWriter#heldDead` pattern). The membership read only VETOES a
/// committed life; a Dead verdict with no committed life never yields a target. The reconciler reads this one set for both of its uses,
/// the remove-first trigger and the ready filter, so a refuted, READY voter is neither removed nor kept out of the roster. No membership
/// state machine yet holds nothing Dead: every committed life is vetoed, nothing is removed first, and the heal of a dead voter falls back
/// to the add-first path, which removes a voter only on `failed` evidence.
///
/// OBLIGATION (C-RAB-R1.am3): L5c, which deletes `DrainLedgerKey` (C-L5B-1 am.1), moves this reader to the committed membership dead set
/// in the same PR; the compile reference to `DrainLedgerKey` here makes that deletion fail loudly until it does.
public sealed interface CommittedDeadVoters {
    /// The reader over `store`'s committed drain ledger, vetoed by `membership`; both are read afresh on every call.
    public static Supplier<Set<NodeId>> committedDeadVoters(KVStore<AetherKey, AetherValue> store,
                                                            Supplier<Option<MembershipFsm>> membership) {
        return () -> deadTargets(store.getTyped(DrainLedgerKey.INSTANCE, DrainLedger.class), membership.get());
    }

    /// Every target of the committed ledger's `deadLives` that `membership` still holds Dead at a life of at least the committed one; empty
    /// while no ledger is committed or no membership state machine exists.
    static Set<NodeId> deadTargets(Option<DrainLedger> ledger, Option<MembershipFsm> membership) {
        return ledger.map(committed -> heldTargets(committed, membership))
                     .or(Set.of());
    }

    private static Set<NodeId> heldTargets(DrainLedger ledger, Option<MembershipFsm> membership) {
        return ledger.deadLives()
                     .stream()
                     .filter(life -> heldDead(membership, life))
                     .map(DeadLife::target)
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// Whether `membership` holds the life's target Dead at a life of at least the committed one (am5's veto, `DrainLedgerWriter#heldDead`).
    private static boolean heldDead(Option<MembershipFsm> membership, DeadLife life) {
        return membership.flatMap(fsm -> fsm.deadLifeOf(life.target()))
                         .filter(dead -> dead >= life.incarnation())
                         .isPresent();
    }

    record unused() implements CommittedDeadVoters {}
}
