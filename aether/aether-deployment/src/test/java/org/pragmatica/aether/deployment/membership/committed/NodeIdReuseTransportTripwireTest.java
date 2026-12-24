// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.net.BootTokens;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.N;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.OTHER_BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.RING;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.ledBy;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.record;

/// A-2 (a NodeId is never reused) at the transport. `BootTokens` refuses a reused NodeId only at an observer that saw
/// the old life's token: it is a per-observer guard, and a process started after the old life ended admits the NodeId.
/// So the transport is defence in depth, and the guarantee rests on the leader's guard ([NodeLifecycle#admitStatic]
/// refuses a NodeId with any record). If the first test goes red, the transport no longer refuses a reused NodeId; if
/// the second goes red, `BootTokens` has become durable across observers and this note needs revisiting.
class NodeIdReuseTransportTripwireTest {
    @Test
    void admit_reusedNodeIdAtAnObserverThatSawTheOldLife_isRefused() {
        var observer = BootTokens.bootTokens(0L);

        assertThat(observer.admit(N, BOOT)).as("control: the old life is admitted").isEqualTo(BootTokens.Admission.ADMITTED);
        assertThat(observer.admit(N, OTHER_BOOT)).isEqualTo(BootTokens.Admission.CONFLICT);
        assertThat(observer.admit(N, OTHER_BOOT)).isEqualTo(BootTokens.Admission.RETIRED);
    }

    @Test
    void admit_reusedNodeIdAtAFreshObserver_isAdmittedSoTheLeaderGuardCarriesA2() {
        var freshObserver = BootTokens.bootTokens(0L);
        var leaderWithTombstone = ledBy(Map.of(N, record(NodePhase.FREED, 7, BOOT)));

        assertThat(freshObserver.admit(N, OTHER_BOOT)).isEqualTo(BootTokens.Admission.ADMITTED);
        assertThat(NodeLifecycle.step(leaderWithTombstone, Input.AdmitStatic.admitStatic(N, OTHER_BOOT, RING)))
            .isEqualTo(Transition.unchanged(leaderWithTombstone));
    }
}
