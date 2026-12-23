// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #3771: an observed row and a route row that a retired worker's last write commits AFTER its C17b removed the unit. No record is left, so
/// neither C17b nor the traffic feed's departed filter reaches them, and with no roster the absence backstop cannot judge the node. The stale
/// instance-row sweep removes them on the next pass.
class StaleInstanceRowTest {
    private static final long TOKEN = 0x4444L;
    private static final NodeId WORKER = node("worker-1");
    private static final SliceObservedKey ROW = new SliceObservedKey(WORKER, ORDERS);
    private static final NodeRoutesKey ROUTES = new NodeRoutesKey(WORKER, ORDERS);

    private static MbWorld world() {
        var w = MbWorld.world(CORE_1)
                       .seams(seams -> seams.withCoreView(Option.some(Set.of(CORE_1))));

        w.admit(WORKER, TOKEN);

        return w.community("c1", 5, CommunityState.ACTIVE)
                .directive(WORKER, Fixtures.worker("c1"))
                .activate();
    }

    private static void ticks(MbWorld w) {
        w.h.drain();
        w.h.advance(w.h.settings.timing().tick() * 3);
        w.h.drain();
    }

    /// The worker left and its record, directive and rows are retired.
    private static MbWorld retired() {
        var w = world();

        w.h.deliver(new ClusterInput.WorkerLeave(WORKER));
        ticks(w);
        assertThat(w.recordOf(WORKER).isPresent()).as("control: the record is retired").isFalse();
        w.h.clearLog();

        return w;
    }

    private static void lateRows(MbWorld w) {
        w.h.seed(ROUTES, new NodeRoutesValue(List.of(), Epoch.ZERO));
        new NodeSim(w.h, WORKER, process(TOKEN)).writes(ORDERS, SliceObservedState.ACTIVE, gen(1));
        assertThat(List.of(w.present(ROW), w.present(ROUTES))).as("control: the late rows committed").containsExactly(true, true);
    }

    // Red when: nothing removes the rows of a node that has no record (the sweep is not called from the pass, or leaves out either row kind).
    @Test
    void lateRowsOfARetiredWorker_areRemovedByTheNextPasses() {
        var w = retired();

        lateRows(w);
        ticks(w);

        assertThat(List.of(w.present(ROW), w.present(ROUTES))).as("the late observed row and route row are swept").containsExactly(false, false);
        assertThat(w.recordOf(WORKER).isPresent()).as("no departure is inferred for it").isFalse();
    }

    // Red when: the sweep takes the rows of a live node whose directive is not committed yet.
    @Test
    void rowsOfAnUndirectedNodeThatIsAlive_stay() {
        var w = retired();

        w.refreshSeams(seams -> seams.withLocalAlive(Option.some(Set.of(CORE_1, WORKER))));
        lateRows(w);
        ticks(w);

        assertThat(w.h.submits(SubmitKind.STALE_INSTANCE_ROW)).isEmpty();
        assertThat(List.of(w.present(ROW), w.present(ROUTES))).containsExactly(true, true);
    }

    // Red when: the sweep takes the rows of a node that still holds a goal (the absence backstop judges that node).
    @Test
    void rowsOfANodeWithAGoal_stay() {
        var w = retired();

        w.h.seed(new SliceDesiredKey(WORKER, ORDERS), desired(SliceGoal.ACTIVE, gen(1)));
        lateRows(w);
        ticks(w);

        assertThat(w.h.submits(SubmitKind.STALE_INSTANCE_ROW)).isEmpty();
        assertThat(w.present(ROW)).isTrue();
    }

    // Red when: the sweep takes the rows of a node membership has joined and J5 has not directed yet.
    @Test
    void rowsOfAJoinedNode_stay() {
        var w = retired();

        w.h.policy = FsmHarness.SettlePolicy.HOLD;
        w.h.deliver(new ClusterInput.WorkerJoin(WORKER, w.admit(WORKER, TOKEN)));
        lateRows(w);
        ticks(w);

        assertThat(w.present(new ActivationDirectiveKey(WORKER))).as("control: not directed yet").isFalse();
        assertThat(w.h.submits(SubmitKind.STALE_INSTANCE_ROW)).isEmpty();
    }

    // Red when: the gate on the wired core view is dropped (an unwired membership would read every node as gone).
    @Test
    void anUnwiredCoreView_sweepsNothing() {
        var w = retired();

        w.refreshSeams(seams -> seams.withCoreView(Option.none()));
        lateRows(w);
        ticks(w);

        assertThat(w.h.submits(SubmitKind.STALE_INSTANCE_ROW)).isEmpty();
        assertThat(w.present(ROW)).isTrue();
    }
}
