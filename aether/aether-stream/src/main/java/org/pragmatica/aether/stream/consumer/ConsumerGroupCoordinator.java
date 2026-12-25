// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.consumer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.EpochMintError;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerGroupKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupTombstone;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.stream.consumer.ConsumerGroupRegistry.GroupRecord;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageReceiver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;


@SuppressWarnings("JBCT-RET-01")
public sealed interface ConsumerGroupCoordinator {
    @MessageReceiver
    void onLeaderChange(LeaderChange leaderChange);

    /// #3041: the committed removal of a stream's config ends that stream's life. The leader reclaims every consumer-group
    /// record whose life is not the committed one; any other node ignores it.
    @MessageReceiver
    void onStreamConfigRemove(ValueRemove<StreamConfigKey, StreamConfigValue> notification);

    /// #3041: a committed (or replayed) consumer-group record of a life that is not the stream's committed one is an orphan
    /// no delete trigger will reach: a cold boot restores it from the snapshot and the replay burst delivers it, possibly
    /// after the activation sweep read an empty mirror. The leader reclaims it on arrival; any other node ignores it.
    @MessageReceiver
    void onConsumerGroupPut(ValuePut<ConsumerGroupKey, AetherValue> notification);

    Result<Unit> joinGroup(String groupId, String streamName, int partitionCount, String consumerId, NodeId nodeId);

    Result<Unit> leaveGroup(String groupId, String streamName, String consumerId);
    Map<String, List<ConsumerInfo>> groupStatus(String groupId);

    record ConsumerInfo(String consumerId, NodeId nodeId) {}

    static ConsumerGroupCoordinator noOp() {
        return new NoOpCoordinator();
    }

    /// @param registry     the node's view of the COMMITTED assignments: a rebalance is checked against it
    ///                     before it is submitted (#2626)
    /// @param leaderEpoch  the node's current leader epoch (`Epoch(incarnation, leaderTerm, _)`), read at every
    ///                     rebalance; only its incarnation and term are used, the counter is the coordinator's own
    /// @param lives        the committed life of each stream (#3041): every record this coordinator writes is stamped
    ///                     with it, and a group of a stream with no committed life is refused
    static ConsumerGroupCoordinator consumerGroupCoordinator(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                                             ConsumerGroupRegistry registry,
                                                             Supplier<Epoch> leaderEpoch,
                                                             StreamLives lives) {
        return new DefaultConsumerGroupCoordinator(clusterNode,
                                                   registry,
                                                   leaderEpoch,
                                                   lives,
                                                   new AtomicLong(),
                                                   new AtomicReference<>(new CoordinatorState.Dormant()));
    }

    record NoOpCoordinator() implements ConsumerGroupCoordinator {
        @Override
        public void onLeaderChange(LeaderChange leaderChange) {}

        @Override
        public void onStreamConfigRemove(ValueRemove<StreamConfigKey, StreamConfigValue> notification) {}

        @Override
        public void onConsumerGroupPut(ValuePut<ConsumerGroupKey, AetherValue> notification) {}

        @Override
        public Result<Unit> joinGroup(String groupId,
                                      String streamName,
                                      int partitionCount,
                                      String consumerId,
                                      NodeId nodeId) {
            return CoordinatorError.NOT_LEADER.result();
        }

        @Override
        public Result<Unit> leaveGroup(String groupId, String streamName, String consumerId) {
            return CoordinatorError.NOT_LEADER.result();
        }

        @Override
        public Map<String, List<ConsumerInfo>> groupStatus(String groupId) {
            return Map.of();
        }
    }

    sealed interface CoordinatorState {
        default Result<Unit> joinGroup(String groupId,
                                       String streamName,
                                       int partitionCount,
                                       String consumerId,
                                       NodeId nodeId) {
            return CoordinatorError.NOT_LEADER.result();
        }

        default Result<Unit> leaveGroup(String groupId, String streamName, String consumerId) {
            return CoordinatorError.NOT_LEADER.result();
        }

        default Map<String, List<ConsumerInfo>> groupStatus(String groupId) {
            return Map.of();
        }

        default void reclaim(String streamName) {}

        default void reclaimAll() {}

        default void reclaimIfDead(ConsumerGroupKey key, AetherValue value) {}

        record Dormant() implements CoordinatorState {}

        /// @param counter the last rebalance counter this COORDINATOR stamped, shared by all its activations; every
        ///                rebalance takes the next one under the leader's current `(incarnation, term)`, so the applier's
        ///                [org.pragmatica.cluster.state.kvstore.EpochBearing] fence on [ConsumerGroupValue] keeps the newest
        ///                rebalance whatever order Rabia commits the submitted batches in, and refuses a deposed leader's
        ///                late batch (#2626). #2642: it outlives an activation because a re-activation at the SAME term
        ///                must mint above the previous activation's still-uncommitted batches, which the committed-epoch
        ///                reseed cannot see.
        /// @param current the coordinator's state now. The counter is shared, so a repeat by a replaced activation would outrank the
        ///                rebalances of the one that replaced it and bring the old roster back (#4334).
        record Active(ClusterNode<KVCommand<AetherKey>> clusterNode,
                      ConsumerGroupRegistry registry,
                      Supplier<Epoch> leaderEpoch,
                      StreamLives lives,
                      AtomicLong counter,
                      ConcurrentHashMap<GroupKey, List<ConsumerMember>> members,
                      ConcurrentHashMap<GroupKey, Integer> partitionCounts,
                      Supplier<CoordinatorState> current) implements CoordinatorState {
            private static final Logger log = LoggerFactory.getLogger(Active.class);
            /// How many new submissions may follow a refused one (#4334). One is normally enough, because the refusal raises the floor of
            /// this node's submission ids; the bound ends a submission that newer writes overtake every time, with an error in the log.
            private static final int MAX_RESUBMISSIONS = 3;

            @Override
            public Result<Unit> joinGroup(String groupId,
                                          String streamName,
                                          int partitionCount,
                                          String consumerId,
                                          NodeId nodeId) {
                return lives.incarnationOf(streamName)
                            .map(_ -> enroll(groupId, streamName, partitionCount, consumerId, nodeId))
                            .or(CoordinatorError.STREAM_NOT_COMMITTED.result());
            }

            /// #3041: a join is admitted only for a stream with a committed life. The applier refuses the write of any
            /// other stream anyway; refusing here keeps the member out of the roster of a stream that cannot hold it.
            private Result<Unit> enroll(String groupId,
                                        String streamName,
                                        int partitionCount,
                                        String consumerId,
                                        NodeId nodeId) {
                var key = new GroupKey(groupId, streamName);
                var memberList = members.computeIfAbsent(key, _ -> new CopyOnWriteArrayList<>());
                var alreadyPresent = memberList.stream().anyMatch(m -> m.consumerId()
                                                                        .equals(consumerId));

                if (!alreadyPresent) {
                    memberList.add(new ConsumerMember(consumerId, nodeId));
                }

                partitionCounts.put(key, partitionCount);

                return rebalance(groupId, streamName, partitionCount);
            }

            @Override
            public Result<Unit> leaveGroup(String groupId, String streamName, String consumerId) {
                var key = new GroupKey(groupId, streamName);

                return option(members.get(key)).map(memberList -> removeMemberAndRebalance(key,
                                                                                           memberList,
                                                                                           groupId,
                                                                                           streamName,
                                                                                           consumerId))
                             .or(Result.unitResult());
            }

            @Override
            public Map<String, List<ConsumerInfo>> groupStatus(String groupId) {
                var result = new ConcurrentHashMap<String, List<ConsumerInfo>>();

                members.forEach((key, memberList) -> addGroupStatusIfMatching(result, groupId, key, memberList));

                return Map.copyOf(result);
            }

            Result<Unit> rebalance(String groupId, String streamName, int partitionCount) {
                return nextAssignmentCommands(groupId, streamName, partitionCount).onSuccess(commands -> submit(groupId,
                                                                                                                streamName,
                                                                                                                partitionCount,
                                                                                                                commands,
                                                                                                                MAX_RESUBMISSIONS))
                                             .mapToUnit();
            }

            /// #3041, reclaim: removes every record of the stream whose life is not the committed one (all of them while the
            /// stream has no committed config). What this leader read is only a proposal: the KV applier decides at apply
            /// time, against committed state, and refuses (`removesLiveLife`) the deletion of any record that belongs to the
            /// committed life of its stream. A sweep that raced a recreate, or a `Remove` that commits late after a recreate
            /// has written the new life's record, therefore deletes nothing of the live life. The writes of a dead life are
            /// refused by the stream-life guard, so nothing re-creates what is removed.
            @Override
            public void reclaim(String streamName) {
                reclaim(streamName, MAX_RESUBMISSIONS);
            }

            private void reclaim(String streamName, int resubmissionsLeft) {
                submitReclaim(streamName, removalsOf(streamName, lives.incarnationOf(streamName)), resubmissionsLeft);
            }

            /// The sweep a new leader runs on activation: the delete trigger may have run on an old leader that died
            /// before its `Remove` committed, and every node mirrors the same committed records.
            @Override
            public void reclaimAll() {
                registry.streamNames().forEach(this::reclaim);
            }

            /// #3041, F5: the per-record trigger. A record that arrives (a Put notification, replayed or live) with a life other
            /// than the committed one is reclaimed at once, so an orphan that the activation sweep missed (it read the mirror
            /// before the replay burst delivered the record) is still removed. The applier's life fence decides, as in the sweep.
            @Override
            public void reclaimIfDead(ConsumerGroupKey key, AetherValue value) {
                lifeOf(value).filter(life -> lives.incarnationOf(key.streamName())
                                                  .filter(committed -> committed.equals(life))
                                                  .isEmpty())
                      .map(life -> GroupRecord.groupRecord(key, value, life))
                      .onPresent(record -> submitReclaim(key.streamName(),
                                                         List.of(removal(record)),
                                                         MAX_RESUBMISSIONS));
            }

            private static Option<Long> lifeOf(AetherValue value) {
                return switch (value) {
                    case ConsumerGroupValue assignment -> Option.some(assignment.streamIncarnation());
                    case ConsumerGroupTombstone tombstone -> Option.some(tombstone.streamIncarnation());
                    default -> Option.none();
                };
            }

            private List<KVCommand<AetherKey>> removalsOf(String streamName, Option<Long> committed) {
                return registry.recordsOf(streamName)
                               .stream()
                               .filter(record -> committed.filter(life -> life == record.life())
                                                          .isEmpty())
                               .map(Active::removal)
                               .toList();
            }

            private static KVCommand<AetherKey> removal(GroupRecord record) {
                return new KVCommand.Remove<AetherKey>(record.key(),
                                                       Option.some(record.value()));
            }

            /// FER (degrade forward): a failed proposal leaves the dead life's records in place. They are inert, the guard
            /// refuses every write of that life, and the next leader's activation sweep proposes the removal again.
            private void submitReclaim(String streamName, List<KVCommand<AetherKey>> removals, int resubmissionsLeft) {
                if (removals.isEmpty()) {
                    return;
                }

                clusterNode.apply(removals)
                           .onFailure(cause -> onReclaimFailed(streamName, removals, cause, resubmissionsLeft));
            }

            /// A refused reclaim is decided again for the whole stream (#4334): what the store holds now says what is left to remove.
            private void onReclaimFailed(String streamName,
                                         List<KVCommand<AetherKey>> removals,
                                         Cause cause,
                                         int resubmissionsLeft) {
                if (mayDecideAgain(cause, resubmissionsLeft)) {
                    log.info("Reclaim proposal for stream {} is decided again: {}", streamName, cause.message());
                    reclaim(streamName, resubmissionsLeft - 1);
                } else {
                    log.error("Reclaim proposal failed for stream {}, keys {}: {}",
                              streamName,
                              removals.stream().map(KVCommand::key).toList(),
                              cause.message());
                }
            }

            private void submit(String groupId,
                                String streamName,
                                int partitionCount,
                                List<KVCommand<AetherKey>> commands,
                                int resubmissionsLeft) {
                if (commands.isEmpty()) {
                    return;
                }

                clusterNode.apply(commands)
                           .onFailure(cause -> onRebalanceFailed(groupId,
                                                                 streamName,
                                                                 partitionCount,
                                                                 commands,
                                                                 cause,
                                                                 resubmissionsLeft));
            }

            private void onRebalanceFailed(String groupId,
                                           String streamName,
                                           int partitionCount,
                                           List<KVCommand<AetherKey>> refused,
                                           Cause cause,
                                           int resubmissionsLeft) {
                if (mayDecideAgain(cause, resubmissionsLeft)) {
                    log.info("Rebalance of consumer group {}/{} is decided again: {}",
                             groupId,
                             streamName,
                             cause.message());
                    rebalanceAgain(groupId, streamName, partitionCount, refused, resubmissionsLeft - 1);
                } else {
                    log.error("Consensus proposal failed for consumer group {}/{}: {}",
                              groupId,
                              streamName,
                              cause.message());
                }
            }

            /// Only a [SubmissionRefusal] says that the refused decision applied nothing and that a new submission can pass; and only the activation that
            /// still leads repeats, because the roster of a replaced one is no longer the group's.
            private boolean mayDecideAgain(Cause cause, int resubmissionsLeft) {
                return cause instanceof SubmissionRefusal
                       && resubmissionsLeft > 0
                       && current.get() == this;
            }

            /// #4334: the roster, the partition count, the life and the epoch are all read again; the refused command list is only
            /// asked for its epoch. `partitionCount` serves a group whose last member left, which has no count of its own any more.
            private void rebalanceAgain(String groupId,
                                        String streamName,
                                        int partitionCount,
                                        List<KVCommand<AetherKey>> refused,
                                        int resubmissionsLeft) {
                var currentCount = partitionCounts.getOrDefault(new GroupKey(groupId, streamName), partitionCount);

                nextAssignmentCommands(groupId, streamName, currentCount).map(commands -> uncommitted(streamName,
                                                                                                      refused,
                                                                                                      commands))
                                      .onSuccess(commands -> submit(groupId,
                                                                    streamName,
                                                                    currentCount,
                                                                    commands,
                                                                    resubmissionsLeft))
                                      .onFailure(cause -> log.error("Refused rebalance of consumer group {}/{} is not submitted again: {}",
                                                                    groupId,
                                                                    streamName,
                                                                    cause.message()));
            }

            /// Nothing is left to submit when a rebalance newer than the refused one has committed this very decision. A record that only
            /// looks the same at an older epoch does not count: it does not fence what is still in flight.
            private List<KVCommand<AetherKey>> uncommitted(String streamName,
                                                           List<KVCommand<AetherKey>> refused,
                                                           List<KVCommand<AetherKey>> decided) {
                var refusedEpoch = groupValueOf(refused.getFirst()).map(Active::epochOf).or(Epoch.ZERO);
                var committed = registry.recordsOf(streamName)
                                        .stream()
                                        .filter(record -> epochOf(record.value()).isStrictlyAfter(refusedEpoch))
                                        .collect(Collectors.toMap(GroupRecord::key, GroupRecord::value));

                return decided.stream()
                              .allMatch(command -> isHeldBy(committed, command))
                       ? List.of()
                       : decided;
            }

            private static boolean isHeldBy(Map<ConsumerGroupKey, AetherValue> committed,
                                            KVCommand<AetherKey> command) {
                return Option.all(option(committed.get(command.key())),
                                  groupValueOf(command))
                             .map(Active::isSameDecision)
                             .or(false);
            }

            private static boolean isSameDecision(AetherValue held, AetherValue decided) {
                return lifeOf(held).equals(lifeOf(decided)) && ownerOf(held).equals(ownerOf(decided));
            }

            /// None for a tombstone: it owns no partition.
            private static Option<ConsumerMember> ownerOf(AetherValue value) {
                return value instanceof ConsumerGroupValue assignment
                       ? Option.some(new ConsumerMember(assignment.consumerId(), assignment.assignedTo()))
                       : Option.none();
            }

            private static Option<AetherValue> groupValueOf(KVCommand<AetherKey> command) {
                return command instanceof KVCommand.Put<?, ?> put && put.value() instanceof AetherValue value
                       ? Option.some(value)
                       : Option.none();
            }

            private static Epoch epochOf(AetherValue value) {
                return switch (value) {
                    case ConsumerGroupValue assignment -> assignment.epoch();
                    case ConsumerGroupTombstone tombstone -> tombstone.epoch();
                    default -> Epoch.ZERO;
                };
            }

            /// The member snapshot and the epoch are taken in ONE critical section, so a higher epoch never
            /// carries an older member list: of two rebalances the later-stamped one is also the later-derived
            /// one, which is what lets the commit-side fence keep the newest.
            private synchronized Result<List<KVCommand<AetherKey>>> nextAssignmentCommands(String groupId,
                                                                                           String streamName,
                                                                                           int partitionCount) {
                return lives.incarnationOf(streamName)
                            .map(life -> commandsOfLife(groupId, streamName, partitionCount, life))
                            .or(Result.success(List.of()));
            }

            /// Design-out, not a fallback (#3041): a stream with no committed life admits no consumer-group write, the
            /// applier refuses every one, so nothing is submitted and nothing is in flight to fence.
            private Result<List<KVCommand<AetherKey>>> commandsOfLife(String groupId,
                                                                      String streamName,
                                                                      int partitionCount,
                                                                      long life) {
                var memberList = members.getOrDefault(new GroupKey(groupId, streamName), List.of());

                if (memberList.isEmpty()) {
                    return clearAssignmentCommands(groupId, streamName, partitionCount, life);
                }

                var sorted = memberList.stream().sorted(Comparator.comparing(ConsumerMember::consumerId)).toList();

                return nextEpoch(groupId, streamName).map(epoch -> rebalanceCommands(groupId,
                                                                                     streamName,
                                                                                     partitionCount,
                                                                                     sorted,
                                                                                     epoch,
                                                                                     life));
            }

            /// #3041: the assignments, plus a re-stamp at the new epoch of every tombstone the assignments do not
            /// overwrite (a smaller partition count than the clear that wrote them). Removing such a tombstone would
            /// leave its key absent, so a join of an older epoch still in flight could commit there; the re-stamp keeps a
            /// record at an epoch above every older one, and the count never grows past the partitions the group used.
            private List<KVCommand<AetherKey>> rebalanceCommands(String groupId,
                                                                 String streamName,
                                                                 int partitionCount,
                                                                 List<ConsumerMember> sorted,
                                                                 Epoch epoch,
                                                                 long life) {
                var commands = new ArrayList<>(buildAssignmentCommands(groupId,
                                                                       streamName,
                                                                       partitionCount,
                                                                       sorted,
                                                                       epoch,
                                                                       life));

                commands.addAll(buildTombstoneCommands(groupId,
                                                       streamName,
                                                       strandedTombstones(groupId, streamName, partitionCount),
                                                       epoch,
                                                       life));

                return commands;
            }

            private SortedSet<Integer> strandedTombstones(String groupId, String streamName, int partitionCount) {
                var stranded = new TreeSet<Integer>(registry.tombstonedPartitions(groupId, streamName));

                stranded.removeIf(partition -> partition < partitionCount);

                return stranded;
            }

            /// #2635: an empty group owns no partitions, so EVERY partition is released under a freshly minted epoch by
            /// writing a tombstone there (not only the committed ones: a join still in flight has committed nothing yet,
            /// and a rebalance batch derived earlier may commit after this one). The applier's `Put` fence refuses any
            /// assignment older than a committed tombstone, so the clear is the newest word whatever order batches
            /// commit in; a later rebalance mints higher and overwrites the tombstones. The partition count is
            /// client-supplied per join, so the released set is `0..partitionCount-1` UNION the committed assignment
            /// keys (a later, smaller-count join leaves higher partitions naming the departed member). A group with
            /// no known partitions and no committed assignments mints nothing and submits nothing.
            private Result<List<KVCommand<AetherKey>>> clearAssignmentCommands(String groupId,
                                                                               String streamName,
                                                                               int partitionCount,
                                                                               long life) {
                var partitions = releasedPartitions(groupId, streamName, partitionCount);

                if (partitions.isEmpty()) {
                    log.info("No consumers and no partitions in group {}/{}, nothing to clear", groupId, streamName);

                    return Result.success(List.of());
                }

                return nextEpoch(groupId, streamName).map(epoch -> buildTombstoneCommands(groupId,
                                                                                          streamName,
                                                                                          partitions,
                                                                                          epoch,
                                                                                          life))
                                .fold(this::absorbUncommittedIncarnation, Result::success);
            }

            private SortedSet<Integer> releasedPartitions(String groupId, String streamName, int partitionCount) {
                var partitions = new TreeSet<Integer>(registry.assignmentsFor(groupId, streamName).keySet());

                IntStream.range(0, partitionCount).forEach(partitions::add);

                return partitions;
            }

            /// Design-out, not a fallback: until the life's incarnation commits every mint is refused, so no batch
            /// of this group was ever submitted and nothing is in flight to fence. The leave still succeeds, as it
            /// did before tombstones; any other refusal (a deposed leader, #2654's siblings) stays loud.
            private Result<List<KVCommand<AetherKey>>> absorbUncommittedIncarnation(Cause cause) {
                return cause == EpochMintError.General.INCARNATION_NOT_COMMITTED
                       ? Result.success(List.of())
                       : cause.result();
            }

            /// `(incarnation, term)` come from the leader, the counter from this coordinator: one atomic step over the
            /// counter every activation shares, so no two mints (even from an old activation finishing a call after a
            /// re-activation) draw the same value, and a same-term re-activation mints above the previous activation's
            /// uncommitted batches (#2642). When the committed assignments already carry this very
            /// `(incarnation, term)` (a leader re-adopted at the same term by a restarted process, whose counter
            /// restarted) the counter is re-seeded above the committed one. When the committed
            /// epoch is AHEAD of the leader's, this node is deposed or its term source lags: the rebalance is
            /// refused here, loudly, because the applier would refuse it anyway and nothing would re-derive it.
            /// #2654: while the life's incarnation is not committed the base is refused with
            /// `EpochMintError.General.INCARNATION_NOT_COMMITTED` and nothing is minted, so no group epoch can rank
            /// below the restored life's. The member stays registered; the caller gets the typed refusal, and the next
            /// join or leave rebalances the group at the committed incarnation.
            private Result<Epoch> nextEpoch(String groupId, String streamName) {
                return leaderEpoch.get()
                                  .mintable()
                                  .flatMap(base -> nextEpochFrom(groupId, streamName, base));
            }

            private Result<Epoch> nextEpochFrom(String groupId, String streamName, Epoch base) {
                var committed = registry.committedEpoch(groupId, streamName);
                var seeded = committed.filter(c -> sameTerm(c, base)).map(Epoch::localCounter).or(0L);
                var candidate = base.withCounter(counter.updateAndGet(last -> Math.max(last, seeded) + 1));

                if (committed.filter(c -> !candidate.isStrictlyAfter(c)).isPresent()) {
                    log.warn("Refusing rebalance of consumer group {}/{}: epoch {} is not after the committed {} (deposed leader or lagging term source)",
                             groupId,
                             streamName,
                             candidate,
                             committed.or(Epoch.ZERO));

                    return CoordinatorError.SUPERSEDED.result();
                }

                return Result.success(candidate);
            }

            private static boolean sameTerm(Epoch committed, Epoch base) {
                return committed.incarnation() == base.incarnation() && committed.rabiaTerm() == base.rabiaTerm();
            }

            private static void addGroupStatusIfMatching(Map<String, List<ConsumerInfo>> result,
                                                         String groupId,
                                                         GroupKey key,
                                                         List<ConsumerMember> memberList) {
                if (!key.groupId().equals(groupId)) {
                    return;
                }

                result.put(key.streamName(),
                           memberList.stream().map(m -> new ConsumerInfo(m.consumerId(), m.nodeId())).toList());
            }

            private Result<Unit> removeMemberAndRebalance(GroupKey key,
                                                          List<ConsumerMember> memberList,
                                                          String groupId,
                                                          String streamName,
                                                          String consumerId) {
                memberList.removeIf(m -> m.consumerId()
                                          .equals(consumerId));
                if (memberList.isEmpty()) {
                    members.remove(key);

                    return rebalance(groupId,
                                     streamName,
                                     option(partitionCounts.remove(key)).or(0));
                }

                return rebalanceFromMembers(groupId, streamName, memberList);
            }

            private Result<Unit> rebalanceFromMembers(String groupId,
                                                      String streamName,
                                                      List<ConsumerMember> memberList) {
                var key = new GroupKey(groupId, streamName);
                var partitionCount = partitionCounts.getOrDefault(key, 0);

                if (partitionCount <= 0) {
                    return Result.unitResult();
                }

                return rebalance(groupId, streamName, partitionCount);
            }

            private static List<KVCommand<AetherKey>> buildTombstoneCommands(String groupId,
                                                                             String streamName,
                                                                             SortedSet<Integer> partitions,
                                                                             Epoch epoch,
                                                                             long life) {
                var tombstone = ConsumerGroupTombstone.consumerGroupTombstone(epoch, life);

                return partitions.stream()
                                 .map(partition -> tombstoneCommand(groupId, streamName, partition, tombstone))
                                 .toList();
            }

            private static KVCommand<AetherKey> tombstoneCommand(String groupId,
                                                                 String streamName,
                                                                 int partition,
                                                                 ConsumerGroupTombstone tombstone) {
                var key = ConsumerGroupKey.consumerGroupKey(groupId, streamName, partition);

                return new KVCommand.Put<AetherKey, AetherValue>(key, tombstone);
            }

            private static List<KVCommand<AetherKey>> buildAssignmentCommands(String groupId,
                                                                              String streamName,
                                                                              int partitionCount,
                                                                              List<ConsumerMember> sorted,
                                                                              Epoch epoch,
                                                                              long life) {
                var commands = new ArrayList<KVCommand<AetherKey>>();

                for (var i = 0; i < partitionCount; i++) {
                    var member = sorted.get(i % sorted.size());
                    var key = ConsumerGroupKey.consumerGroupKey(groupId, streamName, i);
                    var value = ConsumerGroupValue.consumerGroupValue(member.nodeId(), member.consumerId(), epoch, life);

                    commands.add(new KVCommand.Put<>(key, value));
                }

                return commands;
            }
        }
    }

    record GroupKey(String groupId, String streamName) {}

    record ConsumerMember(String consumerId, NodeId nodeId) {}

    enum CoordinatorError implements Cause {
        NOT_LEADER("Consumer group coordinator is not active (not leader)"),
        SUPERSEDED("Consumer group rebalance refused: a newer leader term has already committed assignments"),
        STREAM_NOT_COMMITTED("Consumer group join refused: the stream has no committed config (never created, or deleted)");
        private final String message;
        CoordinatorError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    record DefaultConsumerGroupCoordinator(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                           ConsumerGroupRegistry registry,
                                           Supplier<Epoch> leaderEpoch,
                                           StreamLives lives,
                                           AtomicLong counter,
                                           AtomicReference<CoordinatorState> state) implements ConsumerGroupCoordinator {
        private static final Logger log = LoggerFactory.getLogger(DefaultConsumerGroupCoordinator.class);

        @Override
        public void onLeaderChange(LeaderChange leaderChange) {
            if (leaderChange.localNodeIsLeader()) {
                log.info("Activating consumer group coordinator (became leader)");
                var active = new CoordinatorState.Active(clusterNode,
                                                         registry,
                                                         leaderEpoch,
                                                         lives,
                                                         counter,
                                                         new ConcurrentHashMap<>(),
                                                         new ConcurrentHashMap<>(),
                                                         state::get);

                state.set(active);
                active.reclaimAll();
            } else {
                log.info("Deactivating consumer group coordinator (not leader)");
                state.set(new CoordinatorState.Dormant());
            }
        }

        @Override
        public void onStreamConfigRemove(ValueRemove<StreamConfigKey, StreamConfigValue> notification) {
            state.get().reclaim(notification.cause().key().streamName());
        }

        @Override
        public void onConsumerGroupPut(ValuePut<ConsumerGroupKey, AetherValue> notification) {
            state.get().reclaimIfDead(notification.cause().key(),
                                      notification.cause().value());
        }

        @Override
        public Result<Unit> joinGroup(String groupId,
                                      String streamName,
                                      int partitionCount,
                                      String consumerId,
                                      NodeId nodeId) {
            return state.get()
                        .joinGroup(groupId, streamName, partitionCount, consumerId, nodeId);
        }

        @Override
        public Result<Unit> leaveGroup(String groupId, String streamName, String consumerId) {
            return state.get()
                        .leaveGroup(groupId, streamName, consumerId);
        }

        @Override
        public Map<String, List<ConsumerInfo>> groupStatus(String groupId) {
            return state.get()
                        .groupStatus(groupId);
        }
    }
}
