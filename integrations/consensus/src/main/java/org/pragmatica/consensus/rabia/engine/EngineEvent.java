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

import java.util.Collection;
import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// The 19-event alphabet of the engine transition table (spec §3.2). Each event carries the payload its row guards
/// read, plus the values its row effects name; nothing else.
public sealed interface EngineEvent {
    /// Every event type of the alphabet, in spec order. The totality test checks it against the permitted subclasses.
    List<Class<? extends EngineEvent>> ALPHABET = List.of(GenesisConfigCommitted.class,
                                                          FormedPeerDiscovered.class,
                                                          SyncMetaReq.class,
                                                          SyncMetaResp.class,
                                                          SnapshotInstallComplete.class,
                                                          ReconfigurationRequest.class,
                                                          SyncRetryTimeout.class,
                                                          SubmitBatch.class,
                                                          NewBatch.class,
                                                          BallotOrPropose.class,
                                                          SlotResendTick.class,
                                                          RoundRequest.class,
                                                          Decision.class,
                                                          ApplySuccess.class,
                                                          ApplyThrowable.class,
                                                          FarFutureOrGapTimeout.class,
                                                          ClusterQuorumLost.class,
                                                          ClusterQuorumActive.class,
                                                          StopRequested.class);

    /// The digest of a decided value, compared by the divergence check (`conflictHit`).
    record ValueDigest(String value) {
        public static ValueDigest valueDigest(String value) {
            return new ValueDigest(value);
        }
    }

    /// 1. The genesis configuration was committed.
    record GenesisConfigCommitted(VoterConfiguration cfg) implements EngineEvent {
        public static GenesisConfigCommitted genesisConfigCommitted(VoterConfiguration cfg) {
            return new GenesisConfigCommitted(cfg);
        }
    }

    /// 2. A formed cluster was discovered: its incarnation and its configuration.
    record FormedPeerDiscovered(EngineIncarnationId incId, VoterConfiguration cfg) implements EngineEvent {
        public static FormedPeerDiscovered formedPeerDiscovered(EngineIncarnationId incId, VoterConfiguration cfg) {
            return new FormedPeerDiscovered(incId, cfg);
        }
    }

    /// 3. A peer asks for sync metadata in round `roundId` at `epoch`.
    record SyncMetaReq(VoterId sender, long roundId, long epoch) implements EngineEvent {
        public static SyncMetaReq syncMetaReq(VoterId sender, long roundId, long epoch) {
            return new SyncMetaReq(sender, roundId, epoch);
        }
    }

    /// 4. A peer answers a sync metadata request: its configuration and its phase.
    record SyncMetaResp(VoterId sender, long roundId, VoterConfiguration cfg, long phase) implements EngineEvent {
        public static SyncMetaResp syncMetaResp(VoterId sender, long roundId, VoterConfiguration cfg, long phase) {
            return new SyncMetaResp(sender, roundId, cfg, phase);
        }
    }

    /// 5. A snapshot at `slot` under `cfg` finished installing.
    record SnapshotInstallComplete(long slot, VoterConfiguration cfg) implements EngineEvent {
        public static SnapshotInstallComplete snapshotInstallComplete(long slot, VoterConfiguration cfg) {
            return new SnapshotInstallComplete(slot, cfg);
        }
    }

    /// 6. The topology slice asks to move from `baseEpoch` to `targetVoters`.
    record ReconfigurationRequest(long baseEpoch, List<VoterId> targetVoters) implements EngineEvent {
        public static ReconfigurationRequest reconfigurationRequest(long baseEpoch, Collection<VoterId> targetVoters) {
            return new ReconfigurationRequest(baseEpoch, List.copyOf(targetVoters));
        }
    }

    /// 7. The sync retry timer fired.
    record SyncRetryTimeout() implements EngineEvent {
        public static SyncRetryTimeout syncRetryTimeout() {
            return new SyncRetryTimeout();
        }
    }

    /// 8. A local client submitted a batch.
    record SubmitBatch() implements EngineEvent {
        public static SubmitBatch submitBatch() {
            return new SubmitBatch();
        }
    }

    /// 9. A peer announced a batch.
    record NewBatch() implements EngineEvent {
        public static NewBatch newBatch() {
            return new NewBatch();
        }
    }

    /// 10. A proposal or an R1/R2 vote from `sender` for `slot` at `epoch`.
    record BallotOrPropose(VoterId sender, long epoch, long slot) implements EngineEvent {
        public static BallotOrPropose ballotOrPropose(VoterId sender, long epoch, long slot) {
            return new BallotOrPropose(sender, epoch, slot);
        }
    }

    /// 11. The slot resend timer fired.
    record SlotResendTick() implements EngineEvent {
        public static SlotResendTick slotResendTick() {
            return new SlotResendTick();
        }
    }

    /// 12. A peer asks for the proposals and votes of `(slot, round)` at `epoch`.
    record RoundRequest(VoterId sender, long epoch, long slot, long round) implements EngineEvent {
        public static RoundRequest roundRequest(VoterId sender, long epoch, long slot, long round) {
            return new RoundRequest(sender, epoch, slot, round);
        }
    }

    /// 13. A peer announced the decided value of `slot`.
    record Decision(long slot, ValueDigest val) implements EngineEvent {
        public static Decision decision(long slot, ValueDigest val) {
            return new Decision(slot, val);
        }
    }

    /// 14. Applying `slot` succeeded; `reconfig` holds the new roster when the decided value is a reconfiguration.
    record ApplySuccess(long slot, ValueDigest val, Option<Roster> reconfig) implements EngineEvent {
        public static ApplySuccess applySuccess(long slot, ValueDigest val, Option<Roster> reconfig) {
            return new ApplySuccess(slot, val, reconfig);
        }
    }

    /// 15. Applying `slot` failed with `cause`.
    record ApplyThrowable(long slot, Cause cause) implements EngineEvent {
        public static ApplyThrowable applyThrowable(long slot, Cause cause) {
            return new ApplyThrowable(slot, cause);
        }
    }

    /// 16. The far-future or decision-gap timer fired.
    record FarFutureOrGapTimeout() implements EngineEvent {
        public static FarFutureOrGapTimeout farFutureOrGapTimeout() {
            return new FarFutureOrGapTimeout();
        }
    }

    /// 17. The cluster lost quorum; `qseq` orders quorum notices.
    record ClusterQuorumLost(long qseq) implements EngineEvent {
        public static ClusterQuorumLost clusterQuorumLost(long qseq) {
            return new ClusterQuorumLost(qseq);
        }
    }

    /// 18. The cluster regained quorum; `qseq` orders quorum notices.
    record ClusterQuorumActive(long qseq) implements EngineEvent {
        public static ClusterQuorumActive clusterQuorumActive(long qseq) {
            return new ClusterQuorumActive(qseq);
        }
    }

    /// 19. The engine was asked to stop.
    record StopRequested() implements EngineEvent {
        public static StopRequested stopRequested() {
            return new StopRequested();
        }
    }
}
