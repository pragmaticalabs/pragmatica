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

import org.pragmatica.lang.Option;


/// STUB (tests-first commit): counts every beat from anyone, never expires, never emits.
public final class ConsensusQuorumMonitor {
    private final Roster roster;
    private final Map<VoterId, Long> counted;

    private ConsensusQuorumMonitor(Roster roster, Map<VoterId, Long> counted) {
        this.roster = roster;
        this.counted = counted;
    }

    public static ConsensusQuorumMonitor consensusQuorumMonitor(VoterConfiguration configuration, VoterId self) {
        return new ConsensusQuorumMonitor(configuration.roster(), Map.of());
    }

    public Transition beatReceived(VoterId sender, long beat) {
        return Transition.transition(new ConsensusQuorumMonitor(roster, with(sender, beat)), Option.none());
    }

    public Transition peerTimedOut(VoterId peer) {
        return Transition.transition(this, Option.none());
    }

    public Transition selfRunning(boolean running) {
        return Transition.transition(this, Option.none());
    }

    public int liveCount() {
        return counted.size() + 1;
    }

    public int quorum() {
        return roster.quorum();
    }

    public boolean quorumActive() {
        return liveCount() >= quorum();
    }

    public long qseq() {
        return 0;
    }

    private Map<VoterId, Long> with(VoterId sender, long beat) {
        return Map.of(sender, beat);
    }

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

    public record Transition(ConsensusQuorumMonitor monitor, Option<QuorumSignal> signal) {
        public static Transition transition(ConsensusQuorumMonitor monitor, Option<QuorumSignal> signal) {
            return new Transition(monitor, signal);
        }
    }
}
