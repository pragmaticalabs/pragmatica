package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.ScheduledCluster.Delivery;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Invariant: a request completes only with a slot that was decided after the request was submitted.
///
/// Real engines; the test delivers every message itself, in emission order per link. The inbound links of the lagging
/// replicas are slow. With three voters one replica lags: it is still in slot `s-1` while the other two decide `s-1`, `s`
/// (its first submission) and `s+1` (another replica's command). It then submits the same commands again and only
/// afterwards receives the traffic of `s`. With five voters two replicas lag, and the request is submitted on one of them
/// while the other one evaluates slot `s`.
class RabiaRequestSlotOrderTest {
    private static final TimeSpan COMPLETES = TimeSpan.timeSpan(10).seconds();
    /// How long a request that must stay open is observed. It decides no ordering: no message is delivered meanwhile.
    private static final TimeSpan STAYS_OPEN = TimeSpan.timeSpan(1).seconds();
    /// Tasks an engine may chain from one delivery (decide, commit, release, start the next slot), with margin.
    private static final int CHAINED_TASKS = 8;

    private final Map<Link, Deque<Delivery>> inFlight = new HashMap<>();
    private final List<Delivery> disseminated = new ArrayList<>();
    /// The source of every submission here. Pending batches are decided in the order of their stamps, and stamps that the engines mint themselves
    /// within one millisecond have no order between engines (#4334): one source gives the order of the calls.
    private final SubmissionIds submissionIds = SubmissionIds.submissionIds();
    private Set<Integer> lagging = Set.of();
    private ScheduledCluster cluster;
    private int slow;
    private int peer;
    private int otherPeer;
    private boolean newBatchesLost;
    private int newBatchCopies = 1;

    /// A directed link between two replicas.
    private record Link(int source, int target) {}

    @BeforeEach
    void startThreeVoters() {
        startVoters(3);
        peer = (slow + 1) % 3;
        otherPeer = (slow + 2) % 3;
        lagging = Set.of(slow);
    }

    private void startVoters(int size) {
        cluster = new ScheduledCluster(size, 0);
        cluster.allowIdenticalCommands = true;
        cluster.start();
        cluster.pumpUntil(() -> cluster.pending.isEmpty() && cluster.parked.isEmpty() && cluster.emitted.isEmpty());
        cluster.sent.clear();
        slow = firstInProposalOrder(cluster.members);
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

    /// Five voters, two of them lagging in slot `s-1`: `evaluator` and `requester`. The other three decide `s` (a barrier)
    /// and `s+1` (`between`). The requester then submits a barrier of its own; its dissemination reaches the evaluator, which
    /// evaluates slot `s` itself and announces the Decision to the requester. No quorum is split and no message is lost that
    /// the protocol needs, yet a shared batch id would complete the requester's barrier with slot `s`.
    @Test
    void barrierOnALaggingReplica_isNotCompletedByAnotherLaggingReplicasDecisionOfAnEarlierSlot() {
        stopCluster();
        startVoters(5);
        var evaluator = slow;
        var requester = (evaluator + 1) % 5;
        peer = (evaluator + 2) % 5;
        lagging = Set.of(evaluator, requester);
        var fast = List.of(peer, (evaluator + 3) % 5, (evaluator + 4) % 5);

        submit(peer, "previous");
        settle();
        submit(peer, "barrier");
        exchange();
        deliverThrough(new Link(peer, evaluator), delivery -> carriesNewBatch(delivery, "barrier"));
        deliverThrough(new Link(peer, requester), delivery -> delivery.message() instanceof Propose<?>);
        exchange();
        assertThat(applied(peer)).as("CONTROL: three voters decided the first barrier").containsExactly("previous", "barrier");

        var intervening = submit(peer, "between");
        exchange();
        assertThat(intervening.await(COMPLETES).isSuccess()).as("CONTROL: the intervening command is acknowledged").isTrue();
        assertThat(applied(evaluator)).as("CONTROL: the evaluator is in the previous slot").isEmpty();
        assertThat(applied(requester)).as("CONTROL: the requester is in the previous slot").isEmpty();

        newBatchesLost = true;
        var request = submit(requester, "barrier");
        exchange();
        disseminate(new Link(requester, evaluator), "barrier");

        fast.forEach(source -> deliverBefore(new Link(source, evaluator), delivery -> carriesDecision(delivery, "barrier")));
        fast.forEach(source -> deliverUntilApplied(new Link(source, evaluator), "barrier"));
        assertThat(applied(evaluator)).as("CONTROL: the evaluator applied slot s and no further").containsExactly("previous", "barrier");

        exchange();

        deliverUntilApplied(new Link(peer, requester), "previous");
        deliverUntilApplied(new Link(evaluator, requester), "barrier");
        assertThat(applied(requester)).as("CONTROL: the requester applied slot s from the evaluator's Decision").containsExactly("previous", "barrier");

        assertThat(request.await(STAYS_OPEN).isSuccess())
            .as("the barrier completed while its replica had applied only %s", applied(requester))
            .isFalse();

        deliverEverything();

        assertThat(request.await(COMPLETES).isSuccess()).as("CONTROL: the barrier completes in the end").isTrue();
        assertThat(applied(requester)).containsExactly("previous", "barrier", "between", "barrier");
        assertThat(applied(evaluator)).isEqualTo(applied(requester));
        assertThat(correlationIdsBySlot()).allSatisfy((slot, ids) -> assertThat(ids).as("ids decided for %s", slot).hasSize(1));
    }

    /// Re-delivery stays idempotent: copies of one `NewBatch` that arrive before and after its slot are one submission.
    @Test
    void newBatchDeliveredAgain_beforeAndAfterItsCommit_appliesOnceWithOneCorrelationId() {
        submit(peer, "previous");
        settle();
        var request = submit(peer, "once");
        exchange();
        newBatchCopies = 2;
        deliverThrough(new Link(peer, slow), delivery -> carriesNewBatch(delivery, "once"));
        assertThat(applied(slow)).as("CONTROL: both copies arrived before the slot").isEmpty();

        // The slow replica evaluates the slot itself, from its own proposal, which it built from both copies.
        lagging.forEach(target -> List.of(peer, otherPeer)
                                      .forEach(source -> deliverBefore(new Link(source, target),
                                                                       delivery -> carriesDecision(delivery, "once"))));
        assertThat(applied(slow)).as("CONTROL: the slow replica decided the slot itself").containsExactly("previous", "once");
        deliverEverything();
        assertThat(request.await(COMPLETES).isSuccess()).as("CONTROL: the request completes").isTrue();

        List.copyOf(disseminated).forEach(this::deliver);
        deliverEverything();

        assertThat(IntStream.range(0, 3).mapToObj(this::applied)).allSatisfy(log -> assertThat(log).containsExactly("previous", "once"));
        assertThat(correlationIdsBySlot()).allSatisfy((slot, ids) -> assertThat(ids).as("ids decided for %s", slot)
                                                                                    .singleElement()
                                                                                    .satisfies(list -> assertThat(list).hasSize(1)));
    }

    /// Every voter holds every batch before the first slot is decided, so only the order of the pending batches decides.
    @Test
    void pendingBatches_areDecidedInSubmissionOrder_whateverTheirContent() {
        var values = IntStream.range(0, 8).mapToObj(index -> "write " + index).toList();

        holdTheFirstSlotOpen();
        IntStream.range(0, values.size()).forEach(index -> submit(index % 3, values.get(index)));
        deliverEveryNewBatch();
        deliverEverything();

        var expected = Stream.concat(Stream.of("previous"), values.stream()).toList();
        assertThat(IntStream.range(0, 3).mapToObj(this::applied)).allSatisfy(log -> assertThat(log).isEqualTo(expected));
    }

    /// A sweep re-issues a write whose first attempt timed out at its caller and is still pending here; a reload then
    /// writes a newer value. The reload was submitted last, so it stands, for each of several keys.
    @Test
    void reloadAfterATimedOutWriteAndItsReissue_isTheLastWriteApplied() {
        var stale = IntStream.range(0, 4).mapToObj(key -> "put k" + key + "=stale").toList();
        var reloaded = IntStream.range(0, 4).mapToObj(key -> "put k" + key + "=reloaded").toList();

        holdTheFirstSlotOpen();
        stale.forEach(value -> submit(slow, value));
        stale.forEach(value -> submit(peer, value));
        reloaded.forEach(value -> submit(peer, value));
        deliverEveryNewBatch();
        deliverEverything();

        assertThat(IntStream.range(0, 3).mapToObj(this::applied))
            .allSatisfy(log -> assertThat(log).endsWith(reloaded.toArray(String[]::new)).containsAll(stale));
    }

    /// Invariant (#4333): one submission id takes one slot's effect, and a retry never moves the write behind a later one.
    /// The first attempt is still pending when the retry arrives, on the same core or on another one; a newer write follows.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retryOfAPendingSubmission_appliesOnce_beforeTheLaterWrite_andAnswersBothAttempts(boolean sameCore) {
        var submission = submissionIds.next();

        holdTheFirstSlotOpen();
        var first = submit(slow, submission, "put k=old");
        var retry = submit(sameCore ? slow : peer, submission, "put k=old");
        var later = submit(peer, "put k=new");
        deliverEveryNewBatch();
        deliverEverything();

        assertThat(IntStream.range(0, 3).mapToObj(this::applied))
            .allSatisfy(log -> assertThat(log).containsExactly("previous", "put k=old", "put k=new"));
        assertThat(first.await(COMPLETES).unwrap()).as("the first attempt").containsExactly("result:put k=old");
        assertThat(retry.await(COMPLETES).unwrap()).as("the retry").containsExactly("result:put k=old");
        assertThat(later.await(COMPLETES).unwrap()).as("the later write").containsExactly("result:put k=new");
    }

    /// Invariant (#4333): a submission a replica knows as committed takes no second slot. Any replica that applied it answers
    /// the retry itself: nothing is queued and nothing is sent.
    @Test
    void retryOfACommittedSubmission_isAnsweredFromTheLedger_onEveryReplica() {
        var submission = submissionIds.next();
        var first = submit(peer, submission, "once");
        deliverEverything();
        assertThat(first.await(COMPLETES).isSuccess()).as("CONTROL: the first attempt is acknowledged").isTrue();
        assertThat(IntStream.range(0, 3).mapToObj(this::applied)).as("CONTROL: applied everywhere")
                                                                  .allMatch(List.of("once")::equals);
        var batchId = Batch.create(cluster.machines.getFirst().serializer(), submission, List.of(new TestCommand("once"))).id().id();

        for (int replica = 0; replica < 3; replica++) {
            var retry = submit(replica, submission, "once").await(COMPLETES);
            settle();

            assertThat(retry).isEqualTo(new ConsensusError.AlreadyCommitted(cluster.members.get(replica), batchId, CommittedOutcome.APPLIED).result());
            assertThat(cluster.engines.get(replica).pendingBatchCountForTesting()).as("nothing queued on %s", replica).isZero();
            assertThat(cluster.emitted).as("nothing sent by %s", replica)
                                       .noneMatch(delivery -> delivery.message() instanceof NewBatch<?> || delivery.message() instanceof Propose<?>);
        }

        deliverEverything();
        assertThat(IntStream.range(0, 3).mapToObj(this::applied)).allMatch(List.of("once")::equals);
    }

    /// Invariant (#4333): an answer belongs to the commands it was asked for. Other commands under a used submission id are
    /// another batch: each caller gets the results of its own.
    @Test
    void otherCommandsUnderAPendingSubmissionId_getTheirOwnResults() {
        var submission = submissionIds.next();

        holdTheFirstSlotOpen();
        var one = submit(peer, submission, "one");
        var other = submit(peer, submission, "other");
        deliverEveryNewBatch();
        deliverEverything();

        assertThat(one.await(COMPLETES).unwrap()).containsExactly("result:one");
        assertThat(other.await(COMPLETES).unwrap()).containsExactly("result:other");
        assertThat(applied(peer)).containsExactlyInAnyOrder("previous", "one", "other");
    }

    /// Every replica has proposed `previous` in the first slot and none can decide it: all traffic waits on its link.
    private void holdTheFirstSlotOpen() {
        lagging = Set.of(0, 1, 2);
        submit(peer, "previous");
        exchange();
        List.of(slow, otherPeer)
            .forEach(target -> deliverThrough(new Link(peer, target), delivery -> delivery.message() instanceof Propose<?>));
        exchange();
    }

    /// Delivers on every link up to its last `NewBatch`; what the replicas answer stays in flight.
    private void deliverEveryNewBatch() {
        exchange();
        List.copyOf(inFlight.values()).forEach(this::deliverThroughLastNewBatch);

        var pending = cluster.engines.stream().map(engine -> engine.pendingBatchCountForTesting()).toList();
        assertThat(IntStream.range(0, 3).mapToObj(this::applied)).as("CONTROL: no slot is decided yet").allMatch(List::isEmpty);
        assertThat(Set.copyOf(pending)).as("CONTROL: every voter holds the same batches: %s", pending).hasSize(1);
    }

    private void deliverThroughLastNewBatch(Deque<Delivery> link) {
        while (link.stream().anyMatch(delivery -> delivery.message() instanceof NewBatch<?>)) {
            deliver(link.poll());
        }
    }

    /// Runs the schedule up to the second submission and returns its promise. Nothing of the slot that carries the first
    /// submission has reached the slow replica yet.
    private Promise<List<String>> submitAgainAfterAnInterveningSlot(String repeated, String between) {
        var previous = submit(peer, "previous");
        exchange();
        deliverThrough(new Link(peer, slow), delivery -> delivery.message() instanceof Propose<?>);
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
        return submit(replica, submissionIds.next(), value);
    }

    private Promise<List<String>> submit(int replica, CorrelationId submission, String value) {
        return cluster.engines.get(replica).apply(submission, List.of(new TestCommand(value)));
    }

    /// Delivers on `link` up to and including the first message that matches; everything behind it stays in flight.
    private void deliverThrough(Link link, Predicate<Delivery> last) {
        deliverBefore(link, last);
        assertThat(queue(link)).as("CONTROL: the awaited message travels on %s", link).isNotEmpty();
        deliver(queue(link).poll());
    }

    /// Delivers on `link` up to the first message that matches; that one and everything behind it stay in flight.
    private void deliverBefore(Link link, Predicate<Delivery> stop) {
        while (!queue(link).isEmpty() && !stop.test(queue(link).peek())) {
            deliver(queue(link).poll());
        }
    }

    /// Hands the target the `NewBatch` that carries `value`, although dissemination is otherwise lost by now.
    private void disseminate(Link link, String value) {
        var newBatches = queue(link).stream().filter(delivery -> carriesNewBatch(delivery, value)).toList();

        assertThat(newBatches).as("CONTROL: one NewBatch of %s travels on %s", value, link).hasSize(1);
        cluster.engines.get(link.target()).handleNewBatch((NewBatch<?>) newBatches.getFirst().message());
        settle();
    }

    private static boolean carriesNewBatch(Delivery delivery, String value) {
        return delivery.message() instanceof NewBatch<?> newBatch && newBatch.batch().commands().contains(new TestCommand(value));
    }

    private static boolean carriesDecision(Delivery delivery, String value) {
        return delivery.message() instanceof Decision<?> decision && decision.value().commands().contains(new TestCommand(value));
    }

    /// One link at a time, one message at a time, stopping at the first message after which `value` has applied.
    private void deliverToSlowUntilApplied(String value) {
        List.of(peer, otherPeer).forEach(source -> deliverUntilApplied(new Link(source, slow), value));

        assertThat(applied(slow)).as("CONTROL: applied up to the first submission and no further").containsExactly("previous", value);
    }

    private void deliverUntilApplied(Link link, String value) {
        while (!applied(link.target()).contains(value) && !queue(link).isEmpty()) {
            deliver(queue(link).poll());
        }
    }

    private void deliverEverything() {
        exchange();
        while (inFlight.values().stream().anyMatch(link -> !link.isEmpty())) {
            List.copyOf(inFlight.values()).forEach(this::deliverNext);
            exchange();
        }
    }

    private void deliverNext(Deque<Delivery> link) {
        if (!link.isEmpty()) {
            deliver(link.poll());
        }
    }

    /// Delivers all traffic towards the fast replicas until none is left; traffic towards a lagging one queues per link.
    private void exchange() {
        settle();
        for (var delivery = cluster.emitted.poll(); delivery != null; delivery = nextEmitted()) {
            if (lagging.contains(delivery.target())) {
                queue(new Link(delivery.source(), delivery.target())).add(delivery);
            } else {
                deliver(delivery);
            }
        }
    }

    private Deque<Delivery> queue(Link link) {
        return inFlight.computeIfAbsent(link, _ -> new ArrayDeque<>());
    }

    private Delivery nextEmitted() {
        settle();

        return cluster.emitted.poll();
    }

    private void deliver(Delivery delivery) {
        if (delivery.message() instanceof NewBatch<?> newBatch) {
            disseminated.add(delivery);
            deliverNewBatch(delivery.target(), newBatch);
        } else {
            cluster.deliver(delivery);
        }

        settle();
    }

    private void deliverNewBatch(int target, NewBatch<?> newBatch) {
        if (!newBatchesLost) {
            IntStream.range(0, newBatchCopies).forEach(_ -> cluster.engines.get(target).handleNewBatch(newBatch));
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
    /// `ConcurrentHashMap` keyed by node id, so the order is a function of the ids ("voter-0", "voter-1", ...) alone.
    private static int firstInProposalOrder(List<NodeId> members) {
        var order = new ConcurrentHashMap<NodeId, Integer>();

        IntStream.range(0, members.size()).forEach(index -> order.put(members.get(index), index));

        return order.values().iterator().next();
    }
}
