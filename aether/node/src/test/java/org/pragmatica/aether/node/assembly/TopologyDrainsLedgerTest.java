// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.ledgerOf;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.openBy;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;


/// #3413 P11a B3+B6: the topology manager's drains over the real writer. The request is the ledger's ACCEPT (origin MANAGER) and the clear is
/// its END CLEARED; a clear that does not commit is absorbed (FER, degrade forward: the entry stays and ends at its own next END), and this
/// class pins that absorbed behaviour, because a comment in `TopologyDrains#clear` never fails when violated.
class TopologyDrainsLedgerTest {
    private static final long TOKEN = 7L;
    private static final NodeId WORKER_1 = NodeId.nodeId("worker-1").unwrap();
    private static final NodeId WORKER_2 = NodeId.nodeId("worker-2").unwrap();

    @Test
    void request_thenClear_commitsTheAcceptAndTheEnd() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        h.admitted(A, TOKEN);
        var accepted = topology.request(A, freshAttempt()).await(BOUND);

        assertThat(accepted.isSuccess()).as("the ACCEPT commits: %s", accepted).isTrue();
        assertThat(queueTargets(h.ledger())).as("the accepted entry is queued").containsExactly(A);
        topology.clear(A);
        assertThat(queueTargets(h.ledger())).as("END CLEARED removed the entry").isEmpty();
        assertThat(h.registry.isDrainRequested(A)).as("the registry mirror follows the ledger").isFalse();
    }

    /// #4457: one departure runs at a time, so membership is told of a drain when the drain is commanded, never while it waits: a waiting node is an
    /// ordinary member. Red when: membership is told of a drain once the ledger accepted it.
    @Test
    void drainsOfTwoNodes_membershipIsToldOfEachOnlyWhenItIsCommanded() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();
        var told = new CopyOnWriteArrayList<NodeId>();
        var sink = topology.sink(told::add);

        asWorker(h, WORKER_1);
        asWorker(h, WORKER_2);
        sink.activated(sink.activating());
        assertThat(sink.request(WORKER_1, DrainGate.always()).await(BOUND).isSuccess()).as("instrument: the first ACCEPT committed").isTrue();
        assertThat(sink.request(WORKER_2, DrainGate.always()).await(BOUND).isSuccess()).as("instrument: the second ACCEPT committed").isTrue();
        assertThat(sink.queue().targets()).as("both drains are asked for").containsExactlyInAnyOrder(WORKER_1, WORKER_2);
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
             .untilAsserted(() -> assertThat(told).as("only the commanded drain is told").containsExactly(WORKER_1));

        topology.clear(WORKER_1);

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
             .untilAsserted(() -> assertThat(told).as("the second drain is told once it is commanded").containsExactly(WORKER_1, WORKER_2));
        assertThat(sink.queue().targets()).as("the ended drain is no longer asked for").containsExactly(WORKER_2);
    }

    /// #4457: a drain still open when this node leads again is commanded anew, so membership is told of it once in each tenure: what membership forgot
    /// between the two is said again. Red when: a drain is told once for the life of the node.
    @Test
    void drainOpenAcrossTwoTenures_membershipIsToldOfItOnceInEach() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();
        var told = new CopyOnWriteArrayList<NodeId>();
        var sink = topology.sink(told::add);

        asWorker(h, WORKER_1);
        sink.activated(sink.activating());
        assertThat(sink.request(WORKER_1, DrainGate.always()).await(BOUND).isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
             .untilAsserted(() -> assertThat(told).as("told once in the first tenure").containsExactly(WORKER_1));

        sink.deactivated();
        sink.activated(sink.activating());

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
             .untilAsserted(() -> assertThat(told).as("told once more in the second tenure").containsExactly(WORKER_1, WORKER_1));
    }

    /// w17 (#3413 G44): the ACCEPT the manager's request commits carries the life of the target the membership view holds, not 0 ("unknown").
    @Test
    void request_commitsTheEntryAtTheLifeOfTheTarget() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        h.admitted(A, TOKEN);
        var life = h.writer().lifeOf(A);

        assertThat(life).as("instrument: the membership view holds a life for the target").isPositive();
        assertThat(topology.request(A, freshAttempt()).await(BOUND).isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        assertThat(h.ledger().unwrap().queue()).singleElement()
                  .satisfies(entry -> assertThat(entry.incarnation()).as("the life the ACCEPT named").isEqualTo(life));
    }

    /// w19 (#3413 G44, G44.1a): the END of a requested attempt names the life its ACCEPT was for. The entry is gone when the END arrives, so the END
    /// commits the marker naming the attempt, and the marker's life is the one the END carried.
    @Test
    void clear_ofARequestedAttempt_whoseEntryIsGone_recordsTheMarkerAtTheLifeOfTheAccept() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();
        var attempt = freshAttempt();

        h.admitted(A, TOKEN);
        var life = h.writer().lifeOf(A);

        assertThat(topology.request(A, attempt).await(BOUND).isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        assertThat(h.writer().end(A, EndKind.CLEARED, attempt, life).await(BOUND).isSuccess()).as("instrument: the entry is ended by the first END").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is gone").isEmpty();
        topology.clear(A);

        assertThat(life).as("instrument: a life that 0 is not").isPositive();
        assertThat(h.ledger().unwrap().endedAttempts()).singleElement()
                  .satisfies(marker -> {
                      assertThat(marker.acceptId()).isEqualTo(attempt);
                      assertThat(marker.life()).as("the life of the ACCEPT").isEqualTo(life);
                  });
    }

    /// w18 (#3413 G44, G43, G44.1a): an adopted attempt is held with the committed entry's own life, and its END names it. The entry is gone when the
    /// END arrives, so the marker's life is the adopted entry's.
    @Test
    void clear_ofAnAdoptedAttempt_recordsTheMarkerAtTheLifeOfTheAdoptedEntry() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();
        var entry = OpenDrain.openDrain(A, freshAttempt(), TOKEN, Origin.MANAGER, false, Option.none(), 4L);

        assertThat(h.commit(Option.none(), ledgerOf(entry))).as("instrument: the earlier leader's entry is committed").isTrue();
        topology.sink(_ -> {}).adopt(entry);
        assertThat(h.writer().end(A, EndKind.CLEARED, entry.acceptId(), 4L).await(BOUND).isSuccess()).as("instrument: the entry is ended by the first END").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is gone").isEmpty();
        topology.clear(A);

        assertThat(h.ledger().unwrap().endedAttempts()).singleElement()
                  .satisfies(marker -> {
                      assertThat(marker.acceptId()).isEqualTo(entry.acceptId());
                      assertThat(marker.life()).as("the adopted entry's own life").isEqualTo(4L);
                  });
    }

    /// The ACCEPT commits through the fixture's store; every later transaction (the END) fails at the apply seam.
    @Test
    void clear_whoseEndFailsToCommit_doesNotThrow_andLeavesTheLedgerAsItWas() {
        var h = new LedgerIssuerHarness();
        var failures = new AtomicInteger();
        var acceptCommitted = new AtomicBoolean();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> acceptCommitted.getAndSet(true)
                                                                     ? countedFailure(failures)
                                                                     : h.applier()
                                                                        .apply(commands),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var topology = h.topologyDrainsOver(writer);

        h.admitted(A, TOKEN);
        assertThat(topology.request(A,
                                    freshAttempt()).await(BOUND).isSuccess()).as("instrument: the ACCEPT committed")
                  .isTrue();
        assertThatCode(() -> topology.clear(A)).as("a failed END is absorbed").doesNotThrowAnyException();
        assertThat(failures.get()).as("instrument: the END reached the apply seam and failed there").isPositive();
        assertThat(writer.queuedTargets()).as("the committed ledger still names A").containsExactly(A);
    }

    /// G35 E1: the clear names the attempt it asked for; a clear of a target no attempt asked for ends nothing, whoever's entry is open.
    @Test
    void clear_ofATargetNoAttemptAskedFor_endsNothing() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        assertThat(h.commit(Option.none(),
                            ledgerOf(openBy(A, TOKEN, false, Origin.MANAGER)))).as("instrument: the entry is committed")
                  .isTrue();
        topology.clear(A);
        assertThat(queueTargets(h.ledger())).as("an entry no attempt of this manager opened stays").containsExactly(A);
    }

    /// G35 E1 under G37: an attempt asks for an entry another issuer's attempt opened (not this manager's) and is refused; the refused attempt is
    /// no owner of that entry (G39 clause 3: a refused request records nothing), so its clear ends nothing.
    @Test
    void clear_ofALaterAttemptThatWasRefused_leavesTheEarlierAttemptsEntry() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        h.admitted(A, TOKEN);
        assertThat(h.commit(Option.none(),
                            ledgerOf(openBy(A, TOKEN, false, Origin.MANAGER)))).as("instrument: the earlier attempt's entry is committed")
                  .isTrue();
        assertThat(topology.request(A,
                                    freshAttempt()).await(BOUND).isFailure()).as("instrument: the later attempt is refused")
                  .isTrue();
        topology.clear(A);
        assertThat(queueTargets(h.ledger())).as("the refused attempt's clear left the earlier attempt's entry")
                  .containsExactly(A);
    }

    /// G35 E1: the clear of one target ends the entries the attempts asked for THAT target, and no other target's. Two attempts hold two entries; the
    /// clear of one leaves the other. Red when: the clear matches every held attempt.
    @Test
    void clear_ofOneTarget_leavesTheEntryOfAnotherTargetsAttempt() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        asWorker(h, WORKER_1);
        asWorker(h, WORKER_2);
        assertThat(topology.request(WORKER_1,
                                    freshAttempt()).await(BOUND).isSuccess()).as("instrument: the first ACCEPT committed")
                  .isTrue();
        assertThat(topology.request(WORKER_2,
                                    freshAttempt()).await(BOUND).isSuccess()).as("instrument: the second ACCEPT committed")
                  .isTrue();
        topology.clear(WORKER_1);
        assertThat(queueTargets(h.ledger())).as("only the cleared target's entry ended").containsExactly(WORKER_2);
    }

    /// G39 clause 3: a refused ACCEPT records nothing, so the attempt is not held. A held attempt that never settles would stay for the life of the
    /// process, one per refused request. The held set is read where it lives; the committed attempt is the positive control (it is held until its clear).
    /// Red when: a refused attempt stays held.
    @Test
    void request_whichTheLedgerRefuses_isNotHeld_andACommittedOneIsHeldUntilItsClear() throws Exception {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        h.admitted(A, TOKEN);
        assertThat(h.commit(Option.none(),
                            ledgerOf(openBy(A, TOKEN, false, Origin.OPERATOR)))).as("instrument: another origin's entry is committed")
                  .isTrue();
        assertThat(topology.request(A,
                                    freshAttempt()).await(BOUND).isFailure()).as("instrument: the ACCEPT is refused")
                  .isTrue();
        assertThat(heldAttempts(topology)).as("a refused ACCEPT is forgotten").isZero();
        asWorker(h, WORKER_1);
        assertThat(topology.request(WORKER_1,
                                    freshAttempt()).await(BOUND).isSuccess()).as("instrument: this ACCEPT committed")
                  .isTrue();
        assertThat(heldAttempts(topology)).as("control: a committed ACCEPT is held").isEqualTo(1);
        topology.clear(WORKER_1);
        assertThat(heldAttempts(topology)).as("control: its END leaves it").isZero();
    }

    /// G39: an END the ledger did not answer (here: no result under the transaction's id) is issued again after the retry delay, so the entry
    /// still ends. Red when: an unanswered END is treated as refused and the attempt leaves with the entry in the ledger.
    @Test
    void clear_whoseEndGetsNoResult_isIssuedAgain_andTheEntryEnds() {
        var h = new LedgerIssuerHarness();
        var calls = new AtomicInteger();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> calls.incrementAndGet() == 2
                                                                     ? Promise.success(List.<Object> of())
                                                                     : h.applier()
                                                                        .apply(commands),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var topology = h.topologyDrainsOver(writer);

        h.admitted(A, TOKEN);
        assertThat(topology.request(A,
                                    freshAttempt()).await(BOUND).isSuccess()).as("instrument: the ACCEPT committed")
                  .isTrue();
        topology.clear(A);
        assertThat(calls.get()).as("instrument: the first END reached the apply seam and got no result").isEqualTo(2);
        assertThat(queueTargets(h.ledger())).as("instrument: the unanswered END did not commit").containsExactly(A);
        await().atMost(Duration.ofSeconds(10))
             .untilAsserted(() -> assertThat(queueTargets(h.ledger())).as("the END was issued again")
                                            .isEmpty());
    }

    /// G39: an ACCEPT whose outcome is unknown (it committed, the answer was lost) is ended after the retry delay, so the entry it may have opened
    /// does not stay. Control of the pin below: the same attempt, still held when the delay ends, is ended.
    @Test
    void request_whoseOutcomeIsUnknown_isEndedAfterTheDelay_whileStillHeld() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrainsOver(writerWhoseFirstCommitAnswerIsLost(h));

        h.admitted(A, TOKEN);
        assertThat(topology.request(A,
                                    freshAttempt()).await(BOUND).isFailure()).as("instrument: the ACCEPT's answer was lost")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT committed").containsExactly(A);
        await().atMost(Duration.ofSeconds(10))
             .untilAsserted(() -> assertThat(queueTargets(h.ledger())).as("the unknown ACCEPT was ended after the delay")
                                            .isEmpty());
    }

    /// An attempt handed over (an eviction left its command in the ledger, `DrainSink#handOver`) while its delayed END was pending is no longer held,
    /// so the delayed END does not run: the entry stays for the node's DEAD edge. Red when: the delayed END runs for an attempt that is not the held
    /// one (the held-identity check of `TopologyDrains#endIfStillHeld` is dropped; #3413 G44 survivor).
    @Test
    void request_whoseOutcomeIsUnknown_andIsHandedOver_isNotEndedAfterTheDelay() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrainsOver(writerWhoseFirstCommitAnswerIsLost(h));
        var attempt = freshAttempt();

        h.admitted(A, TOKEN);
        assertThat(topology.request(A, attempt).await(BOUND).isFailure()).as("instrument: the ACCEPT's answer was lost")
                  .isTrue();
        topology.sink(_ -> {}).handOver(A, attempt);
        await().pollDelay(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(8)).until(() -> true);
        assertThat(queueTargets(h.ledger())).as("the handed-over attempt's entry stays: its delayed END did not run")
                  .containsExactly(A);
    }

    /// The first ledger transaction commits through the fixture's store and answers with a failure that is neither a refusal nor a writer failure:
    /// the ACCEPT's outcome is unknown to the caller.
    private static DrainLedgerWriter writerWhoseFirstCommitAnswerIsLost(LedgerIssuerHarness h) {
        var calls = new AtomicInteger();

        return DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                   () -> Option.some(LEADER),
                                                   commands -> calls.incrementAndGet() == 1
                                                               ? h.applier()
                                                                  .apply(commands)
                                                                  .flatMap(_ -> Causes.cause("answer lost").<List<Object>> promise())
                                                               : h.applier()
                                                                  .apply(commands),
                                                   h.tokens,
                                                   h.registry,
                                                   h.membership());
    }

    private static void asWorker(LedgerIssuerHarness h, NodeId node) {
        h.admitted(node, TOKEN);
        h.labelled(node, "worker");
    }

    private static int heldAttempts(TopologyDrains topology) throws Exception {
        var field = TopologyDrains.class.getDeclaredField("held");

        field.setAccessible(true);

        return ((Map<?, ?>) field.get(topology)).size();
    }

    private static Promise<List<Object>> countedFailure(AtomicInteger attempts) {
        attempts.incrementAndGet();

        return Causes.cause("apply failed").promise();
    }
}
