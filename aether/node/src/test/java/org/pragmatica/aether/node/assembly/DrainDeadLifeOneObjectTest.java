// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.NodeId.nodeId;
import static org.assertj.core.api.Assertions.assertThat;


/// #3413 G45 (M3), the structural half: the terminal life of a Dead member comes from the one Dead state object, never from two snapshots. The
/// stress of `DrainDeadLifeSingleReadRedsTest` can miss an interleaving; this one cannot: the drain classes that read a dead life do not call the two
/// snapshot reads (`memberStates`, `memberIncarnations`) at all, so no pairing of them exists to interleave, and the roster's answers are the Dead
/// object's `terminalIncarnation`. The instrument's other half: the same scan finds the one-object reads where they are called, so a scan that read
/// nothing would fail there.
class DrainDeadLifeOneObjectTest {
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final long TOKEN = 7L;

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();

    @Test
    void theRoster_readsADeadLifeFromTheDeadObject_notFromTwoSnapshots() {
        var roster = classText(DrainRoster.class);

        assertThat(roster).as("control: the scan reads the roster's class").contains("deadLifeOf", "deadLives");
        assertThat(roster).as("G45 M3: DrainRoster calls a snapshot read that pairs a state with a life")
                  .doesNotContain("memberStates", "memberIncarnations");
    }

    @Test
    void theWriter_readsNoSnapshotOfMembership() {
        var writer = classText(DrainLedgerWriter.class);

        assertThat(writer).as("control: the scan reads the writer's class").contains("rederiveGone", "clearEndedLife");
        assertThat(writer).as("G45 M3: DrainLedgerWriter reads membership snapshots")
                  .doesNotContain("memberStates", "memberIncarnations");
    }

    @Test
    void theRosterAnswers_areTheTerminalLifeOfTheDeadMembersOnly() {
        h.admitted(TARGET, TOKEN);
        var roster = h.roster();

        assertThat(roster.deadLives()).as("control: a live member is no dead life").isEmpty();
        assertThat(roster.deadLifeOf(TARGET).isEmpty()).as("control: a live member has no dead life").isTrue();
        h.fsm.onSwimDeparted(TARGET, 1L);
        assertThat(roster.deadLives()).as("the dead member with its terminal life")
                  .containsExactly(Map.entry(TARGET, 1L));
        assertThat(roster.deadLifeOf(TARGET).or(-1L)).as("the same life by member").isEqualTo(1L);
        h.fsm.onSwimHealthy(TARGET, 2L);
        assertThat(roster.deadLives()).as("a rejoined member is no longer a dead life").isEmpty();
    }

    private static String classText(Class<?> type) {
        return Result.lift(() -> Files.readAllBytes(Path.of(type.getResource(type.getSimpleName() + ".class").toURI())))
                     .map(bytes -> new String(bytes, StandardCharsets.ISO_8859_1))
                     .unwrap();
    }
}
