// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Wave 1 RT tripwire for the quorum-loss signal source (spec `rabia.md` row 48, departure of the external SWIM and
/// leader-slot cluster-state notification in favor of Rabia's own ballot-independent `VoterHeartbeat`
/// `ConsensusQuorumMonitor`). Today `RabiaEngine.clusterState` routes a PASSIVE `ClusterStateNotification` to
/// `pauseForQuorumLoss`. The ENABLED test pins that; the `@Disabled` twin carries the assertion lane RJ1 enables when the
/// pause comes from `ClusterQuorumLost(qseq)` only. Other tests drive PASSIVE as a control (`LifecycleTripwireTest`,
/// `RabiaEnginePauseResumeTest`, `LifecycleGoldenTranscriptTest`); none of them names RJ1 or has a twin, so a flip there
/// would be an unexplained red rather than a named edit.
class QuorumSignalSourceTripwireTest {
    private LifecycleRig rig;

    @AfterEach
    void tearDown() {
        if (rig != null) {
            rig.stop();
        }
    }

    @Test
    void passiveClusterStateNotification_pausesTheEngine_pinsCurrentBehaviour() {
        var idle = idleEngine();

        idle.passive();

        assertThat(idle.mode())
            .as("TRIPWIRE: today a PASSIVE ClusterStateNotification pauses the engine. Lane RJ1 (rabia.md row 48) moves the "
                + "pause to ClusterQuorumLost(qseq) only: delete this pin and enable "
                + "passiveClusterStateNotification_doesNotPauseTheEngine")
            .isEqualTo("Paused");
    }

    @Disabled("RJ1: rabia.md row 48 (pause comes from ClusterQuorumLost(qseq) only; a PASSIVE notification is not a quorum signal)")
    @Test
    void passiveClusterStateNotification_doesNotPauseTheEngine() {
        var idle = idleEngine();

        idle.passive();

        assertThat(idle.mode()).as("a PASSIVE ClusterStateNotification alone must leave the engine serving").isEqualTo("Idle");
    }

    private LifecycleRig idleEngine() {
        rig = LifecycleRig.rig(false).started();
        rig.active();
        rig.emptyAnswers();
        assertThat(rig.mode()).as("control: the engine settled in Idle before the notification").isEqualTo("Idle");

        return rig;
    }
}
