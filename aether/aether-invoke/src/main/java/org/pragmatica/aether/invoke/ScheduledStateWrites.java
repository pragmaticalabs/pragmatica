// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.pragmatica.aether.invoke.ScheduledTaskClaims.OwnRun;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskStateValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The outcome-row writes of one node (#3857), its scheduler's fires and its manual runs alike: nothing else on the node writes
/// such a row. One at a time per row, each built on the COMMITTED row, read from the store, as it is after the previous one
/// settled. What waits is the change, not a row, so nothing committed meanwhile (a late answer, another
/// writer's run) is overwritten from memory. The next write starts when the promise of the one in flight settles, however it
/// settles.
///
/// **Merging.** When a write settles, the changes waiting for that row are applied in order and go out as one write. The
/// applier refuses a row bound to a claim that is no longer the committed one, and refuses it whole, so only neighbours with
/// the same binding are merged: a refused fire never takes a skipped tick or a clean-up with it. Fires whose claims this
/// scheduler took one directly after the other count as one binding and go out under the newest of them ([OwnRun]); while a
/// next claim is in flight they wait for its answer. Changes are applied in the order the fires settled, which is the order
/// they ran, so an earlier fire never replaces the last result of a later one, only the counters add up. A late answer is a
/// compare-and-set of its own and is not merged.
///
/// **Lost writes.** A write that times out, is not accepted or is refused is not repeated: its runs and skips may be missing
/// from the task's counters. The observer is told of every lost write, the log once per row until a write of it lands again.
///
/// Accepted limits: a write in flight from another node, or one of this scheduler's own that timed out and is committed later,
/// can still replace the row; an own write applied after this scheduler's next claim of the task is committed is refused and
/// counted as lost.
final class ScheduledStateWrites {
    private static final Logger log = LoggerFactory.getLogger(ScheduledStateWrites.class);

    enum LostWrite implements Cause {
        REFUSED("refused: the claim it was made under is no longer the committed one"),
        STOPPED("not written: the scheduler stopped");
        private final String message;
        LostWrite(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    private sealed interface Entry {
        /// `answer` settles as the write that carried the change did.
        record Change(Option<OwnRun> claims,
                      UnaryOperator<Option<ScheduledTaskStateValue>> change,
                      Promise<Unit> answer) implements Entry {
            static Change change(Option<OwnRun> claims, UnaryOperator<Option<ScheduledTaskStateValue>> change) {
                return new Change(claims, change, Promise.promise());
            }
        }

        record LateAnswer(Supplier<Promise<Unit>> attempt) implements Entry {}
    }

    private final Function<KVCommand<AetherKey>, Promise<Unit>> writer;
    private final Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> committed;
    private final ScheduledTaskClaims claims;
    private final ScheduledFireObserver observer;
    private final Map<ScheduledTaskStateKey, List<Entry>> waiting = new ConcurrentHashMap<>();
    private final Set<ScheduledTaskStateKey> writing = ConcurrentHashMap.newKeySet();
    /// The rows whose last write was lost and logged.
    private final Set<ScheduledTaskStateKey> losing = ConcurrentHashMap.newKeySet();
    private volatile boolean stopped;

    ScheduledStateWrites(Function<KVCommand<AetherKey>, Promise<Unit>> writer,
                         Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> committed,
                         ScheduledTaskClaims claims,
                         ScheduledFireObserver observer) {
        this.writer = writer;
        this.committed = committed;
        this.claims = claims;
        this.observer = observer;
    }

    /// Queues a change of the row. `claims` is the binding of a SINGLE-mode fire's outcome, none for a write made under no
    /// claim. A change that returns its argument unchanged writes nothing.
    @Contract
    void submit(ScheduledTaskStateKey key,
                Option<OwnRun> claims,
                UnaryOperator<Option<ScheduledTaskStateValue>> change) {
        enqueue(key, Entry.Change.change(claims, change));
    }

    /// Queues a change as [#submit] does. The promise settles as the write that carried it did: it landed (or changed nothing),
    /// it was lost, or the scheduler stopped before it was written.
    Promise<Unit> submitAnswered(ScheduledTaskStateKey key,
                                 Option<OwnRun> claims,
                                 UnaryOperator<Option<ScheduledTaskStateValue>> change) {
        var entry = Entry.Change.change(claims, change);

        enqueue(key, entry);

        return entry.answer();
    }

    /// Queues a late answer: `attempt` runs once what was queued before it has settled.
    @Contract
    void submitLate(ScheduledTaskStateKey key, Supplier<Promise<Unit>> attempt) {
        enqueue(key, new Entry.LateAnswer(attempt));
    }

    /// The scheduler stopped: what waits is dropped, what is in flight settles on its own.
    @Contract
    void stop() {
        stopped = true;
        waiting.keySet().forEach(this::dropWaiting);
    }

    @Contract
    private void dropWaiting(ScheduledTaskStateKey key) {
        Option.option(waiting.remove(key)).onPresent(entries -> answer(entries, LostWrite.STOPPED.result()));
    }

    @Contract
    private static void answer(List<Entry> entries, Result<Unit> result) {
        entries.stream()
               .filter(Entry.Change.class::isInstance)
               .map(Entry.Change.class::cast)
               .forEach(change -> change.answer()
                                        .resolve(result));
    }

    /// Rows with a write in flight or waiting (test seam).
    int pendingRowCount() {
        var pending = ConcurrentHashMap.<ScheduledTaskStateKey> newKeySet();

        pending.addAll(waiting.keySet());
        pending.addAll(writing);

        return pending.size();
    }

    /// Changes of this row waiting for the write in flight (test seam).
    int waitingFor(ScheduledTaskStateKey key) {
        return waiting.getOrDefault(key,
                                    List.of())
                      .size();
    }

    @Contract
    private void enqueue(ScheduledTaskStateKey key, Entry entry) {
        if (stopped) {
            answer(List.of(entry), LostWrite.STOPPED.result());
        } else {
            waiting.merge(key, List.of(entry), ScheduledStateWrites::joined);
            writeNext(key);
        }
    }

    private static List<Entry> joined(List<Entry> before, List<Entry> added) {
        var all = new ArrayList<>(before);

        all.addAll(added);

        return List.copyOf(all);
    }

    @Contract
    private void writeNext(ScheduledTaskStateKey key) {
        if (waiting.containsKey(key) && writing.add(key)) {
            write(key, take(key));
        }
    }

    @Contract
    private void settled(ScheduledTaskStateKey key) {
        writing.remove(key);
        writeNext(key);
    }

    /// Only the holder of `writing` takes entries, everyone else appends, so the batch is still the head when it is removed.
    private List<Entry> take(ScheduledTaskStateKey key) {
        var batch = mergeable(waiting.getOrDefault(key, List.of()));

        waiting.computeIfPresent(key, (_, entries) -> withoutHead(entries, batch.size()));

        return batch;
    }

    @NullReturn
    private static List<Entry> withoutHead(List<Entry> entries, int count) {
        return entries.size() > count
               ? List.copyOf(entries.subList(count, entries.size()))
               : null;
    }

    private static List<Entry> mergeable(List<Entry> entries) {
        return entries.isEmpty() || entries.getFirst() instanceof Entry.LateAnswer
               ? entries.stream()
                        .limit(1)
                        .toList()
               : entries.stream()
                        .takeWhile(entry -> sameBinding(entries.getFirst(),
                                                        entry))
                        .toList();
    }

    private static boolean sameBinding(Entry first, Entry next) {
        return first instanceof Entry.Change one
               && next instanceof Entry.Change other
               && one.claims()
                     .equals(other.claims());
    }

    @Contract
    private void write(ScheduledTaskStateKey key, List<Entry> batch) {
        if (batch.isEmpty()) {
            settled(key);
        } else {
            switch (batch.getFirst()) {
                case Entry.LateAnswer late -> late.attempt().get().onResult(result -> finished(key, batch, result));
                case Entry.Change first -> onceClaimAnswered(first.claims(),
                                                             () -> writeChanged(key, first.claims(), batch));
            }
        }
    }

    /// Runs `write` once no own claim of the task is in flight, at once for a write bound to none.
    @Contract
    private void onceClaimAnswered(Option<OwnRun> binding, Runnable write) {
        binding.map(claims::claimAnswered).or(Promise.unitPromise()).onResultRun(write);
    }

    @Contract
    private void writeChanged(ScheduledTaskStateKey key, Option<OwnRun> binding, List<Entry> batch) {
        var base = committed.apply(key);
        var token = binding.map(OwnRun::newestToken);

        changed(base,
                unlessStopped(batch)).filter(row -> !base.equals(Option.some(row)))
               .map(row -> row.boundTo(token))
               .onPresent(row -> put(key, batch, row, binding, token))
               .onEmpty(() -> unwritten(key, batch));
    }

    /// Nothing to write: the changes left the row as it is, or the scheduler stopped.
    @Contract
    private void unwritten(ScheduledTaskStateKey key, List<Entry> batch) {
        answer(batch,
               stopped
               ? LostWrite.STOPPED.result()
               : Result.unitResult());
        settled(key);
    }

    /// A scheduler that stopped while the batch waited for a claim's answer writes nothing.
    private List<Entry> unlessStopped(List<Entry> batch) {
        return stopped
               ? List.of()
               : batch;
    }

    private static Option<ScheduledTaskStateValue> changed(Option<ScheduledTaskStateValue> base, List<Entry> batch) {
        var row = base;

        for (var entry : batch) {
            row = entry instanceof Entry.Change change
                  ? change.change().apply(row)
                  : row;
        }

        return row;
    }

    @Contract
    private void put(ScheduledTaskStateKey key,
                     List<Entry> batch,
                     ScheduledTaskStateValue row,
                     Option<OwnRun> binding,
                     Option<String> token) {
        writer.apply(new KVCommand.Put<>(key, row))
              .onResult(result -> finished(key,
                                           batch,
                                           result.flatMap(_ -> admitted(key, row, binding, token))));
    }

    /// The applier says nothing about a refusal, so a bound write is confirmed by reading back: the row is there, or the
    /// claim it was made under is still the committed one and so was when the write was applied. If both have moved on it
    /// is reported as lost, though it may have landed and been replaced.
    private Result<Unit> admitted(ScheduledTaskStateKey key,
                                  ScheduledTaskStateValue row,
                                  Option<OwnRun> binding,
                                  Option<String> token) {
        var landed = binding.isEmpty() || committed.apply(key).equals(Option.some(row)) || stillClaimed(binding, token);

        return landed
               ? Result.unitResult()
               : LostWrite.REFUSED.result();
    }

    private boolean stillClaimed(Option<OwnRun> binding, Option<String> token) {
        return binding.flatMap(run -> token.filter(name -> claims.isCommitted(run, name)))
                      .isPresent();
    }

    /// FER (degrade forward = the task's counters miss what the write carried): a lost write is reported, not repeated, since
    /// one that timed out may still be committed and would then count twice. Mechanism: the next change is built on the
    /// committed row, so nothing else is lost with it.
    @Contract
    private void finished(ScheduledTaskStateKey key, List<Entry> batch, Result<Unit> result) {
        result.onSuccess(_ -> losing.remove(key)).onFailure(cause -> lost(key, cause));
        answer(batch, result);
        settled(key);
    }

    @Contract
    private void lost(ScheduledTaskStateKey key, Cause cause) {
        observer.onStateWriteLost(key);
        if (losing.add(key)) {
            log.warn("Scheduled task state {}: a write was lost, the task's counters may miss a run or a skipped tick (further"
                    + " lost writes are counted, not logged, until one lands): {}",
                     key,
                     cause.message());
        }
    }
}
