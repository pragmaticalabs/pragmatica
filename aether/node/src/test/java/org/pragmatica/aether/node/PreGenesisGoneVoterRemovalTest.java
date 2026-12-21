// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Disabled;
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
///
/// RED today (ticket o9vup61h15gi): the legacy drain-ledger path removes c. Filed as #4278 against the L7 `ConfirmedFailure`
/// cutover, not against genesis. The real test is `@Disabled` under #4278 with its body unchanged. Two enabled tripwires sit
/// beside it: a behavioural one asserting the removal of c today (red once #4278 is fixed), and a structural one keeping the
/// disabled test from being renamed away or losing its issue reference unnoticed.
class PreGenesisGoneVoterRemovalTest {
    private static final NodeId A = NodeId.nodeId("core-a").unwrap();
    private static final NodeId B = NodeId.nodeId("core-b").unwrap();
    private static final NodeId C = NodeId.nodeId("core-c").unwrap();
    private static final NodeId D = NodeId.nodeId("core-d").unwrap();
    private static final String DISABLED_TEST = "preGenesisSwimGone_thenGenesis_theFirstGatedReconcileRemovesNoVoter";
    private static final String ISSUE = "#4278";

    /// TRIPWIRE for #4278: the disabled O-1219-R test still exists under its name, is still a `@Test`, and is `@Disabled` with a
    /// reason citing #4278. When #4278 is fixed (the L7 `ConfirmedFailure` cutover), enable that test and delete this one.
    @Test
    void disabledRemovalTest_isPinnedTo4278_existsAndCarriesDisabledCitingTheIssue() {
        var named = Arrays.stream(PreGenesisGoneVoterRemovalTest.class.getDeclaredMethods())
                          .filter(method -> method.getName().equals(DISABLED_TEST))
                          .toList();

        assertThat(named).as("TRIPWIRE %s: the disabled test %s still exists", ISSUE, DISABLED_TEST)
                         .hasSize(1);

        Method disabledTest = named.getFirst();

        assertThat(disabledTest.isAnnotationPresent(Test.class)).as("TRIPWIRE %s: %s is still a @Test", ISSUE, DISABLED_TEST)
                                                                 .isTrue();
        assertThat(disabledTest.isAnnotationPresent(Disabled.class)).as("TRIPWIRE %s: %s carries @Disabled", ISSUE, DISABLED_TEST)
                                                                     .isTrue();
        assertThat(disabledTest.getAnnotation(Disabled.class).value()).as("TRIPWIRE %s: the @Disabled reason of %s cites %s",
                                                                          ISSUE,
                                                                          DISABLED_TEST,
                                                                          ISSUE)
                                                                      .contains(ISSUE);
    }

    /// TRIPWIRE for #4278, behavioural (v4272b F-D): what the legacy path does TODAY. The pre-genesis drain-ledger `Gone`
    /// outlives genesis and the first gated reconcile after it removes voter c. When this goes red, #4278 is fixed: enable the
    /// disabled test and delete both tripwires.
    @Test
    void legacyDrainLedgerGone_removesVoterCAfterGenesisToday_untilTheFixFor4278() {
        var store = new StubKvStore();
        var fsm = MembershipFsm.membershipFsm();
        var engine = new Engine(List.of(A, B, C, D));
        var reconciler = reconciler(store, engine, 4, Set.of(), CommittedDeadVoters.committedDeadVoters(store, () -> some(fsm)));

        died(fsm, C, 1L);
        store.put(DrainLedgerKey.INSTANCE, deadLives(DeadLife.deadLife(C, 1L)));
        passes(reconciler);
        commit(store, genesis(engine.installed.get()));
        passes(reconciler);

        assertThat(engine.requested).as("TRIPWIRE %s: the legacy drain-ledger Gone removes c after genesis today; if this fails,"
                                        + " %s is fixed: enable %s and delete the tripwires",
                                        ISSUE,
                                        ISSUE,
                                        DISABLED_TEST)
                                    .anySatisfy(roster -> assertThat(roster).doesNotContain(C));
    }

    @Disabled("#4278: the legacy drain-ledger Gone removes a genesis-ACTIVE voter with no committed DEPARTED (O-1219-R); enable at the L7 ConfirmedFailure cutover")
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
