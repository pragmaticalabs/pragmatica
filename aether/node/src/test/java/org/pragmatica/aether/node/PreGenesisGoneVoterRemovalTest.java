// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.ReconcilerGenesisGateTest.Engine;
import org.pragmatica.aether.node.ReconcilerGenesisGateTest.StubKvStore;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DeadLife;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.ReconcilerGenesisGateTest.commit;
import static org.pragmatica.aether.node.ReconcilerGenesisGateTest.deadLives;
import static org.pragmatica.aether.node.ReconcilerGenesisGateTest.died;
import static org.pragmatica.aether.node.ReconcilerGenesisGateTest.genesis;
import static org.pragmatica.aether.node.ReconcilerGenesisGateTest.passes;
import static org.pragmatica.aether.node.ReconcilerGenesisGateTest.reconciler;
import static org.pragmatica.lang.Option.some;

/// C-W1-GENESIS F1e (#4272; genesis-touchpoint addendum 1 §3, md5 e64a2142): the adjacent risk the reconciler's genesis gate
/// does not close, pinned. A legacy SWIM `Gone` committed to the drain ledger before genesis outlives genesis; if the member
/// was in the epoch-0 roster, genesis commits it `ACTIVE`. O-1219-R: a voter is removed only for a life membership has
/// committed dead, so the first gated reconcile after genesis must remove no voter while no `DEPARTED` record is committed.
class PreGenesisGoneVoterRemovalTest {
    private static final NodeId A = NodeId.nodeId("core-a").unwrap();
    private static final NodeId B = NodeId.nodeId("core-b").unwrap();
    private static final NodeId C = NodeId.nodeId("core-c").unwrap();
    private static final NodeId D = NodeId.nodeId("core-d").unwrap();

    @Test
    void preGenesisSwimGone_thenGenesis_theFirstGatedReconcileRemovesNoVoter() {
        var store = new StubKvStore();
        var fsm = MembershipFsm.membershipFsm();
        var engine = new Engine(List.of(A, B, C, D));
        var deadVoters = CommittedDeadVoters.committedDeadVoters(store, () -> some(fsm));
        var reconciler = reconciler(store, engine, 4, Set.of(), deadVoters);

        died(fsm, C, 1L);
        store.put(DrainLedgerKey.INSTANCE, deadLives(DeadLife.deadLife(C, 1L)));
        passes(reconciler);

        assertThat(engine.requested).as("before genesis the gate holds the removal back").isEmpty();

        var genesisTransition = genesis(engine.installed.get());

        assertThat(genesisTransition.state().committedVoters()).as("c is in the epoch-0 roster: genesis commits it ACTIVE")
                                                               .contains(C);

        commit(store, genesisTransition);
        passes(reconciler);

        assertThat(engine.requested).as("O-1219-R: no voter is removed while membership has committed no DEPARTED for it")
                                    .isEmpty();
    }
}
