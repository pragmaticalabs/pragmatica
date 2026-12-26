// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.aether.deployment.membership.ntt.DepartureOutcome;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #4757: a node told that the cluster removed it exits at once, unless its drain already runs: then the departure push is finished and the
/// drain exits the node.
class RefusedIdentityDrainTest {
    private static final NodeId SELF = new NodeId("self");
    private static final Duration BOUND = Duration.ofSeconds(10);
    private static final Duration QUIET = Duration.ofSeconds(1);

    private final AtomicInteger drainExits = new AtomicInteger();
    private final AtomicInteger identityExits = new AtomicInteger();
    private final Promise<DepartureOutcome> push = Promise.promise();
    private final DrainProcedure drain = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                                       () -> {},
                                                                       _ -> {},
                                                                       _ -> push,
                                                                       drainExits::incrementAndGet);
    private final BootTokens tokens = BootTokens.bootTokens(0x1111L);

    @Test
    void refusal_withoutADrain_exitsThroughTheIdentityExit() {
        refuse();

        await().atMost(BOUND).untilAsserted(() -> assertThat(identityExits.get()).isEqualTo(1));
        assertThat(drainExits.get()).isZero();
    }

    @Test
    void refusal_duringTheDeparturePush_doesNotEndTheDrain() {
        drain.initiate(DrainReason.COMMANDED);
        refuse();

        await().during(QUIET)
               .atMost(BOUND)
               .until(() -> identityExits.get() == 0 && drainExits.get() == 0);
        assertThat(drain.state()).as("the push still runs").isEqualTo(DrainProcedure.DrainState.DRAINING);

        push.succeed(DepartureOutcome.COMPLETED);

        await().atMost(BOUND).untilAsserted(() -> assertThat(drainExits.get()).as("the drain exits the node").isEqualTo(1));
        assertThat(identityExits.get()).isZero();
    }

    private void refuse() {
        tokens.onSelfRefused(reason -> SwimAssembly.exitRefusedIdentity(SELF,
                                                                        reason,
                                                                        () -> drain.state() != DrainProcedure.DrainState.INACTIVE,
                                                                        identityExits::incrementAndGet));
        tokens.selfRefused("removed");
    }
}
