// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.LandingMarkKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.LandingMarkValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.stream.PresentTerm;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.ULID;

import static org.pragmatica.lang.Result.success;


/// Which landing marks ([LandingMarkKey]) a landed backup document allows, and their commit as ONE leader transaction (#2981).
///
/// The content of a mark comes from the landed entries only ([#landedMarks]). The committed state decides only whether a mark still has to be
/// written: one that is already as high is left out, and so is one whose partition metadata is gone, which would refuse the whole transaction.
///
/// A commit succeeds only when a fresh read finds every mark it submitted: a refused transaction completes as an accepted one does. It is not
/// retried here; the caller owns the retry.
public final class LandingMarkWriter {
    private static final Cause NOT_THE_COMMITTED_LEADER = Causes.cause("Not the committed leader: landing marks are not written");

    private static final Cause NOT_YET_COMMITTED = Causes.cause("The landing marks are not yet committed");

    private final NodeId self;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier;

    private LandingMarkWriter(NodeId self,
                              KVStore<AetherKey, AetherValue> kvStore,
                              Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier) {
        this.self = self;
        this.kvStore = kvStore;
        this.applier = applier;
    }

    public static LandingMarkWriter landingMarkWriter(NodeId self,
                                                      KVStore<AetherKey, AetherValue> kvStore,
                                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier) {
        return new LandingMarkWriter(self, kvStore, applier);
    }

    /// The marks a landed document allows: for each partition whose landed metadata holds an epoch start of the term of the landed
    /// incarnation, that term and the landed revision. A document without an incarnation allows none.
    static Result<Map<LandingMarkKey, LandingMarkValue>> landedMarks(Map<AetherKey, AetherValue> landed) {
        return landedIncarnation(landed).map(PresentTerm::termOf)
                                .map(term -> term.map(present -> marksOfTerm(landed, present)))
                                .or(success(Map.of()));
    }

    /// The marks of `landed` whose partition has no committed mark, or one of an older term.
    static Map<LandingMarkKey, LandingMarkValue> withoutMarkOfTheirTerm(KVStore<AetherKey, AetherValue> kvStore,
                                                                        Map<LandingMarkKey, LandingMarkValue> landed) {
        return marksWhere(landed, mark -> !isMarkedInItsTerm(kvStore, mark));
    }

    static Option<LandingMarkValue> committedMark(KVStore<AetherKey, AetherValue> kvStore, LandingMarkKey key) {
        return kvStore.getTyped(key, LandingMarkValue.class);
    }

    /// Whether `committed` is at least `wanted` in the order `(term, revision)`.
    static boolean covers(LandingMarkValue committed, LandingMarkValue wanted) {
        return committed.term() > wanted.term() || (committed.term() == wanted.term() && committed.revision() >= wanted.revision());
    }

    /// Commits `marks` in one transaction, without those that need no write. Nothing is submitted when none is left.
    public Promise<Unit> commit(Map<LandingMarkKey, LandingMarkValue> marks) {
        var due = marksWhere(marks, this::isDue);

        return due.isEmpty()
               ? Promise.unitPromise()
               : submit(due).flatMap(_ -> confirmCommitted(due));
    }

    private Promise<List<Object>> submit(Map<LandingMarkKey, LandingMarkValue> due) {
        return ownLeadership().async(NOT_THE_COMMITTED_LEADER)
                            .map(authority -> marksTransaction(authority,
                                                               mutations(due)))
                            .flatMap(command -> applier.apply(List.of(command)));
    }

    private Option<LeaderValue> ownLeadership() {
        return kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                      .filter(authority -> self.equals(authority.leader()));
    }

    /// A fresh transaction id per submit: an identical retry would merge into a batch that is stuck (#2143).
    private static KVCommand<AetherKey> marksTransaction(LeaderValue authority,
                                                         List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        return new KVCommand.LeaderTransaction<AetherKey, AetherValue>(mutations.getFirst().key(),
                                                                       "landing-marks-" + ULID.ulid().encoded(),
                                                                       authority,
                                                                       List.of(),
                                                                       mutations);
    }

    private List<KVCommand.Mutation<AetherKey, AetherValue>> mutations(Map<LandingMarkKey, LandingMarkValue> due) {
        return due.entrySet()
                  .stream()
                  .map(this::mutation)
                  .toList();
    }

    private KVCommand.Mutation<AetherKey, AetherValue> mutation(Map.Entry<LandingMarkKey, LandingMarkValue> mark) {
        return new KVCommand.Mutation<AetherKey, AetherValue>(mark.getKey(),
                                                              kvStore.get(mark.getKey()),
                                                              Option.some(mark.getValue()));
    }

    /// Only what is committed now counts: a refused transaction still completes.
    private Promise<Unit> confirmCommitted(Map<LandingMarkKey, LandingMarkValue> submitted) {
        return marksWhere(submitted, this::isDue).isEmpty()
               ? Promise.unitPromise()
               : NOT_YET_COMMITTED.promise();
    }

    private boolean isDue(Map.Entry<LandingMarkKey, LandingMarkValue> mark) {
        return hasPartitionMeta(mark.getKey()) && committedMark(kvStore,
                                                                mark.getKey()).filter(committed -> covers(committed,
                                                                                                          mark.getValue()))
                                                               .isEmpty();
    }

    private boolean hasPartitionMeta(LandingMarkKey key) {
        return kvStore.getTyped(key.requiredKey(),
                                PartitionMetaValue.class)
                      .isPresent();
    }

    private static boolean isMarkedInItsTerm(KVStore<AetherKey, AetherValue> kvStore,
                                             Map.Entry<LandingMarkKey, LandingMarkValue> mark) {
        return committedMark(kvStore,
                             mark.getKey()).filter(committed -> committed.term() >= mark.getValue()
                                                                                        .term())
                            .isPresent();
    }

    private static Map<LandingMarkKey, LandingMarkValue> marksWhere(Map<LandingMarkKey, LandingMarkValue> marks,
                                                                    Predicate<Map.Entry<LandingMarkKey, LandingMarkValue>> wanted) {
        return marks.entrySet()
                    .stream()
                    .filter(wanted)
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Option<ClusterIncarnationValue> landedIncarnation(Map<AetherKey, AetherValue> landed) {
        return Option.option(landed.get(ClusterIncarnationKey.clusterIncarnationKey()))
                     .filter(ClusterIncarnationValue.class::isInstance)
                     .map(ClusterIncarnationValue.class::cast);
    }

    private static Map<LandingMarkKey, LandingMarkValue> marksOfTerm(Map<AetherKey, AetherValue> landed, long term) {
        return landed.entrySet()
                     .stream()
                     .flatMap(entry -> markOfTerm(entry, term))
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Stream<Map.Entry<LandingMarkKey, LandingMarkValue>> markOfTerm(Map.Entry<AetherKey, AetherValue> landed,
                                                                                  long term) {
        return landed.getKey() instanceof PartitionMetaKey(StreamUid uid, int partition) && landed.getValue() instanceof PartitionMetaValue meta && startsIn(meta,
                                                                                                                                                             term)
               ? LandingMarkKey.landingMarkKey(uid, partition)
                               .map(key -> Map.entry(key,
                                                     LandingMarkValue.landingMarkValue(term,
                                                                                       meta.revision())))
                               .stream()
               : Stream.empty();
    }

    private static boolean startsIn(PartitionMetaValue meta, long term) {
        return meta.epochStarts()
                   .stream()
                   .anyMatch(start -> start.epoch()
                                           .term() == term);
    }
}
