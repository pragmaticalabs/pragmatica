// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.node;

/// #3884 F1, the enforcer (ruling-3884-reconcile-self-request): `Reconcile.request` called while a pass runs throws unless the call carries
/// an Edge. The enabled test pins today's behaviour (no throw); the real assertion is `@Disabled` beside it, for the fix to enable.
///
/// The scenario is a pass that requests with no edge: a seed core whose join is held behind a bound receipt (Directory.assignCore,
/// J5). `NodeJoined` is stepped alone, outside a pass (its request is legal); then one `Reconcile` is stepped, and it requests inside the pass.
class ReconcileSelfRequestEnforcerTest {
    private static final long TOKEN = 0x4444L;

    private static long successorsQueued(MbWorld w) {
        return w.h.effects(ClusterEffect.Enqueue.class)
                  .stream()
                  .filter(enqueue -> enqueue.input() instanceof ClusterInput.Reconcile)
                  .count();
    }

    /// The seed core's join is pending behind its receipt and the pass that NodeJoined queued has not run yet.
    private static MbWorld joinedOutsideAPass(NodeId core) {
        var w = ReconcileSelfRequestLoopTest.seedCoreAfterDirectiveRemoval(core);

        w.h.step(new ClusterInput.NodeJoined(core, w.admit(core, TOKEN)));

        return w;
    }

    // TRIPWIRE: asserts today's behaviour. Red when the enforcer lands: then delete this test and enable
    // aRequestInsideAPassWithoutAnEdge_throws.
    @Test
    void aRequestInsideAPassWithoutAnEdge_isNotRefusedToday() {
        var w = joinedOutsideAPass(node("seed-core-20"));
        var before = successorsQueued(w);

        assertThatCode(() -> w.h.step(new ClusterInput.Reconcile())).as("TRIPWIRE: the enforcer is in. Delete this test and enable "
                                                                        + "ReconcileSelfRequestEnforcerTest#aRequestInsideAPassWithoutAnEdge_throws")
                                                                    .doesNotThrowAnyException();
        assertThat(successorsQueued(w) - before).as("control: the pass queued its own successor (Directory.assignCore), so the request ran inside the pass")
                                                .isEqualTo(1);
    }

    @Disabled("enable with the Edge enforcer (#3884 lane B): Reconcile.request inside Reconcile.run without an Edge must throw. "
              + "The exception type is a guess (IllegalStateException): adjust it to the one the enforcer throws")
    @Test
    void aRequestInsideAPassWithoutAnEdge_throws() {
        var w = joinedOutsideAPass(node("seed-core-21"));

        assertThatThrownBy(() -> w.h.step(new ClusterInput.Reconcile())).as("a pass that requests with no Edge is refused")
                                                                        .isInstanceOf(IllegalStateException.class);
    }
}
