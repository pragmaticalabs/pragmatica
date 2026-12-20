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
package org.pragmatica.consensus.rabia;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaPersistence.SavedState;
import org.pragmatica.consensus.rabia.engine.EngineIncarnationId;
import org.pragmatica.consensus.rabia.engine.Roster;
import org.pragmatica.consensus.rabia.engine.VoterId;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// Message types for the Rabia consensus protocol.
@Codec
public sealed interface RabiaProtocolMessage extends ProtocolMessage {
    @Override
    default StreamType streamType() {
        return StreamType.CONSENSUS;
    }

    /// Synchronous protocol messages (part of the consensus rounds).
    sealed interface Synchronous extends RabiaProtocolMessage {
        /// One immutable proposal for a log slot in a fixed voter epoch. `epoch` is the sender's voter
        /// epoch for this slot; a carried `reconfiguration` names its own base epoch (Rabia §4).
        record Propose<C extends Command>(NodeId sender,
                                          long epoch,
                                          Phase phase,
                                          Batch<C> value,
                                          Option<ReconfigurationCommand> reconfiguration) implements Synchronous {
            public Propose(NodeId sender, Phase phase, Batch<C> value) {
                this(sender, 0, phase, value, Option.none());
            }

            public Propose(NodeId sender, long epoch, Phase phase, Batch<C> value) {
                this(sender, epoch, phase, value, Option.none());
            }
        }

        record VoteRound1(NodeId sender, long epoch, Phase phase, long round, StateValue stateValue) implements Synchronous {
            public VoteRound1(NodeId sender, Phase phase, StateValue stateValue) {
                this(sender, 0, phase, 0, stateValue);
            }

            public VoteRound1(NodeId sender, Phase phase, long round, StateValue stateValue) {
                this(sender, 0, phase, round, stateValue);
            }
        }

        record VoteRound2(NodeId sender, long epoch, Phase phase, long round, StateValue stateValue) implements Synchronous {
            public VoteRound2(NodeId sender, Phase phase, StateValue stateValue) {
                this(sender, 0, phase, 0, stateValue);
            }

            public VoteRound2(NodeId sender, Phase phase, long round, StateValue stateValue) {
                this(sender, 0, phase, round, stateValue);
            }
        }

        record Decision<C extends Command>(NodeId sender,
                                           long epoch,
                                           Phase phase,
                                           StateValue stateValue,
                                           Batch<C> value,
                                           Option<ReconfigurationCommand> reconfiguration) implements Synchronous {
            public Decision(NodeId sender, Phase phase, StateValue stateValue, Batch<C> value) {
                this(sender, 0, phase, stateValue, value, Option.none());
            }

            public Decision(NodeId sender, long epoch, Phase phase, StateValue stateValue, Batch<C> value) {
                this(sender, epoch, phase, stateValue, value, Option.none());
            }
        }

        /// State synchronization response. Travels on the dedicated SYNC lane (not CONSENSUS) so
        /// it is not head-of-line-blocked by consensus round traffic during a joiner's catch-up.
        /// `responder` says whether `state` came from a live engine or a stopped/syncing one (#667);
        /// the adoption rule in `RabiaEngine` weighs the two differently.
        record SyncResponse<C extends Command>(NodeId sender, SavedState<C> state, ResponderState responder) implements Synchronous {
            @Override
            public StreamType streamType() {
                return StreamType.SYNC;
            }
        }
    }

    /// Asynchronous protocol messages (outside consensus rounds).
    sealed interface Asynchronous extends RabiaProtocolMessage {
        /// Requests retained ballots for one binary round of an unfinished slot.
        record RoundRequest(NodeId sender, long epoch, Phase phase, long round) implements Asynchronous {
            public RoundRequest(NodeId sender, Phase phase, long round) {
                this(sender, 0, phase, round);
            }
        }

        /// Asks the other voters to carry `target` as a Rabia §4 command computed from voter epoch `epoch`.
        record ReconfigurationRequest(NodeId sender, long epoch, ClusterConfig target) implements Asynchronous {}

        /// Genesis view agreement (#1526). A core whose genesis is pending announces its `view` in its
        /// `round`; a core whose electorate is already formed answers with the configuration that governs
        /// it in `formed`.
        record GenesisAnnouncement(NodeId sender,
                                   long round,
                                   Option<ClusterConfig> view,
                                   Option<VoterConfiguration> formed) implements Asynchronous {}

        /// State synchronization request. Travels on the dedicated SYNC lane (not CONSENSUS) so a
        /// far-behind joiner's SyncRequest retries do not flood the consensus round traffic.
        /// Explicit refusal: this responder cannot encode a bounded full-state reply.
        record SyncRejected(NodeId sender, long epoch) implements Asynchronous {}

        record SyncRequest(NodeId sender) implements Asynchronous {
            @Override
            public StreamType streamType() {
                return StreamType.SYNC;
            }
        }

        /// Distribute a new batch to all nodes.
        /// #2011: NOT offline-buffered. The transport's offline buffer re-delivers a frame on reattach until its expiry (30 s by default),
        /// so a NewBatch could arrive long after its slot decided -- far outside any bounded committed-batch window --
        /// and re-queue a committed batch. A NewBatch is an optimisation: a missed one is repaired by the proposals that
        /// carry the batch ([RabiaEngine] learnProposedBatch), so dropping it for an offline peer costs nothing.
        record NewBatch<C extends Command>(NodeId sender, Batch<C> batch) implements Asynchronous, org.pragmatica.consensus.net.NoOfflineBuffering {}

        /// #2045: answers a proposal whose batch carries correlation ids this voter's committed-batch ledger already holds.
        /// A voter that skipped the committing slot (a snapshot restore) cannot know the batch was committed, keeps
        /// proposing it, and the voters that know refuse to learn it; without this answer the two never agree on a value
        /// again. The proposer records the ids and drops them from its queue. Not offline-buffered: a lost answer is
        /// re-sent on the next proposal of the same batch.
        record BatchCommitted(NodeId sender, Batch.Id batchId, List<CorrelationId> correlationIds) implements Asynchronous, org.pragmatica.consensus.net.NoOfflineBuffering {}

        /// Rabia W1 RG (R-I13): a voter's beat, independent of FSM state. `sender` with `senderBootToken` is the voter id;
        /// the incarnation travels as its two halves. Records only until the engine wave routes it.
        record VoterHeartbeat(long incarnationMsb,
                              long incarnationLsb,
                              long epoch,
                              NodeId sender,
                              long senderBootToken,
                              long beat) implements Asynchronous {
            public static VoterHeartbeat voterHeartbeat(EngineIncarnationId incarnation,
                                                        long epoch,
                                                        VoterId voter,
                                                        long beat) {
                return new VoterHeartbeat(incarnation.msb(),
                                          incarnation.lsb(),
                                          epoch,
                                          voter.nodeId(),
                                          voter.bootToken(),
                                          beat);
            }

            public EngineIncarnationId incarnation() {
                return EngineIncarnationId.engineIncarnationId(incarnationMsb, incarnationLsb);
            }

            public Result<VoterId> voter() {
                return VoterId.voterId(sender, senderBootToken);
            }
        }

        /// Rabia W1 RG (T-03, T-23a, T-23b): the round-tagged metadata request. `requesterPhase` is the fourth argument of
        /// T-03 (`0` there). Records only until the engine wave routes it.
        record SyncMetaReq(long roundId,
                           long incarnationMsb,
                           long incarnationLsb,
                           long epoch,
                           long requesterPhase,
                           NodeId sender,
                           long senderBootToken) implements Asynchronous {
            public static SyncMetaReq syncMetaReq(long roundId,
                                                  EngineIncarnationId incarnation,
                                                  long epoch,
                                                  long requesterPhase,
                                                  VoterId requester) {
                return new SyncMetaReq(roundId,
                                       incarnation.msb(),
                                       incarnation.lsb(),
                                       epoch,
                                       requesterPhase,
                                       requester.nodeId(),
                                       requester.bootToken());
            }

            public EngineIncarnationId incarnation() {
                return EngineIncarnationId.engineIncarnationId(incarnationMsb, incarnationLsb);
            }

            public Result<VoterId> requester() {
                return VoterId.voterId(sender, senderBootToken);
            }
        }

        /// Rabia W1 RG (T-23a, R-I10d): the metadata answer. The responder's voter configuration travels as primitive columns:
        /// its incarnation halves, its epoch, and the roster as two parallel columns (seat nodeIds, seat boot tokens) in
        /// canonical seat order, rebuilt by [#roster()]. `snapshotDigest` is the SHA-256 of the snapshot up to `currentPhase`.
        record SyncMetaResp(long roundId,
                            long incarnationMsb,
                            long incarnationLsb,
                            NodeId sender,
                            long senderBootToken,
                            long configIncarnationMsb,
                            long configIncarnationLsb,
                            long configEpoch,
                            List<NodeId> rosterNodeIds,
                            List<Long> rosterBootTokens,
                            long currentPhase,
                            byte[] snapshotDigest) implements Asynchronous {
            public SyncMetaResp {
                snapshotDigest = snapshotDigest.clone();
            }

            public static SyncMetaResp syncMetaResp(long roundId,
                                                    EngineIncarnationId incarnation,
                                                    VoterId responder,
                                                    EngineIncarnationId configIncarnation,
                                                    long configEpoch,
                                                    Roster roster,
                                                    long currentPhase,
                                                    byte[] snapshotDigest) {
                return new SyncMetaResp(roundId,
                                        incarnation.msb(),
                                        incarnation.lsb(),
                                        responder.nodeId(),
                                        responder.bootToken(),
                                        configIncarnation.msb(),
                                        configIncarnation.lsb(),
                                        configEpoch,
                                        seatNodeIds(roster),
                                        seatBootTokens(roster),
                                        currentPhase,
                                        snapshotDigest);
            }

            @Override
            public byte[] snapshotDigest() {
                return snapshotDigest.clone();
            }

            public EngineIncarnationId incarnation() {
                return EngineIncarnationId.engineIncarnationId(incarnationMsb, incarnationLsb);
            }

            public Result<VoterId> responder() {
                return VoterId.voterId(sender, senderBootToken);
            }

            public EngineIncarnationId configIncarnation() {
                return EngineIncarnationId.engineIncarnationId(configIncarnationMsb, configIncarnationLsb);
            }

            public Result<Roster> roster() {
                return rebuildRoster(rosterNodeIds, rosterBootTokens);
            }

            @Override
            public boolean equals(Object other) {
                return other instanceof SyncMetaResp that
                       && roundId == that.roundId
                       && incarnationMsb == that.incarnationMsb
                       && incarnationLsb == that.incarnationLsb
                       && sender.equals(that.sender)
                       && senderBootToken == that.senderBootToken
                       && configIncarnationMsb == that.configIncarnationMsb
                       && configIncarnationLsb == that.configIncarnationLsb
                       && configEpoch == that.configEpoch
                       && rosterNodeIds.equals(that.rosterNodeIds)
                       && rosterBootTokens.equals(that.rosterBootTokens)
                       && currentPhase == that.currentPhase
                       && Arrays.equals(snapshotDigest, that.snapshotDigest);
            }

            @Override
            public int hashCode() {
                return 31 * Objects.hash(roundId,
                                         incarnationMsb,
                                         incarnationLsb,
                                         sender,
                                         senderBootToken,
                                         configIncarnationMsb,
                                         configIncarnationLsb,
                                         configEpoch,
                                         rosterNodeIds,
                                         rosterBootTokens,
                                         currentPhase) + Arrays.hashCode(snapshotDigest);
            }

            @Override
            public String toString() {
                return "SyncMetaResp[roundId=" + roundId
                     + ", sender=" + sender
                     + ", configEpoch=" + configEpoch
                     + ", seats=" + rosterNodeIds.size()
                     + ", currentPhase=" + currentPhase
                     + "]";
            }
        }

        /// Rabia W1 RG: the single-frame snapshot request to one donor, in sync round `roundId`. Wave 1 marked deviation:
        /// one frame, not the chunked pair of R-I10b/RCD-01 (Wave 2). Records only until the engine wave routes it.
        record SnapshotReq(long roundId,
                           long incarnationMsb,
                           long incarnationLsb,
                           NodeId sender,
                           long senderBootToken) implements Asynchronous {
            public static SnapshotReq snapshotReq(long roundId, EngineIncarnationId incarnation, VoterId requester) {
                return new SnapshotReq(roundId,
                                       incarnation.msb(),
                                       incarnation.lsb(),
                                       requester.nodeId(),
                                       requester.bootToken());
            }

            public EngineIncarnationId incarnation() {
                return EngineIncarnationId.engineIncarnationId(incarnationMsb, incarnationLsb);
            }

            public Result<VoterId> requester() {
                return VoterId.voterId(sender, senderBootToken);
            }
        }

        /// Rabia W1 RG (T-09a..T-09c, T-10): the single-frame snapshot answer: the encoded snapshot up to `snapshotPhase`,
        /// its SHA-256 digest, and the configuration it was taken under, as the same primitive columns as [SyncMetaResp].
        /// Wave 1 marked deviation: one frame, not the chunked pair (Wave 2).
        record SnapshotResp(long roundId,
                            NodeId sender,
                            long senderBootToken,
                            long snapshotPhase,
                            long configIncarnationMsb,
                            long configIncarnationLsb,
                            long configEpoch,
                            List<NodeId> rosterNodeIds,
                            List<Long> rosterBootTokens,
                            byte[] snapshotDigest,
                            byte[] snapshot) implements Asynchronous {
            public SnapshotResp {
                snapshotDigest = snapshotDigest.clone();
                snapshot = snapshot.clone();
            }

            public static SnapshotResp snapshotResp(long roundId,
                                                    VoterId donor,
                                                    long snapshotPhase,
                                                    EngineIncarnationId configIncarnation,
                                                    long configEpoch,
                                                    Roster roster,
                                                    byte[] snapshotDigest,
                                                    byte[] snapshot) {
                return new SnapshotResp(roundId,
                                        donor.nodeId(),
                                        donor.bootToken(),
                                        snapshotPhase,
                                        configIncarnation.msb(),
                                        configIncarnation.lsb(),
                                        configEpoch,
                                        seatNodeIds(roster),
                                        seatBootTokens(roster),
                                        snapshotDigest,
                                        snapshot);
            }

            @Override
            public byte[] snapshotDigest() {
                return snapshotDigest.clone();
            }

            @Override
            public byte[] snapshot() {
                return snapshot.clone();
            }

            public Result<VoterId> donor() {
                return VoterId.voterId(sender, senderBootToken);
            }

            public EngineIncarnationId configIncarnation() {
                return EngineIncarnationId.engineIncarnationId(configIncarnationMsb, configIncarnationLsb);
            }

            public Result<Roster> roster() {
                return rebuildRoster(rosterNodeIds, rosterBootTokens);
            }

            @Override
            public boolean equals(Object other) {
                return other instanceof SnapshotResp that
                       && roundId == that.roundId
                       && sender.equals(that.sender)
                       && senderBootToken == that.senderBootToken
                       && snapshotPhase == that.snapshotPhase
                       && configIncarnationMsb == that.configIncarnationMsb
                       && configIncarnationLsb == that.configIncarnationLsb
                       && configEpoch == that.configEpoch
                       && rosterNodeIds.equals(that.rosterNodeIds)
                       && rosterBootTokens.equals(that.rosterBootTokens)
                       && Arrays.equals(snapshotDigest, that.snapshotDigest)
                       && Arrays.equals(snapshot, that.snapshot);
            }

            @Override
            public int hashCode() {
                return 31 * (31 * Objects.hash(roundId,
                                               sender,
                                               senderBootToken,
                                               snapshotPhase,
                                               configIncarnationMsb,
                                               configIncarnationLsb,
                                               configEpoch,
                                               rosterNodeIds,
                                               rosterBootTokens) + Arrays.hashCode(snapshotDigest)) + Arrays.hashCode(snapshot);
            }

            @Override
            public String toString() {
                return "SnapshotResp[roundId=" + roundId
                     + ", sender=" + sender
                     + ", snapshotPhase=" + snapshotPhase
                     + ", configEpoch=" + configEpoch
                     + ", seats=" + rosterNodeIds.size()
                     + ", bytes=" + snapshot.length
                     + "]";
            }
        }

        /// The roster's seat nodeIds, in canonical seat order (one column of the RG roster encoding).
        private static List<NodeId> seatNodeIds(Roster roster) {
            return roster.seats()
                         .stream()
                         .map(VoterId::nodeId)
                         .toList();
        }

        /// The roster's seat boot tokens, in the same order as [#seatNodeIds(Roster)].
        private static List<Long> seatBootTokens(Roster roster) {
            return roster.seats()
                         .stream()
                         .map(VoterId::bootToken)
                         .toList();
        }

        /// Rebuilds a roster from its two columns through `VoterId.voterId` and `Roster.roster`; columns of different
        /// lengths fail instead of truncating.
        private static Result<Roster> rebuildRoster(List<NodeId> nodeIds, List<Long> bootTokens) {
            return Verify.ensure(bootTokens.size(),
                                 Verify.Is::equalTo,
                                 nodeIds.size(),
                                 ROSTER_COLUMNS_MISMATCH)
                         .flatMap(_ -> seats(nodeIds, bootTokens))
                         .flatMap(Roster::roster);
        }

        private static Result<List<VoterId>> seats(List<NodeId> nodeIds, List<Long> bootTokens) {
            return Result.allOf(IntStream.range(0,
                                                nodeIds.size())
                                         .mapToObj(index -> VoterId.voterId(nodeIds.get(index),
                                                                            bootTokens.get(index))));
        }

        /// The roster columns of a decoded RG message differ in length.
        Cause ROSTER_COLUMNS_MISMATCH = Causes.cause("Roster columns differ in length");
    }
}
