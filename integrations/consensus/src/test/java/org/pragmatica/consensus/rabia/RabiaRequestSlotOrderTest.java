package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.ScheduledCluster.Delivery;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/// Invariant: a request completes only with a slot that was decided after the request was submitted.
///
/// Three real engines; the test delivers every message itself, in emission order per link. One replica's inbound links are
/// slow: it is still in slot `s-1` while the other two decide `s-1`, `s` (its first submission) and `s+1` (another
/// replica's command). It then submits the same commands again and only afterwards receives the traffic of `s`.
class RabiaRequestSlotOrderTest {
    private static final TimeSpan COMPLETES = TimeSpan.timeSpan(10).seconds();
    /// How long a request that must stay open is observed. It decides no ordering: no message is delivered meanwhile.
    private static final TimeSpan STAYS_OPEN = TimeSpan.timeSpan(1).seconds();
    /// Tasks an engine may chain from one delivery (decide, commit, release, start the next slot), with margin.
    private static final int CHAINED_TASKS = 8;

    private final Map<Integer, Deque<Delivery>> toSlow = new HashMap<>();
    private ScheduledCluster cluster;
    private int slow;
    private int peer;
    private int otherPeer;
    private boolean newBatchesLost;

    @BeforeEach
    void startCluster() {
        cluster = new ScheduledCluster(3, 0);
        cluster.allowIdenticalCommands = true;
        cluster.start();
        cluster.pumpUntil(() -> cluster.pending.isEmpty() && cluster.parked.isEmpty() && cluster.emitted.isEmpty());
        cluster.sent.clear();
        slow = firstInProposalOrder(cluster.members);
        peer = (slow + 1) % 3;
        otherPeer = (slow + 2) % 3;
        toSlow.put(peer, new ArrayDeque<>());
        toSlow.put(otherPeer, new ArrayDeque<>());
    }

    @AfterEach
    void stopCluster() {
        cluster.stop();
    }

    /// Two barriers have identical content. The second is submitted after `between` was acknowledged elsewhere, so
    /// completing it promises that `between` has applied here.
    @Test
    void repeatedBarrier_completesOnlyAfterSlotsDecidedBeforeItsSubmission() {
        var second = submitAgainAfterAnInterveningSlot("barrier", "between");

        deliverToSlowUntilApplied("barrier");

        assertThat(second.await(STAYS_OPEN).isSuccess())
            .as("second barrier completed while the slow replica had applied only %s", applied(slow))
            .isFalse();

        deliverEverything();

        assertThat(second.await(COMPLETES).isSuccess()).as("CONTROL: the second barrier completes in the end").isTrue();
        assertThat(applied(slow)).containsExactly("previous", "barrier", "between", "barrier");
    }

    /// An ordinary write with the content of an earlier one, submitted after a different write to the same key was
    /// acknowledged: once it is acknowledged, it is the last write.
    @Test
    void repeatedWrite_acknowledgedAfterAnInterveningWrite_isTheLastWriteApplied() {
        var second = submitAgainAfterAnInterveningSlot("put k=1", "put k=2");

        deliverToSlowUntilApplied("put k=1");
        deliverEverything();

        assertThat(second.await(COMPLETES).isSuccess()).as("CONTROL: the second put is acknowledged").isTrue();
        assertThat(applied(slow).getLast()).as("last write of %s", applied(slow)).isEqualTo("put k=1");
        assertThat(applied(peer)).isEqualTo(applied(slow));
    }

    /// Every Decision broadcast for one slot carries the same correlation ids, whichever replica evaluated it.
    @Test
    void decisionsOfOneSlot_carryTheSameCorrelationIdsOnEveryReplica() {
        submitAgainAfterAnInterveningSlot("barrier", "between");

        deliverToSlowUntilApplied("barrier");
        deliverEverything();

        assertThat(correlationIdsBySlot()).allSatisfy((slot, ids) -> assertThat(ids).as("ids decided for %s", slot).hasSize(1));
    }

    /// Runs the schedule up to the second submission and returns its promise. Nothing of the slot that carries the first
    /// submission has reached the slow replica yet.
    private Promise<List<String>> submitAgainAfterAnInterveningSlot(String repeated, String between) {
        var previous = submit(peer, "previous");
        exchange();
        deliverToSlowThroughFirstProposal();
        exchange();

        submit(slow, repeated);
        exchange();
        assertThat(applied(peer)).as("CONTROL: the peers decided the first submission").containsExactly("previous", repeated);

        var intervening = submit(peer, between);
        exchange();
        assertThat(previous.await(COMPLETES).isSuccess()).as("CONTROL: the previous command is acknowledged").isTrue();
        assertThat(intervening.await(COMPLETES).isSuccess()).as("CONTROL: the intervening command is acknowledged").isTrue();
        assertThat(applied(slow)).as("CONTROL: the slow replica is still in the previous slot").isEmpty();

        // Dissemination is best effort: from here on a batch travels only inside proposals.
        newBatchesLost = true;
        var second = submit(slow, repeated);
        exchange();
        assertThat(second.isResolved()).as("CONTROL: the second submission is open").isFalse();

        return second;
    }

    private Promise<List<String>> submit(int replica, String value) {
        return cluster.engines.get(replica).apply(List.of(new TestCommand(value)));
    }

    /// The slow replica enters the previous slot and votes there; everything behind that proposal stays in flight.
    private void deliverToSlowThroughFirstProposal() {
        var link = toSlow.get(peer);
        var proposed = false;

        while (!proposed && !link.isEmpty()) {
            proposed = link.peek().message() instanceof Propose<?>;
            deliver(link.poll());
        }

        assertThat(proposed).as("CONTROL: the slow replica received the previous slot's proposal").isTrue();
    }

    /// One link at a time, one message at a time, stopping at the first message after which `value` has applied.
    private void deliverToSlowUntilApplied(String value) {
        for (var link : List.of(toSlow.get(peer), toSlow.get(otherPeer))) {
            while (!applied(slow).contains(value) && !link.isEmpty()) {
                deliver(link.poll());
            }
        }

        assertThat(applied(slow)).as("CONTROL: applied up to the first submission and no further").containsExactly("previous", value);
    }

    private void deliverEverything() {
        exchange();
        while (toSlow.values().stream().anyMatch(link -> !link.isEmpty())) {
            toSlow.values().forEach(this::deliverNext);
            exchange();
        }
    }

    private void deliverNext(Deque<Delivery> link) {
        if (!link.isEmpty()) {
            deliver(link.poll());
        }
    }

    /// Delivers all traffic towards the two fast replicas until none is left; traffic towards the slow one queues per link.
    private void exchange() {
        settle();
        for (var delivery = cluster.emitted.poll(); delivery != null; delivery = nextEmitted()) {
            if (delivery.target() == slow) {
                toSlow.get(delivery.source()).add(delivery);
            } else {
                deliver(delivery);
            }
        }
    }

    private Delivery nextEmitted() {
        settle();

        return cluster.emitted.poll();
    }

    private void deliver(Delivery delivery) {
        if (delivery.message() instanceof NewBatch<?> newBatch) {
            deliverNewBatch(delivery.target(), newBatch);
        } else {
            cluster.deliver(delivery);
        }

        settle();
    }

    private void deliverNewBatch(int target, NewBatch<?> newBatch) {
        if (!newBatchesLost) {
            cluster.engines.get(target).handleNewBatch(newBatch);
        }
    }

    private void settle() {
        IntStream.range(0, CHAINED_TASKS).forEach(_ -> cluster.settle());
    }

    private List<String> applied(int replica) {
        return cluster.machines.get(replica).getProcessedCommands().stream().map(TestCommand::value).toList();
    }

    private Map<Phase, Set<List<CorrelationId>>> correlationIdsBySlot() {
        return cluster.sent.stream()
                           .filter(Decision.class::isInstance)
                           .map(message -> (Decision<?>) message)
                           .collect(Collectors.groupingBy(Decision::phase,
                                                          Collectors.mapping(decision -> decision.value().correlationIds(),
                                                                             Collectors.toSet())));
    }

    /// The replica whose own proposal comes first when a slot's proposals are iterated: `PhaseData` keeps them in a
    /// `ConcurrentHashMap` keyed by node id, so the order is a function of the ids ("voter-0".."voter-2") alone.
    private static int firstInProposalOrder(List<NodeId> members) {
        var order = new ConcurrentHashMap<NodeId, Integer>();

        IntStream.range(0, members.size()).forEach(index -> order.put(members.get(index), index));

        return order.values().iterator().next();
    }
}
