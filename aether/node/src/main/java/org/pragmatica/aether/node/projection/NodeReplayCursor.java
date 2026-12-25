// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.projection;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.pragmatica.aether.node.projection.PartitionBounds.Bounds;
import org.pragmatica.aether.node.stream.CommittedCursorRead;
import org.pragmatica.aether.node.stream.ConsumerAssignmentWriter.CommittedAssignments;
import org.pragmatica.aether.resource.projection.Projection.ReplayCursor;
import org.pragmatica.aether.resource.projection.ProjectionStore.PartitionRange;
import org.pragmatica.aether.resource.projection.ProjectionStore.ReplayRange;
import org.pragmatica.aether.resource.projection.ProjectionStore.RewindToken;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.EpochMintError;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.DecidedWrite.Decision;
import org.pragmatica.cluster.state.kvstore.EnsureWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The node's [ReplayCursor] for one attached projection (#1333): the seam `Projection.rebuild` drives.
///
/// **capture** — one [PartitionRange] per partition of the topic stream, `earliestRetained` through
/// `visibleHead`, from [PartitionBounds]; a partition with nothing visible is left out (LIVE from the
/// start). Moves nothing; a refused bound refuses the whole capture before the store is touched.
///
/// **mintRewindToken** — from COMMITTED state: strictly newer than every checkpoint epoch the group holds.
///
/// **rewind** — for every captured partition, PUT the group's `StreamCursorCheckpointKey` to the REWIND
/// RECORD `(fromOffset, token = the committed assignee's, epoch = token, rewind = true)`. The value is
/// `EpochBearing` and MINTS its epoch, so the applier refuses it unless strictly newer than the committed
/// record, and refuses every later checkpoint stamped with an older epoch — the zombie fence. The key is
/// also `AssignmentGuarded` (#1271): the record carries the token of the partition's COMMITTED assignment,
/// read here at put time — no committed assignment refuses the rewind before anything is put, and an
/// assignment that moves between the read and the apply is refused by the applier's guard. The group id is
/// resolved NOW (an inferred subscriber that turned out ambiguous refuses the rewind rather than rewinding
/// a guess). Then the rewind fails unless the record put was ACCEPTED: a refused mint (another rebuild of
/// the group committed first, or a moved assignment) would otherwise leave the store REBUILDING with nothing
/// saying why. Acceptance is witnessed, not inferred from a later read ([CommitWitness]): the record's own
/// apply restarts the consumer, whose first checkpoint at the same epoch can commit before any read-back, so a
/// read-back alone reported a committed rewind as refused. The read-back is the node's authoritative committed-cursor read
/// (#3285): on a worker, whose replica holds no checkpoint and gets no put notification for one, the notification is never
/// seen and a local read would find nothing, so a rewind the core committed would be reported as not committed. An
/// unreadable read fails the rewind with its own cause, never as "not committed". The consumer restart is level-triggered from the
/// committed epoch (`StreamConsumerManager`), so the rewind is complete when the records are committed;
/// the rewound consumer resumes at `fromOffset` under the token.
///
/// #4334: a rewind refused as older than a newer write of one of its cursors changed nothing. The cursors are read again and the
/// same records are submitted again, at most [DecidedWrite#MAX_SUBMISSIONS] times, unless a cursor already holds another record at
/// or past the rewind's epoch. A rewind that gives up leaves the read model cleared; `rebuild` may be run again and mints past it.
public record NodeReplayCursor(String topicStream,
                               Supplier<Result<String>> groupId,
                               Supplier<Option<Integer>> partitionCount,
                               PartitionBounds bounds,
                               Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> commandWriter,
                               CommittedCursorRead committedCursorRead,
                               CommittedAssignments committedAssignments,
                               LongSupplier clusterIncarnation,
                               CommitWitness witness) implements ReplayCursor {
    private static final Logger log = LoggerFactory.getLogger(NodeReplayCursor.class);

    sealed interface RewindError extends Cause {
        record StreamUnknown(String topicStream) implements RewindError {
            @Override
            public String message() {
                return "Topic stream " + topicStream
                     + " is not known to this node yet, so its partitions cannot be captured";
            }
        }

        /// #1271: the partition has no committed consumer assignment, so no write to its cursor can pass
        /// the applier's guard — the rewind is refused before anything is put.
        record NoCommittedAssignment(String topicStream, String groupId, int partition) implements RewindError {
            @Override
            public String message() {
                return "Rewind of group " + groupId
                     + " on " + topicStream
                     + "[" + partition
                     + "] refused: the partition has no committed consumer assignment, and the cluster cursor"
                     + " admits writes only from the committed assignee";
            }
        }

        record RewindNotCommitted(String topicStream,
                                  String groupId,
                                  int partition,
                                  RewindToken token,
                                  Option<RewindEpoch> committed) implements RewindError {
            @Override
            public String message() {
                return "Rewind of group " + groupId
                     + " on " + topicStream
                     + "[" + partition
                     + "] to token " + token
                     + " was not committed: the cluster cursor carries epoch " + committed.map(RewindEpoch::toString)
                                                                                          .or("<absent>")
                     + ". The applier refuses a rewind record unless its epoch is strictly newer than the committed"
                     + " one and its assignment token is the committed assignee's: another rebuild of this group"
                     + " committed first, the assignment moved, or the put did not apply. The read model is already"
                     + " cleared: run the rebuild again on this node, it mints past the committed epoch";
            }
        }

        /// #4334: every submission of the rewind was refused as older than a newer write of one of its cursors.
        @SuppressWarnings("JBCT-CAUSE-04")
        record RewindNotSettled(String topicStream, String groupId, Cause origin, String message) implements RewindError, Cause.Wrapped {
            static final Fn3<RewindNotSettled, String, String, Cause> FACTORY = Causes.forThreeValues("Rewind of group %2$s on %1$s was not committed: newer writes of its cluster cursor won every attempt."
                                                                                                     + " The read model is already cleared: run the rebuild again on this node",
                                                                                                      RewindNotSettled::new);

            static RewindNotSettled rewindNotSettled(String topicStream, String groupId, Cause origin) {
                return FACTORY.apply(topicStream, groupId, origin);
            }
        }
    }

    @Override
    public Promise<ReplayRange> capture() {
        return partitionCount.get()
                             .map(this::captureAll)
                             .or(() -> new RewindError.StreamUnknown(topicStream).promise());
    }

    private Promise<ReplayRange> captureAll(int count) {
        var captures = IntStream.range(0, count)
                                .mapToObj(partition -> bounds.bounds(topicStream, partition)
                                                             .map(range -> Map.entry(partition, range)))
                                .toList();

        return Promise.allOf(captures)
                      .flatMap(results -> Result.allOf(results).async())
                      .map(NodeReplayCursor::toRange);
    }

    private static ReplayRange toRange(List<Map.Entry<Integer, Option<Bounds>>> captured) {
        var partitions = new HashMap<Integer, PartitionRange>();

        captured.forEach(entry -> entry.getValue()
                                       .onPresent(range -> partitions.put(entry.getKey(),
                                                                          new PartitionRange(range.earliestRetained(),
                                                                                             range.visibleHead()))));

        return new ReplayRange(Map.copyOf(partitions));
    }

    /// The token is minted from COMMITTED state (#1333 review): the group's checkpoint on every partition is
    /// read, and the token is strictly newer than the newest epoch found — `(max(generation, committed
    /// generation), committed rewind + 1)`. A process-local counter (the store's generation restarts at 0 on
    /// a fresh store) would re-mint an epoch the cluster already holds; the applier accepts an equal-epoch
    /// checkpoint, so the running consumer's next checkpoint would drive the EMPTY rebuilt model LIVE.
    /// Partitions are those the stream declares, not only the captured ones — an empty partition's
    /// committed epoch still bounds the mint.
    ///
    /// #1529: the token carries the cluster incarnation and ranks by it first. The committed checkpoints
    /// may come back from a backup of an earlier incarnation after a cold restart, and the node-local
    /// cursor survives on disk; a rewind minted in the current incarnation starts its own sequence and
    /// outranks both, however high their generation and rewind.
    @Override
    public Promise<RewindToken> mintRewindToken(long generation) {
        return groupId.get()
                      .async()
                      .flatMap(group -> partitionCount.get()
                                                      .map(count -> mint(group, count, generation))
                                                      .or(() -> new RewindError.StreamUnknown(topicStream).promise()));
    }

    /// #2654: while the life's incarnation is not committed (`ClusterIncarnation.NONE`) the mint is refused with
    /// [EpochMintError.General#INCARNATION_NOT_COMMITTED], so a new life's rewind is never stamped with the restored
    /// life's incarnation. The facade probes this mint before it resets the store (`Projection.rebuild`), so the rebuild
    /// fails with that cause before the read model is cleared, and no rewind is recorded or run; a rebuild requested
    /// after the commit mints the new life's first rewind.
    ///
    /// #3285: the committed epochs are the authoritative read of every partition; a partition whose read fails fails the mint with
    /// that cause, so an unreadable checkpoint is never taken as "none committed" (which would mint an epoch the applier refuses
    /// silently).
    private Promise<RewindToken> mint(String group, int count, long generation) {
        return committedIncarnation().async()
                                   .flatMap(incarnation -> newestCommitted(group, count).map(newest -> nextToken(newest,
                                                                                                                 incarnation,
                                                                                                                 generation)));
    }

    private Promise<RewindEpoch> newestCommitted(String group, int count) {
        var reads = IntStream.range(0, count)
                             .mapToObj(partition -> read(group, partition).map(committed -> committed.map(StreamCursorCheckpointValue::rewindEpoch)))
                             .toList();

        return Promise.allOf(reads)
                      .flatMap(results -> Result.allOf(results).async())
                      .map(NodeReplayCursor::newest);
    }

    private static RewindEpoch newest(List<Option<RewindEpoch>> epochs) {
        return epochs.stream()
                     .flatMap(Option::stream)
                     .max(RewindEpoch::compareTo)
                     .orElse(RewindEpoch.NONE);
    }

    private Result<Long> committedIncarnation() {
        return Result.success(clusterIncarnation.getAsLong()).filter(EpochMintError.General.INCARNATION_NOT_COMMITTED,
                                                                     incarnation -> incarnation != Epoch.NO_INCARNATION);
    }

    /// Strictly newer than `newest`: past it in its own incarnation, or the first rewind of a newer one.
    static RewindToken nextToken(RewindEpoch newest, long currentIncarnation, long generation) {
        return newest.incarnation() >= currentIncarnation
               ? new RewindToken(newest.incarnation(),
                                 Math.max(generation, newest.generation()),
                                 newest.rewind() + 1)
               : new RewindToken(currentIncarnation, generation, 1L);
    }

    @Override
    public Promise<Unit> rewind(ReplayRange range, RewindToken token) {
        return groupId.get()
                      .async()
                      .flatMap(group -> rewindAll(group, range, token));
    }

    /// One REWIND RECORD per partition — `rewind = true`, so the applier refuses it unless its epoch is
    /// STRICTLY newer than the committed one — under the partition's committed assignment token. The
    /// record instances are kept so the read-back can compare the whole committed value, not just the
    /// epoch: a refused mint leaves the previous record in place. All records go in ONE apply.
    private Promise<Unit> rewindAll(String group, ReplayRange range, RewindToken token) {
        var epoch = epochOf(token);

        return Result.allOf(range.partitions()
                                 .entrySet()
                                 .stream()
                                 .map(entry -> rewindRecord(group,
                                                            entry.getKey(),
                                                            entry.getValue().fromOffset(),
                                                            epoch))
                                 .toList())
                     .async()
                     .flatMap(records -> put(group,
                                             toRecords(records),
                                             range,
                                             token,
                                             epoch));
    }

    private Result<Map.Entry<Integer, StreamCursorCheckpointValue>> rewindRecord(String group,
                                                                                 int partition,
                                                                                 long fromOffset,
                                                                                 RewindEpoch epoch) {
        return assignmentToken(group, partition).map(assignment -> Map.entry(partition,
                                                                             StreamCursorCheckpointValue.rewindRecord(fromOffset,
                                                                                                                      assignment,
                                                                                                                      epoch)));
    }

    private Result<AssignmentToken> assignmentToken(String group, int partition) {
        return committedAssignments.assignmentOf(topicStream, partition, group)
                                   .map(ConsumerAssignmentValue::token)
                                   .toResult(new RewindError.NoCommittedAssignment(topicStream, group, partition));
    }

    private static Map<Integer, StreamCursorCheckpointValue> toRecords(List<Map.Entry<Integer, StreamCursorCheckpointValue>> entries) {
        var records = new HashMap<Integer, StreamCursorCheckpointValue>();

        entries.forEach(entry -> records.put(entry.getKey(), entry.getValue()));

        return records;
    }

    private Promise<Unit> put(String group,
                              Map<Integer, StreamCursorCheckpointValue> records,
                              ReplayRange range,
                              RewindToken token,
                              RewindEpoch epoch) {
        var watches = watch(group, records);

        return submit(group,
                      List.copyOf(records.entrySet()),
                      token).flatMap(_ -> verifyCommitted(group, records, watches, token))
                     .onResultRun(() -> watches.values()
                                               .forEach(CommitWitness.Watch::close))
                     .onSuccess(_ -> log.info("Rewound group {} on {} to {} under epoch {}",
                                              group,
                                              topicStream,
                                              range.partitions(),
                                              epoch));
    }

    /// #4334: success says a submission of the records was applied, not that each record was accepted ([#verifyCommitted]). A repeat
    /// carries the same record instances, so the watches registered before the first submission witness any of them.
    private Promise<Unit> submit(String group,
                                 List<Map.Entry<Integer, StreamCursorCheckpointValue>> records,
                                 RewindToken token) {
        var write = rewindWrite(group, records);

        return DecidedWrite.<AetherKey, StreamCursorCheckpointValue, Unit> decidedWrite(commandWriter,
                                                                                        write.commands()
                                                                                             .stream()
                                                                                             .map(KVCommand::key)
                                                                                             .toList(),
                                                                                        StreamCursorCheckpointValue.class,
                                                                                        held -> afterRefusal(group,
                                                                                                             records,
                                                                                                             token,
                                                                                                             held,
                                                                                                             write))
                           .submit(write)
                           .mapError(cause -> notSettled(group, cause));
    }

    private Decision.Write<AetherKey, Unit> rewindWrite(String group,
                                                        List<Map.Entry<Integer, StreamCursorCheckpointValue>> records) {
        return new Decision.Write<>(records.stream()
                                           .map(entry -> (KVCommand<AetherKey>) new KVCommand.Put<AetherKey, AetherValue>(checkpointKey(group,
                                                                                                                                        entry.getKey()),
                                                                                                                          entry.getValue()))
                                           .toList(),
                                    _ -> Unit.unit());
    }

    /// `held` are the committed cursors in the order of `records`. One that another writer moved to this rewind's epoch or past it would
    /// refuse its record, so a repeat could rewind only the other partitions: nothing is submitted again.
    private Decision<AetherKey, Unit> afterRefusal(String group,
                                                   List<Map.Entry<Integer, StreamCursorCheckpointValue>> records,
                                                   RewindToken token,
                                                   List<Option<StreamCursorCheckpointValue>> held,
                                                   Decision.Write<AetherKey, Unit> write) {
        return Option.from(IntStream.range(0,
                                           records.size())
                                    .filter(index -> isOutrun(records.get(index).getValue(),
                                                              held.get(index)))
                                    .boxed()
                                    .findFirst())
                     .<Decision<AetherKey, Unit>> map(index -> new Decision.GiveUp<>(notCommitted(group,
                                                                                                  records.get(index)
                                                                                                         .getKey(),
                                                                                                  token,
                                                                                                  held.get(index))))
                     .or(write);
    }

    private static boolean isOutrun(StreamCursorCheckpointValue record, Option<StreamCursorCheckpointValue> held) {
        return held.filter(value -> !value.equals(record))
                   .filter(value -> !record.rewindEpoch()
                                           .isStrictlyAfter(value.rewindEpoch()))
                   .isPresent();
    }

    private Cause notSettled(String group, Cause cause) {
        return cause instanceof EnsureWrite.NotSettled
               ? RewindError.RewindNotSettled.rewindNotSettled(topicStream, group, cause)
               : cause;
    }

    /// Registered BEFORE the put, so the accepted-put notification dispatched inside the apply cannot be missed.
    private Map<Integer, CommitWitness.Watch> watch(String group, Map<Integer, StreamCursorCheckpointValue> records) {
        var watches = new HashMap<Integer, CommitWitness.Watch>();

        records.forEach((partition, record) -> watches.put(partition,
                                                           witness.watch(checkpointKey(group, partition), record)));

        return watches;
    }

    /// The put resolved, which says the command was APPLIED, not that it was ACCEPTED — a fenced refusal is
    /// silent. A record is committed when its accepted-put notification was witnessed, or, should that
    /// notification not have reached the witness, when the committed value still IS the record. The RECORD is
    /// what counts, never its epoch: an equal-epoch mint refused by the applier leaves the competitor's record,
    /// and the consumer that record restarts then checkpoints at the very same epoch.
    private Promise<Unit> verifyCommitted(String group,
                                          Map<Integer, StreamCursorCheckpointValue> records,
                                          Map<Integer, CommitWitness.Watch> watches,
                                          RewindToken token) {
        var refused = records.entrySet()
                             .stream()
                             .map(entry -> checkCommitted(group,
                                                          entry.getKey(),
                                                          entry.getValue(),
                                                          watches.get(entry.getKey()),
                                                          token))
                             .toList();

        return Promise.allOf(refused).flatMap(results -> Result.allOf(results)
                                                               .mapToUnit()
                                                               .async());
    }

    private Promise<Unit> checkCommitted(String group,
                                         int partition,
                                         StreamCursorCheckpointValue record,
                                         CommitWitness.Watch watch,
                                         RewindToken token) {
        return watch.seen()
               ? Promise.unitPromise()
               : read(group, partition).flatMap(committed -> committedOrRefused(group,
                                                                                partition,
                                                                                record,
                                                                                token,
                                                                                committed));
    }

    private Promise<Unit> committedOrRefused(String group,
                                             int partition,
                                             StreamCursorCheckpointValue record,
                                             RewindToken token,
                                             Option<StreamCursorCheckpointValue> committed) {
        return committed.filter(record::equals)
                        .isPresent()
               ? Promise.unitPromise()
               : notCommitted(group, partition, token, committed).promise();
    }

    private Cause notCommitted(String group,
                               int partition,
                               RewindToken token,
                               Option<StreamCursorCheckpointValue> committed) {
        return new RewindError.RewindNotCommitted(topicStream,
                                                  group,
                                                  partition,
                                                  token,
                                                  committed.map(StreamCursorCheckpointValue::rewindEpoch));
    }

    private Promise<Option<StreamCursorCheckpointValue>> read(String group, int partition) {
        return committedCursorRead.read(checkpointKey(group, partition));
    }

    private StreamCursorCheckpointKey checkpointKey(String group, int partition) {
        return StreamCursorCheckpointKey.streamCursorCheckpointKey(topicStream, partition, group);
    }

    public static RewindEpoch epochOf(RewindToken token) {
        return RewindEpoch.rewindEpoch(token.incarnation(), token.generation(), token.rewind());
    }

    public static RewindToken tokenOf(RewindEpoch epoch) {
        return new RewindToken(epoch.incarnation(), epoch.generation(), epoch.rewind());
    }
}
