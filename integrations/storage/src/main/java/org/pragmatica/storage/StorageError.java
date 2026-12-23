package org.pragmatica.storage;

import org.pragmatica.lang.Cause;


/// Storage error hierarchy.
public sealed interface StorageError extends Cause {
    record BlockNotFound(BlockId blockId) implements StorageError {
        static BlockNotFound blockNotFound(BlockId blockId) {
            return new BlockNotFound(blockId);
        }

        @Override
        public String message() {
            return "Block not found: " + blockId;
        }
    }

    /// [StorageInstance#createRef] on a block this node only cached (read or prefetched here, never written): a
    /// name would make it a held block with no durable copy behind it. Write the block, or read it from where it
    /// is held.
    record CacheOnlyBlock(BlockId blockId) implements StorageError {
        static CacheOnlyBlock cacheOnlyBlock(BlockId blockId) {
            return new CacheOnlyBlock(blockId);
        }

        @Override
        public String message() {
            return "Block " + blockId + " is only cached on this node; it cannot be referenced until it is written here";
        }
    }

    record IntegrityError(BlockId expected, BlockId actual) implements StorageError {
        static IntegrityError integrityError(BlockId expected, BlockId actual) {
            return new IntegrityError(expected, actual);
        }

        @Override
        public String message() {
            return "Integrity check failed: expected " + expected + ", got " + actual;
        }
    }

    /// A write of more bytes than the instance's maximum block size ([StorageInstance#DEFAULT_MAX_BLOCK_BYTES] unless
    /// the instance was built with another). Nothing was claimed or written. Split the content into smaller blocks.
    record BlockTooLarge(long size, long maxBytes) implements StorageError {
        static BlockTooLarge blockTooLarge(long size, long maxBytes) {
            return new BlockTooLarge(size, maxBytes);
        }

        @Override
        public String message() {
            return "Block of " + size + " bytes exceeds the maximum block size of " + maxBytes + " bytes";
        }
    }

    record TierFull(TierLevel tier, long usedBytes, long maxBytes) implements StorageError {
        static TierFull tierFull(TierLevel tier, long usedBytes, long maxBytes) {
            return new TierFull(tier, usedBytes, maxBytes);
        }

        @Override
        public String message() {
            return tier + " tier full: " + usedBytes + "/" + maxBytes + " bytes";
        }
    }

    /// The volume under the node's storage is too full for this write ([AhseDiskGuard], C-STR-Q10): after the bytes of
    /// writes already admitted and in flight, `requestedBytes` more would take the usable space below `floorBytes` --
    /// the critical watermark for an ordinary write; the hard floor for a seal's block and for the anchor write of a seal
    /// or of retention; the hard floor plus one maximum block and one maximum anchor write for a log rewrite. Refused
    /// before any byte or file was written. Retryable: it passes once reclaim or an operator frees space. Distinct from
    /// [TierFull], a tier's own configured cap.
    record StorageFull(long availableBytes, long requestedBytes, long floorBytes) implements StorageError, Cause.Transient {
        static StorageFull storageFull(long availableBytes, long requestedBytes, long floorBytes) {
            return new StorageFull(availableBytes, requestedBytes, floorBytes);
        }

        @Override
        public String clientMessage() {
            return "Storage is full; retry once space is freed";
        }

        @Override
        public String message() {
            return "Storage volume full: " + availableBytes
                 + " usable bytes after in-flight writes, a write of " + requestedBytes
                 + " bytes would go below the " + floorBytes
                 + "-byte floor";
        }
    }

    record WriteError(String detail) implements StorageError {
        @Override
        public String clientMessage() {
            return "Storage write failed";
        }

        static WriteError writeError(String detail) {
            return new WriteError(detail);
        }

        @Override
        public String message() {
            return "Storage write error: " + detail;
        }
    }

    record ReadError(String detail) implements StorageError {
        @Override
        public String clientMessage() {
            return "Storage read failed";
        }

        static ReadError readError(String detail) {
            return new ReadError(detail);
        }

        @Override
        public String message() {
            return "Storage read error: " + detail;
        }
    }

    /// #858 C1: a read reached a DHT-backed tier before its post-formation encryption-marker check
    /// admitted it, and the admission bound (`DhtStorageTier`'s local copy of
    /// `StorageFactory#DHT_MARKER_TIMEOUT`) elapsed while it was still pending -- distinct from the
    /// tier being REFUSED (that fails immediately with the refusal cause, e.g.
    /// `EncryptionError.EncryptedTierRequiresKeyring`, never this one). No package-private static
    /// factory here, unlike this file's other records -- the only constructor is
    /// `DhtStorageTier` in `org.pragmatica.aether.storage`, a different package, so a
    /// package-private factory would be unreachable from it (see `EncryptionError`'s bare-constructor
    /// records for the same cross-package precedent). Recovery: none from the read path -- retry once
    /// `start()`'s marker check has resolved the tier's admission gate. #1052: that check retries while
    /// the DHT cannot answer, and the node reports not-ready (`/health/ready` component
    /// `dht-admission`) until it completes, so this error can outlast one admission bound. Check the
    /// node's logs for the attempt failures.
    record TierNotAdmitted(String instanceName, long timeoutMillis) implements StorageError {
        @Override
        public String message() {
            return "DHT tier '" + instanceName + "' not yet admitted (waited " + timeoutMillis + "ms)";
        }
    }

    /// [StorageInstance#openLog] on an instance built without a log root: it has nowhere on local
    /// disk to put a log, and a log is never placed on any other tier (#1567).
    record LogsUnsupported(String instanceName) implements StorageError {
        static LogsUnsupported logsUnsupported(String instanceName) {
            return new LogsUnsupported(instanceName);
        }

        @Override
        public String message() {
            return "Storage instance '" + instanceName + "' has no log root; it cannot open append logs";
        }
    }

    /// [AppendLog.Opener#inspect] on an opener that cannot look at a log without opening it. The extent is
    /// UNKNOWN, which is not the same as empty.
    record InspectUnsupported(String logName) implements StorageError {
        static InspectUnsupported inspectUnsupported(String logName) {
            return new InspectUnsupported(logName);
        }

        @Override
        public String message() {
            return "Append log '" + logName + "' cannot be inspected without opening it";
        }
    }

    /// A log name outside the log-name grammar (see [StorageInstance#openLog]): blank, absolute, climbing with `.` or
    /// `..`, holding a backslash, whitespace, a non-ASCII character or an empty segment.
    record InvalidLogName(String name) implements StorageError {
        static InvalidLogName invalidLogName(String name) {
            return new InvalidLogName(name);
        }

        @Override
        public String message() {
            return "Invalid append-log name '" + name + "': must be a relative path under the log root";
        }
    }

    /// #2836: a log name whose first `/`-segment is one of the names the storage keeps for its own files
    /// (`STORAGE_ID`, `CLAIM`, `LOCK`, `aside`), compared case-insensitively. A stream log is `<stream>@<incarnation>/<partition>`, so
    /// `aside@1/0` is an ordinary log name; only the bare segment is reserved.
    record ReservedLogName(String name) implements StorageError {
        static ReservedLogName reservedLogName(String name) {
            return new ReservedLogName(name);
        }

        @Override
        public String message() {
            return "Append-log name '" + name + "' is reserved for the storage's own files";
        }
    }

    /// [StorageInstance#seal] on an instance with no durable tier ([StorageTier#isDurable]): the block
    /// could not be made to survive a power loss, so the range is not sealed and its log keeps it (#1567).
    /// Recovery: configure a local-disk tier for the instance; the sealer retries.
    record NoDurableTier(String instanceName) implements StorageError {
        static NoDurableTier noDurableTier(String instanceName) {
            return new NoDurableTier(instanceName);
        }

        @Override
        public String message() {
            return "Storage instance '" + instanceName + "' has no durable tier; refusing to seal";
        }
    }

    record InvalidSealRange(long fromOffset, long toOffset) implements StorageError {
        static InvalidSealRange invalidSealRange(long fromOffset, long toOffset) {
            return new InvalidSealRange(fromOffset, toOffset);
        }

        @Override
        public String message() {
            return "Invalid seal range [" + fromOffset + "-" + toOffset + "]";
        }
    }

    /// A tier asked for an operation it does not provide (A2b): [StorageTier#scan], [StorageTier#stat] or
    /// [StorageTier#touch] on a tier that keeps no enumeration or no write time of its blocks -- the in-memory DHT tier
    /// today. Never read as "nothing there": a sweep or a freshness check that cannot ask the tier must not act as if the
    /// tier were empty or the block stale.
    record OperationUnsupported(TierLevel tier, String operation) implements StorageError {
        static OperationUnsupported operationUnsupported(TierLevel tier, String operation) {
            return new OperationUnsupported(tier, operation);
        }

        @Override
        public String message() {
            return "Tier " + tier + " does not support " + operation;
        }
    }

    /// A [StorageTier#scan] or [KeyShard] request that names nothing valid: a shard outside its count, a count outside
    /// 1..256, a page limit below 1, or a cursor no scan handed out.
    record InvalidScan(String detail) implements StorageError {
        static InvalidScan invalidScan(String detail) {
            return new InvalidScan(detail);
        }

        @Override
        public String message() {
            return "Invalid scan: " + detail;
        }
    }

    /// [StorageInstance#ensureHeld] for a tier level the instance does not have.
    record NoSuchTier(String instanceName, TierLevel tier) implements StorageError {
        static NoSuchTier noSuchTier(String instanceName, TierLevel tier) {
            return new NoSuchTier(instanceName, tier);
        }

        @Override
        public String message() {
            return "Storage instance '" + instanceName + "' has no " + tier + " tier";
        }
    }
}
