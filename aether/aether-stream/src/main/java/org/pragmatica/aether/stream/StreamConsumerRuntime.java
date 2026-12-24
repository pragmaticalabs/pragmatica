// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;

import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.stream.consumer.TransactionalCursorCommit;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


public interface StreamConsumerRuntime extends AutoCloseable {
    /// Narrowed from [`AutoCloseable#close`] so callers need no exception handling (#642) — the
    /// implementation signals nothing through exceptions, and `AetherNode.stop()` has to be able to
    /// call it from a plain statement. `void` is the JDK's contract here, not a choice, hence
    /// [`Contract`].
    ///
    /// After [#flushCursors] this only detaches what is left: it commits nothing and waits for nothing. Without one,
    /// closing flushes every consumer's cursor before removing push listeners; each flush first waits, up to
    /// one second, for a delivery in flight to advance the cursor, so an event whose handler completed is not
    /// redelivered (#1403). That flush is
    /// `ConsumerCursorStore.commit(...)` — a `Promise<CommitOutcome>` consensus write that can fail, or simply
    /// not settle before shutdown needs to proceed. #654: the batch of final commits is bound-await
    /// for up to 5 seconds so a wedged or slow write cannot hold node stop; a commit that has not
    /// settled within the bound counts as failed for THIS shutdown even if it later succeeds. Every
    /// failure — settled or bound-expired — is counted in [#cursorCommitFailureCount] and, while the
    /// consumer stays attached, visible on [SubscriptionSnapshot#lastCursorCommitFailure]. A store
    /// composed of sub-stages (#654 round 2, e.g. the node's cluster-aware store chaining a consensus
    /// checkpoint publish onto the local write) may recover an inner failure rather than fail
    /// `commit(...)` itself, reporting it as that commit's `LocalOnly` outcome (#1239) — that case is
    /// logged by the STORE at its own level, not here, but is
    /// still folded into the same counter/detail, prefixed `checkpoint publish:` to distinguish it from
    /// a `local commit:` failure, which this runtime logs at ERROR (consumer group, stream, partition,
    /// cause) directly. **Redelivery contract**: a consumer whose final flush failed or did not settle
    /// resumes, on its next attach, from its LAST COMMITTED offset [mechanism: `loadCursorAndStart`
    /// unconditionally fetches and applies the last committed offset before starting delivery] and
    /// redelivers every event since — consumers must be idempotent. On failover to another node it
    /// resumes instead from the last CONSENSUS-PUBLISHED checkpoint, since the outgoing node's local
    /// cursor is unreadable elsewhere — a lost publish means redelivery from that older point (#488,
    /// #654 round 2). Operator recovery: none needed for one failure at one shutdown — that is ordinary
    /// at-least-once behavior; a sustained rise in [#cursorCommitFailureCount] across restarts, rather
    /// than an isolated one, is the signal worth investigating (consensus write path health).
    ///
    /// Ordering is load-bearing (#488): call this while the partition manager is still open and the
    /// cluster node still up, or the cursor write races shutdown and the listener removal — which
    /// resolves through `partitionBuffer` — silently no-ops.
    @Contract
    @Override
    void close();

    /// #4259: the first half of [#close], for an orderly node stop: it runs before the router quiesce, while this node can still
    /// learn each commit's outcome, which [#close] runs too late for. Every consumer stops taking events and new subscriptions are refused, then each cursor is committed once; a
    /// later [#unsubscribe] or [#close] does not commit it again. The consumers stay registered until then. The returned promise never
    /// fails and settles within `bound`: a commit still open at the bound is counted in [#cursorCommitFailureCount] and logged, per
    /// consumer. A handler that outlasts the 1 s detach wait keeps its event uncommitted, so that event is delivered again (at-least-once). A second call,
    /// or one after [#close], settles at once.
    Promise<Unit> flushCursors(TimeSpan bound);
    /// Client-driven subscription: reaped once idle past the consumer timeout.
    /// Equivalent to [#subscribe] with [IdlePolicy#REAP_WHEN_IDLE].
    Result<Unit> subscribe(String streamName, int partition, ConsumerConfig config, ConsumerCallback callback);

    Result<Unit> subscribe(String streamName,
                           int partition,
                           ConsumerConfig config,
                           ConsumerCallback callback,
                           IdlePolicy idlePolicy);

    /// #1271: a subscription admitted under a committed consumer assignment. Every cursor commit and
    /// fetch carries [ConsumerFence#epoch], delivery pauses whenever [ConsumerFence#admitted] reads false,
    /// and a cursor commit the store refuses as `Fenced` stops delivery for good. The default ignores the
    /// fence — correct only for a runtime that delivers nothing (test doubles); the real runtime
    /// overrides it.
    default Result<Unit> subscribe(String streamName,
                                   int partition,
                                   ConsumerConfig config,
                                   ConsumerCallback callback,
                                   IdlePolicy idlePolicy,
                                   ConsumerFence fence) {
        return subscribe(streamName, partition, config, callback, idlePolicy);
    }

    Result<Unit> unsubscribe(String streamName, int partition, String consumerGroup);

    /// #1271: detach WITHOUT the final cursor flush — for a node that has lost the consumer assignment,
    /// whose flush the store would refuse anyway (and which, if it were admitted by a stale view, could
    /// only move the cursor of a partition this node no longer owns). The default is the graceful
    /// [#unsubscribe]; the real runtime overrides it.
    default Result<Unit> abandon(String streamName, int partition, String consumerGroup) {
        return unsubscribe(streamName, partition, consumerGroup);
    }

    Option<Long> cursorPosition(String streamName, int partition, String consumerGroup);
    Option<TransactionalCursorCommit> transactionalCursorCommit();
    DeadLetterHandler deadLetterHandler();
    /// Snapshot of everything currently subscribed. Pure read, assembled on request — the operator
    /// surface for "is this consumer actually attached, and where is it?" (#488).
    List<SubscriptionSnapshot> subscriptions();
    /// #654: node-wide count of cursor commits — final flush at detach, or periodic checkpoint —
    /// that failed or did not settle within their bound. Monotonic for the life of this runtime;
    /// survives a consumer's removal from the live subscription set, unlike
    /// [SubscriptionSnapshot#lastCursorCommitFailure], which goes with the removed entry.
    long cursorCommitFailureCount();

    /// One live subscription. `cursor` is the next offset this consumer will read, i.e. one past the
    /// last delivered offset. `lastCursorCommitFailure` (#654) is the detail of this consumer's most
    /// recent cursor commit failure, cleared on its next successful commit; [Option#none] when its
    /// last commit succeeded or none has been attempted yet. `deadLetterInFlight` / `retryInFlight`
    /// (#1266) are the holds that stop the delivery loop while a failed head event is being resolved —
    /// a dead-letter append outstanding, or a retry scheduled — so a HELD partition never reads as an
    /// idle one (both are `false` with the cursor frozen when the partition is merely quiet).
    /// `awaitingCursorFetch` (rev1272 F7 follow-up) is the third non-delivering state: this subscription
    /// has not STARTED, because its cursor fetch keeps failing and is being retried. `rewindEpoch`
    /// (#1333) is the epoch the consumer resumed under and stamps on every commit — `RewindEpoch.NONE`
    /// for a group never rewound; the node compares it with the committed epoch to detect a rewind it
    /// must restart the consumer for.
    ///
    /// `stalled` (#752) is a PROCESSING-FAILURE latch, not a liveness signal: it is set only when a handler failed
    /// under the STALL error strategy. A consumer that receives nothing at all reports `stalled = false`
    /// indefinitely, exactly like a healthy consumer on a quiet partition, so `false` never means "receiving".
    record SubscriptionSnapshot(String streamName,
                                int partition,
                                String consumerGroup,
                                long cursor,
                                boolean stalled,
                                IdlePolicy idlePolicy,
                                Option<String> lastCursorCommitFailure,
                                boolean deadLetterInFlight,
                                boolean retryInFlight,
                                boolean awaitingCursorFetch,
                                RewindEpoch rewindEpoch) {}

    /// Whether the idle reaper may unsubscribe a consumer that has not polled recently.
    ///
    /// The reaper measures time since the last `pollPartition`, which for a PUSH-listener consumer
    /// only advances when events arrive. Idle time therefore says nothing about liveness — it says
    /// the partition is quiet. A deployment-declared consumer on a quiet partition must survive that.
    enum IdlePolicy {
        /// Reap after the idle timeout. A client-driven consumer that stopped polling has gone away.
        REAP_WHEN_IDLE,
        /// Never reap; only an explicit unsubscribe (or runtime close) detaches this consumer. Used
        /// for consumers declared by a deployment, whose lifetime is owned by the deployment.
        KEEP_UNTIL_UNSUBSCRIBED
    }

    /// Late-bind where a consumer's re-seek after a replaced lineage is reported to the operator (#1873). The default ignores
    /// it: a runtime without a node behind it only logs.
    @Contract
    default void operatorWarnings(OperatorWarningSink sink) {}

    @FunctionalInterface
    interface ConsumerCallback {
        Promise<Unit> onEvent(long offset, byte[] payload, long timestamp);
    }

    /// How a consumer reads the partition it is attached to.
    ///
    /// Defaults to the LOCAL ring ([#localPartitionReader]), which is what a consumer running on the
    /// partition's owner wants. The node wires the routed reader instead, so a consumer assigned to a
    /// node that does not hold the ring reads THROUGH the owner rather than failing
    /// `PARTITION_NOT_LOCAL` forever (#535). Consumer placement is then free of the requirement that
    /// the partition owner also host the declaring slice.
    @FunctionalInterface
    interface PartitionReader {
        Promise<List<OffHeapRingBuffer.RawEvent>> read(String streamName,
                                                       int partition,
                                                       long fromOffset,
                                                       int maxEvents);

        /// The consumer's read (#1730 phase 2 / #1873, KIP-320): the same read, carrying the owner epoch the consumer last
        /// read under, answered with the events and the epoch they were served under, or with the typed
        /// [StreamError.EpochDiverged] when the cursor belongs to a replaced lineage. The default is a plain read that
        /// reports no epoch, which never diverges: a reader without an owner behind it has no lineage to be checked against.
        default Promise<StreamPartitionManager.EpochRead> readFrom(String streamName,
                                                                   int partition,
                                                                   long fromOffset,
                                                                   int maxEvents,
                                                                   Epoch consumerEpoch) {
            return read(streamName, partition, fromOffset, maxEvents).map(events -> new StreamPartitionManager.EpochRead(events,
                                                                                                                         Epoch.ZERO));
        }
    }

    /// A reader that validates against the owner's epoch (#1730 phase 2 / #1873): `plain` for the unvalidated read,
    /// `validated` for the consumer's.
    @FunctionalInterface
    interface ValidatedRead {
        Promise<StreamPartitionManager.EpochRead> read(String streamName,
                                                       int partition,
                                                       long fromOffset,
                                                       int maxEvents,
                                                       Epoch consumerEpoch);
    }

    static PartitionReader validatingReader(PartitionReader plain, ValidatedRead validated) {
        return new PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String streamName,
                                                                  int partition,
                                                                  long fromOffset,
                                                                  int maxEvents) {
                return plain.read(streamName, partition, fromOffset, maxEvents);
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String streamName,
                                                                      int partition,
                                                                      long fromOffset,
                                                                      int maxEvents,
                                                                      Epoch consumerEpoch) {
                return validated.read(streamName, partition, fromOffset, maxEvents, consumerEpoch);
            }
        };
    }

    /// A consumer's read was about to leave with [Epoch#ZERO], the "no lineage claim" value that only a non-consumer reader
    /// (a plain forwarded read, the DLQ inspection) may send. A consumer's read epoch comes from `ConsumerState#readEpoch`,
    /// which maps a stored ZERO to [EpochValidation#UNKNOWN_LINEAGE]; this is the refusal when a site builds its epoch elsewhere.
    record ZeroConsumerReadEpoch(String streamName, int partition) implements Cause {
        @Override
        public String message() {
            return "Consumer read of %s[%d] refused: it carries the ZERO epoch, which means no lineage claim; a consumer reads under its readEpoch".formatted(streamName,
                                                                                                                                                              partition);
        }
    }

    /// The consumer read boundary: every read the consumer runtime issues passes here, and one that carries [Epoch#ZERO] fails
    /// with [ZeroConsumerReadEpoch] instead of reaching the reader, where [EpochValidation#admit] would admit it unchecked.
    /// Enforces the invariant by mechanism, so a future consumer site that bypasses `ConsumerState#readEpoch` fails in its
    /// first test rather than waiting for a grep. The plain `read` is not a consumer's lineage-carrying read and passes through.
    static PartitionReader refusingZeroReadEpoch(PartitionReader inner) {
        return new PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String streamName,
                                                                  int partition,
                                                                  long fromOffset,
                                                                  int maxEvents) {
                return inner.read(streamName, partition, fromOffset, maxEvents);
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String streamName,
                                                                      int partition,
                                                                      long fromOffset,
                                                                      int maxEvents,
                                                                      Epoch consumerEpoch) {
                return consumerEpoch.equals(Epoch.ZERO)
                       ? new ZeroConsumerReadEpoch(streamName, partition).promise()
                       : inner.readFrom(streamName, partition, fromOffset, maxEvents, consumerEpoch);
            }
        };
    }

    /// The default reader: this node's own copy of the partition, and nothing else. A consumer's read (`readFrom`) is the
    /// node's validated read of that copy, [StreamPartitionManager#readServingTiered], so below the ring tail it is served
    /// from the sealed tier the partition manager has bound, through the one decision every consumer read shares (#2201
    /// C-16, I-09); with no tier bound it answers `CursorExpired` at the ring tail.
    static PartitionReader localPartitionReader(StreamPartitionManager partitionManager) {
        return validatingReader((streamName, partition, fromOffset, maxEvents) -> partitionManager.readLocal(streamName,
                                                                                                             partition,
                                                                                                             fromOffset,
                                                                                                             maxEvents)
                                                                                                  .async(),
                                partitionManager::readServingTiered);
    }

    @FunctionalInterface
    interface BatchConsumerCallback {
        Promise<Unit> onBatch(List<OffHeapRingBuffer.RawEvent> events);
    }

    static StreamConsumerRuntime streamConsumerRuntime(StreamPartitionManager partitionManager) {
        return streamConsumerRuntime(partitionManager, DeadLetterHandler.deadLetterHandler());
    }

    static StreamConsumerRuntime streamConsumerRuntime(StreamPartitionManager partitionManager,
                                                       DeadLetterHandler deadLetterHandler) {
        return new ConsumerRuntimeState(partitionManager, deadLetterHandler);
    }

    static StreamConsumerRuntime streamConsumerRuntime(StreamPartitionManager partitionManager,
                                                       DeadLetterHandler deadLetterHandler,
                                                       ConsumerCursorStore cursorStore) {
        return new ConsumerRuntimeState(partitionManager, deadLetterHandler, some(cursorStore));
    }

    static StreamConsumerRuntime streamConsumerRuntime(StreamPartitionManager partitionManager,
                                                       DeadLetterHandler deadLetterHandler,
                                                       ConsumerCursorStore cursorStore,
                                                       TransactionalCursorCommit transactionalCommit) {
        return new ConsumerRuntimeState(partitionManager,
                                        deadLetterHandler,
                                        some(cursorStore),
                                        some(transactionalCommit));
    }

    /// #535 production overload: the same runtime with an explicit [PartitionReader], so the node can
    /// hand it the routed reader that forwards to the partition owner when the ring is not local.
    static StreamConsumerRuntime streamConsumerRuntime(StreamPartitionManager partitionManager,
                                                       DeadLetterHandler deadLetterHandler,
                                                       ConsumerCursorStore cursorStore,
                                                       PartitionReader reader) {
        return new ConsumerRuntimeState(partitionManager, deadLetterHandler, some(cursorStore), none(), reader);
    }
}
