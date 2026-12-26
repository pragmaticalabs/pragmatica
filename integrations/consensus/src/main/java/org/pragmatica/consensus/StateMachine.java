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
package org.pragmatica.consensus;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.serialization.Codec;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.IdGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Replicated state machine interface.
/// Implementations must ensure deterministic command execution.
///
/// The state machine is batch-oriented: consensus operates on [Batch] values, and
/// [#process(Batch)] is the single command-application entry point. Batch identity and
/// creation are centralized here via [#createBatch(List)] and [#merge(Batch, Batch)]: every
/// submission has its own batch id, and that id is the same on every node the batch reaches.
///
/// @param <C> Command type
public interface StateMachine<C extends Command> {
    Logger log = LoggerFactory.getLogger(StateMachine.class);

    /// Process a batch of commands in order and update the machine's state.
    /// Each command must be immutable and its execution must be deterministic.
    ///
    /// @param batch The batch of commands to process
    /// @return The results of processing each command, in order
    <R> List<R> process(Batch<C> batch);

    /// Apply a committed batch and atomically publish its global next-slot revision.
    /// Implementations exposing snapshots to concurrent readers override this under their state lock.
    default <R> List<R> processCommitted(Batch<C> batch, long nextSlot) {
        return process(batch);
    }

    /// Atomically restore snapshot content and its global next-slot revision.
    default Result<Unit> restoreCommittedSnapshot(byte[] snapshot, long nextSlot) {
        return restoreSnapshot(snapshot);
    }

    /// Told by the engine that every slot below `nextSlot` is complete, after EVERY completed slot, including a V0 or empty one that never
    /// reaches [#processCommitted], and after a state restore. It lets a state machine publish the engine's phase frontier as its own
    /// revision, so every core's revision is its engine phase. Must not throw and must be idempotent: it follows `processCommitted` for
    /// the same slot. Default no-op.
    default Unit onPhaseCompleted(long nextSlot) {
        return Unit.unit();
    }

    /// Told by the engine's restore path that it adopted `nextSlot` as its phase frontier: after a snapshot install it is
    /// `max(currentPhase, snapshot phase)`, and after an empty snapshot it is the source's phase over content the restore did not touch.
    /// Unlike [#onPhaseCompleted], the slots below `nextSlot` were not necessarily applied here, so a state machine that labels its content
    /// with the revision records that the label may now run ahead of the content (#3274). Must not throw and must be idempotent. Default:
    /// [#onPhaseCompleted].
    default Unit onPhaseAdopted(long nextSlot) {
        return onPhaseCompleted(nextSlot);
    }

    /// Create a snapshot of the current state machine state.
    /// The snapshot should be serializable and capture the complete state.
    ///
    /// @return A Result containing the serialized state snapshot
    Result<byte[]> makeSnapshot();

    /// Restore the machine's state from a snapshot.
    /// This should completely replace the current state with the state from the snapshot.
    ///
    /// SILENT install (cluster-topology-overhaul §5.8, AMENDED 2026-06-11): restoring a snapshot
    /// installs the synced state WITHOUT firing any notifications. Notification delivery is
    /// deferred to [#replayNotifications()], which the engine calls AFTER it has become ACTIVE.
    /// This buys the invariant "a KV notification implies the engine is ACTIVE" structurally —
    /// no consumer ever checks activation status.
    ///
    /// @return A Result indicating success or failure
    Result<Unit> restoreSnapshot(byte[] snapshot);

    /// Replay the current state as a notification burst — the `sync → activate → replay` step
    /// (cluster-topology-overhaul §5.8, AMENDED 2026-06-11). Called by the engine as the FIRST
    /// work on the apply path once it is ACTIVE, with live applies queued strictly behind it, so
    /// consumers observe a totally-ordered "world-as-of-N, then N+1 onward" stream.
    ///
    /// First replay after a SILENT install fires one synthetic put per key. A mid-life install on
    /// an already-replayed machine does DIFF-replay (puts for new/changed keys, removes for
    /// vanished ones) against the previously-replayed view. Replay is NOTIFICATION SYNTHESIS ONLY
    /// — it MUST NOT re-apply commands or mutate storage (the H4 `LeaderKey` fence must never see
    /// replay as a competing write). Default no-op for state machines that have no notification
    /// surface.
    default Unit replayNotifications() {
        return Unit.unit();
    }

    /// Completes a committed write's apply promise with `value`. Called by the engine right after [#processCommitted]
    /// returned, on the applying thread. A state machine that delivers notifications asynchronously completes it only
    /// after the notifications of that batch are delivered, so a caller that reads after the promise resolves reads its
    /// own write in every subscriber's view (P3, KVStore dispatcher design §3.3); the engine learns nothing about how.
    /// Default: at once, on the calling thread.
    default <T> Unit completeAfterDelivery(Promise<T> promise, T value) {
        promise.succeed(value);

        return Unit.unit();
    }

    /// Told by the engine that a step outside [#processCommitted] threw while it installed a voter change (#4775): the change is
    /// decided, but not every subscriber took it, so this node must not go on. A state machine whose host can stop the node stops it
    /// the same way as for a throw in its own apply. The engine rethrows after this call. Default: an ERROR line, no node to stop.
    default Unit stopOwner(String step, Throwable cause) {
        log.error("Failure at {} with no node to stop", step, cause);

        return Unit.unit();
    }

    /// Reset state machine to its initial state.
    Unit reset();

    /// The serializer this state machine uses for snapshot serialization. The capability is
    /// intrinsic to being a `StateMachine` (its `makeSnapshot`/`restoreSnapshot` API already
    /// implies it serializes); [#createBatch(List)] reuses it to encode the commands that go
    /// into the batch id, via the same on-the-wire `@Codec` encoding.
    Serializer serializer();

    /// Single creation point for command batches. Each call is a new submission with its own
    /// batch id, also when the commands equal those of another batch: a request must complete
    /// only with a slot decided after it was submitted (#4333). See [Batch#create(Serializer, List)].
    default Batch<C> createBatch(List<C> commands) {
        return Batch.create(serializer(), commands);
    }

    /// The batch of the submission `submissionId`: a retry with the same id and the same commands gives the same batch id
    /// (#4333). See [Batch#create(Serializer, CorrelationId, List)].
    default Batch<C> createBatch(CorrelationId submissionId, List<C> commands) {
        return Batch.create(serializer(), submissionId, commands);
    }

    /// Merges two batches that share the same id. Combines their distinct correlationIds
    /// (this batch's first, then the other's) and keeps the earliest timestamp; the id and
    /// commands of the first batch are retained.
    ///
    /// Two batches with the same id are copies of one submission, delivered more than once, so
    /// they carry the same commands and merging them changes nothing but the timestamp.
    /// Differing ids indicate a programming error and are rejected.
    @SuppressWarnings("JBCT-EX-01")  // throws on differing ids (a programming error), not a Result
    default Batch<C> merge(Batch<C> a, Batch<C> b) {
        if (!a.id().equals(b.id())) {
            log.error("Cannot merge batches with different ids: {} vs {}", a.id(), b.id());

            throw new IllegalArgumentException("Cannot merge batches with different ids: " + a.id() + " vs " + b.id());
        }

        var merged = Stream.concat(a.correlationIds().stream(),
                                   b.correlationIds().stream()).distinct().toList();
        var earliestTimestamp = Math.min(a.timestamp(), b.timestamp());

        return new Batch<>(a.id(), merged, earliestTimestamp, a.commands());
    }

    /// Represents a proposal value (batch of commands) in the consensus protocol.
    /// The [Id] names one submission (submission id and a short hash of the commands): copies of a
    /// batch that reach a node more than once share it, separate submissions never do.
    ///
    /// @param <C> Command type
    @Codec
    record Batch<C extends Command>(Id id, List<CorrelationId> correlationIds, long timestamp, List<C> commands) implements Comparable<Batch<C>> {
        private static final int SHORT_HASH_BYTES = 8;

        public Batch {
            commands = List.copyOf(commands);
            correlationIds = List.copyOf(correlationIds);
        }

        @Override
        public int compareTo(Batch<C> o) {
            var timestampCompare = Long.compare(timestamp, o.timestamp);

            if (timestampCompare != 0) {
                return timestampCompare;
            }

            return id.id()
                     .compareTo(o.id.id());
        }

        /// A new submission of `commands`: mints the submission id.
        public static <C extends Command> Batch<C> create(Serializer serializer, List<C> commands) {
            return create(serializer, CorrelationId.randomCorrelationId(), commands);
        }

        /// The batch of the submission `submissionId`. The same submission id with the same commands gives the same batch id, a different
        /// submission id or a changed command gives another. The commands' encoding must be deterministic for that (no `Map`/`Set`
        /// iteration order or identity in command fields). Encoding here also refuses a command that cannot be encoded before it is queued.
        public static <C extends Command> Batch<C> create(Serializer serializer,
                                                          CorrelationId submissionId,
                                                          List<C> commands) {
            // Route through the validating Id factory rather than `new Id(...)` (JBCT-VO-02).
            // The argument is never blank, so validation always succeeds; the `randomId` fallback is
            // unreachable and exists only to satisfy the bare-Batch return.
            //
            // The submission id comes first because a voter proposes its lowest pending batch id: ids
            // minted by `randomCorrelationId` sort by time, so an older submission is proposed before a
            // newer one, whatever their commands, and a retry under the same submission id keeps its place.
            // This is a preference, not a guarantee: a voter that never received the older batch, or clocks
            // that differ by more than the gap between two submissions, can still reorder them.
            var batchId = Id.id("batch-" + submissionId.id() + "-" + shortHash(serializer.encode(commands))).or(Id.randomId());

            return new Batch<>(batchId, List.of(submissionId), System.nanoTime(), commands);
        }

        /// The first 8 bytes of the SHA-256 of the encoded commands, lowercase hex: it only has to tell apart
        /// command lists sent under one submission id. A fresh `MessageDigest` per call (the instance is not
        /// thread-safe); cheap, runs on the caller thread.
        private static String shortHash(byte[] encodedCommands) {
            return HexFormat.of().formatHex(sha256().digest(encodedCommands), 0, SHORT_HASH_BYTES);
        }

        @SuppressWarnings("JBCT-EX-01")  // SHA-256 is a JVM-mandated algorithm (always present); the
        private static MessageDigest sha256() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 not available", e);
            }
        }

        public static <C extends Command> Batch<C> emptyBatch() {
            return new Batch<>(Id.emptyId(),
                               List.of(CorrelationId.emptyCorrelationId()),
                               System.nanoTime(),
                               List.of());
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;

            if (! (o instanceof Batch<?> batch)) return false;

            return id.equals(batch.id);
        }

        public boolean isNotEmpty() {
            return ! commands.isEmpty();
        }

        /// Unique identifier for a command batch.
        @Codec
        public record Id(String id) implements Comparable<Id> {
            public static Result<Id> id(String id) {
                return Verify.ensure(id, Verify.Is::notBlank).map(Id::new);
            }

            public static Id randomId() {
                return new Id(IdGenerator.generate("batch"));
            }

            public static Id emptyId() {
                return new Id("empty");
            }

            @Override
            public int compareTo(Id o) {
                return id.compareTo(o.id);
            }
        }
    }
}
