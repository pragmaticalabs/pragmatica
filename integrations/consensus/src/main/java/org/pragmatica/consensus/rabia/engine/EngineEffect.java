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

import org.pragmatica.consensus.rabia.engine.EngineEvent.BallotOrPropose;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ReconfigurationRequest;
import org.pragmatica.consensus.rabia.engine.EngineEvent.RoundRequest;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SyncMetaResp;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ValueDigest;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// The actions of the transition table rows, as data (spec §3.2 Effects column). An effect evaluates no guard: every
/// branch of the table lives in a row guard. The executor runs a row's effects in list order, so an effect that reads
/// installed state (the voters epoch, the current phase) sees the effects listed before it.
///
/// Values an effect carries come from the event or from plain arithmetic on the guard view (`syncRoundId + 1`,
/// `slot + 1`); values owned elsewhere (the installed voters, PhaseData's local round, the snapshot donor) are read by
/// the executor at execution time.
public sealed interface EngineEffect {
    /// Effects that carry no value.
    enum Action implements EngineEffect {
        PUBLISH_ENGINE_SNAPSHOT,
        ARM_HEARTBEAT,
        ARM_SYNC_RETRY_TIMEOUT,
        CANCEL_SYNC_RETRY_TIMEOUT,
        /// Arm the slot stall timer with a fresh full decision-gap window.
        ARM_SLOT_STALL_TIMER,
        DISARM_SLOT_STALL_TIMER,
        /// Re-arm or disarm the slot stall timer by the R-I1d / R7-06 timer policy of the decision-gap shorthand.
        APPLY_SLOT_STALL_POLICY,
        CANCEL_ALL_TIMERS,
        CLEAR_SYNC_RESPS,
        /// Ask the sync coordinator's chosen donor (highest phase, lowest VoterId) for a chunked snapshot.
        REQUEST_SNAPSHOT_FROM_DONOR,
        REPLAY_BUFFERED_DECISIONS,
        ADVANCE_RETAINED_PHASE_DATA,
        CLEAR_REPAIR_REQUESTS,
        DRAIN_DEFERRED_BALLOTS,
        /// Drain the deferred ballots when this step advanced the installed epoch (T-09*, T-21d..f effect text).
        DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
        TRIM_PHASE_DATA,
        ENQUEUE_SUBMITTED_BATCH,
        BROADCAST_NEW_BATCH,
        INSERT_PENDING_BATCH,
        /// Re-send the current slot's held proposals and own R1/R2 records.
        RESEND_CURRENT_SLOT,
        /// Broadcast a RoundRequest for the current phase at PhaseData's local round.
        BROADCAST_LOCAL_ROUND_REQUEST,
        /// Broadcast a RoundRequest for the current phase at round 0 (quiet-slot probe).
        BROADCAST_ROUND_PROBE,
        INVOKE_FATAL_HALT,
        CLOSE_SNAPSHOT_WORKER
    }

    /// Why a submit or a pending promise is failed.
    enum Rejection implements Cause {
        GENESIS_PENDING("The engine awaits its genesis configuration"),
        CATCHING_UP("The engine is catching up"),
        QUORUM_PAUSED("The engine is paused without quorum"),
        ENGINE_STOPPED("The engine is stopped"),
        VOTER_REMOVED("This voter was removed from the roster"),
        ENGINE_HALTED("The engine halted on an apply failure"),
        SNAPSHOT_OUTCOME_UNKNOWN("The outcome of the submit is unknown after a snapshot install");
        private final String message;
        Rejection(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    record InstallVoterConfig(VoterConfiguration cfg) implements EngineEffect {
        public static InstallVoterConfig installVoterConfig(VoterConfiguration cfg) {
            return new InstallVoterConfig(cfg);
        }
    }

    record AdoptVoters(VoterConfiguration cfg) implements EngineEffect {
        public static AdoptVoters adoptVoters(VoterConfiguration cfg) {
            return new AdoptVoters(cfg);
        }
    }

    record SetLocalEngineIncarnation(EngineIncarnationId incId) implements EngineEffect {
        public static SetLocalEngineIncarnation setLocalEngineIncarnation(EngineIncarnationId incId) {
            return new SetLocalEngineIncarnation(incId);
        }
    }

    record SetCurrentPhase(long phase) implements EngineEffect {
        public static SetCurrentPhase setCurrentPhase(long phase) {
            return new SetCurrentPhase(phase);
        }
    }

    record SetSyncRoundId(long roundId) implements EngineEffect {
        public static SetSyncRoundId setSyncRoundId(long roundId) {
            return new SetSyncRoundId(roundId);
        }
    }

    record SetInFlight(boolean inFlight) implements EngineEffect {
        public static SetInFlight setInFlight(boolean inFlight) {
            return new SetInFlight(inFlight);
        }
    }

    record SetLastQuorumSeq(long qseq) implements EngineEffect {
        public static SetLastQuorumSeq setLastQuorumSeq(long qseq) {
            return new SetLastQuorumSeq(qseq);
        }
    }

    record SetQuorumActive(boolean active) implements EngineEffect {
        public static SetQuorumActive setQuorumActive(boolean active) {
            return new SetQuorumActive(active);
        }
    }

    /// Broadcast SyncMetaReq for `roundId` at the installed voters epoch.
    record BroadcastSyncMetaReq(long roundId) implements EngineEffect {
        public static BroadcastSyncMetaReq broadcastSyncMetaReq(long roundId) {
            return new BroadcastSyncMetaReq(roundId);
        }
    }

    record RecordSyncResp(SyncMetaResp resp) implements EngineEffect {
        public static RecordSyncResp recordSyncResp(SyncMetaResp resp) {
            return new RecordSyncResp(resp);
        }
    }

    /// Reply with SyncMetaResp for `roundId` to `to`, in O(1).
    record ReplySyncMetaResp(VoterId to, long roundId) implements EngineEffect {
        public static ReplySyncMetaResp replySyncMetaResp(VoterId to, long roundId) {
            return new ReplySyncMetaResp(to, roundId);
        }
    }

    /// Fail the promise of the submit being dispatched.
    record RejectSubmit(Rejection reason) implements EngineEffect {
        public static RejectSubmit rejectSubmit(Rejection reason) {
            return new RejectSubmit(reason);
        }
    }

    record FailPendingSubmits(Rejection reason) implements EngineEffect {
        public static FailPendingSubmits failPendingSubmits(Rejection reason) {
            return new FailPendingSubmits(reason);
        }
    }

    record FailPendingReconfigurations(Rejection reason) implements EngineEffect {
        public static FailPendingReconfigurations failPendingReconfigurations(Rejection reason) {
            return new FailPendingReconfigurations(reason);
        }
    }

    /// Install the snapshot at `slot` under `cfg`: own R-I1c records below `slot` are deleted, retained
    /// PhaseData[slot..slot+W] is kept.
    record InstallSnapshot(long slot, VoterConfiguration cfg) implements EngineEffect {
        public static InstallSnapshot installSnapshot(long slot, VoterConfiguration cfg) {
            return new InstallSnapshot(slot, cfg);
        }
    }

    /// Invoke `EngineFsm.applySlot(slot, val)`.
    record ApplySlot(long slot, ValueDigest val) implements EngineEffect {
        public static ApplySlot applySlot(long slot, ValueDigest val) {
            return new ApplySlot(slot, val);
        }
    }

    /// Raise observedClusterPhase to at least `slot`.
    record ObserveClusterPhase(long slot) implements EngineEffect {
        public static ObserveClusterPhase observeClusterPhase(long slot) {
            return new ObserveClusterPhase(slot);
        }
    }

    /// Buffer the decision (bounded at 256).
    record BufferDecision(long slot, ValueDigest val) implements EngineEffect {
        public static BufferDecision bufferDecision(long slot, ValueDigest val) {
            return new BufferDecision(slot, val);
        }
    }

    /// Learn a non-empty proposal batch, retain the ballot in PhaseData[currentPhase] and advance weak-MVC voting.
    record LearnRetainAndVote(BallotOrPropose msg) implements EngineEffect {
        public static LearnRetainAndVote learnRetainAndVote(BallotOrPropose msg) {
            return new LearnRetainAndVote(msg);
        }
    }

    /// Learn a non-empty proposal batch and retain the ballot in PhaseData[msg.slot] without voting.
    record LearnAndRetain(BallotOrPropose msg) implements EngineEffect {
        public static LearnAndRetain learnAndRetain(BallotOrPropose msg) {
            return new LearnAndRetain(msg);
        }
    }

    /// Drop a stale, untrusted or out-of-window ballot. The T-16d effect text also raises observedClusterPhase for a
    /// matching-roster ballot beyond currentPhase + W; that condition is carried by the spec's effect text, not by a
    /// row guard, so the executor applies it.
    record DropBallot(BallotOrPropose msg) implements EngineEffect {
        public static DropBallot dropBallot(BallotOrPropose msg) {
            return new DropBallot(msg);
        }
    }

    /// Hold a newer-epoch ballot in the bounded deferred buffer (256, oldest evicted).
    record DeferBallot(BallotOrPropose msg) implements EngineEffect {
        public static DeferBallot deferBallot(BallotOrPropose msg) {
            return new DeferBallot(msg);
        }
    }

    /// Send RoundRequest(self, voters.epoch, currentPhase, 0) to `to`, deduplicated within the tick.
    record SendRoundRequest(VoterId to) implements EngineEffect {
        public static SendRoundRequest sendRoundRequest(VoterId to) {
            return new SendRoundRequest(to);
        }
    }

    /// Replay the completed Decision(slot) (within the retained window) and the frontier Decision(currentPhase - 1).
    record ReplayPastDecisions(VoterId to, long slot) implements EngineEffect {
        public static ReplayPastDecisions replayPastDecisions(VoterId to, long slot) {
            return new ReplayPastDecisions(to, slot);
        }
    }

    /// Replay held proposals and own R1/R2 records for `(req.slot, req.round)` to `req.sender`.
    record ReplayRound(RoundRequest req) implements EngineEffect {
        public static ReplayRound replayRound(RoundRequest req) {
            return new ReplayRound(req);
        }
    }

    /// Log the CRITICAL divergence alarm for `slot`.
    record LogDivergence(long slot, ValueDigest val) implements EngineEffect {
        public static LogDivergence logDivergence(long slot, ValueDigest val) {
            return new LogDivergence(slot, val);
        }
    }

    /// Mark `slot` decided and record its digest.
    record MarkSlotDecided(long slot, ValueDigest val) implements EngineEffect {
        public static MarkSlotDecided markSlotDecided(long slot, ValueDigest val) {
            return new MarkSlotDecided(slot, val);
        }
    }

    /// Install the decided new roster at epoch + 1; no change when the decided value is not a reconfiguration.
    record InstallDecidedRoster(Option<Roster> newRoster) implements EngineEffect {
        public static InstallDecidedRoster installDecidedRoster(Option<Roster> newRoster) {
            return new InstallDecidedRoster(newRoster);
        }
    }

    /// Complete the local promises of `slot` after delivery.
    record CompleteSlotPromises(long slot) implements EngineEffect {
        public static CompleteSlotPromises completeSlotPromises(long slot) {
            return new CompleteSlotPromises(slot);
        }
    }

    record RollbackBatchOverlay(long slot) implements EngineEffect {
        public static RollbackBatchOverlay rollbackBatchOverlay(long slot) {
            return new RollbackBatchOverlay(slot);
        }
    }

    /// Log the FATAL apply failure of `slot`.
    record LogApplyFailure(long slot, Cause cause) implements EngineEffect {
        public static LogApplyFailure logApplyFailure(long slot, Cause cause) {
            return new LogApplyFailure(slot, cause);
        }
    }

    record EnqueueReconfiguration(ReconfigurationRequest cmd) implements EngineEffect {
        public static EnqueueReconfiguration enqueueReconfiguration(ReconfigurationRequest cmd) {
            return new EnqueueReconfiguration(cmd);
        }
    }
}
