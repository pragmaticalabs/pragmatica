// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.node.machine.NodeFsmInput;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;

/// What the rigs' `settle()` waits for (#4655), one test per condition.
class RigSettleTest {
    @Test
    void settle_keepsWaiting_whileAnInputIsQueuedBehindItsBarrier() throws InterruptedException {
        try (var rig = new NodeRig()) {
            rig.enter();
            var stepped = rig.countOf("ConfigChanged");
            var first = new CountDownLatch(1);
            var second = new CountDownLatch(1);
            var third = new CountDownLatch(1);
            rig.gate = first;
            rig.interpreter.deliver(new NodeFsmInput.ConfigChanged("ahead"));
            rig.awaitThat(() -> rig.countOf("ConfigChanged") == stepped + 1);
            var settling = Thread.ofVirtual().start(rig::settle);

            rig.gate = second;
            first.countDown();
            rig.awaitThat(() -> rig.countOf("ConfigChanged") == stepped + 2);
            // the barrier is inside its step, so this input can only land behind it
            rig.interpreter.deliver(new NodeFsmInput.ConfigChanged("behind"));
            rig.gate = third;
            second.countDown();
            rig.awaitThat(() -> rig.countOf("ConfigChanged") == stepped + 3);
            rig.awaitThat(() -> !settling.isAlive() || rig.interpreter.mailboxDepth() > 0);

            assertThat(settling.isAlive()).as("the input behind the barrier is still inside its step").isTrue();

            third.countDown();
            settling.join();
        }
    }

    @Test
    void settle_keepsWaiting_whileAnOutcomeIsOnItsWay() throws InterruptedException {
        try (var rig = new NodeRig()) {
            rig.localOps.asynchronous = true;
            rig.permit(ORDERS).enter();
            var release = new CountDownLatch(1);
            rig.localOps.handOverGate = release;
            rig.goal(ORDERS, SliceGoal.ACTIVE);
            rig.awaitThat(() -> rig.localOps.inFlight.get() == 1);
            var stepped = rig.countOf("ConfigChanged");
            var settling = Thread.ofVirtual().start(rig::settle);
            rig.awaitThat(() -> !settling.isAlive() || rig.countOf("ConfigChanged") >= stepped + 3);

            assertThat(settling.isAlive()).as("the local op's outcome is not handed over yet").isTrue();

            release.countDown();
            settling.join();
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
        }
    }
}
