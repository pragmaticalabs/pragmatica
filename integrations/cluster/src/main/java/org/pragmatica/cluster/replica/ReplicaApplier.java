// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.replica;

import java.util.ArrayList;
import java.util.List;

import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaEntries;
import org.pragmatica.cluster.state.kvstore.AnchorPair;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.TerminalOperation;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.ULID;


/// The replica side of the feed (I-W4): applies the entries of ONE subscription to the local store and tracks the [ReplicaPosition].
///
/// An entry is applied iff its tag equals the followed tag, `from <= applied` (the chain is contiguous) and, for live messages, `subSeq` follows
/// the previous one. The writes go through [KVStore#applyEffects] and nowhere else; the `slot < applied` skip lives there, once, and this class
/// relies on it. Only entries move `applied`: a heartbeat never does, it only passes its `subSeq` through [#sequence].
///
/// Subscribe first, snapshot second (D4): between [#beginBuffering] and [#install] live messages are held in a bounded buffer and replayed after
/// the snapshot. Confined to the client's serial executor; [#position] is safe to read from any thread.
public final class ReplicaApplier<K extends StructuredKey, V> {
    /// What one message did. Everything but `APPLIED` and `BUFFERED` abandons the subscription; `DISCARD_POSITION`, `OVERFLOW` and `REJECTED`
    /// also make the held position unusable.
    public enum Step {
        APPLIED,
        BUFFERED,
        GAP,
        DISCARD_POSITION,
        OVERFLOW,
        REJECTED
    }

    /// The refusal of [#admits]: the offered snapshot `(tag, revision)` is below the held `(held, applied)` within one lineage.
    public record SnapshotBehind(IncarnationTag tag, long revision, IncarnationTag held, long applied) implements Cause {
        public static SnapshotBehind snapshotBehind(IncarnationTag tag,
                                                    long revision,
                                                    IncarnationTag held,
                                                    long applied) {
            return new SnapshotBehind(tag, revision, held, applied);
        }

        @Override
        public String message() {
            return "snapshot of " + tag
                 + " at revision " + revision
                 + " is below the held " + held
                 + " at applied revision " + applied
                 + " in the same lineage; refused until a source serves at or above it (the lagging core catches up) or the worker restarts";
        }
    }

    private static final int MESSAGE_OVERHEAD_BYTES = 64;
    private static final int EFFECT_BYTES = 320;

    private final KVStore<K, V> store;
    private final long bufferLimitBytes;
    private final SubmissionIds submissionIds;
    private final List<ReplicaEntries> buffer = new ArrayList<>();
    private volatile ReplicaPosition position = ReplicaPosition.none();
    private IncarnationTag followed = IncarnationTag.NONE;
    private boolean buffering;
    private long lastSubSeq;
    private long bufferedBytes;

    private ReplicaApplier(KVStore<K, V> store, long bufferLimitBytes, SubmissionIds submissionIds) {
        this.store = store;
        this.bufferLimitBytes = bufferLimitBytes;
        this.submissionIds = submissionIds;
    }

    /// `submissionIds` is the source the node of this replica mints from: it is raised above every stamp the feed brings (#4334).
    public static <K extends StructuredKey, V> ReplicaApplier<K, V> replicaApplier(KVStore<K, V> store,
                                                                                   long bufferLimitBytes,
                                                                                   SubmissionIds submissionIds) {
        return new ReplicaApplier<>(store, bufferLimitBytes, submissionIds);
    }

    public ReplicaPosition position() {
        return position;
    }

    public long bufferedBytes() {
        return bufferedBytes;
    }

    /// The followed history is unusable: forget it. The store keeps its content (a reader keeps its last state); the next install replaces it.
    public ReplicaPosition discardPosition() {
        position = ReplicaPosition.none();

        return position;
    }

    /// A new subscription whose live messages wait for a snapshot.
    public Unit beginBuffering() {
        resetSequence();
        buffering = true;

        return Unit.unit();
    }

    /// A new subscription that resumes the held position: live messages apply at once.
    public Unit beginLive() {
        resetSequence();
        buffering = false;

        return Unit.unit();
    }

    private void resetSequence() {
        buffer.clear();
        bufferedBytes = 0L;
        lastSubSeq = 0L;
    }

    /// The subscription's sequence check, shared by entries and heartbeats: live messages (`subSeq > 0`) must arrive as 1, 2, 3, ...
    public Step sequence(long subSeq) {
        if (subSeq == 0L) {
            return Step.APPLIED;
        }

        if (subSeq != lastSubSeq + 1) {
            return Step.GAP;
        }

        lastSubSeq = subSeq;

        return Step.APPLIED;
    }

    /// One `ReplicaEntries` message. Catch-up messages (`subSeq == 0`) apply at once; live messages are sequence-checked, then applied or, while
    /// a snapshot is pending, buffered. The mint floor is raised first (#4334), whatever becomes of the message: a handler told of a value
    /// already mints above its stamp.
    public Step accept(ReplicaEntries message) {
        message.entries().forEach(entry -> entry.stamp()
                                                .onPresent(submissionIds::raiseTo));
        var sequenced = sequence(message.subSeq());

        if (sequenced != Step.APPLIED) {
            return sequenced;
        }

        return buffering && message.subSeq() > 0L
               ? hold(message)
               : applyAll(message);
    }

    private Step hold(ReplicaEntries message) {
        bufferedBytes += weightOf(message);
        if (bufferedBytes > bufferLimitBytes) {
            buffering = false;
            resetSequence();

            return Step.OVERFLOW;
        }

        buffer.add(message);

        return Step.BUFFERED;
    }

    private static long weightOf(ReplicaEntries message) {
        return message.entries()
                      .stream()
                      .mapToLong(entry -> MESSAGE_OVERHEAD_BYTES + (long) entry.effects()
                                                                               .size() * EFFECT_BYTES)
                      .sum() + MESSAGE_OVERHEAD_BYTES;
    }

    private Step applyAll(ReplicaEntries message) {
        for (var entry : message.entries()) {
            var step = applyEntry(entry);

            if (step != Step.APPLIED) {
                return step;
            }
        }

        return Step.APPLIED;
    }

    private Step applyEntry(ReplicaEntry entry) {
        var held = position;

        if (!held.isHeld() || !entry.tag().matches(held.tag())) {
            return Step.DISCARD_POSITION;
        }

        if (entry.from() > store.committedRevision()) {
            return Step.GAP;
        }

        var before = store.committedRevision();

        return store.applyEffects(entry)
                    .fold(_ -> Step.REJECTED,
                          _ -> record(held, entry, before));
    }

    /// The entry was applied or skipped as already applied (`slot < before`); only a newly applied effect entry joins the anchor.
    private Step record(ReplicaPosition held, ReplicaEntry entry, long before) {
        var applied = store.committedRevision();

        position = entry.isMarker() || entry.slot() < before
                   ? held.movedTo(applied)
                   : held.advancedBy(applied,
                                     new AnchorPair(entry.slot(), entry.batchId()));

        return Step.APPLIED;
    }

    /// Installs the filtered snapshot (`restoreCommittedSnapshot`, then the diff replay), makes `(tag, revision, anchor)` the position,
    /// replays the buffered live messages in order, and returns only once every notification the install enqueued is delivered (KVStore
    /// dispatcher design §3.3: the replica path sequences on `awaitDelivered` as the engine's apply path does), so whatever the client does
    /// next (readiness, going live) follows the handlers' view of the install. A failed install changes nothing about the position; a store
    /// closed during the wait fails the install with the store's outcome-unknown cause. Whether a snapshot may install at all is [#admits],
    /// which the client asks on the snapshot's first chunk; this method does not ask again. The mint floor is raised to `highestStamp` first, as
    /// in [#accept].
    public Result<Step> install(byte[] bytes,
                                IncarnationTag tag,
                                long revision,
                                List<AnchorPair> anchor,
                                ULID highestStamp) {
        submissionIds.raiseTo(highestStamp);

        return store.restoreReplicaSnapshot(bytes, revision, highestStamp)
                    .map(_ -> adopt(tag, revision, anchor))
                    .map(_ -> drainBuffer())
                    .flatMap(this::afterDelivery);
    }

    /// The order rule (#3359), held here and nowhere else: within one lineage a replica's content never moves down in `(incarnation, revision)`.
    /// A snapshot of an older incarnation of the lineage the store's content belongs to, or of that same incarnation below the applied revision,
    /// fails with [SnapshotBehind] (a lagging source's older state: installing it would regress every key and notify the difference as ordinary
    /// puts and removes). Between lineages there is no order, nor between two incarnations of one number with different ids, and while nothing is
    /// followed ([IncarnationTag#NONE]) there is nothing to order against: all of these are admitted. The followed tag survives
    /// [#discardPosition], so the rule also holds after every path that makes the position unusable (`AHEAD`, `INCARNATION_MISMATCH`, `EVICTED`,
    /// a rejected entry, an abandoned transfer, an overflow).
    public Result<Unit> admits(IncarnationTag tag, long revision) {
        return isBelowHeld(tag, revision)
               ? SnapshotBehind.snapshotBehind(tag,
                                               revision,
                                               followed,
                                               store.committedRevision())
                               .result()
               : Result.unitResult();
    }

    private boolean isBelowHeld(IncarnationTag tag, long revision) {
        return ! followed.isNone()
               && followed.lineageId()
                          .equals(tag.lineageId())
               && (tag.incarnation() < followed.incarnation() || followed.matches(tag) && revision < store.committedRevision());
    }

    private Result<Step> afterDelivery(Step drained) {
        return store.deliversOnDispatcherThread()
               ? awaitDelivery(drained)
               : Result.success(drained);
    }

    /// Blocks the client's serial executor, as the snapshot replay in [#adopt] already does (design §3.7): the client's state is confined to
    /// that executor, so the wait cannot be parked without letting its next step overtake the delivery.
    @TerminalOperation
    private Result<Step> awaitDelivery(Step drained) {
        return store.awaitDelivered(store.enqueuedSeq())
                    .await()
                    .map(_ -> drained);
    }

    private Unit adopt(IncarnationTag tag, long revision, List<AnchorPair> anchor) {
        store.replayNotifications();
        followed = tag;
        position = ReplicaPosition.replicaPosition(tag, revision, anchor);

        return Unit.unit();
    }

    private Step drainBuffer() {
        var held = List.copyOf(buffer);

        buffer.clear();
        bufferedBytes = 0L;
        buffering = false;
        for (var message : held) {
            var step = applyAll(message);

            if (step != Step.APPLIED) {
                return step;
            }
        }

        return Step.APPLIED;
    }
}
