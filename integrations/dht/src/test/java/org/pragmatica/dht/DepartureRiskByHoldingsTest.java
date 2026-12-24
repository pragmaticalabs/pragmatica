/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_B;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_C;
import static org.pragmatica.dht.DHTRebalancerTest.key;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.DepartureDirectRuns.carriesKey;
import static org.pragmatica.dht.DepartureDirectRuns.fiveNodeRing;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3256: a departure push reports a key at risk unless this run has evidence that a node which is not leaving holds a copy. The ring
/// naming an owner is no evidence. RF 2 over five nodes; the key's walk is LOCAL, A, B, C, so A is the ring's other replica (never
/// asked for a first-inventory key) and B is the node that gains the key. Only LOCAL stores it.
class DepartureRiskByHoldingsTest {
    private static final DHTConfig RF2 = new DHTConfig(2, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long WINDOW_MS = 600;
    private static final long RESEND_MS = 50;
    /// The stamp of a late key: after the start of every drain in this class.
    private static final long LATE_VERSION = HlcTimestamp.pack(System.currentTimeMillis() + 3_600_000, 1);

    @Test
    @Timeout(20)
    void silentTarget_ringOwnerIsNoEvidence_atRiskAndNamed() {
        assertAtRiskAndNamed(Reply.DROP);
    }

    @Test
    @Timeout(20)
    void nackingTarget_ringOwnerIsNoEvidence_atRiskAndNamed() {
        assertAtRiskAndNamed(Reply.NACK);
    }

    @Test
    @Timeout(20)
    void drainingTarget_ringOwnerIsNoEvidence_atRiskAndNamed() {
        assertAtRiskAndNamed(Reply.DRAINING_NACK);
    }

    @Test
    @Timeout(20)
    void refusedSends_ringOwnerIsNoEvidence_atRiskAndNamed() {
        assertAtRiskAndNamed(Reply.refuse(WriteOutcome.ConnectionDead::new));
    }

    @Test
    @Timeout(20)
    void ackedAndProbed_nothingAtRisk() {
        var shape = shape("r-ack");
        var run = push(shape.node(), ScriptedNetwork.scripted((_, _) -> Reply.ACK), Set::of);

        assertThat(run.report().dataAtRisk()).isFalse();
        assertThat(run.report().owed()).isZero();
        assertThat(run.named().atRisk()).isEmpty();
    }

    /// The deliverer B is silent, C (not leaving) acked and passed the deadline probe: owed, but not the only copy.
    @Test
    @Timeout(20)
    void anotherStayingNodeAcked_owedButNotAtRisk() {
        var run = onlyAcks(PEER_C, Reply.ACK);

        assertThat(run.report().soleCopyAtRisk()).isZero();
        assertThat(run.report().replicatedAtRisk()).isEqualTo(1);
        assertThat(run.report().dataAtRisk()).isFalse();
    }

    @Test
    @Timeout(20)
    void stayingHolderSilentAtTheProbe_atRisk() {
        assertThat(onlyAcks(PEER_C, Reply.DROP).report().soleCopyAtRisk()).isEqualTo(1);
    }

    @Test
    @Timeout(20)
    void stayingHolderDrainingAtTheProbe_atRisk() {
        assertThat(onlyAcks(PEER_C, Reply.DRAINING_NACK).report().soleCopyAtRisk()).isEqualTo(1);
    }

    @Test
    @Timeout(20)
    void stayingHolderRestartedBeforeTheProbe_atRisk() {
        assertThat(onlyAcks(PEER_C, Reply.ackWithToken(7)).report().soleCopyAtRisk()).isEqualTo(1);
    }

    /// A is leaving too: its ack is no evidence.
    @Test
    @Timeout(20)
    void onlyALeavingNodeAcked_atRisk() {
        var run = onlyAcks(PEER_A, Reply.ACK);

        assertThat(run.report().soleCopyAtRisk()).isEqualTo(1);
        assertThat(run.report().dataAtRisk()).isTrue();
    }

    /// B acked, and is told to leave while the exit probes it: the exit does not close on B, C is asked, and C never answers.
    @Test
    @Timeout(20)
    void holderStartsLeavingDuringTheExitProbe_exitDoesNotRelyOnIt() {
        var shape = shape("r-late-leaver");
        var leaving = new AtomicReference<Set<NodeId>>(Set.of());
        var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(PEER_B) ? Reply.ACK : Reply.DROP);
        network.probesAnswer(_ -> ackAndLeave(leaving, PEER_B));
        var run = push(shape.node(), network, leaving::get);

        assertThat(network.targets()).as("the next staying node is asked").contains(PEER_C);
        assertThat(run.report().soleCopyAtRisk()).isEqualTo(1);
    }

    /// A key written during the drain, found by the exit re-read, whose target never answers.
    @Test
    @Timeout(20)
    void keyWrittenDuringTheDrain_silentTarget_atRiskAndNamed() {
        var late = lateKey("r-late-silent");
        var network = ScriptedNetwork.scripted((_, sent) -> carriesKey(sent, late) ? Reply.DROP : Reply.ACK);
        var run = push(nodeWritingLate(late), network, Set::of);

        assertThat(run.report().soleCopyAtRisk()).isEqualTo(1);
        assertThat(run.report().enumeratedKeys()).isEqualTo(2);
        assertThat(run.named().atRisk()).containsExactly(List.of(hex(late)));
    }

    /// As above, acked: pushed like a key of the first inventory, and the exit closes with nothing owed.
    @Test
    @Timeout(20)
    void keyWrittenDuringTheDrain_acked_nothingAtRisk() {
        var late = lateKey("r-late-acked");
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);
        var run = push(nodeWritingLate(late), network, Set::of);

        assertThat(network.sends()).anyMatch(sent -> carriesKey(sent, late));
        assertThat(run.report().owed()).isZero();
        assertThat(run.named().atRisk()).isEmpty();
    }

    /// The late key's other replica A holds the same write: A is asked, nothing is pushed, and the exit closes on A's copy.
    @Test
    @Timeout(20)
    void keyWrittenDuringTheDrain_heldByAnotherReplica_notPushedNothingAtRisk() {
        var late = lateKey("r-late-held");
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);
        network.copiesAnswer(copyAt(LATE_VERSION));
        var run = push(nodeWritingLate(late), network, Set::of);

        assertThat(network.copyAsks()).containsExactly(PEER_A);
        assertThat(network.sends()).noneMatch(sent -> carriesKey(sent, late));
        assertThat(network.probes()).as("asked once, then probed at the exit").filteredOn(sent -> sent.target().equals(PEER_A)).hasSize(2);
        assertThat(run.report().enumeratedKeys()).isEqualTo(2);
        assertThat(run.report().owed()).isZero();
        assertThat(run.named().atRisk()).isEmpty();
    }

    /// A holds an older write of the late key: that is not a copy of this one.
    @Test
    @Timeout(20)
    void keyWrittenDuringTheDrain_olderCopyElsewhere_pushed() {
        assertPushedWhenAsked("r-late-older", copyAt(LATE_VERSION - 1));
    }

    @Test
    @Timeout(20)
    void keyWrittenDuringTheDrain_absentElsewhere_pushed() {
        assertPushedWhenAsked("r-late-absent",
                              (target, request) -> Option.some(new DHTMessage.ExistsResponse(request.requestId(), target, false, DHTMessage.Readiness.SERVING)));
    }

    /// A confirmed its copy and restarted before the exit probe: the copy is no evidence any more, the key is pushed, B never answers.
    @Test
    @Timeout(20)
    void confirmingReplicaRestartsBeforeTheExitProbe_notReliedOn() {
        assertConfirmationNotReliedOn("r-late-restart", () -> Reply.ackWithToken(7), new AtomicReference<>(Set.of()));
    }

    /// A confirmed its copy and is told to leave while the exit probes it.
    @Test
    @Timeout(20)
    void confirmingReplicaStartsLeavingDuringTheExitProbe_notReliedOn() {
        var leaving = new AtomicReference<Set<NodeId>>(Set.of());
        assertConfirmationNotReliedOn("r-late-confirmer-leaves", () -> ackAndLeave(leaving, PEER_A), leaving);
    }

    // --- fixtures ---
    private static void assertPushedWhenAsked(String prefix, BiFunction<NodeId, DHTMessage.ExistsRequest, Option<DHTMessage.ExistsResponse>> answer) {
        var late = lateKey(prefix);
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);
        network.copiesAnswer(answer);
        var run = push(nodeWritingLate(late), network, Set::of);

        assertThat(network.copyAsks()).containsExactly(PEER_A);
        assertThat(network.sends()).anyMatch(sent -> carriesKey(sent, late) && sent.target().equals(PEER_B));
        assertThat(run.report().owed()).isZero();
        assertThat(run.named().atRisk()).isEmpty();
    }

    /// A confirms the late key; its first probe (the one before the ask) is acked, every later one is answered by `atTheExit`.
    private static void assertConfirmationNotReliedOn(String prefix, Supplier<Reply> atTheExit, AtomicReference<Set<NodeId>> leaving) {
        var late = lateKey(prefix);
        var probesOfA = new AtomicInteger();
        var network = ScriptedNetwork.scripted((_, sent) -> carriesKey(sent, late) ? Reply.DROP : Reply.ACK);
        network.copiesAnswer(copyAt(LATE_VERSION));
        network.probesAnswer(sent -> sent.target().equals(PEER_A) && probesOfA.getAndIncrement() > 0 ? atTheExit.get() : Reply.ACK);
        var run = push(nodeWritingLate(late), network, leaving::get);

        assertThat(network.sends()).as("pushed once the copy is no longer relied on").anyMatch(sent -> carriesKey(sent, late));
        assertThat(run.report().soleCopyAtRisk()).isEqualTo(1);
        assertThat(run.named().atRisk()).containsExactly(List.of(hex(late)));
    }

    private static BiFunction<NodeId, DHTMessage.ExistsRequest, Option<DHTMessage.ExistsResponse>> copyAt(long version) {
        return (target, request) -> Option.some(new DHTMessage.ExistsResponse(request.requestId(),
                                                                              target,
                                                                              true,
                                                                              DHTMessage.Readiness.SERVING,
                                                                              false,
                                                                              version,
                                                                              0L,
                                                                              0L,
                                                                              0L));
    }

    private static void assertAtRiskAndNamed(Reply reply) {
        var shape = shape("r-" + reply.kind() + reply.draining());
        var run = push(shape.node(), ScriptedNetwork.scripted((_, _) -> reply), Set::of);

        assertThat(run.report().soleCopyAtRisk()).isEqualTo(1);
        assertThat(run.report().replicatedAtRisk()).isZero();
        assertThat(run.report().dataAtRisk()).isTrue();
        assertThat(run.named().atRisk()).containsExactly(List.of(hex(shape.key())));
    }

    /// A is in the drain set, so the key is paged to A, B and C; only `acking` acks its page, and answers every probe with `probe`.
    private static Run onlyAcks(NodeId acking, Reply probe) {
        var shape = shape("r-only-" + acking.id());
        var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(acking) ? Reply.ACK : Reply.DROP);
        network.probesAnswer(_ -> probe);

        return push(shape.node(), network, () -> Set.of(PEER_A));
    }

    private static Reply ackAndLeave(AtomicReference<Set<NodeId>> leaving, NodeId leaver) {
        leaving.set(Set.of(leaver));
        return Reply.ACK;
    }

    private record Shape(DHTNode node, byte[] key) {}

    private static Shape shape(String prefix) {
        var ring = fiveNodeRing();
        var key = walkKey(ring, prefix);
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF2);
        node.putLocal(key, value("payload")).await();
        return new Shape(node, key);
    }

    private static byte[] lateKey(String prefix) {
        return walkKey(fiveNodeRing(), prefix);
    }

    /// A node holding one key whose store gains `late` at the second `stamps()` (the first exit re-read).
    private static DHTNode nodeWritingLate(byte[] late) {
        var ring = fiveNodeRing();
        var memory = memoryStorageEngine();
        var node = dhtNode(LOCAL, writingLate(memory, late), ring, RF2);
        node.putLocal(walkKey(ring, "r-first"), value("payload")).await();
        return node;
    }

    private static StorageEngine writingLate(StorageEngine memory, byte[] late) {
        var calls = new AtomicInteger();
        return (StorageEngine) Proxy.newProxyInstance(StorageEngine.class.getClassLoader(),
                                                      new Class<?>[]{StorageEngine.class},
                                                      (_, method, args) -> method.getName().equals("stamps") && (args == null || args.length == 0)
                                                                           ? stamps(memory, late, calls.getAndIncrement())
                                                                           : invoke(method, memory, args));
    }

    private static Promise<?> stamps(StorageEngine memory, byte[] late, int call) {
        return later(call == 1
                     ? memory.putVersioned(late, value("late"), LATE_VERSION).flatMap(_ -> memory.stamps())
                     : memory.stamps());
    }

    private static <T> Promise<T> later(Promise<T> answer) {
        return answer.flatMap(value -> Promise.promise(timeSpan(1).millis(), () -> Result.success(value)));
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /// A key whose walk starts LOCAL, A, B, C.
    private static byte[] walkKey(ConsistentHashRing<NodeId> ring, String prefix) {
        for (int i = 0; i < 20_000; i++) {
            var candidate = key(prefix + "-" + i);
            if (ring.nodesFor(candidate, 4).equals(List.of(LOCAL, PEER_A, PEER_B, PEER_C))) {
                return candidate;
            }
        }
        throw new AssertionError("no key with the walk LOCAL, A, B, C");
    }

    private static String hex(byte[] key) {
        return HexFormat.of().formatHex(key);
    }

    private record Run(DeparturePushReport report, Named named) {}

    private static Run push(DHTNode node, ScriptedNetwork network, Supplier<Set<NodeId>> drainSet) {
        var rebalancer = DHTRebalancer.dhtRebalancer(node, network, RF2);
        var tuning = new DeparturePushTuning(ms(RESEND_MS), ms(4 * RESEND_MS), DeparturePushTuning.DEFAULT.reportAfter(), ms(200));
        var named = new Named(new CopyOnWriteArrayList<>());
        network.ackVia(rebalancer::onMigrationDataAck);
        network.copyAnswersVia(rebalancer::onExistsResponse);
        network.viewChangeVia(rebalancer::onViewChange);
        var deadline = System.nanoTime() + ms(WINDOW_MS).nanos() + tuning.eventDeliveryWait().nanos();
        var report = rebalancer.pushOnDeparture(DepartureWindow.departureWindow(deadline), tuning, drainSet, named).await().unwrap();
        return new Run(report, named);
    }

    private static TimeSpan ms(long millis) {
        return timeSpan(millis).millis();
    }

    /// Records the keys each at-risk event names.
    private record Named(CopyOnWriteArrayList<List<String>> atRisk) implements DeparturePushObserver {
        @Override
        public void onIncomplete(int keysAtRisk, List<String> sampleKeys) {
            throw new AssertionError("the push reports through onIncompleteReport");
        }

        @Override
        public Promise<Unit> onSoleCopyAtRisk(int count, List<String> sampleKeys) {
            atRisk.add(List.copyOf(sampleKeys));
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> onSoleCopyDelivered(int count) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> onIncompleteReport(int keysAtRisk, int soleCopyAtRisk, List<String> sampleKeys) {
            return Promise.unitPromise();
        }
    }
}
