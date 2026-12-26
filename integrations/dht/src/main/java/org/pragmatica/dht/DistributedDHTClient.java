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

import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Deadline;
import org.pragmatica.utility.IdGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Distributed DHT client with quorum-based reads and writes.
/// Routes operations to responsible nodes via consistent hashing and DHTNetwork.
public final class DistributedDHTClient implements DHTClient {
    private static final Logger log = LoggerFactory.getLogger(DistributedDHTClient.class);
    /// Upper bound on the resolve-time fallback ring probe (issue #428, C2): after an R-set quorum
    /// MISS, at most this many ring members OUTSIDE the R-set are probed for a stranded copy. Keeps
    /// the mitigation a bounded, best-effort cache-warmth pass rather than an unbounded ring scan.
    private static final int DEFAULT_FALLBACK_PROBE_LIMIT = 8;
    /// Upper bound on replacement requests a single quorum read may issue after its targets depart
    /// the ring mid-read (each departed target costs at most one). Bounds the work a churning ring can
    /// inflict on one read; past it the departed slot fails instead of being replaced.
    private static final int DEFAULT_READ_REISSUE_LIMIT = 3;
    private static final HexFormat HEX = HexFormat.of();
    /// The evidence wait of a write acknowledged on its own slot is the operation timeout divided by this (v1882 r9b).
    private static final long EVIDENCE_WAIT_DIVISOR = 10L;
    /// The states of an operation's pending mark: not yet claimed, claimed, and ended (v1882 r12 F19).
    private static final int MARK_IDLE = 0;
    private static final int MARK_HELD = 1;
    private static final int MARK_ENDED = 2;

    private final DHTNode node;
    private final DHTNetwork network;
    /// The replication this client places keys and sizes quorums with: the node's live, committed replication for
    /// the base client (#1777 track 1), or a namespace's own declaration for a scoped one.
    private final Supplier<DHTConfig> config;
    private final OwnerEpochSource ownerEpochSource;
    private final ResolveFallbackObserver fallbackObserver;
    /// Pending operations indexed by correlation ID. One map is shared by a base client and every instance
    /// derived from it ([#scoped], [#withResolveFallbackObserver]): the node routes replies to a single
    /// instance, and correlation IDs are globally unique, so a reply finds the collector that issued it
    /// whichever instance receives it (#1776). Configuration stays per instance; only reply lookup is shared.
    private final ConcurrentHashMap<String, PendingOperation<?>> pendingOps;

    private final java.util.concurrent.atomic.AtomicInteger liveExpiries = new java.util.concurrent.atomic.AtomicInteger();

    private record PendingOperation<T>(QuorumCollector<T> collector) {}

    private DistributedDHTClient(DHTNode node,
                                 DHTNetwork network,
                                 Supplier<DHTConfig> config,
                                 OwnerEpochSource ownerEpochSource,
                                 ResolveFallbackObserver fallbackObserver,
                                 ConcurrentHashMap<String, PendingOperation<?>> pendingOps) {
        this.node = node;
        this.network = network;
        this.config = config;
        this.ownerEpochSource = ownerEpochSource;
        this.fallbackObserver = fallbackObserver;
        this.pendingOps = pendingOps;
    }

    /// Create a distributed DHT client at the unfenced epoch floor ([OwnerEpochSource#zero]).
    ///
    /// @param node    local DHT node for handling local storage operations
    /// @param network DHT network for inter-node messaging
    /// @param config  DHT configuration (replication factor, quorum sizes)
    public static DistributedDHTClient distributedDHTClient(DHTNode node, DHTNetwork network, DHTConfig config) {
        return new DistributedDHTClient(node,
                                        network,
                                        () -> config,
                                        OwnerEpochSource.zero(),
                                        ResolveFallbackObserver.noop(),
                                        new ConcurrentHashMap<>());
    }

    /// Create a distributed DHT client that stamps every put with the node's current owner epoch
    /// from `ownerEpochSource` (#345 piece 1c), so replicas can fence a deposed owner's write.
    ///
    /// @param node             local DHT node for handling local storage operations
    /// @param network          DHT network for inter-node messaging
    /// @param config           DHT configuration (replication factor, quorum sizes)
    /// @param ownerEpochSource ambient source of this node's current owner epoch for stamping puts
    public static DistributedDHTClient distributedDHTClient(DHTNode node,
                                                            DHTNetwork network,
                                                            DHTConfig config,
                                                            OwnerEpochSource ownerEpochSource) {
        return new DistributedDHTClient(node,
                                        network,
                                        () -> config,
                                        ownerEpochSource,
                                        ResolveFallbackObserver.noop(),
                                        new ConcurrentHashMap<>());
    }

    /// Create a distributed DHT client that follows the node's LIVE replication ([DHTNode#config]): the cluster's
    /// committed `[replication]` factors, re-read on every operation so a committed change takes effect without a
    /// restart (#1777 track 1). Stamps every put with the node's current owner epoch like
    /// [#distributedDHTClient(DHTNode, DHTNetwork, DHTConfig, OwnerEpochSource)].
    public static DistributedDHTClient distributedDHTClient(DHTNode node,
                                                            DHTNetwork network,
                                                            OwnerEpochSource ownerEpochSource) {
        return new DistributedDHTClient(node,
                                        network,
                                        node::config,
                                        ownerEpochSource,
                                        ResolveFallbackObserver.noop(),
                                        new ConcurrentHashMap<>());
    }

    /// Return a client that reports resolve-time alternate-target fallback outcomes (issue #428, C2)
    /// to `observer`. Additive and non-mutating: the base factories default to
    /// [ResolveFallbackObserver#noop], so existing callers and their R-set quorum contract are
    /// unaffected; the aether layer wires a real observer to surface fallback hits/misses.
    ///
    /// @param observer sink for fallback-resolved and unresolved-after-fallback notifications
    public DistributedDHTClient withResolveFallbackObserver(ResolveFallbackObserver observer) {
        return new DistributedDHTClient(node, network, config, ownerEpochSource, observer, pendingOps);
    }

    @Override
    public DHTClient scoped(DHTConfig scopedConfig) {
        return scoped(() -> scopedConfig);
    }

    /// A client for a namespace with its own declared replication, read on every operation so a committed change
    /// of the declaration takes effect without a restart (#1777 track 1, e.g. the cache's `[cache]` factors).
    public DistributedDHTClient scoped(Supplier<DHTConfig> scopedConfig) {
        return new DistributedDHTClient(node, network, scopedConfig, ownerEpochSource, fallbackObserver, pendingOps);
    }

    @Override
    public DHTConfig config() {
        return config.get();
    }

    @Override
    public Promise<Option<byte[]>> get(byte[] key) {
        return quorumRead(key,
                          readDeadlineNanos(),
                          () -> config.get()
                                      .operationTimeout(),
                          Deadline.current());
    }

    /// The quorum read behind [#get(byte[])] and behind a verified read's fallback. No request frame outlives its
    /// caller's wait for a disconnected peer (#2073): the first reads expire by `deadlineNanos`, a probe by `probeWait`
    /// as it stands when the probe is sent. `callerDeadline`, taken on the caller's thread, further bounds each of those
    /// frames, including the ones sent from callbacks; it does not shorten the operation itself.
    private Promise<Option<byte[]>> quorumRead(byte[] key,
                                               long deadlineNanos,
                                               Supplier<TimeSpan> probeWait,
                                               Deadline callerDeadline) {
        if (!node.replicationResolved()) {
            return DHTError.REPLICATION_UNRESOLVED.promise();
        }

        var targets = targetNodes(key);

        if (targets.isEmpty()) {
            return DHTError.NO_AVAILABLE_NODES.promise();
        }

        var quorum = config.get().effectiveReadQuorum(node.ring().nodeCount());

        if (quorumUnreachable(targets, quorum)) {
            return DHTError.quorumNotReached(quorum,
                                             targets.size())
                           .promise();
        }

        Promise<Option<DHTMessage.KeyValue>> promise = Promise.promise();
        var collector = QuorumCollector.newestEntryCollector(quorum, targets.size(), promise);
        var read = InFlightRead.inFlightRead(key, collector, deadlineNanos, callerDeadline, DEFAULT_READ_REISSUE_LIMIT);
        var unsubscribe = node.ring().onNodeRemoved(departed -> reissueAfterDeparture(read, departed));
        // every original target is addressed before the first dispatch, so a departure landing mid-loop can
        // never pick a not-yet-dispatched target as its replacement (one replica must never fill two slots)
        targets.forEach(read::markAddressed);
        targets.forEach(target -> dispatchRead(read, target));

        return promise.timeout(config.get().operationTimeout())
                      .withResult(_ -> unsubscribe.run())
                      .flatMap(quorumResult -> resolveOrFallback(key,
                                                                 quorumResult,
                                                                 collector,
                                                                 targets.size(),
                                                                 () -> frameTtl(callerDeadline,
                                                                                probeWait.get())));
    }

    /// Verified single-replica read (A6, spec A3b), hedged (D2) and gated by freshness (D4).
    ///
    /// The local engine is asked first when this node is a replica, then the other live replicas in ring order; the
    /// next replica is asked as soon as the previous one answered with a miss or has not answered within the hedge
    /// delay ([RepairPlane#hedgeDelay], 200 ms by default). The first copy that hashes to `sha256` wins. A replica
    /// answers only while it is fresh for the key's partition ([DHTNode#verifiedReadServable]); a replica that is not,
    /// a peer that speaks only the legacy protocol (it would drop the request), a tombstone, a failure and a hash
    /// mismatch are all misses. Moving past a replica is counted ([RepairPlane#verifiedReadFallbacks]; a mismatch also
    /// as [RepairPlane#verifiedReadMismatches]).
    ///
    /// When no replica yields a verified copy, the quorum [#get(byte[])] decides — its tombstone ordering and its
    /// bounded fallback probe (#428) — and its answer is returned only if it, too, hashes right. The verified phase may
    /// use half the operation timeout and the quorum fallback the rest, so the whole read is bounded by ONE operation
    /// timeout. Returning one replica's copy is sound only because the key names the bytes: a verified copy cannot be
    /// stale. A replica that missed a remove can serve the removed block's bytes only while it is fresh, which bounds
    /// that window by the freshness window ([RepairPlane]).
    @Override
    public Promise<Option<byte[]>> getContentAddressed(byte[] key, byte[] sha256) {
        return contentAddressed(key, sha256, false);
    }

    /// The exists of a content-addressed key, by the same gated, hedged path as [#getContentAddressed] (D5): positive
    /// exactly when a fresh replica holds a copy that hashes to `sha256`, or else when the quorum read returns one. A
    /// remote replica checks the hash itself and returns no bytes.
    @Override
    public Promise<Boolean> existsContentAddressed(byte[] key, byte[] sha256) {
        return contentAddressed(key, sha256, true).map(Option::isPresent);
    }

    private Promise<Option<byte[]>> contentAddressed(byte[] key, byte[] sha256, boolean existsOnly) {
        if (!node.replicationResolved()) {
            return DHTError.REPLICATION_UNRESOLVED.promise();
        }

        var callerDeadline = Deadline.current();
        var candidates = localFirst(targetNodes(key));
        var startNanos = System.nanoTime();
        var timeoutNanos = config.get().operationTimeout().nanos();
        var phaseDeadline = startNanos + timeoutNanos / 2;
        var readDeadline = startNanos + timeoutNanos;

        return candidates.isEmpty()
               ? DHTError.NO_AVAILABLE_NODES.promise()
               : HedgedRead.hedgedRead(candidates,
                                       target -> verifiedProbe(target,
                                                               key,
                                                               sha256,
                                                               existsOnly,
                                                               phaseDeadline,
                                                               callerDeadline),
                                       node.repair().hedgeDelay(),
                                       node.repair()::noteVerifiedReadFallback)
                           .flatMap(found -> orQuorum(found, key, sha256, readDeadline, callerDeadline));
    }

    private Promise<Option<byte[]>> orQuorum(Option<byte[]> found,
                                             byte[] key,
                                             byte[] sha256,
                                             long readDeadline,
                                             Deadline callerDeadline) {
        return found.isPresent()
               ? Promise.success(found)
               : quorumVerified(key, sha256, readDeadline, callerDeadline);
    }

    private List<NodeId> localFirst(List<NodeId> targets) {
        return targets.contains(node.nodeId())
               ? Stream.concat(Stream.of(node.nodeId()),
                               targets.stream().filter(target -> !target.equals(node.nodeId())))
                       .toList()
               : targets;
    }

    /// One candidate's verified answer, or a miss; never a failure.
    private Promise<Option<byte[]>> verifiedProbe(NodeId target,
                                                  byte[] key,
                                                  byte[] sha256,
                                                  boolean existsOnly,
                                                  long deadlineNanos,
                                                  Deadline callerDeadline) {
        if (target.equals(node.nodeId())) {
            return localVerified(key, sha256);
        }

        return node.repair()
                   .isLegacyPeer(target)
               ? Promise.success(none())
               : remoteVerified(target, key, sha256, existsOnly, deadlineNanos, callerDeadline);
    }

    /// The local replica answers under the same freshness gate a remote one applies to itself. A store that cannot be
    /// read is a miss (FER: the read moves to the next replica).
    private Promise<Option<byte[]>> localVerified(byte[] key, byte[] sha256) {
        return node.verifiedReadServable(node.ring().partitionFor(key))
               ? node.storage()
                     .getEntry(key)
                     .map(entry -> localHashChecked(entry, sha256))
                     .recover(_ -> none())
               : Promise.success(none());
    }

    /// A node closed to reads misses, as a remote one refuses (#4457): the read moves to the next replica.
    private Option<byte[]> localHashChecked(Option<DHTMessage.KeyValue> entry, byte[] sha256) {
        return node.closedToReads()
               ? none()
               : hashCheckedValue(entry, sha256, "the local replica");
    }

    /// A remote replica's answer to a [DHTMessage.VerifiedReadRequest]. A refusal (not fresh), a failure or a timeout
    /// at the deadline is a miss (FER: the read degrades forward to the next replica, then to the quorum read).
    private Promise<Option<byte[]>> remoteVerified(NodeId target,
                                                   byte[] key,
                                                   byte[] sha256,
                                                   boolean existsOnly,
                                                   long deadlineNanos,
                                                   Deadline callerDeadline) {
        Promise<Option<DHTMessage.KeyValue>> answer = promise();
        var collector = QuorumCollector.newestEntryCollector(1, 1, answer);
        var correlationId = IdGenerator.generate();

        track(correlationId, collector);
        dispatchTracked(target,
                        new DHTMessage.VerifiedReadRequest(correlationId, node.nodeId(), key, sha256, existsOnly),
                        correlationId,
                        collector,
                        frameTtl(callerDeadline, remaining(deadlineNanos)));

        return answer.timeout(remaining(deadlineNanos))
                     .recover(_ -> none())
                     .map(entry -> verifiedAnswer(entry,
                                                  sha256,
                                                  target.id(),
                                                  existsOnly));
    }

    /// A get answer carries the bytes, checked here; an exists answer is positive only after the replica checked them.
    private Option<byte[]> verifiedAnswer(Option<DHTMessage.KeyValue> entry,
                                          byte[] sha256,
                                          String source,
                                          boolean existsOnly) {
        return existsOnly
               ? entry.filter(kv -> !kv.tombstone())
                      .map(_ -> NO_BYTES)
               : hashCheckedValue(entry, sha256, source);
    }

    private static TimeSpan remaining(long deadlineNanos) {
        return TimeSpan.timeSpan(Math.max(1L, deadlineNanos - System.nanoTime())).nanos();
    }

    /// The live value of `entry` when its bytes hash to `sha256`; a tombstone or an absent entry is a miss.
    private Option<byte[]> hashCheckedValue(Option<DHTMessage.KeyValue> entry, byte[] sha256, String source) {
        return entry.filter(kv -> !kv.tombstone())
                    .map(DHTMessage.KeyValue::value)
                    .filter(value -> hashMatches(value, sha256, source));
    }

    private boolean hashMatches(byte[] value, byte[] sha256, String source) {
        var matches = ContentHash.matches(value, sha256);

        if (!matches) {
            node.repair().noteVerifiedReadMismatch();
            log.warn("Verified read of {}: the copy from {} does not hash to its key", hex(sha256), source);
        }

        return matches;
    }

    /// No replica yielded a verified copy: the quorum read decides within what is left of the operation timeout, and
    /// its answer is returned only if verified.
    private Promise<Option<byte[]>> quorumVerified(byte[] key,
                                                   byte[] sha256,
                                                   long readDeadline,
                                                   Deadline callerDeadline) {
        node.repair().noteVerifiedReadQuorumFallback();

        return quorumRead(key,
                          readDeadline,
                          () -> remaining(readDeadline),
                          callerDeadline).timeout(remaining(readDeadline))
                         .map(value -> value.filter(present -> hashMatches(present, sha256, "the quorum read")));
    }

    @Override
    public LocalUsage localUsage(String prefix) {
        return new LocalUsage(node.storage().usedBytes(prefix),
                              node.storage().maxBytes(prefix));
    }

    @Override
    public Promise<Unit> put(byte[] key, byte[] value) {
        if (!node.replicationResolved()) {
            return DHTError.REPLICATION_UNRESOLVED.promise();
        }

        var targets = writeTargets(key);

        if (targets.isEmpty()) {
            return DHTError.NO_AVAILABLE_NODES.promise();
        }

        var quorum = config.get().effectiveWriteQuorum(node.ring().nodeCount());

        if (quorumUnreachable(targets, quorum)) {
            return DHTError.quorumNotReached(quorum,
                                             targets.size())
                           .promise();
        }

        return putStamped(key, value, freshStamp(), targets, quorum);
    }

    /// A put stamped with this node's HLC time and current owner epoch — what every client write carries. The epoch is ONE read
    /// of the ownership record (#3720): three reads could straddle the record's apply and send an epoch no owner ever held.
    private WriteStamp freshStamp() {
        var epoch = ownerEpochSource.currentEpoch();

        return new WriteStamp(WriteVersion.writeVersion(node.hlcClock().now(),
                                                        node.nodeId()),
                              epoch.incarnation(),
                              epoch.rabiaTerm(),
                              epoch.localCounter(),
                              node.replicationFence(),
                              false);
    }

    /// A put with an explicit stamp. The fallback read's re-homing uses it with the copy's ORIGINAL stamp (#1777
    /// track 3): re-stamping a stranded copy as new would let it beat a later remove's tombstone.
    private Promise<Unit> putStamped(byte[] key, byte[] value, WriteStamp stamp) {
        var targets = writeTargets(key);
        var quorum = config.get().effectiveWriteQuorum(node.ring().nodeCount());

        return targets.isEmpty() || quorumUnreachable(targets, quorum)
               ? DHTError.quorumNotReached(quorum,
                                           targets.size())
                         .promise()
               : putStamped(key, value, stamp, targets, quorum);
    }

    private Promise<Unit> putStamped(byte[] key, byte[] value, WriteStamp stamp, List<NodeId> targets, int quorum) {
        Promise<Unit> promise = Promise.promise();
        var collector = QuorumCollector.<Unit> quorumCollector(quorum, targets.size(), promise);
        var hasRemote = targets.stream().anyMatch(target -> !target.equals(node.nodeId()));

        collector.expectRemoteReplies(remoteCount(targets));
        targets.stream()
               .filter(target -> !target.equals(node.nodeId()))
               .forEach(target -> sendRemotePut(target, key, value, stamp, collector));
        var pending = new AtomicInteger(MARK_IDLE);
        var localPut = targets.contains(node.nodeId())
                       ? Option.some(applyLocalAfterEvidence(collector,
                                                             hasRemote,
                                                             () -> markPending(key,
                                                                               collector,
                                                                               pending,
                                                                               () -> handleLocalPut(key,
                                                                                                    value,
                                                                                                    stamp,
                                                                                                    collector))))
                       : Option.<Promise<StorageEngine.Displaced>> none();

        collector.allReplied().onSuccess(_ -> noteLateStale(collector, stamp));

        return promise.timeout(config.get().operationTimeout())
                      .flatMap(done -> confirmedByReplicas(collector, done, quorum))
                      .fold(result -> result.fold(cause -> afterFailedWrite(key,
                                                                            stamp,
                                                                            localPut,
                                                                            refinedPutFailure(cause, quorum, collector),
                                                                            collector.fencedCount() > 0),
                                                  Promise::success))
                      .withFailure(cause -> noteIfStale(cause, stamp))
                      .withSuccess(_ -> clearIfNoReplicaRefusedAsStale(collector))
                      .withResult(_ -> endPending(key, pending));
    }

    /// The writer's own slot is about to be applied: until the operation resolves, another writer's request on this key is
    /// refused `writePending` instead of being answered "superseded" (v1882 r12).
    private Promise<StorageEngine.Displaced> markPending(byte[] key,
                                                         QuorumCollector<?> collector,
                                                         AtomicInteger mark,
                                                         Supplier<Promise<StorageEngine.Displaced>> write) {
        // an operation already acknowledged without its own slot has nothing to protect: the copy is written unmarked
        if (!collector.resolved()) {
            // begin FIRST, then claim the mark: if the operation's resolution already ran its end in between, the claim fails
            // and the begin is undone here, so begin and end are balanced however the two interleave (v1882 r12 F19)
            node.beginLocalWrite(key,
                                 config.get().operationTimeout().nanos());
            if (!mark.compareAndSet(MARK_IDLE, MARK_HELD)) {
                node.endLocalWrite(key);
            }
        }

        return write.get();
    }

    /// The operation resolved on EVERY path — acknowledged, failed, timed out or aborted — so its pending mark ends. An end
    /// that runs before the mark was claimed seals the state, and the late claim above undoes its own begin.
    @Contract
    private void endPending(byte[] key, AtomicInteger mark) {
        if (mark.getAndSet(MARK_ENDED) == MARK_HELD) {
            node.endLocalWrite(key);
        }
    }

    /// A write whose quorum is met is acknowledged only if no replica has refused it as stale (#1777 v1882 r6 F10): a
    /// [DHTError.ReplicationChangeStale] refusal from ANY target is authoritative evidence that this writer is behind, so
    /// the write fails and the caller retries under the newer change. A refusal that arrives AFTER the acknowledgement cannot
    /// revoke it; it is recorded ([#noteLateStale]) and the copies the other replicas accepted are pulled by the
    /// writers-switched catch-up.
    private <T> Promise<T> confirmedByReplicas(QuorumCollector<T> collector, T done, int quorum) {
        return collector.replicationStaleCount() > 0
               ? staleFailure(collector, quorum)
               : Promise.success(done);
    }

    /// The writer's own slot is applied only AFTER the evidence gate releases (v1882 r10, replacing an apply-then-undo that
    /// could never be made consistent with what other writers observed meanwhile). The gate waits for EVIDENCE from a remote
    /// target: a success, a refusal as stale, or an owner-epoch fence refusal (a replica that has advanced past this writer's
    /// epoch, v1882 r11). Any other reply — fence unknown, a dispatch failure to a down replica — is not evidence, and the
    /// wait goes on until every slot has replied or the evidence wait runs out.
    /// - evidence is a stale refusal or an epoch-fence refusal: the write is NEVER applied locally and fails (stale, or
    ///   [DHTError.WriteIndeterminate] with the #1820 semantics: remote copies may exist); there is nothing to undo here;
    /// - evidence is a success, or there is none: the local write is applied and counts toward the quorum. A fence refusal
    ///   that arrives only AFTER that, and sinks the quorum, still rolls the local copy back (restore-prior, #1818).
    /// The wait is `operationTimeout /` [#EVIDENCE_WAIT_DIVISOR] (3 s by default): one intra-cluster round trip plus a GC
    /// pause, an order of magnitude below the caller-visible timeout, so a partitioned or down replica set cannot turn every
    /// W=1 write into a stall of that timeout (CTO judgement on the ratio, taste). Cost: a writer that is a replica applies
    /// its own copy after the first useful remote reply, one round trip later than before.
    /// [limit: with NO evidence — every remote silent, down, fence-unknown or owner-epoch-fenced until every slot has replied
    /// or the wait runs out — the write is applied and acknowledged on its own slot and sets no stale record; a replica on
    /// the newer change that does not answer within the wait (slow, GC-paused, partitioned) cannot refute it; #1683-class]
    private Promise<StorageEngine.Displaced> applyLocalAfterEvidence(QuorumCollector<?> collector,
                                                                     boolean hasRemote,
                                                                     Supplier<Promise<StorageEngine.Displaced>> write) {
        if (!hasRemote) {
            return write.get();
        }

        var timeout = config.get().operationTimeout().millis();
        var bound = Math.max(Math.min(timeout / EVIDENCE_WAIT_DIVISOR, timeout - collector.elapsedMillis()),
                             1L);

        return collector.remoteEvidence()
                        .timeout(timeSpan(bound).millis())
                        .fold(_ -> collector.replicationStaleCount() > 0 || collector.fencedCount() > 0
                                   ? skipLocalSlot(collector)
                                   : applyUnlessDecided(collector, write));
    }

    private int remoteCount(List<NodeId> targets) {
        return (int) targets.stream()
                            .filter(target -> !target.equals(node.nodeId()))
                            .count();
    }

    /// An operation already decided as a FAILURE applies nothing: a failed write must not be written locally (v1882 r12).
    private static Promise<StorageEngine.Displaced> applyUnlessDecided(QuorumCollector<?> collector,
                                                                       Supplier<Promise<StorageEngine.Displaced>> write) {
        return collector.failed()
               ? DHTError.OPERATION_TIMEOUT.promise()
               : write.get();
    }

    /// The slot is not applied, and the operation ends AT ONCE with the typed failure the evidence calls for (a stale refusal,
    /// or [DHTError.WriteIndeterminate] for an owner-epoch fence refusal): evidence of failure is a verdict, not a vote, so
    /// the quorum arithmetic is not left to wait for a silent replica and end in a generic timeout.
    private static Promise<StorageEngine.Displaced> skipLocalSlot(QuorumCollector<?> collector) {
        collector.abortOnEvidence();

        return DHTError.OPERATION_TIMEOUT.promise();
    }

    private static <T> Promise<T> staleFailure(QuorumCollector<T> collector, int quorum) {
        return DHTError.replicationChangeStale(quorum,
                                               collector.successCount(),
                                               collector.replicationStaleCount())
                       .promise();
    }

    /// A refusal that arrived after the put was acknowledged still says this writer is behind: record it, so the
    /// stale-writer clock starts (the F9 guard in [DHTNode#noteStaleRefusal] drops it if the writer has adopted since).
    @Contract
    private void noteLateStale(QuorumCollector<?> collector, WriteStamp stamp) {
        if (collector.replicationStaleCount() > 0) {
            node.noteStaleRefusal(stamp.replicationVersion(), System.currentTimeMillis());
        }
    }

    /// Any accepted write ends a stale episode — but not one that a replica refused as stale (v1882 r6 F10).
    /// [unverified: the race between the confirm check and this clear — a stale refusal landing in between — is not
    /// deterministically reachable in-JVM, so the guard is not pinned: an unconditional clear stays green.]
    @Contract
    private void clearIfNoReplicaRefusedAsStale(QuorumCollector<?> collector) {
        if (collector.replicationStaleCount() == 0) {
            node.clearStaleRefusal();
        }
    }

    /// #1777 (owner rule): a write refused because replicas applied a NEWER change starts this node's stale-writer clock. A
    /// refusal by replicas that do not know the change yet ([DHTError.ReplicationFenceUnknown]) says nothing about this
    /// writer and starts nothing; any accepted write ends the clock.
    private void noteIfStale(Cause cause, WriteStamp stamp) {
        if (cause instanceof DHTError.ReplicationChangeStale) {
            node.noteStaleRefusal(stamp.replicationVersion(), System.currentTimeMillis());
        }
    }

    /// The version and owner epoch one put is stamped with — what a rollback must match exactly — and the replication
    /// change its quorum was sized under (#1777 R1c), read when the put starts.
    ///
    /// `repair` marks a write that re-homes a copy a client already holds (the fallback read's read-repair): replicas account it
    /// and never refuse it for capacity (#2258, spec 3.2 item 7). Every client write is stamped `false`.
    private record WriteStamp(WriteVersion version,
                              long epochIncarnation,
                              long epochTerm,
                              long epochCounter,
                              long replicationVersion,
                              boolean repair) {
        /// The stamp carries the floor epoch: the ownership record was not applied when it was read (#3720).
        boolean atFloor() {
            return OwnerEpochSource.OwnerEpoch.ownerEpoch(epochIncarnation, epochTerm, epochCounter).isFloor();
        }
    }

    /// A put that lost its quorum to owner-epoch fences is INDETERMINATE (#1818, the owner's fence ruling):
    /// this node's own store may have accepted it because its high-water lags, and anti-entropy copies bypass
    /// the high-water, so that accept would spread to the replicas that refused it. The coordinator
    /// therefore compare-and-deletes its own accept — only while the stored entry is still exactly the one
    /// it wrote — once its local put has settled. The caller always gets the original cause; a rollback
    /// that fails changes nothing about what the caller must assume (BER: the inverse of the local accept,
    /// best effort; the residual — another lagging replica that also accepted — stays open: #1777 track 3's
    /// tombstones do not close it, owner ruling 2026-10-03 Q8, gauge `belowHighWaterCopyCount`).
    /// A put that times out after a fence refused it is just as indeterminate as one the collector failed on
    /// fences: a slow or lost reply must not skip the rollback and leave the refused accept to spread.
    private static <T> Cause indeterminateIfFenced(Cause cause, int quorum, QuorumCollector<T> collector) {
        return collector.fencedCount() > 0 && !(cause instanceof DHTError.WriteIndeterminate || cause instanceof DHTError.ReplicaFull)
               ? DHTError.writeIndeterminate(quorum, collector.successCount(), collector.fencedCount())
               : cause;
    }

    /// The failure of a put, with a capacity refusal ahead of every other answer (#2258, spec 3.2 item 7): a put that missed
    /// its write quorum and was refused for capacity by at least one replica fails [DHTError.ReplicaFull] whatever the others
    /// answered — a fence refusal or a timeout included — because that is what the writer can act on. A put with no capacity
    /// refusal keeps the failure it had.
    private static <T> Cause refinedPutFailure(Cause cause, int quorum, QuorumCollector<T> collector) {
        if (cause instanceof DHTError.ReplicaFull || collector.successCount() >= quorum) {
            return indeterminateIfFenced(cause, quorum, collector);
        }

        return collector.capacityRefusal()
                        .<Cause> map(full -> full)
                        .or(() -> indeterminateIfFenced(cause, quorum, collector));
    }

    /// The rollback after an INDETERMINATE put OR remove (#1777 track 3, v1882 r9b) puts this node's own
    /// slot back EXACTLY as the write found it: the entry the write displaced — a value or a tombstone, read in the same
    /// atomic step as the write — replaces our accept while the stored entry is still exactly ours, and a key that was
    /// absent is deleted. Never a tombstone at the failed write's stamp: that would beat the PREVIOUS value on every replica
    /// it reaches and delete the key cluster-wide. And never a bare delete: a writer whose slot held the only copy would
    /// lose it. A newer write that landed in between is left alone.
    /// A read repair is never rolled back (#4617): it carries the version of the write it re-sends, so an entry that matches
    /// may be the copy catch-up placed, and removing it would lose a replica's copy. What a refused repair stored stays: it
    /// is the stranded entry itself, under its original stamp, as catch-up and anti-entropy would place it, so it loses to
    /// every newer entry.
    private <T> Promise<T> afterFailedWrite(byte[] key,
                                            WriteStamp stamp,
                                            Option<Promise<StorageEngine.Displaced>> localWrite,
                                            Cause cause) {
        return afterFailedWrite(key, stamp, localWrite, cause, false);
    }

    /// `fenced`: a replica refused the write for its owner-epoch fence, so the local accept may spread whatever error the caller is
    /// handed (a capacity refusal is reported ahead of the fence, but the rollback still follows the fence verdict). This is the
    /// pre-#2258 decision: [DHTError.WriteIndeterminate] is built only when `fencedCount() > 0` (`quorumFailure`,
    /// [#indeterminateIfFenced]), which before #2258 turned every failure into it whenever `fencedCount() > 0`, so the rollback
    /// then ran exactly when a replica had fenced, and `fenced` restores that condition beside a capacity refusal.
    private <T> Promise<T> afterFailedWrite(byte[] key,
                                            WriteStamp stamp,
                                            Option<Promise<StorageEngine.Displaced>> localWrite,
                                            Cause cause,
                                            boolean fenced) {
        return ! stamp.repair() && (cause instanceof DHTError.WriteIndeterminate || fenced)
               ? localWrite.map(local -> rollBackLocalAccept(key, stamp, local))
                           .or(Promise.success(false))
                           .fold(_ -> toldApart(cause, stamp).<T> promise())
               : cause.promise();
    }

    /// #3720: the cause the caller is handed, after the rollback decision above has been taken on the ORIGINAL cause. A fence
    /// refusal of a put this node stamped at the floor can only come from a replica whose high-water is above zero: the
    /// writer had not applied the ownership record yet, so it was early, not deposed ([DHTError.OwnershipNotApplied], the
    /// DHT twin of the stream's #2755 refusal). Any other fence refusal keeps [DHTError.WriteIndeterminate].
    private static Cause toldApart(Cause cause, WriteStamp stamp) {
        return cause instanceof DHTError.WriteIndeterminate indeterminate && stamp.atFloor()
               ? DHTError.ownershipNotApplied(indeterminate.required(), indeterminate.achieved(), indeterminate.fenced())
               : cause;
    }

    /// Only a local put that reported the entry written has an accept to take back. One that was skipped, failed or stored
    /// nothing left the slot as others made it: catch-up may have placed this very write there, over an older value (#4617).
    private Promise<Boolean> rollBackLocalAccept(byte[] key,
                                                 WriteStamp stamp,
                                                 Promise<StorageEngine.Displaced> localWrite) {
        return localWrite.fold(result -> result.option()
                                               .filter(StorageEngine.Displaced::written)
                                               .map(displaced -> restoreDisplaced(key, stamp, displaced))
                                               .or(Promise.success(false)));
    }

    private Promise<Boolean> restoreDisplaced(byte[] key, WriteStamp stamp, StorageEngine.Displaced displaced) {
        return node.storage()
                   .restoreIfExactly(key,
                                     stamp.version(),
                                     stamp.epochIncarnation(),
                                     stamp.epochTerm(),
                                     stamp.epochCounter(),
                                     displaced.prior())
                   .onSuccess(restored -> logRollback(key, restored));
    }

    @Contract
    private void logRollback(byte[] key, boolean removed) {
        log.info("Write of {} was refused by replica fences; local accept {}",
                 hex(key),
                 removed
                 ? "rolled back"
                 : "not present or already superseded");
    }

    @Override
    public Promise<Boolean> remove(byte[] key) {
        if (!node.replicationResolved()) {
            return DHTError.REPLICATION_UNRESOLVED.promise();
        }

        var targets = writeTargets(key);

        if (targets.isEmpty()) {
            return DHTError.NO_AVAILABLE_NODES.promise();
        }

        var quorum = config.get().effectiveWriteQuorum(node.ring().nodeCount());

        if (quorumUnreachable(targets, quorum)) {
            return DHTError.quorumNotReached(quorum,
                                             targets.size())
                           .promise();
        }

        var stamp = freshStamp();
        Promise<Boolean> promise = Promise.promise();
        var collector = QuorumCollector.<Boolean> quorumCollector(quorum, targets.size(), promise);
        var hasRemote = targets.stream().anyMatch(target -> !target.equals(node.nodeId()));

        collector.expectRemoteReplies(remoteCount(targets));
        targets.stream()
               .filter(target -> !target.equals(node.nodeId()))
               .forEach(target -> sendRemoteRemove(target, key, stamp, collector));
        var pending = new AtomicInteger(MARK_IDLE);
        var localRemove = targets.contains(node.nodeId())
                          ? Option.some(applyLocalAfterEvidence(collector,
                                                                hasRemote,
                                                                () -> markPending(key,
                                                                                  collector,
                                                                                  pending,
                                                                                  () -> handleLocalRemove(key,
                                                                                                          stamp,
                                                                                                          collector))))
                          : Option.<Promise<StorageEngine.Displaced>> none();

        collector.allReplied().onSuccess(_ -> noteLateStale(collector, stamp));

        return promise.timeout(config.get().operationTimeout())
                      .flatMap(found -> confirmedByReplicas(collector, found, quorum))
                      .fold(result -> result.fold(cause -> afterFailedWrite(key,
                                                                            stamp,
                                                                            localRemove,
                                                                            indeterminateIfFenced(cause,
                                                                                                  quorum,
                                                                                                  collector)),
                                                  Promise::success))
                      .withFailure(cause -> noteIfStale(cause, stamp))
                      .withSuccess(_ -> clearIfNoReplicaRefusedAsStale(collector))
                      .withResult(_ -> endPending(key, pending));
    }

    @Override
    public Promise<Boolean> exists(byte[] key) {
        if (!node.replicationResolved()) {
            return DHTError.REPLICATION_UNRESOLVED.promise();
        }

        var targets = targetNodes(key);

        if (targets.isEmpty()) {
            return DHTError.NO_AVAILABLE_NODES.promise();
        }

        var quorum = config.get().effectiveReadQuorum(node.ring().nodeCount());

        if (quorumUnreachable(targets, quorum)) {
            return DHTError.quorumNotReached(quorum,
                                             targets.size())
                           .promise();
        }

        Promise<Option<DHTMessage.KeyValue>> promise = Promise.promise();
        var collector = QuorumCollector.newestEntryCollector(quorum, targets.size(), promise);

        for (var target : targets) {
            if (target.equals(node.nodeId())) {
                handleLocalExists(key, collector);
            } else {
                sendRemoteExists(target, key, collector);
            }
        }

        return promise.timeout(config.get().operationTimeout())
                      .map(DistributedDHTClient::isLive);
    }

    /// The newest answer holds a live value — not a tombstone, not "no entry" (#1777 track 3).
    private static boolean isLive(Option<DHTMessage.KeyValue> newest) {
        return newest.filter(entry -> !entry.tombstone())
                     .isPresent();
    }

    /// The value of the newest answer, if live: a newest TOMBSTONE resolves "absent" (#1777 track 3).
    private static Option<byte[]> liveValue(DHTMessage.KeyValue newest) {
        return newest.tombstone()
               ? Option.none()
               : Option.some(newest.value());
    }

    private static final byte[] NO_BYTES = new byte[0];

    /// A replica's answer as the entry the reader orders: its stamp, a tombstone or a value. The key is not needed to
    /// order answers to one read and is left empty.
    private static Option<DHTMessage.KeyValue> entryOf(Option<byte[]> value,
                                                       boolean tombstone,
                                                       WriteVersion version,
                                                       long epochIncarnation,
                                                       long epochTerm,
                                                       long epochCounter) {
        return tombstone
               ? Option.some(new DHTMessage.KeyValue(NO_BYTES,
                                                     NO_BYTES,
                                                     version,
                                                     epochIncarnation,
                                                     epochTerm,
                                                     epochCounter,
                                                     true))
               : value.map(present -> new DHTMessage.KeyValue(NO_BYTES,
                                                              present,
                                                              version,
                                                              epochIncarnation,
                                                              epochTerm,
                                                              epochCounter,
                                                              false));
    }

    @Override
    public Partition partitionFor(byte[] key) {
        return node.partitionFor(key);
    }

    /// Get the underlying node.
    public DHTNode node() {
        return node;
    }

    /// Get the HLC clock (shared with DHTNode).
    public HlcClock hlcClock() {
        return node.hlcClock();
    }

    // --- Response handlers (called by message router) ---
    /// Handle a get response from a remote node. An answer from a replica that is still
    /// catching up is a refusal of the slot, not a vote ([#recordGet]).
    @Contract
    public void onGetResponse(DHTMessage.GetResponse response) {
        removePending(response.requestId()).onPresent(op -> recordGet(castCollector(op, Option.class),
                                                                      entryOf(response.value(),
                                                                              response.tombstone(),
                                                                              response.version(),
                                                                              response.epochIncarnation(),
                                                                              response.epochTerm(),
                                                                              response.epochCounter()),
                                                                      response.readiness(),
                                                                      response.sender()));
    }

    /// Handle a put response from a remote node. A refusal by the replica's owner-epoch fence is reported as
    /// such, so a quorum lost to fences is indeterminate rather than a definite failure.
    @Contract
    public void onPutResponse(DHTMessage.PutResponse response) {
        removePending(response.requestId()).onPresent(op -> recordPut(castCollector(op, Unit.class), response));
    }

    /// Same `@Contract` void-mutator suppression as [#failCollector].
    @SuppressWarnings("JBCT-RET-07")
    private static void recordPut(QuorumCollector<Unit> collector, DHTMessage.PutResponse response) {
        if (response.success()) {
            collector.onSuccess(unit());
        } else {
            failCollector(collector, putRefusal(response));
        }
    }

    private static Cause putRefusal(DHTMessage.PutResponse response) {
        if (response.capacityExceeded()) {
            return DHTError.replicaFull(response.usedBytes(), response.maxBytes());
        }

        if (response.fenced()) {
            return DHTError.replicaFenced(response.sender());
        }

        if (response.fenceUnknown()) {
            return DHTError.replicaFenceUnknown(response.sender());
        }

        if (response.writePending()) {
            return DHTError.replicaWritePending(response.sender());
        }

        return response.replicationStale()
               ? DHTError.replicaOnNewerReplication(response.sender())
               : DHTError.OPERATION_TIMEOUT;
    }

    /// Handle a remove response from a remote node.
    /// A refusal by the replica's owner-epoch fence is reported as such, so a remove whose quorum is lost to fences
    /// is indeterminate, as a put is (#1777 track 3).
    @Contract
    public void onRemoveResponse(DHTMessage.RemoveResponse response) {
        removePending(response.requestId()).onPresent(op -> recordRemove(castCollector(op, Boolean.class), response));
    }

    /// Same `@Contract` void-mutator suppression as [#failCollector].
    @SuppressWarnings("JBCT-RET-07")
    private static void recordRemove(QuorumCollector<Boolean> collector, DHTMessage.RemoveResponse response) {
        if (response.fenced()) {
            failCollector(collector,
                          DHTError.replicaFenced(response.sender()));
        } else if (response.fenceUnknown()) {
            failCollector(collector,
                          DHTError.replicaFenceUnknown(response.sender()));
        } else if (response.writePending()) {
            failCollector(collector,
                          DHTError.replicaWritePending(response.sender()));
        } else if (response.replicationStale()) {
            failCollector(collector,
                          DHTError.replicaOnNewerReplication(response.sender()));
        } else {
            collector.onSuccess(response.found());
        }
    }

    /// Handle an exists response from a remote node. An answer from a replica still catching up is a
    /// refusal of the slot, like in [#onGetResponse].
    @Contract
    public void onExistsResponse(DHTMessage.ExistsResponse response) {
        removePending(response.requestId()).onPresent(op -> recordGet(castCollector(op, Option.class),
                                                                      entryOf(response.exists()
                                                                              ? Option.some(NO_BYTES)
                                                                              : Option.none(),
                                                                              response.tombstone(),
                                                                              response.version(),
                                                                              response.epochIncarnation(),
                                                                              response.epochTerm(),
                                                                              response.epochCounter()),
                                                                      response.readiness(),
                                                                      response.sender()));
    }

    /// Count a get or exists answer: only an authoritative replica votes, with an entry or without one. A replica catching up
    /// may hold an entry older than the last acknowledged write, so its slot is refused; the entry — a value or a tombstone —
    /// is still compared with the others and can be the newest (#1777 tracks 2 and 3, #4457). A replica that cannot say what it holds
    /// refuses the slot and leaves nothing to compare, which is how a probe tells the two apart ([#uncountedProbe]).
    private static void recordGet(QuorumCollector<Option<DHTMessage.KeyValue>> collector,
                                  Option<DHTMessage.KeyValue> entry,
                                  DHTMessage.Readiness readiness,
                                  NodeId sender) {
        switch (readiness) {
            case SERVING -> collector.onSuccess(entry, sender.id());
            case CATCHING_UP -> collector.onUncounted(entry, sender.id(), DHTError.replicaCatchingUp(sender));
            case UNKNOWN -> failCollector(collector, DHTError.replicaCatchingUp(sender));
        }
    }

    // --- Private helpers ---
    private long readDeadlineNanos() {
        return System.nanoTime() + config.get()
                                         .operationTimeout()
                                         .nanos();
    }

    private void dispatchRead(InFlightRead read, NodeId target) {
        if (target.equals(node.nodeId())) {
            read.markAddressed(target);
            handleLocalGet(read.key(), read.collector());
        } else {
            sendTrackedGet(read, target);
        }
    }

    private void sendTrackedGet(InFlightRead read, NodeId target) {
        var correlationId = IdGenerator.generate();

        read.expect(target, correlationId);
        sendRemoteGet(target, read.key(), read.collector(), correlationId, frameTtl(read));
    }

    private static TimeSpan frameTtl(InFlightRead read) {
        return frameTtl(read.callerDeadline(), remaining(read.deadlineNanos()));
    }

    /// How long a read's request frame may wait for a disconnected peer: what is left of the operation's wait, capped by
    /// what is left of the caller's [Deadline]. It bounds the frame only, never the operation timeout (#2073).
    private static TimeSpan frameTtl(Deadline callerDeadline, TimeSpan operationWait) {
        return callerDeadline.bounded(operationWait);
    }

    /// A target of an in-flight read left the ring: its reply may never come, and waiting for it
    /// would burn the whole operation timeout. If it still owed a reply, take over its slot (the
    /// atomic `pendingOps.remove` arbitrates against a concurrent reply, so exactly one side owns the
    /// slot) and re-issue to a replacement replica from the current ring. Quorum semantics are
    /// untouched: same quorum, same slot count, and a departure is never counted as an empty answer.
    private void reissueAfterDeparture(InFlightRead read, NodeId departed) {
        read.claim(departed).flatMap(this::removePending).onPresent(_ -> takeOverDepartedSlot(read, departed));
    }

    private void takeOverDepartedSlot(InFlightRead read, NodeId departed) {
        read.collector().noteDeparted();
        replaceOrFail(read, departed);
    }

    /// Fill a departed target's slot with a replacement, or fail the slot (fast-fail accrual, the same
    /// `QuorumCollector#onFailure` path a transport refusal takes) when no replacement is allowed.
    private void replaceOrFail(InFlightRead read, NodeId departed) {
        read.nextReplacement(targetNodes(read.key()))
            .onPresent(replacement -> dispatchReplacement(read, replacement))
            .onEmpty(() -> failCollector(read.collector(),
                                         DHTError.peerUnreachable(departed, "left the ring mid-read")));
    }

    /// A replacement was not a replica when the value was written, and the survivor rebalance that would
    /// give it a copy starts only after the ring listeners ran. Its "absent" is therefore no evidence of
    /// absence and must not vote: counting it breaks the R+W intersection (an absent original plus an
    /// absent replacement would out-vote a holder still owing its reply). A present answer fills the slot;
    /// an absent one fails it, so the read either finds the value or fails fast as retryable. A replacement still catching up
    /// fails the slot too, and its entry is only compared with the others ([#recordGet]).
    private void dispatchReplacement(InFlightRead read, NodeId replacement) {
        Promise<Option<DHTMessage.KeyValue>> answer = Promise.promise();
        var single = QuorumCollector.newestEntryCollector(1, 1, answer);
        var _ = answer.withResult(outcome -> recordReplacement(read, replacement, single, outcome));

        if (replacement.equals(node.nodeId())) {
            handleLocalGet(read.key(), single);
        } else {
            var correlationId = IdGenerator.generate();

            read.expect(replacement, correlationId);
            sendRemoteGet(replacement, read.key(), single, correlationId, frameTtl(read));
        }
    }

    /// Runs as a dependent step of the replacement's answer, so the answer is recorded before any that arrives later: an entry
    /// recorded after the quorum completed would no longer be compared.
    private static void recordReplacement(InFlightRead read,
                                          NodeId replacement,
                                          QuorumCollector<Option<DHTMessage.KeyValue>> single,
                                          Result<Option<DHTMessage.KeyValue>> outcome) {
        outcome.onSuccess(value -> countReplacementAnswer(read, replacement, value))
               .onFailure(cause -> read.collector()
                                       .onUncounted(keptEntry(single),
                                                    replacement.id(),
                                                    cause));
    }

    /// Same `@Contract` void-mutator suppression as [#failCollector].
    @SuppressWarnings("JBCT-RET-07")
    private static void countReplacementAnswer(InFlightRead read,
                                               NodeId replacement,
                                               Option<DHTMessage.KeyValue> value) {
        if (value.isPresent()) {
            read.collector().onSuccess(value, replacement.id());
        } else {
            failCollector(read.collector(), DHTError.peerUnreachable(replacement, "replacement holds no copy yet"));
        }
    }

    /// Whether quorum is arithmetically unreachable for this op: after liveness filtering, fewer
    /// live targets remain than the required `quorum`. The `quorum` is derived from the full ring
    /// size ([`DHTConfig#effectiveWriteQuorum`] / [`DHTConfig#effectiveReadQuorum`] capped at the
    /// replication factor), while `targets` is the liveness-filtered subset; when a scale-down /
    /// drain shrinks the live subset below quorum, no combination of responses can satisfy it.
    /// Failing fast here (with [`DHTError.QuorumNotReached`], the SAME cause the failure-accrual
    /// path raises) lets the caller's transient-failure retry kick in immediately rather than
    /// waiting the full per-op timeout — and after Fix 1 has pruned a drained node from the
    /// routing view, the fast retry succeeds against the remaining live replicas.
    private static boolean quorumUnreachable(List<NodeId> targets, int quorum) {
        return targets.size() < quorum;
    }

    /// The replicas a read asks: those of this node's ring that are live and not leaving ([DHTNetwork#livePeers]).
    private List<NodeId> targetNodes(byte[] key) {
        return filterByLiveness(ringTargets(key), network.livePeers());
    }

    /// The replicas a write goes to — put, remove and the read-repair's put: those of this node's ring that are not dead
    /// ([DHTNetwork#runningPeers], #4457). A leaving replica is one of them, and its acknowledgement counts, until it refuses the
    /// write itself; it closes its store before it lists the keys it owes ([DHTRebalancer#pushOnDeparture]), so a write it
    /// acknowledged is pushed. Left out, a key with two leaving replicas could reach no write quorum although all three take it.
    /// ```tla DHTDepartureDrain:WriteStart
    /// \* `c` starts the put: it goes to the replicas of c's ring that c takes for alive, and its quorum is sized by that ring. A
    /// \* departing ring member is one of them (`writeleaving`): it stays in the ring, stores and acknowledges until it closes its store.
    /// \* Too few targets refuse the put at once (quorumUnreachable). The step is there only when that is wrong: enough replicas of
    /// \* the ring would have taken it. Any node may write, a draining one too.
    /// WriteStart(c) ==
    ///     /\ WQ > 0 /\ write = "none"
    ///     /\ phase[c] # "halted"
    ///     /\ LET need == Min(WQ, RFOf(Ring(c)))
    ///            to   == {t \in Cur(c) : phase[t] # "halted" /\ (Fix("writeleaving") \/ ~Departing(c, t))}
    ///            open == {t \in Cur(c) : phase[t] # "halted" /\ ~Closed(t)}
    ///        IN IF Cardinality(to) >= need
    ///           THEN /\ write' = "open" /\ wTo' = to /\ wNeed' = need
    ///                /\ UNCHANGED <<wGot, wLeft>>
    ///           ELSE /\ Cardinality(open) >= need
    ///                /\ write' = "refused"
    ///                /\ UNCHANGED <<wTo, wNeed, wGot, wLeft>>
    ///     /\ UNCHANGED <<drainers, held0, stale, drainSet, known, pruned, flapped, store, phase, view, leaving, inv, rfAt, pages,
    ///                    claimed, strayNack, deliverers, lost, acked, delivered>>
    /// ```
    private List<NodeId> writeTargets(byte[] key) {
        return filterByLiveness(ringTargets(key), network.runningPeers());
    }

    private List<NodeId> ringTargets(byte[] key) {
        return node.ring()
                   .nodesFor(key,
                             config.get().effectiveReplicationFactor(node.ring().nodeCount()));
    }

    /// Filter the static consistent-hash target list to the peers in `live`, one of the network's two views. The ring
    /// describes ownership (which replicas are responsible for the key); reachability is decided at runtime by the
    /// transport. Pre-filtering targets avoids stalling the `QuorumCollector` on replicas that have no chance of
    /// responding within the per-op timeout.
    ///
    /// When `live` is empty (default impl, no connectivity-introspection adapter), the ring targets are returned
    /// unchanged — preserving the pre-RC1 behaviour for non-cluster paths (e.g. worker DHT).
    ///
    /// See `aether/docs/specs/dht-resilience-spec.md` Layer 2.
    private static List<NodeId> filterByLiveness(List<NodeId> ringTargets, Set<NodeId> live) {
        if (live.isEmpty()) {
            return ringTargets;
        }

        return ringTargets.stream()
                          .filter(live::contains)
                          .toList();
    }

    /// Route the R-set quorum outcome (issue #428, C2): the newest entry decides — a live value passes straight
    /// through, a TOMBSTONE resolves "absent" with no probe (#1777 track 3: a probe could only find a copy the
    /// remove superseded) — and only a read where no replica held any entry enters the bounded fallback probe.
    private Promise<Option<byte[]>> resolveOrFallback(byte[] key,
                                                      Option<DHTMessage.KeyValue> quorumResult,
                                                      QuorumCollector<Option<DHTMessage.KeyValue>> rSetCollector,
                                                      int rSetLive,
                                                      Supplier<TimeSpan> probeWait) {
        return quorumResult.fold(() -> fallbackResolve(key, rSetCollector, rSetLive, probeWait),
                                 newest -> Promise.success(liveValue(newest)));
    }

    /// Resolve-time alternate-target fallback (issue #428, C2) — staged arm B: a CACHE-WARMTH +
    /// interim-correctness mitigation invoked only on an R-set quorum MISS, never on the hit path.
    /// Probes a BOUNDED set of ring members OUTSIDE the R-set for a stranded copy (e.g. one left
    /// behind by an in-flight rebalance and not yet re-homed). On a hit it read-repairs the value
    /// back onto the current R-set and returns it; on all-miss it reports loudly (never silent —
    /// P3/P4) and returns empty. The durable tier is stage 2, out of scope here.
    ///
    /// FULL replication naturally no-ops: the R-set already spans every node, so the candidate set
    /// (`nodes()` minus the R-set) is empty and this returns empty without probing — stranded-copy
    /// resolution in FULL mode is stage-2 durable-tier territory.
    private Promise<Option<byte[]>> fallbackResolve(byte[] key,
                                                    QuorumCollector<Option<DHTMessage.KeyValue>> rSetCollector,
                                                    int rSetLive,
                                                    Supplier<TimeSpan> probeWait) {
        var fallbackTargets = fallbackTargets(key);

        return fallbackTargets.isEmpty()
               ? reportAfterRSetSettles(key, rSetCollector, rSetLive)
               : probeAndRepair(key, fallbackTargets, rSetCollector, rSetLive, probeWait);
    }

    /// The ring is no bigger than the R-set (a 3-node cluster, or FULL replication): there is nothing to probe, so
    /// the read's empty rests on the R-set alone. Report it once every R-set reply has arrived (or the operation
    /// timeout passes), WITHOUT delaying the caller: the read returns empty now and the line follows.
    private Promise<Option<byte[]>> reportAfterRSetSettles(byte[] key,
                                                           QuorumCollector<Option<DHTMessage.KeyValue>> rSetCollector,
                                                           int rSetLive) {
        var _ = rSetCollector.allReplied()
                             .timeout(config.get().operationTimeout())
                             .onResultRun(() -> fallbackObserver.onUnresolvedAfterFallback(missReport(key,
                                                                                                      rSetCollector,
                                                                                                      rSetLive,
                                                                                                      0,
                                                                                                      0)));

        return Promise.success(Option.none());
    }

    /// Bounded ring-probe candidates: every ring member MINUS the R-set already read by the quorum
    /// pass, capped at [#DEFAULT_FALLBACK_PROBE_LIMIT]. Self is excluded when it was an R-set member
    /// (already read via `targetNodes`); when self is NOT in the R-set it stays a candidate and is
    /// probed locally.
    private List<NodeId> fallbackTargets(byte[] key) {
        var rSet = Set.copyOf(targetNodes(key));

        return node.ring()
                   .nodes()
                   .stream()
                   .filter(candidate -> !rSet.contains(candidate))
                   .limit(DEFAULT_FALLBACK_PROBE_LIMIT)
                   .toList();
    }

    private Promise<Option<byte[]>> probeAndRepair(byte[] key,
                                                   List<NodeId> fallbackTargets,
                                                   QuorumCollector<Option<DHTMessage.KeyValue>> rSetCollector,
                                                   int rSetLive,
                                                   Supplier<TimeSpan> probeWait) {
        var probesFailed = new AtomicInteger();

        return Promise.allOf(probeAll(key, fallbackTargets, probesFailed, probeWait))
                      .map(DistributedDHTClient::newestFound)
                      .flatMap(found -> resolveFallbackOutcome(key,
                                                               found,
                                                               missReport(key,
                                                                          rSetCollector,
                                                                          rSetLive,
                                                                          fallbackTargets.size(),
                                                                          probesFailed.get())));
    }

    /// The counts an all-miss report carries. Read AFTER the probes settle, so `rSetAnswered` includes R-set
    /// replies that arrived once the quorum had already resolved.
    private ResolveMiss missReport(byte[] key,
                                   QuorumCollector<Option<DHTMessage.KeyValue>> rSetCollector,
                                   int rSetLive,
                                   int probed,
                                   int probesFailed) {
        var rSetSize = node.ring()
                           .nodesFor(key,
                                     config.get().effectiveReplicationFactor(node.ring().nodeCount()))
                           .size();
        var candidates = node.ring().nodeCount() - rSetLive;

        return ResolveMiss.resolveMiss(hex(key),
                                       rSetSize,
                                       rSetLive,
                                       rSetCollector.successCount(),
                                       probed,
                                       probesFailed,
                                       Math.max(0, candidates - probed),
                                       rSetCollector.elapsedMillis(),
                                       rSetCollector.valueSource().or(""),
                                       rSetCollector.departedCount());
    }

    private List<Promise<Option<DHTMessage.KeyValue>>> probeAll(byte[] key,
                                                                List<NodeId> fallbackTargets,
                                                                AtomicInteger probesFailed,
                                                                Supplier<TimeSpan> probeWait) {
        return fallbackTargets.stream()
                              .map(target -> probeTarget(target, key, probesFailed, probeWait))
                              .toList();
    }

    /// Single-target best-effort read for the fallback probe: reuses the same local/remote get
    /// primitives as the quorum path but against a lone target (quorum 1 of 1). A transport refusal
    /// or timeout degrades to an empty result rather than failing, so one dead fallback candidate
    /// never aborts the probe. The probe looks for a stranded copy, not for a vote, so it takes the entry of a target that is
    /// catching up ([#uncountedProbe]).
    private Promise<Option<DHTMessage.KeyValue>> probeTarget(NodeId target,
                                                             byte[] key,
                                                             AtomicInteger probesFailed,
                                                             Supplier<TimeSpan> probeWait) {
        Promise<Option<DHTMessage.KeyValue>> probe = Promise.promise();
        var collector = QuorumCollector.newestEntryCollector(1, 1, probe);

        if (target.equals(node.nodeId())) {
            handleLocalGet(key, collector);
        } else {
            sendRemoteGet(target, key, collector, IdGenerator.generate(), probeWait.get());
        }

        return probe.timeout(config.get().operationTimeout())
                    .recover(_ -> uncountedProbe(collector, probesFailed));
    }

    /// The newest stranded entry the bounded probes found — by owner epoch then version, so a tombstone beats an
    /// older value (#1777 track 3) — or empty when every probe missed. Each probe already degraded failures to a
    /// successful empty, so the results are unwrapped defensively.
    private static Option<DHTMessage.KeyValue> newestFound(List<Result<Option<DHTMessage.KeyValue>>> probeResults) {
        return probeResults.stream()
                           .map(result -> result.or(Option.<DHTMessage.KeyValue> none()))
                           .flatMap(Option::stream)
                           .reduce((left, right) -> right.compareOrder(left) > 0
                                                    ? right
                                                    : left)
                           .map(Option::some)
                           .orElseGet(Option::none);
    }

    /// A stranded TOMBSTONE resolves "absent" and is not re-homed: the key was removed (#1777 track 3).
    private Promise<Option<byte[]>> resolveFallbackOutcome(byte[] key,
                                                           Option<DHTMessage.KeyValue> found,
                                                           ResolveMiss miss) {
        return found.fold(() -> reportUnresolved(miss),
                          entry -> entry.tombstone()
                                   ? Promise.success(Option.none())
                                   : repairAndReport(key, entry, miss.probed()));
    }

    /// Stranded copy found beyond the R-set: fire the observer, then read-repair it back onto the
    /// R-set.
    private Promise<Option<byte[]>> repairAndReport(byte[] key, DHTMessage.KeyValue entry, int probed) {
        fallbackObserver.onResolvedViaFallback(hex(key), probed);

        return readRepair(key, entry);
    }

    /// Re-home a fallback-resolved value onto the current R-set with its ORIGINAL stamp, through the same fenced
    /// path as any put (#1777 track 3, owner ruling Q9). Re-stamping it as new — what this did before — let a copy
    /// stranded before a remove beat the remove's tombstone and resurrect the key. With the original stamp it can
    /// never beat a newer entry; a copy of an old owner epoch is refused by the fence and re-homed by catch-up and
    /// anti-entropy instead. Best-effort: the resolved value is returned whether or not the re-homing reaches quorum.
    private Promise<Option<byte[]>> readRepair(byte[] key, DHTMessage.KeyValue entry) {
        var value = entry.value();

        return putStamped(key,
                          value,
                          new WriteStamp(entry.version(),
                                         entry.epochIncarnation(),
                                         entry.epochTerm(),
                                         entry.epochCounter(),
        // the re-homing is this node's write now, sized under the change it applied; it is a repair write (#2258)
                                         node.replicationFence(),
                                         true)).map(_ -> Option.some(value))
                         .recover(_ -> Option.some(value));
    }

    /// All-miss after the bounded probe: report loudly (P3/P4 — never silent) and resolve empty.
    private Promise<Option<byte[]>> reportUnresolved(ResolveMiss miss) {
        fallbackObserver.onUnresolvedAfterFallback(miss);

        return Promise.success(Option.none());
    }

    /// The degrade-to-empty of a failed probe, counted where the failure is consumed so the count is settled
    /// before the probe's own promise is — a separate `onFailure` callback could run after the total is read.
    /// FER: a probe that did not say what its target holds reads as empty and is counted as failed, so the miss report names it.
    private static Option<DHTMessage.KeyValue> degradeAndCount(AtomicInteger probesFailed) {
        probesFailed.incrementAndGet();

        return Option.none();
    }

    /// A target catching up answered: its entry, if it holds one, is the probe's find. The probe asks nodes outside the replica
    /// set, and those answer as catching up when nothing is wrong, so such an answer is no failed probe. A target that reported
    /// nothing is one: it did not answer in time, is leaving, or could not read its store.
    private static Option<DHTMessage.KeyValue> uncountedProbe(QuorumCollector<Option<DHTMessage.KeyValue>> collector,
                                                              AtomicInteger probesFailed) {
        return collector.kept()
                        .fold(() -> degradeAndCount(probesFailed),
                              entry -> entry);
    }

    private static Option<DHTMessage.KeyValue> keptEntry(QuorumCollector<Option<DHTMessage.KeyValue>> collector) {
        return collector.kept()
                        .flatMap(entry -> entry);
    }

    private static String hex(byte[] key) {
        return HEX.formatHex(key);
    }

    /// Register the request so its reply finds the collector, and bound the entry's life: it is dropped once every
    /// reply of the operation has arrived, or the operation timeout has passed since the request was sent, whichever
    /// comes first. A peer that never answers and never leaves the ring would otherwise leave the entry in the shared
    /// map for good, after a quorum success, a fast-fail, a timeout, or for a silent replacement read alike.
    ///
    /// The entry is deliberately NOT dropped at the moment the operation completes: a reply that lands after the
    /// quorum is still consumed, because it feeds the late-stale evidence of a write ([#noteLateStale]) and the late
    /// value a read discarded, both of which wait for [QuorumCollector#allReplied] for at most the operation timeout.
    /// Expiry and a late reply arbitrate on the atomic `pendingOps.remove`: whichever removes the entry first owns
    /// it, the other finds nothing and does nothing.
    private <T> void track(String correlationId, QuorumCollector<T> collector) {
        pendingOps.put(correlationId, new PendingOperation<>(collector));
        Promise<Unit> settled = Promise.promise();

        liveExpiries.incrementAndGet();
        collector.allReplied().onSuccess(_ -> settled.succeed(unit()));
        settled.timeout(config.get().operationTimeout()).onResultRun(() -> expire(correlationId));
    }

    private void expire(String correlationId) {
        pendingOps.remove(correlationId);
        liveExpiries.decrementAndGet();
    }

    /// Expiry timers still armed: one per tracked request until all its operation's replies arrive (the timer is then
    /// cancelled) or the operation timeout fires. Test seam.
    int pendingExpiries() {
        return liveExpiries.get();
    }

    /// Requests awaiting a reply, across this client and every instance derived from it. Test seam.
    int pendingOperations() {
        return pendingOps.size();
    }

    private Option<PendingOperation<?>> removePending(String correlationId) {
        return Option.option(pendingOps.remove(correlationId));
    }

    @SuppressWarnings("unchecked")
    private <T> QuorumCollector<T> castCollector(PendingOperation<?> op, Class<?> ignored) {
        return (QuorumCollector<T>) op.collector();
    }

    /// Record a failed replica response on the collector. [`QuorumCollector#onFailure`] is a
    /// `@Contract` void mutator (it has no monadic return), so nothing is actually discarded here;
    /// the suppression silences the textual RET-07 chain-terminal heuristic, which cannot see the
    /// void return type.
    @SuppressWarnings("JBCT-RET-07")
    private static <T> void failCollector(QuorumCollector<T> collector, Cause cause) {
        collector.onFailure(cause);
    }

    /// Route the local get Promise into the quorum collector. The Promise's outcome is fully
    /// observed by the success/failure callbacks below; the Promise handle itself is intentionally
    /// not retained (the collector owns resolution of the outer per-op promise). A node closed to reads refuses its own
    /// client's slot as it refuses a peer's (#4457).
    private void handleLocalGet(byte[] key, QuorumCollector<Option<DHTMessage.KeyValue>> collector) {
        var readiness = node.readinessFor(key);
        var _ = node.storage()
                    .getEntry(key)
                    .onSuccess(entry -> recordLocalGet(collector, entry, readiness))
                    .onFailure(collector::onFailure);
    }

    /// The check comes after the store read, as for a peer's read: the node may have closed meanwhile.
    private void recordLocalGet(QuorumCollector<Option<DHTMessage.KeyValue>> collector,
                                Option<DHTMessage.KeyValue> entry,
                                DHTMessage.Readiness readiness) {
        if (node.closedToReads()) {
            failCollector(collector, DHTError.storageClosedToReads());

            return;
        }

        recordGet(collector, entry, readiness, node.nodeId());
    }

    /// The local slot of a put. Returned so a rollback can wait for it to settle (#1818).
    private Promise<StorageEngine.Displaced> handleLocalPut(byte[] key,
                                                            byte[] value,
                                                            WriteStamp stamp,
                                                            QuorumCollector<Unit> collector) {
        return node.storage()
                   .putVersionedDisplacing(key,
                                           value,
                                           stamp.version(),
                                           stamp.epochIncarnation(),
                                           stamp.epochTerm(),
                                           stamp.epochCounter(),
                                           stamp.repair())
                   .onSuccess(_ -> collector.onLocalSuccess(unit()))
                   .onFailure(collector::onLocalFailure);
    }

    /// The local slot of a remove: a stamped, fenced tombstone (#1777 track 3). Returned so a rollback can wait
    /// for it to settle.
    private Promise<StorageEngine.Displaced> handleLocalRemove(byte[] key,
                                                               WriteStamp stamp,
                                                               QuorumCollector<Boolean> collector) {
        return node.storage()
                   .removeVersionedDisplacing(key,
                                              stamp.version(),
                                              stamp.epochIncarnation(),
                                              stamp.epochTerm(),
                                              stamp.epochCounter())
                   .onSuccess(displaced -> collector.onLocalSuccess(foundLive(displaced)))
                   .onFailure(collector::onLocalFailure);
    }

    /// A remove found a live value when its tombstone was stored over one.
    private static boolean foundLive(StorageEngine.Displaced displaced) {
        return displaced.written() && displaced.prior()
                                               .filter(prior -> !prior.tombstone())
                                               .isPresent();
    }

    private void handleLocalExists(byte[] key, QuorumCollector<Option<DHTMessage.KeyValue>> collector) {
        handleLocalGet(key, collector);
    }

    private void sendRemoteGet(NodeId target,
                               byte[] key,
                               QuorumCollector<Option<DHTMessage.KeyValue>> collector,
                               String correlationId,
                               TimeSpan callerWait) {
        track(correlationId, collector);
        dispatchTracked(target,
                        new DHTMessage.GetRequest(correlationId, node.nodeId(), key),
                        correlationId,
                        collector,
                        callerWait);
    }

    private void sendRemotePut(NodeId target,
                               byte[] key,
                               byte[] value,
                               WriteStamp stamp,
                               QuorumCollector<Unit> collector) {
        var correlationId = IdGenerator.generate();

        track(correlationId, collector);
        dispatchTracked(target,
                        new DHTMessage.PutRequest(correlationId,
                                                  node.nodeId(),
                                                  key,
                                                  value,
                                                  stamp.version(),
                                                  stamp.epochIncarnation(),
                                                  stamp.epochTerm(),
                                                  stamp.epochCounter(),
                                                  stamp.replicationVersion(),
                                                  stamp.repair()),
                        correlationId,
                        collector,
                        config.get().operationTimeout());
    }

    private void sendRemoteRemove(NodeId target, byte[] key, WriteStamp stamp, QuorumCollector<Boolean> collector) {
        var correlationId = IdGenerator.generate();

        track(correlationId, collector);
        dispatchTracked(target,
                        new DHTMessage.RemoveRequest(correlationId,
                                                     node.nodeId(),
                                                     key,
                                                     stamp.version(),
                                                     stamp.epochIncarnation(),
                                                     stamp.epochTerm(),
                                                     stamp.epochCounter(),
                                                     stamp.replicationVersion()),
                        correlationId,
                        collector,
                        config.get().operationTimeout());
    }

    private void sendRemoteExists(NodeId target, byte[] key, QuorumCollector<Option<DHTMessage.KeyValue>> collector) {
        var correlationId = IdGenerator.generate();

        track(correlationId, collector);
        dispatchTracked(target,
                        new DHTMessage.ExistsRequest(correlationId, node.nodeId(), key),
                        correlationId,
                        collector,
                        config.get().operationTimeout());
    }

    /// Fan a request to a remote target via `send`, and short-circuit the per-op
    /// quorum waiting when the transport refuses synchronously.
    ///
    /// On `Sent` outcome: nothing else to do — the response will arrive via the regular
    /// message-routing path and resolve the collector through `handleRemote*Response`.
    /// On any refusal outcome: remove the pending op and call `collector.onFailure` with
    /// an appropriate `Cause` so the `QuorumCollector` fast-fail logic (`failures > total
    /// - quorum` → `promise.fail`) fires immediately, rather than waiting the full
    /// per-op `operationTimeout`. This is the architectural answer to the 1MB-push hang
    /// and 08-resources/Deploy_SQL_app slowdown — see
    /// `aether/docs/specs/dht-resilience-spec.md` Layer 3.
    /// `callerWait` is how long the operation behind this request still waits. It, further bounded by the [Deadline] bound
    /// on the sending thread, caps how long the frame may sit in the transport's buffer for a disconnected peer (#2073).
    /// A read also sends from callbacks, where the caller's deadline is not bound; it applies it first ([#frameTtl]).
    private <T> void dispatchTracked(NodeId target,
                                     ProtocolMessage message,
                                     String correlationId,
                                     QuorumCollector<T> collector,
                                     TimeSpan callerWait) {
        var _ = network.send(target,
                             message,
                             Deadline.current().bounded(callerWait))
                       .onSuccess(outcome -> {
                                      if (!outcome.isSent()) {
                                          failOwnedSlot(correlationId,
                                                        collector,
                                                        toCause(outcome));
                                      }
                                  })
                       .onFailure(cause -> failOwnedSlot(correlationId, collector, cause));
    }

    /// Fail a refused request's slot only if this path still owns it: a concurrent departure may already
    /// have claimed the pending op (and re-issued the slot), and one slot must never be counted twice.
    private <T> void failOwnedSlot(String correlationId, QuorumCollector<T> collector, Cause cause) {
        removePending(correlationId).onPresent(_ -> failCollector(collector, cause));
    }

    private static Cause toCause(WriteOutcome outcome) {
        return switch (outcome) {
            case WriteOutcome.Sent ignored -> DHTError.OPERATION_TIMEOUT;  // unreachable; defensive default
            case WriteOutcome.BackpressureRefused refused -> DHTError.peerUnreachable(refused.peerId(), "backpressure");
            case WriteOutcome.ConnectionDead dead -> DHTError.peerUnreachable(dead.peerId(), "connection dead");
            case WriteOutcome.NoPeerState nope -> DHTError.peerUnreachable(nope.peerId(), "no peer state");
            case WriteOutcome.EncodeFailed failed -> DHTError.peerUnreachable(failed.peerId(),
                                                                              "encode failed: " + failed.messageType());
        };
    }
}
