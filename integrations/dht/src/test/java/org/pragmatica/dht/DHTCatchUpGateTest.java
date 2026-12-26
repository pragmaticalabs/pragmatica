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

import org.pragmatica.dht.version.WriteVersion;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Time;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.pragmatica.consensus.net.WriteOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DHTTopologyListener.dhtTopologyListener;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1777 track 2: the catch-up gate. A node that became a replica of a partition through a ring change, or
/// at boot, answers "not caught up" for it until anti-entropy has filled it from the nodes that may hold its
/// data — the current co-replicas and the surviving previous holders — and reads count "absent" only from
/// replicas that are serving.
///
/// Runs a small multi-node cluster over a synchronous in-process network. Every node has a real
/// [DHTNode], [DHTAntiEntropy], [DHTTopologyListener] and [DistributedDHTClient]; no periodic task runs, so
/// every catch-up step in a test is one the test asked for.
class DHTCatchUpGateTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(1).seconds());

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /// T1: a joiner is catching up for every partition it gained, and serving once its round pulled.
    @Test
    void joiner_answersCatchingUp_forAGainedPartition_untilItsRoundHasPulled() {
        var cluster = Cluster.of(5);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "t1");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        var partition = cluster.partitionOf(key);

        assertThat(cluster.member(joiner).node().readiness(partition)).as("a gained partition starts catching up")
                                                                     .isEqualTo(Readiness.CATCHING_UP);

        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(partition)).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(joiner, key)).as("it became serving by holding the data").isTrue();
    }

    /// T2, the v1770-F1 shape: RF3/R2, the key on two of its three replicas (the third missed the W=2 write),
    /// and a join displaces one holder. Before the joiner is filled, the read meets the replica that missed
    /// the write and the empty joiner while the remaining holder is slow and the displaced one unreachable
    /// (reachable, the #428 fallback probe would find its copy and mask the defect). Counting the joiner's
    /// empty as a vote resolves a false "absent"; the gate makes the read fail retryably instead.
    @Test
    void readAcrossAJoin_isNeverAFalseAbsent_whileTheJoinerIsCatchingUp() {
        var cluster = Cluster.of(5);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "t2");
        var before = cluster.replicasOf(key);

        cluster.joinWithoutCatchUp(joiner);

        var after = cluster.replicasOf(key);
        var stayed = after.stream().filter(before::contains).toList();
        var missedTheWrite = stayed.getLast();
        var slowHolder = stayed.getFirst();

        before.stream()
              .filter(holder -> !holder.equals(missedTheWrite))
              .forEach(holder -> cluster.seedOnly(holder, key));
        cluster.silence(slowHolder);
        before.stream().filter(holder -> !after.contains(holder)).forEach(cluster::silence);

        var reader = cluster.readerOutside(after);
        var read = cluster.member(reader).client().get(key).await();

        assertThat(read.isFailure() || read.or(Option.none()).isPresent()).as("the read is never a false absent: %s", read)
                                                                          .isTrue();
    }

    /// T3: genesis. Every replica boots empty and catching up; no source is serving, so the anchorless rule
    /// makes them serving after one round, and an absent key reads absent rather than refusing forever.
    @Test
    void genesis_everyReplicaEmpty_becomesServingAfterOneRound_andAbsentReadsAbsent() {
        var cluster = Cluster.booting(3);

        cluster.catchUpEverywhere();

        assertThat(cluster.everyPartitionServing()).isTrue();
        assertThat(cluster.member(new NodeId("node-0")).client().get(bytes("nothing-here")).await())
            .isEqualTo(Result.success(Option.<byte[]>none()));
    }

    /// T4: when no source is serving, completion unions what the catching-up sources hold — a copy a
    /// departing holder pushed onto one of them survives onto the others.
    @Test
    void anchorlessCompletion_unionsWhatTheCatchingUpSourcesHold() {
        var cluster = Cluster.booting(3);
        var key = bytes("pushed-before-genesis-round");
        var holder = new NodeId("node-0");
        var other = new NodeId("node-1");

        cluster.seedOnly(holder, key);
        cluster.member(other).antiEntropy().catchUpNow();

        assertThat(cluster.member(other).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(other, key)).as("the anchorless round pulled the union").isTrue();
    }

    /// T5: a removal makes a survivor the replica of partitions it never held, and starts filling them at
    /// once — not at the next tick. The newcomer hears of the removal last, so the holders it pulls from
    /// already agree it is a replica (until then they refuse, and the next tick retries).
    @Test
    void removal_startsCatchUpOfTheGainedPartitions_immediately() {
        var cluster = Cluster.of(5);
        var removed = new NodeId("node-2");
        var gained = cluster.keyGainedOnRemoval(removed, "t5");
        var newcomer = gained.newcomer();
        var key = gained.key();

        cluster.seedOnReplicas(key);
        cluster.removeThroughListeners(removed, newcomer);

        assertThat(cluster.member(newcomer).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(newcomer, key)).isTrue();
    }

    /// T6: `UNKNOWN` — the codec sentinel — is never authoritative, and is last.
    @Test
    void readiness_unknownIsTheLastConstant_andOnlyServingIsAuthoritative() {
        assertThat(Readiness.values()[Readiness.values().length - 1]).isEqualTo(Readiness.UNKNOWN);
        assertThat(Readiness.SERVING.authoritative()).isTrue();
        assertThat(Readiness.CATCHING_UP.authoritative()).isFalse();
        assertThat(Readiness.UNKNOWN.authoritative()).isFalse();
    }

    /// T8: in steady state the gate costs nothing — an absent key reads absent, with no catch-up traffic.
    @Test
    void steadyState_absentRead_resolvesAbsent_withNoCatchUpTraffic() {
        var cluster = Cluster.of(5);

        cluster.clearTraffic();

        var read = cluster.member(new NodeId("node-0")).client().get(bytes("absent-in-steady-state")).await();

        assertThat(read).isEqualTo(Result.success(Option.<byte[]>none()));
        assertThat(cluster.catchUpTraffic()).as("no digest or pull was sent").isZero();
    }

    /// T9: a holder whose ring disagrees refuses explicitly; the refusal is counted, and the partition stays
    /// catching up rather than taking the refusal for an empty, completed pull.
    @Test
    void refusedPull_isCounted_andDoesNotCompleteTheCatchUp() {
        var cluster = Cluster.of(5);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "t9");

        cluster.seedOnReplicas(key);
        cluster.joinOnlyOn(joiner, Set.of(joiner));

        var member = cluster.member(joiner);

        member.antiEntropy().catchUpNow();

        assertThat(member.antiEntropy().refusedPullCount()).as("the holders, whose rings lack the joiner, refused")
                                                           .isPositive();
        assertThat(member.node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.CATCHING_UP);
    }

    /// T10 (ruling C1): three nodes join together and replace a partition's WHOLE replica set; every new
    /// replica boots empty while the old holders are still ring members. The old holders are catch-up
    /// sources, so the new replicas fill from them instead of completing anchorless on an empty union.
    @Test
    void wholeReplicaSetReplaced_withTheOldHoldersAlive_fillsFromThemAndNeverReadsAbsent() {
        var cluster = Cluster.of(3);
        var joiners = List.of(new NodeId("node-3"), new NodeId("node-4"), new NodeId("node-5"));
        var key = cluster.keyWholeSetReplacedBy(joiners, "t10");

        cluster.seedOnReplicas(key);
        joiners.forEach(cluster::bootJoiner);
        cluster.catchUpEverywhere();

        assertThat(cluster.replicasOf(key)).as("control: the new replica set is exactly the joiners")
                                           .containsExactlyInAnyOrderElementsOf(joiners);
        joiners.forEach(joiner -> assertThat(cluster.holds(joiner, key)).as("%s filled from an old holder", joiner)
                                                                        .isTrue());
        assertThat(cluster.member(joiners.getFirst()).client().get(key).await().or(Option.none()).isPresent()).isTrue();
    }

    /// T11: a whole-cluster cold restart is genesis — the in-memory data is gone everywhere, every replica
    /// boots catching up, and after one round reads answer absent rather than refusing forever.
    @Test
    void wholeClusterColdRestart_behavesAsGenesis() {
        var cluster = Cluster.booting(6);

        cluster.catchUpEverywhere();

        assertThat(cluster.everyPartitionServing()).isTrue();
        assertThat(cluster.member(new NodeId("node-4")).client().get(bytes("lost-in-restart")).await())
            .isEqualTo(Result.success(Option.<byte[]>none()));
    }

    /// T14: a ring change marks every partition this node GAINED catching up, recording the partition's
    /// previous replica set as catch-up sources — here a removal, applied straight to one survivor's ring.
    @Test
    void ringChange_marksGainedPartitionsCatchingUp_withThePreviousReplicaSetAsSources() {
        var cluster = Cluster.of(5);
        var removed = new NodeId("node-2");
        var gained = cluster.keyGainedOnRemoval(removed, "t14");
        var partition = cluster.partitionOf(gained.key());
        var before = cluster.replicasOf(gained.key());
        var newcomer = cluster.member(gained.newcomer()).node();

        newcomer.changeRing(ring -> ring.removeNode(removed));

        assertThat(newcomer.readiness(partition)).isEqualTo(Readiness.CATCHING_UP);
        assertThat(newcomer.previousHolders(partition)).containsExactlyInAnyOrderElementsOf(before);
    }

    /// T15: a co-replica the transport reports dead is not a catch-up source. It would never answer, and a
    /// round waits for every source, so it would keep the partition catching up until the ring prunes it.
    @Test
    void deadCoReplica_doesNotBlockTheCatchUp() {
        var cluster = Cluster.of(5);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "t15");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        var dead = cluster.replicasOf(key).stream().filter(id -> !id.equals(joiner)).findFirst().orElseThrow();

        cluster.kill(dead);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(joiner, key)).isTrue();
    }

    /// H2: a live-but-silent source (SUSPECT, a backpressured lane) must not hold a partition catching up once the serving
    /// answers in hand reach every write quorum of the previous set: RF - W + 1 of it, 2 at RF 3 and W 2. The displaced holder
    /// is silent and both co-replicas serve, so the timed-out round decides; with a co-replica silent too, one serving answer
    /// may be the replica an acknowledged write missed, and the partition stays catching up.
    @Test
    void silentSource_doesNotBlockCatchUp_onceAServingSourceAnswered() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "h2-answered");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        var coReplica = cluster.replicasOf(key).stream().filter(id -> !id.equals(joiner)).findFirst().orElseThrow();
        var partition = cluster.partitionOf(key);

        cluster.silence(cluster.displacedHolderOf(key));
        cluster.silence(coReplica);
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(60);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(partition)).as("two silent: one serving answer is not enough")
                                                                      .isEqualTo(Readiness.CATCHING_UP);

        cluster.unsilence(coReplica);
        clock.advanceMillis(60);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(partition)).as("control: the fresh round waits on the silent source")
                                                                      .isEqualTo(Readiness.CATCHING_UP);

        clock.advanceMillis(60);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(partition)).as("one silent: the round decides").isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(joiner, key)).as("filled from the serving sources that answered").isTrue();
    }

    /// A node pending since boot does not know its previous set: it may itself have been the third holder and have lost its
    /// copy, so only its co-replicas count and one silent co-replica keeps the partition catching up until it answers.
    @Test
    void silentCoReplica_ofANodePendingSinceBoot_keepsItCatchingUpUntilItAnswers() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "h2-boot");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        var silent = cluster.replicasOf(key).stream().filter(id -> !id.equals(joiner)).findFirst().orElseThrow();
        var partition = cluster.partitionOf(key);

        cluster.silence(silent);
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(60);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(partition)).isEqualTo(Readiness.CATCHING_UP);

        cluster.unsilence(silent);
        clock.advanceMillis(60);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(partition)).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(joiner, key)).isTrue();
    }

    /// The other end of the rule: a silent holder that never answers again stops blocking when the ring drops it. The newcomer
    /// gained the partition because one holder left; of the two that remain one is silent, so it waits; the silent one is
    /// removed, and the next tick completes from the sources that are left.
    @Test
    void silentHolder_blocksTheCatchUp_onlyUntilItsRemoval() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var leaving = new NodeId("node-0");
        var gained = cluster.keyGainedOnRemoval(leaving, "h2-removed");
        var newcomer = gained.newcomer();
        var partition = cluster.partitionOf(gained.key());

        cluster.seedOnReplicas(gained.key());

        var silent = cluster.replicasOf(gained.key()).stream().filter(id -> !id.equals(leaving)).findFirst().orElseThrow();

        cluster.silence(silent);
        cluster.removeThroughListeners(leaving, newcomer);

        for (int tick = 0; tick < 3; tick++) {
            clock.advanceMillis(60);
            cluster.member(newcomer).antiEntropy().catchUpNow();
        }

        assertThat(cluster.member(newcomer).node().readiness(partition)).as("one of the two remaining holders is silent")
                                                                        .isEqualTo(Readiness.CATCHING_UP);

        cluster.removeThroughListeners(silent, newcomer);
        cluster.member(newcomer).antiEntropy().catchUpNow();

        assertThat(cluster.member(newcomer).node().readiness(partition)).as("the silent holder left the ring")
                                                                        .isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(newcomer, gained.key())).isTrue();
    }

    /// The operator is told which node holds a catch-up back: the node names the silent holder, and only it, from the first
    /// expired round until the partition serves.
    @Test
    void silentHolder_isNamed_fromTheFirstExpiredRound_untilItsRemoval() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var leaving = new NodeId("node-0");
        var gained = cluster.keyGainedOnRemoval(leaving, "h2-named");
        var newcomer = cluster.member(gained.newcomer());
        var silent = cluster.replicasOf(gained.key()).stream().filter(id -> !id.equals(leaving)).findFirst().orElseThrow();

        cluster.silence(silent);
        cluster.removeThroughListeners(leaving, newcomer.id());

        assertThat(newcomer.node().silentCatchUpSources()).as("the first round is still open: nothing is known yet").isEmpty();

        clock.advanceMillis(60);
        newcomer.antiEntropy().catchUpNow();

        assertThat(newcomer.node().silentCatchUpSources()).containsExactly(silent);

        cluster.removeThroughListeners(silent, newcomer.id());

        assertThat(newcomer.node().silentCatchUpSources()).as("out of the ring: no longer waited for").isEmpty();
    }

    /// A holder that is leaving takes no new reads or writes, yet it is still in the ring and still has its data: here it is
    /// the only one that has the acknowledged write. The catch-up asks it like any other source and its answer ends the wait.
    /// Only the newcomer has acted on the removal, so no holder has pushed the key: the catch-up is its one way there.
    @Test
    void departingHolder_isAskedLikeAnySource_whileItStillAnswers() {
        var cluster = Cluster.of(5);
        var left = new NodeId("node-0");
        var gained = cluster.keyGainedOnRemoval(left, "h2-departing");
        var departing = cluster.replicasOf(gained.key()).stream().filter(id -> !id.equals(left)).findFirst().orElseThrow();
        var partition = cluster.partitionOf(gained.key());

        cluster.seedOnly(departing, gained.key());
        cluster.depart(departing);
        cluster.removeActedOnOnlyBy(left, gained.newcomer());

        assertThat(cluster.member(gained.newcomer()).node().readiness(partition)).as("every source answered").isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(gained.newcomer(), gained.key())).as("the write only the departing holder has").isTrue();
    }

    /// Once the leaving holder is closed to reads it refuses, and its refusal counts as silence: the one holder left may have
    /// missed a write, so the newcomer waits until the leaving one is out of the ring.
    @Test
    void departingHolderClosedToReads_countsAsSilent_untilItsRemoval() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var left = new NodeId("node-0");
        var gained = cluster.keyGainedOnRemoval(left, "h2-closed");
        var newcomer = gained.newcomer();
        var departing = cluster.replicasOf(gained.key()).stream().filter(id -> !id.equals(left)).findFirst().orElseThrow();
        var partition = cluster.partitionOf(gained.key());

        cluster.seedOnReplicas(gained.key());
        cluster.depart(departing);
        cluster.member(departing).node().closeToReadsAt(Time.nanos());
        cluster.removeThroughListeners(left, newcomer);

        for (int tick = 0; tick < 3; tick++) {
            clock.advanceMillis(60);
            cluster.member(newcomer).antiEntropy().catchUpNow();
        }

        assertThat(cluster.member(newcomer).node().readiness(partition)).as("one of the two remaining holders refuses")
                                                                        .isEqualTo(Readiness.CATCHING_UP);
        assertThat(cluster.member(newcomer).node().silentCatchUpSources()).as("a refusal is no usable answer").containsExactly(departing);

        cluster.removeThroughListeners(departing, newcomer);
        cluster.member(newcomer).antiEntropy().catchUpNow();

        assertThat(cluster.member(newcomer).node().readiness(partition)).as("the refusing holder left the ring")
                                                                        .isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(newcomer, gained.key())).isTrue();
    }

    /// A refusal is no more than silence: when the serving answers in hand are enough without it, the timed-out round decides
    /// instead of being abandoned on every tick for as long as the refusing node stays in the ring.
    @Test
    void sourceClosedToReads_doesNotBlockCatchUp_onceEnoughServingSourcesAnswered() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var joiner = new NodeId("node-5");
        var phantom = new NodeId("node-6");
        var key = cluster.keyWithPhantomPastTheWalk(joiner, phantom, "h2-refused");

        cluster.seedOnReplicas(key);
        cluster.bootWithPhantoms(joiner, List.of(phantom));
        cluster.member(cluster.displacedHolderOf(key)).node().closeToReadsAt(Time.nanos());
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).as("control: the round waits like on a silent source")
                                                                                   .isEqualTo(Readiness.CATCHING_UP);

        clock.advanceMillis(60);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(joiner, key)).isTrue();
    }

    /// H2: when only silent nodes could be serving, the partition never completes on silence — it stays
    /// catching up, and after `STUCK_AFTER_ROUNDS` rounds it is reported stuck.
    @Test
    void onlySilentSources_staysCatchingUp_andIsReportedStuck() throws InterruptedException {
        var cluster = Cluster.of(5, timeSpan(1).millis());
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "h2-silent");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);
        cluster.members().stream().filter(member -> !member.id().equals(joiner)).forEach(member -> cluster.silence(member.id()));

        for (int round = 0; round <= DHTAntiEntropy.STUCK_AFTER_ROUNDS; round++) {
            cluster.member(joiner).antiEntropy().catchUpNow();
            Thread.sleep(2);
        }

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.CATCHING_UP);
        assertThat(cluster.member(joiner).node().stuckCatchUpPartitions()).as("reported stuck").isPositive();
    }

    /// K5: a round that decided on its answers in hand — after it timed out — keeps its pulls for one more
    /// round timeout. Replaced on the next tick, a pull slower than a tick would never complete the partition.
    /// Time is a manual clock: the old version slept 5 ms between the decision and the next tick against a 50 ms window and
    /// failed 14 of 250 runs under CPU load (always at the readiness assertion), because a real stall past 50 ms between
    /// the two ticks IS the documented replacement.
    @Test
    void roundDecidedOnAnswersInHand_survivesTheNextTick_untilItsSlowPullLands() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "k5-slow-pull");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        cluster.silence(cluster.displacedHolderOf(key));
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(60);
        cluster.holdPullAnswers();
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(5);
        cluster.member(joiner).antiEntropy().catchUpNow();
        cluster.releasePullAnswers();

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(joiner, key)).isTrue();
    }

    /// K5, the other side of the window: the kept pulls last one round timeout, no more. A next tick MORE than a round
    /// timeout after the decision replaces the round, and the slow pull's late answer completes nothing. This is exactly what
    /// a real stall did to the sleeping version of the test above.
    @Test
    void roundDecidedOnAnswersInHand_isReplacedWhenTheNextTickComesAfterAWholeRoundTimeout() {
        var clock = new ManualClock();
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "k5-late-tick");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        cluster.silence(cluster.displacedHolderOf(key));
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(60);
        cluster.holdPullAnswers();
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(51);
        cluster.member(joiner).antiEntropy().catchUpNow();
        cluster.releasePullAnswers();

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).as("the replaced round's pull completes nothing")
                                                                                     .isEqualTo(Readiness.CATCHING_UP);
    }

    /// The far-edge test above with the monotonic clock starting at a NEGATIVE value, which `System.nanoTime`'s contract allows
    /// (v1882 F1): the decided round must still be replaced after a whole round timeout, whatever the clock origin.
    @Test
    void negativeClockOrigin_decidedRoundIsStillReplacedAfterAWholeRoundTimeout() {
        var clock = new ManualClock(-10_000_000_000L);
        var cluster = Cluster.of(5, timeSpan(50).millis(), clock);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "k5-late-tick");

        cluster.seedOnReplicas(key);
        cluster.joinWithoutCatchUp(joiner);

        cluster.silence(cluster.displacedHolderOf(key));
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(60);
        cluster.holdPullAnswers();
        cluster.member(joiner).antiEntropy().catchUpNow();
        clock.advanceMillis(51);
        cluster.member(joiner).antiEntropy().catchUpNow();
        cluster.releasePullAnswers();

        var readiness = cluster.member(joiner).node().readiness(cluster.partitionOf(key));
        assertThat(readiness).as("the replaced round's pull completes nothing, whatever the clock origin")
                             .isEqualTo(Readiness.CATCHING_UP);
    }

    /// A clock the test moves by hand.
    private static final class ManualClock implements java.util.function.LongSupplier {
        private long nanos;

        ManualClock() {
        }

        /// A clock whose origin is NEGATIVE, which `System.nanoTime` allows.
        ManualClock(long startNanos) {
            nanos = startNanos;
        }

        @Override
        public long getAsLong() {
            return nanos;
        }

        void advanceMillis(long millis) {
            nanos += millis * 1_000_000L;
        }
    }

    /// H3/H7: the boot walk's 2·RF bound, on the LIVE ring. Three cores join together and become a key's whole
    /// replica set. Each boots knowing only the configured cores — the three joiners — and learns the old
    /// holders as ring members afterwards. Only a walk of the current ring past the replica set (RF more
    /// nodes) reaches them; a walk of RF, or of the boot-time static ring, completes on an empty union.
    @Test
    void bootWalk_reachesOldHoldersOnTheLiveRing_whenTheWholeReplicaSetBootedTogether() {
        var cluster = Cluster.of(3);
        var joiners = List.of(new NodeId("node-3"), new NodeId("node-4"), new NodeId("node-5"));
        var key = cluster.keyWholeSetReplacedBy(joiners, "h3");

        cluster.seedOnReplicas(key);
        cluster.bootTogetherKnowingOnly(joiners);
        cluster.catchUpEverywhere();

        assertThat(cluster.replicasOf(key)).as("control: the joiners are the whole replica set").containsExactlyInAnyOrderElementsOf(joiners);
        joiners.forEach(joiner -> assertThat(cluster.holds(joiner, key)).as("%s filled from an old holder", joiner.id()).isTrue());
    }

    /// Q1: a node boots with a static core list naming two cores that left before it booted (phantoms). They
    /// sit in its ring, never answer, and are not joins, so J does not count them. For a key whose first RF
    /// positions on this node's ring are the two phantoms and itself, every real holder lies past RF + J. The
    /// walk adds U, the members not yet heard from, so the holders are still asked — on the first round, and
    /// on a later round once every real member has answered and only the phantoms are unconfirmed. Nothing is
    /// served empty meanwhile. Red with U dropped from the walk: the holders are never asked.
    @Test
    void bootWalk_asksTheHoldersDisplacedByPhantomCores_andNeverServesEmpty() throws InterruptedException {
        var cluster = Cluster.of(6, TimeSpan.timeSpan(50).millis());
        var booter = new NodeId("node-b");
        var phantoms = List.of(new NodeId("phantom-1"), new NodeId("phantom-2"));
        var key = cluster.keyBehindPhantoms(booter, phantoms, "q1");
        var holders = cluster.replicasOf(key);
        var partition = cluster.partitionOf(key);

        cluster.seedOnReplicas(key);
        cluster.bootWithPhantoms(booter, phantoms);
        cluster.member(booter).antiEntropy().catchUpNow();

        assertThat(cluster.digestsTo(holders, partition)).as("a holder is asked on the first round").isPositive();

        Thread.sleep(60);
        cluster.clearDigests();
        cluster.member(booter).antiEntropy().catchUpNow();

        assertThat(cluster.digestsTo(holders, partition)).as("and again once only the phantoms are unconfirmed").isPositive();
        assertThat(servedEmpty(cluster, booter, key)).as("never served without the key").isFalse();
    }

    /// Q2: a round whose sources include a phantom waits on it. When the membership prunes the phantom, the
    /// round is dropped and the removal's tick starts a fresh round from the current ring, which completes
    /// with the data at once. Red when a pruned source does not invalidate the round: the old round, still
    /// young under a long round timeout, keeps waiting on the pruned phantom.
    @Test
    void roundWaitingOnAPhantom_isRestartedWhenTheRingPrunesIt() {
        var cluster = Cluster.of(6, TimeSpan.timeSpan(1).hours());
        var booter = new NodeId("node-b");
        var phantoms = List.of(new NodeId("phantom-1"), new NodeId("phantom-2"));
        var key = cluster.keyBehindPhantoms(booter, phantoms, "q2");
        var partition = cluster.partitionOf(key);

        cluster.seedOnReplicas(key);
        cluster.bootWithPhantoms(booter, phantoms);
        cluster.member(booter).antiEntropy().catchUpNow();

        assertThat(cluster.member(booter).node().readiness(partition)).as("control: waiting on the phantoms").isEqualTo(Readiness.CATCHING_UP);

        phantoms.forEach(phantom -> cluster.pruneOn(booter, phantom));

        assertThat(cluster.member(booter).node().readiness(partition)).isEqualTo(Readiness.SERVING);
        assertThat(cluster.holds(booter, key)).isTrue();
    }

    private static boolean servedEmpty(Cluster cluster, NodeId id, byte[] key) {
        return cluster.member(id).node().readiness(cluster.partitionOf(key)) == Readiness.SERVING && !cluster.holds(id, key);
    }

    /// T2b: when quorum becomes unreachable because replicas refused as catching up, the read fails with
    /// the transient [DHTError.NotCaughtUp] — never "absent", and distinguishable from an unreachable quorum.
    @Test
    void readMeetingOnlyCatchingUpReplicas_failsNotCaughtUp() {
        var cluster = Cluster.booting(3);

        var read = cluster.member(new NodeId("node-0")).client().get(bytes("asked-too-early")).await();

        assertThat(read.isFailure()).isTrue();
        read.onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.NotCaughtUp.class));
    }

    /// T13: `exists` is gated like `get`: a `false` from a catching-up replica is a refusal.
    @Test
    void existsMeetingOnlyCatchingUpReplicas_failsNotCaughtUp() {
        var cluster = Cluster.booting(3);

        var exists = cluster.member(new NodeId("node-0")).client().exists(bytes("asked-too-early")).await();

        assertThat(exists.isFailure()).as("never a false 'does not exist': %s", exists).isTrue();
        exists.onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.NotCaughtUp.class));
    }

    /// T12: completion is proven by readback. A copy the local store refuses leaves the partition catching
    /// up instead of letting it serve without the data.
    @Test
    void pulledCopyTheStoreRefuses_leavesThePartitionCatchingUp() {
        var cluster = Cluster.of(5);
        var joiner = new NodeId("node-5");
        var key = cluster.keyGainedBy(joiner, "t12");

        cluster.seedOnReplicas(key);
        cluster.joinRefusingCopies(joiner);
        cluster.member(joiner).antiEntropy().catchUpNow();

        assertThat(cluster.member(joiner).node().readiness(cluster.partitionOf(key))).isEqualTo(Readiness.CATCHING_UP);
    }

    // --- In-process cluster ---

    private record Member(NodeId id,
                          DHTNode node,
                          DHTAntiEntropy antiEntropy,
                          DHTTopologyListener listener,
                          DistributedDHTClient client) {}

    private record Gained(byte[] key, NodeId newcomer) {}

    /// A store that refuses every versioned write — the path migrated copies take — as a full disk or a
    /// rejecting fence would. Everything else delegates.
    private record RefusingCopies(StorageEngine delegate) implements StorageEngine {
        @Override
        public Promise<Option<byte[]>> get(byte[] key) {
            return delegate.get(key);
        }

        @Override
        public Promise<Unit> put(byte[] key, byte[] value) {
            return delegate.put(key, value);
        }

        @Override
        public Promise<Boolean> remove(byte[] key) {
            return delegate.remove(key);
        }

        @Override
        public Promise<Boolean> exists(byte[] key) {
            return delegate.exists(key);
        }

        @Override
        public Promise<Boolean> putVersioned(byte[] key,
                                             byte[] value,
                                             WriteVersion version,
                                             long epochIncarnation,
                                             long epochTerm,
                                             long epochCounter) {
            return Causes.cause("copy refused").promise();
        }

        @Override
        public long size() {
            return delegate.size();
        }

        @Override
        public Promise<Unit> clear() {
            return delegate.clear();
        }

        @Override
        public Unit closeToWrites() {
            return delegate.closeToWrites();
        }

        @Override
        public boolean closedToWrites() {
            return delegate.closedToWrites();
        }

        @Override
        public Promise<Unit> shutdown() {
            return delegate.shutdown();
        }

        @Override
        public Promise<List<byte[]>> keys() {
            return delegate.keys();
        }

        @Override
        public Promise<List<DHTMessage.KeyValue>> entries() {
            return delegate.entries();
        }

        @Override
        public Promise<List<DHTMessage.KeyValue>> entriesForPartition(ConsistentHashRing<?> ring, Partition partition) {
            return delegate.entriesForPartition(ring, partition);
        }
    }

    private static final class Cluster {
        private final Map<NodeId, Member> members = new LinkedHashMap<>();
        private final Set<NodeId> silenced = new HashSet<>();
        private final Set<NodeId> dead = new HashSet<>();
        private final Set<NodeId> departing = new HashSet<>();
        private int catchUpTraffic;
        private TimeSpan roundTimeout = DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT;
        private java.util.function.LongSupplier clock = System::nanoTime;

        /// `size` nodes formed and serving: every node knows every other.
        static Cluster of(int size) {
            return of(size, DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT);
        }

        /// `size` nodes whose catch-up rounds time out after `roundTimeout` — short, to exercise a timed-out round.
        static Cluster of(int size, TimeSpan roundTimeout) {
            var cluster = new Cluster();

            cluster.roundTimeout = roundTimeout;
            var ids = ids(size);

            ids.forEach(id -> cluster.members.put(id, cluster.member(id, ids)));

            return cluster;
        }

        /// As [#of(int, TimeSpan)], with the rounds' ages read from `clock`: the test moves time exactly, so a stall between two
        /// ticks is neither missed nor invented (a real `Thread.sleep` margin flaked under CI load: #1777 K5).
        static Cluster of(int size, TimeSpan roundTimeout, java.util.function.LongSupplier clock) {
            var cluster = new Cluster();

            cluster.roundTimeout = roundTimeout;
            cluster.clock = clock;
            var ids = ids(size);

            ids.forEach(id -> cluster.members.put(id, cluster.member(id, ids)));

            return cluster;
        }

        /// `size` nodes booting together with empty stores: every owned partition starts catching up.
        static Cluster booting(int size) {
            var cluster = of(size);

            cluster.members.values().forEach(member -> member.node().beginCatchUp());

            return cluster;
        }

        private static List<NodeId> ids(int size) {
            return java.util.stream.IntStream.range(0, size).mapToObj(i -> new NodeId("node-" + i)).toList();
        }

        private Member member(NodeId id, List<NodeId> ringMembers) {
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            ringMembers.forEach(ring::addNode);

            var node = dhtNode(id, memoryStorageEngine(), ring, CONFIG);
            DHTNetwork network = network();
            var antiEntropy = dhtAntiEntropy(node, network, CONFIG, DHTAntiEntropy.DEFAULT_ANTI_ENTROPY_INTERVAL, roundTimeout, clock);
            var listener = dhtTopologyListener(node, dhtRebalancer(node, network, CONFIG), antiEntropy);

            return new Member(id, node, antiEntropy, listener, distributedDHTClient(node, network, CONFIG));
        }

        Member member(NodeId id) {
            return members.get(id);
        }

        Collection<Member> members() {
            return members.values();
        }

        /// Delivers synchronously; reports as live every member not killed (no view at all until one is).
        private DHTNetwork network() {
            return new DHTNetwork() {
                @Override
                public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message) {
                    deliver(target, message);

                    return Promise.success(new WriteOutcome.Sent(target));
                }

                @Override
                public Set<NodeId> livePeers() {
                    return Cluster.this.livePeers();
                }

                @Override
                public Set<NodeId> runningPeers() {
                    return Cluster.this.runningPeers();
                }
            };
        }

        /// The existing members learn of `joiner` through their listeners; the joiner itself boots knowing the
        /// whole ring and catching up. No anti-entropy round runs on the joiner.
        void joinWithoutCatchUp(NodeId joiner) {
            var ids = new java.util.ArrayList<>(members.keySet());

            ids.add(joiner);
            members.values().forEach(member -> member.node().changeRing(ring -> ring.addNode(joiner)));
            members.put(joiner, member(joiner, ids));
            members.get(joiner).node().beginCatchUp();
        }

        /// Like [#joinWithoutCatchUp], but the joiner's store accepts fresh writes and refuses every copy.
        void joinRefusingCopies(NodeId joiner) {
            var ids = new java.util.ArrayList<>(members.keySet());

            ids.add(joiner);
            members.values().forEach(member -> member.node().changeRing(ring -> ring.addNode(joiner)));

            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            ids.forEach(ring::addNode);

            var node = dhtNode(joiner, new RefusingCopies(memoryStorageEngine()), ring, CONFIG);
            DHTNetwork network = network();
            var antiEntropy = dhtAntiEntropy(node, network, CONFIG, DHTAntiEntropy.DEFAULT_ANTI_ENTROPY_INTERVAL, roundTimeout, clock);

            members.put(joiner,
                        new Member(joiner,
                                   node,
                                   antiEntropy,
                                   dhtTopologyListener(node, dhtRebalancer(node, network, CONFIG), antiEntropy),
                                   distributedDHTClient(node, network, CONFIG)));
            node.beginCatchUp();
        }

        /// `joiners` boot together, each with a ring of only the joiners (its configured cores), and then learn
        /// the existing members as ring changes — without any anti-entropy round running in between.
        void bootTogetherKnowingOnly(List<NodeId> joiners) {
            var existing = List.copyOf(members.keySet());

            joiners.forEach(joiner -> members.values().forEach(member -> member.node().changeRing(ring -> ring.addNode(joiner))));
            joiners.forEach(joiner -> members.put(joiner, member(joiner, joiners)));
            joiners.forEach(joiner -> members.get(joiner).node().beginCatchUp());
            joiners.forEach(joiner -> existing.forEach(old -> members.get(joiner).node().changeRing(ring -> ring.addNode(old))));
        }

        /// `booter` boots with a static ring of every member, itself and `phantoms` — cores that left before it
        /// booted and never answer. The members learn of the booter; nobody learns of the phantoms.
        void bootWithPhantoms(NodeId booter, List<NodeId> phantoms) {
            var ids = new java.util.ArrayList<>(members.keySet());

            ids.add(booter);
            ids.addAll(phantoms);
            members.values().forEach(member -> member.node().changeRing(ring -> ring.addNode(booter)));
            members.put(booter, member(booter, ids));
            members.get(booter).node().beginCatchUp();
        }

        /// Every ring drops `removed`, but only `observer` has acted on it, so nothing has been re-replicated yet.
        void removeActedOnOnlyBy(NodeId removed, NodeId observer) {
            members.remove(removed);
            silenced.add(removed);
            members.values()
                   .stream()
                   .filter(member -> !member.id().equals(observer))
                   .forEach(member -> member.node().changeRing(ring -> ring.removeNode(removed)));
            pruneOn(observer, removed);
        }

        /// `id` alone learns that `removed` left — the membership pruning a phantom from its ring.
        void pruneOn(NodeId id, NodeId removed) {
            members.get(id).listener().onNodeRemoved(MembershipDecision.nodeRemoved(removed, List.copyOf(members.keySet())));
        }

        /// A key whose first RF positions on the booter's ring are the booter and the phantoms, so every real
        /// holder lies past RF on it.
        byte[] keyBehindPhantoms(NodeId booter, List<NodeId> phantoms, String prefix) {
            var withPhantoms = ringWith(booter, phantoms.get(0), phantoms.get(1));
            var wanted = new HashSet<>(phantoms);

            wanted.add(booter);
            for (int i = 0; i < 200_000; i++) {
                var candidate = bytes(prefix + "-" + i);

                if (Set.copyOf(withPhantoms.nodesFor(candidate, 3)).equals(wanted)) {
                    return candidate;
                }
            }

            throw new AssertionError("no key whose prefix is the booter and the phantoms");
        }

        /// Only the nodes in `aware` learn of the joiner — the others' rings disagree with it.
        void joinOnlyOn(NodeId joiner, Set<NodeId> aware) {
            var ids = new java.util.ArrayList<>(members.keySet());

            ids.add(joiner);
            members.values()
                   .stream()
                   .filter(member -> aware.contains(member.id()))
                   .forEach(member -> member.node().changeRing(ring -> ring.addNode(joiner)));
            members.put(joiner, member(joiner, ids));
            members.get(joiner).node().beginCatchUp();
        }

        /// A joiner boots with the current ring plus itself; every existing member learns of it.
        void bootJoiner(NodeId joiner) {
            joinWithoutCatchUp(joiner);
        }

        /// Every survivor learns of the removal through its listener; `last` hears of it after the others.
        void removeThroughListeners(NodeId removed, NodeId last) {
            members.remove(removed);
            silenced.add(removed);

            var view = List.copyOf(members.keySet());
            var decision = MembershipDecision.nodeRemoved(removed, view);

            members.values()
                   .stream()
                   .filter(member -> !member.id().equals(last))
                   .forEach(member -> member.listener().onNodeRemoved(decision));
            members.get(last).listener().onNodeRemoved(decision);
        }

        void catchUpEverywhere() {
            for (int round = 0; round < 3; round++) {
                members.values().forEach(member -> member.antiEntropy().catchUpNow());
            }
        }

        boolean everyPartitionServing() {
            return members.values().stream().allMatch(member -> member.node().pendingPartitions().isEmpty());
        }

        void silence(NodeId id) {
            silenced.add(id);
        }

        void unsilence(NodeId id) {
            silenced.remove(id);
        }

        /// Silenced, and reported dead by every node's liveness view.
        void kill(NodeId id) {
            silenced.add(id);
            dead.add(id);
        }

        /// Leaving: out of every node's view for reads and writes, but still in the ring and answering.
        void depart(NodeId id) {
            departing.add(id);
        }

        private Set<NodeId> livePeers() {
            var live = runningPeers();

            if (live.isEmpty() && !departing.isEmpty()) {
                live = new HashSet<>(members.keySet());
            }

            live.removeAll(departing);

            return live;
        }

        /// Every member not killed, the leaving ones included; no view at all until one is killed.
        private Set<NodeId> runningPeers() {
            if (dead.isEmpty()) {
                return new HashSet<>();
            }

            var live = new HashSet<>(members.keySet());

            live.removeAll(dead);

            return live;
        }

        void clearTraffic() {
            catchUpTraffic = 0;
        }

        int catchUpTraffic() {
            return catchUpTraffic;
        }

        List<NodeId> replicasOf(byte[] key) {
            var any = members.values().iterator().next().node();

            return any.ring().nodesFor(key, CONFIG.effectiveReplicationFactor(any.ring().nodeCount()));
        }

        /// The holder a joiner pushed out of the replica set of `key`: the first node past it on the ring.
        NodeId displacedHolderOf(byte[] key) {
            return members.values().iterator().next().node().ring().nodesFor(key, 4).getLast();
        }

        Partition partitionOf(byte[] key) {
            return members.values().iterator().next().node().partitionFor(key);
        }

        NodeId readerOutside(List<NodeId> replicas) {
            return members.keySet().stream().filter(id -> !replicas.contains(id)).findFirst().orElseThrow();
        }

        void seedOnReplicas(byte[] key) {
            replicasOf(key).forEach(holder -> seedOnly(holder, key));
        }

        void seedOnly(NodeId holder, byte[] key) {
            members.get(holder).node().putLocal(key, bytes("payload")).await();
        }

        boolean holds(NodeId id, byte[] key) {
            return members.get(id).node().getLocal(key).await().or(Option.none()).isPresent();
        }

        /// A key the joiner becomes a replica of.
        byte[] keyGainedBy(NodeId joiner, String prefix) {
            var after = ringWith(joiner);

            for (int i = 0; i < 20_000; i++) {
                var candidate = bytes(prefix + "-" + i);

                if (after.nodesFor(candidate, 3).contains(joiner)) {
                    return candidate;
                }
            }

            throw new AssertionError("no key gained by " + joiner.id());
        }

        /// A key `booter` becomes a replica of, with `phantom` past the first RF + 1 positions of its walk. A core that
        /// left before the booter booted is never heard from, which keeps every walk of the booter one position longer than
        /// the replica set: the displaced holder stays a source however many others have been heard from.
        byte[] keyWithPhantomPastTheWalk(NodeId booter, NodeId phantom, String prefix) {
            var after = ringWith(booter);

            after.addNode(phantom);

            for (int i = 0; i < 20_000; i++) {
                var candidate = bytes(prefix + "-" + i);
                var walk = after.nodesFor(candidate, 4);

                if (walk.subList(0, 3).contains(booter) && !walk.contains(phantom)) {
                    return candidate;
                }
            }

            throw new AssertionError("no key gained by " + booter.id());
        }

        /// A key whose whole replica set, once the joiners are in the ring, is the joiners.
        byte[] keyWholeSetReplacedBy(List<NodeId> joiners, String prefix) {
            var after = ringWith(joiners.toArray(NodeId[]::new));

            for (int i = 0; i < 200_000; i++) {
                var candidate = bytes(prefix + "-" + i);

                if (Set.copyOf(after.nodesFor(candidate, 3)).equals(Set.copyOf(joiners))) {
                    return candidate;
                }
            }

            throw new AssertionError("no key whose replica set is wholly replaced");
        }

        /// A key whose replica set gains a node that never held it when `removed` leaves.
        Gained keyGainedOnRemoval(NodeId removed, String prefix) {
            var current = members.values().iterator().next().node().ring();
            var after = ConsistentHashRing.<NodeId>consistentHashRing();

            members.keySet().stream().filter(id -> !id.equals(removed)).forEach(after::addNode);

            for (int i = 0; i < 20_000; i++) {
                var candidate = bytes(prefix + "-" + i);
                var before = current.nodesFor(candidate, 3);

                if (before.contains(removed)) {
                    var fresh = after.nodesFor(candidate, 3).stream().filter(id -> !before.contains(id)).toList();

                    if (fresh.size() == 1) {
                        return new Gained(candidate, fresh.getFirst());
                    }
                }
            }

            throw new AssertionError("no key gaining a newcomer on removal");
        }

        private ConsistentHashRing<NodeId> ringWith(NodeId... extra) {
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            members.keySet().forEach(ring::addNode);
            List.of(extra).forEach(ring::addNode);

            return ring;
        }

        /// Pull answers held back, as a slow lane would — delivered by [#releasePullAnswers].
        private final List<Map.Entry<NodeId, ProtocolMessage>> heldPullAnswers = new ArrayList<>();
        private boolean holdingPullAnswers;

        void holdPullAnswers() {
            holdingPullAnswers = true;
        }

        void releasePullAnswers() {
            holdingPullAnswers = false;

            var held = List.copyOf(heldPullAnswers);

            heldPullAnswers.clear();
            held.forEach(entry -> deliver(entry.getKey(), entry.getValue()));
        }

        private void deliver(NodeId target, ProtocolMessage message) {
            if (holdingPullAnswers && (message instanceof DHTMessage.MigrationDataResponse || message instanceof DHTMessage.MigrationPageResponse)) {
                heldPullAnswers.add(Map.entry(target, message));

                return;
            }

            countCatchUp(message);
            logDigest(target, message);

            var member = members.get(target);

            if (member == null || silenced.contains(target)) {
                return;
            }

            route(member, message);
        }

        private void countCatchUp(ProtocolMessage message) {
            if (message instanceof DHTMessage.DigestRequest || message instanceof DHTMessage.MigrationDataRequest
                || message instanceof DHTMessage.StampDigestRequest || message instanceof DHTMessage.MigrationPageRequest) {
                catchUpTraffic++;
            }
        }

        /// Every digest request sent — the legacy and the stamp form (A6) — as target and partition.
        private final List<Map.Entry<NodeId, Integer>> digests = new ArrayList<>();

        private void logDigest(NodeId target, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.DigestRequest request -> digests.add(Map.entry(target, request.partitionStart()));
                case DHTMessage.StampDigestRequest request -> digests.add(Map.entry(target, request.partition()));
                default -> { }
            }
        }

        void clearDigests() {
            digests.clear();
        }

        long digestsTo(Collection<NodeId> targets, Partition partition) {
            return digests.stream()
                          .filter(entry -> targets.contains(entry.getKey()))
                          .filter(entry -> entry.getValue() == partition.value())
                          .count();
        }

        private void route(Member member, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.GetRequest request ->
                    member.node().handleGetRequest(request, response -> reply(request.sender(), response));
                case DHTMessage.GetResponse response -> member.client().onGetResponse(response);
                case DHTMessage.ExistsRequest request ->
                    member.node().handleExistsRequest(request, response -> reply(request.sender(), response));
                case DHTMessage.ExistsResponse response -> member.client().onExistsResponse(response);
                case DHTMessage.DigestRequest request ->
                    member.node().handleDigestRequest(request, response -> reply(request.sender(), response));
                case DHTMessage.StampDigestRequest request ->
                    member.node().handleStampDigestRequest(request, response -> reply(request.sender(), response));
                case DHTMessage.DigestResponse response -> member.antiEntropy().onDigestResponse(response);
                case DHTMessage.MigrationDataRequest request ->
                    member.node().handleMigrationDataRequest(request, response -> reply(request.sender(), response));
                case DHTMessage.MigrationPageRequest request ->
                    member.node().handleMigrationPageRequest(request, response -> reply(request.sender(), response));
                case DHTMessage.MigrationDataResponse response -> member.antiEntropy().onMigrationDataResponse(response);
                case DHTMessage.MigrationPageResponse response -> member.antiEntropy().onMigrationPageResponse(response);
                default -> { }
            }
        }

        /// A silenced node neither receives nor answers.
        private void reply(NodeId to, ProtocolMessage response) {
            if (response instanceof DHTMessage.GetResponse get && silenced.contains(get.sender())) {
                return;
            }

            deliver(to, response);
        }
    }
}
