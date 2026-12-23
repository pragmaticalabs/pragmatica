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
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.MbWorld.C;
import static org.pragmatica.aether.deployment.cluster.fsm2.MbWorld.GOV;
import static org.assertj.core.api.Assertions.assertThat;


/// #3771: a route row that a retired worker's last write commits AFTER its C17b removed the unit, with no observed row beside it. No record is
/// left, so C17b does not reach it; the absence backstop judges the node by the row alone, as it does for an observed row: same evidence (in no
/// roster and not locally alive), same bound (`workerRemoval`), same exact-value removal.
class LateRouteRowBackstopTest {
    private static final NodeId WORKER = node("worker-1");
    private static final NodeId PEER = node("worker-2");
    private static final NodeRoutesKey ROUTES = new NodeRoutesKey(WORKER, ORDERS);
    private static final NodeRoutesValue LATE = new NodeRoutesValue(List.of(), Epoch.ZERO);
    private static final NodeRoutesValue FRESH = new NodeRoutesValue(List.of(), Epoch.epoch(1L, 1L, 1L));
    private static final long MS = 1_000_000L;
    private static final long BOUND = bounds().workerRemoval();

    private static void ticks(MbWorld w) {
        w.h.drain();
        w.h.advance(w.h.settings.timing().tick() * 3);
        w.h.drain();
    }

    /// The worker left and its record, directive and rows are retired; its peer stays in the roster, so absence can be judged.
    private static MbWorld retired() {
        var w = MbWorld.world(CORE_1);

        w.admit(CORE_1, 0x1111L);
        w.workers(C, 5, Set.of(WORKER, PEER), WORKER, PEER).activate();
        w.announce(C, GOV, WORKER, PEER);
        w.refreshSeams(seams -> seams.withLocalAlive(Option.some(Set.of(PEER))));
        w.h.deliver(new ClusterInput.WorkerLeave(WORKER));
        w.announce(C, GOV, PEER);
        ticks(w);
        assertThat(w.recordOf(WORKER).isPresent()).as("control: the record is retired").isFalse();
        assertThat(w.present(new ActivationDirectiveKey(WORKER))).as("control: so is the directive").isFalse();
        w.h.clearLog();

        return w;
    }

    private static long lateRoute(MbWorld w) {
        w.h.seed(ROUTES, LATE);
        w.h.drain();
        assertThat(w.present(ROUTES)).as("control: the late route row committed").isTrue();

        return w.h.monoNs;
    }

    private static void until(MbWorld w, long targetNs, Set<NodeId> alive) {
        w.evolveUntil(targetNs, C, GOV, alive, List.of(PEER));
    }

    private static long pastTheBound(MbWorld w, long since) {
        return since + BOUND + 3 * w.h.settings.timing().tick() * MS;
    }

    // Red when: the clock of the worker's earlier absence outlives its rows; its next row would be removed at once, whatever the bound.
    @Test
    void aWorkerThatHoldsNothing_keepsNoAbsenceClock() {
        var w = retired();

        assertThat(w.since(WORKER)).isEqualTo(Option.none());
        var written = lateRoute(w);
        ticks(w);

        assertThat(w.since(WORKER).or(0L)).as("the clock of the late row starts with the row").isGreaterThanOrEqualTo(written);
    }

    // Red when: a node that holds only a route row is no candidate of the backstop (its row stays for good), or the row goes before the bound.
    @Test
    void lateRouteRowOfARetiredWorker_isRemovedAfterTheBound_notBefore() {
        var w = retired();
        var since = lateRoute(w);

        until(w, since + BOUND - MS, Set.of(PEER));
        assertThat(w.present(ROUTES)).as("within the bound the row stays").isTrue();
        until(w, pastTheBound(w, since), Set.of(PEER));
        ticks(w);

        assertThat(w.present(ROUTES)).as("the late route row is gone after the bound").isFalse();
    }

    // Red when: the backstop takes the route row of a live node no roster lists and no directive names yet (absence evidence dropped).
    @Test
    void routeRowOfAJoiningNode_staysPastTheBound() {
        var w = retired();

        w.refreshSeams(seams -> seams.withLocalAlive(Option.some(Set.of(PEER, WORKER))));
        var since = lateRoute(w);

        until(w, pastTheBound(w, since), Set.of(PEER, WORKER));
        ticks(w);

        assertThat(w.inferred()).as("no departure is inferred for a live node").isEmpty();
        assertThat(w.present(ROUTES)).isTrue();
    }

    // Red when: a new leader inherits the absence its predecessor measured, or judges before its own bound has passed.
    @Test
    void routeRow_afterALeaderChange_waitsForTheNewLeadersBound() {
        var w = retired();
        var since = lateRoute(w);

        until(w, since + BOUND - MS, Set.of(PEER));
        w.h.deliver(new ClusterInput.Deactivate());
        w.h.commitLeader(FsmHarness.SELF, 2L);
        w.h.deliver(new ClusterInput.Activate());
        var elected = w.h.monoNs;

        until(w, elected + BOUND - MS, Set.of(PEER));
        assertThat(w.present(ROUTES)).as("the new leader measures its own absence").isTrue();
        until(w, pastTheBound(w, elected), Set.of(PEER));
        ticks(w);

        assertThat(w.present(ROUTES)).isFalse();
    }

    // Red when: the removal does not expect the value it read (the row a returning node writes meanwhile is removed).
    @Test
    void routeRowRewrittenBetweenReadAndRemoval_stays() {
        var w = retired();
        var since = lateRoute(w);

        w.h.holdKinds = Set.of(SubmitKind.CLEANUP);
        until(w, pastTheBound(w, since), Set.of(PEER));
        ticks(w);
        var held = w.h.submits(SubmitKind.CLEANUP);

        assertThat(held).as("control: the removal is in flight").isNotEmpty();
        assertThat(w.present(ROUTES)).as("control: not applied yet").isTrue();
        w.h.seed(ROUTES, FRESH);
        w.h.settleHeld(held.getFirst(), w.h.applyHeld(held.getFirst().correlationId()));

        assertThat(w.stored(ROUTES)).as("the fresh row wins").isEqualTo(Option.some((AetherValue) FRESH));
    }
}
