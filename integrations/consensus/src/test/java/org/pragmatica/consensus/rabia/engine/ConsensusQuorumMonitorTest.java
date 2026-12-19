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
package org.pragmatica.consensus.rabia.engine;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.rabia.engine.ConsensusQuorumMonitor.ClusterQuorumActive;
import org.pragmatica.consensus.rabia.engine.ConsensusQuorumMonitor.ClusterQuorumLost;
import org.pragmatica.consensus.rabia.engine.ConsensusQuorumMonitor.Transition;
import org.pragmatica.lang.Option;

import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.rosterOfSize;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;
import static org.assertj.core.api.Assertions.assertThat;


/// R-I13 FreshBeatQuorumMonitor: a beat is counted only when it is above the latest received beat and above
/// the beat at which its sender was expired, and only for a sender seated in the installed roster.
class ConsensusQuorumMonitorTest {
    private static final VoterId SELF = voter("n1", 1);
    private static final VoterId P2 = voter("n2", 2);
    private static final VoterId P3 = voter("n3", 3);

    @Test
    void staleBeat_afterExpiry_isNotCounted_andAFresherOneIs() {
        var monitor = monitorOf(3, SELF);
        var heard = monitor.beatReceived(P2, 5).monitor();
        assertThat(heard.liveCount()).isEqualTo(2);

        var expired = heard.peerTimedOut(P2).monitor();
        assertThat(expired.liveCount()).as("expired at beat 5").isEqualTo(1);

        var delayed = expired.beatReceived(P2, 5);
        assertThat(delayed.monitor().liveCount()).as("delayed beat 5 re-counts the expired peer").isEqualTo(1);
        assertThat(delayed.signal()).isEqualTo(Option.none());

        var older = delayed.monitor().beatReceived(P2, 4);
        assertThat(older.monitor().liveCount()).as("older beat 4 re-counts the expired peer").isEqualTo(1);

        var fresh = older.monitor().beatReceived(P2, 6);
        assertThat(fresh.monitor().liveCount()).as("beat 6 counts again").isEqualTo(2);
    }

    @Test
    void selfStopped_isNotCounted() {
        var monitor = monitorOf(3, SELF).beatReceived(P2, 1).monitor().selfRunning(false).monitor();

        assertThat(monitor.liveCount()).isEqualTo(1);
        assertThat(monitor.quorum()).isEqualTo(2);
        assertThat(monitor.quorumActive()).isFalse();
    }

    @Test
    void selfOutsideTheRoster_isNotCounted() {
        var outsider = voter("x9", 99);
        var monitor = monitorOf(3, outsider).beatReceived(P2, 1).monitor();

        assertThat(monitor.liveCount()).isEqualTo(1);
    }

    @Test
    void beatFromANonRosterSender_doesNotRaiseTheCount() {
        var monitor = monitorOf(3, SELF);
        var stranger = monitor.beatReceived(voter("n9", 9), 1).monitor();
        var otherIncarnation = stranger.beatReceived(voter("n2", 99), 1).monitor();

        assertThat(otherIncarnation.liveCount()).isEqualTo(monitor.liveCount());
        assertThat(otherIncarnation.quorumActive()).isFalse();
    }

    @Test
    void lostThenActiveThenLost_emitStrictlyIncreasingQseq_andNothingWhenTheVerdictHolds() {
        var start = monitorOf(3, SELF);

        var active = start.beatReceived(P2, 1);
        var steady = active.monitor().beatReceived(P3, 1);
        var lostOne = steady.monitor().peerTimedOut(P2);
        var lostTwo = lostOne.monitor().peerTimedOut(P3);
        var back = lostTwo.monitor().beatReceived(P3, 2);
        var gone = back.monitor().peerTimedOut(P3);

        assertThat(active.signal()).isEqualTo(Option.some(ClusterQuorumActive.clusterQuorumActive(1)));
        assertThat(steady.signal()).as("count 3, verdict holds").isEqualTo(Option.none());
        assertThat(lostOne.signal()).as("count 2, verdict holds").isEqualTo(Option.none());
        assertThat(lostTwo.signal()).isEqualTo(Option.some(ClusterQuorumLost.clusterQuorumLost(2)));
        assertThat(back.signal()).isEqualTo(Option.some(ClusterQuorumActive.clusterQuorumActive(3)));
        assertThat(gone.signal()).isEqualTo(Option.some(ClusterQuorumLost.clusterQuorumLost(4)));
        assertThat(List.of(active, lostTwo, back, gone).stream().map(Transition::monitor).map(ConsensusQuorumMonitor::qseq).toList())
            .containsExactly(1L, 2L, 3L, 4L);
    }

    @Test
    void quorum_isReadFromTheInstalledRoster_forRostersOneToFive() {
        for (int size = 1; size <= 5; size++) {
            var roster = rosterOfSize(size).unwrap();
            var monitor = monitorOf(size, SELF);

            assertThat(monitor.quorum()).as("size " + size).isEqualTo(roster.quorum());
            assertThat(monitor.quorumActive()).as("self alone, size " + size).isEqualTo(1 >= roster.quorum());
            assertThat(withPeers(monitor, roster.quorum() - 1).quorumActive()).as("quorum reached, size " + size).isTrue();
            if (roster.quorum() >= 2) {
                assertThat(withPeers(monitor, roster.quorum() - 2).quorumActive()).as("one short, size " + size).isFalse();
            }
        }
    }

    @Test
    void latestBeat_isTheMaximumReceived_soADelayedBeatAfterExpiryNeverRecountsThePeer() {
        var monitor = monitorOf(3, SELF).beatReceived(P2, 5)
                                        .monitor()
                                        .beatReceived(P2, 3)
                                        .monitor()
                                        .peerTimedOut(P2)
                                        .monitor()
                                        .beatReceived(P2, 4)
                                        .monitor();

        assertThat(monitor.liveCount()).as("delayed beat 4 after expiry at the maximum beat 5").isEqualTo(1);
    }

    @Test
    void reconfigured_everySignalAfterAnEpochChange_passesTheFsmGuardOnTheLastQuorumSeq() {
        var lastQuorumSeq = 3L;
        var voter = monitorOf(3, SELF).beatReceived(P2, 1)
                                      .monitor()
                                      .peerTimedOut(P2)
                                      .monitor()
                                      .beatReceived(P2, 2)
                                      .monitor();
        assertThat(voter.qseq()).as("FSM saw Active(1), Lost(2), Active(3)").isEqualTo(lastQuorumSeq);

        var changed = voter.reconfigured(configurationOf(1, 3));
        var beat = changed.monitor().beatReceived(P2, 3);
        var timedOut = beat.monitor().peerTimedOut(P2);
        var signals = Stream.of(changed, beat, timedOut).map(Transition::signal).flatMap(Option::stream).toList();

        assertThat(signals).as("P2 lost after the change is reported").isNotEmpty();
        assertThat(signals).as("every signal passes the FSM guard qseq > lastQuorumSeq " + lastQuorumSeq)
                           .allMatch(signal -> signal.qseq() > lastQuorumSeq);
        assertThat(timedOut.signal()).isEqualTo(Option.some(ClusterQuorumLost.clusterQuorumLost(4)));
    }

    @Test
    void reconfigured_peerCrashedBeforeTheChange_yieldsLostOnItsTimeout_withNoFurtherBeat() {
        var changed = threeOfThreeHeard().reconfigured(configurationOf(1, 4)).monitor();
        var crashed = changed.peerTimedOut(P3);

        assertThat(crashed.signal()).as("P3 crashed after beat 1, expired after the change")
                                    .isEqualTo(Option.some(ClusterQuorumLost.clusterQuorumLost(2)));
        assertThat(crashed.monitor().quorumActive()).isFalse();
    }

    @Test
    void reconfigured_activeClusterWhoseNewRosterKeepsQuorum_emitsNothing() {
        var active = threeOfThreeHeard();
        var changed = active.reconfigured(configurationOf(1, 4));

        assertThat(changed.signal()).isEqualTo(Option.none());
        assertThat(changed.monitor().quorumActive()).as("count 3, quorum 3 of four").isTrue();
        assertThat(changed.monitor().qseq()).as("qseq carried across the change").isEqualTo(active.qseq());
    }

    @Test
    void reconfigured_countBelowTheNewRostersQuorum_emitsLostAtTheChange() {
        var active = monitorOf(3, SELF).beatReceived(P2, 1).monitor();
        var changed = active.reconfigured(configurationOf(1, 5));

        assertThat(changed.signal()).as("count 2, quorum 3 of five")
                                    .isEqualTo(Option.some(ClusterQuorumLost.clusterQuorumLost(2)));
    }

    @Test
    void reconfigured_voterRemovedThenReadded_isNotCountedFromItsBeatsBeforeTheRemoval() {
        var heard = monitorOf(3, SELF).beatReceived(P2, 5).monitor().beatReceived(P3, 5).monitor();
        var readded = heard.reconfigured(configurationOf(1, 2)).monitor().reconfigured(configurationOf(2, 3)).monitor();

        assertThat(readded.liveCount()).as("P3's beat 5 predates its removal").isEqualTo(2);
    }

    /// Roster of three, P2 and P3 heard at beat 1: Active(1), count 3.
    private static ConsensusQuorumMonitor threeOfThreeHeard() {
        return monitorOf(3, SELF).beatReceived(P2, 1).monitor().beatReceived(P3, 1).monitor();
    }

    private static ConsensusQuorumMonitor withPeers(ConsensusQuorumMonitor monitor, int peers) {
        var result = monitor;
        for (int i = 0; i < peers; i++) {
            result = result.beatReceived(voter("n" + (i + 2), i + 2), 1).monitor();
        }
        return result;
    }

    private static ConsensusQuorumMonitor monitorOf(int rosterSize, VoterId self) {
        return ConsensusQuorumMonitor.consensusQuorumMonitor(configurationOf(0, rosterSize), self);
    }

    private static VoterConfiguration configurationOf(long epoch, int rosterSize) {
        return VoterConfiguration.voterConfiguration(EngineIncarnationId.engineIncarnationId(1, 1),
                                                     epoch,
                                                     rosterOfSize(rosterSize).unwrap())
                                 .unwrap();
    }

    private static VoterId voter(String node, long token) {
        return seat(node, token).unwrap();
    }
}
