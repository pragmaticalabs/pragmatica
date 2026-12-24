// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainId;
import org.pragmatica.aether.metrics.DrainPin;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;

/// #3980 D1, INV-P: after any registry write on a node the registry's drain pins are EXACTLY the projection of the stored ledger head, unless
/// membership ended that head's life: one pin or none, whichever path wrote last (a step here, a step on another target, a DEAD edge, an
/// activation). The producer side of PR #3986; the receiver side is in `DrainHeadGateViewlessStreakTest`.
class DrainProjectionInvariantTest {
    private static final long TOKEN = 7L;

    private static Budget budget() {
        return Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    }

    private static Promise<Unit> accept(DrainLedgerWriter writer, NodeId target, Origin origin) {
        return writer.accept(target, origin, AcceptId.acceptId(UUID.randomUUID()), writer.lifeOf(target), TargetRole.WORKER,
                             DrainProjectionInvariantTest::budget, Floor::none);
    }

    /// Another node's writer over the SAME committed store, with its own registry: what a leader change looks like to this node.
    private static DrainLedgerWriter otherLeader(LedgerIssuerHarness h, DrainCommandRegistry own) {
        return DrainLedgerWriter.drainLedgerWriter(h::ledger, () -> Option.some(LEADER), h.applier(), h.tokens, own, h.membership());
    }

    private static Option<DrainId> idOf(LedgerIssuerHarness h, NodeId node) {
        return h.registry.pinOf(node).map(DrainPin::id);
    }

    /// 1-leader-change: this node pinned head A; leadership moved, the other leader ended A (B is the head now); this node leads again and
    /// makes one step (ACCEPT C). R1 says exactly one pin afterwards, the head's (B). No store re-read on activation drops A's stale pin.
    @Test
    void headEndedUnderAnotherLeader_thenAStepHere_leavesExactlyTheHeadPinned() {
        var h = new LedgerIssuerHarness();
        var here = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        h.admitted(C, TOKEN);
        assertThat(accept(here, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(here, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        assertThat(h.registry.drainTargets()).as("instrument: A pinned here").containsExactly(A);
        var other = otherLeader(h, DrainCommandRegistry.drainCommandRegistry());

        assertThat(other.end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: the other leader ended A").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: B is the head").isEqualTo(List.of(B));
        assertThat(accept(here, C, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: C accepted here").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: [B head, C queued]").isEqualTo(List.of(B, C));
        assertThat(h.registry.drainTargets()).as("R1: exactly one pin, the head's").containsExactly(B);
    }

    /// 1-dead-edge: the DEAD edge of head A cleared A's pin (`DrainLedgerWriter.clearEndedLife` projects with membership holding A Dead) while its Gone is not
    /// committed (no tenure current, as before activation). A step on ANOTHER target (END of queued B) must not re-pin the dead life: at base
    /// mirror(B) touched only B.
    @Test
    void deadEdgeClearedTheHead_thenAStepOnAnotherTarget_doesNotRepinTheDeadLife() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(writer, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        var endedLife = writer.lifeOf(A);

        writer.cancelRederive();
        h.fsm.onSwimDeparted(A, endedLife);
        writer.clearEndedLife(A, endedLife);
        assertThat(h.registry.isDrainRequested(A)).as("instrument: the DEAD edge cleared A's pin").isFalse();
        assertThat(queueTargets(h.ledger())).as("instrument: Gone not committed, A still head").isEqualTo(List.of(A, B));
        assertThat(writer.end(B, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: B's END committed").isTrue();
        assertThat(h.registry.isDrainRequested(A)).as("the dead life's pin cleared by the edge must stay cleared").isFalse();
    }

    /// 1-race (a): the END of head A races an ACCEPT of B that commits between the END's read and its commit (the END is contended and retried).
    @Test
    void endOfTheHead_racedByAnOpenCommittingFirst_leavesExactlyTheNewHeadPinned() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        h.beforeNextLedgerCommit(() -> accept(writer, B, Origin.OPERATOR).await(BOUND));
        assertThat(writer.end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: A's END committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: [B]").isEqualTo(List.of(B));
        assertThat(h.registry.drainTargets()).containsExactly(B);
    }

    /// 1-race (b): the ACCEPT of B races the END of head A that commits first (the ACCEPT is contended and retried).
    @Test
    void openRacedByTheEndOfTheHeadCommittingFirst_leavesExactlyTheNewHeadPinned() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        h.beforeNextLedgerCommit(() -> writer.end(A, EndKind.DEPARTED).await(BOUND));
        assertThat(accept(writer, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: [B]").isEqualTo(List.of(B));
        assertThat(h.registry.drainTargets()).containsExactly(B);
    }

    /// 1-stale-requester: head A pinned here as OPERATOR; under another leader A's entry was ended and re-opened as MANAGER (still the head).
    /// A step here on another target (ACCEPT B) leaves A's pin as it was, so the registry holds a pin that is not the projection of the head entry.
    @Test
    void headReopenedUnderAnotherOrigin_thenAStepOnAnotherTarget_reprojectsTheHead() {
        var h = new LedgerIssuerHarness();
        var here = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(here, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        var stale = idOf(h, A);
        var other = otherLeader(h, DrainCommandRegistry.drainCommandRegistry());

        assertThat(other.end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: A ended elsewhere").isTrue();
        assertThat(accept(other, A, Origin.MANAGER).await(BOUND).isSuccess()).as("instrument: A re-opened as MANAGER elsewhere").isTrue();
        assertThat(accept(here, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted here").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: [A head, B queued]").isEqualTo(List.of(A, B));
        assertThat(idOf(h, A)).as("A's pin must be the projection of the CURRENT head entry, not the ended one's").isNotEqualTo(stale);
    }

    /// 1-readmitted (INV-P'): the head's life ended (DEAD edge) and the node was re-admitted at a later life (edge out of DEAD) before the Gone committed, so
    /// membership no longer holds it Dead. The producer cannot tell the same process back from a new boot (an incarnation is a SWIM refutation counter), so the
    /// head is pinned again, whatever step projects; the process-identity compare is the receiver's (`DrainHeadGateProcessIdentityTest`), which refuses a
    /// head whose `processToken` is not this boot's.
    @Test
    void deadEdgeThenReadmission_beforeGoneCommits_theHeadIsPinnedAgain_theReceiverIsTheProcessGate() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(writer, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        var endedLife = writer.lifeOf(A);

        writer.cancelRederive();
        h.fsm.onSwimDeparted(A, endedLife);
        writer.clearEndedLife(A, endedLife);
        assertThat(h.registry.drainTargets()).as("instrument: A held Dead, nothing pinned").isEmpty();
        h.fsm.onSwimHealthy(A, endedLife + 1);
        assertThat(h.fsm.memberStates()).as("instrument: A re-admitted").doesNotContainEntry(A, "Dead");
        writer.clearPriorLives(A, endedLife + 1);
        assertThat(queueTargets(h.ledger())).as("instrument: Gone not committed, A still head").isEqualTo(List.of(A, B));
        assertThat(h.registry.drainTargets()).as("membership holds A Dead no more: the head of the earlier life is pinned").containsExactly(A);
        assertThat(writer.end(B, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: B's END committed").isTrue();
        assertThat(h.registry.drainTargets()).as("a step on another target leaves the same projection").containsExactly(A);
    }

    /// F2 through a restart, producer half: a FRESH writer (no memory of any edge) over a store whose head is A of life 1, with membership holding A Active at life 2.
    /// It pins A: nothing in (store, membership) says the process changed. The receiver half is `DrainHeadGateProcessIdentityTest`
    /// (headBoundToAnotherBoot_ofTheSameId_isNotDrained_andWarnsOnce): the entry's token X is not the booted token Y, so the node does not drain.
    @Test
    void freshWriter_headOfLife1_memberAtLife2_pinsTheHead_thereceiverRefusesTheOtherBoot() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted at life 1").isTrue();
        assertThat(writer.lifeOf(A)).as("instrument: life 1").isEqualTo(1L);
        h.fsm.onSwimHealthy(A, 2L);
        var registry = DrainCommandRegistry.drainCommandRegistry();
        var fresh = otherLeader(h, registry);

        fresh.rederiveGone(fresh.beginTenure(), Map::of);
        assertThat(registry.drainTargets()).as("the head of life 1 is pinned whatever life membership holds").containsExactly(A);
        assertThat(registry.pinOf(A).map(DrainPin::incarnation)).as("at the entry's own life").isEqualTo(Option.some(1L));
    }

    /// 1-activation: this node pinned head A; under another leader A ended and B is the head. Activation (the manager\'s `rederiveGone`) re-reads
    /// the store and leaves exactly the head\'s pin, with no step of this node in between.
    @Test
    void activationWithAStalePin_leavesExactlyTheHeadPinned() {
        var h = new LedgerIssuerHarness();
        var here = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(here, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(here, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        var other = otherLeader(h, DrainCommandRegistry.drainCommandRegistry());

        assertThat(other.end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: the other leader ended A").isTrue();
        assertThat(h.registry.drainTargets()).as("instrument: the stale pin of A is still here").containsExactly(A);
        here.rederiveGone(here.beginTenure(), Map::of);
        assertThat(h.registry.drainTargets()).as("activation leaves exactly the head's pin").containsExactly(B);
    }

    /// 1-activation-dead: at activation membership holds head A as Dead (its edge was missed, or came before this node watched): the activation
    /// pins nothing for A, whatever the registry held.
    @Test
    void activationWithTheHeadHeldDeadByMembership_pinsNothing() {
        var h = new LedgerIssuerHarness();
        var here = h.writer();

        h.admitted(A, TOKEN);
        assertThat(accept(here, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(h.registry.drainTargets()).as("instrument: A pinned").containsExactly(A);
        here.rederiveGone(here.beginTenure(), () -> Map.of(A, here.lifeOf(A)));
        assertThat(h.registry.drainTargets()).as("the ended life is not pinned").isEmpty();
    }

    /// 1-termination: the store moves while a projection runs (its verification read already shows the next head). The projection repeats until two reads
    /// agree, writes the head it last read, and stops: it does not loop on a store that has stopped moving.
    @Test
    void aProjectionOverAStoreThatMoved_endsOnTheLastHead_afterBoundedReads() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(writer, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        var both = h.ledger();

        assertThat(writer.end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: A ended").isTrue();
        var afterEnd = h.ledger();
        var reads = new AtomicInteger();
        var registry = DrainCommandRegistry.drainCommandRegistry();
        var moving = DrainLedgerWriter.drainLedgerWriter(() -> reads.incrementAndGet() <= 1
                                                                 ? both
                                                                 : afterEnd,
                                                         () -> Option.some(LEADER),
                                                         h.applier(),
                                                         h.tokens,
                                                         registry,
                                                         h.membership());

        moving.rederiveGone(moving.beginTenure(), Map::of);
        assertThat(registry.drainTargets()).as("the head of the store as it stopped moving").containsExactly(B);
        assertThat(reads.get()).as("reads of the store: bounded").isLessThanOrEqualTo(6);
    }
}
