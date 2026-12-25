// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.node.stream.StorageView.Eligibility;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.PresentTerm;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// What the leader has to write so that every partition of every active stream has an owner that may serve it: a pure function of the committed
/// rows and one [StorageView]. At most one step per partition; the next one is planned from the value the first one left.
///
/// Not covered yet: an owner which restarted within the present term gets no new epoch from this writer, because no input tells the plan of the
/// restart.
///
/// [#decide] distinguishes these inputs and no others. *Term* is the present term ([PresentTerm]), *epoch* the committed one of the row:
///
/// | Term | Row | Owner | Decision |
/// |---|---|---|---|
/// | none | any | any | [Reason#NO_PRESENT_TERM] |
/// | known | absent | - | first row in epoch `(term, 1)` when at least `rf` candidates are eligible, else [Reason#TOO_FEW_ELIGIBLE_STORAGES] |
/// | below the epoch's | present | any | [Reason#TERM_BEHIND_EPOCH] |
/// | the epoch's or above | present | unknown | [Reason#OWNER_UNKNOWN] |
/// | the epoch's | present | eligible | nothing to do, also when the owner restarted within the term (not covered yet) |
/// | above the epoch's | present | eligible | restart bump: same owner, epoch `(term, 1)` |
/// | the epoch's | present | not eligible | move to an eligible member of the ISR, epoch `(term, seq + 1)`, else [Reason#NO_ELIGIBLE_ISR_MEMBER] |
/// | above the epoch's | present | not eligible | the same move, epoch `(term, 1)` |
///
/// A step the table of legal steps refuses ([PartitionMetaValue#admitsFrom]) is not proposed: [Reason#NO_LEGAL_STEP].
///
/// A first row is never short of `rf`: no later step adds a replica, so a short one would stay short.
record PartitionMetaPlan(List<Step> steps, Map<PartitionMetaKey, Reason> blocked) {
    private static final long FIRST_SEQ = 1L;
    private static final long FIRST_REVISION = 1L;

    /// Why a partition that may need a step gets none for now.
    enum Reason {
        /// No cluster incarnation that has a term is committed.
        NO_PRESENT_TERM,
        /// The committed epoch is of a later term than the present one, so no step can raise it.
        TERM_BEHIND_EPOCH,
        TOO_FEW_ELIGIBLE_STORAGES,
        OWNER_UNKNOWN,
        /// The owner is not eligible, and no other storage known to be eligible is sure to hold every acknowledged record.
        NO_ELIGIBLE_ISR_MEMBER,
        NO_LEGAL_STEP
    }

    sealed interface Decision {
        record Write(PartitionMetaValue next) implements Decision {
            static Write write(PartitionMetaValue next) {
                return new Write(next);
            }
        }

        record Blocked(Reason reason) implements Decision {
            static Blocked blocked(Reason reason) {
                return new Blocked(reason);
            }
        }

        enum Settled implements Decision {
            SETTLED
        }
    }

    /// One write: the row replaces exactly the value it was planned from, while every row in `guards` is unchanged.
    record Step(PartitionMetaKey key,
                Option<PartitionMetaValue> committed,
                PartitionMetaValue next,
                List<ReadWitness<AetherKey>> guards) {
        static Step step(PartitionMetaKey key,
                         Option<PartitionMetaValue> committed,
                         PartitionMetaValue next,
                         List<ReadWitness<AetherKey>> guards) {
            return new Step(key, committed, next, guards);
        }

        List<Mutation<AetherKey, AetherValue>> mutations() {
            return List.of(new Mutation<>(key, committed.map(AetherValue.class::cast), some(next)));
        }
    }

    PartitionMetaPlan {
        steps = List.copyOf(steps);
        blocked = Map.copyOf(blocked);
    }

    static boolean isPlannedFrom(Object key) {
        return key instanceof StreamDefKey || key instanceof PartitionMetaKey || key instanceof ClusterIncarnationKey;
    }

    /// `rows` is one consistent read of every row [#isPlannedFrom] accepts.
    static PartitionMetaPlan partitionMetaPlan(Map<AetherKey, AetherValue> rows, StorageView storages) {
        var term = presentTerm(rows);
        var decided = activePartitions(rows).map(partition -> partition.decided(rows, term, storages)).toList();
        var blocked = new HashMap<PartitionMetaKey, Reason>();

        decided.forEach(partition -> partition.reason()
                                              .onPresent(reason -> blocked.put(partition.key(),
                                                                               reason)));

        return new PartitionMetaPlan(decided.stream().flatMap(partition -> partition.step(rows)
                                                                                    .stream()).toList(),
                                     blocked);
    }

    static Decision decide(Option<PartitionMetaValue> committed,
                           StreamDefValue definition,
                           Option<Long> term,
                           List<StorageId> candidates,
                           StorageView storages) {
        return term.fold(() -> Decision.Blocked.blocked(Reason.NO_PRESENT_TERM),
                         present -> decide(committed, definition, present, candidates, storages));
    }

    private static Decision decide(Option<PartitionMetaValue> committed,
                                   StreamDefValue definition,
                                   long term,
                                   List<StorageId> candidates,
                                   StorageView storages) {
        return committed.fold(() -> firstRow(definition, term, candidates, storages),
                              row -> nextStep(row, term, candidates, storages));
    }

    private static Decision firstRow(StreamDefValue definition,
                                     long term,
                                     List<StorageId> candidates,
                                     StorageView storages) {
        var replicas = candidates.stream()
                                 .distinct()
                                 .filter(storage -> isEligible(storages, storage))
                                 .limit(definition.rf())
                                 .toList();

        return replicas.isEmpty() || replicas.size() < definition.rf()
               ? Decision.Blocked.blocked(Reason.TOO_FEW_ELIGIBLE_STORAGES)
               : legalStep(none(), epoch(term, FIRST_SEQ).map(epoch -> firstValue(definition, epoch, replicas)));
    }

    /// Nothing is written to the partition yet, so every replica is in sync. With a `cf` of 1 the owner alone confirms a record, and the ISR
    /// begins as the owner alone.
    private static PartitionMetaValue firstValue(StreamDefValue definition,
                                                 OwnerEpoch epoch,
                                                 List<StorageId> replicas) {
        var owner = replicas.getFirst();

        return PartitionMetaValue.partitionMetaValue(owner,
                                                     owner,
                                                     epoch,
                                                     definition.cf() == 1
                                                     ? Set.of(owner)
                                                     : Set.copyOf(replicas),
                                                     Set.copyOf(replicas),
                                                     List.of(),
                                                     none(),
                                                     definition.cf(),
                                                     FIRST_REVISION);
    }

    private static Decision nextStep(PartitionMetaValue row,
                                     long term,
                                     List<StorageId> candidates,
                                     StorageView storages) {
        if (term < row.epoch().term()) {
            return Decision.Blocked.blocked(Reason.TERM_BEHIND_EPOCH);
        }

        return switch (storages.eligibility(row.owner())) {
            case UNKNOWN -> Decision.Blocked.blocked(Reason.OWNER_UNKNOWN);
            case ELIGIBLE -> restartBump(row, term);
            case NOT_ELIGIBLE -> move(row, term, candidates, storages);
        };
    }

    private static Decision restartBump(PartitionMetaValue row, long term) {
        var committedTerm = row.epoch().term();

        return term == committedTerm
               ? Decision.Settled.SETTLED
               : appoint(row, row.owner(), term);
    }

    private static Decision move(PartitionMetaValue row, long term, List<StorageId> candidates, StorageView storages) {
        return successors(row, candidates).filter(storage -> isEligible(storages, storage))
                         .findFirst()
                         .map(successor -> appoint(row, successor, term))
                         .orElseGet(() -> Decision.Blocked.blocked(Reason.NO_ELIGIBLE_ISR_MEMBER));
    }

    /// The other members of the ISR: the candidates in their order, then the rest in the order of their ids, so the choice depends on nothing
    /// but the inputs.
    private static Stream<StorageId> successors(PartitionMetaValue row, List<StorageId> candidates) {
        var ordered = new LinkedHashSet<>(candidates);

        row.isr().stream().sorted(Comparator.comparing(StorageId::value)).forEach(ordered::add);

        return ordered.stream()
                      .filter(row.isr()::contains)
                      .filter(storage -> !storage.equals(row.owner()));
    }

    /// Both bumps: a new epoch for `owner`, everything else as committed, and the last node that served is to be fenced unless it is `owner`.
    private static Decision appoint(PartitionMetaValue row, StorageId owner, long term) {
        return legalStep(some(row),
                         epochAfter(row.epoch(), term).map(epoch -> appointed(row, owner, epoch)));
    }

    private static PartitionMetaValue appointed(PartitionMetaValue row, StorageId owner, OwnerEpoch epoch) {
        return PartitionMetaValue.partitionMetaValue(owner,
                                                     row.activeOwner(),
                                                     epoch,
                                                     row.isr(),
                                                     row.replicas(),
                                                     row.epochStarts(),
                                                     some(row.activeOwner()).filter(active -> !active.equals(owner))
                                                         .map(FenceTarget::fenceTarget),
                                                     row.cf(),
                                                     row.revision() + 1);
    }

    private static Option<OwnerEpoch> epochAfter(OwnerEpoch committed, long term) {
        return term == committed.term()
               ? epoch(term, committed.seq() + 1)
               : epoch(term, FIRST_SEQ);
    }

    /// None only where the sequence would leave the range of a `long`.
    private static Option<OwnerEpoch> epoch(long term, long seq) {
        return OwnerEpoch.ownerEpoch(term, seq).option();
    }

    private static Decision legalStep(Option<PartitionMetaValue> committed, Option<PartitionMetaValue> next) {
        return next.filter(value -> value.admitsFrom(committed.map(Object.class::cast)))
                   .fold(() -> Decision.Blocked.blocked(Reason.NO_LEGAL_STEP),
                         Decision.Write::write);
    }

    private static boolean isEligible(StorageView storages, StorageId storage) {
        return storages.eligibility(storage) == Eligibility.ELIGIBLE;
    }

    /// An incarnation number out of range has no term either; nothing is written under it.
    private static Option<Long> presentTerm(Map<AetherKey, AetherValue> rows) {
        return row(rows, ClusterIncarnationKey.clusterIncarnationKey(), ClusterIncarnationValue.class).flatMap(incarnation -> PresentTerm.termOf(incarnation).option());
    }

    private static Stream<Partition> activePartitions(Map<AetherKey, AetherValue> rows) {
        return definitionKeys(rows).flatMap(key -> activePartitions(rows, key));
    }

    private static Stream<StreamDefKey> definitionKeys(Map<AetherKey, AetherValue> rows) {
        return rows.keySet()
                   .stream()
                   .filter(StreamDefKey.class::isInstance)
                   .map(StreamDefKey.class::cast)
                   .sorted(Comparator.comparing(StreamDefKey::asString));
    }

    private static Stream<Partition> activePartitions(Map<AetherKey, AetherValue> rows, StreamDefKey key) {
        return activeDefinition(rows, key).stream()
                               .flatMap(definition -> partitions(key, definition));
    }

    private static Option<StreamDefValue> activeDefinition(Map<AetherKey, AetherValue> rows, StreamDefKey key) {
        return row(rows, key, StreamDefValue.class).filter(definition -> definition.state() == StreamLifecycleState.ACTIVE);
    }

    private static Stream<Partition> partitions(StreamDefKey key, StreamDefValue definition) {
        return IntStream.range(0,
                               definition.partitions())
                        .mapToObj(index -> PartitionMetaKey.partitionMetaKey(key.uid(),
                                                                             index))
                        .flatMap(Result::stream)
                        .map(partition -> Partition.partition(partition, key, definition));
    }

    private static <T extends AetherValue> Option<T> row(Map<AetherKey, AetherValue> rows,
                                                         AetherKey key,
                                                         Class<T> type) {
        return option(rows.get(key)).filter(type::isInstance)
                     .map(type::cast);
    }

    private record Partition(PartitionMetaKey key, StreamDefKey definitionKey, StreamDefValue definition) {
        static Partition partition(PartitionMetaKey key, StreamDefKey definitionKey, StreamDefValue definition) {
            return new Partition(key, definitionKey, definition);
        }

        Decided decided(Map<AetherKey, AetherValue> rows, Option<Long> term, StorageView storages) {
            var committed = row(rows, key, PartitionMetaValue.class);

            return Decided.decided(this,
                                   committed,
                                   decide(committed, definition, term, storages.candidates(key), storages));
        }

        /// What the decision was made from beside the row itself: the definition, and the incarnation the term comes from.
        List<ReadWitness<AetherKey>> guards(Map<AetherKey, AetherValue> rows) {
            var incarnation = ClusterIncarnationKey.clusterIncarnationKey();

            return List.of(new ReadWitness<>(definitionKey, some(definition)),
                           new ReadWitness<>(incarnation, option(rows.get(incarnation))));
        }
    }

    private record Decided(Partition partition, Option<PartitionMetaValue> committed, Decision decision) {
        static Decided decided(Partition partition, Option<PartitionMetaValue> committed, Decision decision) {
            return new Decided(partition, committed, decision);
        }

        PartitionMetaKey key() {
            return partition.key();
        }

        Option<Reason> reason() {
            return decision instanceof Decision.Blocked(Reason reason)
                   ? some(reason)
                   : none();
        }

        Option<Step> step(Map<AetherKey, AetherValue> rows) {
            return decision instanceof Decision.Write(PartitionMetaValue next)
                   ? some(Step.step(key(), committed, next, partition.guards(rows)))
                   : none();
        }
    }
}
