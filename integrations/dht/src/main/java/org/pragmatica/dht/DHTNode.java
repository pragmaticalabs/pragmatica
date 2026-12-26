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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.CRC32;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.dht.storage.KeyStamp;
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
import org.pragmatica.lang.utils.Time;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// Local DHT node that handles storage operations.
/// Provides local data access and can be integrated with MessageRouter
/// for handling remote requests.
public final class DHTNode {
    private static final Logger log = LoggerFactory.getLogger(DHTNode.class);

    private final NodeId nodeId;
    private final StorageEngine storage;
    private final ConsistentHashRing<NodeId> ring;
    /// The replication this node places keys and sizes quorums with. Live (#1777 track 1): the cluster's
    /// committed `[replication]` factors arrive after boot and may change at runtime ([#resolveReplication]).
    private final AtomicReference<DHTConfig> config;
    /// Whether [#config] holds the committed factors yet. Until it does, every partition answers
    /// [Readiness#CATCHING_UP] and clients refuse quorum operations ([DHTError#REPLICATION_UNRESOLVED]).
    private final AtomicBoolean replicationResolved;
    /// Set while a ring change or a change of the factors is applied and the partitions it gives this node are not marked catching up yet (#4457).
    private final AtomicBoolean placementChanging = new AtomicBoolean();
    /// The quorum floor of the replication changes not yet settled (#1777, CTO rulings R1, R1b): the strictest old write
    /// and read quorums, which this node keeps using — each raised to at least the new one — until the cluster COMMITS
    /// that the change is settled ([#settleReplicationChange]). Never cleared by anything local. Empty when no change
    /// is unsettled.
    private final AtomicReference<Option<QuorumFloor>> quorumFloor = new AtomicReference<>(Option.none());
    /// The highest replication change the cluster has committed as settled.
    private final AtomicLong settledVersion = new AtomicLong(NO_CHANGE);
    /// The highest replication change whose writers-switched catch-up pass this node has started ([#writersSwitched]).
    private final AtomicLong regatedVersion = new AtomicLong(NO_CHANGE);
    /// The highest replication change whose writers-switched catch-up pass this node has completed.
    private final AtomicLong caughtUpVersion = new AtomicLong(NO_CHANGE);

    private final AtomicReference<Consumer<Long>> caughtUpListener = new AtomicReference<>(_ -> {});

    /// When this node last dropped a replication-change floor (wall clock), or `Long.MIN_VALUE` if never (#1777 track 3).
    private final AtomicLong settledAtMillis = new AtomicLong(Long.MIN_VALUE);

    /// The version no replication change carries.
    public static final long NO_CHANGE = -1L;

    /// The replication change this node has applied (#1777, CTO ruling R1c): the version every put it coordinates is stamped
    /// with, and below which it refuses a put ([#handlePutRequest]). Raised when this node applies a change of the factors
    /// ([#resolveReplication]), and aligned to the committed change's version once that record arrives
    /// ([#adoptReplicationChange]), so every node that uses the same factors stamps and fences at the same version.
    private final AtomicLong replicationFence = new AtomicLong(NO_CHANGE);
    /// Whether [#replicationFence] reflects the cluster's committed replication change yet (#1777, v1882 round 4). A node
    /// that restarts holds [#NO_CHANGE] until its state restore hands it the committed record; until then its fence is
    /// UNKNOWN, and an unknown fence refuses writes rather than accepting any stamp — a write in flight across a settled
    /// change would otherwise land on it at the old quorum.
    private final AtomicBoolean replicationFenceKnown;
    /// The first refusal of this node's own writes by the replication-change fence since it last adopted a change (#1777,
    /// owner rule): the fence version its writes carried and when. Empty while its writes are accepted.
    private final ConcurrentHashMap<ByteBuffer, PendingLocalWrite> pendingLocalWrites = new ConcurrentHashMap<>();

    private final AtomicReference<Option<StaleRefusal>> staleRefusal = new AtomicReference<>(Option.none());

    /// This node's writes refused as stamped below a replica's applied replication change, since `sinceMillis`, while its
    /// own fence was `fence`.
    public record StaleRefusal(long fence, long sinceMillis) {}

    private record QuorumFloor(long version, int writeQuorum, int readQuorum) {
        QuorumFloor merge(QuorumFloor other) {
            return new QuorumFloor(Math.max(version, other.version),
                                   Math.max(writeQuorum, other.writeQuorum),
                                   Math.max(readQuorum, other.readQuorum));
        }
    }

    /// Serializes the two mutations that change replica sets — a ring change and a replication change — so each
    /// diffs against the state the other left.
    private final Object placementLock = new Object();
    private final HlcClock hlcClock;
    private final CatchUpState catchUp = CatchUpState.catchUpState();
    /// The ring members when [#beginCatchUp] ran: the joins observed since boot are the current members
    /// outside this set, and they bound the boot walk ([#previousHolders]).
    private final AtomicReference<Set<NodeId>> bootMembers = new AtomicReference<>(Set.of());
    /// Ring members this node has heard from over the DHT since it booted: a digest request or answer from
    /// them. The rest are unconfirmed and lengthen the boot walk ([#previousHolders]).
    private final Set<NodeId> heardFrom = ConcurrentHashMap.newKeySet();
    private final AtomicLong belowHighWaterCopies = new AtomicLong();

    /// How long a tombstone is kept (#1777 track 3): the cluster's committed `[replication] tombstone_retention`.
    private final AtomicReference<TimeSpan> tombstoneRetention = new AtomicReference<>(DEFAULT_TOMBSTONE_RETENTION);

    /// Wall-clock time in milliseconds, comparable with the HLC physical time a tombstone is stamped with.
    private final AtomicReference<LongSupplier> wallClock = new AtomicReference<>(System::currentTimeMillis);

    /// Monotonic time in milliseconds, for intervals measured on this node only (A6 freshness and current evidence): a
    /// wall-clock step, backward or forward, never moves it.
    private final AtomicReference<LongSupplier> monotonicClock = new AtomicReference<>(DHTNode::systemMonotonicMillis);

    /// When this node stopped replicating each partition it still holds copies of (#1777 track 3): a stray copy
    /// is dropped once it is older than the stray horizon, before any tombstone that could supersede it may go.
    private final ConcurrentHashMap<Integer, Long> lostAt = new ConcurrentHashMap<>();
    /// When a node last LEFT each partition's replica set in this node's view (#1777 track 3): a tombstone is not
    /// collected until every holder displaced by a ring change has dropped its stray copy.
    private final ConcurrentHashMap<Integer, Long> holderLeftAt = new ConcurrentHashMap<>();
    /// When each partition last had a full agreement round: every co-replica SERVING with an equal digest.
    private final ConcurrentHashMap<Integer, Long> agreedAt = new ConcurrentHashMap<>();
    private final AtomicLong collectedTombstones = new AtomicLong();
    private final AtomicLong purgedStrayPartitions = new AtomicLong();
    /// The repair plane's budget, peer versions, divergence and counters (A6).
    private final RepairPlane repair = RepairPlane.repairPlane();
    /// The monotonic millisecond from which this node answers no read, [#READS_OPEN] while no drain has started. Only
    /// [#closeToReadsAt] moves it, and only to an earlier time.
    private final AtomicLong readsCloseAtMillis = new AtomicLong(READS_OPEN);

    /// The default tombstone retention (owner ruling 2026-10-03, #1777): one hour.
    public static final TimeSpan DEFAULT_TOMBSTONE_RETENTION = TimeSpan.timeSpan(1).hours();
    /// No deadline: later than any monotonic reading.
    private static final long READS_OPEN = Long.MAX_VALUE;

    private DHTNode(NodeId nodeId,
                    StorageEngine storage,
                    ConsistentHashRing<NodeId> ring,
                    DHTConfig config,
                    boolean replicationResolved,
                    HlcClock hlcClock) {
        this.nodeId = nodeId;
        this.storage = storage;
        this.ring = ring;
        this.config = new AtomicReference<>(config);
        this.replicationResolved = new AtomicBoolean(replicationResolved);
        this.replicationFenceKnown = new AtomicBoolean(replicationResolved);
        this.hlcClock = hlcClock;
    }

    /// Create a new DHT node with an externally provided HLC clock.
    ///
    /// @param nodeId   this node's identifier
    /// @param storage  storage engine for local data
    /// @param ring     consistent hash ring for routing
    /// @param config   DHT configuration
    /// @param hlcClock hybrid logical clock for version tracking
    public static DHTNode dhtNode(NodeId nodeId,
                                  StorageEngine storage,
                                  ConsistentHashRing<NodeId> ring,
                                  DHTConfig config,
                                  HlcClock hlcClock) {
        return new DHTNode(nodeId, storage, ring, config, true, hlcClock);
    }

    /// Create a DHT node whose replication factors are not known yet (#1777 track 1): `placeholder` is used for
    /// the boot catch-up walk and for its timeout and retry policy only. The node answers every partition
    /// [Readiness#CATCHING_UP], and quorum clients refuse, until [#resolveReplication] supplies the cluster's
    /// committed factors.
    public static DHTNode dhtNodeAwaitingReplication(NodeId nodeId,
                                                     StorageEngine storage,
                                                     ConsistentHashRing<NodeId> ring,
                                                     DHTConfig placeholder,
                                                     HlcClock hlcClock) {
        return new DHTNode(nodeId, storage, ring, placeholder, false, hlcClock);
    }

    /// Create a new DHT node with an internally created HLC clock.
    ///
    /// @param nodeId  this node's identifier
    /// @param storage storage engine for local data
    /// @param ring    consistent hash ring for routing
    /// @param config  DHT configuration
    public static DHTNode dhtNode(NodeId nodeId,
                                  StorageEngine storage,
                                  ConsistentHashRing<NodeId> ring,
                                  DHTConfig config) {
        var clock = HlcClock.hlcClock(nodeId);

        return new DHTNode(nodeId, storage, ring, config, true, clock);
    }

    /// Get the node's identifier.
    public NodeId nodeId() {
        return nodeId;
    }

    /// Get the storage engine (for migration and anti-entropy operations).
    public StorageEngine storage() {
        return storage;
    }

    /// The repair plane's budget, peer versions, divergence and counters (A6).
    public RepairPlane repair() {
        return repair;
    }

    /// Partitions this node replicates that are not known to be whole here (A6, a gauge): still catching up, or
    /// diverged from a co-replica and not yet repaired. While non-zero, losing a co-replica may lose entries.
    public int repairDeficitPartitions() {
        return repair.deficit(pendingPartitions());
    }

    /// The replication this node currently places keys with (see [#resolveReplication]). While a replication change is
    /// unsettled (#1777, CTO rulings R1, R1b) the quorums are the TRANSITIONAL ones — W_t = max(W_old, W_new) and
    /// R_t = max(R_old, R_new), each capped at the new replication factor — and the placement is the new one.
    ///
    /// The switch to the new quorums is cluster-wide and committed, never per node: it happens only when the cluster
    /// commits the change as settled ([#settleReplicationChange]). A node that switched on its own completion would read
    /// at R_new while another node still writes at W_old, and miss that write (v1882's lagging-writer probe).
    public DHTConfig config() {
        var current = config.get();

        return quorumFloor.get()
                          .map(floor -> transitional(current, floor))
                          .or(current);
    }

    private static DHTConfig transitional(DHTConfig current, QuorumFloor floor) {
        var replicationFactor = current.replicationFactor();

        return new DHTConfig(replicationFactor,
                             Math.min(Math.max(current.writeQuorum(), floor.writeQuorum()),
                                      replicationFactor),
                             Math.min(Math.max(current.readQuorum(), floor.readQuorum()),
                                      replicationFactor),
                             current.operationTimeout(),
                             current.retryPolicy());
    }

    /// The smallest write quorum a write may have been acknowledged at: while a replication change is unsettled, a node
    /// that has not applied it still acknowledges at the old quorum, so the smaller of the two; the current one otherwise.
    /// [#config] answers the opposite question, the quorum this node's own writes must reach.
    int smallestWriteQuorum() {
        var current = config.get().writeQuorum();

        return quorumFloor.get()
                          .map(floor -> Math.min(floor.writeQuorum(),
                                                 current))
                          .or(current);
    }

    /// Whether a replication change is still unsettled on this node (#1777 R1b, a gauge).
    public boolean replicationChangeSettling() {
        return quorumFloor.get()
                          .isPresent();
    }

    /// Keep the transitional quorums of a committed, unsettled replication change (#1777 R1b): `writeQuorum` and
    /// `readQuorum` are the strictest old quorums the change carries. This is how a node that did not observe the change
    /// itself — restarted after it, or a worker learning it from its projection — holds the same floor as the rest.
    /// Ignored for a change already settled; merged with any floor already held, so consecutive changes keep the
    /// strictest quorums of all of them.
    @Contract
    public void holdReplicationChange(long version, int writeQuorum, int readQuorum) {
        synchronized (placementLock) {
            if (version <= settledVersion.get()) {
                return;
            }

            var held = new QuorumFloor(version, writeQuorum, readQuorum);

            quorumFloor.set(Option.some(quorumFloor.get().map(floor -> floor.merge(held)).or(held)));
        }
    }

    /// Every writer has applied replication change `version` (#1777 R1b: committed by the leader once every expected
    /// member reported it), so from now on every write is acked at W_t or higher. A write acked at W_old before that may
    /// sit on fewer replicas than R_new reaches, and a catch-up pass that ran BEFORE the last such write cannot have
    /// copied it. So every partition this node replicates catches up again, in a FRESH pending spell — a round already
    /// in flight began before this point and must not complete it — with the replica set at `sourceReplicationFactor`
    /// as sources: the larger of the old and new factors, whose successor list contains both replica sets. Completion is
    /// reported through [#onReplicationCaughtUp]. Idempotent per version; ignored for a settled change.
    @Contract
    public void writersSwitched(long version, int sourceReplicationFactor) {
        synchronized (placementLock) {
            if (version <= regatedVersion.get() || version <= settledVersion.get()) {
                return;
            }

            regatedVersion.set(version);
            if (!config.get().isFullReplication()) {
                var current = config.get().effectiveReplicationFactor(ring.nodeCount());
                var sources = Math.min(Math.max(sourceReplicationFactor, current), ring.nodeCount());

                IntStream.range(0, Partition.MAX_PARTITIONS)
                         .mapToObj(Partition::at)
                         .filter(partition -> ring.nodesFor(partition, current)
                                                  .contains(nodeId))
                         .forEach(partition -> catchUp.markCatchingUpAfresh(partition,
                                                                            ring.nodesFor(partition, sources)));
            }
        }

        noteCaughtUp();
    }

    /// The cluster committed replication change `version` as settled (#1777 R1b): drop the floor of every change up to
    /// it and use the new quorums. Monotone — a lower version than one already settled changes nothing.
    @Contract
    public void settleReplicationChange(long version) {
        synchronized (placementLock) {
            settledVersion.accumulateAndGet(version, Math::max);
            keepFloorIf(floor -> floor.version() > settledVersion.get());
        }
    }

    /// As [#settleReplicationChange(long)], for the latest committed change, which installed `settled`. A floor this node
    /// raised itself is tagged with the configuration version it APPLIED, which can be later than the version the change
    /// was committed under — a node that skipped configuration versions (a worker between projection polls, a node
    /// restoring a later snapshot) applied the same factors at a later version. When this node already uses exactly the
    /// settled factors, its floor belongs to this change and is dropped whatever its tag. A node on other factors keeps
    /// its floor: a later change is on its way.
    @Contract
    public void settleReplicationChange(long version, DHTConfig settled) {
        synchronized (placementLock) {
            settledVersion.accumulateAndGet(version, Math::max);
            var covered = !factorsDiffer(config.get(), settled);

            keepFloorIf(floor -> !covered && floor.version() > settledVersion.get());
        }
    }

    /// Drop the floor unless `keep` holds for it, and remember when a floor was dropped: the tombstone collector waits a
    /// margin past that point, for every replica to have stopped holding strays back (#1777 track 3).
    private void keepFloorIf(java.util.function.Predicate<QuorumFloor> keep) {
        var held = quorumFloor.get();
        var kept = held.filter(keep);

        quorumFloor.set(kept);
        if (held.isPresent() && kept.isEmpty()) {
            settledAtMillis.set(nowMillis());
        }
    }

    /// Whether no replication change is unsettled here, and none was settled after `cutoffMillis` (#1777 track 3). While
    /// a change is unsettled a stray copy may still be the only home of a write a slower node acked at the old quorum,
    /// which the writers-switched catch-up has yet to pull, so strays are kept and tombstones wait.
    boolean replicationSettledSince(long cutoffMillis) {
        return quorumFloor.get()
                          .isEmpty() && settledAtMillis.get() <= cutoffMillis;
    }

    /// The replication change this node has applied, which its puts are stamped with (#1777 R1c).
    public long replicationFence() {
        return replicationFence.get();
    }

    /// The cluster's committed replication change is `version`, which installed `factors` (#1777 R1c). When this node uses
    /// exactly those factors it has applied that change, and takes its version as its fence — which can LOWER a fence it
    /// raised itself at a later configuration version it applied the same factors under (a node that skipped versions), so
    /// every node on the same factors stamps and fences alike. A node on other factors keeps its fence: either it has not
    /// applied this change yet, or a later change is on its way.
    ///
    /// A node on other factors has already applied a LATER configuration (the record is committed after the configuration
    /// that carries it, and every node applies commits in order), so its fence is raised to at least this version. Either
    /// The fence becomes KNOWN only through [#confirmReplicationFence]: a record adopted from a restored prefix may be
    /// followed by a newer one still in the consensus log tail (v1882 round 5).
    @Contract
    public void adoptReplicationChange(long version, DHTConfig factors) {
        synchronized (placementLock) {
            if (!factorsDiffer(config.get(), factors)) {
                replicationFence.set(version);
            } else {
                replicationFence.accumulateAndGet(version, Math::max);
            }
        }

        clearStaleRefusalBelow(replicationFence.get());
    }

    /// This node's fence is taken as the committed replication change (#1777, v1882 rounds 4-6): it has adopted the latest
    /// committed record — or found none — once consensus reported no catch-up pending. That signal sees only log positions
    /// the node has been told about, so a record in a tail not yet received is NOT excluded
    /// [unverified: no run shows a confirmed fence older than the committed change] [limit: #1683]. From here on it accepts
    /// writes stamped at or above its fence.
    @Contract
    public void confirmReplicationFence() {
        replicationFenceKnown.set(true);
    }

    /// Whether this node accepts writes yet: its replication is resolved and its fence reflects the committed change.
    public boolean acceptsWrites() {
        return replicationResolved.get() && replicationFenceKnown.get();
    }

    /// A write this node coordinates has applied its own slot for `key` and has not resolved yet (v1882 r12): until
    /// [#endLocalWrite], another writer's put on the key is refused `writePending`, never answered "superseded". The mark
    /// carries a deadline of `timeoutNanos` from now, so a missed end can never refuse the key forever.
    @Contract
    public void beginLocalWrite(byte[] key, long timeoutNanos) {
        var deadline = System.nanoTime() + timeoutNanos;

        pendingLocalWrites.merge(ByteBuffer.wrap(key.clone()),
                                 new PendingLocalWrite(1, deadline),
                                 (current, added) -> expired(current)
                                                     ? added
                                                     : new PendingLocalWrite(current.count() + 1,
                                                                             Math.max(current.deadlineNanos(), deadline)));
    }

    /// The write begun with [#beginLocalWrite] resolved — acknowledged, failed, timed out or aborted.
    @Contract
    public void endLocalWrite(byte[] key) {
        pendingLocalWrites.computeIfPresent(ByteBuffer.wrap(key.clone()),
                                            (_, current) -> current.count() <= 1
                                                            ? null
                                                            : new PendingLocalWrite(current.count() - 1,
                                                                                    current.deadlineNanos()));
    }

    /// Whether this node has its own write to `key` applied and unresolved (and not past its deadline).
    public boolean localWritePending(byte[] key) {
        // an expired mark is DROPPED, not just ignored: a leaked count must not survive to keep a later, correctly paired
        // write pending past its own end (v1882 r12 F19)
        return Option.option(pendingLocalWrites.computeIfPresent(ByteBuffer.wrap(key.clone()),
                                                                 (_, current) -> expired(current)
                                                                                 ? null
                                                                                 : current)).isPresent();
    }

    private static boolean expired(PendingLocalWrite pending) {
        return System.nanoTime() - pending.deadlineNanos() >= 0;
    }

    private record PendingLocalWrite(int count, long deadlineNanos) {}

    /// Record that a write this node coordinated, stamped with `fence`, was refused by the replication-change fence
    /// (#1777, owner rule). Only the first refusal since the last adoption is kept: it starts the clock.
    @Contract
    public void noteStaleRefusal(long fence, long nowMillis) {
        if (fence < replicationFence.get()) {
            return;
        }

        staleRefusal.updateAndGet(current -> Option.some(current.or(() -> new StaleRefusal(fence, nowMillis))));
        // an adoption that raced the check above has already cleared; its raised fence is visible here, so re-clear (v1882 r6 F9)
        clearStaleRefusalBelow(replicationFence.get());
    }

    /// The ongoing refusal of this node's writes as stale, if any (#1777, owner rule).
    public Option<StaleRefusal> staleRefusal() {
        return staleRefusal.get();
    }

    /// A write this node coordinated was accepted: whatever refusal it recorded is over (v1882 round 5).
    @Contract
    public void clearStaleRefusal() {
        staleRefusal.set(Option.none());
    }

    private void clearStaleRefusalBelow(long fence) {
        staleRefusal.updateAndGet(current -> current.filter(refusal -> refusal.fence() >= fence));
    }

    /// The highest replication change whose writers-switched catch-up pass completed here, or [#NO_CHANGE].
    public long replicationCaughtUpVersion() {
        return caughtUpVersion.get();
    }

    /// Called with the change version each time a writers-switched catch-up pass completes ([#writersSwitched]).
    @Contract
    public void onReplicationCaughtUp(Consumer<Long> listener) {
        caughtUpListener.set(listener);
    }

    private void noteCaughtUp() {
        var regated = regatedVersion.get();

        if (catchUp.nonePending() && caughtUpVersion.getAndAccumulate(regated, Math::max) < regated) {
            caughtUpListener.get().accept(regated);
        }
    }

    /// Whether the committed replication factors have been applied ([#dhtNodeAwaitingReplication]).
    public boolean replicationResolved() {
        return replicationResolved.get();
    }

    /// Apply the cluster's committed replication (#1777 track 1) — the first time, and on every later change.
    /// Like a ring change, a replication change moves replica sets: every partition this node GAINS by it starts
    /// catching up, with the previous replica set recorded as its sources, and a pending partition it loses is
    /// forgotten. So a raised replication factor is re-placed through the same catch-up gate as a join, and a read
    /// in the window refuses rather than answers "absent". FULL replication has no placement to diff.
    ///
    /// ANY change of the factors (CTO ruling R1) — not only one that gains a partition — re-opens the gate for EVERY
    /// partition this node replicates, with its old replica set as the catch-up sources. A confirmation-factor raise at
    /// a fixed replication factor gains nothing, yet lowers the read quorum below what the old writes were acked at:
    /// without the gate a read of R_new replicas can miss a value acked at W_old and answer "absent". Gated, a replica
    /// answers "absent" only after it has pulled the union of what its old replica set held, and until then this node
    /// uses the transitional quorums of [#config].
    ///
    /// `version` names the change (the committed configuration version that carries it), so the floor it installs is
    /// dropped only by a settle of that change or a later one ([#settleReplicationChange]).
    @Contract
    public void resolveReplication(DHTConfig resolved, long version) {
        synchronized (placementLock) {
            if (resolved.isFullReplication() || config.get().isFullReplication()) {
                config.set(resolved);
            } else {
                var previous = config();
                // the factors as applied, not the transitional view: re-applying the same factors is no change
                var changed = replicationResolved.get() && factorsDiffer(config.get(), resolved);
                var before = replicaSets();

                if (changed) {
                    // `previous` is the transitional view, so a change made while an earlier one is still settling keeps
                    // the strictest quorums of all of them. Held before the factors change: no read sees the new ones alone
                    quorumFloor.set(Option.some(floorOf(previous, version)));
                }

                placementChanging.set(true);
                config.set(resolved);
                var after = replicaSets();

                if (changed) {
                    replicationFence.set(version);
                    clearStaleRefusalBelow(version);
                    reopenEveryOwnedPartition(before, after);
                } else {
                    markGained(before, after);
                }

                placementChanging.set(false);
                forgetLost(after);
                recordPlacementChange(before, after);
            }

            replicationResolved.set(true);
        }

        noteCaughtUp();
    }

    private static boolean factorsDiffer(DHTConfig previous, DHTConfig resolved) {
        return previous.replicationFactor() != resolved.replicationFactor() || previous.writeQuorum() != resolved.writeQuorum() || previous.readQuorum() != resolved.readQuorum();
    }

    private QuorumFloor floorOf(DHTConfig config, long version) {
        return new QuorumFloor(Math.max(version,
                                        quorumFloor.get().map(QuorumFloor::version).or(version)),
                               config.writeQuorum(),
                               config.readQuorum());
    }

    /// [#resolveReplication(DHTConfig, long)] for a change no committed version names (tests, and nodes with nothing to
    /// settle against): its floor is dropped by a settle of [#NO_CHANGE] or any later version.
    @Contract
    public void resolveReplication(DHTConfig resolved) {
        resolveReplication(resolved, NO_CHANGE);
    }

    /// Every partition this node replicates after the change catches up again, from its replica set before it.
    private void reopenEveryOwnedPartition(List<List<NodeId>> before, List<List<NodeId>> after) {
        IntStream.range(0, Partition.MAX_PARTITIONS)
                 .filter(index -> after.get(index)
                                       .contains(nodeId))
                 .forEach(index -> catchUp.markCatchingUp(Partition.at(index),
                                                          before.get(index)));
    }

    /// Get the consistent hash ring.
    public ConsistentHashRing<NodeId> ring() {
        return ring;
    }

    /// Get the HLC clock.
    public HlcClock hlcClock() {
        return hlcClock;
    }

    /// Apply a ring change and mark catching up every partition this node GAINED by it (#1777 track 2),
    /// recording the partition's previous replica set as catch-up sources: those holders may still be
    /// ring members holding the data. Every ring mutation that can make this node a replica goes through
    /// here; [ConsistentHashRing] itself stays ownership-agnostic. FULL replication has no catch-up: every
    /// node is a replica of everything, and anti-entropy does not run in that mode.
    ///
    /// Between the ring change and the marking this node already owns what it gained and still reads serving there, so reads are
    /// refused for that time ([#readinessFor]).
    @Contract
    public void changeRing(Consumer<ConsistentHashRing<NodeId>> change) {
        synchronized (placementLock) {
            if (config.get().isFullReplication()) {
                change.accept(ring);

                return;
            }

            var before = replicaSets();

            placementChanging.set(true);
            change.accept(ring);
            var after = replicaSets();

            markGained(before, after);
            placementChanging.set(false);
            forgetLost(after);
            recordPlacementChange(before, after);
        }

        noteCaughtUp();
    }

    /// Mark every partition this node currently owns catching up — the boot state of a node whose store
    /// starts empty (#1777 track 2). A restarted node therefore never answers "absent" for data its
    /// co-replicas hold; at genesis, or after a whole-cluster cold restart, every replica is empty and
    /// anti-entropy's anchorless rule makes them serving after one round.
    ///
    /// At boot there is no ring change to diff, so the previous holders are not known exactly. They are
    /// bounded instead, and walked LIVE ([#previousHolders]) rather than recorded here: the ring a node
    /// boots with is its statically configured cores, while the holders it must find are members of the
    /// ring the cluster actually has, which this node only learns as `NodeJoined` decisions arrive.
    @Contract
    public void beginCatchUp() {
        if (config.get().isFullReplication()) {
            return;
        }

        var replicationFactor = config.get().effectiveReplicationFactor(ring.nodeCount());

        bootMembers.set(Set.copyOf(ring.nodes()));
        IntStream.range(0, Partition.MAX_PARTITIONS)
                 .mapToObj(Partition::at)
                 .filter(partition -> ring.nodesFor(partition, replicationFactor)
                                          .contains(nodeId))
                 .forEach(catchUp::markCatchingUpSinceBoot);
    }

    /// Whether this node's answers for `partition` are authoritative. Before the committed replication is known no
    /// answer is: the node cannot tell which partitions it replicates, and an empty store is no evidence of absence.
    public Readiness readiness(Partition partition) {
        return replicationResolved.get()
               ? catchUp.readiness(partition)
               : Readiness.CATCHING_UP;
    }

    /// Whether this node's answers to a get or an exists of `key` are authoritative. A node that does not own the partition by its
    /// own ring is not: writes no longer reach it, while a reader with an older ring still asks it as a replica (#4457).
    ///
    /// The order of the three checks is what closes the window of [#changeRing] and [#resolveReplication]: a node that sees itself an owner by a change
    /// still being applied finds the flag set, and one that finds it cleared finds the gained partition marked. Unlike
    /// [#readiness], which catch-up rounds ask of previous holders too, this is for reads only.
    public Readiness readinessFor(byte[] key) {
        var partition = ring.partitionFor(key);

        return owns(partition) && !placementChanging.get()
               ? readiness(partition)
               : Readiness.CATCHING_UP;
    }

    private boolean owns(Partition partition) {
        return ring.nodesFor(partition,
                             config.get().effectiveReplicationFactor(ring.nodeCount()))
                   .contains(nodeId);
    }

    List<Partition> pendingPartitions() {
        return catchUp.pendingPartitions();
    }

    /// The current pending spell of `partition` (0 when serving): a round completes only the spell it began in.
    long catchUpGeneration(Partition partition) {
        return catchUp.generation(partition);
    }

    /// The previous holders a ring change recorded exactly — without the boot walk.
    Set<NodeId> recordedPreviousHolders(Partition partition) {
        return catchUp.previousHolders(partition);
    }

    /// The catch-up sources beyond the current co-replicas: the previous replica set a ring change recorded
    /// and, for a partition pending since boot, the first RF + J nodes of the partition's walk on the CURRENT
    /// ring, where J counts the members that joined since boot (#1777 M2). Each node inserted into the ring
    /// displaces an existing holder by at most one walk position, and a removal only moves holders earlier,
    /// so every surviving old holder lies within RF + J. A fixed 2·RF walk missed every old holder in
    /// 0.3–3.2% of partitions at 5–8 joins (v1820's sim); RF + J missed none, removals included. Walking the
    /// current ring (not the boot-time one) finds holders that are cores this node's configuration does not
    /// list.
    ///
    /// The boot ring is the STATIC configured-core list, so a scale-up core that joined before this node
    /// booted is counted as a join too. That overcounts J, which only lengthens the walk: safe for reach,
    /// at the cost of asking a few more sources. Walk nodes are sources, never anchors: an empty non-owner on
    /// the walk answers SERVING, so it may not authorize a timed-out decision (see [#recordedPreviousHolders]).
    ///
    /// The same static list can name cores that left before this node booted (#1777 Q1). This node's ring
    /// keeps such a phantom until the membership prunes it (#1830), and J does not count it, so each phantom
    /// would take one walk slot from a real holder. The walk therefore adds U: the ring members this node has
    /// not yet heard from over the DHT since boot. A phantom can never be heard from, so U counts every
    /// phantom, and each one displaces a holder by at most one position, the same argument as for joins.
    /// U also counts real members not heard from yet (every one, before the first round's answers) and a
    /// joiner already in J; both only lengthen the walk. The source is DHT contact rather than SWIM because
    /// the DHT's liveness view (`DHTNetwork.livePeers`) reports a seeded phantom as a live member.
    Set<NodeId> previousHolders(Partition partition) {
        var recorded = catchUp.previousHolders(partition);

        if (!catchUp.pendingSinceBoot(partition)) {
            return recorded;
        }

        var holders = new HashSet<>(recorded);

        holders.addAll(ring.nodesFor(partition, bootWalkLength()));

        return Set.copyOf(holders);
    }

    private int bootWalkLength() {
        var boot = bootMembers.get();
        var members = ring.nodes();
        var joinedSinceBoot = (int) members.stream().filter(member -> !boot.contains(member)).count();
        var unconfirmed = (int) members.stream().filter(this::unconfirmed).count();

        return config.get()
                     .effectiveReplicationFactor(ring.nodeCount()) + joinedSinceBoot + unconfirmed;
    }

    private boolean unconfirmed(NodeId member) {
        return ! member.equals(nodeId) && !heardFrom.contains(member);
    }

    /// Record that `peer` has reached this node over the DHT since boot (#1777 Q1).
    @Contract
    void noteHeardFrom(NodeId peer) {
        heardFrom.add(peer);
    }

    @Contract
    void markServing(Partition partition) {
        catchUp.markServing(partition);
        noteCaughtUp();
    }

    int noteCatchUpRound(Partition partition) {
        return catchUp.noteRound(partition);
    }

    @Contract
    void noteSilentSources(Partition partition, Set<NodeId> silent) {
        catchUp.noteSilentSources(partition, silent);
    }

    /// The ring members that keep this node's partitions catching up (#4457): each gave no usable answer to the last expired
    /// catch-up round of a partition that is still pending. Empty before the first round expires. This node's own view: a
    /// member that shares no pending partition with it is not named.
    public Set<NodeId> silentCatchUpSources() {
        var members = ring.nodes();

        return catchUp.silentSources()
                      .stream()
                      .filter(members::contains)
                      .collect(Collectors.toUnmodifiableSet());
    }

    /// Partitions still catching up after [DHTAntiEntropy#STUCK_AFTER_ROUNDS] catch-up rounds (#1777) — a
    /// gauge for a partition that cannot complete, e.g. because every source that may hold it is silent.
    public int stuckCatchUpPartitions() {
        return catchUp.stuck(DHTAntiEntropy.STUCK_AFTER_ROUNDS);
    }

    private List<List<NodeId>> replicaSets() {
        var replicationFactor = config.get().effectiveReplicationFactor(ring.nodeCount());

        return IntStream.range(0, Partition.MAX_PARTITIONS)
                        .mapToObj(index -> ring.nodesFor(Partition.at(index),
                                                         replicationFactor))
                        .toList();
    }

    private void markGained(List<List<NodeId>> before, List<List<NodeId>> after) {
        IntStream.range(0, Partition.MAX_PARTITIONS)
                 .filter(index -> gained(before.get(index),
                                         after.get(index)))
                 .forEach(index -> catchUp.markCatchingUp(Partition.at(index),
                                                          before.get(index)));
    }

    /// A pending partition this node no longer owns leaves the set: it was never authoritative for it, and
    /// leaving it pending would answer CATCHING_UP for it forever, since rounds run only for owned ones.
    private void forgetLost(List<List<NodeId>> after) {
        catchUp.pendingPartitions()
               .stream()
               .filter(partition -> !after.get(partition.value())
                                          .contains(nodeId))
               .forEach(catchUp::markServing);
    }

    private boolean gained(List<NodeId> before, List<NodeId> after) {
        return after.contains(nodeId) && !before.contains(nodeId);
    }

    /// Record, per partition, a stray copy this node now holds (it stopped replicating the partition) and a holder
    /// that left the replica set — the two facts the tombstone horizon is ordered against (#1777 track 3).
    private void recordPlacementChange(List<List<NodeId>> before, List<List<NodeId>> after) {
        var now = nowMillis();

        IntStream.range(0, Partition.MAX_PARTITIONS).forEach(index -> recordPlacementChange(index,
                                                                                            before.get(index),
                                                                                            after.get(index),
                                                                                            now));
    }

    private void recordPlacementChange(int index, List<NodeId> before, List<NodeId> after, long now) {
        if (after.contains(nodeId)) {
            lostAt.remove(index);
        } else if (before.contains(nodeId)) {
            lostAt.put(index, now);
        }

        if (!after.containsAll(before)) {
            holderLeftAt.put(index, now);
        }
    }

    /// Close this node's store to reads from `deadlineNanos` on, an absolute [Time#nanos] (#4457): the node is leaving, and from
    /// that time the replica set may be served without it. An acknowledged overwrite then need not reach it, so what it holds is no
    /// evidence of the newest value, nor of an absent one. The drain sets its grace deadline when it starts, the end of the core
    /// absence window when the cores are gone, and the present time when its departure push has ended. An earlier deadline wins, and there is no reopening, as for the writes
    /// ([StorageEngine#closeToWrites]).
    ///
    /// Every answer to a peer's read or to this node's own is compared with the clock when it is built, after the store was read. So
    /// a node that was paused past its deadline refuses when it wakes, whether or not any timer of its own has run. Not covered: a
    /// pause after that comparison, with the answer already built.
    ///
    /// The state is here and not in the store: a store that fails a read has no way to say why, and this node still reads its own
    /// store for its own work.
    public Unit closeToReadsAt(long deadlineNanos) {
        readsCloseAtMillis.accumulateAndGet(TimeUnit.NANOSECONDS.toMillis(deadlineNanos), Math::min);

        return Unit.unit();
    }

    /// Whether the deadline of [#closeToReadsAt] has passed, by the clock.
    public boolean closedToReads() {
        return monotonicMillis() >= readsCloseAtMillis.get();
    }

    private <T> Promise<T> refusedIfClosedToReads(T value) {
        return closedToReads()
               ? DHTError.storageClosedToReads().promise()
               : Promise.success(value);
    }

    /// Get a value from local storage. Refused once this node is closed to reads ([#closeToReadsAt]).
    public Promise<Option<byte[]>> getLocal(byte[] key) {
        return storage.get(key)
                      .flatMap(this::refusedIfClosedToReads);
    }

    /// Put a value to local storage.
    public Promise<Unit> putLocal(byte[] key, byte[] value) {
        return storage.put(key, value);
    }

    /// Put a value to local storage with version tracking at the unfenced epoch floor.
    public Promise<Boolean> putLocalVersioned(byte[] key, byte[] value, WriteVersion version) {
        return storage.putVersioned(key, value, version);
    }

    /// Put a value to local storage with version tracking and the writer's owner epoch as the
    /// fencing token (#345 piece 1c).
    public Promise<Boolean> putLocalVersioned(byte[] key,
                                              byte[] value,
                                              WriteVersion version,
                                              long epochIncarnation,
                                              long epochTerm,
                                              long epochCounter) {
        return storage.putVersioned(key, value, version, epochIncarnation, epochTerm, epochCounter);
    }

    /// Remove a value from local storage.
    public Promise<Boolean> removeLocal(byte[] key) {
        return storage.remove(key);
    }

    /// Check if key exists in local storage. Refused once this node is closed to reads ([#closeToReadsAt]).
    public Promise<Boolean> existsLocal(byte[] key) {
        return storage.exists(key)
                      .flatMap(this::refusedIfClosedToReads);
    }

    /// Get the partition for a key.
    public Partition partitionFor(byte[] key) {
        return ring.partitionFor(key);
    }

    /// Check if this node is responsible for a key (as primary or replica).
    public boolean isResponsibleFor(byte[] key) {
        return ring.nodesFor(key,
                             config.get().replicationFactor())
                   .contains(nodeId);
    }

    /// Check if this node is the primary for a key.
    public boolean isPrimaryFor(byte[] key) {
        return ring.primaryFor(key)
                   .map(nodeId::equals)
                   .or(false);
    }

    /// Get the local storage size.
    public long localSize() {
        return storage.size();
    }

    /// Clear local storage.
    public Promise<Unit> clearLocal() {
        return storage.clear();
    }

    /// Shutdown the node and release resources.
    public Promise<Unit> shutdown() {
        return storage.shutdown();
    }

    /// Handle a get request (for message routing integration). The reply carries this node's
    /// [Readiness] for the key's partition, so the reader does not count the answer of a replica
    /// that is still catching up (#1777 track 2, #4457).
    ///
    /// The reply carries the stamp of the entry held — a value or a tombstone (#1777 track 3) — so the reader keeps
    /// the newest answer. A store that cannot be read is no evidence that there is no entry: it answers
    /// [Readiness#UNKNOWN], with no value, so the reader fails the slot (FER: the read degrades to the other replicas, never to a
    /// false absent).
    ///
    /// A node closed to reads ([#closeToReadsAt]) answers [Readiness#UNKNOWN] too, with no value: the reader fails the slot and never
    /// counts it as "absent".
    @Contract
    public void handleGetRequest(DHTMessage.GetRequest request, Consumer<DHTMessage.GetResponse> responseHandler) {
        var readiness = readinessFor(request.key());

        storage.getEntry(request.key())
               .onSuccess(entry -> responseHandler.accept(getResponse(request.requestId(),
                                                                      entry,
                                                                      readiness)))
               .onFailure(_ -> responseHandler.accept(refusedGet(request.requestId())));
    }

    private DHTMessage.GetResponse refusedGet(String requestId) {
        return new DHTMessage.GetResponse(requestId, nodeId, Option.none(), Readiness.UNKNOWN);
    }

    private DHTMessage.ExistsResponse refusedExists(String requestId) {
        return new DHTMessage.ExistsResponse(requestId, nodeId, false, Readiness.UNKNOWN);
    }

    /// Whether this node may answer a verified single-replica read for `partition` (A6, D4): it is authoritative for the
    /// partition, and FRESH for it — its own rounds synced it with at least max(1, RF − W) co-replicas within the
    /// freshness window ([RepairPlane]). A partition still catching up is never fresh: its copies are no evidence.
    public boolean verifiedReadServable(Partition partition) {
        return readiness(partition).authoritative() && repair.fresh(partition.value(),
                                                                    coReplicasOf(partition),
                                                                    syncsRequired(),
                                                                    monotonicMillis());
    }

    private List<NodeId> coReplicasOf(Partition partition) {
        return ring.nodesFor(partition,
                             config().effectiveReplicationFactor(ring.nodeCount()))
                   .stream()
                   .filter(peer -> !peer.equals(nodeId))
                   .toList();
    }

    /// RF − W co-replica syncs guarantee one with a replica that acknowledged any remove; at least one in every case.
    private int syncsRequired() {
        var current = config();
        var replicationFactor = current.effectiveReplicationFactor(ring.nodeCount());

        return Math.max(1,
                        replicationFactor - current.effectiveWriteQuorum(ring.nodeCount()));
    }

    /// Handle a verified single-replica read (A6, D4/D5). A node that is not fresh for the key's partition refuses
    /// ([Readiness#UNKNOWN]), so the reader moves on and, when no replica qualifies, falls back to the quorum read: a
    /// replica that missed a remove therefore serves the removed block for at most one freshness window. A store that
    /// cannot be read answers the same way (FER: the read degrades to the next replica, never to a false absent).
    @Contract
    public void handleVerifiedReadRequest(DHTMessage.VerifiedReadRequest request,
                                          Consumer<DHTMessage> responseHandler) {
        repair.noteVerifiedReadAnswered();
        if (!verifiedReadServable(ring.partitionFor(request.key()))) {
            responseHandler.accept(refusedVerifiedRead(request));

            return;
        }

        storage.getEntry(request.key())
               .onSuccess(entry -> responseHandler.accept(verifiedReadAnswer(request, entry)))
               .onFailure(_ -> responseHandler.accept(refusedVerifiedRead(request)));
    }

    private DHTMessage refusedVerifiedRead(DHTMessage.VerifiedReadRequest request) {
        return request.existsOnly()
               ? refusedExists(request.requestId())
               : refusedGet(request.requestId());
    }

    private DHTMessage verifiedReadAnswer(DHTMessage.VerifiedReadRequest request, Option<DHTMessage.KeyValue> entry) {
        return request.existsOnly()
               ? verifiedExistsAnswer(request, entry)
               : getResponse(request.requestId(), entry, Readiness.SERVING);
    }

    /// An exists is positive only for a live copy that hashes to the key's digest; anything else is a miss.
    private DHTMessage verifiedExistsAnswer(DHTMessage.VerifiedReadRequest request, Option<DHTMessage.KeyValue> entry) {
        return entry.filter(kv -> !kv.tombstone())
                    .filter(kv -> ContentHash.matches(kv.value(),
                                                      request.sha256()))
                    .<DHTMessage> map(kv -> existsResponse(request.requestId(),
                                                           some(kv),
                                                           Readiness.SERVING))
                    .or(() -> refusedVerifiedRead(request));
    }

    private DHTMessage.GetResponse getResponse(String requestId,
                                               Option<DHTMessage.KeyValue> entry,
                                               Readiness readiness) {
        if (closedToReads()) {
            return refusedGet(requestId);
        }

        return entry.map(kv -> new DHTMessage.GetResponse(requestId,
                                                          nodeId,
                                                          kv.tombstone()
                                                          ? Option.none()
                                                          : Option.some(kv.value()),
                                                          readiness,
                                                          kv.tombstone(),
                                                          kv.version(),
                                                          kv.epochIncarnation(),
                                                          kv.epochTerm(),
                                                          kv.epochCounter()))
                    .or(() -> new DHTMessage.GetResponse(requestId,
                                                         nodeId,
                                                         Option.none(),
                                                         readiness));
    }

    /// Handle a put request (for message routing integration).
    ///
    /// Threads the put's owner epoch (`epochIncarnation`/`epochTerm`/`epochCounter`) into the versioned store so THIS
    /// replica enforces the fence against its own per-partition high-water (#345 piece 1c). A
    /// stale-epoch reject surfaces as a failed `putVersioned` promise → `PutResponse(success=false,
    /// superseded=false)`, exactly the deposed-owner rejection the client re-resolves against.
    ///
    /// The replication-change fence (#1777, CTO ruling R1c) comes first: a put stamped with an older replication change
    /// than this node has applied had its quorum sized under factors the cluster has left — it may have been in flight
    /// across the whole change, past the settle — so it is refused (`replicationStale`) and the writer retries under the
    /// newer change. A put this node accepted BEFORE it applied the change is safe: every core's writers-switched
    /// catch-up begins only after every member, this one included, reported the change applied, so it pulls that copy.
    /// ```tla DHTDepartureDrain:WriteApply
    /// \* The put reaches replica t, which stores it and answers. The receiver does not ask whether it is a replica in its own ring. A
    /// \* closed or halted node takes nothing: the step is not enabled, which reads the same as a refusal or an answer that never comes.
    /// \* A request may arrive after the put was acknowledged; it is stored and changes no count.
    /// WriteApply(t) ==
    ///     /\ write \in {"open", "acked"} /\ t \in wTo
    ///     /\ phase[t] # "halted" /\ ~Closed(t)
    ///     /\ store' = [store EXCEPT ![t] = TRUE]
    ///     /\ wTo' = wTo \ {t}
    ///     /\ wGot' = IF write = "open" THEN wGot + 1 ELSE wGot
    ///     /\ wLeft' = (wLeft \/ (write = "open" /\ phase[t] # "member"))
    ///     /\ write' = IF write = "open" /\ wGot + 1 >= wNeed THEN "acked" ELSE write
    ///     /\ UNCHANGED wNeed
    ///     /\ UNCHANGED <<drainers, held0, stale, drainSet, known, pruned, flapped, phase, view, leaving, inv, rfAt, pages, claimed,
    ///                    strayNack, deliverers, lost, acked, delivered>>
    /// ```
    @Contract
    public void handlePutRequest(DHTMessage.PutRequest request, Consumer<DHTMessage.PutResponse> responseHandler) {
        if (!acceptsWrites()) {
            responseHandler.accept(new DHTMessage.PutResponse(request.requestId(),
                                                              nodeId,
                                                              false,
                                                              false,
                                                              false,
                                                              false,
                                                              true));

            return;
        }

        if (request.replicationVersion() < replicationFence.get()) {
            responseHandler.accept(new DHTMessage.PutResponse(request.requestId(),
                                                              nodeId,
                                                              false,
                                                              false,
                                                              false,
                                                              true,
                                                              false));

            return;
        }
        // an owner-epoch fence is stronger evidence and still answers fenced; otherwise a write of OUR OWN to this key is in
        // flight, and answering "superseded" to another writer could let it count a copy we may roll back (v1882 r12)
        if (localWritePending(request.key()) && !storage.belowHighWater(request.key(),
                                                                        request.epochIncarnation(),
                                                                        request.epochTerm(),
                                                                        request.epochCounter())) {
            responseHandler.accept(new DHTMessage.PutResponse(request.requestId(),
                                                              nodeId,
                                                              false,
                                                              false,
                                                              false,
                                                              false,
                                                              false,
                                                              true));

            return;
        }
        // a client put over the cap is refused by the engine and stores nothing; the writer's `repair` mark lifts the cap for the
        // re-homing of a copy a client already holds (#2258)
        storage.putVersioned(request.key(),
                             request.value(),
                             request.version(),
                             request.epochIncarnation(),
                             request.epochTerm(),
                             request.epochCounter(),
                             request.repair())
               .onSuccess(written -> responseHandler.accept(new DHTMessage.PutResponse(request.requestId(),
                                                                                       nodeId,
                                                                                       true,
                                                                                       !written,
                                                                                       false,
                                                                                       false,
                                                                                       false)))
               .onFailure(cause -> responseHandler.accept(putRefusal(request, cause)));
    }

    private DHTMessage.PutResponse putRefusal(DHTMessage.PutRequest request, Cause cause) {
        if (cause instanceof DHTError.ReplicaFull full) {
            return DHTMessage.PutResponse.capacityRefusal(request.requestId(), nodeId, full.usedBytes(), full.maxBytes());
        }

        return new DHTMessage.PutResponse(request.requestId(),
                                          nodeId,
                                          false,
                                          false,
                                          cause instanceof DHTError.StaleEpochWrite,
                                          false,
                                          cause instanceof DHTError.StorageClosedToWrites);
    }

    /// Handle a remove request: store a tombstone stamped with the remover's version and owner epoch, fenced like a
    /// put (#1777 track 3). A fence refusal is reported as such, so a remove that loses its quorum to fences is
    /// indeterminate, as a put is.
    @Contract
    public void handleRemoveRequest(DHTMessage.RemoveRequest request,
                                    Consumer<DHTMessage.RemoveResponse> responseHandler) {
        // #1777 R1c: the replication-change fence, as for a put — a tombstone is a write
        if (!acceptsWrites()) {
            responseHandler.accept(new DHTMessage.RemoveResponse(request.requestId(), nodeId, false, false, false, true));

            return;
        }

        if (request.replicationVersion() < replicationFence.get()) {
            responseHandler.accept(new DHTMessage.RemoveResponse(request.requestId(), nodeId, false, false, true, false));

            return;
        }
        // as for a put: an owner-epoch fence still answers fenced; otherwise a write of OUR OWN to this key is in flight (v1882 r12)
        if (localWritePending(request.key()) && !storage.belowHighWater(request.key(),
                                                                        request.epochIncarnation(),
                                                                        request.epochTerm(),
                                                                        request.epochCounter())) {
            responseHandler.accept(new DHTMessage.RemoveResponse(request.requestId(),
                                                                 nodeId,
                                                                 false,
                                                                 false,
                                                                 false,
                                                                 false,
                                                                 true));

            return;
        }

        storage.removeVersioned(request.key(),
                                request.version(),
                                request.epochIncarnation(),
                                request.epochTerm(),
                                request.epochCounter())
               .onSuccess(found -> responseHandler.accept(new DHTMessage.RemoveResponse(request.requestId(),
                                                                                        nodeId,
                                                                                        found)))
               .onFailure(cause -> responseHandler.accept(new DHTMessage.RemoveResponse(request.requestId(),
                                                                                        nodeId,
                                                                                        false,
                                                                                        cause instanceof DHTError.StaleEpochWrite,
                                                                                        false,
                                                                                        cause instanceof DHTError.StorageClosedToWrites)));
    }

    /// Handle an exists request (for message routing integration), carrying this node's [Readiness] for
    /// the key's partition like [#handleGetRequest], and refused like it by a node closed to reads.
    @Contract
    public void handleExistsRequest(DHTMessage.ExistsRequest request,
                                    Consumer<DHTMessage.ExistsResponse> responseHandler) {
        var readiness = readinessFor(request.key());

        storage.getEntry(request.key())
               .onSuccess(entry -> responseHandler.accept(existsResponse(request.requestId(),
                                                                         entry,
                                                                         readiness)))
               .onFailure(_ -> responseHandler.accept(refusedExists(request.requestId())));
    }

    private DHTMessage.ExistsResponse existsResponse(String requestId,
                                                     Option<DHTMessage.KeyValue> entry,
                                                     Readiness readiness) {
        if (closedToReads()) {
            return refusedExists(requestId);
        }

        return entry.map(kv -> new DHTMessage.ExistsResponse(requestId,
                                                             nodeId,
                                                             !kv.tombstone(),
                                                             readiness,
                                                             kv.tombstone(),
                                                             kv.version(),
                                                             kv.epochIncarnation(),
                                                             kv.epochTerm(),
                                                             kv.epochCounter()))
                    .or(() -> new DHTMessage.ExistsResponse(requestId, nodeId, false, readiness));
    }

    /// Handle a digest request: compute digest for the requested partition range and respond, with this
    /// node's [Readiness] for the partition so a catching-up requester can tell an authoritative source
    /// from another catching-up replica (#1777 track 2). A digest that could not be computed is reported
    /// [Readiness#UNKNOWN] — never as an authoritative empty partition.
    ///
    /// This is the LEGACY digest, over values (A6): only an older node asks for it, so its sender is recorded as
    /// speaking the legacy protocol ([RepairPlane]).
    ///
    /// A node closed to reads ([#closeToReadsAt]) answers [Readiness#UNKNOWN] as well: its store is no longer a source.
    @Contract
    public void handleDigestRequest(DHTMessage.DigestRequest request,
                                    Consumer<DHTMessage.DigestResponse> responseHandler) {
        noteHeardFrom(request.sender());
        repair.noteLegacyQuestion(request.sender(), monotonicMillis());
        repair.noteLegacyExchange();
        var partition = Partition.at(request.partitionStart());
        var readiness = readiness(partition);

        storage.entriesForPartition(ring, partition)
               .onSuccess(entries -> responseHandler.accept(digestResponse(request.requestId(),
                                                                           digestOf(entries),
                                                                           readiness)))
               .onFailure(_ -> responseHandler.accept(unknownDigest(request.requestId())));
    }

    /// Handle a stamp digest request (A6): the digest over the partition's [KeyStamp]s, computed without reading a
    /// value, with this node's [Readiness] for the partition exactly as [#handleDigestRequest] reports it. A digest
    /// that could not be computed is reported [Readiness#UNKNOWN], never as an authoritative empty partition; so is any
    /// digest asked of a node closed to reads ([#closeToReadsAt]).
    @Contract
    public void handleStampDigestRequest(DHTMessage.StampDigestRequest request,
                                         Consumer<DHTMessage.DigestResponse> responseHandler) {
        noteHeardFrom(request.sender());
        repair.noteCurrentEvidence(request.sender(), monotonicMillis());
        var partition = Partition.at(request.partition());
        var readiness = readiness(partition);

        storage.stampsForPartition(ring, partition)
               .onSuccess(stamps -> responseHandler.accept(digestResponse(request.requestId(),
                                                                          stampDigestOf(stamps),
                                                                          readiness)))
               .onFailure(_ -> responseHandler.accept(unknownDigest(request.requestId())));
    }

    private DHTMessage.DigestResponse digestResponse(String requestId, byte[] digest, Readiness readiness) {
        return closedToReads()
               ? unknownDigest(requestId)
               : new DHTMessage.DigestResponse(requestId, nodeId, digest, readiness);
    }

    private DHTMessage.DigestResponse unknownDigest(String requestId) {
        return new DHTMessage.DigestResponse(requestId, nodeId, new byte[0], Readiness.UNKNOWN);
    }

    /// Handle a migration data request: return the partition's entries, but ONLY to a node that this
    /// node — the HOLDER of the data — considers an owner of that partition (issue #420).
    ///
    /// Ownership is settled here rather than by the requester because on a PARTIAL ring the requester
    /// cannot refuse anything. `AetherNode` creates a joiner's ring empty and
    /// `MembershipDeltaProjector.emitJoin` fills it one `NodeJoined` at a time, so during the join
    /// burst the joiner sees a ring on which it is a replica of every partition; asked against its own
    /// view it would pull the whole keyspace, and no path in this module ever releases an unowned copy.
    /// The holder's ring is the view that HAS the data, so it is the view that answers the question.
    ///
    /// A holder whose own ring is stale refuses a legitimate owner: the requester then keeps nothing
    /// and the next anti-entropy round repeats the exchange, so a wrong refusal costs a delay, never a
    /// copy. Refusing to hand out is the only safe correction available — DELETING an unowned copy
    /// against a ring that may be partial could drop the last one. The refusal is EXPLICIT
    /// (`refused=true`, #1777), as is a holder that could not read its own store: an empty entry list
    /// must only ever mean "the holder has nothing here", or a catching-up requester would take a
    /// refusal for a completed catch-up.
    ///
    /// This is the LEGACY whole-partition pull (A6): only an older node asks it, so its sender is recorded as
    /// speaking the legacy protocol ([RepairPlane]), and the answer stays one message, as that sender expects. A
    /// partition beyond the cluster frame cannot be answered this way; that limit lasts until the sender upgrades
    /// and pulls in pages ([#handleMigrationPageRequest]).
    ///
    /// A node closed to reads ([#closeToReadsAt]) refuses every requester the same explicit way.
    @Contract
    public void handleMigrationDataRequest(DHTMessage.MigrationDataRequest request,
                                           Consumer<DHTMessage.MigrationDataResponse> responseHandler) {
        repair.noteLegacyQuestion(request.sender(), monotonicMillis());
        repair.noteLegacyExchange();
        var partition = Partition.at(request.partitionStart());

        if (!isReplicaOf(request.sender(), partition)) {
            // One per partition the requester over-asked for: DEBUG, because a join burst produces
            // hundreds of these by design and a louder level would be a log storm, not a signal.
            log.debug("Refusing migration of partition {} to {}: not a replica in this node's ring",
                      request.partitionStart(),
                      request.sender().id());
            responseHandler.accept(refusedMigration(request.requestId()));

            return;
        }

        storage.entriesForPartition(ring, partition)
               .onSuccess(entries -> responseHandler.accept(migrationResponse(request.requestId(),
                                                                              entries)))
               .onFailure(_ -> responseHandler.accept(refusedMigration(request.requestId())));
    }

    private DHTMessage.MigrationDataResponse migrationResponse(String requestId, List<DHTMessage.KeyValue> entries) {
        return closedToReads()
               ? refusedMigration(requestId)
               : new DHTMessage.MigrationDataResponse(requestId, nodeId, entries, false, false);
    }

    private DHTMessage.MigrationDataResponse refusedMigration(String requestId) {
        return new DHTMessage.MigrationDataResponse(requestId, nodeId, List.of(), false, true);
    }

    /// Handle a migration page request (A6): one page of the partition's entries after the request's cursor,
    /// within the smaller of the requester's page budget and this node's, to a node this node considers a replica
    /// of the partition — the same holder-side ownership test as [#handleMigrationDataRequest] (issue #420). The
    /// page is planned on the partition's [KeyStamp]s; only the values of the entries in the page are read. A
    /// holder that could not read its store refuses explicitly, so the requester never takes a failed read for the
    /// end of the partition (FER: the pull is delayed to the next round, never completed on a read that failed). The
    /// page carries this node's [Readiness] for the partition, as a digest answer does, so the requester counts the pull
    /// as a sync only when this node was authoritative for it (D4). A node closed to reads ([#closeToReadsAt]) refuses every
    /// requester.
    @Contract
    public void handleMigrationPageRequest(DHTMessage.MigrationPageRequest request,
                                           Consumer<DHTMessage.MigrationPageResponse> responseHandler) {
        repair.noteCurrentEvidence(request.sender(), monotonicMillis());
        var partition = Partition.at(request.partition());

        if (!isReplicaOf(request.sender(), partition)) {
            log.debug("Refusing migration page of partition {} to {}: not a replica in this node's ring",
                      request.partition(),
                      request.sender().id());
            responseHandler.accept(refusedPage(request.requestId()));

            return;
        }

        var readiness = readiness(partition);

        migrationPage(partition,
                      request.after(),
                      pageBudgetFor(request.pageBytes())).onSuccess(page -> respondWithPage(request.requestId(),
                                                                                            page,
                                                                                            readiness,
                                                                                            responseHandler))
                     .onFailure(_ -> responseHandler.accept(refusedPage(request.requestId())));
    }

    /// One page of a partition: its entries and the cursor of the next page, empty on the last one.
    record MigrationPage(List<DHTMessage.KeyValue> entries, Option<byte[]> next) {}

    private DHTMessage.MigrationPageResponse refusedPage(String requestId) {
        return new DHTMessage.MigrationPageResponse(requestId, nodeId, List.of(), true, none(), Readiness.UNKNOWN);
    }

    @Contract
    private void respondWithPage(String requestId,
                                 MigrationPage page,
                                 Readiness readiness,
                                 Consumer<DHTMessage.MigrationPageResponse> responseHandler) {
        if (closedToReads()) {
            responseHandler.accept(refusedPage(requestId));

            return;
        }

        repair.notePageSent(PageBudget.transferBytes(page.entries()));
        responseHandler.accept(new DHTMessage.MigrationPageResponse(requestId,
                                                                    nodeId,
                                                                    page.entries(),
                                                                    false,
                                                                    page.next(),
                                                                    readiness));
    }

    /// The smaller of the requester's budget and this node's: the page respects both ends' bounds. A requested
    /// budget outside the accepted range is ignored in favour of this node's.
    private PageBudget pageBudgetFor(long requestedBytes) {
        var own = repair.pageBudget();

        return PageBudget.pageBudget(Math.min(requestedBytes, own.bytes())).or(own);
    }

    /// The page of `partition` after `after`, within `budget`: planned on stamps, then only its values are read.
    Promise<MigrationPage> migrationPage(Partition partition, Option<byte[]> after, PageBudget budget) {
        return storage.stampsForPartition(ring, partition)
                      .map(stamps -> remainingAfter(stamps, after))
                      .flatMap(remaining -> readPage(remaining, budget));
    }

    private static List<KeyStamp> remainingAfter(List<KeyStamp> stamps, Option<byte[]> after) {
        return PageBudget.sorted(stamps)
                         .stream()
                         .filter(stamp -> follows(stamp, after))
                         .toList();
    }

    private static boolean follows(KeyStamp stamp, Option<byte[]> after) {
        return after.map(cursor -> PageBudget.keyOrder().compare(stamp.key(),
                                                                 cursor) > 0)
                    .or(true);
    }

    private Promise<MigrationPage> readPage(List<KeyStamp> remaining, PageBudget budget) {
        var planned = budget.leadingRun(remaining);

        return readEntries(planned).map(entries -> pageOf(planned,
                                                          entries,
                                                          budget,
                                                          planned.size() < remaining.size()));
    }

    /// The current entries of `stamps`' keys, in the same order; a key removed meanwhile is skipped. One read that
    /// fails fails the batch, so no caller mistakes a partial read for the whole.
    Promise<List<DHTMessage.KeyValue>> readEntries(List<KeyStamp> stamps) {
        return readEach(stamps).flatMap(DHTNode::allRead)
                       .map(DHTNode::present);
    }

    private static Promise<List<Option<DHTMessage.KeyValue>>> allRead(List<Result<Option<DHTMessage.KeyValue>>> results) {
        return Result.allOf(results).async();
    }

    private Promise<List<Result<Option<DHTMessage.KeyValue>>>> readEach(List<KeyStamp> stamps) {
        return Promise.allOf(stamps.stream().map(stamp -> storage.getEntry(stamp.key())).toList());
    }

    private static List<DHTMessage.KeyValue> present(List<Option<DHTMessage.KeyValue>> entries) {
        return entries.stream()
                      .flatMap(Option::stream)
                      .toList();
    }

    /// The entries actually read are fitted to the budget again: one may have grown since its stamp was taken. The
    /// cursor is the last key sent when the page was trimmed, else the last key planned when more remain.
    private static MigrationPage pageOf(List<KeyStamp> planned,
                                        List<DHTMessage.KeyValue> read,
                                        PageBudget budget,
                                        boolean moreAfterPlanned) {
        var entries = budget.fit(read);

        return new MigrationPage(entries, nextCursor(planned, read, entries, moreAfterPlanned));
    }

    private static Option<byte[]> nextCursor(List<KeyStamp> planned,
                                             List<DHTMessage.KeyValue> read,
                                             List<DHTMessage.KeyValue> sent,
                                             boolean moreAfterPlanned) {
        if (sent.size() < read.size()) {
            return some(sent.getLast().key());
        }

        return moreAfterPlanned
               ? some(planned.getLast().key())
               : none();
    }

    /// Whether `candidate` is one of the partition's replicas in THIS node's ring — the same single
    /// placement function every other caller uses (issue #420).
    private boolean isReplicaOf(NodeId candidate, Partition partition) {
        return ring.nodesFor(partition,
                             config.get().effectiveReplicationFactor(ring.nodeCount()))
                   .contains(candidate);
    }

    /// Apply migration data by merging received entries into local storage as replica copies,
    /// preserving each entry's owner epoch (#345 piece 1c) so the fencing token survives transfer. A
    /// copy bypasses the owner-epoch high-water but keeps the per-key ordering (issue #1818, see
    /// [StorageEngine#putReplica]).
    ///
    /// @return `true` when every entry was stored or was already superseded by a newer stored entry;
    ///         `false` when any entry failed to store — the outcome an honest ack reports (issue #1818).
    public Promise<Boolean> applyMigrationData(java.util.List<DHTMessage.KeyValue> entries) {
        return Promise.allOf(entries.stream().map(this::applyReplica).toList()).map(outcomes -> outcomes.stream()
                                                                                                        .allMatch(Result::isSuccess));
    }

    /// A tombstone copy is applied like a value copy (#1777 track 3), except that an EXPIRED one never creates an
    /// entry: it still supersedes a stale value it meets, but its holders may already have collected it, and
    /// re-creating it here would bounce it between replicas forever.
    private Promise<Boolean> applyReplica(DHTMessage.KeyValue kv) {
        var belowHighWater = storage.belowHighWater(kv.key(), kv.epochIncarnation(), kv.epochTerm(), kv.epochCounter());

        return storage.putReplica(kv,
                                  !expiredTombstone(kv))
                      .onSuccess(written -> noteBelowHighWater(kv, written && belowHighWater));
    }

    /// Whether `kv` is a tombstone older than the tombstone retention, by its own stamp's HLC physical time.
    public boolean expiredTombstone(DHTMessage.KeyValue kv) {
        return kv.tombstone() && kv.version()
                                   .writtenAtOrBefore(expiryCutoffMillis(nowMillis()));
    }

    /// The HLC physical time at or before which a tombstone stamped is expired as of `atMillis`.
    long expiryCutoffMillis(long atMillis) {
        return atMillis - tombstoneRetention.get()
                                            .millis();
    }

    /// The digest this node compares a partition by: every live entry and every tombstone not yet expired by its
    /// own stamp (#1777 track 3). Expiry is read from the stamp, not from whether this node has collected the
    /// tombstone, so a replica that has collected it and one that has not compute the same digest.
    public byte[] digestOf(List<DHTMessage.KeyValue> entries) {
        var cutoff = expiryCutoffMillis(nowMillis());

        return computeDigest(entries.stream()
                                    .filter(kv -> !kv.tombstone() || !kv.version()
                                                                        .writtenAtOrBefore(cutoff))
                                    .toList());
    }

    /// The digest this node compares a partition by in the current protocol (A6): every live entry's and every
    /// unexpired tombstone's [KeyStamp] — key, owner epoch, version, tombstone flag and value CRC — with expiry read
    /// from the stamp exactly as [#digestOf] reads it. No value is read: the value CRC is kept beside the value.
    public byte[] stampDigestOf(List<KeyStamp> stamps) {
        var cutoff = expiryCutoffMillis(nowMillis());

        return computeStampDigest(stamps.stream()
                                        .filter(stamp -> !stamp.tombstone() || !stamp.version()
                                                                                     .writtenAtOrBefore(cutoff))
                                        .toList());
    }

    /// The cluster's committed tombstone retention (#1777 track 3), applied live.
    @Contract
    public void resolveTombstoneRetention(TimeSpan retention) {
        tombstoneRetention.set(retention);
    }

    public TimeSpan tombstoneRetention() {
        return tombstoneRetention.get();
    }

    long nowMillis() {
        return wallClock.get()
                        .getAsLong();
    }

    /// Test seam: the wall clock tombstone ages and horizons are measured with.
    @Contract
    void useWallClock(LongSupplier clock) {
        wallClock.set(clock);
    }

    /// Monotonic milliseconds: comparable only with other readings on this node, never with a wall-clock time.
    long monotonicMillis() {
        return monotonicClock.get()
                             .getAsLong();
    }

    /// Test seam: the monotonic clock freshness and current evidence are measured with.
    @Contract
    void useMonotonicClock(LongSupplier clock) {
        monotonicClock.set(clock);
    }

    private static long systemMonotonicMillis() {
        return TimeUnit.NANOSECONDS.toMillis(Time.nanos());
    }

    /// Partitions this node stopped replicating at or before `cutoffMillis` and still holds copies of.
    List<Partition> strayPartitionsSince(long cutoffMillis) {
        return lostAt.entrySet()
                     .stream()
                     .filter(e -> e.getValue() <= cutoffMillis)
                     .map(e -> Partition.at(e.getKey()))
                     .toList();
    }

    /// Drop a stray partition's copies, values and tombstones alike (#1777 track 3, the stray horizon).
    Promise<Integer> dropStray(Partition partition) {
        lostAt.remove(partition.value());

        return storage.dropPartition(ring, partition)
                      .onSuccess(dropped -> notePurgedStray(partition, dropped));
    }

    @Contract
    private void notePurgedStray(Partition partition, int dropped) {
        purgedStrayPartitions.incrementAndGet();
        log.info("Dropped {} stray entries of partition {}: this node stopped replicating it more than the stray "
                + "horizon ago",
                 dropped,
                 partition.value());
    }

    /// Whether no holder has left `partition`'s replica set since `cutoffMillis` in this node's view.
    boolean holderSetStableSince(Partition partition, long cutoffMillis) {
        return Option.option(holderLeftAt.get(partition.value()))
                     .filter(leftAt -> leftAt > cutoffMillis)
                     .isEmpty();
    }

    @Contract
    void noteAgreement(Partition partition, long atMillis) {
        agreedAt.put(partition.value(), atMillis);
    }

    /// Collect `partition`'s tombstones stamped at or before `cutoffMillis` (#1777 track 3).
    Promise<Integer> collectTombstones(Partition partition, long cutoffMillis) {
        return storage.collectTombstones(ring, partition, cutoffMillis)
                      .onSuccess(collectedTombstones::addAndGet);
    }

    /// Tombstones held now (#1777 track 3, a gauge).
    public long tombstoneCount() {
        return storage.tombstoneCount();
    }

    /// Tombstones collected since start (#1777 track 3).
    public long collectedTombstoneCount() {
        return collectedTombstones.get();
    }

    /// Stray partitions dropped since start (#1777 track 3).
    public long purgedStrayPartitionCount() {
        return purgedStrayPartitions.get();
    }

    /// Partitions this node replicates that have not had a full agreement round — every co-replica SERVING with an
    /// equal digest — within `window` (#1777 track 3). A partition that cannot agree cannot collect its tombstones:
    /// a co-replica is silent, diverged or catching up.
    public int unagreedPartitions(TimeSpan window) {
        var cutoff = nowMillis() - window.millis();
        var replicationFactor = config.get().effectiveReplicationFactor(ring.nodeCount());

        return (int) IntStream.range(0, Partition.MAX_PARTITIONS)
                              .filter(index -> ring.nodesFor(Partition.at(index),
                                                             replicationFactor)
                                                   .contains(nodeId))
                              .filter(index -> Option.option(agreedAt.get(index))
                                                     .filter(at -> at > cutoff)
                                                     .isEmpty())
                              .count();
    }

    /// This node was REMOVED from the cluster while alive — a committed removal it did not ask for, e.g. after a
    /// pause or a partition (#1777 track 3, owner ruling 2026-10-03). Its store is not current with any tombstone
    /// issued since it was cut off, and a node that rejoins holding it could resurrect removed values, so the store
    /// is dropped: the node rejoins empty, exactly as a restarted one does, and catches up through the gate.
    @Contract
    public void discardStoreAfterSelfRemoval() {
        synchronized (placementLock) {
            var dropped = storage.size();
            var _ = storage.clear();

            lostAt.clear();
            catchUp.pendingPartitions().forEach(catchUp::markServing);
            log.warn("This node was removed from the DHT ring while running: dropped its {} stored entries; it "
                    + "rejoins empty and catches up",
                     dropped);
        }
    }

    /// Copies applied below this node's owner-epoch high-water since start (#1818, the owner's fence ruling):
    /// each is a write the fence would have refused as fresh. Most are pre-rewrite data being re-replicated,
    /// which is what the bypass exists for; a deposed owner's write spreading would also land here.
    public long belowHighWaterCopyCount() {
        return belowHighWaterCopies.get();
    }

    @Contract
    private void noteBelowHighWater(DHTMessage.KeyValue kv, boolean appliedBelowHighWater) {
        if (!appliedBelowHighWater) {
            return;
        }

        belowHighWaterCopies.incrementAndGet();
        log.info("Applied a copy below this node's owner-epoch high-water: partition {}, epoch {}:{}:{}",
                 ring.partitionFor(kv.key()).value(),
                 kv.epochIncarnation(),
                 kv.epochTerm(),
                 kv.epochCounter());
    }

    /// Compute a CRC32 digest over sorted key-value entries.
    static byte[] computeDigest(java.util.List<DHTMessage.KeyValue> entries) {
        var crc = new CRC32();

        entries.stream().sorted((a, b) -> Arrays.compare(a.key(), b.key())).forEach(kv -> updateCrc(crc, kv));

        return longToBytes(crc.getValue());
    }

    /// Compute a CRC32 digest over stamps in key order (A6). Two replicas agree exactly when they hold the same keys
    /// at the same stamps with the same value checksums.
    static byte[] computeStampDigest(List<KeyStamp> stamps) {
        var crc = new CRC32();

        PageBudget.sorted(stamps).forEach(stamp -> updateStampCrc(crc, stamp));

        return longToBytes(crc.getValue());
    }

    private static void updateStampCrc(CRC32 crc, KeyStamp stamp) {
        crc.update(stamp.key());
        crc.update(stamp.tombstone()
                   ? 1
                   : 0);
        crc.update(longToBytes(stamp.epochIncarnation()));
        crc.update(longToBytes(stamp.epochTerm()));
        crc.update(longToBytes(stamp.epochCounter()));
        crc.update(stamp.version().digestBytes());
        crc.update(longToBytes(stamp.valueCrc()));
    }

    /// A kind byte separates a tombstone from a live entry with an empty value (#1777 track 3).
    private static void updateCrc(CRC32 crc, DHTMessage.KeyValue kv) {
        crc.update(kv.key());
        crc.update(kv.tombstone()
                   ? 1
                   : 0);
        crc.update(kv.value());
    }

    private static byte[] longToBytes(long value) {
        return new byte[]{(byte)(value >>> 56), (byte)(value >>> 48), (byte)(value >>> 40), (byte)(value >>> 32), (byte)(value >>> 24), (byte)(value >>> 16), (byte)(value >>> 8), (byte) value};
    }
}
