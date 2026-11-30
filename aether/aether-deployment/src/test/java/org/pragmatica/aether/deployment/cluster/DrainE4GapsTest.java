// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.Map;

import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.OTHER_SOURCE;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// Verification lane 2 gaps (#3413 P13a, s57/verify-3413-p13a.md, lane 2): the survivors s4, e3, d14, i5 and k11, each pinned by a test that drives
/// the site the mutant changed. A tick here is `e4Recheck()` awaited; it may share the head with the manager's own timer, so each assertion waits for
/// the outcome (a read, a failure) and not for who produced it.
class DrainE4GapsTest {
    private static final Duration SETTLE = Duration.ofSeconds(10);

    private DrainE4World world;

    @AfterEach
    void tearDown() {
        world.ctm().deactivate();
    }

    private void ready(DrainE4World built) {
        world = built;
        world.activate();
        world.notShownLive();
        world.startedHead(T0, KIND, ID);
    }

    /// s4 (G3, "never a silent no-op"): a grant whose submit seam is unset fails the tick with the writer cause. Pins CURRENT behaviour: green at the head.
    @Test
    void s4_aGrantWithTheSubmitUnwired_failsWithTheNoLedgerWriterCause() {
        ready(DrainE4World.drainE4WorldWithoutSubmit());
        world.answerFound(InstanceStatus.TERMINATED, true);

        await().atMost(SETTLE).untilAsserted(() -> assertThat(tickOutcome()).as("s4: the failed submit is the tick's failure, not a unit that reads as a commit")
                                                                           .contains("no drain ledger writer is wired"));
    }

    /// The message of the tick's failure, or "unit" when the tick succeeded.
    private String tickOutcome() {
        String outcome = world.ctm().e4Recheck().await().fold(cause -> cause.message(), _ -> "unit");

        return outcome;
    }

    /// e3 (E4-5, "an unwired liveness refuses too, so a grant is only ever delayed"): Found(terminated, poweredOff) with no liveness wired submits nothing.
    /// Pins CURRENT behaviour: green at the head.
    @Test
    void e3_aGrantWithTheLivenessUnwired_isRefused_noSubmit() {
        ready(DrainE4World.drainE4WorldWithoutLiveness());
        world.answerFound(InstanceStatus.TERMINATED, true);

        world.tick();
        await().atMost(SETTLE).until(() -> world.ctm().e4Issues().isEmpty());

        assertThat(world.reads()).as("e3 control: the read was made and answered terminated + powered off").isNotEmpty();
        assertThat(world.terminatedSubmits()).as("e3: no liveness is wired, so E4-5 refuses and nothing is submitted").isEmpty();
    }

    /// d14 (E4-1, "the ledger's open entry of t, started": the HEAD): a queue of [started A, unstarted B] reads A. A mutant taking the last entry derives
    /// no key from B (unstarted) and reads nothing. Pins CURRENT behaviour: green at the head.
    @Test
    void d14_aMultiEntryQueue_readsTheFirstEntryNotTheLast() {
        ready(DrainE4World.drainE4World());
        world.startedHeadWithAnUnstartedEntryBehind(T0, KIND, ID);
        world.answerFound(InstanceStatus.RUNNING, false);

        world.tick();

        await().atMost(SETTLE).untilAsserted(() -> assertThat(world.reads()).as("d14: the head A (started, reported i-1) is the one read")
                                                                            .contains(DrainE4World.read(SourceName.DEFAULT.value(), ID)));
    }

    /// i5 (the operator's clear reads by id at the node's source): `readById` passes the source it was given to the by-id read, never the default.
    /// A node whose source is "other" is read at "other". Pins CURRENT behaviour: green at the head.
    @Test
    void i5_theOperatorsByIdRead_isMadeAtTheNodesSource() {
        world = DrainE4World.drainE4World();
        world.activate();
        world.operatorSource(OTHER_SOURCE);
        world.ctm().setUnconfirmedMarks(() -> Map.of(A, new UnconfirmedTerminationValue("test mark", false, false)));

        world.ctm().clearUnconfirmed(A, "alice", ID, false).await();

        assertThat(world.reads()).as("i5: the clear's by-id read names the node's source, and no other")
                                 .containsExactly(DrainE4World.read(OTHER_SOURCE.value(), ID));
    }

    /// k11 (M3/M5, a completion whose Issue is not the marker runs nothing): a read issued before a re-activation completes terminated + powered off
    /// afterwards. The re-activation cleared its marker, so the completion must not reach E4-5 (no liveness question) or the submit. Pins CURRENT
    /// behaviour: green at the head. [A stale completion with a MATCHING epoch is unreachable: a marker leaves the map only by its own completion or
    /// by activate, which also advances the epoch; this is the nearest drivable stale completion.]
    @Test
    void k11_aCompletionWhoseMarkerWasClearedByAReactivation_runsNothing() {
        ready(DrainE4World.drainE4World());
        world.answerHeld();
        world.heldTick();
        world.reactivate();
        var asksBefore = world.livenessAsks();

        world.completeHeld(0, InstanceStatus.TERMINATED, true);

        assertThat(world.livenessAsks()).as("k11: the stale completion is not an answer: E4-5 is never asked").isEqualTo(asksBefore);
        assertThat(world.terminatedSubmits()).as("k11: nothing is submitted").isEmpty();
    }
}
