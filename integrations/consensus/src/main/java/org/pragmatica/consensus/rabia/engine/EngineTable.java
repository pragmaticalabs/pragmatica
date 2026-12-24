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
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

import org.pragmatica.consensus.rabia.engine.EngineEvent.ApplySuccess;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ApplyThrowable;
import org.pragmatica.consensus.rabia.engine.EngineEvent.BallotOrPropose;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ClusterQuorumActive;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ClusterQuorumLost;
import org.pragmatica.consensus.rabia.engine.EngineEvent.Decision;
import org.pragmatica.consensus.rabia.engine.EngineEvent.FarFutureOrGapTimeout;
import org.pragmatica.consensus.rabia.engine.EngineEvent.FormedPeerDiscovered;
import org.pragmatica.consensus.rabia.engine.EngineEvent.GenesisConfigCommitted;
import org.pragmatica.consensus.rabia.engine.EngineEvent.NewBatch;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ReconfigurationRequest;
import org.pragmatica.consensus.rabia.engine.EngineEvent.RoundRequest;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SlotResendTick;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SnapshotInstallComplete;
import org.pragmatica.consensus.rabia.engine.EngineEvent.StopRequested;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SubmitBatch;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SyncMetaReq;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SyncMetaResp;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SyncRetryTimeout;
import org.pragmatica.consensus.rabia.engine.EngineEffect.Rejection;
import org.pragmatica.consensus.rabia.engine.EngineFsm.Row;
import org.pragmatica.consensus.rabia.engine.EngineFsm.TableError;
import org.pragmatica.consensus.rabia.engine.EngineFsm.Transition;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.consensus.rabia.engine.EngineEffect.Action.*;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.AdoptVoters.adoptVoters;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.ApplySlot.applySlot;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.BroadcastSyncMetaReq.broadcastSyncMetaReq;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.BufferDecision.bufferDecision;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.CompleteSlotPromises.completeSlotPromises;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.DeferBallot.deferBallot;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.DropBallot.dropBallot;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.EnqueueReconfiguration.enqueueReconfiguration;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.FailPendingReconfigurations.failPendingReconfigurations;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.FailPendingSubmits.failPendingSubmits;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.InstallDecidedRoster.installDecidedRoster;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.InstallSnapshot.installSnapshot;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.InstallVoterConfig.installVoterConfig;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.LearnAndRetain.learnAndRetain;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.LearnRetainAndVote.learnRetainAndVote;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.LogApplyFailure.logApplyFailure;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.LogDivergence.logDivergence;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.MarkSlotDecided.markSlotDecided;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.ObserveClusterPhase.observeClusterPhase;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.RecordSyncResp.recordSyncResp;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.RejectSubmit.rejectSubmit;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.ReplayPastDecisions.replayPastDecisions;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.ReplayRound.replayRound;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.ReplySyncMetaResp.replySyncMetaResp;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.RollbackBatchOverlay.rollbackBatchOverlay;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SendRoundRequest.sendRoundRequest;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SetCurrentPhase.setCurrentPhase;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SetInFlight.setInFlight;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SetLastQuorumSeq.setLastQuorumSeq;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SetLocalEngineIncarnation.setLocalEngineIncarnation;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SetQuorumActive.setQuorumActive;
import static org.pragmatica.consensus.rabia.engine.EngineEffect.SetSyncRoundId.setSyncRoundId;
import static org.pragmatica.consensus.rabia.engine.EngineFsm.*;
import static org.pragmatica.consensus.rabia.engine.EngineState.*;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// The rows of the engine transition table (spec §3.2, rows T-01 .. T-39b), in spec order, one [Row] per spec row.
///
/// Each guard is the spec's Guard cell over the shorthands of [EngineFsm]; each Next is the spec's Next cell (empty
/// where the cell reads "unchanged"); each effect list is the spec's Effects cell as [EngineEffect] data, in the
/// cell's order. No effect evaluates a guard.
sealed interface EngineTable {
    Set<EngineState> LIVE = Set.of(GENESIS_PENDING, CATCHING_UP, VOTER, PAUSED);
    Set<EngineState> MEMBER_STATES = Set.of(VOTER, PAUSED, CATCHING_UP);
    Set<EngineState> PAUSED_OR_CATCHING_UP = Set.of(PAUSED, CATCHING_UP);
    Option<EngineState> UNCHANGED = Option.none();

    List<Row> ROWS = List.of(
    // ---- GENESIS_PENDING ----
    on("T-01",
       Set.of(GENESIS_PENDING),
       GenesisConfigCommitted.class,
       (view, e) -> validGenesis(view, e.cfg()) && view.quorumActive(),
       to(VOTER),
       (view, e) -> List.of(installVoterConfig(e.cfg()),
                            setCurrentPhase(0),
                            PUBLISH_ENGINE_SNAPSHOT,
                            ARM_HEARTBEAT,
                            APPLY_SLOT_STALL_POLICY)),
                             on("T-02",
                                Set.of(GENESIS_PENDING),
                                GenesisConfigCommitted.class,
                                (view, e) -> validGenesis(view, e.cfg()) && !view.quorumActive(),
                                to(PAUSED),
                                (view, e) -> List.of(installVoterConfig(e.cfg()),
                                                     setCurrentPhase(0),
                                                     PUBLISH_ENGINE_SNAPSHOT,
                                                     ARM_HEARTBEAT)),
                             on("T-02b",
                                Set.of(GENESIS_PENDING),
                                GenesisConfigCommitted.class,
                                (view, e) -> !validGenesis(view, e.cfg()),
                                to(GENESIS_PENDING),
                                (view, e) -> List.of()),
                             on("T-03",
                                Set.of(GENESIS_PENDING),
                                FormedPeerDiscovered.class,
                                (view, e) -> true,
                                to(CATCHING_UP),
                                (view, e) -> List.of(setLocalEngineIncarnation(e.incId()),
                                                     adoptVoters(e.cfg()),
                                                     setSyncRoundId(1),
                                                     setInFlight(true),
                                                     broadcastSyncMetaReq(1),
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-04a",
                                Set.of(GENESIS_PENDING),
                                ClusterQuorumLost.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()),
                                to(GENESIS_PENDING),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()), setQuorumActive(false))),
                             on("T-04b",
                                Set.of(GENESIS_PENDING),
                                ClusterQuorumLost.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(GENESIS_PENDING),
                                (view, e) -> List.of()),
                             on("T-04c",
                                Set.of(GENESIS_PENDING),
                                ClusterQuorumActive.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()),
                                to(GENESIS_PENDING),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()), setQuorumActive(true))),
                             on("T-04d",
                                Set.of(GENESIS_PENDING),
                                ClusterQuorumActive.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(GENESIS_PENDING),
                                (view, e) -> List.of()),
                             on("T-04e",
                                Set.of(GENESIS_PENDING),
                                SubmitBatch.class,
                                (view, e) -> true,
                                to(GENESIS_PENDING),
                                (view, e) -> List.of(rejectSubmit(Rejection.GENESIS_PENDING))),
                             ignore("T-04f",
                                    Set.of(GENESIS_PENDING),
                                    to(GENESIS_PENDING),
                                    List.of(SyncMetaReq.class,
                                            SyncMetaResp.class,
                                            SnapshotInstallComplete.class,
                                            ReconfigurationRequest.class,
                                            SyncRetryTimeout.class,
                                            NewBatch.class,
                                            BallotOrPropose.class,
                                            SlotResendTick.class,
                                            RoundRequest.class,
                                            Decision.class,
                                            ApplySuccess.class,
                                            ApplyThrowable.class,
                                            FarFutureOrGapTimeout.class)),
    // ---- CATCHING_UP ----
                             on("T-05",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> validSyncResp(view, r) && r.cfg()
                                                                        .epoch() > view.votersEpoch(),
                                to(CATCHING_UP),
                                (view, r) -> List.of(adoptVoters(r.cfg()),
                                                     DRAIN_DEFERRED_BALLOTS,
                                                     setSyncRoundId(view.syncRoundId() + 1),
                                                     CLEAR_SYNC_RESPS,
                                                     setInFlight(true),
                                                     broadcastSyncMetaReq(view.syncRoundId() + 1),
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-06",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> validSyncResp(view, r)
                                             && r.cfg()
                                                 .epoch() == view.votersEpoch()
                                             && confirmedQuorum(view)
                                             && donorAhead(view),
                                to(CATCHING_UP),
                                (view, r) -> List.of(recordSyncResp(r),
                                                     setInFlight(true),
                                                     REQUEST_SNAPSHOT_FROM_DONOR,
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-07a",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> validSyncResp(view, r)
                                             && r.cfg()
                                                 .epoch() == view.votersEpoch()
                                             && confirmedQuorum(view)
                                             && !donorAhead(view)
                                             && selfInVoters(view)
                                             && view.quorumActive(),
                                to(VOTER),
                                (view, r) -> List.of(setInFlight(false),
                                                     CLEAR_SYNC_RESPS,
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     REPLAY_BUFFERED_DECISIONS,
                                                     ADVANCE_RETAINED_PHASE_DATA,
                                                     ARM_SLOT_STALL_TIMER,
                                                     ARM_HEARTBEAT)),
                             on("T-07b",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> validSyncResp(view, r)
                                             && r.cfg()
                                                 .epoch() == view.votersEpoch()
                                             && confirmedQuorum(view)
                                             && !donorAhead(view)
                                             && selfInVoters(view)
                                             && !view.quorumActive(),
                                to(PAUSED),
                                (view, r) -> List.of(setInFlight(false),
                                                     CLEAR_SYNC_RESPS,
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     REPLAY_BUFFERED_DECISIONS,
                                                     ARM_HEARTBEAT)),
                             on("T-07c",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> validSyncResp(view, r)
                                             && r.cfg()
                                                 .epoch() == view.votersEpoch()
                                             && confirmedQuorum(view)
                                             && !donorAhead(view)
                                             && !selfInVoters(view),
                                to(CATCHING_UP),
                                (view, r) -> List.of(setInFlight(false),
                                                     CLEAR_SYNC_RESPS,
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     REPLAY_BUFFERED_DECISIONS)),
                             on("T-08a",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> validSyncResp(view, r)
                                             && r.cfg()
                                                 .epoch() == view.votersEpoch()
                                             && !confirmedQuorum(view),
                                to(CATCHING_UP),
                                (view, r) -> List.of(recordSyncResp(r))),
                             on("T-08b",
                                Set.of(CATCHING_UP),
                                SyncMetaResp.class,
                                (view, r) -> !validSyncResp(view, r),
                                to(CATCHING_UP),
                                (view, r) -> List.of()),
                             on("T-09a",
                                Set.of(CATCHING_UP),
                                SnapshotInstallComplete.class,
                                (view, e) -> validSnap(view, e.slot(), e.cfg())
                                             && selfIn(view, e.cfg())
                                             && view.quorumActive(),
                                to(VOTER),
                                (view, e) -> List.of(installSnapshot(e.slot(), e.cfg()),
                                                     setCurrentPhase(e.slot()),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
                                                     setInFlight(false),
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     failPendingSubmits(Rejection.SNAPSHOT_OUTCOME_UNKNOWN),
                                                     REPLAY_BUFFERED_DECISIONS,
                                                     ARM_HEARTBEAT,
                                                     APPLY_SLOT_STALL_POLICY)),
                             on("T-09b",
                                Set.of(CATCHING_UP),
                                SnapshotInstallComplete.class,
                                (view, e) -> validSnap(view, e.slot(), e.cfg())
                                             && selfIn(view, e.cfg())
                                             && !view.quorumActive(),
                                to(PAUSED),
                                (view, e) -> List.of(installSnapshot(e.slot(), e.cfg()),
                                                     setCurrentPhase(e.slot()),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
                                                     setInFlight(false),
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     failPendingSubmits(Rejection.SNAPSHOT_OUTCOME_UNKNOWN),
                                                     REPLAY_BUFFERED_DECISIONS,
                                                     ARM_HEARTBEAT)),
                             on("T-09c",
                                Set.of(CATCHING_UP),
                                SnapshotInstallComplete.class,
                                (view, e) -> validSnap(view, e.slot(), e.cfg()) && !selfIn(view, e.cfg()),
                                to(CATCHING_UP),
                                (view, e) -> List.of(installSnapshot(e.slot(), e.cfg()),
                                                     setCurrentPhase(e.slot()),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
                                                     setInFlight(false),
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     failPendingSubmits(Rejection.SNAPSHOT_OUTCOME_UNKNOWN),
                                                     REPLAY_BUFFERED_DECISIONS)),
                             on("T-10",
                                Set.of(CATCHING_UP),
                                SnapshotInstallComplete.class,
                                (view, e) -> !validSnap(view, e.slot(), e.cfg()),
                                to(CATCHING_UP),
                                (view, e) -> List.of()),
                             on("T-11",
                                Set.of(CATCHING_UP),
                                Decision.class,
                                (view, e) -> e.slot() == view.currentPhase() && !view.inFlight(),
                                to(CATCHING_UP),
                                (view, e) -> List.of(applySlot(e.slot(), e.val()))),
                             on("T-12a",
                                Set.of(CATCHING_UP),
                                Decision.class,
                                (view, e) -> (e.slot() > view.currentPhase() || e.slot() == view.currentPhase()) && view.inFlight(),
                                to(CATCHING_UP),
                                (view, e) -> List.of(observeClusterPhase(e.slot()),
                                                     bufferDecision(e.slot(), e.val()))),
                             on("T-12b",
                                Set.of(CATCHING_UP),
                                Decision.class,
                                (view, e) -> e.slot() > view.currentPhase() && !view.inFlight(),
                                to(CATCHING_UP),
                                (view, e) -> List.of(observeClusterPhase(e.slot()),
                                                     bufferDecision(e.slot(), e.val()))),
                             on("T-13a",
                                Set.of(CATCHING_UP),
                                ClusterQuorumLost.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()) && selfInVoters(view),
                                to(PAUSED),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()),
                                                     setQuorumActive(false),
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     ARM_HEARTBEAT)),
                             on("T-13b",
                                Set.of(CATCHING_UP),
                                ClusterQuorumLost.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()) && !selfInVoters(view),
                                to(CATCHING_UP),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()),
                                                     setQuorumActive(false),
                                                     CANCEL_SYNC_RETRY_TIMEOUT)),
                             on("T-13c",
                                Set.of(CATCHING_UP),
                                ClusterQuorumLost.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(CATCHING_UP),
                                (view, e) -> List.of()),
                             on("T-13d",
                                Set.of(CATCHING_UP),
                                ClusterQuorumActive.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()) && !view.inFlight(),
                                to(CATCHING_UP),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()),
                                                     setQuorumActive(true),
                                                     setSyncRoundId(view.syncRoundId() + 1),
                                                     setInFlight(true),
                                                     broadcastSyncMetaReq(view.syncRoundId() + 1),
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-13e",
                                Set.of(CATCHING_UP),
                                ClusterQuorumActive.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()) && view.inFlight(),
                                to(CATCHING_UP),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()), setQuorumActive(true))),
                             on("T-13f",
                                Set.of(CATCHING_UP),
                                ClusterQuorumActive.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(CATCHING_UP),
                                (view, e) -> List.of()),
                             on("T-13i",
                                Set.of(CATCHING_UP),
                                SubmitBatch.class,
                                (view, e) -> true,
                                to(CATCHING_UP),
                                (view, e) -> List.of(rejectSubmit(Rejection.CATCHING_UP))),
                             ignore("T-13j",
                                    Set.of(CATCHING_UP),
                                    to(CATCHING_UP),
                                    List.of(GenesisConfigCommitted.class,
                                            FormedPeerDiscovered.class,
                                            ReconfigurationRequest.class,
                                            NewBatch.class,
                                            FarFutureOrGapTimeout.class)),
                             on("T-13k",
                                Set.of(CATCHING_UP),
                                SyncRetryTimeout.class,
                                (view, e) -> view.inFlight() && view.quorumActive(),
                                to(CATCHING_UP),
                                (view, e) -> List.of(setSyncRoundId(view.syncRoundId() + 1),
                                                     CLEAR_SYNC_RESPS,
                                                     broadcastSyncMetaReq(view.syncRoundId() + 1),
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-13l",
                                Set.of(CATCHING_UP),
                                SyncRetryTimeout.class,
                                (view, e) -> !view.inFlight() || !view.quorumActive(),
                                to(CATCHING_UP),
                                (view, e) -> List.of()),
    // ---- VOTER, and the rows shared by VOTER / PAUSED / CATCHING_UP ----
                             on("T-14",
                                Set.of(VOTER),
                                SubmitBatch.class,
                                (view, e) -> true,
                                to(VOTER),
                                (view, e) -> List.of(ENQUEUE_SUBMITTED_BATCH, BROADCAST_NEW_BATCH)),
                             on("T-15",
                                Set.of(VOTER),
                                NewBatch.class,
                                (view, e) -> true,
                                to(VOTER),
                                (view, e) -> List.of(INSERT_PENDING_BATCH)),
                             on("T-16a",
                                Set.of(VOTER),
                                BallotOrPropose.class,
                                (view, msg) -> eligibleBallot(view, msg) && msg.slot() == view.currentPhase(),
                                to(VOTER),
                                (view, msg) -> List.of(learnRetainAndVote(msg))),
                             on("T-16b",
                                Set.of(VOTER),
                                BallotOrPropose.class,
                                (view, msg) -> eligibleBallot(view, msg) && msg.slot() > view.currentPhase(),
                                to(VOTER),
                                (view, msg) -> List.of(learnAndRetain(msg))),
                             on("T-16c",
                                PAUSED_OR_CATCHING_UP,
                                BallotOrPropose.class,
                                (view, msg) -> eligibleBallot(view, msg),
                                UNCHANGED,
                                (view, msg) -> List.of(learnAndRetain(msg))),
                             on("T-16d",
                                MEMBER_STATES,
                                BallotOrPropose.class,
                                (view, msg) -> !eligibleBallot(view, msg)
                                               && msg.epoch() <= view.votersEpoch()
                                               && !(msg.slot() < view.currentPhase() && isTrustedPeer(view, msg.sender())),
                                UNCHANGED,
                                (view, msg) -> List.of(dropBallot(msg))),
                             on("T-16e",
                                MEMBER_STATES,
                                BallotOrPropose.class,
                                (view, msg) -> !eligibleBallot(view, msg) && msg.epoch() > view.votersEpoch(),
                                UNCHANGED,
                                (view, msg) -> List.of(deferBallot(msg), sendRoundRequest(msg.sender()))),
                             on("T-16f",
                                MEMBER_STATES,
                                BallotOrPropose.class,
                                (view, msg) -> !eligibleBallot(view, msg)
                                               && msg.epoch() <= view.votersEpoch()
                                               && msg.slot() < view.currentPhase()
                                               && isTrustedPeer(view, msg.sender()),
                                UNCHANGED,
                                (view, msg) -> List.of(replayPastDecisions(msg.sender(), msg.slot()))),
                             on("T-17",
                                Set.of(VOTER),
                                Decision.class,
                                (view, e) -> e.slot() == view.currentPhase(),
                                to(VOTER),
                                (view, e) -> List.of(applySlot(e.slot(), e.val()))),
                             on("T-19",
                                Set.of(VOTER),
                                Decision.class,
                                (view, e) -> e.slot() > view.currentPhase(),
                                to(VOTER),
                                (view, e) -> List.of(observeClusterPhase(e.slot()),
                                                     bufferDecision(e.slot(), e.val()),
                                                     ARM_SLOT_STALL_TIMER)),
                             on("T-20a",
                                MEMBER_STATES,
                                Decision.class,
                                (view, e) -> e.slot() < view.currentPhase() && conflictHit(view, e.slot(), e.val()),
                                to(STOPPED),
                                (view, e) -> List.of(logDivergence(e.slot(), e.val()),
                                                     CANCEL_ALL_TIMERS,
                                                     INVOKE_FATAL_HALT)),
                             on("T-20b",
                                MEMBER_STATES,
                                Decision.class,
                                (view, e) -> e.slot() < view.currentPhase() && !conflictHit(view, e.slot(), e.val()),
                                UNCHANGED,
                                (view, e) -> List.of()),
                             on("T-21a",
                                MEMBER_STATES,
                                ApplySuccess.class,
                                (view, e) -> isReconfig(e)
                                             && selfInVoters(view)
                                             && !selfInNewRoster(view, e),
                                to(STOPPED),
                                (view, e) -> List.of(markSlotDecided(e.slot(), e.val()),
                                                     installDecidedRoster(e.reconfig()),
                                                     setCurrentPhase(e.slot() + 1),
                                                     completeSlotPromises(e.slot()),
                                                     failPendingSubmits(Rejection.VOTER_REMOVED),
                                                     CANCEL_ALL_TIMERS)),
                             on("T-21b",
                                Set.of(CATCHING_UP),
                                ApplySuccess.class,
                                (view, e) -> isReconfig(e)
                                             && selfInNewRoster(view, e)
                                             && view.quorumActive(),
                                to(VOTER),
                                (view, e) -> List.of(markSlotDecided(e.slot(), e.val()),
                                                     installDecidedRoster(e.reconfig()),
                                                     setCurrentPhase(e.slot() + 1),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     DRAIN_DEFERRED_BALLOTS,
                                                     TRIM_PHASE_DATA,
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     ARM_HEARTBEAT,
                                                     APPLY_SLOT_STALL_POLICY)),
                             on("T-21c",
                                Set.of(CATCHING_UP),
                                ApplySuccess.class,
                                (view, e) -> isReconfig(e)
                                             && selfInNewRoster(view, e)
                                             && !view.quorumActive(),
                                to(PAUSED),
                                (view, e) -> List.of(markSlotDecided(e.slot(), e.val()),
                                                     installDecidedRoster(e.reconfig()),
                                                     setCurrentPhase(e.slot() + 1),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     DRAIN_DEFERRED_BALLOTS,
                                                     TRIM_PHASE_DATA,
                                                     CANCEL_SYNC_RETRY_TIMEOUT,
                                                     ARM_HEARTBEAT)),
                             on("T-21d",
                                Set.of(CATCHING_UP),
                                ApplySuccess.class,
                                (view, e) -> !isReconfig(e) || (isReconfig(e)
                                                                && !selfInVoters(view)
                                                                && !selfInNewRoster(view, e)),
                                to(CATCHING_UP),
                                (view, e) -> List.of(markSlotDecided(e.slot(), e.val()),
                                                     installDecidedRoster(e.reconfig()),
                                                     DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
                                                     setCurrentPhase(e.slot() + 1),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     TRIM_PHASE_DATA)),
                             on("T-21e",
                                Set.of(VOTER),
                                ApplySuccess.class,
                                (view, e) -> !isReconfig(e) || !selfInVoters(view) || selfInNewRoster(view, e),
                                to(VOTER),
                                (view, e) -> List.of(markSlotDecided(e.slot(), e.val()),
                                                     installDecidedRoster(e.reconfig()),
                                                     DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
                                                     setCurrentPhase(e.slot() + 1),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     TRIM_PHASE_DATA,
                                                     completeSlotPromises(e.slot()),
                                                     APPLY_SLOT_STALL_POLICY)),
                             on("T-21f",
                                Set.of(PAUSED),
                                ApplySuccess.class,
                                (view, e) -> !isReconfig(e) || !selfInVoters(view) || selfInNewRoster(view, e),
                                to(PAUSED),
                                (view, e) -> List.of(markSlotDecided(e.slot(), e.val()),
                                                     installDecidedRoster(e.reconfig()),
                                                     DRAIN_DEFERRED_BALLOTS_ON_EPOCH_ADVANCE,
                                                     setCurrentPhase(e.slot() + 1),
                                                     CLEAR_REPAIR_REQUESTS,
                                                     TRIM_PHASE_DATA)),
                             on("T-22",
                                MEMBER_STATES,
                                ApplyThrowable.class,
                                (view, e) -> true,
                                to(STOPPED),
                                (view, e) -> List.of(rollbackBatchOverlay(e.slot()),
                                                     CANCEL_ALL_TIMERS,
                                                     failPendingSubmits(Rejection.ENGINE_HALTED),
                                                     logApplyFailure(e.slot(), e.cause()),
                                                     INVOKE_FATAL_HALT)),
                             on("T-23a",
                                MEMBER_STATES,
                                SyncMetaReq.class,
                                (view, req) -> selfInVoters(view) && req.epoch() <= view.votersEpoch(),
                                UNCHANGED,
                                (view, req) -> List.of(replySyncMetaResp(req.sender(), req.roundId()))),
                             on("T-23b",
                                MEMBER_STATES,
                                SyncMetaReq.class,
                                (view, req) -> !selfInVoters(view) || req.epoch() > view.votersEpoch(),
                                UNCHANGED,
                                (view, req) -> List.of()),
                             on("T-24a",
                                Set.of(VOTER),
                                ReconfigurationRequest.class,
                                (view, cmd) -> validReconfigRequest(view, cmd),
                                to(VOTER),
                                (view, cmd) -> List.of(enqueueReconfiguration(cmd))),
                             on("T-24b",
                                Set.of(VOTER),
                                ReconfigurationRequest.class,
                                (view, cmd) -> !validReconfigRequest(view, cmd),
                                to(VOTER),
                                (view, cmd) -> List.of()),
                             on("T-25a",
                                Set.of(VOTER),
                                FarFutureOrGapTimeout.class,
                                (view, e) -> farAhead(view) || decisionGapExpired(view),
                                to(CATCHING_UP),
                                (view, e) -> List.of(DISARM_SLOT_STALL_TIMER,
                                                     setSyncRoundId(view.syncRoundId() + 1),
                                                     setInFlight(true),
                                                     broadcastSyncMetaReq(view.syncRoundId() + 1),
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-25b",
                                Set.of(VOTER),
                                FarFutureOrGapTimeout.class,
                                (view, e) -> !(farAhead(view) || decisionGapExpired(view)),
                                to(VOTER),
                                (view, e) -> List.of()),
                             on("T-26a",
                                Set.of(VOTER),
                                ClusterQuorumLost.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()),
                                to(PAUSED),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()),
                                                     setQuorumActive(false),
                                                     DISARM_SLOT_STALL_TIMER)),
                             on("T-26b",
                                Set.of(VOTER),
                                ClusterQuorumLost.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(VOTER),
                                (view, e) -> List.of()),
                             on("T-27a",
                                Set.of(VOTER),
                                ClusterQuorumActive.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()),
                                to(VOTER),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()))),
                             on("T-27b",
                                Set.of(VOTER),
                                ClusterQuorumActive.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(VOTER),
                                (view, e) -> List.of()),
                             ignore("T-27c",
                                    Set.of(VOTER),
                                    to(VOTER),
                                    List.of(GenesisConfigCommitted.class,
                                            FormedPeerDiscovered.class,
                                            SyncMetaResp.class,
                                            SnapshotInstallComplete.class,
                                            SyncRetryTimeout.class)),
                             on("T-28a",
                                Set.of(VOTER),
                                SlotResendTick.class,
                                (view, e) -> hasStallRebroadcastData(view),
                                to(VOTER),
                                (view, e) -> List.of(CLEAR_REPAIR_REQUESTS,
                                                     RESEND_CURRENT_SLOT,
                                                     BROADCAST_LOCAL_ROUND_REQUEST)),
                             on("T-28b",
                                Set.of(VOTER),
                                SlotResendTick.class,
                                (view, e) -> !hasStallRebroadcastData(view),
                                to(VOTER),
                                (view, e) -> List.of(CLEAR_REPAIR_REQUESTS, BROADCAST_ROUND_PROBE)),
                             on("T-28c",
                                PAUSED_OR_CATCHING_UP,
                                SlotResendTick.class,
                                (view, e) -> true,
                                UNCHANGED,
                                (view, e) -> List.of(CLEAR_REPAIR_REQUESTS, BROADCAST_ROUND_PROBE)),
                             on("T-29a",
                                MEMBER_STATES,
                                RoundRequest.class,
                                (view, req) -> req.slot() < view.currentPhase() && isTrustedPeer(view, req.sender()),
                                UNCHANGED,
                                (view, req) -> List.of(replayPastDecisions(req.sender(), req.slot()))),
                             on("T-29d",
                                MEMBER_STATES,
                                RoundRequest.class,
                                (view, req) -> req.slot() < view.currentPhase() && !isTrustedPeer(view, req.sender()),
                                UNCHANGED,
                                (view, req) -> List.of()),
                             on("T-29b",
                                MEMBER_STATES,
                                RoundRequest.class,
                                (view, req) -> req.slot() >= view.currentPhase()
                                               && req.epoch() == view.votersEpoch()
                                               && view.inVoters(req.sender()),
                                UNCHANGED,
                                (view, req) -> List.of(replayRound(req))),
                             on("T-29c",
                                MEMBER_STATES,
                                RoundRequest.class,
                                (view, req) -> req.slot() >= view.currentPhase() && (!(req.epoch() == view.votersEpoch()) || !view.inVoters(req.sender())),
                                UNCHANGED,
                                (view, req) -> List.of()),
    // ---- PAUSED ----
                             on("T-31",
                                Set.of(PAUSED),
                                Decision.class,
                                (view, e) -> e.slot() == view.currentPhase(),
                                to(PAUSED),
                                (view, e) -> List.of(applySlot(e.slot(), e.val()))),
                             on("T-32",
                                Set.of(PAUSED),
                                Decision.class,
                                (view, e) -> e.slot() > view.currentPhase(),
                                to(PAUSED),
                                (view, e) -> List.of(observeClusterPhase(e.slot()),
                                                     bufferDecision(e.slot(), e.val()))),
                             on("T-33",
                                Set.of(PAUSED),
                                ClusterQuorumActive.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()) && !farAhead(view),
                                to(VOTER),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()),
                                                     setQuorumActive(true),
                                                     REPLAY_BUFFERED_DECISIONS,
                                                     ADVANCE_RETAINED_PHASE_DATA,
                                                     APPLY_SLOT_STALL_POLICY)),
                             on("T-34",
                                Set.of(PAUSED),
                                ClusterQuorumActive.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()) && farAhead(view),
                                to(CATCHING_UP),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()),
                                                     setQuorumActive(true),
                                                     setSyncRoundId(view.syncRoundId() + 1),
                                                     setInFlight(true),
                                                     broadcastSyncMetaReq(view.syncRoundId() + 1),
                                                     ARM_SYNC_RETRY_TIMEOUT)),
                             on("T-34b",
                                Set.of(PAUSED),
                                ClusterQuorumActive.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(PAUSED),
                                (view, e) -> List.of()),
                             on("T-35a",
                                Set.of(PAUSED),
                                ClusterQuorumLost.class,
                                (view, e) -> freshQuorumSeq(view, e.qseq()),
                                to(PAUSED),
                                (view, e) -> List.of(setLastQuorumSeq(e.qseq()))),
                             on("T-35b",
                                Set.of(PAUSED),
                                ClusterQuorumLost.class,
                                (view, e) -> !freshQuorumSeq(view, e.qseq()),
                                to(PAUSED),
                                (view, e) -> List.of()),
                             on("T-35c",
                                Set.of(PAUSED),
                                SubmitBatch.class,
                                (view, e) -> true,
                                to(PAUSED),
                                (view, e) -> List.of(rejectSubmit(Rejection.QUORUM_PAUSED))),
                             ignore("T-35d",
                                    Set.of(PAUSED),
                                    to(PAUSED),
                                    List.of(GenesisConfigCommitted.class,
                                            FormedPeerDiscovered.class,
                                            SyncMetaResp.class,
                                            SnapshotInstallComplete.class,
                                            ReconfigurationRequest.class,
                                            SyncRetryTimeout.class,
                                            NewBatch.class,
                                            FarFutureOrGapTimeout.class)),
    // ---- Stop, and STOPPED ----
                             on("T-38",
                                LIVE,
                                StopRequested.class,
                                (view, e) -> true,
                                to(STOPPED),
                                (view, e) -> List.of(CANCEL_ALL_TIMERS,
                                                     failPendingSubmits(Rejection.ENGINE_STOPPED),
                                                     failPendingReconfigurations(Rejection.ENGINE_STOPPED),
                                                     CLOSE_SNAPSHOT_WORKER)),
                             on("T-39a",
                                Set.of(STOPPED),
                                SubmitBatch.class,
                                (view, e) -> true,
                                to(STOPPED),
                                (view, e) -> List.of(rejectSubmit(Rejection.ENGINE_STOPPED))),
                             ignore("T-39b",
                                    Set.of(STOPPED),
                                    to(STOPPED),
                                    EngineEvent.ALPHABET.stream().filter(type -> type != SubmitBatch.class).toList()));

    /// Dispatch `event` in `view` over `rows`: the transition of the single matching row, or a [TableError] when no
    /// row or more than one matches. [EngineFsm#step] runs it over [#ROWS]; tests run it over a row list they build.
    static Result<Transition> step(List<Row> rows, GuardView view, EngineEvent event) {
        return single(view, event, matchingRows(rows, view, event)).map(row -> row.fire(view, event));
    }

    /// Every row of `rows` whose state, event and guard match.
    static List<Row> matchingRows(List<Row> rows, GuardView view, EngineEvent event) {
        return rows.stream()
                   .filter(row -> row.matches(view, event))
                   .toList();
    }

    private static Result<Row> single(GuardView view, EngineEvent event, List<Row> rows) {
        return switch (rows.size()) {
            case 0 -> TableError.NoMatchingRow.FACTORY.apply(view.state(),
                                                             event.getClass().getSimpleName()).result();
            case 1 -> success(rows.getFirst());
            default -> TableError.AmbiguousRows.FACTORY.apply(view.state() + "/" + event.getClass().getSimpleName(),
                                                              rows.stream().map(Row::id).toList()).result();
        };
    }

    /// A row over one event type: its guard and effects read the event at its own type.
    private static <E extends EngineEvent> Row on(String id,
                                                  Set<EngineState> states,
                                                  Class<E> type,
                                                  BiPredicate<GuardView, E> guard,
                                                  Option<EngineState> next,
                                                  BiFunction<GuardView, E, List<EngineEffect>> effects) {
        return Row.row(id,
                       states,
                       Set.of(type),
                       (view, event) -> guard.test(view, type.cast(event)),
                       next,
                       (view, event) -> effects.apply(view, type.cast(event)));
    }

    /// An "Ignore event" row: guard `TRUE`, no effects.
    private static Row ignore(String id,
                              Set<EngineState> states,
                              Option<EngineState> next,
                              List<Class<? extends EngineEvent>> events) {
        return Row.row(id, states, Set.copyOf(events), (view, event) -> true, next, (view, event) -> List.of());
    }

    private static Option<EngineState> to(EngineState state) {
        return some(state);
    }

    record unused() implements EngineTable {}
}
