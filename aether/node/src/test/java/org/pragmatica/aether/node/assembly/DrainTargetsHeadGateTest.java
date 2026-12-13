// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.metrics.DrainId;
import org.pragmatica.aether.metrics.DrainPin;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;

import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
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
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;


/// #3980 D1 (C-P12B-HOLD), site 1 of 3: the PRODUCER of the drain command. The leader's drain set (`DrainCommandRegistry.drainTargets`, which
/// `ClusterSyncContext.broadcastPing` stamps as the ping's global `drainNodes`) is the writer's mirror of the stored ledger
/// (`DrainLedgerWriter.mirror` -> `DrainCommandRegistry.project`). The mirror projects only the HEAD of the stored queue, so the set names
/// the ledger view head and never a QUEUED entry; a step that changes the head re-projects (the old head's pin leaves with its entry, the new
/// head's is made).
///
/// Invariant (#3980 D1): at most one commanded drain is delivered; only the ledger view head is ever commanded, a QUEUED entry never is.
/// Failure input: ledger [head A OPEN, B QUEUED]: `drainTargets()` must be {A}.
///
/// One test per transition that changes the head (open, end of the head by a fact, END of a queued entry that leaves the head, attest, the DEAD
/// edge). The ledger has no supersede input (`DrainLedgerTransitions.Input` holds Accept, Settled, Attested, End, Gone, Authorize, ...).
class DrainTargetsHeadGateTest {
    private static final long TOKEN = 7L;

    private static Budget budget() {
        return Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    }

    /// The ledger [A head, B queued], built through the writer's own ACCEPT exactly as production does; `idOfA` and `idOfB` are the attempts.
    private record Queue(LedgerIssuerHarness h, DrainLedgerWriter writer, AcceptId idOfA, AcceptId idOfB) {}

    private static LedgerIssuerHarness headAThenQueuedB() {
        return queue().h();
    }

    private static Queue queue() {
        return queue(Origin.OPERATOR);
    }

    private static Queue queue(Origin origin) {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();
        var a = AcceptId.acceptId(UUID.randomUUID());
        var b = AcceptId.acceptId(UUID.randomUUID());

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, a, origin).await(BOUND).isSuccess()).as("instrument: A's ACCEPT committed").isTrue();
        assertThat(accept(writer, B, b, origin).await(BOUND).isSuccess()).as("instrument: B's ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the stored ledger is [head A, queued B]")
                  .isEqualTo(List.of(A, B));

        return new Queue(h, writer, a, b);
    }

    private static Promise<Unit> accept(DrainLedgerWriter writer, NodeId target, AcceptId id) {
        return accept(writer, target, id, Origin.OPERATOR);
    }

    private static Promise<Unit> accept(DrainLedgerWriter writer, NodeId target, AcceptId id, Origin origin) {
        return writer.accept(target,
                             origin,
                             id,
                             writer.lifeOf(target),
                             TargetRole.WORKER,
                             DrainTargetsHeadGateTest::budget,
                             Floor::none);
    }

    private static Option<DrainId> idOf(LedgerIssuerHarness h, NodeId node) {
        return h.registry.pinOf(node).map(DrainPin::id);
    }

    /// Open: the first ACCEPT of an empty ledger is the head and is commanded.
    @Test
    void open_intoAnEmptyLedger_commandsTheNewHead() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        assertThat(accept(writer, A, AcceptId.acceptId(UUID.randomUUID())).await(BOUND).isSuccess()).as("instrument: A's ACCEPT committed").isTrue();
        assertThat(h.registry.drainTargets()).containsExactly(A);
    }

    @Test
    void drainTargets_withAQueuedEntry_namesOnlyTheViewHead() {
        var h = headAThenQueuedB();

        assertThat(h.registry.drainTargets()).as("#3980 D1: the leader's drain set must name only the ledger view head A; B is QUEUED")
                  .containsExactly(A);
    }

    /// Open behind a head: the queued entry's ACCEPT leaves the head's pin as it was (same drain id), and pins nothing for itself.
    @Test
    void open_behindAHead_leavesTheHeadsPinUntouched_andPinsNothingForTheQueuedEntry() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        accept(writer, A, AcceptId.acceptId(UUID.randomUUID())).await(BOUND);
        var idOfA = idOf(h, A);

        accept(writer, B, AcceptId.acceptId(UUID.randomUUID())).await(BOUND);
        assertThat(idOf(h, A)).as("A's pin is the one made when it opened").isEqualTo(idOfA);
        assertThat(h.registry.isDrainRequested(B)).as("B is QUEUED: no pin").isFalse();
    }

    /// End (a fact kind, the head is unstarted): the old head's pin leaves and the next entry becomes the commanded head in the same mirror.
    @Test
    void end_ofTheHead_promotesTheNextEntry() {
        var q = queue();

        assertThat(q.writer().end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: A's END committed").isTrue();
        assertThat(queueTargets(q.h().ledger())).as("instrument: B is the head now").isEqualTo(List.of(B));
        assertThat(q.h().registry.drainTargets()).as("A's pin left, B's was made").containsExactly(B);
    }

    /// End of a QUEUED entry: the head does not change, so the head stays commanded and the set stays {A}.
    @Test
    void end_ofAQueuedEntry_keepsTheHeadCommanded() {
        var q = queue();
        var idOfA = idOf(q.h(), A);

        assertThat(q.writer().end(B, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: B's END committed").isTrue();
        assertThat(q.h().registry.drainTargets()).containsExactly(A);
        assertThat(idOf(q.h(), A)).as("A's pin is untouched by the end of B").isEqualTo(idOfA);
    }

    /// Cancel: the issuer withdrawing the head's own request (a withdrawal END of the head's attempt) promotes the next entry.
    @Test
    void cancel_ofTheHeadsOwnAttempt_promotesTheNextEntry() {
        var q = queue(Origin.MANAGER);

        assertThat(q.writer().end(A, EndKind.CLEARED, q.idOfA(), q.writer().lifeOf(A)).await(BOUND).isSuccess())
            .as("instrument: A's withdrawal END committed").isTrue();
        assertThat(queueTargets(q.h().ledger())).as("instrument: B is the head now").isEqualTo(List.of(B));
        assertThat(q.h().registry.drainTargets()).as("A's pin left, B's was made").containsExactly(B);
    }

    /// Attest (E5): the operator's statement that the head's process is gone dequeues the head, so the next entry is commanded.
    @Test
    void attest_ofTheHead_promotesTheNextEntry() {
        var q = queue();

        assertThat(q.writer().submitInput(Input.Attested.attested(A, q.idOfA(), TOKEN)).await(BOUND).isSuccess())
            .as("instrument: the attestation committed").isTrue();
        assertThat(queueTargets(q.h().ledger())).as("instrument: B is the head now").isEqualTo(List.of(B));
        assertThat(q.h().registry.drainTargets()).as("A's pin left, B's was made").containsExactly(B);
    }

    /// The DEAD edge of the head's life (`gone`): ends the head whatever its state, so the next entry is commanded.
    @Test
    void deadEdge_ofTheHead_promotesTheNextEntry() {
        var q = queue();

        assertThat(q.writer().gone(A, q.writer().lifeOf(A)).await(BOUND).isSuccess()).as("instrument: A's terminal fact committed").isTrue();
        assertThat(queueTargets(q.h().ledger())).as("instrument: B is the head now").isEqualTo(List.of(B));
        assertThat(q.h().registry.drainTargets()).as("A's pin left, B's was made").containsExactly(B);
    }
}
