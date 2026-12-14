// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.metrics.DrainCommandRegistry.Requester;
import org.pragmatica.aether.metrics.DrainId;
import org.pragmatica.aether.metrics.DrainPin;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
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
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.ledgerOf;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #3413 P11a G37 (clause 2, the mirror is a projection of the committed ledger): after ANY interleaving of requests and their answers, the
/// DRAIN registry holds a target exactly when the stored ledger holds it as the HEAD of its queue (#3980 D1: a queued entry is pinned in no slot). The writer's class doc claims "never shows a drain
/// the ledger does not hold"; each test drives an interleaving the production apply seam allows (the store applies at commit, the answer
/// resolves later: RabiaEngine.apply:2373-2378) and compares the registry with `project(stored ledger)`.
///
/// f3 is the verifier's red (verify-3413-p11a lane 1, F3), driven through the manager's sink the way production drives it; the rest go through
/// the writer's own `accept` and `end`.
class DrainMirrorProjectionTest {
    private static final long TOKEN = 7L;

    /// F3: the mirror is written in the ACCEPT's continuation; the END that follows must leave the registry equal to the ledger (no DRAIN
    /// re-requested for an empty ledger). Since G39 the manager's END waits for its own ACCEPT's answer, so the interleaving "END commits
    /// before the ACCEPT's late continuation" is driven at the writer by the next test; here the sink path is pinned to end in the same state.
    @Test
    void f3_acceptMirrorAfterALaterEnd_mustNotShowADrainTheLedgerDoesNotHold() {
        var h = new LedgerIssuerHarness();
        var held = Promise.<List<Object>> promise();
        var heldResults = new AtomicReference<List<Object>>();
        var calls = new AtomicInteger();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> answeredLate(h, calls, held, heldResults, commands),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var topology = h.topologyDrainsOver(writer);

        h.admitted(A, TOKEN);
        var accepted = topology.sink(_ -> {}).request(A, DrainGate.always());

        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT is applied in the store").containsExactly(A);
        topology.clear(A);
        // G39 (path 3): the clear's END waits for the answer of its own ACCEPT, so it cannot commit in between any more; the entry is
        // still open and the mirror still shows it until the ACCEPT answers, then the END ends it.
        assertThat(queueTargets(h.ledger())).as("instrument: the END is deferred until the ACCEPT answers")
                  .containsExactly(A);
        held.resolve(Result.success(heldResults.get()));
        assertThat(accepted.await(BOUND).isSuccess()).as("instrument: the ACCEPT answered success").isTrue();
        await().atMost(Duration.ofSeconds(5))
             .untilAsserted(() -> assertThat(queueTargets(h.ledger())).as("instrument: the END committed")
                                            .isEmpty());
        assertThat(queueTargets(h.ledger())).as("control: the ledger holds no drain of A").isEmpty();
        // the mirror is written in the continuation after the commit (G37): the END committed on another thread, so await the mirror itself
        await().atMost(Duration.ofSeconds(5))
             .untilAsserted(() -> assertThat(h.registry.isDrainRequested(A)).as("F3: the mirror shows a DRAIN of A that the ledger does not hold")
                                            .isFalse());
    }

    /// The same interleaving at the writer, with another target committed meanwhile: the registry is exactly the ledger's open targets.
    @Test
    void lateAcceptAnswer_afterTheEntryEnded_andAnotherTargetAccepted_mirrorEqualsTheStoredLedger() {
        var h = new LedgerIssuerHarness();
        var held = Promise.<List<Object>> promise();
        var heldResults = new AtomicReference<List<Object>>();
        var calls = new AtomicInteger();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> answeredLate(h, calls, held, heldResults, commands),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var a1 = AcceptId.acceptId(UUID.randomUUID());

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        var late = writer.accept(A,
                                 Origin.MANAGER,
                                 a1,
                                 writer.lifeOf(A),
                                 TargetRole.WORKER,
                                 DrainMirrorProjectionTest::budget,
                                 Floor::none);
        // the premise: the ACCEPT is applied in the store (its answer held) before the END; were it refused first, the END would be the held
        // first commit and nothing would release it
        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT of a1 is applied in the store before its END")
                  .containsExactly(A);
        assertThat(writer.end(A,
                              EndKind.CLEARED,
                              a1,
                              writer.lifeOf(A)).await(BOUND).isSuccess()).as("instrument: the END of a1 committed")
                  .isTrue();
        assertThat(writer.accept(B,
                                 Origin.MANAGER,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 writer.lifeOf(B),
                                 TargetRole.WORKER,
                                 DrainMirrorProjectionTest::budget,
                                 Floor::none)
                         .await(BOUND)
                         .isSuccess()).as("instrument: B accepted")
                  .isTrue();
        held.resolve(Result.success(heldResults.get()));
        late.await(BOUND);
        assertMirrorProjectsLedger(h);
    }

    /// An END in flight and another attempt asking meanwhile: whatever the second answer is, the registry is the stored ledger's projection.
    @Test
    void endInFlight_whenAnotherAttemptAsks_mirrorEqualsTheStoredLedger() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();
        var a1 = AcceptId.acceptId(UUID.randomUUID());
        var second = new AtomicReference<Result<Unit>>();

        h.admitted(A, TOKEN);
        writer.accept(A,
                      Origin.MANAGER,
                      a1,
                      writer.lifeOf(A),
                      TargetRole.WORKER,
                      DrainMirrorProjectionTest::budget,
                      Floor::none)
              .await(BOUND);
        h.beforeNextLedgerCommit(() -> second.set(writer.accept(A,
                                                                Origin.MANAGER,
                                                                AcceptId.acceptId(UUID.randomUUID()),
                                                                writer.lifeOf(A),
                                                                TargetRole.WORKER,
                                                                DrainMirrorProjectionTest::budget,
                                                                Floor::none)
                                                        .await(BOUND)));
        writer.end(A, EndKind.CLEARED, a1, writer.lifeOf(A)).await(BOUND);
        assertThat(second.get()).as("instrument: the other attempt ran while the END was in flight").isNotNull();
        assertMirrorProjectsLedger(h);
    }

    /// The mirror is verified against a second read of the store and repeated while the store moved under it (G37 clause 2): the ACCEPT's
    /// continuation projects the entry it read, the store then holds none (an END committed in between), and the registry must end holding
    /// none. The ledger the writer reads is scripted by the registry's own state: the first read after the projection is the one that moved.
    /// Red when: the verification read is dropped, so the registry keeps the entry the store no longer holds.
    @Test
    void mirror_whenTheStoreMovesUnderTheProjection_isRepeatedUntilItProjectsTheStoredLedger() {
        var h = new LedgerIssuerHarness();
        var moved = new AtomicBoolean();
        var writer = DrainLedgerWriter.drainLedgerWriter(() -> movedAfterProjection(h, moved),
                                                         () -> Option.some(LEADER),
                                                         h.applier(),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());

        h.admitted(A, TOKEN);
        var answer = writer.accept(A,
                                   Origin.MANAGER,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   writer.lifeOf(A),
                                   TargetRole.WORKER,
                                   DrainMirrorProjectionTest::budget,
                                   Floor::none)
                           .await(BOUND);

        assertThat(answer.isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        assertThat(moved.get()).as("instrument: the store moved after the first projection").isTrue();
        assertThat(h.registry.isDrainRequested(A)).as("the registry projects the stored ledger, which holds no entry")
                  .isFalse();
    }

    /// The requester the mirror projects is the origin of the stored entry: the manager's entry is the registry's MANAGER slot and the
    /// operator's is its OPERATOR slot. The slot is read by asking for the same requester's drain, which joins a live slot (same id as the
    /// pin held before the request) and opens a new one otherwise. Each entry is the head of its own ledger (a queued entry is pinned in no slot,
    /// #3980 D1). Red when: the two origins are mapped to each other's slot.
    @Test
    void mirror_ofAnEntryOfEachOrigin_projectsThatOriginsRequesterSlot() {
        var manager = new LedgerIssuerHarness();
        var operator = new LedgerIssuerHarness();

        assertThat(acceptedAsHead(manager, A, Origin.MANAGER)).as("instrument: the manager's ACCEPT committed").isTrue();
        assertThat(acceptedAsHead(operator, B, Origin.OPERATOR)).as("instrument: the operator's ACCEPT committed").isTrue();
        var managerPin = idOf(manager, A);
        var operatorPin = idOf(operator, B);

        assertThat(managerPin).as("instrument: the head is pinned").isNotEqualTo(Option.none());
        assertThat(manager.registry.requestDrain(A, Requester.MANAGER)).as("the manager's entry joined the MANAGER slot").isEqualTo(managerPin);
        assertThat(operator.registry.requestDrain(B, Requester.OPERATOR)).as("the operator's entry joined the OPERATOR slot").isEqualTo(operatorPin);
    }

    /// The mirror pins the head only (#3980 D1, INV-L1): a QUEUED entry is pinned in no slot, so the registry never names two targets.
    /// Red when: the mirror projects every open entry again.
    @Test
    void mirror_ofAQueuedEntry_pinsNothing_andTheRegistryHoldsTheHeadAlone() {
        var h = new LedgerIssuerHarness();

        assertThat(acceptedAsHead(h, A, Origin.MANAGER)).as("instrument: the head's ACCEPT committed").isTrue();
        assertThat(acceptedAsHead(h, B, Origin.OPERATOR)).as("instrument: the queued ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: B is queued behind A").isEqualTo(List.of(A, B));
        assertThat(h.registry.isDrainRequested(B)).as("the queued entry holds no pin").isFalse();
        assertMirrorProjectsLedger(h);
    }

    private static boolean acceptedAsHead(LedgerIssuerHarness h, NodeId target, Origin origin) {
        var writer = h.writer();

        h.admitted(target, TOKEN);

        return writer.accept(target,
                             origin,
                             AcceptId.acceptId(UUID.randomUUID()),
                             writer.lifeOf(target),
                             TargetRole.WORKER,
                             DrainMirrorProjectionTest::budget,
                             Floor::none)
                     .await(BOUND)
                     .isSuccess();
    }

    private static Option<DrainId> idOf(LedgerIssuerHarness h, NodeId node) {
        return h.registry.pinOf(node)
                         .map(DrainPin::id);
    }

    /// The store as the writer reads it, moved once: after the registry holds the entry (the projection ran) the stored ledger holds none.
    private static Option<DrainLedger> movedAfterProjection(LedgerIssuerHarness h, AtomicBoolean moved) {
        if (moved.get()) {
            return Option.some(ledgerOf());
        }

        if (h.registry.isDrainRequested(A)) {
            moved.set(true);

            return Option.some(ledgerOf());
        }

        return h.ledger();
    }

    private static Budget budget() {
        return Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    }

    private static Promise<List<Object>> answeredLate(LedgerIssuerHarness h,
                                                      AtomicInteger calls,
                                                      Promise<List<Object>> held,
                                                      AtomicReference<List<Object>> heldResults,
                                                      List<KVCommand<AetherKey>> commands) {
        if (calls.getAndIncrement() == 0) {
            heldResults.set(h.applier().apply(commands).await(BOUND).unwrap());

            return held;
        }

        return h.applier()
                .apply(commands);
    }

    /// `project(stored ledger)`: the registry holds exactly the HEAD of the stored ledger (#3980 D1), none when the ledger is empty.
    private static void assertMirrorProjectsLedger(LedgerIssuerHarness h) {
        var head = queueTargets(h.ledger()).stream().limit(1).collect(Collectors.toSet());

        assertThat(h.registry.drainTargets()).as("the registry holds exactly the head of the stored ledger: " + head)
                  .isEqualTo(Set.copyOf(head));
    }
}
