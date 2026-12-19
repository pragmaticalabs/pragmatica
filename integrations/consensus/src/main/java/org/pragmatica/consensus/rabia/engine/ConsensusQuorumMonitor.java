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

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.lang.Option;


/// R-I13 FreshBeatQuorumMonitor: the one place a heartbeat is counted.
///
/// A pure, immutable model of the local live count. A peer is counted only while its latest received
/// beat is above the beat at which it was last expired, so a delayed beat of an expired peer never
/// re-counts it. Self is counted only while non-STOPPED and seated in the roster. Quorum and roster come
/// from the installed [VoterConfiguration] alone (row 89).
///
/// A configuration change goes through [#reconfigured], never a new monitor: `qseq` is strictly increasing
/// for the engine's life, across epochs, so no signal after the change falls under the FSM's
/// `qseq > lastQuorumSeq` guard, and a peer seated in both rosters keeps its beats, so its later timeout
/// still yields `Lost` (C-RAB-RC-1.am1).
///
/// Time is an input: the caller feeds beats ([#beatReceived]) and per-peer timeouts ([#peerTimedOut]); the
/// monitor reads no clock, sends no beat and owns no timer. The `quorum_loss_timeout` delay before a
/// below-quorum count is reported is the caller's: it decides when to feed the timeout. Every input returns
/// the successor monitor and the signal it caused, if any: a signal is emitted only when the quorum verdict
/// changes, with a strictly monotone `qseq`.
///
/// The initial verdict is read from the initial count (self only), without a signal and with `qseq` 0: a
/// roster of more than one voter starts below quorum until peers are heard, and a one-voter roster starts
/// active at `qseq` 0 and never emits. The FSM is therefore seeded from [#quorumActive] and [#qseq] at
/// install, never from the model's all-live Init.
public final class ConsensusQuorumMonitor {
    private static final long NO_BEAT = 0L;

    private final Roster roster;
    private final VoterId self;
    private final boolean selfRunning;
    private final Map<VoterId, Long> latestBeat;
    private final Map<VoterId, Long> expiredBeat;
    private final long qseq;
    private final boolean quorumActive;

    private ConsensusQuorumMonitor(Roster roster,
                                   VoterId self,
                                   boolean selfRunning,
                                   Map<VoterId, Long> latestBeat,
                                   Map<VoterId, Long> expiredBeat,
                                   long qseq,
                                   boolean quorumActive) {
        this.roster = roster;
        this.self = self;
        this.selfRunning = selfRunning;
        this.latestBeat = latestBeat;
        this.expiredBeat = expiredBeat;
        this.qseq = qseq;
        this.quorumActive = quorumActive;
    }

    public static ConsensusQuorumMonitor consensusQuorumMonitor(VoterConfiguration configuration, VoterId self) {
        return seeded(new ConsensusQuorumMonitor(configuration.roster(), self, true, Map.of(), Map.of(), 0, false));
    }

    /// A configuration change: the successor keeps `qseq`, the verdict, self's state and the beats of voters
    /// seated in both rosters, drops the beats of the others, then settles against the new roster's quorum.
    public Transition reconfigured(VoterConfiguration configuration) {
        var next = configuration.roster();

        return settle(new ConsensusQuorumMonitor(next,
                                                 self,
                                                 selfRunning,
                                                 seatedIn(latestBeat, next),
                                                 seatedIn(expiredBeat, next),
                                                 qseq,
                                                 quorumActive));
    }

    /// A beat from a peer: counted only when it is above the latest beat received from that sender (and so
    /// above its expiry), the sender is a distinct current-roster voter and not self.
    public Transition beatReceived(VoterId sender, long beat) {
        return acceptsBeat(sender, beat)
               ? settle(withLatest(sender, beat))
               : Transition.transition(this, Option.none());
    }

    /// The caller's heartbeat timeout for a peer: its latest beat is expired and no longer counts.
    public Transition peerTimedOut(VoterId peer) {
        return isPeer(peer)
               ? settle(withExpired(peer, latestOf(peer)))
               : Transition.transition(this, Option.none());
    }

    /// Self left (`false`) or re-entered (`true`) the STOPPED state; STOPPED self is not counted.
    public Transition selfRunning(boolean running) {
        return settle(new ConsensusQuorumMonitor(roster, self, running, latestBeat, expiredBeat, qseq, quorumActive));
    }

    /// Distinct current-roster voters counted live, self included when non-STOPPED and seated.
    public int liveCount() {
        return (int) roster.seats()
                           .stream()
                           .filter(this::isCounted)
                           .count();
    }

    /// The quorum of the installed roster, read from [Roster#quorum].
    public int quorum() {
        return roster.quorum();
    }

    public boolean quorumActive() {
        return quorumActive;
    }

    public long qseq() {
        return qseq;
    }

    private boolean isCounted(VoterId voter) {
        return voter.equals(self)
               ? selfRunning
               : latestOf(voter) > expiredOf(voter);
    }

    private boolean isPeer(VoterId voter) {
        return roster.contains(voter) && !voter.equals(self);
    }

    private boolean acceptsBeat(VoterId sender, long beat) {
        return isPeer(sender) && beat > latestOf(sender);
    }

    private long latestOf(VoterId voter) {
        return latestBeat.getOrDefault(voter, NO_BEAT);
    }

    private long expiredOf(VoterId voter) {
        return expiredBeat.getOrDefault(voter, NO_BEAT);
    }

    private ConsensusQuorumMonitor withLatest(VoterId sender, long beat) {
        return new ConsensusQuorumMonitor(roster,
                                          self,
                                          selfRunning,
                                          put(latestBeat, sender, beat),
                                          expiredBeat,
                                          qseq,
                                          quorumActive);
    }

    private ConsensusQuorumMonitor withExpired(VoterId peer, long beat) {
        return new ConsensusQuorumMonitor(roster,
                                          self,
                                          selfRunning,
                                          latestBeat,
                                          put(expiredBeat, peer, beat),
                                          qseq,
                                          quorumActive);
    }

    private boolean meetsQuorum() {
        return liveCount() >= quorum();
    }

    /// The successor's verdict against this monitor's: a change advances `qseq` and emits, no change does neither.
    private Transition settle(ConsensusQuorumMonitor successor) {
        return successor.meetsQuorum() == quorumActive
               ? Transition.transition(successor, Option.none())
               : successor.flipped();
    }

    private Transition flipped() {
        return Transition.transition(new ConsensusQuorumMonitor(roster,
                                                                self,
                                                                selfRunning,
                                                                latestBeat,
                                                                expiredBeat,
                                                                qseq + 1,
                                                                !quorumActive),
                                     Option.some(signal(!quorumActive, qseq + 1)));
    }

    private static ConsensusQuorumMonitor seeded(ConsensusQuorumMonitor initial) {
        return new ConsensusQuorumMonitor(initial.roster,
                                          initial.self,
                                          initial.selfRunning,
                                          initial.latestBeat,
                                          initial.expiredBeat,
                                          0,
                                          initial.meetsQuorum());
    }

    private static QuorumSignal signal(boolean active, long qseq) {
        return active
               ? ClusterQuorumActive.clusterQuorumActive(qseq)
               : ClusterQuorumLost.clusterQuorumLost(qseq);
    }

    private static Map<VoterId, Long> put(Map<VoterId, Long> source, VoterId key, long value) {
        return Stream.concat(source.entrySet().stream().filter(entry -> !entry.getKey()
                                                                              .equals(key)),
                             Stream.of(Map.entry(key, value)))
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Map<VoterId, Long> seatedIn(Map<VoterId, Long> source, Roster roster) {
        return source.entrySet()
                     .stream()
                     .filter(entry -> roster.contains(entry.getKey()))
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /// What a verdict change tells the engine, tagged with the monitor's own strictly monotone `qseq`.
    public sealed interface QuorumSignal {
        long qseq();
    }

    public record ClusterQuorumLost(long qseq) implements QuorumSignal {
        public static ClusterQuorumLost clusterQuorumLost(long qseq) {
            return new ClusterQuorumLost(qseq);
        }
    }

    public record ClusterQuorumActive(long qseq) implements QuorumSignal {
        public static ClusterQuorumActive clusterQuorumActive(long qseq) {
            return new ClusterQuorumActive(qseq);
        }
    }

    /// The successor monitor and the signal its input caused, if any.
    public record Transition(ConsensusQuorumMonitor monitor, Option<QuorumSignal> signal) {
        public static Transition transition(ConsensusQuorumMonitor monitor, Option<QuorumSignal> signal) {
            return new Transition(monitor, signal);
        }
    }
}
