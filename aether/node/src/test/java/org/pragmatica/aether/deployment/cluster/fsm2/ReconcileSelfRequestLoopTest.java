// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;

/// #3884 F1: a reconcile pass must never request its own successor (ruling-3884-reconcile-self-request). A join held back behind a bound
/// receipt stays pending and is re-evaluated when its blocking fact changes, not on every pass.
///
/// The input order is production's: the receipt commits (the mirror binds the id), an operator removes the directive (Handlers:143, the
/// node has not departed, so the receipt stays), then `NodeJoined`. A seed core and a superseded core are never assigned a directive
/// (J5, M-6), so the held join of such an id has no blocking fact that can change; before the fix each pass queued the next one and the
/// mailbox never drained.
class ReconcileSelfRequestLoopTest {
    private static final long TOKEN = 0x4444L;
    private static final DirectiveReceiptValue CORE_RECEIPT = DirectiveReceiptValue.directiveReceiptValue(ActivationDirectiveValue.CORE);

    /// Activates `world`, commits `core`'s receipt, then its directive, then removes the directive: the receipt binds the id, no directive stands.
    static MbWorld receiptBoundDirectiveRemoved(MbWorld world, NodeId core) {
        var w = world.activate();
        var directive = new ActivationDirectiveKey(core);

        w.h.seed(new DirectiveReceiptKey(core), CORE_RECEIPT);
        w.h.seed(directive, ActivationDirectiveValue.core());
        w.h.seedRemove(directive);
        w.h.drain();

        assertThat(w.h.model().receipts.containsKey(core)).as("precondition: the mirror binds the id").isTrue();
        assertThat(w.present(directive)).as("precondition: the directive is removed").isFalse();

        return w;
    }

    static MbWorld seedCoreAfterDirectiveRemoval(NodeId core) {
        return receiptBoundDirectiveRemoved(MbWorld.worldWithSeeds(Set.of(core), CORE_1, CORE_2, CORE_3), core);
    }

    static MbWorld supersededCoreAfterDirectiveRemoval(NodeId core) {
        return receiptBoundDirectiveRemoved(MbWorld.world(CORE_1, CORE_2, CORE_3)
                                                   .seams(seams -> seams.withSuperseded(Set.of(core))),
                                            core);
    }

    // Red when: a pass requests its own successor (Directory.assignCore, a non-assignable id), so NodeJoined never drains.
    @Test
    void seedCoreUnderABoundReceipt_nodeJoinedDrainsTheMailbox() {
        var core = node("seed-core-10");
        var w = seedCoreAfterDirectiveRemoval(core);

        assertThatCode(() -> w.h.deliver(new ClusterInput.NodeJoined(core, w.admit(core, TOKEN)))).as("the mailbox drains: a pass queues no pass of its own")
                                                                                                    .doesNotThrowAnyException();
        w.h.advanceBySeconds(10);
        assertThat(w.present(new ActivationDirectiveKey(core))).as("a seed core gets no directive").isFalse();
    }

    // Red when: a pass requests its own successor (Directory.assignCore, a non-assignable id), so NodeJoined never drains.
    @Test
    void supersededCoreUnderABoundReceipt_nodeJoinedDrainsTheMailbox() {
        var core = node("superseded-core-11");
        var w = supersededCoreAfterDirectiveRemoval(core);

        assertThatCode(() -> w.h.deliver(new ClusterInput.NodeJoined(core, w.admit(core, TOKEN)))).as("the mailbox drains: a pass queues no pass of its own")
                                                                                                    .doesNotThrowAnyException();
        w.h.advanceBySeconds(10);
        assertThat(w.present(new ActivationDirectiveKey(core))).as("a superseded core gets no directive").isFalse();
    }

    // Red when: the pass that re-evaluates a released join requests its own successor (Directory.assignCore, a non-assignable id): the retirement's
    // removal of the receipt wakes the held-back join, the join's evaluation withholds the issue (a seed core gets no directive) and so changes nothing a later pass reads.
    @Test
    void seedCoreWhoseReceiptIsRetired_theWakePassQueuesNoSuccessor() {
        var core = node("seed-core-15");
        var w = heldBehindARetirement(MbWorld.worldWithSeeds(Set.of(core), CORE_1, CORE_2, CORE_3), core);

        assertThat(retire(w)).as("the wake pass queues no pass of its own").isZero();
        assertThat(w.h.model().pendingJoins.containsKey(core)).as("the wake pass released the join").isFalse();
        assertThat(w.present(new ActivationDirectiveKey(core))).as("a seed core gets no directive").isFalse();
    }

    // Red when: as above, for a superseded id.
    @Test
    void supersededCoreWhoseReceiptIsRetired_theWakePassQueuesNoSuccessor() {
        var core = node("superseded-core-16");
        var w = heldBehindARetirement(MbWorld.world(CORE_1, CORE_2, CORE_3).seams(seams -> seams.withSuperseded(Set.of(core))), core);

        assertThat(retire(w)).as("the wake pass queues no pass of its own").isZero();
        assertThat(w.h.model().pendingJoins.containsKey(core)).as("the wake pass released the join").isFalse();
        assertThat(w.present(new ActivationDirectiveKey(core))).as("a superseded core gets no directive").isFalse();
    }

    /// The production order of the only input that holds a join behind a receipt and then removes the receipt (DepartureFlow:362, Directory:155-163): the id
    /// is DEPARTED with its receipt and directive standing, the operator removes the directive (R-4.3.3 submits the retirement of record and receipt, and it
    /// is in flight), and the same process rejoins (J3) before the retirement commits. The join is held behind the receipt until the retirement lands.
    static MbWorld heldBehindARetirement(MbWorld world, NodeId core) {
        var directive = new ActivationDirectiveKey(core);

        world.record(core, DepartureState.DEPARTED, 1L, TOKEN, DepartureCause.NODE_REMOVED).directive(core, ActivationDirectiveValue.core());
        world.h.seedQuietly(new DirectiveReceiptKey(core), CORE_RECEIPT);
        world.h.holdKinds = Set.of(SubmitKind.CLEANUP, SubmitKind.DIRECTIVE_REMOVAL, SubmitKind.ADMISSION);
        var w = world.activate();

        w.h.seedRemove(directive);
        w.h.drain();
        assertThat(w.h.submits(SubmitKind.DIRECTIVE_REMOVAL)).as("precondition: R-4.3.3 submitted the retirement, and it is in flight").hasSize(1);
        w.h.deliver(new ClusterInput.NodeJoined(core, w.admit(core, TOKEN)));
        w.h.advanceBySeconds(10);
        assertThat(w.h.model().pendingJoins.containsKey(core)).as("precondition: the rejoin is pending").isTrue();
        assertThat(w.h.model().receipts.containsKey(core)).as("precondition: the receipt binds the id").isTrue();
        assertThat(w.present(directive)).as("precondition: no directive stands").isFalse();

        return w;
    }

    /// The retirement commits (the operator's removal of the departed id's directive, the unit's removal of its receipt) and the mailbox drains: the
    /// requests the PASSES made while it drained.
    static long retire(MbWorld w) {
        var removal = w.h.submits(SubmitKind.DIRECTIVE_REMOVAL).getFirst();

        w.h.settle(removal, w.h.applyHeld(removal.correlationId()));

        return ReconcileSelfRequestEnforcerTest.successorsOfThePassesRun(w);
    }

    // Red when: the fix drains the mailbox by dropping the held join, so the receipt's retirement (Handlers:150) never issues it.
    @Test
    void heldBackCoreJoin_isIssuedAfterItsReceiptIsRetired() {
        var core = node("held-core-12");
        var w = heldBehindARetirement(MbWorld.world(CORE_1, CORE_2, CORE_3), core);
        var directive = new ActivationDirectiveKey(core);

        assertThat(w.present(directive)).as("held back: a receipt binds the id, so nothing is issued").isFalse();

        retire(w);

        assertThat(w.present(directive)).as("the receipt's retirement releases the held join: its directive is issued").isTrue();
        assertThat(w.h.model().receipts.containsKey(core)).as("the issue binds the id again").isTrue();
    }

    // Red when: a pass re-evaluates a held-back join (Joins.retryPending): the evaluation re-adds the core to `joined`, which the test removed
    // after the join was held. Control: a join that is NOT held back (its directive is in flight) is re-evaluated by the same pass.
    @Test
    void aPassDoesNotReEvaluateAHeldBackJoin_butDoesReEvaluateAnInFlightOne() {
        var held = node("held-core-13");
        var inFlight = node("inflight-core-14");
        var w = receiptBoundDirectiveRemoved(MbWorld.world(CORE_1, CORE_2, CORE_3), held);

        w.h.deliver(new ClusterInput.NodeJoined(held, w.admit(held, TOKEN)));
        w.h.step(new ClusterInput.NodeJoined(inFlight, w.admit(inFlight, TOKEN + 1)));
        assertThat(w.h.model().pendingJoins.containsKey(held)).as("precondition: the held join is pending").isTrue();
        assertThat(w.h.model().pendingJoins.containsKey(inFlight)).as("precondition: the in-flight join is pending").isTrue();
        w.h.model().joined = w.h.model().joined.remove(held).remove(inFlight);

        w.h.step(new ClusterInput.Reconcile());

        assertThat(w.h.model().joined.contains(inFlight)).as("control: the pass re-evaluated the join that is not held back").isTrue();
        assertThat(w.h.model().joined.contains(held)).as("the pass left the held-back join alone: its blocking fact did not change").isFalse();
    }
}
