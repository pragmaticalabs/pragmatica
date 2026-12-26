// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.StateMachine.Batch.Id;
import org.pragmatica.consensus.Command;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// #2011: remembers which submissions (batch id, correlation ids) a voter has already committed and with which
/// [SubmissionOutcome], so a `NewBatch`
/// (or a proposal's batch) that arrives AFTER its slot's Decision cannot re-enter `pendingBatches`, be proposed
/// again and be committed a second time.
///
/// A batch id names one submission and its commands (#4333), and the correlation id is that submission's id: a retry
/// under the same submission id with the same commands has the same batch id and the same correlation id, so it is
/// recognised here and answered with the recorded outcome. An incoming batch is stale exactly when ALL its correlation
/// ids were committed under its batch id; a batch carrying some new correlation id is admitted with the committed ones
/// stripped.
///
/// Bound of that recognition: this voter knows a committed submission for the window below, since its own start (the
/// ledger is in memory), and only for slots it applied or was told of by `BatchCommitted`. A voter without the entry may
/// queue and propose the retry; it takes a second slot only when a majority of the voters lacks the entry.
///
/// Bounded by the applied log, not by the ids it holds (#3284): the ledger remembers the correlation ids of its last
/// `capacity` records, and each correlation id is recognised for exactly the `capacity - 1` records that follow its own (a window of
/// `capacity` records including its own), whether or not its batch id is recorded again. A batch id that repeats
/// therefore holds at most the ids recorded under it in the window, never every id it was ever committed with, and
/// the total held is at most the correlation ids carried by `capacity` records. The window counts records, never wall
/// clock time, so two ledgers fed the same records hold the same entries.
///
/// A delivery delayed by `capacity` or more records is not recognised. NewBatch is not offline-buffered by the
/// transport, so its delay is bounded by the in-flight retry budget (about 5 s, `QuicTransportTuning` consensus retry,
/// 200 x 25 ms), which this window covers up to about 13k commits per second [unverified: under load; sized from the
/// retry budget, not measured].
///
/// Memory: about 457 bytes per correlation id was measured for the earlier per-batch-id layout only; the per-id
/// overhead of the current layout (record window slot, per-id sequence tag) is unmeasured [unverified: not measured].
/// The held total is at most the correlation ids carried by the last `capacity` records, once that many have been
/// committed. The ledger is NOT cleared by stop or reset (those clear the pending queue); that is harmless for
/// correctness because correlation ids are unique, but the memory stays held for the life of the engine.
///
/// #2045: the ledger is a function of the applied log. A voter records only the correlation ids a Decision carries,
/// never the ids it merged locally, so every replica that applied the same slots holds the same entries and refuses the
/// same late batches. A voter that skipped slots through a snapshot restore lacks their entries; the voters that have
/// them answer its proposal of such a batch with `BatchCommitted`, which it records here; such a record also occupies
/// a place in that voter's window, which already differs from the others by the skipped slots.
final class CommittedBatchLedger {
    static final int DEFAULT_CAPACITY = 65_536;

    private final int capacity;
    private final Map<Id, Map<CorrelationId, Committed>> committed = new HashMap<>();
    private final ArrayDeque<Recorded> window = new ArrayDeque<>();
    private long sequence;

    /// What is held for one correlation id: the position of its latest record and the outcome recorded there.
    private record Committed(long sequence, SubmissionOutcome outcome) {}

    /// One record of the window: the correlation ids recorded under `batchId` at position `sequence`.
    private record Recorded(long sequence, Id batchId, List<CorrelationId> correlationIds) {}

    CommittedBatchLedger(int capacity) {
        this.capacity = capacity;
    }

    synchronized Unit record(Id batchId, Iterable<CorrelationId> correlationIds, SubmissionOutcome outcome) {
        var ids = new ArrayList<CorrelationId>();
        var latest = new Committed(++sequence, outcome);

        correlationIds.forEach(ids::add);
        var entry = committed.computeIfAbsent(batchId, _ -> new HashMap<>());

        ids.forEach(id -> entry.merge(id, latest, CommittedBatchLedger::keepApplied));
        window.addLast(new Recorded(latest.sequence(), batchId, List.copyOf(ids)));
        trimToCapacity();

        return Unit.unit();
    }

    /// #4334: one id can be decided twice (a majority of voters lacked its entry), and the second decision is then refused. The first one was
    /// applied, so that outcome stands; only the position moves to the latest record.
    private static Committed keepApplied(Committed held, Committed latest) {
        return held.outcome()
                   .kind() == CommittedOutcome.APPLIED
               ? new Committed(latest.sequence(), held.outcome())
               : latest;
    }

    /// The part of `incoming` not yet committed: the batch itself when nothing of it was committed, the batch
    /// without its committed correlation ids when only some were, empty when all were.
    synchronized <C extends Command> Option<Batch<C>> unseen(Batch<C> incoming) {
        return Option.option(committed.get(incoming.id())).fold(() -> some(incoming),
                                                                known -> withoutCommitted(incoming, known.keySet()));
    }

    /// The correlation ids of `incoming` already committed under its batch id; empty when none are.
    synchronized Option<List<CorrelationId>> committedOf(Batch<?> incoming) {
        return Option.option(committed.get(incoming.id()))
                     .map(known -> incoming.correlationIds()
                                           .stream()
                                           .filter(known::containsKey)
                                           .toList())
                     .filter(ids -> !ids.isEmpty());
    }

    /// The outcome of the correlation ids of `incoming` already committed under its batch id; empty when none are.
    /// Ids recorded with different outcomes have no common one: [CommittedOutcome#UNKNOWN].
    synchronized Option<SubmissionOutcome> outcomeOf(Batch<?> incoming) {
        return Option.option(committed.get(incoming.id())).flatMap(known -> commonOutcome(incoming, known));
    }

    private static Option<SubmissionOutcome> commonOutcome(Batch<?> incoming, Map<CorrelationId, Committed> known) {
        return Option.from(incoming.correlationIds()
                                   .stream()
                                   .flatMap(id -> Option.option(known.get(id)).stream())
                                   .map(Committed::outcome)
                                   .reduce(CommittedBatchLedger::sameOrUnknown));
    }

    private static SubmissionOutcome sameOrUnknown(SubmissionOutcome first, SubmissionOutcome second) {
        return first.equals(second)
               ? first
               : SubmissionOutcome.unknown();
    }

    private static <C extends Command> Option<Batch<C>> withoutCommitted(Batch<C> incoming, Set<CorrelationId> known) {
        var remaining = incoming.correlationIds().stream().filter(id -> !known.contains(id)).toList();

        return remaining.isEmpty()
               ? none()
               : some(new Batch<>(incoming.id(), remaining, incoming.timestamp(), incoming.commands()));
    }

    synchronized int sizeForTesting() {
        return committed.size();
    }

    /// The correlation ids held across all batch ids: the quantity #3284 bounds.
    synchronized int correlationCountForTesting() {
        return committed.values()
                        .stream()
                        .mapToInt(Map::size)
                        .sum();
    }

    /// A deep copy of the held entries with their record positions, for comparing two ledgers.
    synchronized Map<Id, Map<CorrelationId, Long>> stateForTesting() {
        var copy = new HashMap<Id, Map<CorrelationId, Long>>();

        committed.forEach((id, entry) -> copy.put(id, positions(entry)));

        return copy;
    }

    private static Map<CorrelationId, Long> positions(Map<CorrelationId, Committed> entry) {
        return entry.entrySet()
                    .stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                          held -> held.getValue()
                                                                      .sequence()));
    }

    private void trimToCapacity() {
        while (window.size() > capacity) {
            expire(window.removeFirst());
        }
    }

    /// Forgets the ids of the oldest record, except where the same id was recorded again later under that batch id.
    private void expire(Recorded oldest) {
        Option.option(committed.get(oldest.batchId())).onPresent(entry -> forget(oldest, entry));
    }

    private void forget(Recorded oldest, Map<CorrelationId, Committed> entry) {
        oldest.correlationIds().forEach(id -> forgetAt(oldest.sequence(), id, entry));
        if (entry.isEmpty()) {
            committed.remove(oldest.batchId());
        }
    }

    private static void forgetAt(long sequence, CorrelationId id, Map<CorrelationId, Committed> entry) {
        Option.option(entry.get(id))
              .filter(held -> held.sequence() == sequence)
              .onPresent(held -> entry.remove(id, held));
    }
}
