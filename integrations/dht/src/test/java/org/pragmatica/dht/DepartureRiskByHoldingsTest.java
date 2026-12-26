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
import org.pragmatica.dht.DHTRebalancerTest.TimedSend;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Time;

import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_B;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_C;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_D;
import static org.pragmatica.dht.DHTRebalancerTest.key;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.DepartureDirectRuns.fiveNodeRing;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3256: a departure push reports a key at risk unless this run has evidence that a node which is not leaving holds a copy. The ring
/// naming an owner is no evidence. RF 2 over five nodes; the key's walk is LOCAL, A, B, C, so A is the ring's other replica (paged
/// after B, its answer never owed) and B is the node that gains the key. Only LOCAL stores it.
class DepartureRiskByHoldingsTest {
    private static final DHTConfig RF2 = new DHTConfig(2, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long WINDOW_MS = 600;
    private static final long RESEND_MS = 50;
    private static final Reply RESTARTED_ACK = Reply.ackWithToken(7L);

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

    /// LOCAL holds a stray copy: the key's walk is A, B, C, D, so LOCAL is no replica of it and its leaving makes no node gain the key.
    /// Nobody else leaves. The replicas A and B are its deliverers, so their acks complete the push.
    @Test
    @Timeout(20)
    void strayCopyAtTheDrainer_everyReplicaAcked_nothingOwed() {
        var shape = shape("r-stray", List.of(PEER_A, PEER_B, PEER_C, PEER_D));
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);
        var run = push(shape.node(), network, Set::of);

        assertThat(network.targets()).as("control: the stray copy is pushed to both replicas").contains(PEER_A, PEER_B);
        assertThat(run.report().owed()).as("the acked replicas deliver the key").isZero();
        assertThat(run.report().dataAtRisk()).isFalse();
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

    /// The former replica A stays silent, so the second part lasts until the attempts deadline. B is probed without waiting for it: B is
    /// told to leave at that probe, and there is still time to page C (#4457). With B leaving, A is the first staying node of the key's
    /// walk and so its only deliverer (#3208): silent, it leaves the key owed, and C, probed in the deadline's round, shows that this
    /// node's copy is not the only one.
    @Test
    @Timeout(20)
    void holderStartsLeavingDuringTheExitProbe_formerReplicaSilent_nextNodeIsPagedBeforeTheDeadline() {
        var shape = shape("r-silent-former");
        var leaving = new AtomicReference<Set<NodeId>>(Set.of());
        var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(PEER_A) ? Reply.DROP : Reply.ACK);
        network.probesAnswer(_ -> ackAndLeave(leaving, PEER_B));
        var earliestDeadline = System.nanoTime() + ms(WINDOW_MS).nanos();
        var run = push(shape.node(), network, leaving::get);

        assertThat(sentTo(network.sends(), PEER_A)).as("the former replica is paged and stays silent").isNotEmpty();
        assertThat(sentTo(network.sends(), PEER_C)).as("the next staying node is paged before the deadline")
                                                   .isNotEmpty()
                                                   .allMatch(sent -> sent.atNanos() < earliestDeadline);
        assertThat(sentTo(network.probes(), PEER_C)).as("and probed").isNotEmpty();
        assertThat(run.report().soleCopyAtRisk()).isZero();
        assertThat(run.report().replicatedAtRisk()).as("the silent deliverer A").isEqualTo(1);
    }

    /// No holder is lost and the former replica A is silent: the run waits for the second part until the attempts deadline, reports
    /// nothing for it, and does not probe B again (#4457).
    @Test
    @Timeout(20)
    void formerReplicaSilent_runEndsAtTheDeadline_holderProbedOnce() {
        var shape = shape("r-one-probe");
        var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(PEER_A) ? Reply.DROP : Reply.ACK);
        var earliestDeadline = System.nanoTime() + ms(WINDOW_MS).nanos();
        var run = push(shape.node(), network, Set::of);
        var ended = System.nanoTime();

        assertThat(ended).as("the second part holds the close until the deadline").isGreaterThanOrEqualTo(earliestDeadline);
        assertThat(network.probes()).as("B is probed once, before the deadline")
                                    .singleElement()
                                    .matches(probe -> probe.target().equals(PEER_B) && probe.atNanos() < earliestDeadline);
        assertThat(run.report().owed()).isZero();
        assertThat(run.report().dataAtRisk()).isFalse();
    }

    /// B passes the probe, and restarts while the second part still waits for the silent former replica A: a late answer to B's page
    /// carries another boot token. B's copy is gone, so B is paged and probed again, before the deadline (#4457).
    @Test
    @Timeout(20)
    void holderRestartsAfterItsProbe_formerReplicaSilent_isPagedAndProbedAgain() {
        var shape = shape("r-late-loss");
        var restarted = new AtomicBoolean();
        var self = new AtomicReference<ScriptedNetwork>();
        var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(PEER_A)
                                                            ? silentWhileHolderRestarts(self.get(), restarted)
                                                            : answerOfHolder(restarted));
        self.set(network);
        network.probesAnswer(_ -> answerOfHolder(restarted));
        var earliestDeadline = System.nanoTime() + ms(WINDOW_MS).nanos();
        var run = push(shape.node(), network, Set::of);

        assertThat(restarted).as("control: B restarted after its probe").isTrue();
        assertThat(sentTo(network.sends(), PEER_B)).as("paged again").hasSize(2);
        assertThat(sentTo(network.probes(), PEER_B)).as("probed again, before the deadline")
                                                    .hasSize(2)
                                                    .allMatch(probe -> probe.atNanos() < earliestDeadline);
        assertThat(run.report().owed()).isZero();
        assertThat(run.report().dataAtRisk()).isFalse();
    }

    /// A is in the drain set, so A, B and C are paged and B is the key's deliverer. C refuses while B is probed, so D is paged in its
    /// place, and its first page is lost. B's clean probe does not close the run over D's live page: D is sent the key again (#4457).
    @Test
    @Timeout(20)
    void firstPartTargetRefusesDuringTheProbe_replacementIsPagedUntilItAcks() {
        var shape = shape("r-replacement");
        var refused = new AtomicBoolean();
        var self = new AtomicReference<ScriptedNetwork>();
        var network = ScriptedNetwork.scripted((_, sent) -> sent.target().equals(PEER_D) && sentTo(self.get().sends(), PEER_D).size() < 2
                                                            ? Reply.DROP
                                                            : Reply.ACK);
        self.set(network);
        network.probesAnswer(_ -> ackWhileRefusing(network, PEER_C, refused));
        var run = push(shape.node(), network, () -> Set.of(PEER_A));

        assertThat(refused).as("control: C refused during the probe").isTrue();
        assertThat(sentTo(network.sends(), PEER_D)).as("the page in C's place is sent until it is acked").hasSize(2);
        assertThat(run.report().owed()).isZero();
    }

    // --- fixtures ---
    /// A never answers. Its first resend after B's probe brings a late answer to B's page, from the restarted B.
    private static Reply silentWhileHolderRestarts(ScriptedNetwork network, AtomicBoolean restarted) {
        if (!network.probes().isEmpty() && restarted.compareAndSet(false, true)) {
            network.deliver(sentTo(network.sends(), PEER_B).getFirst(), RESTARTED_ACK);
        }
        return Reply.DROP;
    }

    private static Reply answerOfHolder(AtomicBoolean restarted) {
        return restarted.get()
               ? RESTARTED_ACK
               : Reply.ACK;
    }

    /// The first probe finds `refusing` leaving: a "draining" nack to its page arrives before the probe's ack.
    private static Reply ackWhileRefusing(ScriptedNetwork network, NodeId refusing, AtomicBoolean refused) {
        if (refused.compareAndSet(false, true)) {
            network.deliver(sentTo(network.sends(), refusing).getFirst(), Reply.DRAINING_NACK);
        }
        return Reply.ACK;
    }

    private static List<TimedSend> sentTo(List<TimedSend> sends, NodeId target) {
        return sends.stream().filter(sent -> sent.target().equals(target)).toList();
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
        return shape(prefix, List.of(LOCAL, PEER_A, PEER_B, PEER_C));
    }

    private static Shape shape(String prefix, List<NodeId> walk) {
        var ring = fiveNodeRing();
        var key = walkKey(ring, prefix, walk);
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF2);
        node.putLocal(key, value("payload")).await();
        return new Shape(node, key);
    }

    /// A key whose walk starts with `walk`.
    private static byte[] walkKey(ConsistentHashRing<NodeId> ring, String prefix, List<NodeId> walk) {
        for (int i = 0; i < 20_000; i++) {
            var candidate = key(prefix + "-" + i);
            if (ring.nodesFor(candidate, walk.size()).equals(walk)) {
                return candidate;
            }
        }
        throw new AssertionError("no key with the walk " + walk);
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
        network.viewChangeVia(rebalancer::onViewChange);
        var deadline = Time.nanos() + ms(WINDOW_MS).nanos() + tuning.eventDeliveryWait().nanos();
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
