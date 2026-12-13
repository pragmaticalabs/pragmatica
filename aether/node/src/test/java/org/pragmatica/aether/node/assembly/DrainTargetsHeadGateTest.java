// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.Origin;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;


/// #3980 D1 (C-P12B-HOLD), site 1 of 3: the PRODUCER of the drain command. The leader's drain set (`DrainCommandRegistry.drainTargets`, which
/// `ClusterSyncContext.broadcastPing` stamps as the ping's global `drainNodes`) is the writer's mirror of the stored ledger
/// (`DrainLedgerWriter.mirror` -> `DrainCommandRegistry.project`). The mirror projects EVERY open entry, a QUEUED one included, so the set
/// names more than the view head.
///
/// Invariant (#3980 D1): at most one commanded drain is delivered; only the ledger view head is ever commanded, a QUEUED entry never is.
/// Failure input: ledger [head A OPEN, B QUEUED]: `drainTargets()` must be {A}.
///
/// The existing `DrainMirrorProjectionTest.assertMirrorProjectsLedger` asserts `drainTargets == every open target` and
/// `DrainMirrorProjectionTest` ~:215-235 pins two open entries both pinned; those encode today's behaviour and change with the fix.
class DrainTargetsHeadGateTest {
    private static final long TOKEN = 7L;

    private static Budget budget() {
        return Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    }

    /// The ledger [A head, B queued], built through the writer's own ACCEPT exactly as production does.
    private static LedgerIssuerHarness headAThenQueuedB() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(writer.accept(A,
                                 Origin.OPERATOR,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 writer.lifeOf(A),
                                 TargetRole.WORKER,
                                 DrainTargetsHeadGateTest::budget,
                                 Floor::none)
                         .await(BOUND)
                         .isSuccess()).as("instrument: A's ACCEPT committed").isTrue();
        assertThat(writer.accept(B,
                                 Origin.OPERATOR,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 writer.lifeOf(B),
                                 TargetRole.WORKER,
                                 DrainTargetsHeadGateTest::budget,
                                 Floor::none)
                         .await(BOUND)
                         .isSuccess()).as("instrument: B's ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the stored ledger is [head A, queued B]")
                  .isEqualTo(List.of(A, B));

        return h;
    }

    @Test
    @Disabled("enable with #3980 fix")
    void drainTargets_withAQueuedEntry_namesOnlyTheViewHead() {
        var h = headAThenQueuedB();

        assertThat(h.registry.drainTargets()).as("#3980 D1: the leader's drain set must name only the ledger view head A; B is QUEUED")
                  .containsExactly(A);
    }

    /// Tripwire for the red above: today the mirror projects the QUEUED entry too. When #3980 D1 is fixed this fails: enable the
    /// `@Disabled` test above and delete this one (and update `DrainMirrorProjectionTest.assertMirrorProjectsLedger`).
    @Test
    void tripwire_today_drainTargetsNameTheQueuedEntryToo() {
        var h = headAThenQueuedB();

        assertThat(h.registry.drainTargets()).as("#3980 D1 tripwire: rc6 mirrors every open entry; if this failed the head gate landed: "
                                                 + "enable DrainTargetsHeadGateTest.drainTargets_withAQueuedEntry_namesOnlyTheViewHead and delete this tripwire")
                  .containsExactlyInAnyOrder(A, B);
    }
}
