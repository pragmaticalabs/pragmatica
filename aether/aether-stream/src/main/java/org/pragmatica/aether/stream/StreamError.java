// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.ResourceCapacityExhausted;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.stream.RemovalCause;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


public sealed interface StreamError extends Cause {
    /// `General` implements {@link ResourceCapacityExhausted} so the capacity-class constants —
    /// `STREAM_MEMORY_EXCEEDED`, and `SEALING_BEHIND` since #1234 — are classified TRANSIENT by the
    /// slice-loading / resource-provisioning path (retry, then `DeploymentFailed` after MAX_RETRIES; spec
    /// §6 / decision #7). Every other constant overrides the marker predicate to false, so only capacity
    /// shortages are retryable; genuine config errors (e.g. `AHSE_REQUIRED_FOR_STRONG`) stay fatal. Enum identity is
    /// preserved — `cause == STREAM_MEMORY_EXCEEDED` checks elsewhere are unaffected (spec §8).
    enum General implements StreamError, ResourceCapacityExhausted {
        BUFFER_CLOSED("Ring buffer is closed"),
        BUFFER_EMPTY("Ring buffer is empty"),
        STREAM_ALREADY_EXISTS("Stream already exists"),
        STREAM_CLOSED("Stream has been closed"),
        CONSUMER_ALREADY_SUBSCRIBED("Consumer group already subscribed to this partition"),
        CONSUMER_NOT_FOUND("Consumer group not found for this partition"),
        CONSUMER_STALLED("Consumer is stalled due to processing failure"),
        CONSUMER_RUNTIME_CLOSED("Consumer runtime has been closed"),
        STREAM_MEMORY_EXCEEDED("Total off-heap memory limit exceeded"),
        CONSENSUS_PATH_UNAVAILABLE("Consensus publish path not configured for STRONG consistency stream"),
        UNREADABLE_CONSISTENCY_MODE("Stream consistency mode was written by a node running a newer ConsistencyMode and cannot be"
                                   + " read here (#964); nothing is published rather than defaulting to EVENTUAL or STRONG"),
        BUFFER_FULL("Ring buffer is full, STRONG consistency prevents eviction"),
        EVENT_DROPPED("Event dropped: larger than the ring's allocation, and the ring cannot grow"),
        AHSE_REQUIRED_FOR_STRONG("STRONG consistency requires AHSE storage (EvictionListener must not be NOOP)"),
        STREAM_CONFIG_COMMIT_FAILED("Stream config consensus commit failed"),
        PARTITION_NOT_LOCAL("Stream partition is not owned by this node"),
        SEALING_BEHIND("Pending-seal cap reached on a partition with no WAL: storage has not accepted enough sealed segments for the ring to hand over more; append refused until sealing catches up"),
        /// A batch run the ring cannot hold as one contiguous unit because one of its events is larger
        /// than the frozen ring can ever allocate (#1287). Internal routing signal: the publish path then
        /// publishes that run's events one by one, so each gets the single-publish outcome.
        RUN_DOES_NOT_FIT("Batch run holds an event larger than the ring can allocate"),
        /// #1604: this node's durable tier for sealed segments is at or above [SegmentTierPressure#REFUSE_AT].
        /// Refused before the append takes an offset; clears as retention reclaims space. Recovery: raise
        /// `[streaming] segment_disk_max_bytes` or add disk, or shorten retention.
        SEGMENT_TIER_FULL("Durable segment tier nearly full on this node: new publishes are refused until retention "
                         + "reclaims space, so the WAL disk cannot fill with records that cannot be sealed"),
        /// #263: the owner's replication send budget is spent: the payload bytes held for replicas whose sends have not
        /// returned reached the budget ([org.pragmatica.aether.stream.replication.ReplicationBatcher]). Refused before
        /// the append takes an offset; clears as the replication sends return.
        REPLICATION_BEHIND("Replication send budget reached: events not yet sent to replicas hold the budget; publishes are "
                          + "refused until replication catches up");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
        /// `STREAM_MEMORY_EXCEEDED` (the pool may clear as other streams are destroyed / right-sized) and
        /// `SEALING_BEHIND` (a partition WITHOUT a WAL — the non-crash-durable mode, e.g. Ember or Forge with no
        /// data dir — whose segment sealer's heap copies have reached their cap; it clears as pending seals land,
        /// #1234) are transient capacity shortages; every other constant is a non-capacity error. With a WAL the
        /// sealer spills to WAL-backed ranges instead and never raises it.
        @Override
        public boolean transientCapacity() {
            return this == STREAM_MEMORY_EXCEEDED || this == SEALING_BEHIND || this == SEGMENT_TIER_FULL || this == REPLICATION_BEHIND;
        }
    }

    record EventTooLarge(int eventSize, long maxSize) implements StreamError {
        @Override
        public String message() {
            return "Event size %d exceeds maximum %d".formatted(eventSize, maxSize);
        }
    }

    /// The consumer's cursor belongs to a lineage the partition no longer has (#1730 phase 2 / #1873, KIP-320): an owner
    /// restart or failover began epoch `ownerEpoch` at `resumeAt` and assigned the offsets above it again. The consumer
    /// re-reads from `resumeAt` and adopts `ownerEpoch`; reading on from its cursor would skip the new records.
    ///
    /// `provenLossFrom` is where the record PROVES a loss to begin, or [#NO_PROVEN_LOSS]: the first start exactly known to be of
    /// an epoch after the consumer's, below its cursor. `resumeAt` is only a lower bound of every offset an epoch after the
    /// consumer's may have re-assigned (the consumer re-reads from it: it may redeliver, it never skips), and may be below
    /// `provenLossFrom` when the record folded the starts in between. Records in `[provenLossFrom, cursor)` are proven gone.
    record EpochDiverged(Epoch ownerEpoch, long resumeAt, long provenLossFrom) implements StreamError {
        /// No loss is proven: the record cannot tell a loss from a re-read.
        public static final long NO_PROVEN_LOSS = -1L;

        /// A divergence at an exact boundary: the loss is proven from `resumeAt`.
        public EpochDiverged(Epoch ownerEpoch, long resumeAt) {
            this(ownerEpoch, resumeAt, resumeAt);
        }

        public boolean lossProven() {
            return provenLossFrom >= 0L;
        }

        @Override
        public String message() {
            return "Consumer cursor belongs to a replaced lineage: owner epoch %s began at offset %d, resume there".formatted(ownerEpoch,
                                                                                                                              resumeAt);
        }
    }

    /// A cursor whose offset is no longer readable. `reason` says why in two classes: [Reason#EXPIRED] (retention reclaimed
    /// it) or [Reason#LOST] (the data is gone with no retention decision behind it); `cause` names the removal itself
    /// ([RemovalCause]). The two agree: [#reasonOf] gives the reason a cause fixes, and the compact constructor refuses a
    /// pair that disagrees and refuses [RemovalCause#NOT_APPLICABLE] (a refusal that is not a removal is never a
    /// `CursorExpired`). [RemovalCause#UNRECORDED] and [RemovalCause#UNKNOWN] fix no reason and go with either; no
    /// constructor here writes `UNKNOWN`, it is reserved for decoding. The refusal guards a programming error only.
    ///
    /// `causes` is the SET of removal causes behind the refused range, as well as the one `cause` it names: the compact
    /// constructor stores an immutable copy and refuses [RemovalCause#NOT_APPLICABLE] in it, as it does for `cause`.
    /// [#maskOf] and [#causesOf] are the wire pair: one bit per [RemovalCause] ordinal, and a bit at or above
    /// [RemovalCause#UNKNOWN]'s ordinal is a newer node's code and reads back as `UNKNOWN`. Every constructor that predates
    /// `causes` derives it: a form that names a cause gives `{cause}`, and [RemovalCause#UNRECORDED] gives the empty set.
    ///
    /// The shim forms name no cause and pass [RemovalCause#UNRECORDED]: `(requested, tail, reason)` and `(requested,
    /// tail)` = ([Reason#EXPIRED], `UNRECORDED`), with the empty set. On the forward the reason rides `ReadRefusal`'s `flag`
    /// slot (`false` = [Reason#EXPIRED]), the cause its own `cause` slot and the set its `causes` mask.
    ///
    /// `ownerEpoch` is the owner epoch the refused read was ADMITTED under: the lineage the consumer's new position (the
    /// earliest retained offset it is moved to) belongs to, produced together with that position by the one owner answer
    /// that moves it, as a delivered read's epoch is. It is attached at one site, after admission, by
    /// `StreamPartitionManager` (every producer of this error below it leaves it [Epoch#ZERO]), and it rides `ReadRefusal`'s
    /// `epochFirst` slot. [Epoch#ZERO] means "no lineage": the answering node held no ownership record, so no epoch start was
    /// judged, and a consumer reads it as an unknown lineage (it may re-read, it never skips). Pre-GA there is no mixed-version
    /// support for the slot: a refusal from a node that predates it decodes as ZERO, and nothing more is claimed for it.
    record CursorExpired(long requestedOffset,
                         long tailOffset,
                         Reason reason,
                         RemovalCause cause,
                         Set<RemovalCause> causes,
                         Epoch ownerEpoch) implements StreamError {
        public enum Reason {
            EXPIRED,
            LOST
        }

        /// The refusal of a pair that cannot be a removal is a throw (a record constructor has no other channel) and guards a
        /// programming error only: every constructor call is a constant pair or goes through `reasonOf`, and the decode
        /// maps before it constructs, so no wire value reaches it.
        @SuppressWarnings("JBCT-EX-01") public CursorExpired {
            if (disagrees(reason, cause)) {
                throw new IllegalArgumentException("CursorExpired reason " + reason + " does not match cause " + cause);
            }

            if (causes.contains(RemovalCause.NOT_APPLICABLE)) {
                throw new IllegalArgumentException("CursorExpired causes " + causes
                                                  + " name a refusal that is not a removal");
            }

            causes = Set.copyOf(causes);
        }

        /// The form that carries no lineage ([Epoch#ZERO]): every producer of the refusal builds it, the one attachment site
        /// adds the epoch ([#withOwnerEpoch]).
        public CursorExpired(long requestedOffset,
                             long tailOffset,
                             Reason reason,
                             RemovalCause cause,
                             Set<RemovalCause> causes) {
            this(requestedOffset, tailOffset, reason, cause, causes, Epoch.ZERO);
        }

        public CursorExpired(long requestedOffset, long tailOffset, Reason reason, RemovalCause cause) {
            this(requestedOffset, tailOffset, reason, cause, causesNamedBy(cause));
        }

        public CursorExpired(long requestedOffset, long tailOffset, RemovalCause cause) {
            this(requestedOffset, tailOffset, fixedReason(cause), cause);
        }

        public CursorExpired(long requestedOffset, long tailOffset, Reason reason) {
            this(requestedOffset, tailOffset, reason, RemovalCause.UNRECORDED);
        }

        public CursorExpired(long requestedOffset, long tailOffset) {
            this(requestedOffset, tailOffset, Reason.EXPIRED, RemovalCause.UNRECORDED);
        }

        /// This refusal as answered under `epoch`, the owner epoch the read was admitted under.
        public CursorExpired withOwnerEpoch(Epoch epoch) {
            return new CursorExpired(requestedOffset, tailOffset, reason, cause, causes, epoch);
        }

        /// The set a shim form derives from the one cause it names: `{cause}`, and the empty set for
        /// [RemovalCause#UNRECORDED], which names no removal cause.
        public static Set<RemovalCause> causesNamedBy(RemovalCause cause) {
            return cause == RemovalCause.UNRECORDED
                   ? Set.of()
                   : Set.of(cause);
        }

        /// The wire mask of a set: the bit `1 << ordinal` for each cause.
        public static int maskOf(Set<RemovalCause> causes) {
            return causes.stream()
                         .mapToInt(CursorExpired::bitOf)
                         .reduce(0,
                                 (left, right) -> left | right);
        }

        /// The set a wire mask names, never throwing so a decoded value always builds: a bit at or above
        /// [RemovalCause#UNKNOWN]'s ordinal is a newer node's code and becomes `UNKNOWN`, and the
        /// [RemovalCause#NOT_APPLICABLE] bit is dropped (a set never carries it).
        public static Set<RemovalCause> causesOf(int mask) {
            return Stream.of(RemovalCause.values())
                         .filter(cause -> carries(mask, cause))
                         .collect(Collectors.toCollection(() -> EnumSet.noneOf(RemovalCause.class)));
        }

        private static int bitOf(RemovalCause cause) {
            return 1 << cause.ordinal();
        }

        private static boolean carries(int mask, RemovalCause cause) {
            return cause == RemovalCause.NOT_APPLICABLE
                   ? false
                   : cause == RemovalCause.UNKNOWN
                     ? mask >>> cause.ordinal() != 0
                     : (mask & bitOf(cause)) != 0;
        }

        /// The reason a cause fixes: the ONE switch from a cause to its class, exhaustive with no default branch. The
        /// three causes that say nothing about a removal's class fix none.
        public static Option<Reason> reasonOf(RemovalCause cause) {
            return switch (cause) {
                case RETENTION, AGE, COUNT, BYTES -> some(Reason.EXPIRED);
                case RING_FROZEN, OVER_SHARE, DROPPED_RUN, BLOCK_PUT_FAILED, BLOCK_ABSENT, UNLISTED_TAIL, LIFE_LOST -> some(Reason.LOST);
                case UNRECORDED, NOT_APPLICABLE, UNKNOWN -> none();
            };
        }

        private static boolean disagrees(Reason reason, RemovalCause cause) {
            return cause == RemovalCause.NOT_APPLICABLE || reasonOf(cause).fold(() -> false, fixed -> fixed != reason);
        }

        private static Reason fixedReason(RemovalCause cause) {
            return reasonOf(cause).fold(() -> refusedNoReason(cause), fixed -> fixed);
        }

        @SuppressWarnings("JBCT-EX-01")
        private static Reason refusedNoReason(RemovalCause cause) {
            throw new IllegalArgumentException("Cause " + cause + " fixes no reason: name the reason too");
        }

        @Override
        public String message() {
            return "Cursor at offset %d has expired, oldest available is %d".formatted(requestedOffset, tailOffset);
        }
    }

    /// A read below the first offset this copy ever held, made by a caller that is not the owner: the neutral fact "this copy
    /// never held it". `firstHeld` is the first offset the copy holds and `tailOffset` its tail. It names no removal cause,
    /// because this copy removed nothing (a removal is a [CursorExpired]); the requested offset is not a field, the caller has
    /// it. The owner answers it, so it is a retry-elsewhere refusal on the wire (`ReadRefusal.Kind.BELOW_COPY_TAIL`, 503). The
    /// compact constructor refuses a `firstHeld` above the tail, which no copy can hold (a programming error only).
    record BelowCopyTail(long firstHeld, long tailOffset) implements StreamError {
        @SuppressWarnings("JBCT-EX-01") public BelowCopyTail {
            if (firstHeld > tailOffset) {
                throw new IllegalArgumentException("BelowCopyTail firstHeld " + firstHeld
                                                  + " is above tail " + tailOffset);
            }
        }

        @Override
        public String message() {
            return "Read is below the first offset this copy held: it holds from %d, tail is %d".formatted(firstHeld,
                                                                                                           tailOffset);
        }
    }

    /// A repair was refused because this copy's own history cannot vouch for its records (#1730 phase 2): it compares
    /// unequal with the owner at `offset` only because it holds records and no owner-epoch history, which is no evidence of
    /// a lineage split. Nothing was cut; the partition stays quarantined.
    record DivergenceNotEstablished(String streamName, int partition, long offset) implements StreamError {
        @Override
        public String message() {
            return "Divergence of %s[%d] at offset %d is not established: this copy's owner-epoch history cannot vouch for its records".formatted(streamName,
                                                                                                                                                  partition,
                                                                                                                                                  offset);
        }
    }

    /// A repair was refused because the committed owner no longer authorises it: it is not the owner this copy backfills from,
    /// it is this node, or its epoch is not later than the epoch of the records about to be cut (#1730 phase 2).
    record RepairNotAuthorized(String streamName, int partition, long divergedAt) implements StreamError {
        @Override
        public String message() {
            return "Repair of %s[%d] at offset %d is not authorised by the committed owner".formatted(streamName,
                                                                                                      partition,
                                                                                                      divergedAt);
        }
    }

    /// A repair was refused because the record of what its cut would discard could not be made durable first (#1730 phase 2): the
    /// copy keeps its records and stays quarantined, and the repair is retried.
    record RepairWitnessFailed(String streamName, int partition, String reason) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Repair of %s[%d] refused: its truncation witness could not be written (%s)".formatted(streamName,
                                                                                                          partition,
                                                                                                          reason);
        }

        @Override
        public String clientMessage() {
            return "Repair refused: its truncation witness could not be written";
        }
    }

    /// A repair was refused because the records its cut would remove could not be preserved in a recovery segment first (#2080): the
    /// copy keeps its records and stays quarantined, and the repair is retried. Nothing is removed that was not first made durable.
    record RepairPreserveFailed(String streamName, int partition, String reason) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Repair of %s[%d] refused: the records its cut would remove could not be preserved in a recovery segment (%s)".formatted(streamName,
                                                                                                                                            partition,
                                                                                                                                            reason);
        }

        @Override
        public String clientMessage() {
            return "Repair refused: the records its cut would remove could not be preserved in a recovery segment";
        }
    }

    /// This node's copy cannot answer the read: the current owner has not confirmed it. Two cases, both retriable:
    ///   - this node holds records at or above the start of the committed owner's current epoch (`startOffset`) that it has not
    ///     compared with the owner (it was demoted, or the epoch advanced while it was away): it serves nothing from there and
    ///     acknowledges nothing, until a backfill has verified it for the epoch (#1730 phase 2). The backfill redrive verifies it;
    ///   - the mark this copy serves `GOVERNOR` reads from was announced by an owner life that has ended
    ///     ([ReplicaStaleness#VOID_OWNER_MARK]), and the read, from `startOffset`, could not be forwarded to the current owner, or
    ///     the node asked does not hold the partition (#3325). The current owner's first announcement ends it.
    record ReplicaNotVerified(String streamName, int partition, long startOffset) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Replica %s[%d] cannot serve this read at or above offset %d: the current owner has not confirmed this copy".formatted(streamName,
                                                                                                                                          partition,
                                                                                                                                          startOffset);
        }
    }

    /// A suffix truncation asked to cut below the ring's retained range (#1730 phase 2): offsets between `keepThrough`
    /// and `tailOffset` were evicted (and possibly sealed), so the ring cannot say they are gone. Nothing changed.
    record TruncateBelowRetained(String streamName, int partition, long keepThrough, long tailOffset) implements StreamError {
        @Override
        public String message() {
            return "Cannot truncate %s[%d] back to offset %d: the ring retains only offsets from %d".formatted(streamName,
                                                                                                               partition,
                                                                                                               keepThrough,
                                                                                                               tailOffset);
        }
    }

    /// #2981 step 2 (design 2.2 check 3, r7.1 C2): a suffix truncation of a confirmation-factor >= 2 partition asked to cut below
    /// the ring's visible offset (`keepThrough < visibleOffset`), which would retract records already served and let the next append
    /// reuse their offsets. Under the owner's lineage rule this cut is unreachable, so the refusal is a defect, not an operating state:
    /// nothing changed (ring, WAL, witness and visible stand) and the quarantine stands.
    record TruncateBelowVisible(String streamName, int partition, long keepThrough, long visibleOffset) implements StreamError {
        /// The text every message of this refusal carries; the refused-cut episode keeps the message only, so it recognizes the kind by this.
        public static final String MESSAGE_MARKER = "would retract records already visible";

        @Override
        public String message() {
            return "Cannot truncate %s[%d] back to offset %d: it %s (visible through %d)".formatted(streamName,
                                                                                                    partition,
                                                                                                    keepThrough,
                                                                                                    MESSAGE_MARKER,
                                                                                                    visibleOffset);
        }

        /// Whether `detail` is the text of this refusal.
        public static boolean describes(String detail) {
            return detail.contains(MESSAGE_MARKER);
        }
    }

    /// Ring seed-offset precondition rejection (spec PHASE A-WAL §W1): {@link OffHeapRingBuffer#seedHead}
    /// requires a FRESH ring (`headOffset() == -1`, no appends yet) and a non-negative `base`. The seed
    /// is a replay-only positioning op; this rejects a misuse — a non-fresh ring or a negative `base` —
    /// without mutating the ring. `currentHead` is the ring head at the rejected call (`-1` for a fresh
    /// ring whose only fault was a negative `base`).
    record SeedRejected(long base, long currentHead) implements StreamError {
        @Override
        public String message() {
            return "Ring seed rejected (base=%d, head=%d): requires fresh ring, base>=0".formatted(base, currentHead);
        }
    }

    /// WAL recovery refused (#1232): the recovered tail, placed by STORED offset, has a gap between
    /// records (`foundOffset` above `expectedOffset`) or a duplicate (`foundOffset` below it). A gap
    /// BEFORE the first record is not refused — it is reclaimed history (#1258 review B2). Recovery never
    /// renumbers (that silently shifts every later record against replicas, segments and cursors), so the
    /// STREAM stays unmaterialized on this node when it is being created (a lazy per-partition materialize
    /// leaves only this partition unbuilt) until an operator acts; the message says how without advising
    /// anything that could discard a correct tail. #1345 raises it BEFORE any record is appended, so a refused
    /// recovery hands the sealer nothing. Node shape, traced to the producers: the node stays up; the ERROR
    /// is logged per ATTEMPT, and attempts are boot hydration, once when this node newly becomes a replica
    /// (`ReplicaSetController.reconcilePartition` → `onBecameReplica`, only on the registration edge), and
    /// every publish (`ensureStreamMaterialized` / the owner-append safety valve) — reads never materialize
    /// and nothing periodic re-attempts (`redriveIncompleteBackfills` backfills only). Each publish fails with
    /// this cause.
    record WalReplayMismatch(String streamName, int partition, Path walFile, long expectedOffset, long foundOffset) implements StreamError {
        @Override
        public String message() {
            return ("WAL recovery refused for stream '%s' on this node: partition %d expected offset %d but %s holds %d (%s),"
                   + " and records are never renumbered, so the stream is not materialized here. Keep the file — do not delete,"
                   + " truncate or move it: records below offset %d are intact and may be the only copy. Operator action: archive"
                   + " a copy for diagnosis; the other nodes keep serving the stream when replicas >= 2. Remove the file from"
                   + " this node only after confirming another replica holds this partition beyond offset %d").formatted(streamName,
                                                                                                                         partition,
                                                                                                                         expectedOffset,
                                                                                                                         walFile,
                                                                                                                         foundOffset,
                                                                                                                         foundOffset < expectedOffset
                                                                                                                         ? "duplicate"
                                                                                                                         : "gap",
                                                                                                                         expectedOffset,
                                                                                                                         foundOffset);
        }
    }

    /// #1278: the partition WAL starts above the durable sealed watermark, which already counts every offset
    /// retention reclaimed (the persisted reclaimed-through floor), so the offsets between were neither sealed
    /// under a surviving segment ref nor reclaimed: they are lost, and the partition is not materialized here.
    record WalHeadLost(String streamName, int partition, Path walFile, long sealedThrough, long firstOffset) implements StreamError {
        @Override
        public String message() {
            return ("WAL recovery refused for stream '%s' on this node: partition %d is sealed or reclaimed through offset %d,"
                   + " but %s starts at offset %d, so offsets [%d, %d] are LOST -- neither held by a sealed segment ref nor"
                   + " recorded as reclaimed by retention. Records are never renumbered, so the stream is not materialized"
                   + " here. Keep the file -- do not delete, truncate or move it: it holds offsets from %d on, and may be the"
                   + " only copy. Operator action: check whether this node's streams metadata snapshot lost segment refs"
                   + " (restore it if a newer copy exists) or whether another replica holds this partition from offset %d."
                   + " Data written before #1278 has no reclaimed-through floor and refuses on every replica alike; it is"
                   + " cleared only by wiping and recreating the partition").formatted(streamName,
                                                                                       partition,
                                                                                       sealedThrough,
                                                                                       walFile,
                                                                                       firstOffset,
                                                                                       sealedThrough + 1,
                                                                                       firstOffset - 1,
                                                                                       firstOffset,
                                                                                       sealedThrough + 1);
        }
    }

    /// A write to a `system:` stream from a writer that does not hold [SystemWriteGrant] (#1338): system streams are
    /// read-only to blueprints, slices and the Management API.
    record SystemStreamWriteRefused(String streamName) implements StreamError {
        @Override
        public String message() {
            return "Stream '" + streamName
                 + "' is a system stream: it is read-only to slices, blueprints and the Management API";
        }
    }

    record StreamNotFound(String streamName) implements StreamError {
        @Override
        public String message() {
            return "Stream not found: " + streamName;
        }
    }

    /// The stream's existence is confirmed by a committed read, but this node's engine does not hold it yet (config committed,
    /// apply lagging, or metadata-only placement). Transient: repeat or ask elsewhere. DISTINCT from [StreamNotFound], which
    /// means no committed config is visible.
    record StreamNotMaterialized(String streamName) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Stream " + streamName + " is registered but not materialized on this node yet";
        }
    }

    /// Owner-side forwarded-publish config-visibility race (write-forward race fix): a metadata-only node
    /// auto-creates + commits this stream's `StreamConfigKey` and forwards the FIRST publish to the HRW
    /// owner IMMEDIATELY, so the owner's KV apply of that config can lag the forward — the owner then
    /// cannot yet see the config to materialize the partition. RETRYABLE and DISTINCT from a permanent
    /// {@link StreamNotFound}: the committed config is in flight, so the forwarder backs off and retries a
    /// BOUNDED number of times rather than surfacing a spurious permanent failure; by the retry the config
    /// is visible (via the owner's KV apply or this node's own lazy materialization from the committed
    /// `StreamConfigKey`). Not a capacity shortage, so it does NOT implement
    /// {@link org.pragmatica.aether.slice.ResourceCapacityExhausted}.
    record StreamConfigNotYetVisible(String streamName) implements StreamError, Cause.Transient {
        /// The text every message of this refusal carries. A forwarded refusal reaches the publisher as a string only
        /// ([StreamForwardError.RemotePublishRetryable]), so [#describes] recognizes it by this marker, in this one place.
        public static final String MESSAGE_MARKER = "Stream config not yet visible on this node";

        @Override
        public String message() {
            return MESSAGE_MARKER + ": " + streamName;
        }

        /// Whether `detail` is the text of this refusal.
        public static boolean describes(String detail) {
            return detail.contains(MESSAGE_MARKER);
        }
    }

    record PartitionOutOfRange(String streamName, int partition, int partitionCount) implements StreamError {
        @Override
        public String message() {
            return "Partition %d out of range for stream '%s' (partitions: %d)".formatted(partition,
                                                                                          streamName,
                                                                                          partitionCount);
        }
    }

    /// Budget-deferred materialization (#265 increment 3, spec §6/§11): a HELD (OWNER/REPLICA) partition
    /// could not be materialized because reserving its per-partition floor would exceed this node's
    /// off-heap budget, so — instead of the former unconditional over-subscription — NO ring is built and
    /// the partition stays metadata-only/DEFERRED until budget frees. DISTINCT from
    /// {@link General#PARTITION_NOT_LOCAL} (a genuine non-replica the caller FORWARDS): this node IS the
    /// holder, so the caller RETRIES — the reconcile hook re-fires next tick, and an owner-append surfaces
    /// this for client retry rather than looping a forward. Implements {@link ResourceCapacityExhausted}
    /// (transient by default) so the resource/slice-loading path classifies it retryable like
    /// `STREAM_MEMORY_EXCEEDED`. `requestedBytes` is the per-partition floor that did not fit;
    /// `availableBytes` / `maxTotalBytes` frame the shortfall.
    record MaterializeBudgetExceeded(String streamName,
                                     int partition,
                                     long requestedBytes,
                                     long availableBytes,
                                     long maxTotalBytes) implements StreamError, ResourceCapacityExhausted {
        @Override
        public String message() {
            return "Materialize of %s[%d] deferred: per-partition floor %d bytes exceeds budget (%d available of %d)".formatted(streamName,
                                                                                                                                partition,
                                                                                                                                requestedBytes,
                                                                                                                                availableBytes,
                                                                                                                                maxTotalBytes);
        }
    }

    /// Reshuffle-concurrency pacing defer (#265 increment 5, spec §6/§14.2): a HELD partition could not be
    /// materialized right now because this node already has `reshuffle_concurrency` (default 2) partitions
    /// concurrently in materialize+backfill state, so the materialization is QUEUED at the `buildAndInstall`
    /// pacing seam (system streams first, then FIFO) and re-driven once a slot frees (a completed backfill or
    /// a release). The queue is a transient work list, so the re-drive is ALSO level-triggered: every reconcile
    /// tick re-queues every partition this node holds that has no ring (#1805) — a lost queue entry, or a role
    /// that flapped through NONE for any length of time, cannot strand it; a partition held but unmaterialized for
    /// ~60s is WARNed. An owner-role queued partition needs no slot and drains regardless of free permits.
    /// DISTINCT from {@link General#PARTITION_NOT_LOCAL} (a genuine non-replica the caller
    /// FORWARDS) and from {@link MaterializeBudgetExceeded} (an off-heap shortage): this node IS the holder
    /// and has budget — it is bounding concurrent reshuffle work — so the caller RETRIES (reconcile hook next
    /// tick / owner-append client retry), never a forward loop. Implements
    /// {@link org.pragmatica.aether.slice.ResourceCapacityExhausted} (transient by default) so the
    /// resource/slice-loading path classifies it retryable. `inFlightLimit` is the `reshuffle_concurrency`
    /// bound in force.
    record ReshufflePaced(String streamName, int partition, int inFlightLimit) implements StreamError, ResourceCapacityExhausted {
        @Override
        public String message() {
            return "Materialize of %s[%d] paced: node already has %d partitions in materialize+backfill (reshuffle_concurrency)".formatted(streamName,
                                                                                                                                           partition,
                                                                                                                                           inFlightLimit);
        }
    }

    /// A replication-class read (catch-up or watermark probe) reached a partition this node HOLDS but has not
    /// materialized — paced ([ReshufflePaced]) or budget-deferred ([MaterializeBudgetExceeded]) — so there is no
    /// ring to read. The node is REACHABLE and knows what it durably holds: `watermark` is its durable local head
    /// (WAL or sealed tier; `-1` when none). DISTINCT from {@link General#PARTITION_NOT_LOCAL}, a genuine
    /// non-holder: a prober treats this as an answer, that as no information. A remote failure travels as its
    /// message only until #1967 and now arrives typed, but the prober still reads `watermark` from the cause's text
    /// ([#watermarkOf]), which the typed cause renders identically, the way a `CursorExpired` refusal names the oldest available
    /// offset. Still a failure to a CATCH-UP pull, which has
    /// nothing to pull from a partition with no ring and redrives.
    record PartitionHeldNotMaterialized(String streamName, int partition, long watermark, boolean budgetExhausted) implements StreamError {
        private static final String BUDGET_SUFFIX = " (off-heap budget exhausted)";

        private static final Pattern DURABLE_WATERMARK = Pattern.compile("held but not materialized on this node, durable watermark (-?\\d+)");

        /// A holder that is merely paced (`reshuffle_concurrency`).
        public PartitionHeldNotMaterialized(String streamName, int partition, long watermark) {
            this(streamName, partition, watermark, false);
        }

        @Override
        public String message() {
            return "Stream partition %s[%d] is held but not materialized on this node, durable watermark %d%s".formatted(streamName,
                                                                                                                         partition,
                                                                                                                         watermark,
                                                                                                                         budgetExhausted
                                                                                                                         ? BUDGET_SUFFIX
                                                                                                                         : "");
        }

        /// Whether the peer said it is deferred because its off-heap budget is exhausted: no slot frees it, only budget does.
        public static boolean isBudgetExhausted(Cause cause) {
            return cause.message()
                        .contains(BUDGET_SUFFIX);
        }

        /// The durable watermark a peer reported with this refusal, or none when `cause` is any other failure.
        public static Option<Long> watermarkOf(Cause cause) {
            var matcher = DURABLE_WATERMARK.matcher(cause.message());

            return matcher.find()
                   ? Option.some(Long.parseLong(matcher.group(1)))
                   : Option.none();
        }
    }

    /// A ring's index or offset arithmetic produced an out-of-bounds native access (#1247) — a defect in
    /// the ring, never the closed-arena race. Distinct from {@link General#BUFFER_CLOSED} so a corrupted
    /// ring is not reported as a benign release; `detail` carries the JDK's bounds message.
    record RingIndexCorrupted(String streamName, int partition, String detail) implements StreamError {
        @Override
        public String message() {
            return "Ring index corrupted at %s[%d]: %s".formatted(streamName, partition, detail);
        }

        @Override
        public String clientMessage() {
            return "Stream ring index corrupted";
        }
    }

    record EventProcessingFailed(String streamName, int partition, long offset, String reason) implements StreamError {
        @Override
        public String message() {
            return "Event processing failed at %s[%d]@%d: %s".formatted(streamName, partition, offset, reason);
        }
    }

    /// Per-stream partition-ceiling breach (#265 increment 4, spec §7/§10/§11): a fresh stream declares MORE
    /// partitions than the absolute per-stream ceiling
    /// ({@link StreamPartitionManager#MAX_PARTITIONS_PER_STREAM_CEILING}). Rejected PRE-COMMIT on the
    /// committing node (before the `StreamConfigKey` Put) — the create-time admission gate, mirroring the
    /// build-time `StreamConfigParser` check so an over-ceiling blueprint fails to build in the first place.
    /// NOT a capacity shortage (does not implement {@link org.pragmatica.aether.slice.ResourceCapacityExhausted}):
    /// re-declaring the SAME over-ceiling config always fails, so it is a fatal config error like
    /// {@link General#AHSE_REQUIRED_FOR_STRONG}, never retried.
    record PartitionCeilingExceeded(String streamName, int requestedPartitions, int ceiling) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' declares %d partitions, over the per-stream ceiling of %d".formatted(streamName,
                                                                                                     requestedPartitions,
                                                                                                     ceiling);
        }
    }

    /// A hot-window count the ring cannot index (#1549): the ring's index is sized from the stream's hot-window count
    /// (`hot.max_count`, or the window a `system:` or `entity:` ring keeps), and a count past
    /// [org.pragmatica.aether.slice.stream.RingGeometry#maxCapacity] of the ring's first data region overflows the
    /// allocation size. Rejected PRE-COMMIT on create rather than built over a truncated index; a fatal config error, never
    /// retried. `maxCount` is the window's count; retention's count no longer sizes the ring.
    record RetentionCountUnindexable(String streamName, long maxCount, long maxCapacity) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' hot window max_count %d exceeds the indexable ring capacity %d".formatted(streamName,
                                                                                                          maxCount,
                                                                                                          maxCapacity);
        }
    }

    /// A retention bound below 1 (#1549): a count of 0 divided by zero and a negative count requested a
    /// negative allocation — both threw out of stream creation — and a byte or age bound of 0 creates a
    /// stream that refuses or immediately evicts every event. Rejected PRE-COMMIT on create; a fatal config
    /// error, never retried. `bound` is `max_count`, `max_bytes` or `max_age`.
    record RetentionBoundInvalid(String streamName, String bound, long value) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' retention %s = %d is invalid: it must be at least 1".formatted(streamName, bound, value);
        }
    }

    /// A ring sized below the stream's `max_event_size` (S2b-2a, ruling know e8888553b4): a ring holds at least one maximal
    /// event of its current life, and a window smaller than one event would make the ring's effective maximum the window
    /// instead of `max_event_size` (an event between the two was refused at the ring as too large). `key` names the setting
    /// that sizes the ring: a declared `[hot] max_bytes`, or the `retention max_bytes` a `system:` ring is sized from (#3390
    /// F3). Refused at the commit validator, naming the key and both values; a fatal config error, never retried. An absent
    /// `[hot]` never reaches here: its default window is at least one maximal event
    /// ([org.pragmatica.aether.slice.stream.RingGeometry#hotWindowBytes]).
    record HotWindowBelowMaxEvent(String streamName, String key, long windowBytes, long maxEventSizeBytes) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' declares %s = %d, below its max_event_size %d: its ring must hold at least one maximal event".formatted(streamName,
                                                                                                                                        key,
                                                                                                                                        windowBytes,
                                                                                                                                        maxEventSizeBytes);
        }
    }

    /// A commit of a life's own config that changes one of its immutable keys (`max_event_size`, `encryption_key_id`,
    /// `[truncation]`; #3390 F1, ruling know e8888553b4 (2): within a life `max_event_size` is immutable). The life's rings and
    /// WALs were built under the enforced value. Refused at the commit, naming the key and both values; a fatal config error,
    /// never retried. A new life (destroy, then create) may change the key.
    record ImmutableKeyChanged(String streamName, String key, String enforced, String requested) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' changes %s from %s to %s within one life: the key is immutable for the life of a stream".formatted(streamName,
                                                                                                                                   key,
                                                                                                                                   enforced,
                                                                                                                                   requested);
        }
    }

    /// A stream config whose replication factors the engine refuses (#1564): `1 <= CF <= RF` fails, or a declared
    /// stream is redeclared with factors different from its committed ones. `cause` is the typed
    /// [org.pragmatica.aether.slice.ReplicationFactorsError].
    record ReplicationRefused(String streamName, Cause cause) implements StreamError {
        @Override
        public String message() {
            return "Stream '" + streamName + "': " + cause.message();
        }

        @Override
        public String clientMessage() {
            return "Stream '" + streamName + "': " + cause.clientMessage();
        }
    }

    /// A stream config whose declared storage mode this build cannot read (#3458 M-1): the config was decoded from a newer
    /// build's value, so its `storage` is `UNKNOWN`, and `UNKNOWN` is decode-only. Refused at the WRITE of a config, so a
    /// decoded `UNKNOWN` is never written back as a mode a newer build would read as one of its own. A fatal config error for
    /// this build, never retried.
    record StreamStorageUnknown(String streamName) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' declares a storage mode this build does not know".formatted(streamName);
        }
    }

    /// Cluster-wide aggregate partition-cap breach (#265 increment 4, spec §7/§10/§11): admitting this stream
    /// would push the cluster's total materialized-ring count (Σ `partitions × replicas` across every committed
    /// stream plus this one) past the aggregate guard `100 × nodes × maxDeclaredReplicas` — the Kafka-style
    /// heuristic that bounds aggregate ring memory. Rejected PRE-COMMIT on the committing node, where the
    /// aggregate is knowable (a follower observes committed state and never re-rejects — spec §7). Fatal for
    /// the presented config (retrying the same create without shrinking existing streams or growing the
    /// cluster always fails). `requestedSlots` is the projected cluster total; `guard`/`nodeCount`/`maxReplicas`
    /// frame the limit.
    record PartitionCapExceeded(String streamName, long requestedSlots, long guard, int nodeCount, int maxReplicas) implements StreamError {
        @Override
        public String message() {
            return "Stream '%s' admission would raise cluster partition slots to %d, over the aggregate guard %d (100 × %d nodes × %d max-replicas)".formatted(streamName,
                                                                                                                                                               requestedSlots,
                                                                                                                                                               guard,
                                                                                                                                                               nodeCount,
                                                                                                                                                               maxReplicas);
        }
    }

    /// Ownership-fence rejection (#345 item 1d-ii, spec §8): an append carries a `presented` owner
    /// epoch STRICTLY older than the `(stream, partition)` domain high-water `current`, so the writer
    /// is a deposed owner and the append is rejected at the replica's commit point with NO mutation.
    /// Unlike the silent CP-applier guard (1a), this DATA-plane reject IS surfaced to the caller, which
    /// re-resolves the owner and retries against the current owner/epoch.
    record StaleEpochAppend(String streamName, int partition, Epoch presented, Epoch current) implements StreamError {
        @Override
        public String message() {
            return "Stale-epoch stream append rejected for %s[%d]: presented owner epoch %s is older than the partition high-water %s".formatted(streamName,
                                                                                                                                                 partition,
                                                                                                                                                 presented,
                                                                                                                                                 current);
        }
    }

    /// Presented-epoch refusal (C-4110-1.am5, #4110): a writer presented owner epoch `presented`, which is not stale against the
    /// partition high-water, but the owner gate admitted this node under the different epoch `admitted`. An append stamps only
    /// the gate's epoch, and stamping one the writer did not claim would carry an owner life the writer never held, so nothing is
    /// appended. Like [StaleEpochAppend], the caller re-resolves the owner and its epoch and retries.
    record PresentedEpochNotAdmitted(String streamName, int partition, Epoch presented, Epoch admitted) implements StreamError {
        @Override
        public String message() {
            return "Stream append refused for %s[%d]: presented owner epoch %s is not the epoch %s this node's owner gate admitted under".formatted(streamName,
                                                                                                                                                    partition,
                                                                                                                                                    presented,
                                                                                                                                                    admitted);
        }
    }

    /// Ownership-not-applied refusal (#2755): the append was stamped with the unfenced floor ([Epoch#ZERO]) because this node's
    /// store holds no ownership record for `(streamName, partition)` yet, while the partition high-water has already observed
    /// the committed epoch `current`. The writer is NOT deposed: it has simply not applied the record it owns the arc by, so
    /// presenting a stale epoch would misname a transient apply lag as a fencing event. Nothing is appended. Transient: the
    /// record's apply lands within a replication round, and the caller retries against the same owner.
    record OwnershipNotApplied(String streamName, int partition, Epoch current) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Stream append refused for %s[%d]: this node has not yet applied the committed ownership record (partition high-water %s)".formatted(streamName,
                                                                                                                                                        partition,
                                                                                                                                                        current);
        }
    }

    /// Provenance refusal (#1596): the append carries owner epoch `presented`, but this partition's log already
    /// records records of the strictly later epoch `recorded` -- the writer is deposed as far as this log is
    /// concerned, whatever this node's fence high-water has observed yet. Nothing is appended.
    record ProvenanceRegression(String streamName, int partition, Epoch presented, Epoch recorded) implements StreamError {
        @Override
        public String message() {
            return "Stream append refused for %s[%d]: owner epoch %s is older than epoch %s this partition's log already records".formatted(streamName,
                                                                                                                                            partition,
                                                                                                                                            presented,
                                                                                                                                            recorded);
        }
    }

    /// Catch-up provenance refusal (#1596, spec #1569 §7.5.1 N13): the source's owner-epoch history disagrees with
    /// this replica's own at `offset`, the first offset whose provenance differs, so the two copies are different
    /// histories. Nothing of the page is applied, and the partition is quarantined at `offset` (#1505 F2).
    record ProvenanceMismatch(String streamName, int partition, long offset) implements StreamError {
        @Override
        public String message() {
            return "Catch-up refused for %s[%d]: the source's owner-epoch history differs from this replica's at offset %d".formatted(streamName,
                                                                                                                                      partition,
                                                                                                                                      offset);
        }
    }

    /// Offset-addressed replica append refusal (#1505): an event was offered at owner offset `offset`, but the
    /// next offset this replica's ring can assign is `nextExpected` — the replica is missing
    /// `[nextExpected, offset-1]`. Appending anyway would land the event one or more offsets too low, so
    /// nothing is appended; the caller repairs by catch-up from its local head.
    record ReplicaOffsetGap(String streamName, int partition, long offset, long nextExpected) implements StreamError {
        @Override
        public String message() {
            return "Replica append refused for %s[%d]: event offered at offset %d but the next local offset is %d".formatted(streamName,
                                                                                                                             partition,
                                                                                                                             offset,
                                                                                                                             nextExpected);
        }
    }

    /// Offset-addressed replica append refusal (#1505): this replica already holds an event at `offset`, and it
    /// is NOT the event offered for that offset (payload or timestamp differ). The replica's log has diverged
    /// from its sender's at `offset`. Nothing is appended or overwritten, and the caller must not count the
    /// replica as holding the offered event — the ring is append-only, so no catch-up can replace the entry.
    record ReplicaEntryConflict(String streamName, int partition, long offset) implements StreamError {
        @Override
        public String message() {
            return "Replica append refused for %s[%d]: offset %d already holds a DIFFERENT event than the one offered".formatted(streamName,
                                                                                                                                 partition,
                                                                                                                                 offset);
        }
    }

    /// Quarantined replica partition (#1505 F2): this replica holds a DIVERGENT entry at `divergedAt`, so
    /// nothing at or past that offset is appended or verified here. `offset` is the refused offer. The ring
    /// has no overwrite and no truncation, so the quarantine is not cleared in this release; it lasts as long
    /// as this node's partition manager does.
    record ReplicaQuarantined(String streamName, int partition, long offset, long divergedAt) implements StreamError {
        @Override
        public String message() {
            return "Replica append refused for %s[%d] at offset %d: the partition is quarantined here, offset %d holds a divergent event".formatted(streamName,
                                                                                                                                                    partition,
                                                                                                                                                    offset,
                                                                                                                                                    divergedAt);
        }
    }

    /// An owner append refused because the partition's WAL can no longer write (#2201 D-01): it fail-stopped after a failed fsync, frame
    /// write or reopen, or it is closed. Refused in the ordered section before the ring assigns an offset, so a doomed publish takes none.
    /// Terminal for this incarnation of the partition: every later append on this node is refused the same way for the rest of the node
    /// process; the documented recovery is replacing the node (management API `wal.failStopped`). `cause` is the log's own refusal,
    /// carried as the source.
    record PartitionFailStopped(String streamName, int partition, Cause cause) implements StreamError, Cause.Terminal {
        @Override
        public String message() {
            return "Append refused for %s[%d]: the partition's WAL on this node can no longer write (%s); replace the node".formatted(streamName,
                                                                                                                                      partition,
                                                                                                                                      cause.message());
        }

        @Override
        public String clientMessage() {
            return "Append refused for %s[%d]: the partition's WAL on this node can no longer write (%s); replace the node".formatted(streamName,
                                                                                                                                      partition,
                                                                                                                                      cause.clientMessage());
        }

        @Override
        public Option<Cause> source() {
            return Option.some(cause);
        }
    }

    /// Owner-write admission refusal (#1230): an application append reached `publishLocal` on a node that is
    /// not the COMMITTED owner of `(streamName, partition)` — the committed `StreamPartitionOwnershipValue`
    /// names `committedOwner`. The epoch fence cannot catch this: a live non-owner stamps the same committed
    /// epoch the owner does, so without this refusal a replica holding the partition ring became an
    /// undeclared second writer assigning offsets the owner also assigns. Transient: during a reshuffle the
    /// HRW-routed target refuses until the leader commits the ownership change, so the forwarder retries and
    /// a local caller redirects to `committedOwner`.
    record NotOwnerAppend(String streamName, int partition, NodeId committedOwner) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Stream append refused for %s[%d]: the committed owner is %s, not this node".formatted(streamName,
                                                                                                          partition,
                                                                                                          committedOwner);
        }
    }

    /// Owner promotion gate refusal (#1555): this node is the owner of `(streamName, partition)` by placement or
    /// by the committed record, but it has not yet completed promotion — a fresh committed view naming itself
    /// and a catch-up to every live holder's watermark ([OwnerActivation]). Until then it neither appends nor
    /// serves reads as owner. Transient: promotion runs on demand and completes within a probe/backfill round,
    /// or stays blocked while a live holder is unreachable until that holder is declared dead.
    record OwnerNotActivated(String streamName, int partition) implements StreamError, Cause.Transient {
        /// The text every message of this refusal carries. A forwarded refusal reaches the publisher as a string only
        /// ([StreamForwardError.RemotePublishRetryable]), so [#describes] recognizes it by this marker, in this one place.
        public static final String MESSAGE_MARKER = "is not yet promoted on this node";

        @Override
        public String message() {
            return "Stream partition %s[%d] %s (fresh ownership view and catch-up pending)".formatted(streamName,
                                                                                                      partition,
                                                                                                      MESSAGE_MARKER);
        }

        /// Whether `detail` is the text of this refusal.
        public static boolean describes(String detail) {
            return detail.contains(MESSAGE_MARKER);
        }
    }

    /// #2981 step 2 (design §2.2 check 1): this node holds a confirmation-factor >= 2 partition of `streamName` but its node lease is
    /// not valid now (no own renewal delivered within the lease, a clock suspension, or a store reset or snapshot install revoked it), so
    /// it neither appends nor serves reads as owner. Refused before anything reached the ring, the WAL or a replica, and no activation
    /// is started. Transient: the next delivered renewal restores the lease. Read routing treats it as [OwnerNotActivated].
    record OwnerLeaseLapsed(String streamName, int partition) implements StreamError, Cause.Transient {
        /// The text every message of this refusal carries; a forwarded refusal reaches the publisher as a string only.
        public static final String MESSAGE_MARKER = "has no valid node lease on this node";

        @Override
        public String message() {
            return "Stream partition %s[%d] %s (owner admission paused until a renewal lands)".formatted(streamName,
                                                                                                         partition,
                                                                                                         MESSAGE_MARKER);
        }

        /// Whether `detail` is the text of this refusal.
        public static boolean describes(String detail) {
            return detail.contains(MESSAGE_MARKER);
        }
    }

    /// Linearizable-read owner mismatch (#345 item 1e): a `LINEARIZABLE` read landed on `actual` but the
    /// committed `StreamPartitionOwnershipValue.owner` for the `(stream, partition)` arc is `expected`, so
    /// `actual` is NOT the authoritative owner (a stale committed view, or a routing race during a
    /// reshuffle). The read is rejected unserved so the client re-resolves the owner and retries — the
    /// read-side analogue of {@link StaleEpochAppend}.
    record NotCurrentOwner(String streamName, int partition, NodeId expected, NodeId actual) implements StreamError {
        @Override
        public String message() {
            return "Linearizable read rejected for %s[%d]: committed owner is %s but the read landed on %s".formatted(streamName,
                                                                                                                      partition,
                                                                                                                      expected,
                                                                                                                      actual);
        }
    }

    /// Linearizable-read epoch fence (#345 item 1e): the read landed on the committed owner, but the
    /// committed ownership epoch has advanced beyond what the read holder `presented` — the owner is a
    /// deposed owner whose committed record is now stale relative to the partition high-water `current`.
    /// Mirrors {@link StaleEpochAppend} on the read path: the read is rejected so the client re-resolves
    /// and retries against the current owner/epoch.
    record StaleEpochRead(String streamName, int partition, Epoch presented, Epoch current) implements StreamError {
        @Override
        public String message() {
            return "Stale-epoch linearizable read rejected for %s[%d]: presented owner epoch %s is older than the partition high-water %s".formatted(streamName,
                                                                                                                                                     partition,
                                                                                                                                                     presented,
                                                                                                                                                     current);
        }
    }

    /// Linearizable-read catch-up gate (#345 item 1e): the read landed on the committed owner, but this
    /// freshly-promoted owner has NOT yet applied up to the handover offset (its local watermark /
    /// CAUGHT_UP signal lags the committed handover), so serving now could miss events the prior owner
    /// committed. The read is rejected (NOT blocked) so the client retries once the new owner has caught
    /// up — the new owner reuses the EXISTING failover-recovery catch-up machinery to close the gap.
    record OwnerCatchupPending(String streamName, int partition) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Linearizable read rejected for %s[%d]: the committed owner has not yet caught up to the handover offset".formatted(streamName,
                                                                                                                                       partition);
        }
    }

    /// Linearizable-read no-op round timeout (#345 item 1e-a): the committed owner issued the no-op
    /// consensus round that precedes serving a `LINEARIZABLE` read (spec §8.1 `no-op-round`), but the
    /// round did not reach this owner's local apply within the read's timeout budget — consensus is
    /// unavailable, paused, or the owner is mid-churn. The read is rejected (NOT served from a
    /// pre-round view) so the client retries once the round can complete; serving without the round
    /// would forfeit linearizability.
    record LinearizableRoundTimeout(String streamName, int partition) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Linearizable read rejected for %s[%d]: the no-op consensus round did not apply within the read timeout budget".formatted(streamName,
                                                                                                                                             partition);
        }
    }

    /// #2981 step 2 (design §2.2 check 2): the replicas confirmed an append of `(streamName, partition)`, but the committed
    /// ownership `(owner, ownerEpoch, ownershipTerm)` is no longer the one the ack waiter registered under: another owner may
    /// have activated without the append. The write is NOT acknowledged; whether it survives is unknown, and every writer reports
    /// it as `PublishOutcomeUnknown` (a retry may duplicate it: no publish idempotency key at rc5). Transient.
    record OwnershipMovedBeforeAck(String streamName, int partition) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Append to %s[%d] not acknowledged: the committed ownership changed before the acknowledgement completed".formatted(streamName,
                                                                                                                                       partition);
        }
    }

    /// #2981 step 2 (design §2.2 check 2, F-1a-4): the replicas confirmed an append of `(streamName, partition)` while this node's
    /// lease was lapsed, and no renewal re-validated it within the ack budget (5 s from registration). Not a failure of the
    /// write: the acks arrived and the record may well survive, so every writer reports it as `PublishOutcomeUnknown`. Transient.
    record OwnerLeaseLapsedBeforeAck(String streamName, int partition) implements StreamError, Cause.Transient {
        @Override
        public String message() {
            return "Append to %s[%d] not acknowledged: the node lease stayed lapsed through the acknowledgement budget".formatted(streamName,
                                                                                                                                  partition);
        }
    }
}
