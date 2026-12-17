// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.pragmatica.aether.deployment.cluster.fsm.ClusterDeploymentState;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentState;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.Shutdown;
import org.pragmatica.statemachine.FsmTestHarness;

/// #4046: the end of every test in this module ends the lifetime of every FSM that test created, by the production path.
///
/// Both FSMs of this module (the cluster and the node deployment FSM) arm their timers on a lifetime that only their own stop ends:
/// the cluster FSM's `Active` on its entry's lifetime (ended when a successor's CAS wins), the node FSM on its context's lifetime
/// (ended by `Stopped.onEntry`). No test ended its FSM, so a timer that re-arms itself (the 1 s, 2 s and 5 s reconcile and retry
/// timers) outlived its test and fired inside a later one, where it logged an ERROR into that test's log capture (#3993, #4046).
/// Production stops both FSMs with `Shutdown`; this extension dispatches it to each harness the test built, which is the transition
/// that ends the lifetime.
///
/// Registered for the whole module by `META-INF/services` plus `junit-platform.properties` (autodetection), so a test class added
/// later is covered without opting in. The membership FSM's harnesses are not ended: `MembershipState` arms no timer (it never
/// touches a lifetime) and its event type has no `Shutdown`, so there is nothing to end. A new FSM state type that arms timers
/// must be added to [#armsTimers].
public final class EndsFsmLifetimes implements BeforeEachCallback, AfterEachCallback {
    @Override
    public void beforeEach(ExtensionContext context) {
        FsmTestHarness.beginScope();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void afterEach(ExtensionContext context) {
        FsmTestHarness.endScope()
                      .stream()
                      .filter(EndsFsmLifetimes::armsTimers)
                      .forEach(harness -> ((FsmTestHarness<?, ClusterFsmEvent>) harness).dispatch(new Shutdown()));
    }

    private static boolean armsTimers(FsmTestHarness<?, ?> harness) {
        return harness.state() instanceof ClusterDeploymentState || harness.state() instanceof NodeDeploymentState;
    }
}
