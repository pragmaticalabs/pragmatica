// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P11a G37 (clause 1, ONE attempt identity): an attempt is the issuer's attempt, its AcceptId is the identity of both the replay and the
/// END, and a request for a target whose open entry another attempt opened is refused, never answered success.
///
/// f1 and f2 are the verifier's reds (verify-3413-p11a lane 1, F1 and F2); c5 is its control (a stale END of an earlier attempt leaves a later
/// attempt's entry). The attempts are driven the way production drives them: f1 through the manager's sink (`TopologyDrains.sink`, the
/// `TopologyAssembly:281-282` wiring) and its clear, the rest through the writer's own `accept` and `end`, whose AcceptId is the caller's.
class DrainAttemptIdentityTest {
    private static final long TOKEN = 7L;

    /// F1: the manager's ApplyTimeout retry (CTMR.retryOrKeep) asks the sink again for the SAME attempt after the first ACCEPT committed
    /// late. The attempt's clear must end the entry its attempt opened, whichever of the two requests opened it.
    @Test
    void f1_retryOfOneAttemptAfterApplyTimeout_thenClear_endsTheEntry() {
        var h = new LedgerIssuerHarness();
        var calls = new AtomicInteger();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> calls.getAndIncrement() == 0
                                                                     ? committedThenTimedOut(h, commands)
                                                                     : h.applier()
                                                                        .apply(commands),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var topology = h.topologyDrainsOver(writer);
        var sink = topology.sink(_ -> {});
        var attemptGate = DrainGate.always();

        h.admitted(A, TOKEN);
        assertThat(sink.request(A, attemptGate).await(BOUND).isFailure()).as("instrument: the first request answers ApplyTimeout")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the first ACCEPT did commit").containsExactly(A);
        assertThat(sink.request(A, attemptGate).await(BOUND).isSuccess()).as("instrument: the retry of the same attempt holds")
                  .isTrue();
        topology.clear(A);
        assertThat(queueTargets(h.ledger())).as("F1: the attempt's clear must end the entry its attempt opened")
                  .isEmpty();
        assertThat(h.registry.isDrainRequested(A)).as("F1: the mirror must not keep the DRAIN command").isFalse();
    }

    /// The manager's first request answers ApplyTimeout with NOTHING committed, and the operator's ACCEPT of the same target commits before the
    /// manager's clear. The clear is END CLEARED of the manager's attempt: a withdrawal, so it ends only an entry that attempt opened (G35 E1);
    /// the operator's entry stays. Red when: the manager's end is issued as a fact kind (DEAD), which ends an unstarted entry of any origin.
    @Test
    void clearOfAnAttemptWhoseAcceptDidNotCommit_leavesTheOperatorsEntry() {
        var h = new LedgerIssuerHarness();
        var calls = new AtomicInteger();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> calls.getAndIncrement() == 0
                                                                     ? new ConsensusError.ApplyTimeout(1000L).<List<Object>> promise()
                                                                     : h.applier()
                                                                        .apply(commands),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var topology = h.topologyDrainsOver(writer);
        var sink = topology.sink(_ -> {});

        h.admitted(A, TOKEN);
        assertThat(sink.request(A,
                                DrainGate.always()).await(BOUND).isFailure()).as("instrument: the manager's request answers ApplyTimeout")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: nothing committed").isEmpty();
        assertThat(writer.accept(A,
                                 Origin.OPERATOR,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 writer.lifeOf(A),
                                 TargetRole.WORKER,
                                 () -> Budget.budget(Set.of(A, B, C),
                                                     Set.of(A, B, C)),
                                 Floor::none)
                         .await(BOUND)
                         .isSuccess()).as("instrument: the operator's ACCEPT committed")
                  .isTrue();
        topology.clear(A);
        assertThat(entryOrigins(h)).as("the manager's clear leaves the operator's entry")
                  .containsExactly(Origin.OPERATOR);
    }

    /// F2: END of attempt a1 is in flight (it has read the ledger) when attempt a2 asks for the same target. a2 must be refused (a1's entry is
    /// open when a2 is decided) or hold an entry of its own; "answered accepted, and the ledger holds no entry" is the defect.
    @Test
    void f2_endOfAttemptInFlight_whenAnotherAttemptAsks_isNeverAnsweredAcceptedWithoutAnEntry() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();
        var a1 = AcceptId.acceptId(UUID.randomUUID());
        var a2 = AcceptId.acceptId(UUID.randomUUID());
        var second = new AtomicReference<Result<Unit>>();

        h.admitted(A, TOKEN);
        assertThat(accept(writer, a1).isSuccess()).as("instrument: attempt a1 opened the entry").isTrue();
        h.beforeNextLedgerCommit(() -> second.set(accept(writer, a2)));
        writer.end(A, EndKind.CLEARED, a1, writer.lifeOf(A)).await(BOUND);
        assertThat(second.get()).as("instrument: attempt a2 ran while a1's END was in flight").isNotNull();
        assertThat(second.get().isFailure() || holdsEntryOf(h, a2)).as("F2: a2 was answered accepted, so the ledger must hold a2's entry; ledger " + queueTargets(h.ledger()))
                  .isTrue();
    }

    /// Clause 1, refusal: a request whose target has an open entry of ANOTHER attempt is refused (same token, same origin: the case the
    /// (token, origin) replay identity answered success). The entry stays the first attempt's, and the refused attempt's END ends nothing.
    @Test
    void otherAttempt_requestForATargetWithAnOpenEntry_isRefused() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();
        var a1 = AcceptId.acceptId(UUID.randomUUID());
        var a2 = AcceptId.acceptId(UUID.randomUUID());

        h.admitted(A, TOKEN);
        assertThat(accept(writer, a1).isSuccess()).as("instrument: attempt a1 opened the entry").isTrue();
        var refused = accept(writer, a2);

        assertThat(refused.isFailure()).as("an other-attempt request is REFUSED, was " + refused).isTrue();
        assertThat(entryAcceptIds(h)).as("the entry stays the first attempt's").containsExactly(a1);
        writer.end(A, EndKind.CLEARED, a2, writer.lifeOf(A)).await(BOUND);
        assertThat(entryAcceptIds(h)).as("the refused attempt's END ends nothing").containsExactly(a1);
    }

    /// Clause 1, replay: a request carrying the open entry's AcceptId (the same attempt asking again) succeeds, holds the one entry, and the
    /// attempt's clear ends it. Pins the behaviour G37 keeps while it moves the replay identity from (token, origin) to the AcceptId.
    @Test
    void sameAttempt_replayWithEqualAcceptId_succeeds_andItsClearEndsTheEntry() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();
        var a1 = AcceptId.acceptId(UUID.randomUUID());

        h.admitted(A, TOKEN);
        assertThat(accept(writer, a1).isSuccess()).as("instrument: attempt a1 opened the entry").isTrue();
        var replay = accept(writer, a1);

        assertThat(replay.isSuccess()).as("a same-attempt replay succeeds, was " + replay).isTrue();
        assertThat(entryAcceptIds(h)).as("the replay holds the one entry").containsExactly(a1);
        assertThat(writer.end(A,
                              EndKind.CLEARED,
                              a1,
                              writer.lifeOf(A)).await(BOUND).isSuccess()).as("the attempt's clear succeeds")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("the replay's clear ends the entry").isEmpty();
        assertThat(h.registry.isDrainRequested(A)).as("the mirror follows the ledger").isFalse();
    }

    /// Attack 5 control at the writer: a stale END of attempt a1 after attempt a2 opened a NEW entry leaves a2's entry (GREEN at head).
    @Test
    void c5_staleEndOfAnEarlierAttempt_afterALaterAttemptOpenedANewEntry_leavesIt() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();
        var a1 = AcceptId.acceptId(UUID.randomUUID());
        var a2 = AcceptId.acceptId(UUID.randomUUID());

        h.admitted(A, TOKEN);
        assertThat(accept(writer, a1).isSuccess()).as("instrument: a1 opened").isTrue();
        assertThat(writer.end(A,
                              EndKind.CLEARED,
                              a1,
                              writer.lifeOf(A)).await(BOUND).isSuccess()).as("instrument: a1 ended")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: a1's entry ended").isEmpty();
        assertThat(accept(writer, a2).isSuccess()).as("instrument: a2 opened").isTrue();
        writer.end(A, EndKind.CLEARED, a1, writer.lifeOf(A)).await(BOUND);
        assertThat(queueTargets(h.ledger())).as("the stale end of a1 leaves a2's entry").containsExactly(A);
        assertThat(h.registry.isDrainRequested(A)).as("the mirror still shows a2's drain").isTrue();
    }

    private static boolean holdsEntryOf(LedgerIssuerHarness h, AcceptId attempt) {
        return entryAcceptIds(h).contains(attempt);
    }

    private static List<Origin> entryOrigins(LedgerIssuerHarness h) {
        return h.ledger()
                .map(ledger -> ledger.queue()
                                     .stream()
                                     .map(OpenDrain::origin)
                                     .toList())
                .or(List.of());
    }

    private static List<AcceptId> entryAcceptIds(LedgerIssuerHarness h) {
        return h.ledger()
                .map(ledger -> ledger.queue()
                                     .stream()
                                     .map(OpenDrain::acceptId)
                                     .toList())
                .or(List.of());
    }

    private static Result<Unit> accept(DrainLedgerWriter writer, AcceptId id) {
        return writer.accept(A,
                             Origin.MANAGER,
                             id,
                             writer.lifeOf(A),
                             TargetRole.WORKER,
                             () -> Budget.budget(Set.of(A, B, C),
                                                 Set.of(A, B, C)),
                             Floor::none)
                     .await(BOUND);
    }

    private static Promise<List<Object>> committedThenTimedOut(LedgerIssuerHarness h,
                                                               List<KVCommand<AetherKey>> commands) {
        h.applier().apply(commands).await(BOUND);

        return new ConsensusError.ApplyTimeout(1000L).promise();
    }
}
