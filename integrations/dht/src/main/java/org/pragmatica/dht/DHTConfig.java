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
package org.pragmatica.dht;

import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Configuration for the distributed hash table.
///
/// @param replicationFactor number of copies of each piece of data (including primary).
///                          Use 0 for full replication (all nodes store everything).
/// @param writeQuorum       minimum number of successful writes for operation to succeed
/// @param readQuorum        minimum number of successful reads for operation to succeed
/// @param operationTimeout  timeout for individual DHT operations
/// @param retryPolicy       bounded retry policy for transient failures on both the DHT
///                          write path (`ArtifactStore.dhtPutWithRetry`/`storagePutWithRetry`)
///                          and the DHT read/resolve path
///                          (`ArtifactStore.dhtGetWithRetry`/`storageGetWithRetry`). All
///                          backoff durations are typed `TimeSpan`, configurable here — no
///                          hardcoded millis literals at the call site.
public record DHTConfig(int replicationFactor,
                        int writeQuorum,
                        int readQuorum,
                        TimeSpan operationTimeout,
                        DhtRetryPolicy retryPolicy) {
    /// Bounded retry policy for transient DHT failures.
    ///
    /// `maxAttempts` is the TOTAL number of attempts (initial + retries); a value of 3 means
    /// one initial try plus up to two retries. `backoff` holds the inter-attempt delays as
    /// `TimeSpan` values; the delay before retry N is `backoff.get(min(N-1, backoff.size()-1))`,
    /// so the last entry is reused if there are more retries than configured delays.
    ///
    /// @param maxAttempts total attempts before surfacing the last failure (>= 1)
    /// @param backoff     inter-attempt delays as `TimeSpan` (non-empty)
    public record DhtRetryPolicy(int maxAttempts, List<TimeSpan> backoff) {
        public DhtRetryPolicy {
            backoff = List.copyOf(backoff);
        }

        /// Delay to wait before the retry that follows the given zero-based attempt index.
        /// Clamps to the last configured backoff entry when retries outnumber delays.
        public TimeSpan backoffFor(int attempt) {
            return backoff.get(Math.min(attempt, backoff.size() - 1));
        }
    }

    /// Default bounded retry: 3 total attempts with 100ms / 250ms / 500ms backoff.
    /// Mirrors the former `ArtifactStore.MAX_DHT_PUT_ATTEMPTS` + `DHT_PUT_BACKOFF_MS`
    /// constants, now expressed as configurable `TimeSpan` values.
    public static final DhtRetryPolicy DEFAULT_RETRY_POLICY = new DhtRetryPolicy(3,
                                                                                 List.of(timeSpan(100).millis(),
                                                                                         timeSpan(250).millis(),
                                                                                         timeSpan(500).millis()));

    /// Backward-compatible constructor that applies the default retry policy.
    /// Retained so existing call sites supplying only quorum + timeout keep compiling.
    public DHTConfig(int replicationFactor, int writeQuorum, int readQuorum, TimeSpan operationTimeout) {
        this(replicationFactor, writeQuorum, readQuorum, operationTimeout, DEFAULT_RETRY_POLICY);
    }

    /// Full replication marker - all nodes store all data.
    public static final int FULL_REPLICATION = 0;
    /// Default operation timeout for individual DHT get/put operations.
    ///
    /// Set to 30s (was 10s) to give headroom for cluster bootstrap and
    /// parallel-suite-load latency. The deploy chain `/api/blueprints/deploy` →
    /// `BlueprintService.publishFromArtifact` → `BuiltinRepository` →
    /// `ArtifactStore.resolveWithMetadata` → `dht.get(metaKey)` bottlenecks on
    /// this timeout. With longer node identifiers (post NodeId-as-container-name
    /// migration) plus still-settling QUIC connections during cluster bootstrap,
    /// a 10s budget routinely breaches and surfaces as
    /// `Promise timed out after 10000ms` HTTP 500 on the deploy endpoint.
    /// `RemoteRepository`, `ArtifactStore.DEPLOY_TIMEOUT`, and
    /// `LocalRepository.localRepository(Path)` are already at 30s — this aligns
    /// the DHT operation budget with the rest of the deploy pipeline.
    public static final TimeSpan DEFAULT_TIMEOUT = timeSpan(30).seconds();

    private static final Cause INVALID_REPLICATION = Causes.cause("replicationFactor must be >= 0 (0 = full replication)");

    private static final Cause INVALID_WRITE_QUORUM = Causes.cause("writeQuorum must be between 1 and replicationFactor");

    private static final Cause INVALID_READ_QUORUM = Causes.cause("readQuorum must be between 1 and replicationFactor");

    /// Default configuration: 3 replicas, quorum of 2 for both reads and writes.
    public static final DHTConfig DEFAULT = new DHTConfig(3, 2, 2, DEFAULT_TIMEOUT, DEFAULT_RETRY_POLICY);
    /// Single-node configuration for testing.
    public static final DHTConfig SINGLE_NODE = new DHTConfig(1, 1, 1, DEFAULT_TIMEOUT, DEFAULT_RETRY_POLICY);
    /// Cache configuration: single replica for ephemeral cache data.
    public static final DHTConfig CACHE_DEFAULT = new DHTConfig(1, 1, 1, DEFAULT_TIMEOUT, DEFAULT_RETRY_POLICY);

    /// Full replication configuration - every node stores all data (replicationFactor sentinel 0 → clusterSize).
    ///
    /// Quorums: R = W = `N / 2 + 1`, a majority, where N is the ring size at the operation
    /// ([#effectiveWriteQuorum], [#effectiveReadQuorum]); the quorum components of this constant are not read.
    /// An acknowledged write is therefore read at an unchanged membership and after any single node joins or
    /// leaves between the write and the read. Two or more membership changes without repair are not covered
    /// (for example a jump from 2 to 5 nodes): FULL has no repair, and such a read can answer "absent".
    ///
    /// **Not linearizable** (see [#hasQuorumOverlap]). A replica outside the write majority receives the write
    /// asynchronously, and — because FULL also disables background anti-entropy (`DHTAntiEntropy`) and
    /// rebalancing — a dropped replication is not self-healed.
    public static final DHTConfig FULL = new DHTConfig(FULL_REPLICATION, 1, 1, DEFAULT_TIMEOUT, DEFAULT_RETRY_POLICY);

    /// Create a DHT configuration with validation.
    public static Result<DHTConfig> dhtConfig(int replicationFactor, int writeQuorum, int readQuorum) {
        return dhtConfig(replicationFactor, writeQuorum, readQuorum, DEFAULT_TIMEOUT);
    }

    /// Create a DHT configuration with validation and custom timeout.
    public static Result<DHTConfig> dhtConfig(int replicationFactor,
                                              int writeQuorum,
                                              int readQuorum,
                                              TimeSpan operationTimeout) {
        return dhtConfig(replicationFactor, writeQuorum, readQuorum, operationTimeout, DEFAULT_RETRY_POLICY);
    }

    /// Create a DHT configuration with validation, custom timeout, and retry policy.
    public static Result<DHTConfig> dhtConfig(int replicationFactor,
                                              int writeQuorum,
                                              int readQuorum,
                                              TimeSpan operationTimeout,
                                              DhtRetryPolicy retryPolicy) {
        if (replicationFactor < 0) {
            return INVALID_REPLICATION.result();
        }

        if (replicationFactor > 0) {
            if (writeQuorum < 1 || writeQuorum > replicationFactor) {
                return INVALID_WRITE_QUORUM.result();
            }

            if (readQuorum < 1 || readQuorum > replicationFactor) {
                return INVALID_READ_QUORUM.result();
            }
        }

        return Result.success(new DHTConfig(replicationFactor, writeQuorum, readQuorum, operationTimeout, retryPolicy));
    }

    /// This config with the replication semantics of streams (#1777 track 1): `replicationFactor` copies, a write
    /// acked by `confirmationFactor` of them, and a read of `replicationFactor - confirmationFactor + 1`, so
    /// R + W = RF + 1 > RF and every read meets at least one replica that acked the last write. Timeout and
    /// retry policy are kept. Validated like any other config: `1 <= confirmationFactor <= replicationFactor`.
    public Result<DHTConfig> withFactors(int replicationFactor, int confirmationFactor) {
        return dhtConfig(replicationFactor,
                         confirmationFactor,
                         replicationFactor - confirmationFactor + 1,
                         operationTimeout,
                         retryPolicy);
    }

    /// Check if this is full replication mode (all nodes store everything).
    public boolean isFullReplication() {
        return replicationFactor == FULL_REPLICATION;
    }

    /// Whether the configured read and write quorums overlap (`R + W > N`).
    ///
    /// Quorum overlap guarantees the read set intersects the last quorum-acked write set, so at least one
    /// responding replica HOLDS the most recent write. It is **necessary but NOT sufficient for linearizable
    /// reads** in this implementation: nothing at runtime enforces the overlap, so the replicas read may all miss
    /// the latest acked write. The read path (`QuorumCollector.newestEntryCollector`) returns the entry newest
    /// by (owner epoch, version) among the `readQuorum` responses collected, tombstones included; there is no
    /// read-repair on the normal hit path (a bounded fallback on a quorum miss does read-repair a stranded
    /// copy), so a stale replica can still be returned. FULL replication (replicationFactor sentinel 0) reports
    /// overlap: its quorums are majorities of the ring size, so they overlap at an unchanged membership and across
    /// a single join or leave, not across two or more changes (see the `FULL` constant). Configuration
    /// introspection only; no runtime path consumes this.
    public boolean hasQuorumOverlap() {
        return isFullReplication() || readQuorum + writeQuorum > replicationFactor;
    }

    /// Get effective replication factor for a given cluster size.
    /// For full replication, returns cluster size. Otherwise returns configured value.
    public int effectiveReplicationFactor(int clusterSize) {
        return isFullReplication()
               ? clusterSize
               : Math.min(replicationFactor, clusterSize);
    }

    /// Get effective write quorum for a given cluster size.
    /// For full replication, returns a majority of the cluster (`clusterSize / 2 + 1`).
    /// Otherwise caps at effective replication factor to prevent impossible quorum.
    public int effectiveWriteQuorum(int clusterSize) {
        return isFullReplication()
               ? clusterSize / 2 + 1
               : Math.min(writeQuorum, effectiveReplicationFactor(clusterSize));
    }

    /// Get effective read quorum for a given cluster size.
    /// For full replication, returns a majority of the cluster (`clusterSize / 2 + 1`), one more than the smallest
    /// set that meets a write majority at even sizes, so that it still meets it after a single join or leave.
    /// Otherwise caps at effective replication factor to prevent impossible quorum.
    public int effectiveReadQuorum(int clusterSize) {
        return isFullReplication()
               ? clusterSize / 2 + 1
               : Math.min(readQuorum, effectiveReplicationFactor(clusterSize));
    }
}
