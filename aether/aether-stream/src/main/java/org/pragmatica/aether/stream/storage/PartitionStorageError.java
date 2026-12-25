// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.utils.Causes;


/// Failures of the partition-storage value types and of the two persisted formats: the sealed stream block
/// ([StreamBlockCodec]) and the anchor block index ([AnchorBlockIndex]). A decode failure is always one of these, never
/// a partial value: a wrong decode on a surviving volume is silent and irreversible, so every refusal is typed and
/// names the datum that caused it.
public sealed interface PartitionStorageError extends Cause {
    /// Fixed-text refusals: the text names the constraint and no datum.
    enum General implements PartitionStorageError {
        OFFSET_BELOW_ZERO("An offset must be at least 0"),
        COUNT_BELOW_ZERO("A count or generation must be at least 0"),
        PARTITION_BELOW_ZERO("A partition number must be at least 0"),
        LIMIT_NOT_POSITIVE("A read limit (maxRecords, maxBytes) must be at least 1"),
        STRIDE_NOT_POSITIVE("A mini-index stride must be at least 1"),
        BLOCK_BYTES_NOT_POSITIVE("A block's byte size must be at least 1"),
        REF_NAME_INVALID("A block ref name must be 1 to 65535 bytes of UTF-8 and not blank"),
        BLOCK_HASH_LENGTH("A block id must be a 32-byte SHA-256 hash"),
        NEXT_OFFSET_BELOW_FROM("A slice's next offset is below its from offset"),
        EPOCH_BELOW_FIRST_OFFSET("A log that begins at offset 0 has no record before it, so it takes no last epoch"),
        MINI_INDEX_MISMATCH("The block's mini-index does not match the positions of its records");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// `endOffset` is below `baseOffset`: no record range is empty.
    record EndBeforeBase(long baseOffset, long endOffset, String message) implements PartitionStorageError {
        static final Fn2<EndBeforeBase, Long, Long> FACTORY = Causes.forTwoValues("Base offset %d is above end offset %d",
                                                                                  EndBeforeBase::new);

        static EndBeforeBase endBeforeBase(long baseOffset, long endOffset) {
            return FACTORY.apply(baseOffset, endOffset);
        }
    }

    /// A block would hold more records than an `int` counts.
    record RecordCountTooLarge(long distance, String message) implements PartitionStorageError {
        static final Fn1<RecordCountTooLarge, Long> FACTORY = Causes.forOneValue("A block range ending %d offsets above its base holds too many records to count",
                                                                                 RecordCountTooLarge::new);

        static RecordCountTooLarge recordCountTooLarge(long distance) {
            return FACTORY.apply(distance);
        }
    }

    /// The first byte of a persisted artifact (`artifact` is "stream block" or "anchor block index") is not a format this
    /// code reads. Never decoded as the current format.
    record UnknownFormat(String artifact, int format, String message) implements PartitionStorageError {
        static final Fn2<UnknownFormat, String, Integer> FACTORY = Causes.forTwoValues("Unknown %s format byte %d",
                                                                                       UnknownFormat::new);

        static UnknownFormat unknownFormat(String artifact, int format) {
            return FACTORY.apply(artifact, format);
        }
    }

    /// The artifact is shorter than its fixed framing needs, or ends inside a field.
    record Truncated(String artifact, int length, String message) implements PartitionStorageError {
        static final Fn2<Truncated, String, Integer> FACTORY = Causes.forTwoValues("The %s of %d bytes is truncated",
                                                                                   Truncated::new);

        static Truncated truncated(String artifact, int length) {
            return FACTORY.apply(artifact, length);
        }
    }

    /// The CRC32C trailer does not match the bytes before it: a byte of the artifact changed.
    record ChecksumMismatch(String artifact, String message) implements PartitionStorageError {
        static final Fn1<ChecksumMismatch, String> FACTORY = Causes.forOneValue("The %s checksum does not match its bytes",
                                                                                ChecksumMismatch::new);

        static ChecksumMismatch checksumMismatch(String artifact) {
            return FACTORY.apply(artifact);
        }
    }

    /// Bytes remain after the last field the format declares.
    record TrailingBytes(String artifact, int count, String message) implements PartitionStorageError {
        static final Fn2<TrailingBytes, String, Integer> FACTORY = Causes.forTwoValues("The %s has %d unread bytes after its last field",
                                                                                       TrailingBytes::new);

        static TrailingBytes trailingBytes(String artifact, int count) {
            return FACTORY.apply(artifact, count);
        }
    }

    /// The block's bytes passed the checksum but a field could not be read (a length past the end); `origin` is what the
    /// reader reported.
    @SuppressWarnings("JBCT-CAUSE-04")
    record BlockUnreadable(Cause origin, String message) implements PartitionStorageError, Cause.Wrapped {
        static final Fn1<BlockUnreadable, Cause> FACTORY = Causes.forOneValue("A stream block field could not be read",
                                                                              BlockUnreadable::new);

        static BlockUnreadable blockUnreadable(Cause origin) {
            return FACTORY.apply(origin);
        }
    }

    /// The anchor payload's bytes could not be read as an index (a length past the end, a count that does not fit);
    /// `origin` is what the reader reported.
    @SuppressWarnings("JBCT-CAUSE-04")
    record IndexUnreadable(Cause origin, String message) implements PartitionStorageError, Cause.Wrapped {
        static final Fn1<IndexUnreadable, Cause> FACTORY = Causes.forOneValue("An anchor block index field could not be read",
                                                                              IndexUnreadable::new);

        static IndexUnreadable indexUnreadable(Cause origin) {
            return FACTORY.apply(origin);
        }
    }

    /// An encoded block would not fit a Java array.
    record BlockTooLarge(long bytes, String message) implements PartitionStorageError {
        static final Fn1<BlockTooLarge, Long> FACTORY = Causes.forOneValue("A block of %d bytes cannot be encoded",
                                                                           BlockTooLarge::new);

        static BlockTooLarge blockTooLarge(long bytes) {
            return FACTORY.apply(bytes);
        }
    }

    /// An encoded anchor block index would not fit a Java array.
    record IndexTooLarge(long bytes, String message) implements PartitionStorageError {
        static final Fn1<IndexTooLarge, Long> FACTORY = Causes.forOneValue("An anchor block index of %d bytes cannot be encoded",
                                                                           IndexTooLarge::new);

        static IndexTooLarge indexTooLarge(long bytes) {
            return FACTORY.apply(bytes);
        }
    }

    /// The header's range holds `expected` records and the block carries `actual`.
    record RecordCountMismatch(int expected, int actual, String message) implements PartitionStorageError {
        static final Fn2<RecordCountMismatch, Integer, Integer> FACTORY = Causes.forTwoValues("The block header counts %d records and the block carries %d",
                                                                                              RecordCountMismatch::new);

        static RecordCountMismatch recordCountMismatch(int expected, int actual) {
            return FACTORY.apply(expected, actual);
        }
    }

    /// A record's offset is not the previous one plus 1 (the first must equal the block's base offset).
    record RecordsNotConsecutive(long expected, long actual, String message) implements PartitionStorageError {
        static final Fn2<RecordsNotConsecutive, Long, Long> FACTORY = Causes.forTwoValues("Block record offsets must be consecutive: expected %d, found %d",
                                                                                          RecordsNotConsecutive::new);

        static RecordsNotConsecutive recordsNotConsecutive(long expected, long actual) {
            return FACTORY.apply(expected, actual);
        }
    }

    /// The header's maximum timestamp is not the maximum timestamp of the records.
    record MaxTimestampMismatch(long header, long records, String message) implements PartitionStorageError {
        static final Fn2<MaxTimestampMismatch, Long, Long> FACTORY = Causes.forTwoValues("The block header states maximum timestamp %d and its records reach %d",
                                                                                         MaxTimestampMismatch::new);

        static MaxTimestampMismatch maxTimestampMismatch(long header, long records) {
            return FACTORY.apply(header, records);
        }
    }

    /// Index entry whose base offset is above the previous end offset + 1: offsets between them are in no block.
    record IndexGap(long expectedBase, long actualBase, String message) implements PartitionStorageError {
        static final Fn2<IndexGap, Long, Long> FACTORY = Causes.forTwoValues("Anchor block index has a gap: expected base offset %d, found %d",
                                                                             IndexGap::new);

        static IndexGap indexGap(long expectedBase, long actualBase) {
            return FACTORY.apply(expectedBase, actualBase);
        }
    }

    /// Index entry whose base offset is inside the previous entry's range.
    record IndexOverlap(long previousEnd, long base, String message) implements PartitionStorageError {
        static final Fn2<IndexOverlap, Long, Long> FACTORY = Causes.forTwoValues("Anchor block index overlaps: previous entry ends at %d, next begins at %d",
                                                                                 IndexOverlap::new);

        static IndexOverlap indexOverlap(long previousEnd, long base) {
            return FACTORY.apply(previousEnd, base);
        }
    }

    /// Index entry whose base offset is below the previous entry's base offset.
    record IndexOutOfOrder(long previousBase, long base, String message) implements PartitionStorageError {
        static final Fn2<IndexOutOfOrder, Long, Long> FACTORY = Causes.forTwoValues("Anchor block index is out of order: previous entry begins at %d, next begins at %d",
                                                                                    IndexOutOfOrder::new);

        static IndexOutOfOrder indexOutOfOrder(long previousBase, long base) {
            return FACTORY.apply(previousBase, base);
        }
    }

    /// A read below the lowest readable offset (N-11): the data was reclaimed, so the reader's cursor is no longer valid
    /// and the answer is this failure, never an empty slice.
    record CursorExpired(long offset, long lowOffset, String message) implements PartitionStorageError {
        static final Fn2<CursorExpired, Long, Long> FACTORY = Causes.forTwoValues("Offset %d is below the lowest readable offset %d: the cursor has expired",
                                                                                  CursorExpired::new);

        static CursorExpired cursorExpired(long offset, long lowOffset) {
            return FACTORY.apply(offset, lowOffset);
        }
    }

    /// The anchor index says offset `offset` is sealed, but no block of the index holds it, or storage holds no bytes
    /// for the block.
    record SealedBlockMissing(long offset, String message) implements PartitionStorageError {
        static final Fn1<SealedBlockMissing, Long> FACTORY = Causes.forOneValue("No sealed block holds offset %d",
                                                                                SealedBlockMissing::new);

        static SealedBlockMissing sealedBlockMissing(long offset) {
            return FACTORY.apply(offset);
        }
    }

    /// The log's tail holds a record at `foundOffset` but none at `offset` below it, and no sealed block holds `offset` either:
    /// records below the log's end are lost, so the read fails rather than skip them.
    record TailGap(long offset, long foundOffset, String message) implements PartitionStorageError {
        static final Fn2<TailGap, Long, Long> FACTORY = Causes.forTwoValues("The log holds no record at offset %d, but one above it at offset %d",
                                                                            TailGap::new);

        static TailGap tailGap(long offset, long foundOffset) {
            return FACTORY.apply(offset, foundOffset);
        }
    }

    /// The read that starts at `fromOffset` met a damaged frame in the log, so what it asked for cannot be answered in full: it is
    /// neither the end of the log nor a missing record, and the records found before the damage are not returned as a shorter
    /// answer. `origin` is what the log reported and names the file and the byte. Records above the damage can be read from the next
    /// confirmed index entry on. An open does not search the log, so damage in the middle of it is first noticed by a read of it.
    record LogUnreadable(String streamUid, int partition, long fromOffset, Cause origin, String message) implements PartitionStorageError, Cause.Wrapped {
        static LogUnreadable logUnreadable(String streamUid, int partition, long fromOffset, Cause origin) {
            return new LogUnreadable(streamUid,
                                     partition,
                                     fromOffset,
                                     origin,
                                     "The read from offset %d of partition %d of stream %s met damage in the log: %s".formatted(fromOffset,
                                                                                                                                partition,
                                                                                                                                streamUid,
                                                                                                                                origin.message()));
        }
    }

    /// An append came while a cut of the partition was waiting or running: the record could fall under the cut, so it is refused
    /// before it is written. The owner appends again once the cut's Promise has resolved.
    record CutPending(String streamUid, int partition, String message) implements PartitionStorageError {
        static final Fn2<CutPending, String, Integer> FACTORY = Causes.forTwoValues("Partition %2$d of stream %1$s is being cut: no append is accepted until the cut is over",
                                                                                    CutPending::new);

        static CutPending cutPending(String streamUid, int partition) {
            return FACTORY.apply(streamUid, partition);
        }
    }

    /// A restart of the log began and is not complete ([PartitionStorage#restartAt]): what the log and the sealed blocks hold is
    /// being discarded, so nothing is read or written until a restart succeeds or the partition is opened again.
    record RestartUnfinished(String streamUid, int partition, String message) implements PartitionStorageError {
        static final Fn2<RestartUnfinished, String, Integer> FACTORY = Causes.forTwoValues("Partition %2$d of stream %1$s has an unfinished restart of its log: restart it again or reopen it",
                                                                                           RestartUnfinished::new);

        static RestartUnfinished restartUnfinished(String streamUid, int partition) {
            return FACTORY.apply(streamUid, partition);
        }
    }

    /// The log is marked, for a reason this build does not know, so this build cannot say that the reason is over. A build that knows
    /// it can, and a restart replaces the mark.
    record MarkUnrecognized(String streamUid, int partition, String message) implements PartitionStorageError {
        static final Fn2<MarkUnrecognized, String, Integer> FACTORY = Causes.forTwoValues("Partition %2$d of stream %1$s is marked for a reason this build does not know: its catch-up cannot be declared finished",
                                                                                          MarkUnrecognized::new);

        static MarkUnrecognized markUnrecognized(String streamUid, int partition) {
            return FACTORY.apply(streamUid, partition);
        }
    }

    /// The log was restarted while a read from `fromOffset` ran: the block it was about to read belongs to the discarded log. A new
    /// read answers from the restarted one.
    record ReadOvertakenByRestart(long fromOffset, String message) implements PartitionStorageError {
        static final Fn1<ReadOvertakenByRestart, Long> FACTORY = Causes.forOneValue("The log was restarted during the read from offset %d: read again",
                                                                                    ReadOvertakenByRestart::new);

        static ReadOvertakenByRestart readOvertakenByRestart(long fromOffset) {
            return FACTORY.apply(fromOffset);
        }
    }

    /// A sync of write `writeSeq` cannot be confirmed: a cut that removed records covered the writes through `cutSeq`, so the
    /// record may be gone.
    record SyncOvertakenByCut(long writeSeq, long cutSeq, String message) implements PartitionStorageError {
        static final Fn2<SyncOvertakenByCut, Long, Long> FACTORY = Causes.forTwoValues("Write %d cannot be confirmed: a cut covered the writes through %d",
                                                                                       SyncOvertakenByCut::new);

        static SyncOvertakenByCut syncOvertakenByCut(long writeSeq, long cutSeq) {
            return FACTORY.apply(writeSeq, cutSeq);
        }
    }

    /// A cut from `fromOffset` would remove offsets a sealed block already holds (the sealed range ends at `sealedEnd`).
    record CutBelowSealed(long fromOffset, long sealedEnd, String message) implements PartitionStorageError {
        static final Fn2<CutBelowSealed, Long, Long> FACTORY = Causes.forTwoValues("A cut from offset %d would remove sealed offsets: the sealed range ends at %d",
                                                                                   CutBelowSealed::new);

        static CutBelowSealed cutBelowSealed(long fromOffset, long sealedEnd) {
            return FACTORY.apply(fromOffset, sealedEnd);
        }
    }

    /// A seal through `toOffset` would cover records above `committedOffset`, the highest committed offset (-1 when nothing is):
    /// a sealed block is immutable, so a record that may still be cut never enters one.
    record SealAboveCommitted(long toOffset, long committedOffset, String message) implements PartitionStorageError {
        static final Fn2<SealAboveCommitted, Long, Long> FACTORY = Causes.forTwoValues("Cannot seal through offset %d: only offsets through %d are committed",
                                                                                       SealAboveCommitted::new);

        static SealAboveCommitted sealAboveCommitted(long toOffset, long committedOffset) {
            return FACTORY.apply(toOffset, committedOffset);
        }
    }

    /// A seal asked for `[fromOffset, toOffset]`, which is empty or reaches above the durable tail.
    record NothingToSeal(long fromOffset, long toOffset, String message) implements PartitionStorageError {
        static final Fn2<NothingToSeal, Long, Long> FACTORY = Causes.forTwoValues("Nothing to seal in the range %d to %d: it is empty or above the durable tail",
                                                                                  NothingToSeal::new);

        static NothingToSeal nothingToSeal(long fromOffset, long toOffset) {
            return FACTORY.apply(fromOffset, toOffset);
        }
    }

    /// The record at `offset`, packed alone, makes a block of `blockBytes`, over the instance's maximum block size of `maxBytes`:
    /// no seal can cover it, so the log keeps it and every record after it.
    record RecordExceedsBlock(long offset, long blockBytes, long maxBytes, String message) implements PartitionStorageError {
        static final Fn3<RecordExceedsBlock, Long, Long, Long> FACTORY = Causes.forThreeValues("The record at offset %d needs a block of %d bytes, over the maximum block size of %d bytes",
                                                                                               RecordExceedsBlock::new);

        static RecordExceedsBlock recordExceedsBlock(long offset, long blockBytes, long maxBytes) {
            return FACTORY.apply(offset, blockBytes, maxBytes);
        }
    }

    /// The log returned `found` records for a seal range that holds `expected`.
    record SealRangeIncomplete(int expected, int found, String message) implements PartitionStorageError {
        static final Fn2<SealRangeIncomplete, Integer, Integer> FACTORY = Causes.forTwoValues("The seal range holds %d records, the log returned %d",
                                                                                              SealRangeIncomplete::new);

        static SealRangeIncomplete sealRangeIncomplete(int expected, int found) {
            return FACTORY.apply(expected, found);
        }
    }

    /// A storage tier outside the streams tier set (I-11): `MemoryTier`, `LocalDiskTier` and `RemoteTier` only.
    record TierRefused(String tierType, String message) implements PartitionStorageError {
        static final Fn1<TierRefused, String> FACTORY = Causes.forOneValue("Tier %s is not allowed on the streams path: only MemoryTier, LocalDiskTier and RemoteTier are",
                                                                           TierRefused::new);

        static TierRefused tierRefused(String tierType) {
            return FACTORY.apply(tierType);
        }
    }

    /// An owner-epoch log key that is not the `t<term>.<seq>` form this storage writes.
    record EpochKeyMalformed(String token, String message) implements PartitionStorageError {
        static final Fn1<EpochKeyMalformed, String> FACTORY = Causes.forOneValue("Not a stream owner-epoch key: '%s'",
                                                                                 EpochKeyMalformed::new);

        static EpochKeyMalformed epochKeyMalformed(String token) {
            return FACTORY.apply(token);
        }
    }

    /// A record of the log has no owner epoch attributed to its offset: every record is written attributed, so a log
    /// that holds one was not written by this storage.
    record RecordUnattributed(long offset, String message) implements PartitionStorageError {
        static final Fn1<RecordUnattributed, Long> FACTORY = Causes.forOneValue("The log record at offset %d has no owner epoch",
                                                                                RecordUnattributed::new);

        static RecordUnattributed recordUnattributed(long offset) {
            return FACTORY.apply(offset);
        }
    }

    /// The partition storage was closed: no member answers after `close`, so none reads or writes the released buffer.
    record Closed(String streamUid, int partition, String message) implements PartitionStorageError {
        static final Fn2<Closed, String, Integer> FACTORY = Causes.forTwoValues("Partition %2$d of stream %1$s is closed",
                                                                                Closed::new);

        static Closed closed(String streamUid, int partition) {
            return FACTORY.apply(streamUid, partition);
        }
    }

    /// A memory partition was offered a storage instance that is not memory-only: `tiers` lists its tier levels. A memory
    /// stream never claims durability, so it refuses an instance that could be read as durable.
    record DurableInstanceRefused(String instance, String tiers, String message) implements PartitionStorageError {
        static final Fn2<DurableInstanceRefused, String, String> FACTORY = Causes.forTwoValues("Storage instance %s is not memory-only: its tiers are %s",
                                                                                               DurableInstanceRefused::new);

        static DurableInstanceRefused durableInstanceRefused(String instance, String tiers) {
            return FACTORY.apply(instance, tiers);
        }
    }

    /// A truncation reaches below `sealedOffset`: sealed blocks are immutable, only the unsealed tail is cut.
    record TruncateBelowSealed(long fromOffset, long sealedOffset, String message) implements PartitionStorageError {
        static final Fn2<TruncateBelowSealed, Long, Long> FACTORY = Causes.forTwoValues("Cannot truncate from offset %d: offsets below %d are sealed",
                                                                                        TruncateBelowSealed::new);

        static TruncateBelowSealed truncateBelowSealed(long fromOffset, long sealedOffset) {
            return FACTORY.apply(fromOffset, sealedOffset);
        }
    }

    /// Fixed-text refusals of a memory partition's configuration.
    enum MemoryConfig implements PartitionStorageError {
        BYTE_CAP_NOT_POSITIVE("A memory partition's byte cap must be at least 1"),
        CHUNK_BYTES_NOT_POSITIVE("A memory partition's chunk size must be at least 1");
        private final String message;
        MemoryConfig(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }
}
