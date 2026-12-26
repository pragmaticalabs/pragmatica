// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.HotWindowDeclaration;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.ReplicationFactorsError;
import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamConfigChange;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.StreamStorage;
import org.pragmatica.aether.slice.fence.OwnershipDomain;
import org.pragmatica.aether.slice.fence.OwnershipEpochHighWater;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryReasonKind;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.slice.stream.RemovalCause;
import org.pragmatica.aether.slice.stream.RingGeometry;
import org.pragmatica.aether.stream.segment.SegmentIndex;
import org.pragmatica.aether.stream.segment.StreamFootprint;
import org.pragmatica.aether.stream.segment.StreamRetentionSource.EnforcedRetention;
import org.pragmatica.aether.stream.segment.TieredStreamReader;
import org.pragmatica.aether.stream.replication.ReplicaPlacement;
import org.pragmatica.aether.stream.replication.ReplicaPlacement.StreamClass;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.stream.replication.ReplicaDescriptor;
import org.pragmatica.aether.stream.replication.ReplicaSetController.Role;
import org.pragmatica.aether.stream.replication.QuarantineView;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.replication.ReplicationMessage;
import org.pragmatica.aether.stream.topic.DurableTopicNames;
import org.pragmatica.aether.stream.provenance.LogProvenance;
import org.pragmatica.aether.stream.provenance.PartitionFlags;
import org.pragmatica.aether.stream.provenance.ProvenanceComparison;
import org.pragmatica.aether.stream.provenance.ProvenanceEntry;
import org.pragmatica.aether.stream.provenance.ProvenanceEpoch;
import org.pragmatica.aether.stream.replication.AlignedRecovery;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.WalRecord;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.DecidedWrite.Decision;
import org.pragmatica.cluster.state.kvstore.EnsureWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Lazy;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.TerminalOperation;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageReceiver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;


public final class StreamPartitionManager implements AutoCloseable {
    /// A held-back tick may be the ordinary race between the truncation tick and the snapshot interval; the
    /// second consecutive one is not (the interval has elapsed), so that is when the tick first WARNs.
    private static final long HELD_BACK_GRACE_TICKS = 2;
    /// After the first WARN, repeat every this many held-back ticks (5 min at the 30 s cadence).
    private static final long HELD_BACK_WARN_EVERY = 10;
    private static final int HELD_BACK_WARN_SAMPLE = 5;
    private static final long DEFAULT_MAX_TOTAL_BYTES = 128 * 1024 * 1024L;
    /// Ring growth leaves `budget / 4` of the budget to floors ([#growthCeilingBytes]).
    private static final long FLOOR_HEADROOM_DIVISOR = 4;
    private static final TimeSpan COMMIT_TIMEOUT = TimeSpan.timeSpan(10).seconds();
    /// #1278 ruling F: how long the publish auto-create path waits for its proposed config to commit and apply here.
    /// Inside the 5 s forward timeout that made this path asynchronous; past it the publish refuses retriably.
    private static final TimeSpan PUBLISH_COMMIT_WAIT = TimeSpan.timeSpan(2).seconds();
    /// #2981 step 2 (design §2.2 check 2, F-1a-4): how long after registration a lapse-parked ack waiter is answered unknown.
    private static final TimeSpan ACK_PARK_BUDGET = TimeSpan.timeSpan(5).seconds();
    /// Bound on dropping or checking a stream's durable footprint (a local ref write and one forced snapshot).
    private static final TimeSpan FOOTPRINT_TIMEOUT = TimeSpan.timeSpan(30).seconds();
    private static final Logger log = LoggerFactory.getLogger(StreamPartitionManager.class);
    /// Distinct lost WAL heads (node-wide, since process start): WAL recoveries refused because the WAL started above
    /// the durable sealed watermark, which already counts every offset retention reclaimed (#1278,
    /// [StreamError.WalHeadLost]). Counted once per WAL file and lost range, however often the refused recovery is
    /// re-attempted; every attempt is logged at ERROR naming the range. Any non-zero value is lost records.
    private static final AtomicLong WAL_RECOVERY_HEADS_LOST = new AtomicLong();

    /// The lost-head refusals already counted, by WAL file and the lost range: a refused partition is re-attempted on
    /// every publish and every placement edge, and each re-attempt is the SAME loss, counted once.
    private static final java.util.Set<StreamError.WalHeadLost> COUNTED_HEADS_LOST = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /// Absolute per-stream partition ceiling (#265 increment 4, spec §7/§10). Enforced PRE-COMMIT in
    /// {@link #createFreshStream} (mirroring the build-time `StreamConfigParser` check) and surfaced as the
    /// follower over-ceiling event + snapshot flag on {@link #hydrateEntry}. A fixed absolute guard (NOT the
    /// RAM-derived cap); spec §10 presents it as the tunable `[streams.limits]
    /// max_partitions_per_stream_ceiling` — this is its default. Kept in sync with the identically-named
    /// `StreamConfigParser` constant (the build-time half of the same gate).
    static final int MAX_PARTITIONS_PER_STREAM_CEILING = 1024;

    /// Cluster aggregate partition-guard factor (#265 increment 4, spec §7/§10): the guard is
    /// `CLUSTER_PARTITION_GUARD_FACTOR × clusterSize × maxDeclaredReplicas` and bounds the cluster's total
    /// materialized-ring count (Σ `partitions × replicas`) — the Kafka `100 × brokers × RF` heuristic.
    /// Enforced pre-commit ONLY where the cluster size is knowable ({@link #clusterSizeSupplier} > 0); a
    /// manager with no cluster context (Forge/unit/legacy) skips the aggregate guard and keeps only the
    /// per-stream ceiling.
    static final int CLUSTER_PARTITION_GUARD_FACTOR = 100;

    /// Reshuffle concurrency window (#265 increment 5, spec §14.2 decision 2): at most this many partitions
    /// per node may be in materialize+backfill state at once. Excess REPLICA materializations queue at the
    /// {@link #buildAndInstall} pacing seam (system streams first, then FIFO) and re-drive once a slot frees
    /// (a completed backfill or a release). OWNER materializations are NOT paced — an owner ring has no
    /// backfill (it is the source), so pacing it would only stall the owner write path with no throughput
    /// benefit. `2` is the spec default (one-at-a-time starves a large reshuffle; unbounded floods backfill).
    /// DEFAULT reshuffle concurrency. `2` is the spec default (one-at-a-time starves a large reshuffle;
    /// unbounded floods backfill). Overridable at wiring time via [#reshuffleConcurrency(int)], bound to
    /// `[streaming] reshuffle_concurrency`. Until 2026-08-16 this was a hard-coded `static final` with NO
    /// binding, while the paced-materialization error message named `reshuffle_concurrency` as though it
    /// were a knob — an operator hitting the message went looking for a setting that did not exist.
    static final int RESHUFFLE_CONCURRENCY = 2;

    /// Reconcile ticks a partition may hold a reshuffle slot before it is preempted to unblock a starving
    /// queue ([#preemptStalledSlots]). At the 5s reconcile interval this is ~30s — comfortably past
    /// `PartitionBackfill`'s own 20s bounded wait, so a healthy backfill completes or promotes long before it
    /// is ever eligible. Only applies while partitions are actually queued.
    static final int RESHUFFLE_SLOT_MAX_TICKS = 6;

    /// Flap-debounce grace, in reconcile ticks (#265 increment 5, spec §5.4 / §14.2). A materialized
    /// partition whose role transitions to NONE becomes a RELEASE CANDIDATE; it is released only after it has
    /// remained a candidate for this many {@link #reconcileReshuffle} ticks AND the catch-up + owner gates
    /// pass. A role regained within the window cancels the candidacy at zero cost (no release, no
    /// re-materialize). Tick-based (not wall-clock) so it is deterministic and test-controllable; the
    /// production scheduler runs the reconcile every {@code STREAM_RESHUFFLE_RECONCILE_INTERVAL} (5s), so
    /// `2` ticks ≈ the ~10s wall-clock debounce spec §5.4 suggests.
    static final int RELEASE_DEBOUNCE_TICKS = 2;

    /// Reconcile ticks a partition may stay held but unmaterialized before the manager WARNs
    /// ([#redriveHeldUnmaterialized]). At the 5s reconcile interval this is ~60s — well past the ~30s a stalled slot
    /// takes to be preempted ([#RESHUFFLE_SLOT_MAX_TICKS]), so reaching it means the re-drive is not converging.
    /// Repeats every this many ticks while the condition holds.
    static final int HELD_UNMATERIALIZED_WARN_TICKS = 12;

    /// The `system:*` namespace prefix (mirrors `ReplicaSetController.SYSTEM_NAMESPACE_PREFIX`). System
    /// streams are cluster-critical and full-cluster placed; per owner decision 2026-07-05 they BYPASS the
    /// off-heap budget reject (always materialize, emitting a named {@link Exhaustion.Phase#SYSTEM_OVERSUBSCRIBE}
    /// WARN when over budget) and drain FIRST in the reshuffle materialization queue.
    private static final String SYSTEM_STREAM_PREFIX = "system:";
    /// The `entity:<keyspace>` stream-name prefix of entity keyspace logs. Mirrors
    /// `org.pragmatica.aether.dht.EntityPartitionArc.ARC_PREFIX` (aether-dht, which this module does not
    /// depend on); agreement is pinned end-to-end through the real entity substrate by
    /// `StreamEntityLogSubstrateTest.append_failsWithEventDropped_whenFrozenRingCannotFitRecord_evenAtReplicationFactorOneWithoutWal`.
    private static final String ENTITY_STREAM_PREFIX = "entity:";
    /// The most one ring age tick hands over from one ring (D5): the hand-over copies the evictees while the ring holds its
    /// append lock, so the lock hold grows with what is handed over at once. Whatever else has aged out waits for the next
    /// tick. Space eviction hands over a few events per append; these caps keep a tick to a comparable bound.
    static final long RING_AGE_BATCH_EVENTS = 10_000L;
    static final long RING_AGE_BATCH_BYTES = 8L * 1024 * 1024;

    /// Default exhaustion sink — no-op. Wave 3 (`AetherNode`) replaces it with a binding to the
    /// cluster-event aggregator. See spec §4.5c.
    private static final Consumer<Exhaustion> NOOP_SINK = _ -> {};

    /// Default placement-role supplier (#265 increment 1): reports [ReplicaSetController.Role#OWNER]
    /// for every `(stream, partition)` — the always-materialize behavior that preserves the pre-seam
    /// semantics exactly. `AetherNode` late-binds the real [ReplicaSetController#roleFor].
    private static final PlacementRoleSupplier ALWAYS_OWNER = (_, _) -> ReplicaSetController.Role.OWNER;
    /// The owner-epoch source the factories without one default to; any other source a caller passes counts as bound
    /// ([StreamSeam#OWNER_EPOCH_SOURCE]).
    private static final StreamOwnerEpochSource ZERO_EPOCHS = StreamOwnerEpochSource.zero();

    /// #2201 A-05 (spec 5.1, rulings Q3/Q4): the stream registry: the entries, the applied configs, the deferred repair reports,
    /// the orphaned-WAL sets and each stream's per-partition state ([PartitionState]).
    private final StreamEntries entries = StreamEntries.streamEntries();
    /// The registry's entry map ([StreamEntries#streams]), the same object under the name existing tests reach by reflection
    /// (`StreamPartitionVisibilityTest`), so PR-2a changes no existing test beyond imports.
    private final ConcurrentHashMap<String, StreamEntry> streams = entries.streams();
    /// #2201 A-05: the materialization scheduling state, rows 20-28 of the spec table.
    private final MaterializationScheduler scheduler = MaterializationScheduler.materializationScheduler();
    /// #2201 A-14 (spec 5.1 target, bullet 4): the late-bound seams this manager's wiring has bound. Each setter registers its
    /// seam; the owner-epoch source registers when it is handed to the constructor by a caller rather than defaulted.
    private final Set<StreamSeam> boundSeams = ConcurrentHashMap.newKeySet();
    /// #2627: tail of each stream name's in-flight config submission chain, see [#inLane].
    private final ConcurrentHashMap<String, Promise<Unit>> commitLanes = new ConcurrentHashMap<>();
    private final AtomicLong totalAllocatedBytes = new AtomicLong(0);
    /// #2201 C-03 (spec 4.4 item 4): moved by every return of bytes to the pool ([#release]: a stream destroyed, a ring closed
    /// or released, a reservation handed back), so a ring frozen by a refused growth knows budget may have been freed since.
    private final AtomicLong budgetFreedGeneration = new AtomicLong(0);
    private final long maxTotalBytes;
    private final EvictionListener evictionListener;
    private final ReplicationManager replicationManager;
    private final Option<ClusterNode<KVCommand<AetherKey>>> clusterNode;
    /// Per-`(stream, partition)` epoch high-water gate (#345 item 1d-ii). [Option#none] = fence-free
    /// (the non-cluster / legacy factories), mirroring the DHT engine's `OwnerEpochGate.noOp`. When
    /// present, an append whose presented owner epoch is STRICTLY older than the partition high-water
    /// is rejected at this replica's commit point (before `buffer.append`) with a
    /// [StreamError.StaleEpochAppend] — a deposed owner is rejected everywhere.
    private final Option<OwnershipEpochHighWater> epochHighWater;
    /// Source of THIS node's current owner epoch for stamping a LOCAL publish (`publishLocal`). The
    /// floor source ([StreamOwnerEpochSource#zero]) leaves non-fenced callers stamping [Epoch#ZERO],
    /// which a fresh high-water never rejects and which never advances it.
    private volatile StreamOwnerEpochSource ownerEpochSource;
    /// Per-partition crash-durable write-ahead log opener (streaming-persistence W3/W6; since #1567 the
    /// storage instance's [org.pragmatica.storage.StorageInstance#openLog]). [Option#none]
    /// = no WAL ⇒ exactly the pre-WAL behavior (Forge/unit/legacy factories). When present, each
    /// partition opens its own [AppendLog] `<streamName>/<partition>` at
    /// ring-create time, and an OWNER publish (`publishLocal`) does not ack until the event is
    /// fsync-durable in that WAL. The replica-receive path (`appendRecovered`) writes the same WAL and
    /// makes it durable at [#syncReplicated] (#634 item 1, #1244).
    private final Option<AppendLog.Opener> logs;
    /// #1505 R3: serialises RECORDING a divergence ([PartitionQuarantine#recordDivergence], called inside a ring's
    /// ordered section) against a self-promotion and its completion ack ([#quarantineView]). A promotion that runs
    /// under it either completes before the divergence is recorded, or sees the record and refuses; no ack can
    /// leave in between. Lock order is always ring section → this lock, never the reverse, because a promotion
    /// never appends to a ring.
    private final Object quarantineLock = new Object();
    /// #1596: the durable partition flag, late-bound ([#partitionFlags(PartitionFlags)]).
    private volatile Option<PartitionFlags> partitionFlags = none();
    /// Raise-before-resolve (#2004) for [PartitionState.RepairEpisode#refusedCuts]: recording a refusal and raising it, and removing it and resolving it, each happen
    /// under this monitor, so a close that lands while the refusal is being raised waits for it and delivers [refused, resumed], never
    /// [resumed, refused] (which the aggregator drops, leaving the warning open). These race in production: the refusal is raised on the
    /// repair path (a backfill thread), the close from the reconcile tick that releases the replica or the thread that destroys the stream. A leaf
    /// lock: while it is held only the map and [OperatorWarnings#raise] (a log line and a bounded hand-off) run.
    private final Object refusedCutOrder = new Object();

    /// Test seam: runs after a refusal is recorded and before it is raised, inside the monitor.
    private volatile Runnable refusalWindowHook = () -> {};

    @Contract
    void refusalWindowHook(Runnable hook) {
        this.refusalWindowHook = hook;
    }

    /// #1730 phase 2: where a replica's divergent-tail truncation is reported to the operator, late-bound
    /// ([#operatorWarnings(OperatorWarningSink)]); log-only until then.
    private volatile OperatorWarningSink operatorWarnings = OperatorWarningSink.logOnly();

    /// #1730 phase 2 / #1873: the committed ownership records a validated consumer read is checked against, late-bound
    /// ([#ownershipRecords(OwnerActivation.OwnershipRecordSource)]); none until wired.
    private volatile OwnerActivation.OwnershipRecordSource ownershipRecords = OwnerActivation.OwnershipRecordSource.UNWIRED;

    /// #2981 step 2 (design §2.2): this node's lease, read by the owner checks ([#ownerLease(OwnerLease)]); [OwnerLease#UNWIRED]
    /// (compared by identity) until wired.
    private volatile OwnerLease ownerLease = OwnerLease.UNWIRED;
    /// #2981 step 2 (design §2.2 check 3): whether this node is activated for the ownership it holds, late-bound
    /// ([#ownerActivated(OwnerActivatedView)]); unchecked until wired.
    private volatile OwnerActivatedView ownerActivated = ACTIVATION_UNCHECKED;
    /// #2981 step 2 (design §2.2 check 2): ack waiters whose replicas confirmed while the lease was lapsed ([#awaitReplication]).
    private final Set<ParkedAck> parkedAcks = ConcurrentHashMap.newKeySet();

    /// Test seam (#2981 S12), see [#beforeParkJoinProbe(Runnable)]; nothing until a test sets it.
    private volatile Runnable beforeParkJoinProbe = () -> {};

    /// #3754: the lifetime of this manager's scheduled tasks (the unsettled-repair report, the park expiry). [#close()] ends it, so
    /// no timer fires a body after the stop. Volatile only so a test can substitute a fake seam ([#schedulingSeam]); never swapped
    /// in production, because a closed manager is not re-activated.
    private volatile OwnerLifetime lifetime = OwnerLifetime.ownerLifetime();

    /// Test seam (#3754), see [#beforeUnsettledReportProbe(Runnable)]; nothing until a test sets it.
    private volatile Runnable beforeUnsettledReportProbe = () -> {};

    /// Test seam (#3754), see [#afterCloseDrainProbe(Runnable)]; nothing until a test sets it.
    private volatile Runnable afterCloseDrainProbe = () -> {};

    /// #2590 P1: where a partition's committed position and its suffix truncations are told, late-bound
    /// ([#partitionLogEvents(PartitionLogEvents)]); nobody until wired.
    private volatile PartitionLogEvents partitionLogEvents = PartitionLogEvents.NONE;
    /// #2201 C-16: the sealed tier a validated consumer read falls back to below the ring tail, late-bound
    /// ([#tieredReader(TieredStreamReader)]); none until wired, and then such a read answers `CursorExpired` at the ring tail.
    private volatile Option<TieredStreamReader> tieredReader = Option.none();
    /// Where each committed epoch began (#1873; read by #1971 I-24 and #1938 I-25). Production passes the committed record's
    /// starts to the factory; [CommittedEpochStarts#NONE] knows none, so a copy that holds anything is doubted from 0 until it
    /// has been compared, and an empty catch-up slice stays empty.
    private volatile CommittedEpochStarts committedEpochStarts = CommittedEpochStarts.NONE;

    /// A copy's verdict on an epoch ([PartitionState.Standing#epochTrust]). `lineage` is the newest committed epoch whose lineage
    /// this copy is known to follow (#1971): `epoch` itself once verified; for a doubted copy, the lineage an earlier verification
    /// named (none when nothing verified it), which a later judgment starts from again. A copy no verification names is judged
    /// by every epoch its own history records ([#recordedDoubtStart]), never by a lineage remembered from an earlier judgment.
    record EpochTrust(Epoch epoch, boolean verified, Option<Epoch> lineage) {
        static EpochTrust verifiedFor(Epoch epoch) {
            return new EpochTrust(epoch, true, some(epoch));
        }
    }

    /// The owner's reported visible position ([PartitionState.Standing#replicaCommitted]). `epoch` is the owner epoch this copy
    /// follows. `announcedUnder` is the epoch of the owner life that reported `through` in this node's life (PR-2f S2, know
    /// `e10cf838c9`): none for a mark a batch opened, and an earlier epoch than `epoch` for one a batch of a newer epoch carried
    /// over. [#replicaStaleness] decides from it, so a carried mark stays the ended life's (#3325).
    record CommittedMark(Epoch epoch, long through, Option<Epoch> announcedUnder) {
        static CommittedMark announced(Epoch epoch, long through) {
            return new CommittedMark(epoch, through, some(epoch));
        }

        static CommittedMark openedByBatch(Epoch epoch) {
            return new CommittedMark(epoch, -1L, none());
        }

        CommittedMark carriedInto(Epoch newerEpoch) {
            return new CommittedMark(newerEpoch, through, announcedUnder);
        }

        CommittedMark loweredTo(long keep) {
            return new CommittedMark(epoch, keep, announcedUnder);
        }
    }

    private volatile Option<TimeSpan> repairReportBound = Option.none();

    private final java.util.concurrent.atomic.AtomicLong repairGeneration = new java.util.concurrent.atomic.AtomicLong();

    private volatile boolean operatorWarningsBound = false;

    /// The manager's own [WalFailStop]: both reports raise operator warnings under the subject `stream[partition]`.
    private final WalFailStop walAlarms = WalFailStop.walFailStop(this::walFailStopped, this::walWritable);

    /// Know 3b01e624f1: the WAL directories (`<stream>@<incarnation>`) under the log root as they were when the first stream life was adopted,
    /// i.e. at startup. Read once, by the first life-reports drain ([#drainLifeReports]), never on the adopting thread (#2952: the walk held
    /// the KV dispatcher ~670 ms). The drain starts right after the first adoption, so the walk can list a directory this process created
    /// meanwhile: a report never names a life this process proposed or adopted up to the adoption it reports ([StreamEntries#ownLives]).
    private final Lazy<List<String>> walDirectoriesAtStart = Lazy.lazy(this::scanWalDirectories);
    /// #2952: held by the one thread draining [StreamEntries#lifeReports], so the reports run one at a time, in adoption order.
    private final AtomicBoolean lifeReportsDraining = new AtomicBoolean();

    private static final long DURABLE_WATERMARK_TTL_NANOS = 10_000_000_000L;

    /// Bumped on every ring install and release; a watermark read that started before a bump is never cached, so a
    /// slow read cannot put a pre-install value back after the drop.
    private final AtomicLong watermarkGeneration = new AtomicLong();
    /// Where the next page of a held-unmaterialized partition's read-only WAL scan starts ([#readHeldDurable]), so a reader
    /// paging the log sequentially reads it once rather than once per page. A hint is only a start position: a page read
    /// from it that does not begin at the expected offset is read again from the start of the file.
    private final ConcurrentHashMap<PartitionRef, ScanHint> heldScanHints = new ConcurrentHashMap<>();
    /// R(F): what this process promised for the WAL file F of a log it holds without a live [AppendLog], keyed by the log name
    /// ([StreamEntry#logName]) because the promise is about the file, not the partition slot (C-A2-5-R1). It is the `processPromise` a
    /// catch-up read, a watermark inspect and a materialize pass: a bad frame at or below a record this node has named durable is
    /// damage, never a torn end. RAISED by the watermark publish ([#heldNotMaterializedWatermark]: the WAL head only, as a max under
    /// the generation guard), SET at release to the closed log's [AppendLog#promisedHead] ([#setReleasedBound]: role loss and stream
    /// close; a SET, not a max, because a cut made while materialized lowers it), and removed at destroy ([#forgetPublishedBounds]).
    /// Absent until the node has named a watermark or released a log. The install keeps it: a materialized log promises W.
    private final ConcurrentHashMap<String, Long> publishedHeldBounds = new ConcurrentHashMap<>();
    /// The clock of the watermark cache's TTL; a test replaces it to expire the cache without waiting.
    private volatile LongSupplier durableClockNanos = System::nanoTime;
    /// Source of the durable last-sealed offset per `(stream, partition)` (streaming-persistence W4).
    /// Bounds WAL replay when a partition ring is (re)built: sealed segments already serve
    /// `[0, lastSealedOffset]`, so a recovered ring is seeded above that bound and replays only the
    /// un-sealed WAL tail at its original offsets. The floor source ([LastSealedOffsetSource#none] →
    /// `-1`) leaves Forge/unit/legacy callers replaying the whole log from offset 0; the aether-level
    /// wiring binds it to the node's [org.pragmatica.aether.stream.segment.SegmentIndex].
    private final LastSealedOffsetSource lastSealedOffset;
    /// Bound for WAL truncation (#1345): the sealed watermarks a restart would REBUILD, not the live index.
    /// See [DurableSealedOffsetSource]. The production wiring derives it from the latest metadata snapshot on
    /// disk; the standalone/test factories treat their single source as durable.
    private final DurableSealedOffsetSource durableSealedOffset;
    /// See [#walReclamationHeldBackTicks]. Written only by the truncation tick.
    private volatile long walReclamationHeldBackTicks;
    private volatile Consumer<Exhaustion> exhaustionSink = NOOP_SINK;
    /// Placement-role seam (#265 increment 1/2): consulted per `(stream, partition)` to GATE ring
    /// materialization on placement — a ring is built iff `roleFor` reports OWNER/REPLICA (increment 2).
    /// Defaults to [#ALWAYS_OWNER] (materialize-everything, byte-identical to the pre-seam behavior);
    /// `AetherNode` late-binds [ReplicaSetController#roleFor] AFTER the controller is constructed (it is
    /// built after this manager — the same construction-order inversion the `streamPartitionManagerRef`
    /// seam resolves). Volatile: set once at wiring, read on the hydrate/create, snapshot, and lazy-
    /// materialize paths.
    private volatile PlacementRoleSupplier placementRoleSupplier = ALWAYS_OWNER;

    /// Live cluster-size source for the aggregate partition guard (#265 increment 4). Defaults to `() -> 0`
    /// (cluster size UNKNOWN — Forge/unit/legacy managers), which DISABLES the aggregate guard so only the
    /// per-stream ceiling applies; `AetherNode` late-binds this to the topology observer's live count — the
    /// SAME source [ReplicaSetController] uses for HRW placement, so the guard's node count matches placement.
    /// Volatile: set once at wiring, read on the create-admission and snapshot paths.
    private volatile IntSupplier clusterSizeSupplier = () -> 0;

    /// Committed-config source for the owner-side forwarded-publish race recovery (write-forward race fix,
    /// see {@link CommittedConfigSource} / {@link #publishForwarded}). Defaults to "not visible on this
    /// node" (Forge/unit/legacy managers and the pre-wiring window), which makes a forwarded publish for a
    /// stream this owner cannot yet see resolve to the retryable {@link StreamError.StreamConfigNotYetVisible}
    /// rather than a permanent failure; `AetherNode` late-binds the node's committed KV state. Volatile:
    /// set once at wiring, read only on the forwarded-publish recovery path.
    private volatile CommittedConfigSource committedConfigSource = _ -> Option.none();

    /// Test-only gate, see [#configApplyGateForTest]. A no-op unless a test sets it.
    private volatile Consumer<String> configApplyGate = _ -> {};

    /// Test-only gate, see [#adoptionGateForTest]. A no-op unless a test sets it.
    private volatile Consumer<String> adoptionGate = _ -> {};

    /// Default replica-catch-up source (#265 increment 5): reports "everyone caught up" — a large
    /// other-caught-up count (so the release catch-up gate always passes) and `selfCaughtUp = true` (so an
    /// in-flight slot frees on the next tick). Forge/unit/legacy managers keep this; `AetherNode` late-binds
    /// the real registry-backed view. The release gate never fires on those managers anyway, because the
    /// periodic {@link #reconcileReshuffle} is only scheduled on a real node.
    private static final ReplicaCatchupSource ALL_CAUGHT_UP = (_, _) -> new ReplicaCatchupSource.CatchupView(Integer.MAX_VALUE,
                                                                                                             true);

    /// Default owner-release guard (#265 increment 5): reports "committed owner is elsewhere" for every arc,
    /// so the owner rule never blocks release on a manager with no committed-ownership source. `AetherNode`
    /// late-binds the real committed-`StreamPartitionOwnershipValue` check.
    private static final OwnerReleaseGuard OWNER_ELSEWHERE = (_, _) -> true;

    /// Live catch-up view for the release catch-up gate + in-flight slot completion (#265 increment 5).
    /// `AetherNode` binds it to the [org.pragmatica.aether.stream.replication.ReplicaRegistry]. Default:
    /// [#ALL_CAUGHT_UP]. Volatile: set once at wiring, read on the reconcile tick.
    private volatile ReplicaCatchupSource catchupSource = ALL_CAUGHT_UP;
    /// Live committed-ownership guard for the owner release rule (#265 increment 5): a node never releases a
    /// partition whose COMMITTED owner is still itself. `AetherNode` binds it to the committed
    /// `StreamPartitionOwnershipValue`. Default: [#OWNER_ELSEWHERE]. Volatile: set once at wiring, read on
    /// the reconcile tick.
    private volatile OwnerReleaseGuard ownerReleaseGuard = OWNER_ELSEWHERE;

    /// Default owner-write admission (#1230): no committed ownership source, so no application append is
    /// refused on ownership grounds. Forge/unit/legacy managers keep this; `AetherNode` late-binds the real
    /// committed-`StreamPartitionOwnershipValue` check.
    private static final OwnerWriteAdmission ADMIT_ALL = (_, _) -> Option.none();
    /// Default owner promotion block source (#1555): no promotion gate, so nothing is ever blocked.
    private static final OwnerBlockSource NO_BLOCK = (_, _) -> Option.none();
    /// Replication receipt and backfill land the COMMITTED owner's events on a replica, so they carry no
    /// owner-write admission (#1230) — only the epoch fence applies to them.
    private static final Result<Unit> RECEIPT_NEEDS_NO_ADMISSION = Result.unitResult();
    /// A publish with no confirmation barrier: the floor check is trivially met.
    private static final int NO_REPLICA_FLOOR = 0;
    /// The base of every partition log's owner-epoch history (#1596, spec #1569 §7.5.2): 0 until operator
    /// resolution (AD14) can start a copy at a `BASE(d)` entry.
    private static final long PROVENANCE_BASE = 0L;

    /// Live committed-ownership admission for application appends (#1230). Consulted by [#publishLocal]
    /// ONLY — never by [#appendRecovered], which lands the committed owner's replicated/backfilled events on
    /// a replica. Default: [#ADMIT_ALL]. Volatile: set once at wiring, read on every owner-path append.
    private volatile OwnerWriteAdmission ownerWriteAdmission = ADMIT_ALL;
    /// Owner promotion gate (#1555), consulted by every application append (after the committed-owner
    /// admission) and by owner-role reads ([#readServing], [#mayServeAsOwner]). Default: [#admitUnwired].
    /// Volatile: set once at wiring.
    private volatile OwnerServeGate ownerServeGate = this::admitUnwired;
    /// Why this node's owner promotion of a partition waits for an operator (#1555), read by the partition status
    /// view. Default: [#NO_BLOCK]. Volatile: set once at wiring.
    private volatile OwnerBlockSource ownerBlockSource = NO_BLOCK;

    private volatile StreamFootprint streamFootprint = StreamFootprint.NONE;

    /// Reshuffle-concurrency permits (#265 increment 5): [#reshuffleConcurrency] slots gating REPLICA
    /// materialize+backfill. Acquired in {@link #buildAndInstall} for a REPLICA partition, released when the
    /// partition reaches CAUGHT_UP / loses the role / is released. Fair=false (throughput over ordering; the
    /// queue provides the ordering). Replaced wholesale by [#reshuffleConcurrency(int)] at wiring time, which
    /// is why neither this nor the limit beside it is final.
    private volatile Semaphore reshuffleSlots = new Semaphore(RESHUFFLE_CONCURRENCY);
    /// See [#segmentTierPressure(SegmentTierPressure)].
    private volatile SegmentTierPressure segmentTierPressure = SegmentTierPressure.NONE;
    /// The reshuffle-slot limit in force. Reported by [org.pragmatica.aether.stream.StreamError.ReshufflePaced]
    /// so the operator-facing message states the ACTUAL bound rather than a compile-time constant.
    private volatile int reshuffleConcurrency = RESHUFFLE_CONCURRENCY;

    /// WARNs raised for partitions held-but-unmaterialized past [#HELD_UNMATERIALIZED_WARN_TICKS] since boot.
    private final AtomicLong heldUnmaterializedWarnings = new AtomicLong(0);

    /// Monotonic reconcile-tick counter driving the debounce (one increment per {@link #reconcileReshuffle}).
    private final AtomicLong reconcileTick = new AtomicLong(0);
    /// Count of partition rings released on role loss since boot (#265 increment 5 observability).
    private final AtomicLong releasedSinceBoot = new AtomicLong(0);
    /// Best-effort-stream events dropped by a frozen ring since boot (#1233 observability).
    private final AtomicLong droppedEventsSinceBoot = new AtomicLong(0);
    /// Owner publishes refused because a frozen ring dropped the event on a durable stream (#1233).
    private final AtomicLong refusedPublishDropsSinceBoot = new AtomicLong(0);
    /// Replicated appends refused because this replica's frozen ring dropped the event (#1233).
    private final AtomicLong refusedReplicaDropsSinceBoot = new AtomicLong(0);
    /// Replica partitions quarantined since boot because a divergent held entry was found (#1505 F2).
    private final AtomicLong quarantinedPartitionsSinceBoot = new AtomicLong(0);
    /// #2981 step 2 (design 2.2 check 3): cuts asked to go below the ring's visible offset, by outcome (`refused`: a confirmation-factor >= 2
    /// cut that did not happen, counted per refused attempt; `retracted`: a CF = 1 or non-durable cut that went through). Since boot.
    private final AtomicLong truncationRefusedBelowVisible = new AtomicLong(0);
    private final AtomicLong truncationRetractedBelowVisible = new AtomicLong(0);

    private StreamPartitionManager(long maxTotalBytes,
                                   EvictionListener evictionListener,
                                   ReplicationManager replicationManager,
                                   Option<ClusterNode<KVCommand<AetherKey>>> clusterNode,
                                   Option<OwnershipEpochHighWater> epochHighWater,
                                   StreamOwnerEpochSource ownerEpochSource,
                                   Option<AppendLog.Opener> logs,
                                   LastSealedOffsetSource lastSealedOffset,
                                   DurableSealedOffsetSource durableSealedOffset) {
        this(maxTotalBytes,
             evictionListener,
             replicationManager,
             clusterNode,
             epochHighWater,
             ownerEpochSource,
             CommittedEpochStarts.NONE,
             logs,
             lastSealedOffset,
             durableSealedOffset);
    }

    private StreamPartitionManager(long maxTotalBytes,
                                   EvictionListener evictionListener,
                                   ReplicationManager replicationManager,
                                   Option<ClusterNode<KVCommand<AetherKey>>> clusterNode,
                                   Option<OwnershipEpochHighWater> epochHighWater,
                                   StreamOwnerEpochSource ownerEpochSource,
                                   CommittedEpochStarts committedEpochStarts,
                                   Option<AppendLog.Opener> logs,
                                   LastSealedOffsetSource lastSealedOffset,
                                   DurableSealedOffsetSource durableSealedOffset) {
        this.maxTotalBytes = maxTotalBytes;
        this.evictionListener = evictionListener;
        this.replicationManager = replicationManager;
        this.clusterNode = clusterNode;
        this.epochHighWater = epochHighWater;
        this.ownerEpochSource = ownerEpochSource;
        if (ownerEpochSource != ZERO_EPOCHS) {
            boundSeams.add(StreamSeam.OWNER_EPOCH_SOURCE);
        }

        this.committedEpochStarts = committedEpochStarts;
        if (committedEpochStarts != CommittedEpochStarts.NONE) {
            boundSeams.add(StreamSeam.EPOCH_STARTS);
        }

        this.logs = logs;
        this.lastSealedOffset = lastSealedOffset;
        this.durableSealedOffset = durableSealedOffset;
        replicationManager.observeAcks(this::onReplicaAck);
    }

    /// See [#WAL_RECOVERY_HEADS_LOST].
    public static long walRecoveryHeadsLost() {
        return WAL_RECOVERY_HEADS_LOST.get();
    }

    public static StreamPartitionManager streamPartitionManager() {
        return new StreamPartitionManager(DEFAULT_MAX_TOTAL_BYTES,
                                          EvictionListener.NOOP,
                                          ReplicationManager.NONE,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          Option.none(),
                                          LastSealedOffsetSource.none(),
                                          DurableSealedOffsetSource.none());
    }

    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes) {
        return new StreamPartitionManager(maxTotalBytes,
                                          EvictionListener.NOOP,
                                          ReplicationManager.NONE,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          Option.none(),
                                          LastSealedOffsetSource.none(),
                                          DurableSealedOffsetSource.none());
    }

    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes, EvictionListener evictionListener) {
        return new StreamPartitionManager(maxTotalBytes,
                                          evictionListener,
                                          ReplicationManager.NONE,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          Option.none(),
                                          LastSealedOffsetSource.none(),
                                          DurableSealedOffsetSource.none());
    }

    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                EvictionListener evictionListener,
                                                                ReplicationManager replicationManager) {
        return new StreamPartitionManager(maxTotalBytes,
                                          evictionListener,
                                          replicationManager,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          Option.none(),
                                          LastSealedOffsetSource.none(),
                                          DurableSealedOffsetSource.none());
    }

    /// Test seam: a manager whose partition logs are opened (and inspected) through `logs`, so a test can hold an
    /// inspect at a chosen point.
    static StreamPartitionManager streamPartitionManagerOverLogs(long maxTotalBytes,
                                                                 Option<AppendLog.Opener> logs,
                                                                 LastSealedOffsetSource lastSealedOffset) {
        return new StreamPartitionManager(maxTotalBytes,
                                          EvictionListener.NOOP,
                                          ReplicationManager.NONE,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          logs,
                                          lastSealedOffset,
                                          DurableSealedOffsetSource.same(lastSealedOffset));
    }

    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                EvictionListener evictionListener,
                                                                ReplicationManager replicationManager,
                                                                ClusterNode<KVCommand<AetherKey>> clusterNode) {
        return new StreamPartitionManager(maxTotalBytes,
                                          evictionListener,
                                          replicationManager,
                                          Option.some(clusterNode),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          Option.none(),
                                          LastSealedOffsetSource.none(),
                                          DurableSealedOffsetSource.none());
    }

    /// Fence-enabled factory (#345 item 1d-ii): every local and replicated-receive append is
    /// owner-epoch-fenced against `epochHighWater` (the per-`(stream, partition)` domain high-water,
    /// CP-seeded and observe-advanced by 1d-i). Local publishes are stamped with this node's current
    /// owner epoch from `ownerEpochSource`; replicated batches carry the sending owner's epoch on the
    /// wire. The aether-level wiring supplies both, and — the only factory that demands it — the DURABLE
    /// sealed bound WAL truncation uses (#1345): `lastSealedOffset` seeds recovery from the live index,
    /// `durableSealedOffset` is what a restart would rebuild, and the two differ by exactly the refs not yet
    /// snapshotted. Passing the live index for both re-creates the renumbering this parameter exists to end.
    ///
    /// `epochStarts` is required here (#1971, the 5.1 seam rule): the committed epoch starts a non-owner copy's doubted prefix
    /// (I-24) and a catch-up from a source with no log (I-25) are judged by; [CommittedEpochStarts#NONE] is the default of the
    /// other factories only.
    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                EvictionListener evictionListener,
                                                                ReplicationManager replicationManager,
                                                                ClusterNode<KVCommand<AetherKey>> clusterNode,
                                                                OwnershipEpochHighWater epochHighWater,
                                                                StreamOwnerEpochSource ownerEpochSource,
                                                                CommittedEpochStarts epochStarts,
                                                                Option<AppendLog.Opener> logs,
                                                                LastSealedOffsetSource lastSealedOffset,
                                                                DurableSealedOffsetSource durableSealedOffset) {
        return new StreamPartitionManager(maxTotalBytes,
                                          evictionListener,
                                          replicationManager,
                                          Option.some(clusterNode),
                                          Option.some(epochHighWater),
                                          ownerEpochSource,
                                          epochStarts,
                                          logs,
                                          lastSealedOffset,
                                          durableSealedOffset);
    }

    /// Test/standalone factory wiring a per-partition crash-durable WAL root (streaming-persistence
    /// W3/W6) with the no-op eviction / no-replication / no-cluster / fence-free defaults. When
    /// `walBaseDir` is [Option#none] this is byte-identical to {@link #streamPartitionManager(long)};
    /// when present every partition opens a [AppendLog] and an owner publish is fsync-gated. The
    /// last-sealed source is the floor ([LastSealedOffsetSource#none] → `-1`), so a rebuilt partition
    /// replays its whole WAL from offset 0 (no sealed segments in this standalone path).
    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes, Option<Path> walBaseDir) {
        return streamPartitionManager(maxTotalBytes, walBaseDir, LastSealedOffsetSource.none());
    }

    /// Test/standalone factory wiring BOTH a per-partition WAL root (W3/W6) and an explicit last-sealed
    /// source (streaming-persistence W4) with the no-op eviction / no-replication / no-cluster /
    /// fence-free defaults. On partition (re)build each ring seeds above `lastSealedOffset` and replays
    /// only the un-sealed WAL tail at its original offsets — letting a "restart" be simulated by building
    /// a second manager on the same `walBaseDir`. A `-1` source replays the full log from offset 0.
    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                Option<Path> walBaseDir,
                                                                LastSealedOffsetSource lastSealedOffset) {
        return new StreamPartitionManager(maxTotalBytes,
                                          EvictionListener.NOOP,
                                          ReplicationManager.NONE,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          walBaseDir.map(AppendLog.Opener::directory),
                                          lastSealedOffset,
                                          DurableSealedOffsetSource.same(lastSealedOffset));
    }

    /// Test/standalone factory wiring an eviction listener (the segment sealer) together with a per-partition
    /// WAL root and a last-sealed source, with the no-replication / no-cluster / fence-free defaults — the
    /// seal → sealed-watermark → WAL-truncation → recovery chain end to end without a cluster (#1234). The
    /// source is treated as durable: truncation runs off it directly.
    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                EvictionListener evictionListener,
                                                                Option<Path> walBaseDir,
                                                                LastSealedOffsetSource lastSealedOffset) {
        return streamPartitionManager(maxTotalBytes,
                                      evictionListener,
                                      walBaseDir,
                                      lastSealedOffset,
                                      DurableSealedOffsetSource.same(lastSealedOffset));
    }

    /// As above, with the DURABLE bound for WAL truncation supplied separately (#1345) — the seal →
    /// snapshot-lag → truncation → crash → recovery chain, where the live index and the refs on disk differ.
    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                EvictionListener evictionListener,
                                                                Option<Path> walBaseDir,
                                                                LastSealedOffsetSource lastSealedOffset,
                                                                DurableSealedOffsetSource durableSealedOffset) {
        return new StreamPartitionManager(maxTotalBytes,
                                          evictionListener,
                                          ReplicationManager.NONE,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          walBaseDir.map(AppendLog.Opener::directory),
                                          lastSealedOffset,
                                          durableSealedOffset);
    }

    /// As above, with a [ReplicationManager] instead of the explicit durable bound — the seal → WAL →
    /// recovery chain behind a REAL confirmation-factor acknowledgement gate, which is the only wiring in which a
    /// restart's visibility watermark is observable (#1387). An RF=1 or no-replication setup cannot see it:
    /// [org.pragmatica.aether.stream.replication.ReplicationManager#replicatedThrough] answers
    /// `Long.MAX_VALUE` for `confirmationFactor <= 1`, so visible and durable coincide there.
    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                EvictionListener evictionListener,
                                                                ReplicationManager replicationManager,
                                                                Option<Path> walBaseDir,
                                                                LastSealedOffsetSource lastSealedOffset) {
        return new StreamPartitionManager(maxTotalBytes,
                                          evictionListener,
                                          replicationManager,
                                          Option.none(),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          walBaseDir.map(AppendLog.Opener::directory),
                                          lastSealedOffset,
                                          DurableSealedOffsetSource.same(lastSealedOffset));
    }

    public static StreamPartitionManager streamPartitionManager(long maxTotalBytes,
                                                                ClusterNode<KVCommand<AetherKey>> clusterNode) {
        return new StreamPartitionManager(maxTotalBytes,
                                          EvictionListener.NOOP,
                                          ReplicationManager.NONE,
                                          Option.some(clusterNode),
                                          Option.none(),
                                          ZERO_EPOCHS,
                                          Option.none(),
                                          LastSealedOffsetSource.none(),
                                          DurableSealedOffsetSource.none());
    }

    /// Placement-role supplier seam (#265 increment 1). Reports whether THIS node is the OWNER, a
    /// (non-owner) REPLICA, or NONE for a `(stream, partition)` under the current HRW placement, so a
    /// later increment can gate ring materialization on placement (materialize iff OWNER/REPLICA). The
    /// default ([#ALWAYS_OWNER]) reports OWNER for every partition — always-materialize, byte-identical
    /// to the pre-seam behavior. `AetherNode` late-binds [ReplicaSetController#roleFor].
    @FunctionalInterface
    public interface PlacementRoleSupplier {
        ReplicaSetController.Role roleFor(String stream, int partition);
    }

    /// Live replica catch-up view for the reshuffle release gate + slot completion (#265 increment 5). One
    /// committed lookup answers both facts the manager cannot compute locally: `caughtUpReplicaCount` — how
    /// many OTHER (non-self) replicas of the current registered replica set have reached CAUGHT_UP (the
    /// release catch-up gate compares this against the effective, clamped RF), and `selfCaughtUp` — whether
    /// THIS node has finished backfilling the partition (so its reshuffle slot may free). `AetherNode` binds
    /// it to the [org.pragmatica.aether.stream.replication.ReplicaRegistry]; the default reports everyone
    /// caught up.
    @FunctionalInterface
    public interface ReplicaCatchupSource {
        CatchupView catchupView(String stream, int partition);

        record CatchupView(int caughtUpReplicaCount, boolean selfCaughtUp) {}
    }

    /// Committed-ownership release guard for the owner rule (#265 increment 5). Reports whether it is safe —
    /// on the ownership axis — to release `(stream, partition)`: `true` when the COMMITTED
    /// `StreamPartitionOwnershipValue.owner` names a DIFFERENT node than self (or no ownership record is
    /// committed), `false` while it still names self. A node that has lost the HRW OWNER role but is still
    /// the committed (fenced) owner must NOT release until the 1d-iii reshuffle driver commits the ownership
    /// change. `AetherNode` binds it to the committed ownership record; the default never blocks.
    @FunctionalInterface
    public interface OwnerReleaseGuard {
        boolean committedOwnerElsewhere(String stream, int partition);
    }

    /// Committed-ownership admission for application appends (#1230). Reports the COMMITTED
    /// `StreamPartitionOwnershipValue.owner` of `(stream, partition)` when it names a node OTHER than self;
    /// [Option#none] when self is the committed owner or no ownership record is committed (the cold-start
    /// window, where the fence is inert and HRW routing alone picks the writer). Holding the partition ring
    /// authorizes reads and replication receipt, never an application write: the epoch fence cannot tell a
    /// live replica from the owner, because both stamp the same committed epoch. `AetherNode` binds it to the
    /// committed ownership record; the default admits every append.
    @FunctionalInterface
    public interface OwnerWriteAdmission {
        Option<NodeId> remoteCommittedOwner(String stream, int partition);
    }

    /// Owner promotion gate (#1555): whether this node may ACT as owner of `(stream, partition)` — admitted, or
    /// refused with a transient cause while promotion (fresh ownership view + catch-up) is pending.
    /// `AetherNode` binds [OwnerActivation#admit]; the default admits everything ([#admitUnwired]).
    ///
    /// C-4110-1 (#4110): an admission carries the `ownerEpoch` of the ONE committed record the gate read and judged, the only
    /// epoch an owner append stamps; `none` when it admitted with no record. An append refuses a `none` from a wired gate.
    @FunctionalInterface
    public interface OwnerServeGate {
        Result<Option<Epoch>> admit(String stream, int partition);
    }

    /// #2981 step 2 (design §2.2 check 3): whether this node is activated for exactly the ownership it holds now, with no side
    /// effect. `AetherNode` binds [OwnerActivation#isActivated]; the default reports activated (the pre-lease owner rule).
    /// C-4110-1 (#4110): judged against `record`, the committed record the caller read once, never a second read.
    @FunctionalInterface
    public interface OwnerActivatedView {
        boolean isActivated(String stream, int partition, Option<StreamPartitionOwnershipValue> record);
    }

    private static final OwnerActivatedView ACTIVATION_UNCHECKED = (_, _, _) -> true;

    /// Owner promotion block (#1555): the reason this node's promotion of `(stream, partition)` cannot complete
    /// without an operator, if any. `AetherNode` binds [OwnerActivation#blockOf]; the default reports none.
    @FunctionalInterface
    public interface OwnerBlockSource {
        Option<OwnerActivation.ActivationBlock> blockOf(String stream, int partition);
    }

    /// Committed-config source for the owner-side forwarded-publish race recovery (write-forward race fix).
    /// Reports the LOCALLY-VISIBLE committed `StreamConfig` for a stream, read straight from applied KV
    /// state, so the {@link #publishForwarded} path can lazily materialize a partition whose config commit
    /// has not yet reached this owner's `onStreamConfigPut` notification. [Option#none] means "not visible
    /// on this node yet" (the bootstrap window / Forge/unit/legacy managers); `AetherNode` binds it to the
    /// node's committed KV state so the committed replication factor is preserved on materialization.
    @FunctionalInterface
    public interface CommittedConfigSource {
        Option<StreamConfig> committedConfig(String streamName);
    }

    /// Value key for a single `(stream, partition)` arc — the map/set key for the reshuffle in-flight set,
    /// materialization queues, and release candidacy (#265 increment 5). Record equality gives correct
    /// hashing without a hand-rolled key.
    record PartitionRef(String streamName, int partition) {}

    public long totalAllocatedBytes() {
        return totalAllocatedBytes.get();
    }

    public long maxTotalBytes() {
        return maxTotalBytes;
    }

    /// Bytes available in the shared elastic pool: `maxTotalBytes − totalAllocatedBytes`. Telemetry
    /// and test accessor. See spec §4.4.
    public long availableBytes() {
        return maxTotalBytes - totalAllocatedBytes.get();
    }

    /// Install the budget-exhaustion sink (Wave 3 binds it to the cluster-event aggregator). Default
    /// is a no-op. See spec §4.5c / reconciliation #14.
    @Contract
    public void exhaustionSink(Consumer<Exhaustion> sink) {
        this.exhaustionSink = sink;
        boundSeams.add(StreamSeam.EXHAUSTION_SINK);
    }

    /// Late-bind the placement-role supplier (#265 increment 1). `AetherNode` wires this to
    /// [ReplicaSetController#roleFor] after the controller is constructed (it is built after this
    /// manager). Until then — and in Forge/unit/legacy managers — the default reports OWNER for every
    /// partition (always-materialize). Set once at wiring; read on the snapshot path.
    @Contract
    public void placementRoleSupplier(PlacementRoleSupplier supplier) {
        this.placementRoleSupplier = supplier;
        boundSeams.add(StreamSeam.PLACEMENT_ROLE_SUPPLIER);
    }

    /// Set the reshuffle-slot limit (`[streaming] reshuffle_concurrency`). Set ONCE at wiring, before any
    /// materialization: it replaces the permit pool wholesale, so calling it with slots in flight would
    /// desynchronise permits from [MaterializationScheduler#inFlightMaterializations]. A value below 1 is ignored — a zero
    /// limit would stall every REPLICA materialization permanently, and silently accepting it here would
    /// reproduce the starvation this bound is meant to pace. `ConfigValidator` rejects it up front so the
    /// operator sees the error rather than this defensive floor.
    @Contract
    public void reshuffleConcurrency(int limit) {
        if (limit < 1) {
            log.warn("Ignoring reshuffle_concurrency={} — must be >= 1; keeping {}", limit, reshuffleConcurrency);

            return;
        }

        this.reshuffleConcurrency = limit;
        this.reshuffleSlots = new Semaphore(limit);
        boundSeams.add(StreamSeam.RESHUFFLE_CONCURRENCY);
    }

    /// Late-bind the cluster-size source for the aggregate partition guard (#265 increment 4). `AetherNode`    /// wires this to the topology observer's live count (the SAME source [ReplicaSetController] uses for HRW
    /// placement). Until then — and in Forge/unit/legacy managers — the default `() -> 0` reports "cluster
    /// size unknown" and the aggregate guard is skipped (only the per-stream ceiling applies). Set once at
    /// wiring; read on the create-admission and snapshot paths.
    @Contract
    public void clusterSizeSupplier(IntSupplier supplier) {
        this.clusterSizeSupplier = supplier;
        boundSeams.add(StreamSeam.CLUSTER_SIZE_SUPPLIER);
    }

    /// Late-bind the replica catch-up source (#265 increment 5). `AetherNode` wires this to the
    /// [org.pragmatica.aether.stream.replication.ReplicaRegistry] (self-excluded caught-up count + self
    /// caught-up flag). Until then — and in Forge/unit/legacy managers — the default reports everyone caught
    /// up. Set once at wiring; read on the reconcile tick.
    @Contract
    public void replicaCatchupSource(ReplicaCatchupSource source) {
        this.catchupSource = source;
        boundSeams.add(StreamSeam.CATCHUP_SOURCE);
    }

    /// Late-bind the committed-ownership release guard (#265 increment 5). `AetherNode` wires this to the
    /// committed `StreamPartitionOwnershipValue` (safe to release iff the committed owner is not self). Until
    /// then — and in Forge/unit/legacy managers — the default never blocks. Set once at wiring; read on the
    /// reconcile tick.
    @Contract
    public void ownerReleaseGuard(OwnerReleaseGuard guard) {
        this.ownerReleaseGuard = guard;
        boundSeams.add(StreamSeam.OWNER_RELEASE_GUARD);
    }

    /// Late-bind the committed-ownership write admission (#1230). `AetherNode` wires this to the committed
    /// `StreamPartitionOwnershipValue` (refuse iff it names a node other than self). Until then — and in
    /// Forge/unit/legacy managers — the default admits every append. Set once at wiring; read on every
    /// owner-path append.
    @Contract
    public void ownerWriteAdmission(OwnerWriteAdmission admission) {
        this.ownerWriteAdmission = admission;
        boundSeams.add(StreamSeam.OWNER_WRITE_ADMISSION);
    }

    /// Late-bind the owner promotion gate (#1555). Set once at wiring.
    @Contract
    public void ownerServeGate(OwnerServeGate gate) {
        this.ownerServeGate = gate;
        boundSeams.add(StreamSeam.OWNER_SERVE_GATE);
    }

    /// Late-bind the owner of this node's per-stream durable refs (#1278 review): a destroyed stream drops its sealed
    /// segment refs and reclaimed-through floors through it, and a stream about to materialize finishes a destroy of
    /// its name that a crash interrupted. Default: [StreamFootprint#NONE] (no storage of its own).
    @Contract
    public void streamFootprint(StreamFootprint footprint) {
        this.streamFootprint = footprint;
        boundSeams.add(StreamSeam.STREAM_FOOTPRINT);
    }

    /// Late-bind the owner promotion block source (#1555). Set once at wiring.
    @Contract
    public void ownerBlockSource(OwnerBlockSource source) {
        this.ownerBlockSource = source;
        boundSeams.add(StreamSeam.OWNER_BLOCK_SOURCE);
    }

    /// Why this node's owner promotion of `(streamName, partition)` waits for an operator (#1555), if it does.
    public Option<OwnerActivation.ActivationBlock> ownerActivationBlock(String streamName, int partition) {
        return ownerBlockSource.blockOf(streamName, partition);
    }

    /// Whether this node may currently serve `(streamName, partition)` as its owner (#1555): the reported
    /// `servedByOwner` is true only when placement names self AND this holds.
    public boolean mayServeAsOwner(String streamName, int partition) {
        return admitAsOwner(streamName, partition).isSuccess();
    }

    /// The owner promotion gate (#1555) at every owner-admission site ([#mayServeAsOwner], owner-role reads, owner writes),
    /// and one trigger of the acked-marker restore (PR-2f, know `6665558916` S1): only after the gate admits, which in
    /// production means [OwnerActivation#admit] found this node activated -- consensus active, a committed record naming self
    /// read after a barrier round, the lineage commit landed. Since #3307 the activation itself restores the marker
    /// ([#onOwnerActivated]); this trigger remains for an unwired gate. A ring rebuild never raises from the marker.
    private Result<Option<Epoch>> admitAsOwner(String streamName, int partition) {
        return ownerServeGate.admit(streamName, partition)
                             .onSuccess(_ -> restoreAckedMarker(streamName, partition));
    }

    /// Default owner promotion gate (#1555): Forge/unit/legacy managers act as owner without promotion. C-4110-1.am3 (#4110): the
    /// unwired gate admits with ONE epoch-source read as its snapshot, so an append under it stamps that read and no other.
    private Result<Option<Epoch>> admitUnwired(String streamName, int partition) {
        return Result.success(some(ownerEpochSource.currentOwnerEpoch(streamName, partition)));
    }

    /// #3307: the owner's activation of `(streamName, partition)` completed ([OwnerActivation#recordActivation]). The acked
    /// marker is restored here, so `visible` reaches it without waiting for a read, write or snapshot to reach the owner: a
    /// replica that reads its own ring never sends one. `AetherNode` binds it to [OwnerActivation#activationListener].
    @Contract
    public void onOwnerActivated(String streamName, int partition) {
        restoreAckedMarker(streamName, partition);
    }

    /// PR-2f (I-05): restore the owner's acked marker once per ring incarnation, when the owner path holds for the committed
    /// record naming this node: at activation ([#onOwnerActivated], #3307), at a lease-regained edge ([#onLeaseRegained]),
    /// and at an owner admission ([#admitAsOwner]). The admission call is the only trigger of a manager with an unwired gate
    /// ([#admitUnwired], no activation event); with the gate wired the activation takes the marker first and an admission
    /// finds nothing. While the role is not OWNER, or no record is committed, or the record names another node, or the owner
    /// path does not hold ([#ownerRoleHolds]: a lapsed lease, no activation), the marker stays pending and is not read; once
    /// those hold it is read and judged ([#settleMarker]). After it is taken the check is one volatile read per trigger.
    @Contract
    private void restoreAckedMarker(String streamName, int partition) {
        walFor(streamName, partition).filter(AppendLog::hasAckedRestore)
              .filter(_ -> ownsTheCommittedRecord(streamName, partition))
              .filter(_ -> ownerRoleHolds(streamName,
                                          partition,
                                          confirmationFactorFor(streamName)))
              .onPresent(wal -> restoreTrustedMarker(streamName, partition, wal));
    }

    private boolean ownsTheCommittedRecord(String streamName, int partition) {
        return placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER
               && ownershipRecords.committed(streamName, partition)
                                  .isPresent()
               && ownerWriteAdmission.remoteCommittedOwner(streamName, partition)
                                     .isEmpty();
    }

    /// While the restore is pending, [AppendLog#ackedMarker] is the marker [AppendLog#takeAckedRestore] would return, so it is
    /// read here without taking it.
    @Contract
    private void restoreTrustedMarker(String streamName, int partition, AppendLog wal) {
        wal.ackedMarker().onPresent(marker -> settleMarker(streamName, partition, wal, marker));
    }

    /// #3307: the marker is taken only by a verdict that is final -- not trusted, or trusted and the raise HAPPENED
    /// ([#raiseToMarker] reports the same [#ownerRoleHolds] read that drove the advance). A raise refused because the lease
    /// lapsed after the caller's check, or because the ring did not resolve, leaves the marker pending, and the next trigger
    /// ([#onLeaseRegained], an activation, an admission) retries it. Concurrent triggers may both raise (`advanceVisible` is
    /// monotonic); one take wins, so the verdict is logged once per ring incarnation.
    @Contract
    private void settleMarker(String streamName, int partition, AppendLog wal, AppendLog.AckedMark marker) {
        var trusted = trustedMarker(streamName, partition, wal, marker);

        if (!trusted || raiseToMarker(streamName, partition, marker)) {
            wal.takeAckedRestore().onPresent(_ -> logMarkerVerdict(streamName, partition, marker, trusted));
        }
    }

    /// The marker is taken once per ring incarnation, so its verdict is logged once: an operator reading a restart that
    /// still waits for replica re-acks can tell a distrusted marker from a missing one.
    @Contract
    private static void logMarkerVerdict(String streamName,
                                         int partition,
                                         AppendLog.AckedMark marker,
                                         boolean trusted) {
        log.info("Stream {} partition {}: acked marker at offset {} (epoch {}) {}",
                 streamName,
                 partition,
                 marker.offset(),
                 marker.epoch().map(AppendLog.EpochKey::token).or("none"),
                 trusted
                 ? "trusted on the owner path: visible raised to it"
                 : "not trusted on the owner path: visible waits for replica re-acks");
    }

    /// The trust predicate (I-05): the log's epoch history attributes the marker's offset to the marker's epoch, and the
    /// committed record's epoch starts keep that prefix in the live lineage -- no committed epoch after the marker's began
    /// at or below its offset ([EpochValidation#admit], the question a consumer cursor at `offset + 1` is asked). A marker
    /// with no epoch, or one the history no longer attributes (a cut, a rewritten history), is not trusted.
    private boolean trustedMarker(String streamName, int partition, AppendLog wal, AppendLog.AckedMark marker) {
        return marker.epoch()
                     .filter(key -> attributes(wal, marker, key))
                     .filter(key -> inLiveLineage(streamName,
                                                  partition,
                                                  key,
                                                  marker.offset()))
                     .isPresent();
    }

    private static boolean attributes(AppendLog wal, AppendLog.AckedMark marker, AppendLog.EpochKey key) {
        return wal.attributedEpoch(marker.offset())
                  .equals(some(key));
    }

    private boolean inLiveLineage(String streamName, int partition, AppendLog.EpochKey key, long offset) {
        return ownershipRecords.committed(streamName, partition)
                               .filter(record -> admitsTheMarkedPrefix(streamName, partition, record, key, offset))
                               .isPresent();
    }

    private static boolean admitsTheMarkedPrefix(String streamName,
                                                 int partition,
                                                 StreamPartitionOwnershipValue record,
                                                 AppendLog.EpochKey key,
                                                 long offset) {
        return ProvenanceEntry.rankOf(key)
                              .flatMap(epoch -> EpochValidation.admit(streamName, partition, record, epoch, offset + 1))
                              .isSuccess();
    }

    /// Bounded by durable as every raise of visible is. The open-time clamp already bounds the marker by the recovered head,
    /// which a replayed ring holds durably, so the bound is a guard here rather than a cut. True only when the raise happened:
    /// the ring resolved and [#ownerAdvance] applied the owner bound. Design-out (#3307): a ring that does not resolve is
    /// absorbed as `false`, which keeps the marker pending for the next trigger rather than dropping it.
    private boolean raiseToMarker(String streamName, int partition, AppendLog.AckedMark marker) {
        return resolvePartitionBuffer(streamName, partition).map(ring -> ownerAdvance(streamName,
                                                                                      partition,
                                                                                      confirmationFactorFor(streamName),
                                                                                      ring,
                                                                                      Math.min(ring.durableOffset(),
                                                                                               marker.offset())))
                                     .or(false);
    }

    /// A client-facing local read (#1555). On the placement OWNER it passes the owner promotion gate first, so a
    /// node that has not refreshed its ownership view and caught up never answers as owner from a stale or
    /// short ring; a replica reads its ring as before.
    public Result<List<OffHeapRingBuffer.RawEvent>> readServing(String streamName,
                                                                int partition,
                                                                long fromOffset,
                                                                int maxEvents) {
        return ownerRoleGate(streamName, partition).flatMap(_ -> readLocal(streamName, partition, fromOffset, maxEvents))
                            .flatMap(events -> servedIfVerified(streamName, partition, fromOffset, events));
    }

    /// Replace the committed-epoch source after construction (a test seam; production passes it to the factory).
    @Contract
    public void ownerEpochSource(StreamOwnerEpochSource source) {
        this.ownerEpochSource = source;
        boundSeams.add(StreamSeam.OWNER_EPOCH_SOURCE);
    }

    /// Replace where committed epochs began after construction ([CommittedEpochStarts]; a test seam, production passes it to the
    /// factory).
    @Contract
    public void epochStarts(CommittedEpochStarts source) {
        this.committedEpochStarts = source;
        boundSeams.add(StreamSeam.EPOCH_STARTS);
    }

    /// B5 (#1730 phase 2): a copy that is not the owner serves what it holds at and above the start of the committed epoch only
    /// once it has been compared with that epoch's owner. A demoted owner still holding its old tail, or a replica whose epoch
    /// advanced while it was away, would otherwise answer a consumer correctly diverged to the new epoch's start with the OLD
    /// records at those offsets, labelled with the new epoch. Below the start nothing is held back.
    private Result<List<OffHeapRingBuffer.RawEvent>> servedIfVerified(String streamName,
                                                                      int partition,
                                                                      long fromOffset,
                                                                      List<OffHeapRingBuffer.RawEvent> events) {
        return unverifiedFrom(streamName, partition).fold(() -> success(events),
                                                          start -> fromOffset >= start
                                                                   ? new StreamError.ReplicaNotVerified(streamName,
                                                                                                        partition,
                                                                                                        start).<List<OffHeapRingBuffer.RawEvent>> result()
                                                                   : success(events.stream()
                                                                                   .filter(event -> event.offset() < start)
                                                                                   .toList()));
    }

    /// The offset from which this node must neither serve nor acknowledge, or none when it may: it is not the owner, there is a
    /// committed epoch, and this copy holds records of an epoch its own history records at or above the lowest start of a
    /// committed epoch after it, that it has not compared with that epoch's owner (I-24, #1971; [#doubtStart]). Below that
    /// offset every record is of a lineage no later epoch re-assigned, so nothing there is held back. The placement owner is never doubted here;
    /// the ack gate is ([#replicaVerified]).
    public Option<Long> unverifiedFrom(String streamName, int partition) {
        return placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER
               ? none()
               : doubtedFrom(streamName, partition);
    }

    /// The offset from which this copy has not been compared with the committed owner of the current epoch, whatever its
    /// placement role, or none when there is no committed epoch or the copy is trusted for it ([#unverifiedFrom]).
    private Option<Long> doubtedFrom(String streamName, int partition) {
        var epoch = ownerEpochSource.currentOwnerEpoch(streamName, partition);

        if (epoch.equals(Epoch.ZERO)) {
            return none();
        }

        var trust = standing(streamName).epochTrust()
                            .compute(partition,
                                     (_, known) -> judged(streamName,
                                                          partition,
                                                          epoch,
                                                          Option.option(known)));

        return trust.verified()
               ? none()
               : some(doubtStart(streamName, partition, trust.epoch(), trust.lineage()));
    }

    /// A verification for `epoch` is kept for that epoch, and a verdict on a LATER epoch is kept whatever it says: a judge that
    /// read an older current epoch never replaces it, as [#markVerifiedForEpoch] never does. Anything else is judged again,
    /// from the lineage an earlier verification names, else from every epoch the copy's own history records
    /// ([#recordedDoubtStart]). A doubt is re-judged at every call, so it lifts once the start it waits for is committed (a
    /// failover's new owner commits its start after the leader committed its epoch) or a cut lowered the head below it; a
    /// head at or above the start stays doubted until a backfill compare verifies it ([#markVerifiedForEpoch]).
    private EpochTrust judged(String streamName, int partition, Epoch epoch, Option<EpochTrust> known) {
        return known.filter(trust -> trust.epoch()
                                          .isStrictlyAfter(epoch) || trust.verified() && trust.epoch()
                                                                                              .equals(epoch))
                    .or(() -> judgedFrom(streamName,
                                         partition,
                                         epoch,
                                         known.flatMap(EpochTrust::lineage)));
    }

    /// A copy whose head is below the doubt start holds nothing a later epoch re-assigned: it follows `epoch`'s lineage now.
    private EpochTrust judgedFrom(String streamName, int partition, Epoch epoch, Option<Epoch> lineage) {
        var head = resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::headOffset).or(-1L);

        return head < doubtStart(streamName, partition, epoch, lineage)
               ? EpochTrust.verifiedFor(epoch)
               : new EpochTrust(epoch, false, lineage);
    }

    /// I-24 (#1971): where this copy is doubted from, never the start of the current epoch: a copy away across two epoch changes
    /// holds the old lineage up to its head, and the current epoch's start can lie above records the epoch between them
    /// replaced. A copy a compare verified for `lineage` holds that lineage up to its head: it is doubted from the lowest
    /// committed start after it ([EpochValidation#reassignedFrom], the rule a consumer of that epoch resumes by), nowhere
    /// ([Long#MAX_VALUE]) when `lineage` IS the current epoch, and from 0 when no start after it is committed. Any other copy
    /// is judged by its own history ([#recordedDoubtStart]).
    private long doubtStart(String streamName, int partition, Epoch epoch, Option<Epoch> lineage) {
        return lineage.map(verified -> verifiedDoubtStart(streamName, partition, epoch, verified))
                      .or(() -> recordedDoubtStart(streamName, partition, epoch));
    }

    private long verifiedDoubtStart(String streamName, int partition, Epoch epoch, Epoch verified) {
        return verified.equals(epoch)
               ? Long.MAX_VALUE
               : EpochValidation.reassignedFrom(committedEpochStarts.startsOf(streamName, partition),
                                                verified)
                                .or(0L);
    }

    /// I-24 (#1971, v2858a A1): a copy no compare verified is judged by EVERY epoch its own history records, never by the newest
    /// one alone: a copy that holds an old epoch's records which a later epoch re-assigned, and then appended a record of the
    /// current epoch contiguously (it missed the batch that re-assigned them), records the current epoch last, yet the records
    /// below are still of the replaced lineage. Each recorded range `(e_k, [s_k, end_k))` that holds records is doubted from
    /// `max(s_k, reassignedFrom(starts, e_k))` when that lies inside it; a range of the current epoch is doubted nowhere; a
    /// range with no committed start after its epoch is doubted from 0. The copy is doubted from the lowest of these. An empty
    /// history (a copy without a log, or a log that records none) is one range of an epoch older than every kept start, from 0.
    /// A synthetic entry is judged by its rank, the last real epoch before it, as the log orders it. Recovery: design-out -- a
    /// history this codec did not write is not guessed at: the copy is doubted from 0.
    private long recordedDoubtStart(String streamName, int partition, Epoch epoch) {
        var head = resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::headOffset).or(-1L);
        var starts = committedEpochStarts.startsOf(streamName, partition);

        return epochHistory(streamName, partition).map(StreamPartitionManager::recordedRanges)
                           .map(ranges -> lowestDoubt(ranges, head, epoch, starts))
                           .or(0L);
    }

    /// One range of a copy's own history: records from `from` on were recorded under `epoch` ([#recordedDoubtStart]).
    record RecordedRange(Epoch epoch, long from) {}

    private static List<RecordedRange> recordedRanges(List<ProvenanceEntry> history) {
        return history.isEmpty()
               ? List.of(new RecordedRange(Epoch.ZERO, 0L))
               : history.stream()
                        .map(entry -> new RecordedRange(entry.rank(),
                                                        entry.startOffset()))
                        .toList();
    }

    private static long lowestDoubt(List<RecordedRange> ranges, long head, Epoch epoch, List<EpochStart> starts) {
        return IntStream.range(0,
                               ranges.size())
                        .mapToLong(i -> rangeDoubt(ranges.get(i),
                                                   rangeEnd(ranges, i, head),
                                                   epoch,
                                                   starts))
                        .min()
                        .orElse(Long.MAX_VALUE);
    }

    /// The offset past the last record of range `i`: the next range's start, or the head + 1, whichever is lower.
    private static long rangeEnd(List<RecordedRange> ranges, int i, long head) {
        return i == ranges.size() - 1
               ? head + 1
               : Math.min(ranges.get(i + 1).from(),
                          head + 1);
    }

    /// The `max(from, reassigned)` clamp is observably redundant (v2858c m17), for a non-stale judge: when `reassigned < from`, the
    /// earlier range holding `reassigned` already doubts at or below it (its later-epoch set is a superset, so its `reassigned`
    /// is lower), provided the first entry starts at or below the lowest held record.
    private static long rangeDoubt(RecordedRange range, long end, Epoch epoch, List<EpochStart> starts) {
        return range.from() >= end || range.epoch()
                                           .equals(epoch)
               ? Long.MAX_VALUE
               : insideRange(EpochValidation.reassignedFrom(starts,
                                                            range.epoch())
                                            .map(reassigned -> Math.max(range.from(),
                                                                        reassigned))
                                            .or(0L),
                             end);
    }

    private static long insideRange(long doubt, long end) {
        return doubt < end
               ? doubt
               : Long.MAX_VALUE;
    }

    /// Whether this node may acknowledge to the owner what it holds. #2753: only a verification for the
    /// committed epoch opens it, never the placement role. That role comes from HRW placement, not from the committed record,
    /// so a node placed OWNER while the committed owner still sends at the current epoch is a follower whose copy may hold an
    /// older lineage. Its backfill compares it with the committed owner (`PartitionBackfill` sources from that owner), which
    /// verifies it.
    public boolean replicaVerified(String streamName, int partition) {
        return doubtedFrom(streamName, partition).isEmpty();
    }

    /// A backfill compared this copy with the committed owner of `epoch` (captured BEFORE the compare, so an epoch that advanced
    /// meanwhile is not verified by a compare against the earlier one).
    /// #2599: then tells [#onEpochVerified]'s listener, so an ack a batch deferred while the copy was unverified is sent now.
    @Contract
    public void markVerifiedForEpoch(String streamName, int partition, Epoch epoch) {
        standing(streamName).epochTrust()
                .compute(partition,
                         (_, known) -> known != null && known.epoch()
                                                             .isStrictlyAfter(epoch)
                                       ? known
                                       : EpochTrust.verifiedFor(epoch));
        epochVerified.verified(streamName, partition);
    }

    /// What [#markVerifiedForEpoch] tells once it has recorded a compare (#2599). Production wires
    /// `ReplicationReceiveHandler::releaseDeferredAck`; the default does nothing.
    @FunctionalInterface
    public interface EpochVerifiedListener {
        @Contract
        void verified(String streamName, int partition);
    }

    private volatile EpochVerifiedListener epochVerified = (_, _) -> {};

    /// Late-bind the [EpochVerifiedListener]. Set once at wiring.
    @Contract
    public void onEpochVerified(EpochVerifiedListener listener) {
        this.epochVerified = listener;
    }

    /// What a validated consumer read returns: the events and the owner epoch they were served under (#1730 phase 2 /
    /// #1873), which the consumer adopts.
    /// `position` (#2201 C-16) says where the read was served from: [Position#TIER] when it began below the ring tail and
    /// the sealed tier served it, [Position#RING] when the ring did, and [Position#UNKNOWN] when the serving ring's tail was
    /// not known (#2223: a closing ring answers `-1`, which no offset is below). It is the signal a consumer's
    /// `stream-consumer-behind-ring` episode opens and closes on: a tier read opens it, a ring read closes it, an unknown one
    /// does neither.
    public record EpochRead(List<OffHeapRingBuffer.RawEvent> events, Epoch ownerEpoch, Position position) {
        public enum Position {
            RING,
            TIER,
            UNKNOWN
        }

        public EpochRead(List<OffHeapRingBuffer.RawEvent> events, Epoch ownerEpoch) {
            this(events, ownerEpoch, Position.RING);
        }

        public static EpochRead epochRead(List<OffHeapRingBuffer.RawEvent> events, Epoch ownerEpoch, boolean fromTier) {
            return new EpochRead(events,
                                 ownerEpoch,
                                 fromTier
                                 ? Position.TIER
                                 : Position.RING);
        }

        public static EpochRead epochRead(List<OffHeapRingBuffer.RawEvent> events,
                                          Epoch ownerEpoch,
                                          Position position) {
            return new EpochRead(events, ownerEpoch, position);
        }

        public boolean fromTier() {
            return position == Position.TIER;
        }
    }

    /// [#readServing(String, int, long, int)] for a CONSUMER that last read under `consumerEpoch` (#1730 phase 2 / #1873,
    /// KIP-320): after the owner gate, the cursor is checked against the committed epoch starts, and a cursor that belongs
    /// to a replaced lineage is refused with the typed [StreamError.EpochDiverged] naming where the new lineage began,
    /// instead of reading on from offsets the consumer's lineage no longer owns. Partitions with no committed ownership
    /// record (legacy, unit, a first owner before the leader minted one) are served unvalidated, as before.
    /// A copy that is not the owner and has not been compared with its owner (B5, [#servedIfVerified]) holds back what it
    /// has at and above the committed epoch's start on this path as on the unvalidated one: the epoch check says where a
    /// lineage began, not that this copy holds the lineage that followed.
    public Result<EpochRead> readServing(String streamName,
                                         int partition,
                                         long fromOffset,
                                         int maxEvents,
                                         Epoch consumerEpoch) {
        return ownerRoleGate(streamName, partition).flatMap(_ -> admitted(streamName,
                                                                          partition,
                                                                          fromOffset,
                                                                          consumerEpoch))
                            .flatMap(epoch -> readLocal(streamName, partition, fromOffset, maxEvents).flatMap(events -> servedIfVerified(streamName,
                                                                                                                                         partition,
                                                                                                                                         fromOffset,
                                                                                                                                         events))
                                                       .map(events -> new EpochRead(events, epoch))
                                                       .mapError(cause -> answeredUnder(cause, epoch)));
    }

    /// [#readServing(String, int, long, int, Epoch)] that falls back to the sealed tier below the ring tail (#2201 C-16, I-09):
    /// the owner gate and the epoch admission run first, exactly as there, so a cursor of a replaced lineage is refused with
    /// [StreamError.EpochDiverged] before the tier is asked; a ring answer of `CursorExpired` is then served by
    /// [SealedTierFallback] under the epoch already admitted, and the answer says it came from the tier. The tier's events
    /// are held back from an unverified copy the way the ring's are ([#servedIfVerified]). The consumer read of
    /// `StreamReadRouter.readValidated` and the owner's forwarded consumer read both come here.
    public Promise<EpochRead> readServingTiered(String streamName,
                                                int partition,
                                                long fromOffset,
                                                int maxEvents,
                                                Epoch consumerEpoch) {
        return ownerRoleGate(streamName, partition).flatMap(_ -> admitted(streamName,
                                                                          partition,
                                                                          fromOffset,
                                                                          consumerEpoch))
                            .async()
                            .flatMap(epoch -> readAdmitted(streamName, partition, fromOffset, maxEvents, epoch));
    }

    private Promise<EpochRead> readAdmitted(String streamName,
                                            int partition,
                                            long fromOffset,
                                            int maxEvents,
                                            Epoch epoch) {
        return readLocal(streamName, partition, fromOffset, maxEvents).flatMap(events -> servedIfVerified(streamName,
                                                                                                          partition,
                                                                                                          fromOffset,
                                                                                                          events))
                        .map(events -> new EpochRead(events, epoch))
                        .fold(cause -> belowTheRing(cause, streamName, partition, fromOffset, maxEvents, epoch),
                              Promise::success)
                        .mapError(cause -> answeredUnder(cause, epoch));
    }

    /// The ONE site that attaches the admitted owner epoch to an expiry (r2b): every `CursorExpired` a consumer read can raise
    /// (the ring's below-tail answer, its removal ledger, the WAL's sealed prefix, the sealed tier's) is produced below
    /// this call, which runs after admission produced `epoch`, so the consumer's new position and its lineage arrive in
    /// the one answer, as a delivered read's do. Any other failure passes unchanged.
    private static Cause answeredUnder(Cause cause, Epoch epoch) {
        return cause instanceof StreamError.CursorExpired expired
               ? expired.withOwnerEpoch(epoch)
               : cause;
    }

    private Promise<EpochRead> belowTheRing(Cause cause,
                                            String streamName,
                                            int partition,
                                            long fromOffset,
                                            int maxEvents,
                                            Epoch epoch) {
        return cause instanceof StreamError.CursorExpired
               ? SealedTierFallback.sealedTierFallback(this, tieredReader)
                                   .read(streamName, partition, fromOffset, maxEvents)
                                   .flatMap(events -> servedIfVerified(streamName, partition, fromOffset, events).async())
                                   .map(events -> EpochRead.epochRead(events, epoch, true))
               : cause.promise();
    }

    /// Late-bind the sealed tier a validated consumer read falls back to (#2201 C-16): `AetherNode` wires the node's tiered
    /// reader. Until then such a read below the ring tail answers `CursorExpired` at the ring tail. Set once at wiring.
    @Contract
    public void tieredReader(TieredStreamReader reader) {
        this.tieredReader = Option.some(reader);
        boundSeams.add(StreamSeam.TIERED_READER);
    }

    /// Whether [#tieredReader(TieredStreamReader)] was bound: a node-level wiring check (#2201 C-16, NT-04), since an unbound
    /// seam leaves every consumer behind the ring to be moved to the ring tail.
    public boolean tieredReaderBound() {
        return tieredReader.isPresent();
    }

    private Result<Epoch> admitted(String streamName, int partition, long fromOffset, Epoch consumerEpoch) {
        return ownershipRecords.committed(streamName, partition)
                               .fold(() -> Result.success(Epoch.ZERO),
                                     record -> EpochValidation.admit(streamName,
                                                                     partition,
                                                                     record,
                                                                     consumerEpoch,
                                                                     fromOffset));
    }

    /// Late-bind the committed ownership records (#1730 phase 2 / #1873): `AetherNode` wires the node's applied KV state.
    /// Until then a validated read finds no record and is served unvalidated. Set once at wiring.
    @Contract
    public void ownershipRecords(OwnerActivation.OwnershipRecordSource source) {
        this.ownershipRecords = source;
        boundSeams.add(StreamSeam.OWNERSHIP_RECORDS);
    }

    /// #2981 step 2: late-bind this node's lease (`AetherNode` wires the node's [NodeLease]). Set once at wiring.
    @Contract
    public void ownerLease(OwnerLease lease) {
        this.ownerLease = lease;
        boundSeams.add(StreamSeam.OWNER_LEASE);
    }

    /// The ownership-record seam as bound, for the boot check of `StreamAssembly` (compared BY IDENTITY to
    /// [OwnerActivation.OwnershipRecordSource#UNWIRED]).
    public OwnerActivation.OwnershipRecordSource ownershipRecordSeam() {
        return ownershipRecords;
    }

    /// The lease seam as bound, for the boot check of `StreamAssembly` (compared BY IDENTITY to [OwnerLease#UNWIRED] and
    /// [OwnerLease#TEST_VALID]).
    public OwnerLease ownerLeaseSeam() {
        return ownerLease;
    }

    /// #2981 step 2: late-bind the side-effect-free activation view the owner visibility check reads ([#ownerAdvance]).
    /// Set once at wiring.
    @Contract
    public void ownerActivated(OwnerActivatedView view) {
        this.ownerActivated = view;
    }

    /// #2590 P1: bind the listener told each partition's committed position and suffix truncations. Not a safety seam:
    /// until something builds an index over a partition's records there is nobody to tell.
    @Contract
    public void partitionLogEvents(PartitionLogEvents events) {
        this.partitionLogEvents = events;
    }

    /// #2590 P1 (R4.1): the change counter of the committed in-sync set in the partition's ownership record, `0` for a
    /// record minted before #1730 and for a partition with no record committed.
    public long committedIsrVersion(String streamName, int partition) {
        return ownershipRecords.committed(streamName, partition)
                               .map(StreamPartitionOwnershipValue::isrVersion)
                               .or(0L);
    }

    /// The committed ownership epoch the epoch source answers for `(streamName, partition)` now. An owner append does not stamp
    /// this read: it stamps the epoch its owner gate admitted under (C-4110-1, #4110).
    public Epoch currentOwnerEpoch(String streamName, int partition) {
        return ownerEpochSource.currentOwnerEpoch(streamName, partition);
    }

    private Result<Unit> ownerRoleGate(String streamName, int partition) {
        return placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER
               ? admitAsOwner(streamName, partition).mapToUnit()
               : Result.unitResult();
    }

    /// Late-bind the committed-config source for the owner-side forwarded-publish race recovery
    /// (write-forward race fix). `AetherNode` wires this to the node's committed KV state so a forwarded
    /// publish that races ahead of this owner's `onStreamConfigPut` can lazily materialize from the
    /// committed `StreamConfigKey` (preserving RF). Until then — and in Forge/unit/legacy managers — the
    /// default reports "not visible" so the recovery yields the retryable `StreamConfigNotYetVisible`. Set
    /// once at wiring; read only on the {@link #publishForwarded} recovery path.
    @Contract
    public void committedConfigSource(CommittedConfigSource source) {
        this.committedConfigSource = source;
        boundSeams.add(StreamSeam.COMMITTED_CONFIG_SOURCE);
    }

    /// Late-bind the durable partition flag (#1596). `AetherNode` wires the KV-backed one. Until then -- and in
    /// Forge/unit/legacy managers -- a provenance failure is fenced locally (quarantine, refused appends) and
    /// logged at ERROR, but not recorded as cluster state. Set once at wiring.
    @Contract
    public void partitionFlags(PartitionFlags flags) {
        this.partitionFlags = some(flags);
        boundSeams.add(StreamSeam.PARTITION_FLAGS);
    }

    /// Late-bind the operator-warning sink (#1730 phase 2). `AetherNode` wires the cluster one; unit and Forge managers
    /// keep the log-only default. Set once at wiring.
    @Contract
    public void operatorWarnings(OperatorWarningSink sink) {
        this.operatorWarnings = sink;
        boundSeams.add(StreamSeam.OPERATOR_WARNINGS);
        bindAndTakeDeferredReports().forEach(Runnable::run);
    }

    /// #2952: a report can now be deferred from the life-reports drain while the sink is being bound; under the lock it is either
    /// deferred before the bind (and taken here) or sees the bind (and runs at once), never lost between the two.
    private List<Runnable> bindAndTakeDeferredReports() {
        synchronized (entries.deferredReports()) {
            operatorWarningsBound = true;
            var deferred = List.copyOf(entries.deferredReports());

            entries.deferredReports().clear();

            return deferred;
        }
    }

    /// Atomically reserve `bytes` against the shared pool. Returns true iff the reservation fit under
    /// `maxTotalBytes`: the whole budget, which is what a floor is admitted against. See spec §4.3.
    private boolean tryReserve(long bytes) {
        return tryReserveWithin(bytes, maxTotalBytes);
    }

    /// The pool level ring growth may not pass (#2201 C-03, spec 4.4 item 5, F-07): the budget less its floor headroom, so a
    /// stream created after the rings have grown still finds a quarter of the budget for its floors. THE QUARTER IS A GUESS
    /// (spec 4.4 item 5): at the 1 GiB clamp it holds 96 floors of a default stream copy (2,662,208 B), at 128 MiB 12; what
    /// would settle it is the floors a steady-state node is asked for after its rings filled.
    private long growthCeilingBytes() {
        return maxTotalBytes - maxTotalBytes / FLOOR_HEADROOM_DIVISOR;
    }

    /// Atomically reserve `bytes` while the pool stays at or below `ceiling`. CAS loop — correct under concurrent create and
    /// concurrent growth (replaces the former read-then-add TOCTOU). See spec §4.3.
    private boolean tryReserveWithin(long bytes, long ceiling) {
        for (;;) {
            var current = totalAllocatedBytes.get();

            if (current + bytes > ceiling) {
                return false;
            }

            if (totalAllocatedBytes.compareAndSet(current, current + bytes)) {
                return true;
            }
        }
    }

    /// Return `bytes` to the shared pool, then move the freed generation, so a frozen ring that sees it moved also sees the
    /// bytes. See spec §4.3, §4.4 item 4.
    @Contract
    private void release(long bytes) {
        totalAllocatedBytes.addAndGet(-bytes);
        budgetFreedGeneration.incrementAndGet();
    }

    /// Explicit STREAM_CREATE (`POST /api/streams`): create (materialize + publish) a stream, AWAITING
    /// the cluster-config consensus commit so the durability contract of an explicit create is preserved.
    /// The publish auto-create path uses {@link #ensureStreamMaterialized(StreamConfig)} instead, which
    /// shares all the materialization code below but fires the commit async. LOCAL materialization and
    /// CLUSTER-CONFIG publish are DECOUPLED so a transient consensus failure never destroys the
    /// already-materialized local partition (Fix #2). The already-materialized branch is split by COMMIT
    /// state so the hot per-publish path (`StreamApiRoutes.ensureStreamExists`, on EVERY publish) does
    /// not thrash consensus:
    ///
    ///   - **Materialized AND config committed** — return `STREAM_ALREADY_EXISTS` immediately, with NO
    ///     consensus round-trip. This is the steady-state path for every publish to an existing stream;
    ///     re-committing the (idempotent) config here floods consensus and — worse — surfaces a
    ///     transient commit failure as a publish failure to the caller, since
    ///     `recoverWhenAlreadyExists` only tolerates `STREAM_ALREADY_EXISTS`.
    ///   - **Materialized but NOT yet committed** — the first publish failed transiently (or this is a
    ///     fresh local ring whose config never committed). Re-attempt the idempotent publish so the
    ///     leader-pinned retry can commit it; success marks the entry committed and reports
    ///     `STREAM_ALREADY_EXISTS` (the retry "stop" signal), a transient failure surfaces for retry.
    ///     No re-materialization and no second byte allocation occur on this path.
    ///   - **Fresh stream** — validate (strong-mode, memory), materialize the local ring + reserve its
    ///     off-heap bytes, then publish the config. On publish failure the local ring is KEPT (NOT
    ///     rolled back): the owner can still serve/publish locally and the leader's reconcile retry can
    ///     re-publish the config. The reserved bytes are likewise kept (a later retry hits the
    ///     already-materialized path above and never re-reserves), so there is no double-allocation.
    ///
    /// Genuine, non-transient failures (`STREAM_MEMORY_EXCEEDED`, `AHSE_REQUIRED_FOR_STRONG`) are
    /// returned before any materialization, so they neither allocate nor publish.
    public Result<Unit> createStream(StreamConfig config) {
        return createStream(config, CommitMode.SYNC);
    }

    /// Publish-path create (Fix #2, option 1 — Hetzner 13-edge-cases Concurrent_deploy). Identical LOCAL
    /// materialization to {@link #createStream(StreamConfig)} — same STRONG/AHSE guard, floor admission,
    /// `StreamEntry.fromConfig` ring build, and put-if-absent race resolution, with every genuine
    /// local-materialization failure (`AHSE_REQUIRED_FOR_STRONG`, `STREAM_MEMORY_EXCEEDED`, native-OOM
    /// `fromConfig`) propagating UNCHANGED — but the cluster-config consensus `Put` is fired ASYNC (no
    /// `.await()`), so a still-catching-up leader's backpressured commit never stalls the publish HTTP
    /// path past its 5s forward timeout. The local ring is materialized and the entry is in `streams`
    /// (so the immediately-following `publishLocal` succeeds) before this returns. The decoupled commit
    /// latches the entry committed on success and is retried by the already-materialized-but-uncommitted
    /// path on the next publish if it fails. ONLY the consensus commit is decoupled — never a local
    /// failure. The committed-and-materialized steady state returns `Result.unitResult()` instantly with
    /// NO consensus round-trip (the same hot path `createStream` short-circuits, but as success rather
    /// than the `STREAM_ALREADY_EXISTS` sentinel the explicit-create contract requires).
    ///
    /// [TerminalOperation] (#2952): this blocks its caller for at most [#PUBLISH_COMMIT_WAIT] while the fired commit
    /// settles ([#materializeForPublish]). Its callers run on threads that may park: the management publish route and
    /// the control log's serial queue (a virtual thread). The forwarded publish, which runs on the transport's event
    /// loop, composes [#materializeForPublish] instead and never waits here.
    @TerminalOperation
    public Result<Unit> ensureStreamMaterialized(StreamConfig config) {
        return materializeForPublish(config).await();
    }

    /// #2952: the publish-path create as a promise. The local materialization runs now, the config `Put` is fired into
    /// the name's commit lane, and the promise resolves once that lane settles or [#PUBLISH_COMMIT_WAIT] elapses
    /// (#1278 ruling F), so nothing parks a thread while the commit is in flight.
    private Promise<Unit> materializeForPublish(StreamConfig config) {
        return createStream(config, CommitMode.ASYNC).fold(Cause::promise, _ -> publishCommitSettled(config.name()));
    }

    /// The bounded wait of [#materializeForPublish]: the name's commit lane settling, at most [#PUBLISH_COMMIT_WAIT]. With
    /// no lane open, no `Put` is in flight and nothing is waited for.
    private Promise<Unit> publishCommitSettled(String streamName) {
        return option(commitLanes.get(streamName)).fold(Promise::unitPromise, StreamPartitionManager::boundedCommitWait);
    }

    /// The timeout fails a DERIVED promise, never the lane itself: the lane settles only when its `Put` resolves, so a
    /// destroy of the name stays queued behind the `Put` however long it takes ([#inLane], #2627).
    ///
    /// Recovery: design-out -- the wait's outcome is not read. The accept gate ([#committedLife]) decides from the life
    /// applied here, so a commit slower than the wait leaves the publish refused retriably, never accepted into an
    /// uncommitted life.
    ///
    /// The continuation hops off whichever thread ended the wait ([Promise#continueOn()]): a timed-out wait ends on the
    /// JVM-wide `promise-timeout-scheduler` pool, an in-time commit on the thread that resolves the lane, and the post-wait
    /// work (ordered section, WAL frame write, transport send) belongs on neither (#2952, #2997). The hop is unconditional:
    /// the returned promise is resolved ONLY by a task on the async executor once the wait settles, so a continuation
    /// attached before that runs on the executor's virtual thread, never on the lane resolver or the timeout scheduler. A
    /// continuation attached after the resolution runs on the attaching thread, as for any promise. A rejected hop (the
    /// executor shut down) fails the returned promise instead of leaving it unresolved.
    static Promise<Unit> boundedCommitWait(Promise<Unit> lane) {
        return boundedWait(lane).continueOn();
    }

    /// Test seam (#2997): `hop` runs the task that resolves the returned promise ([Promise#continueOn(Executor)]);
    /// production uses the async executor. A test executor that finishes the task before `execute` returns forces the
    /// "already resolved when attached" ordering.
    static Promise<Unit> boundedCommitWait(Promise<Unit> lane, Executor hop) {
        return boundedWait(lane).continueOn(hop);
    }

    private static Promise<Unit> boundedWait(Promise<Unit> lane) {
        return lane.map(_ -> unit())
                   .timeout(PUBLISH_COMMIT_WAIT)
                   .recover(_ -> unit());
    }

    /// #1564: create a DECLARED stream that routes by its declared count — a durable topic (and its dead-letter stream)
    /// or a durable entity's log; a `[streams.X]` resource is provisioned through [#createBoundStream] — whose factors its caller resolved from the declaration through
    /// [org.pragmatica.aether.slice.ReplicationDeclaration]. Identical to [#createStream(StreamConfig)], except that
    /// a stream whose committed config differs in a setting fixed for its life ([StreamConfigChange#refusedChange]) is
    /// refused, naming it (the factors as [ReplicationFactorsError.ChangedOnLiveResource], R8, the others as
    /// [StreamError.ImmutableKeyChanged]): a live resource's fixed settings are not changed in place, and keeping the
    /// old ones silently would leave the operator believing the new ones hold. "Committed" is the value this node has
    /// APPLIED from KV ([StreamEntries#appliedConfigs]), else a locally committed entry — so a node that never
    /// materialized the stream, or holds it uncommitted, refuses rather than publishing its own settings over the
    /// committed ones; equal fixed settings
    /// proceed, whatever the other settings. Two nodes declaring different fixed settings for a stream neither has yet
    /// seen committed (#3564): the KV applier takes one and refuses the other, and the refused one is answered with the
    /// same typed cause ([#proposalOutcome]).
    /// The management and system create paths keep [#createStream(StreamConfig)]: they carry no declaration.
    public Result<Unit> createDeclaredStream(StreamConfig config) {
        return committedConfigOf(config.name()).fold(() -> success(unit()),
                                                     committed -> sameSettings(committed, config))
                                .flatMap(_ -> createStream(config, CommitMode.DECLARED));
    }

    /// #3263: the create of the stream a slice's publisher or consumer binding names. As [#createDeclaredStream], except
    /// that a partition count differing from the committed one, with every other fixed setting equal, is not refused:
    /// the binding routes by the committed count and WARNs ([StreamPublisherFactory#routedPartitions]). This holds both
    /// over the applied config and when the create raced it.
    public Result<Unit> createBoundStream(StreamConfig config) {
        return committedConfigOf(config.name()).fold(() -> success(unit()),
                                                     committed -> sameSettings(committed,
                                                                               atCommittedCount(committed, config)))
                                .flatMap(_ -> createStream(config, CommitMode.BOUND));
    }

    private static StreamConfig atCommittedCount(StreamConfig committed, StreamConfig declared) {
        return declared.withPartitions(committed.partitions());
    }

    /// The retention policy of the committed config this node has applied for `streamName`, else of a locally committed
    /// entry (#2201 3.2 item 2, #3334), with the partition count of the LIFE it enforces (#3490): the source sealed-tier
    /// retention reads; the enforcer shares the byte and count bounds over the partitions the stream has, never over the
    /// count of a committed config that was not adopted. The count of the committed config answers only while this node
    /// holds no entry. None while this node has neither, and retention then withholds the stream.
    public Option<EnforcedRetention> committedRetention(String streamName) {
        return committedConfigOf(streamName).map(config -> EnforcedRetention.enforcedRetention(config.retention(),
                                                                                               lifePartitions(streamName,
                                                                                                              config)));
    }

    private int lifePartitions(String streamName, StreamConfig committed) {
        return option(streams.get(streamName)).map(entry -> entry.config()
                                                                 .partitions())
                     .or(committed.partitions());
    }

    /// The partition count of the committed config this node has applied for `streamName`, else of a locally committed
    /// entry (#3263): the one count a publisher routes by. None while this node has neither.
    public Option<Integer> committedPartitions(String streamName) {
        return committedConfigOf(streamName).map(StreamConfig::partitions);
    }

    /// The fixed-settings rule for a create that names a partition count and nothing else (#3564): refused with
    /// [StreamError.ImmutableKeyChanged], naming both counts, when the committed stream holds another one. A stream
    /// with no committed config admits any count.
    public Result<Unit> requireCommittedPartitions(String streamName, int requested) {
        return committedConfigOf(streamName).map(committed -> sameFixedSettings(committed,
                                                                                committed.withPartitions(requested)))
                                .or(Result.unitResult());
    }

    private Option<StreamConfig> committedConfigOf(String streamName) {
        return option(entries.appliedConfigs().get(streamName)).orElse(() -> option(streams.get(streamName)).filter(StreamEntry::isCommitted)
                                                                                   .map(StreamEntry::config));
    }

    private Result<Unit> createStream(StreamConfig config, CommitMode commitMode) {
        return option(streams.get(config.name())).fold(() -> createAbsentStream(config, commitMode),
                                                       existing -> ensureConfigCommitted(config, existing, commitMode));
    }

    /// #1278 (rulings B/C): a name whose committed life this node has applied is ADOPTED — hydrated from the committed
    /// config, never re-proposed. Only a name with no applied life (never created, or destroyed here) gets a fresh
    /// proposal. It carries a newly minted incarnation unless the given config already holds one ([#withIncarnation]).
    private Result<Unit> createAbsentStream(StreamConfig config, CommitMode commitMode) {
        return option(entries.appliedConfigs().get(config.name())).fold(() -> createFreshStream(config, commitMode),
                                                                        committed -> adoptCommittedLife(committed,
                                                                                                        commitMode));
    }

    /// A hydration that built no entry (native OOM, WAL refusal) has already been flagged; the caller may retry.
    /// #3390 F1: a committed config the ring invariant refuses answers that typed refusal ([#hydrateEntry] refuses it the same
    /// way), never the transient `StreamConfigNotYetVisible`, which would have the publish forwarder retry it forever.
    private Result<Unit> adoptCommittedLife(StreamConfig committed, CommitMode commitMode) {
        return checkRetentionCapacity(committed).flatMap(_ -> reconcileAppliedLife(committed.name()))
                                     .flatMap(_ -> commitMode.alreadyCommitted());
    }

    private Result<StreamEntry> reconcileAppliedLife(String streamName) {
        adoptionGate.accept(streamName);

        return option(streams.compute(streamName, (_, existing) -> appliedLifeEntry(streamName, existing))).toResult(new StreamError.StreamConfigNotYetVisible(streamName));
    }

    /// The entry of the life this node has applied, decided INSIDE the compute of the name (#3564): [#onStreamConfigPut] sets
    /// the applied config before its own compute, so the one read here is never older than the one the entry was last
    /// reconciled with, and a superseded config is not adopted over a newer one. No applied life (destroyed meanwhile): the
    /// entry stays as it is, so a destroyed stream is not hydrated again.
    @NullReturn
    private StreamEntry appliedLifeEntry(String streamName, StreamEntry existing) {
        return option(entries.appliedConfigs().get(streamName)).fold(() -> existing,
                                                                     applied -> entryOfAppliedLife(applied, existing));
    }

    /// An entry of the applied life is left alone: committing it, adopting a changed setting and telling the listener belong
    /// to the [#onStreamConfigPut] that applied the config, whose compute has run or runs next.
    @NullReturn
    private StreamEntry entryOfAppliedLife(StreamConfig applied, StreamEntry existing) {
        return option(existing).fold(() -> hydrateEntry(applied),
                                     entry -> entry.config()
                                                   .incarnation() == applied.incarnation()
                                              ? entry
                                              : replaceLosingLife(applied, entry));
    }

    /// Already materialized. A committed config short-circuits with NO consensus: SYNC reports the
    /// `STREAM_ALREADY_EXISTS` sentinel the explicit-create duplicate contract requires, while ASYNC
    /// (publish path) reports plain success so the caller proceeds straight to `publishLocal`. A
    /// not-yet-committed entry re-attempts the idempotent publish so the leader-pinned retry can commit
    /// the config that a prior attempt failed to commit (SYNC awaits; ASYNC fires the retry async).
    private Result<Unit> ensureConfigCommitted(StreamConfig config, StreamEntry existing, CommitMode commitMode) {
        return existing.isCommitted()
               ? commitMode.alreadyCommitted()
               : republishExistingConfig(config, existing, commitMode);
    }

    /// Per-stream growth-admission seam. Reserves against the growth ceiling ([#growthCeilingBytes], not the whole budget a
    /// floor may use) so that a rejected growth segment fires the exhaustion sink tagged `phase=growth` for this stream. The buffer stays
    /// decoupled — it only sees a `LongPredicate`; the manager owns the event semantics. The buffer's
    /// own rate-of-fire is bounded by its growth attempts (once frozen it stops asking), and Wave 3
    /// adds the per-(stream,phase) 60s throttle on the sink side. See spec §4.5c / reconciliation #6.
    private boolean reserveForGrowth(StreamConfig config, long bytes) {
        if (tryReserveWithin(bytes, growthCeilingBytes())) {
            return true;
        }

        exhaustionSink.accept(Exhaustion.growth(config, bytes, availableBytes(), maxTotalBytes));

        return false;
    }

    private Result<Unit> createFreshStream(StreamConfig requested, CommitMode commitMode) {
        var config = ownLife(withIncarnation(requested));

        return validateCommit(config, config).flatMap(_ -> checkPartitionCaps(config))
                             .flatMap(_ -> adoptIfUnclustered(config))
                             .flatMap(_ -> materializeFreshStream(config, commitMode));
    }

    /// THE commit validator (#3390 F1, ruling know e8888553b4): every config that is committed, by any path, passes this one
    /// function, so no commit path can check less than a fresh create. [#publishStreamConfig], the one commit choke point,
    /// runs it on every commit; [#createFreshStream] runs the same function once more BEFORE materialisation, so a refused
    /// config leaves no entry and no floor reservation. `life` is the config of the life the commit belongs to (the entry's
    /// own; on a fresh create, the config itself). Admission against the cluster ([#checkPartitionCaps]) is not here: it
    /// counts this stream's slots against the others', and the re-publish keeps the life's count (#3263), which a fresh
    /// create admitted.
    private static Result<Unit> validateCommit(StreamConfig config, StreamConfig life) {
        return checkReplicationMinimum(config).flatMap(_ -> checkStorageKnown(config))
                                      .flatMap(_ -> checkRetentionCapacity(config))
                                      .flatMap(_ -> checkLifeImmutables(config, life));
    }

    /// Ruling know e8888553b4 (2): within a life `max_event_size` is immutable, and so are the other keys [#adopts] holds
    /// immutable. A commit of the life's own config with one of them changed is refused, naming the key: the life's rings and
    /// WALs were built under the old value. A new life (a destroy, then a create) is a fresh entry and may change any of them.
    private static Result<Unit> checkLifeImmutables(StreamConfig config, StreamConfig life) {
        return immutableChange(config, life).fold(() -> success(unit()), StreamError.ImmutableKeyChanged::result);
    }

    /// #1278 (ruling B): through a cluster a fresh create is only a PROPOSAL, so it adopts nothing — the footprint
    /// moves to a life when that life's committed config applies ([#commitOwnLife], [#hydrateEntry]). Without a
    /// cluster the create IS the commit.
    private Result<Unit> adoptIfUnclustered(StreamConfig config) {
        return clusterNode.isEmpty()
               ? adoptIncarnation(config)
               : success(unit());
    }

    /// #1564 engine backstop (R5): whichever path minted the config, its factors satisfy `1 <= CF <= RF`
    /// ([ReplicationFactors#replicationFactors]). "RF below 3 only when declared, with a loud warning" is a
    /// DECLARATION rule ([org.pragmatica.aether.slice.ReplicationDeclaration]) — the engine cannot know what was
    /// declared. A write-side rule ([#validateCommit]); a config already committed is adopted as-is ([#hydrateEntry]).
    private static Result<Unit> checkReplicationMinimum(StreamConfig config) {
        return ReplicationFactors.replicationFactors(config.replicationFactor(),
                                                     config.confirmationFactor())
                                 .map(_ -> unit())
                                 .mapError(cause -> new StreamError.ReplicationRefused(config.name(),
                                                                                       cause));
    }

    /// #1549: every retention bound is at least 1, and the ring window ([#ringWindow]) is at least 1 in each dimension with a
    /// count the ring can index — refused before anything is reserved, instead of throwing out of the ring build (division
    /// by zero, a negative allocation, or an overflowed allocation size). Retention no longer sizes the ring, so its count
    /// is not bounded by the index.
    private static Result<Unit> checkRetentionCapacity(StreamConfig config) {
        var retention = config.retention();

        return checkRetentionBound(config.name(),
                                   "max_count",
                                   retention.maxCount()).flatMap(_ -> checkRetentionBound(config.name(),
                                                                                          "max_bytes",
                                                                                          retention.maxBytes()))
                                  .flatMap(_ -> checkRetentionBound(config.name(),
                                                                    "max_age",
                                                                    retention.maxAgeMs()))
                                  .flatMap(_ -> checkRingWindow(config));
    }

    private static Result<Unit> checkRingWindow(StreamConfig config) {
        var window = ringWindow(config);

        return checkRetentionBound(config.name(),
                                   "hot.max_count",
                                   window.count()).flatMap(_ -> checkRetentionBound(config.name(),
                                                                                    "hot.max_bytes",
                                                                                    window.bytes()))
                                  .flatMap(_ -> checkRingHoldsMaxEvent(config))
                                  .flatMap(_ -> checkIndexable(config.name(),
                                                               window,
                                                               config.maxEventSizeBytes()));
    }

    /// THE enforcer of the ring invariant (S2b-2a, ruling know e8888553b4) in the commit validator: every stream ring holds at
    /// least one `max_event_size` event of its current life, so a setting that sizes a ring below `max_event_size` is
    /// refused, naming the key and both values ([StreamError.HotWindowBelowMaxEvent]). The one refusal site for every create
    /// path (declared, management, publish) and for hydration, every stream class alike. Two settings are held to it: the
    /// declared `[hot] max_bytes`, read even for an `entity:` stream whose ring ignores `[hot]` (a declaration that could
    /// never hold an event is still a wrong one), and the window a non-user ring is actually sized from ([#ringSizingBytes]).
    /// The `system:cluster-events` bounds are refused earlier, at boot, by `ClusterEventsLimits` (#3390 F3).
    private static Result<Unit> checkRingHoldsMaxEvent(StreamConfig config) {
        var declaredHot = config.declaration().flatMap(StreamDeclaration::hot).flatMap(HotWindowDeclaration::maxBytes);

        return checkHoldsMaxEvent(config, "[hot] max_bytes", declaredHot).flatMap(_ -> checkHoldsMaxEvent(config,
                                                                                                          ringSizingKey(config),
                                                                                                          ringSizingBytes(config)));
    }

    private static Result<Unit> checkHoldsMaxEvent(StreamConfig config, String key, Option<Long> windowBytes) {
        return windowBytes.filter(bytes -> bytes < config.maxEventSizeBytes())
                          .fold(() -> success(unit()),
                                bytes -> new StreamError.HotWindowBelowMaxEvent(config.name(),
                                                                                key,
                                                                                bytes,
                                                                                config.maxEventSizeBytes()).result());
    }

    /// The bytes [#ringWindow] sizes a ring from when they are not the user's `[hot]`: a `system:` ring's retention
    /// `max_bytes`, an `entity:` ring's [EntityRingWindow#MAX_BYTES]. None for a user stream: its declared `[hot] max_bytes`
    /// is checked as a declaration, and its default window is at least one maximal event ([RingGeometry#hotWindowBytes]).
    private static Option<Long> ringSizingBytes(StreamConfig config) {
        return isSystemStream(config.name())
               ? some(config.retention().maxBytes())
               : entityRingBytes(config);
    }

    private static Option<Long> entityRingBytes(StreamConfig config) {
        return config.name()
                     .startsWith(ENTITY_STREAM_PREFIX)
               ? some(EntityRingWindow.MAX_BYTES)
               : none();
    }

    private static String ringSizingKey(StreamConfig config) {
        return isSystemStream(config.name())
               ? "retention max_bytes"
               : "the entity ring window";
    }

    private static Result<Unit> checkRetentionBound(String streamName, String bound, long value) {
        return value >= 1
               ? success(unit())
               : new StreamError.RetentionBoundInvalid(streamName, bound, value).result();
    }

    /// The window's count against the index bound of the ring's own first region ([RingGeometry#maxCapacity]).
    private static Result<Unit> checkIndexable(String streamName, RingWindow window, long maxEventSize) {
        var first = RingGeometry.firstSegmentBytes(window.bytes(), maxEventSize);

        return RingGeometry.indexable(window.count(), first)
               ? success(unit())
               : new StreamError.RetentionCountUnindexable(streamName, window.count(), RingGeometry.maxCapacity(first)).result();
    }

    /// Create-time admission gate (#265 increment 4, spec §7): reject a fresh stream that breaches the
    /// absolute per-stream partition ceiling or — where the cluster size is knowable — the cluster-wide
    /// aggregate guard, BEFORE any off-heap reservation or the `StreamConfigKey` commit. The parser applies
    /// the ceiling half at build time; this is the runtime pre-commit re-check plus the aggregate guard the
    /// parser cannot know. A follower observing the committed config never re-runs this — it alarms via
    /// {@link #reportOverCeilingIfViolating} instead (spec §7).
    private Result<Unit> checkPartitionCaps(StreamConfig config) {
        return checkPerStreamCeiling(config).flatMap(_ -> checkClusterAggregate(config));
    }

    private static Result<Unit> checkPerStreamCeiling(StreamConfig config) {
        return config.partitions() <= MAX_PARTITIONS_PER_STREAM_CEILING
               ? success(unit())
               : new StreamError.PartitionCeilingExceeded(config.name(),
                                                          config.partitions(),
                                                          MAX_PARTITIONS_PER_STREAM_CEILING).result();
    }

    /// The aggregate guard is enforced ONLY where the cluster size is knowable (a real node); a manager with
    /// no cluster context reports `0` and skips it (spec §7: enforce where the aggregate is knowable, never
    /// on a follower).
    private Result<Unit> checkClusterAggregate(StreamConfig config) {
        var clusterSize = clusterSizeSupplier.getAsInt();

        return clusterSize <= 0
               ? success(unit())
               : enforceAggregateGuard(config, clusterSize);
    }

    private Result<Unit> enforceAggregateGuard(StreamConfig config, int clusterSize) {
        var maxReplicas = Math.max(config.replicationFactor(), maxDeclaredReplicas());
        var guard = (long) CLUSTER_PARTITION_GUARD_FACTOR * clusterSize * maxReplicas;
        var projected = currentAggregateSlots() + partitionSlots(config);

        return projected <= guard
               ? success(unit())
               : new StreamError.PartitionCapExceeded(config.name(), projected, guard, clusterSize, maxReplicas).result();
    }

    private Result<Unit> materializeFreshStream(StreamConfig config, CommitMode commitMode) {
        if (config.consistencyMode() == ConsistencyMode.STRONG && evictionListener == EvictionListener.NOOP) {
            return StreamError.General.AHSE_REQUIRED_FOR_STRONG.result();
        }

        return materializedFloorBytes(config).flatMap(floorBytes -> materializeWithinFloor(config,
                                                                                           commitMode,
                                                                                           floorBytes));
    }

    private Result<Unit> materializeWithinFloor(StreamConfig config, CommitMode commitMode, long floorBytes) {
        if (floorBytes > 0 && !tryReserve(floorBytes)) {
            if (!isSystemStream(config.name())) {
                return reportFloorExhaustion(config, floorBytes);
            }

            forceReserveForSystem(config, floorBytes);
        }

        return StreamEntry.fromConfig(config,
                                      evictionListener,
                                      bytes -> reserveForGrowth(config, bytes),
                                      this::release,
                                      budgetFreedGeneration::get,
                                      partition -> shouldMaterialize(config.name(),
                                                                     partition),
                                      promisingLogs(),
                                      lastSealedOffset,
                                      hydrateTrimFailure(config),
                                      walAlarms)
                          .onFailure(_ -> release(floorBytes))
                          .onSuccess(entry -> restoreVisible(config, entry))
                          .flatMap(entry -> publishFreshEntry(config, entry, commitMode));
    }

    /// `fromConfig` succeeded — the local partitions are materialized. Resolve the put-if-absent race
    /// and publish/reconcile. A native-OOM failure of `fromConfig` never reaches here: the reserved
    /// floor budget was already released (bug #6) and the loud `STREAM_MEMORY_EXCEEDED` propagated.
    private Result<Unit> publishFreshEntry(StreamConfig config, StreamEntry entry, CommitMode commitMode) {
        return option(streams.putIfAbsent(config.name(), entry)).fold(() -> reserveAndPublish(config, entry, commitMode),
                                                                      winner -> closeLoserAndRepublish(config,
                                                                                                       entry,
                                                                                                       winner,
                                                                                                       commitMode));
    }

    /// Floor admission failed: release nothing (the floor reservation never succeeded), emit the
    /// exhaustion event to the sink, log WARN, and fail loud. No ring is built, nothing published.
    /// See spec §4.1 / §4.5.
    private Result<Unit> reportFloorExhaustion(StreamConfig config, long floorBytes) {
        log.warn("Off-heap budget exhausted creating stream '{}' ({} parts): need {} floor bytes, {} available of {}",
                 config.name(),
                 config.partitions(),
                 floorBytes,
                 availableBytes(),
                 maxTotalBytes);
        exhaustionSink.accept(Exhaustion.createFloor(config, floorBytes, availableBytes(), maxTotalBytes));

        return StreamError.General.STREAM_MEMORY_EXCEEDED.result();
    }

    /// Won the put-if-absent race: the floor bytes are already reserved by the atomic admission in
    /// `createFreshStream`. Publish the config; the commit (SYNC await / ASYNC fire) latches the entry
    /// committed on success so subsequent creates short-circuit. See spec §4.1.
    private Result<Unit> reserveAndPublish(StreamConfig config, StreamEntry entry, CommitMode commitMode) {
        return publishStreamConfig(config, entry, commitMode);
    }

    /// Lost the put-if-absent race: another thread already materialized the stream. Release this
    /// duplicate's floor reservation and close it (the buffer's seam-close releases its data bytes;
    /// the manager releases the control bytes it reserved), then reconcile against the winner.
    private Result<Unit> closeLoserAndRepublish(StreamConfig config,
                                                StreamEntry duplicate,
                                                StreamEntry winner,
                                                CommitMode commitMode) {
        releaseEntry(duplicate);

        return ensureConfigCommitted(config, winner, commitMode);
    }

    /// Re-publish the config for a stream whose local partition is already materialized but whose config
    /// never committed. The KV `Put` is idempotent; a successful (re-)commit latches the entry committed.
    /// SYNC awaits and reports `STREAM_ALREADY_EXISTS` (duplicate-create contract + retry "stop" signal),
    /// surfacing a transient publish failure so the leader-pinned retry can re-attempt; ASYNC fires the
    /// retry without blocking and reports plain success (the publish path proceeds to `publishLocal`; the
    /// next publish retries the commit if this one fails). Never re-materializes or re-reserves bytes.
    ///
    /// #3263: an existing life never changes its partition count (the `STREAM_CONFIG_CHANGE_NOT_APPLIED` contract,
    /// [#notAppliedReason]), so the republish carries the LIFE'S count, never the declared one: committing the declared
    /// count would make the committed config disagree with the rings this entry already holds. The declared count is
    /// not applied and a WARN says so, as the publisher does.
    private Result<Unit> republishExistingConfig(StreamConfig config, StreamEntry entry, CommitMode commitMode) {
        return publishStreamConfig(keepLifeCount(config, entry).withIncarnation(entry.config().incarnation()),
                                   entry,
                                   commitMode).flatMap(_ -> commitMode.republished());
    }

    private static StreamConfig keepLifeCount(StreamConfig declared, StreamEntry entry) {
        var kept = entry.config().partitions();

        if (declared.partitions() != kept) {
            log.warn("Stream '{}' declares {} partitions but its existing life has {}: the declared count is NOT applied,"
                    + " the republish keeps {}",
                     declared.name(),
                     declared.partitions(),
                     kept,
                     kept);
        }

        return declared.withPartitions(kept);
    }

    /// #1278 (ruling C): the destroyed life stops being this node's applied life at once, not when the asynchronous
    /// removal comes back, so a create that follows proposes a NEW life instead of adopting the one being removed.
    public Result<Unit> destroyStream(String streamName) {
        var applied = option(entries.appliedConfigs().remove(streamName));

        return option(streams.remove(streamName)).toResult(new StreamError.StreamNotFound(streamName))
                     .flatMap(entry -> destroyEntry(streamName, applied, entry));
    }

    private Result<Unit> destroyEntry(String streamName, Option<StreamConfig> applied, StreamEntry entry) {
        return closeAndRelease(entry).onSuccess(_ -> publishStreamConfigRemoval(streamName,
                                                                                some(applied.or(entry.config())
                                                                                            .incarnation()),
                                                                                some(entry.config())));
    }

    /// #2627: the Remove joins the name's commit lane ([#inLane]), so it is submitted only after an in-flight
    /// config `Put` of the same name (a publish-path auto-create whose wait elapsed) has settled — the Remove can no
    /// longer commit first and leave that `Put` to re-hydrate a ghost stream. A `createStream` that follows queues
    /// behind this Remove the same way. `held` is the config of the entry this node dropped, none when it held no ring.
    @Contract
    private void publishStreamConfigRemoval(String streamName, Option<Long> destroyedLife, Option<StreamConfig> held) {
        clusterNode.onPresent(node -> inLane(streamName, () -> applyRemoveCommand(node, streamName, destroyedLife, held)));
    }

    /// #3796: a destroy at a node that holds no ring for the stream. The caller has established, from the catalog, that the stream
    /// exists, so the answer is the owner's: the config removal is submitted and every node that applies it tears its own rings
    /// down ([#onStreamConfigRemove], which also drops the applied life). Without a cluster node (minimal runtime) no removal is
    /// submitted, as in [#destroyStream].
    public Result<Unit> destroyUnmaterialized(String streamName) {
        publishStreamConfigRemoval(streamName,
                                   option(entries.appliedConfigs().get(streamName)).map(StreamConfig::incarnation),
                                   none());

        return Result.unitResult();
    }

    /// #2627: per-name commit lane. Every `StreamConfigKey` submission for one name (create `Put`, publish-path
    /// auto-create `Put`, destroy `Remove`) starts only after the previous submission for that name has SETTLED
    /// (committed, or failed/timed out), so the order the callers issued is the order the engine receives. Rabia
    /// prefers submission-time order for pending batches but does not guarantee it, so two batches in flight at once
    /// can commit against submission order; the lane never has two of one name in flight. A settle is a promise
    /// resolution: a submission
    /// the engine still holds after its apply timeout is not covered (that is the engine-side withdrawal, #2629).
    private <T> Promise<T> inLane(String streamName, Supplier<Promise<T>> submit) {
        var settled = Promise.<Unit> promise();

        return option(commitLanes.put(streamName, settled)).map(prior -> prior.flatMap(_ -> submit.get()))
                     .or(submit)
                     .onResultRun(() -> settleLane(streamName, settled));
    }

    /// Names with a config submission still in flight; zero when every lane has settled (test seam, #2627).
    int commitLaneCount() {
        return commitLanes.size();
    }

    /// The name's open commit lane, if any (test seam, #2952: the thread-hop test reads which thread settles it).
    Option<Promise<Unit>> commitLaneOf(String streamName) {
        return option(commitLanes.get(streamName));
    }

    private void settleLane(String streamName, Promise<Unit> settled) {
        commitLanes.remove(streamName, settled);
        settled.succeed(unit());
    }

    /// Publish the stream config to cluster KV, latching `entry` committed when the commit succeeds.
    /// With no cluster node (single-node / test manager) the config is "committed" instantly and the
    /// entry latched. SYNC awaits the consensus round-trip and surfaces a commit failure as
    /// `STREAM_CONFIG_COMMIT_FAILED` (explicit-create durability contract — unchanged). ASYNC fires the
    /// `Put` without blocking and returns `Result.unitResult()` immediately; the entry is latched by the
    /// async `onSuccess` callback, a transient failure is logged and retried by the next publish.
    ///
    /// The one commit choke point: every production `StreamConfigValue` is built in [#putCommand], which only this method's
    /// commit modes reach, and this method runs the whole commit validator ([#validateCommit]) first. The re-publish of a
    /// materialized-but-uncommitted stream (`ensureConfigCommitted` → `republishExistingConfig`) skips the fresh-create chain
    /// and commits the INCOMING config, so each check that ran only on the fresh create was bypassable there: the replication
    /// minimum (#1547, an RF=1 re-create after a failed RF=3 commit committed `replicas = 1`), the storage mode (#3458 M-1, a
    /// decoded `UNKNOWN` written back), the ring window (#3390 F1, a `[hot]` below `max_event_size` or a zero hot count) and the
    /// life's immutable keys (#3390 F1, ruling know e8888553b4 (2)). One validator here closes the class, not the instance.
    private Result<Unit> publishStreamConfig(StreamConfig config, StreamEntry entry, CommitMode commitMode) {
        return validateCommit(config, entry.config()).flatMap(_ -> clusterNode.fold(() -> latchCommitted(entry),
                                                                                    node -> commitMode.publish(this,
                                                                                                               node,
                                                                                                               config,
                                                                                                               entry)));
    }

    private static Result<Unit> checkStorageKnown(StreamConfig config) {
        return config.declaration()
                     .flatMap(StreamDeclaration::storage)
                     .filter(storage -> storage == StreamStorage.UNKNOWN)
                     .isPresent()
               ? new StreamError.StreamStorageUnknown(config.name()).result()
               : success(unit());
    }

    private Result<Unit> latchCommitted(StreamEntry entry) {
        entry.markCommitted();

        return success(unit());
    }

    @TerminalOperation
    private Result<Unit> applyPutCommand(ClusterNode<KVCommand<AetherKey>> node,
                                         StreamConfig config,
                                         Fn2<Result<Unit>, StreamConfig, StreamConfig> rule) {
        return inLane(config.name(),
                      () -> ensureLife(node, config).submit()).await(COMMIT_TIMEOUT)
                     .onFailure(cause -> log.debug("Failed to publish stream config for {}: {}",
                                                   config.name(),
                                                   cause.message()))
                     .mapError(_ -> StreamError.General.STREAM_CONFIG_COMMIT_FAILED)
                     .flatMap(outcome -> createOutcome(config, outcome, rule));
    }

    /// #4334: another node's newer write of the config can commit first, and the applier then refuses this proposal as older before
    /// the life fence judges it. The committed config is read instead: the wanted value is this proposal's own life.
    private static EnsureWrite<AetherKey, StreamConfigValue> ensureLife(ClusterNode<KVCommand<AetherKey>> node,
                                                                        StreamConfig config) {
        return EnsureWrite.ensureWrite(commands -> node.<Object> apply(commands),
                                       StreamConfigKey.streamConfigKey(config.name()),
                                       () -> putCommand(config).getFirst(),
                                       StreamConfigValue.class,
                                       held -> held.config()
                                                   .incarnation() == config.incarnation());
    }

    /// Another life committed first is a duplicate create, as when the life fence refuses this one; a fixed setting it changes is named
    /// first, by the same `rule`. After a newer removal nothing is there, so [EnsureWrite] submits the life again.
    private Result<Unit> createOutcome(StreamConfig config,
                                       EnsureWrite.Outcome<StreamConfigValue> outcome,
                                       Fn2<Result<Unit>, StreamConfig, StreamConfig> rule) {
        return switch (outcome) {
            case EnsureWrite.Outcome.Applied<StreamConfigValue> applied -> proposalOutcome(config,
                                                                                           applied.results(),
                                                                                           rule);
            case EnsureWrite.Outcome.AlreadyHeld<StreamConfigValue>_ -> appliedLifeOutcome(config, rule);
            case EnsureWrite.Outcome.Superseded<StreamConfigValue> superseded -> rule.apply(superseded.value().config(),
                                                                                            config).flatMap(_ -> StreamError.General.STREAM_ALREADY_EXISTS.result());
        };
    }

    /// #1278 (ruling B) and #2627: the consensus round resolving does not mean THIS proposal committed — the KV applier
    /// refuses a second life over a committed one ([org.pragmatica.cluster.state.kvstore.IncarnationFenced]) and a changed
    /// fixed setting ([StreamConfigChange#refusedChange], #3564), both without a notification. The applier DOES answer: a
    /// `Put` returns the value it replaced, and a refused one returns the committed value that refused it, so the same two
    /// rules asked over that answer tell a refusal ([#answeredOutcome]) — and it does not depend on the notification having
    /// reached this node. Otherwise the entry is latched committed only when its committed config applies here
    /// ([#commitOwnLife]); an applied config that would refuse this one means another create won.
    private Result<Unit> proposalOutcome(StreamConfig proposed,
                                         List<Object> results,
                                         Fn2<Result<Unit>, StreamConfig, StreamConfig> rule) {
        return answeredOutcome(proposed, results, rule).flatMap(_ -> appliedLifeOutcome(proposed, rule));
    }

    private Result<Unit> appliedLifeOutcome(StreamConfig proposed, Fn2<Result<Unit>, StreamConfig, StreamConfig> rule) {
        return option(entries.appliedConfigs().get(proposed.name())).fold(() -> success(unit()),
                                                                          applied -> rule.apply(applied, proposed));
    }

    static Result<Unit> answeredOutcome(StreamConfig proposed, List<Object> results) {
        return answeredOutcome(proposed, results, StreamPartitionManager::outcomeOver);
    }

    private static Result<Unit> answeredOutcome(StreamConfig proposed,
                                                List<Object> results,
                                                Fn2<Result<Unit>, StreamConfig, StreamConfig> rule) {
        return displacedLife(results).fold(() -> success(unit()), committed -> rule.apply(committed, proposed));
    }

    /// Mirrors the applier: refused when `proposed` changes a fixed setting of `committed`, named by the setting, or is
    /// another life than a committed one of non-zero incarnation, which is a duplicate create. A changed setting is named
    /// first: a declared create that lost to another declaration is told what differs.
    private static Result<Unit> outcomeOver(StreamConfig committed, StreamConfig proposed) {
        return sameSettings(committed, proposed).flatMap(_ -> sameLife(committed, proposed));
    }

    /// [#outcomeOver] for a slice's binding ([#createBoundStream]): another partition count with every other fixed
    /// setting equal is the duplicate-create answer, never a success, so the losing proposal is not latched.
    private static Result<Unit> boundOutcomeOver(StreamConfig committed, StreamConfig proposed) {
        return committed.partitions() == proposed.partitions()
               ? outcomeOver(committed, proposed)
               : sameSettings(committed, atCommittedCount(committed, proposed)).flatMap(_ -> StreamError.General.STREAM_ALREADY_EXISTS.result());
    }

    /// `proposed` keeps every fixed setting of `committed`, else the typed refusal naming the first it changes. The one
    /// comparison of a create against a committed config, applied before the proposal and over the applier's answer.
    private static Result<Unit> sameSettings(StreamConfig committed, StreamConfig proposed) {
        return sameFactors(proposed, committed.replication()).flatMap(_ -> sameFixedSettings(committed, proposed));
    }

    private static Result<Unit> sameFactors(StreamConfig config, ReplicationFactors committed) {
        return config.replication()
                     .sameAsCommitted("stream '" + config.name() + "'",
                                      committed)
                     .map(_ -> unit());
    }

    private static Result<Unit> sameFixedSettings(StreamConfig committed, StreamConfig proposed) {
        return StreamConfigChange.refusedChange(committed, proposed).fold(() -> success(unit()),
                                                                          change -> immutableKeyChanged(proposed.name(),
                                                                                                        change).result());
    }

    private static Result<Unit> sameLife(StreamConfig committed, StreamConfig proposed) {
        return committed.incarnation() == 0 || committed.incarnation() == proposed.incarnation()
               ? success(unit())
               : StreamError.General.STREAM_ALREADY_EXISTS.result();
    }

    /// The answer of a create that carries no declaration (#3564): the stream exists, under settings this create did not
    /// ask for. It keeps the duplicate-create sentinel its callers stop on. The difference is logged
    /// ([#warnChangedSetting]) only here, on a refused proposal: over an applied config none is made.
    private static Cause existingStreamAnswer(Cause cause) {
        return isChangedSetting(cause)
               ? StreamError.General.STREAM_ALREADY_EXISTS
               : cause;
    }

    @Contract
    private static void warnChangedSetting(StreamConfig proposed, Cause cause) {
        if (isChangedSetting(cause)) {
            log.warn("Stream '{}' already exists with other settings, the requested ones are NOT applied: {}",
                     proposed.name(),
                     cause.message());
        }
    }

    private static boolean isChangedSetting(Cause cause) {
        return cause instanceof ReplicationFactorsError.ChangedOnLiveResource || cause instanceof StreamError.ImmutableKeyChanged;
    }

    private static Option<StreamConfig> displacedLife(List<Object> results) {
        return results.isEmpty()
               ? none()
               : replacedConfig(results.getFirst());
    }

    private static Option<StreamConfig> replacedConfig(Object result) {
        return result instanceof Option<?> replaced
               ? replaced.flatMap(StreamPartitionManager::configOf)
               : none();
    }

    private static Option<StreamConfig> configOf(Object value) {
        return value instanceof StreamConfigValue stored
               ? some(stored.config())
               : none();
    }

    /// Async sibling of {@link #applyPutCommand}: fire the idempotent config `Put` (the publish-path decoupling — Fix
    /// #2) and hand back its round. Nothing is latched here: the entry becomes committed when its committed config
    /// applies ([#commitOwnLife]); a transient failure is logged and the next publish re-proposes. A `Put` the applier
    /// refused over a changed fixed setting is logged as a WARN (#3564).
    private Promise<List<Object>> applyPutCommandAsync(ClusterNode<KVCommand<AetherKey>> node, StreamConfig config) {
        return node.<Object> apply(putCommand(config))
                   .onSuccess(results -> warnIfSettingRefused(config, results))
                   .onFailure(cause -> log.warn("Async stream config publish for {} not yet committed: {}",
                                                config.name(),
                                                cause.message()));
    }

    /// Recovery: FER -- the publish goes on into the committed stream, whose settings stand; the accept gate
    /// ([#committedLife]) decides from the applied life. A lost life alone is the ordinary race of two first publishes and
    /// is reported where it is replaced ([#replaceLosingLife]).
    @Contract
    private static void warnIfSettingRefused(StreamConfig proposed, List<Object> results) {
        answeredOutcome(proposed, results).onFailure(cause -> warnChangedSetting(proposed, cause));
    }

    private static List<KVCommand<AetherKey>> putCommand(StreamConfig config) {
        var key = StreamConfigKey.streamConfigKey(config.name());
        var value = StreamConfigValue.streamConfigValue(config);

        return List.of(new KVCommand.Put<AetherKey, AetherValue>(key, value));
    }

    /// Publish-path commit (#1278 ruling F): fire the config `Put` through the name's commit lane ([#inLane], #2627) and
    /// return at once. The bounded wait for it to commit and apply here, so the first publish to a new stream normally
    /// lands in its committed life, is the caller's ([#publishCommitSettled], #2952): it composes on the lane and never
    /// parks a thread. A wait that elapses leaves the `Put` in flight, and a destroy of the name is then queued behind it
    /// instead of racing it. The `Put`'s failure is logged by [#applyPutCommandAsync] and otherwise not read: the accept
    /// gate ([#committedLife]) decides from the applied life.
    @Contract
    private void fireAsyncCommit(ClusterNode<KVCommand<AetherKey>> node, StreamConfig config) {
        inLane(config.name(), () -> applyPutCommandAsync(node, config));
    }

    /// Commit strategy threaded through the shared create/materialize chain so `createStream` (explicit
    /// STREAM_CREATE — durable, awaits the consensus commit) and `ensureStreamMaterialized` (the publish
    /// auto-create path — fires the commit async so a still-catching-up leader never stalls the publish)
    /// share ALL local-materialization code (strong guard, floor admission, ring build, put-if-absent
    /// race). Only the consensus commit and the already-committed/republished sentinels differ. See spec
    /// §4.1 / Fix #2.
    private enum CommitMode {
        /// Explicit STREAM_CREATE: await the commit (durable); already-committed and republished both
        /// report the `STREAM_ALREADY_EXISTS` duplicate-create sentinel.
        SYNC {
            @Override
            Result<Unit> publish(StreamPartitionManager mgr,
                                 ClusterNode<KVCommand<AetherKey>> node,
                                 StreamConfig config,
                                 StreamEntry entry) {
                return mgr.applyPutCommand(node, config, StreamPartitionManager::outcomeOver)
                          .onFailure(cause -> warnChangedSetting(config, cause))
                          .mapError(StreamPartitionManager::existingStreamAnswer);
            }

            @Override
            Result<Unit> alreadyCommitted() {
                return StreamError.General.STREAM_ALREADY_EXISTS.result();
            }

            @Override
            Result<Unit> republished() {
                return StreamError.General.STREAM_ALREADY_EXISTS.result();
            }
        },
        /// The create of a DECLARED stream ([StreamPartitionManager#createDeclaredStream]): as [#SYNC], but a proposal the
        /// applier refused over a changed setting is answered with the cause that names the setting (#3564).
        DECLARED {
            @Override
            Result<Unit> publish(StreamPartitionManager mgr,
                                 ClusterNode<KVCommand<AetherKey>> node,
                                 StreamConfig config,
                                 StreamEntry entry) {
                return mgr.applyPutCommand(node, config, StreamPartitionManager::outcomeOver);
            }

            @Override
            Result<Unit> alreadyCommitted() {
                return StreamError.General.STREAM_ALREADY_EXISTS.result();
            }

            @Override
            Result<Unit> republished() {
                return StreamError.General.STREAM_ALREADY_EXISTS.result();
            }
        },
        /// The create of a slice's binding ([StreamPartitionManager#createBoundStream]): as [#DECLARED], but a proposal
        /// the applier refused over the partition count and nothing else is answered as a duplicate create.
        BOUND {
            @Override
            Result<Unit> publish(StreamPartitionManager mgr,
                                 ClusterNode<KVCommand<AetherKey>> node,
                                 StreamConfig config,
                                 StreamEntry entry) {
                return mgr.applyPutCommand(node, config, StreamPartitionManager::boundOutcomeOver);
            }

            @Override
            Result<Unit> alreadyCommitted() {
                return StreamError.General.STREAM_ALREADY_EXISTS.result();
            }

            @Override
            Result<Unit> republished() {
                return StreamError.General.STREAM_ALREADY_EXISTS.result();
            }
        },
        /// Publish auto-create path: fire the commit async (never blocks; the bounded wait is composed by
        /// [StreamPartitionManager#materializeForPublish]); already-committed and republished both report success so
        /// the caller proceeds straight to `publishLocal`.
        ASYNC {
            @Override
            Result<Unit> publish(StreamPartitionManager mgr,
                                 ClusterNode<KVCommand<AetherKey>> node,
                                 StreamConfig config,
                                 StreamEntry entry) {
                mgr.fireAsyncCommit(node, config);

                return success(unit());
            }

            @Override
            Result<Unit> alreadyCommitted() {
                return success(unit());
            }

            @Override
            Result<Unit> republished() {
                return success(unit());
            }
        };
        abstract Result<Unit> publish(StreamPartitionManager mgr,
                                      ClusterNode<KVCommand<AetherKey>> node,
                                      StreamConfig config,
                                      StreamEntry entry);
        abstract Result<Unit> alreadyCommitted();
        abstract Result<Unit> republished();
    }

    /// #4334: a newer write of the config, or of a checkpoint pointer removed with it, can commit first, and the applier then refuses the
    /// whole removal as older. The committed config is read, and the removal is made again from it only while it holds the destroyed life
    /// ([#removalDecision]). A node that never applied the config takes that life from the committed state before it submits.
    private Promise<Unit> applyRemoveCommand(ClusterNode<KVCommand<AetherKey>> node,
                                             String streamName,
                                             Option<Long> destroyedLife,
                                             Option<StreamConfig> held) {
        var known = committedConfigSource.committedConfig(streamName).orElse(held);

        return destroyedLife.fold(() -> removeCommittedLife(node, streamName, known),
                                  life -> submitRemoval(node,
                                                        streamName,
                                                        some(life),
                                                        known))
                            .onFailure(cause -> log.warn("Stream '{}' can still exist, its config removal did not commit: {}."
                                                        + " To finish the removal, destroy it again",
                                                         streamName,
                                                         cause.message()));
    }

    /// The read is ordered by consensus, so it holds every config committed before it, also when this node's mirror is behind.
    private Promise<Unit> removeCommittedLife(ClusterNode<KVCommand<AetherKey>> node,
                                              String streamName,
                                              Option<StreamConfig> known) {
        return node.<Object> apply(List.of(new KVCommand.Get<>(StreamConfigKey.streamConfigKey(streamName))))
                   .map(StreamPartitionManager::readConfig)
                   .flatMap(committed -> submitRemoval(node,
                                                       streamName,
                                                       committed.map(StreamConfig::incarnation),
                                                       committed.orElse(known)));
    }

    /// An answer that holds no config is "none committed": the removal still goes out, and a config that refuses it is left.
    private static Option<StreamConfig> readConfig(List<Object> answers) {
        return Option.from(answers.stream()
                                  .filter(Option.class::isInstance)
                                  .flatMap(answer -> ((Option<?>) answer).stream())
                                  .filter(StreamConfigValue.class::isInstance)
                                  .map(StreamConfigValue.class::cast)
                                  .map(StreamConfigValue::config)
                                  .findFirst());
    }

    private Promise<Unit> submitRemoval(ClusterNode<KVCommand<AetherKey>> node,
                                        String streamName,
                                        Option<Long> destroyedLife,
                                        Option<StreamConfig> held) {
        return DecidedWrite.<AetherKey, StreamConfigValue, Unit> decidedWrite(commands -> node.<Object> apply(commands),
                                                                              List.of(StreamConfigKey.streamConfigKey(streamName)),
                                                                              StreamConfigValue.class,
                                                                              committed -> removalDecision(streamName,
                                                                                                           destroyedLife,
                                                                                                           committed.getFirst()))
                           .submit(removal(streamName, held));
    }

    private Decision.Write<AetherKey, Unit> removal(String streamName, Option<StreamConfig> held) {
        return new Decision.Write<>(removeCommands(streamName, held), _ -> unit());
    }

    /// Nothing there, or another life: the destroyed life is gone. The destroyed life again: a newer write won, so it is removed again, with
    /// the pointers of the config as it is committed now. No destroyed life: none was committed before the removal, so this one is newer.
    private Decision<AetherKey, Unit> removalDecision(String streamName,
                                                      Option<Long> destroyedLife,
                                                      Option<StreamConfigValue> committed) {
        return committed.map(StreamConfigValue::config)
                        .fold(() -> new Decision.Done<>(unit()),
                              config -> destroyedLife.filter(life -> life == config.incarnation())
                                                     .fold(() -> otherLifeLeft(streamName),
                                                           _ -> removal(streamName,
                                                                        some(config))));
    }

    /// The caller of the destroy was already answered, so the config that stays is only visible here.
    private static Decision<AetherKey, Unit> otherLifeLeft(String streamName) {
        log.info("Stream config removal for {}: the committed config holds another life than the destroyed one and stays",
                 streamName);

        return new Decision.Done<>(unit());
    }

    /// #1657: the checkpoint pointers of an entity log are removed in the batch that removes its config. A pointer is fenced to the
    /// highest offset it ever held, so one left behind would refuse every checkpoint of a log created again under the same name until
    /// that log passed the old offset, and the retention floor would trust it. Never removed on create: a create that loses to another
    /// one would remove the pointers of the winner's life.
    ///
    /// Limit: a pointer put submitted before the destroy and ordered after it still lands.
    private List<KVCommand<AetherKey>> removeCommands(String streamName, Option<StreamConfig> held) {
        var config = Stream.<AetherKey> of(StreamConfigKey.streamConfigKey(streamName));

        return Stream.concat(config,
                             checkpointPointers(streamName, held))
                     .<KVCommand<AetherKey>> map(KVCommand.Remove::new)
                     .toList();
    }

    private Stream<AetherKey> checkpointPointers(String streamName, Option<StreamConfig> held) {
        return streamName.startsWith(ENTITY_STREAM_PREFIX)
               ? checkpointPointers(streamName, partitionsToRemove(streamName, held))
               : Stream.empty();
    }

    private static Stream<AetherKey> checkpointPointers(String streamName, int partitions) {
        var keyspace = streamName.substring(ENTITY_STREAM_PREFIX.length());

        return IntStream.range(0, partitions).mapToObj(partition -> EntityCheckpointKey.entityCheckpointKey(keyspace,
                                                                                                            partition));
    }

    /// The count of the committed config, else of the entry this node dropped. With neither the config removal still goes out and the
    /// pointers stay, named by the WARN.
    private static int partitionsToRemove(String streamName, Option<StreamConfig> held) {
        return held.map(StreamConfig::partitions)
                   .onEmpty(() -> log.warn("Stream '{}' is removed but its partition count is not known on this node:"
                                          + " its checkpoint pointers stay",
                                           streamName))
                   .or(0);
    }

    /// Test-only seam (#2972): called with the stream name at the start of [#onStreamConfigPut], before the stream is
    /// materialised here, so a test can hold the window in which the committed config is visible in the KV store but this
    /// node has not applied it. The default does nothing and production never sets it.
    @Contract
    public void configApplyGateForTest(Consumer<String> gate) {
        this.configApplyGate = gate;
    }

    /// Test-only seam (#3564): called with the stream name when a create has found a committed life applied here and has not
    /// yet reconciled its entry with it, so a test can apply a newer config or a removal in that window. The default does
    /// nothing and production never sets it.
    @Contract
    void adoptionGateForTest(Consumer<String> gate) {
        this.adoptionGate = gate;
    }

    @Contract
    @MessageReceiver
    public void onStreamConfigPut(ValuePut<StreamConfigKey, StreamConfigValue> put) {
        var streamName = put.cause().key().streamName();

        configApplyGate.accept(streamName);
        var value = put.cause().value();
        var config = value.config();
        var adoption = new AtomicReference<Option<StreamConfig>>(none());
        Consumer<StreamConfig> recordAdoption = replaced -> adoption.set(some(replaced));

        entries.appliedConfigs().put(streamName, config);
        streams.compute(streamName, (_, existing) -> reconcileCommittedConfig(config, existing, recordAdoption));
        // #3554: told after compute releases the entry, so the listener never runs inside the map's update of it.
        adoption.get().onPresent(replaced -> configAdopted.adopted(replaced, value));
    }

    /// Reconcile a committed `StreamConfigKey` Put against the local map. Absent locally — hydrate the
    /// follower entry (unchanged materialization path; a native-OOM hydrate returns `null` so the
    /// [java.util.Map#compute] contract leaves no entry, exactly as the former `computeIfAbsent` did).
    /// Present — reconcile the entry with it ([#reconcileExisting]).
    /// `adopted` is told the config an adoption replaced ([#adoptConfig]); a hydration or a new life replaces no enforced
    /// config of the same life and tells nothing.
    @NullReturn
    private StreamEntry reconcileCommittedConfig(StreamConfig config,
                                                 StreamEntry existing,
                                                 Consumer<StreamConfig> adopted) {
        return option(existing).map(entry -> reconcileExisting(config, entry, adopted))
                     .or(() -> hydrateEntry(config));
    }

    /// #1278 (rulings A/B): the committed life is the only life. The local entry of THAT life becomes committed here
    /// (and only here); a local entry of another life was a losing proposal — under ruling A it never accepted a
    /// write — and is discarded for the committed one.
    @NullReturn
    private StreamEntry reconcileExisting(StreamConfig config, StreamEntry existing, Consumer<StreamConfig> adopted) {
        if (config.incarnation() != existing.config().incarnation()) {
            return replaceLosingLife(config, existing);
        }
        // Adopted first, latched second (#3564): [#adopts] asks whether the entry was committed BEFORE this Put. The entry an
        // adoption returns shares the latch of the one it replaces.
        var reconciled = adoptOrKeep(config, existing, adopted);

        commitOwnLife(config, reconciled);

        return reconciled;
    }

    @Contract
    private void commitOwnLife(StreamConfig config, StreamEntry entry) {
        if (entry.isCommitted()) {
            return;
        }

        adoptIncarnation(config).onFailure(cause -> log.warn("Stream '{}' committed; reclaiming other lives of its name did"
                                                            + " not complete: {}",
                                                             config.name(),
                                                             cause.message()));
        entry.markCommitted();
    }

    @NullReturn
    private StreamEntry replaceLosingLife(StreamConfig committed, StreamEntry local) {
        if (local.isCommitted()) {
            // Not reachable through the life fence: a committed life is replaced only after its removal applied,
            // which removes the local entry first. Kept loud, and the WALs are kept for inspection.
            log.error("Stream '{}' replaces COMMITTED local incarnation {} with committed incarnation {} without a removal",
                      committed.name(),
                      local.config().incarnation(),
                      committed.incarnation());
            releaseEntry(local);
        } else {
            log.info("Stream '{}' adopts the committed incarnation {}; this node's proposal {} lost and held no writes",
                     committed.name(),
                     committed.incarnation(),
                     local.config().incarnation());
            releaseEntry(local);
            forgetPublishedBounds(local);
            local.deleteWals();
        }
        // Know 548514c110 Q1 / d9cd07cda1: the committed life inherits none of the per-partition state recorded under the
        // name while the replaced life was local. Purged before the hydrate, which records the committed life's own.
        purgePartitionState(committed.name(),
                            local.config().incarnation(),
                            "the stream's local life was replaced by its committed life");

        return hydrateEntry(committed);
    }

    /// A committed config for an ALREADY-materialized stream of the same life: adopted onto the SAME partition rings / WALs
    /// (no data drop, no re-allocation) when [#adopts] allows it, otherwise the entry keeps the config it enforces.
    private StreamEntry adoptOrKeep(StreamConfig config, StreamEntry existing, Consumer<StreamConfig> adopted) {
        return adopts(config, existing)
               ? adoptConfig(config, existing, adopted)
               : keepEnforced(config, existing);
    }

    /// Not adopted. A committed config the ring invariant refuses is named here (#3390 F1); every other reason is the
    /// operator-visible `STREAM_CONFIG_CHANGE_NOT_APPLIED` event's ([#notAppliedReason]).
    private static StreamEntry keepEnforced(StreamConfig config, StreamEntry existing) {
        checkRetentionCapacity(config).onFailure(cause -> log.warn("Committed config of stream '{}' not adopted, the enforced one is kept: {}",
                                                                   config.name(),
                                                                   cause.message()));

        return existing;
    }

    /// The one rule that decides whether a committed config of the SAME life replaces the local one (ST 2.5 L251, #3334,
    /// #3564): no fixed setting changes ([#keepsFixedSettings]), and the config differs. Every other setting is taken, the
    /// consistency mode included, because a node that starts from the KV store enforces the committed config whole.
    /// [#confirmationFactorAfter] reads it too, so what is announced about a factor change cannot differ from what
    /// [#confirmationFactorFor] then enforces.
    ///
    /// #3390 F1: a config the ring invariant refuses ([#checkRetentionCapacity]) is never adopted either; the entry keeps the
    /// config it enforces, and [#adoptOrKeep] names the refusal.
    private static boolean adopts(StreamConfig incoming, StreamEntry existing) {
        return keepsFixedSettings(incoming, existing)
               && !incoming.equals(existing.config())
               && checkRetentionCapacity(incoming).isSuccess();
    }

    /// Over a COMMITTED entry this is the applier's own rule ([StreamConfigChange#refusedChange]), so a holder adopts what a
    /// fresh node hydrates. An entry not committed yet is only this node's proposal: when a retry of it commits with other
    /// factors, those are the first factors of the life, higher or lower, and every other node takes them. Its rings and WALs
    /// are already built, so the settings they are built under stay.
    private static boolean keepsFixedSettings(StreamConfig incoming, StreamEntry existing) {
        return existing.isCommitted()
               ? StreamConfigChange.refusedChange(existing.config(),
                                                  incoming)
                                   .isEmpty()
               : incoming.partitions() == existing.config()
                                                  .partitions() && immutableChange(incoming, existing.config()).isEmpty();
    }

    private static boolean keepsFactors(StreamConfig incoming, StreamConfig existing) {
        return incoming.replication()
                       .equals(existing.replication());
    }

    /// The first immutable key `incoming` changes against `existing`, if any: the one rule [#adopts] (do not adopt) and
    /// [#checkLifeImmutables] (do not commit) both read.
    private static Option<StreamError.ImmutableKeyChanged> immutableChange(StreamConfig incoming,
                                                                           StreamConfig existing) {
        return StreamConfigChange.immutableKeyChange(existing, incoming).map(change -> immutableKeyChanged(incoming.name(),
                                                                                                           change));
    }

    private static StreamError.ImmutableKeyChanged immutableKeyChanged(String streamName, StreamConfigChange change) {
        return new StreamError.ImmutableKeyChanged(streamName, change.key(), change.committed(), change.requested());
    }

    /// The config this node ENFORCES for `streamName`, if it holds the stream.
    public Option<StreamConfig> enforcedConfig(String streamName) {
        return option(streams.get(streamName)).map(entry -> entry.config());
    }

    /// The config this node enforces for `streamName` if the stream is committed here, none for a proposal whose config has not
    /// applied yet (#3564). A committed config is compared with this one to tell whether it takes effect
    /// ([#notAppliedReason]): a proposal has no factors yet that a committed config could fail to change.
    public Option<StreamConfig> enforcedCommittedConfig(String streamName) {
        return option(streams.get(streamName)).filter(StreamEntry::isCommitted)
                     .map(StreamEntry::config);
    }

    /// Why a committed config of the SAME life does not take effect over the committed one this node enforces
    /// ([#enforcedCommittedConfig]), or none when it takes effect or asks for nothing durable to change. The operator asked for
    /// something the system will not do: a different partition count cannot be re-shaped onto the existing rings and WALs
    /// (whatever else the config changes), and the replication factors of an existing stream cannot change, higher or lower
    /// (#3564). A storage-key change at equal factors is adopted and so is none here, and so is an immutable-key change (the
    /// deploy validation refuses it before commit) (#3334). [#adopts] refuses the same changes, so what is announced cannot
    /// differ from what [#confirmationFactorFor] then enforces.
    public static Option<String> notAppliedReason(StreamConfig incoming, StreamConfig enforced) {
        if (incoming.incarnation() != enforced.incarnation()) {
            return Option.none();
        }

        if (incoming.partitions() != enforced.partitions()) {
            return Option.some("partition count of an existing stream cannot change (requested " + incoming.partitions()
                              + ", enforced " + enforced.partitions()
                              + ")");
        }

        return keepsFactors(incoming, enforced)
               ? Option.none()
               : Option.some("replication factors of an existing stream cannot change (requested replication/confirmation factor " + incoming.replicationFactor()
                            + "/" + incoming.confirmationFactor()
                            + ", enforced " + enforced.replicationFactor()
                            + "/" + enforced.confirmationFactor()
                            + ")");
    }

    /// The confirmation factor [#confirmationFactorFor] will report for `incoming.name()` once the committed
    /// `incoming` has been applied here ([#onStreamConfigPut]); call it BEFORE that handler runs. A config that is not
    /// adopted (other factors over a committed entry, or another partition count) and a different life (a recreate, not a
    /// factor change) leave the factor as it is, so a refused change announces nothing: acks keep the old factor. Over an
    /// entry not committed yet the committed factors are the ones enforced from then on. `0` for a stream this node does not
    /// hold yet.
    public int confirmationFactorAfter(StreamConfig incoming) {
        return option(streams.get(incoming.name())).map(existing -> confirmationFactorOver(incoming, existing))
                     .or(0);
    }

    private static int confirmationFactorOver(StreamConfig incoming, StreamEntry existing) {
        return existing.config()
                       .incarnation() == incoming.incarnation() && adopts(incoming, existing)
               ? incoming.confirmationFactor()
               : existing.config()
                         .confirmationFactor();
    }

    /// THE adopt site: the one call that replaces the config this node enforces for a life (#3554). `adopted` is told the
    /// config it replaces, so [ConfigAdoptedListener] hears of exactly the adoptions, with the enforced config before.
    private StreamEntry adoptConfig(StreamConfig config, StreamEntry existing, Consumer<StreamConfig> adopted) {
        log.info("Adopting committed config for stream '{}' over prior local default: replication_factor {}->{}, confirmation_factor {}->{}, retention {}->{}",
                 config.name(),
                 existing.config().replicationFactor(),
                 config.replicationFactor(),
                 existing.config().confirmationFactor(),
                 config.confirmationFactor(),
                 existing.config().retention(),
                 config.retention());
        adopted.accept(existing.config());

        return existing.withConfig(config);
    }

    @Contract
    @MessageReceiver
    public void onStreamConfigRemove(ValueRemove<StreamConfigKey, StreamConfigValue> remove) {
        var streamName = remove.cause().key().streamName();

        entries.appliedConfigs().remove(streamName);
        removeAndReleaseIfPresent(streamName);
        streamRemoved.removed(streamName);
    }

    /// What [#onStreamConfigRemove] tells once it has removed a stream (#2599). Production wires
    /// `ReplicationReceiveHandler::forgetDeferredAcks`; the default does nothing.
    @FunctionalInterface
    public interface StreamRemovedListener {
        @Contract
        void removed(String streamName);
    }

    private volatile StreamRemovedListener streamRemoved = _ -> {};

    /// What [#onStreamConfigPut] tells once a committed config has been ADOPTED over the config this node enforced for the
    /// same life (#3554): `replaced` is the config enforced before, and `adopted` the committed value enforced from now on.
    /// Told from the adopt site and only from it, so it hears every adoption and nothing else: not a refused Put, a
    /// hydration or a new life. Production wires the retention-changed announcer; the default does nothing.
    @FunctionalInterface
    public interface ConfigAdoptedListener {
        @Contract
        void adopted(StreamConfig replaced, StreamConfigValue adopted);
    }

    private volatile ConfigAdoptedListener configAdopted = (_, _) -> {};

    /// Late-bind the [ConfigAdoptedListener]. Set once at wiring.
    @Contract
    public void onConfigAdopted(ConfigAdoptedListener listener) {
        this.configAdopted = listener;
    }

    /// Late-bind the [StreamRemovedListener]. Set once at wiring.
    @Contract
    public void onStreamRemoved(StreamRemovedListener listener) {
        this.streamRemoved = listener;
    }

    @SuppressWarnings("JBCT-RET-03")
    private void removeAndReleaseIfPresent(String streamName) {
        option(streams.remove(streamName)).onPresent(this::closeAndRelease);
    }

    /// Follower (apply/notification-thread) materialization from a committed `StreamConfigKey` Put. With
    /// placement-gating (#265 increment 2) only the partitions THIS node is OWNER/REPLICA of are
    /// materialized, so the reserved floor is `perPartitionFloor × materializedCount` (not × declared) —
    /// a non-replica reserves ZERO and holds the stream metadata-only. Per spec §5.4/§6: when placement
    /// is not yet known (bootstrap window, `roleFor == NONE` for every partition) the entry is created
    /// metadata-only and the rings materialize later on the reconcile hook / owner-append safety valve.
    /// If the (non-zero) held floor cannot be admitted within budget the entry is DEFERRED (#265
    /// increment 3, spec §6): the former unconditional over-subscription is GONE — a follower still does
    /// NOT diverge (the committed config is present metadata-only, zero bytes past the cap), and the held
    /// partitions materialize later through the single deferred-retry entry point once budget frees (see
    /// {@link #deferHydration}). The growth seam still gates every later segment against the pool normally.
    ///
    /// #3390 F1: a committed config is held to the ring invariant FIRST ([#checkRetentionCapacity], the rule the commit
    /// validator [#validateCommit] runs): one that fails it is refused BY NAME, with no entry, no reservation and no ring,
    /// instead of failing inside the ring build and being reported as a memory refusal. A config committed through this
    /// build never fails it; a backup restore or an older build's commit can. The write-side rules are not re-run here: a
    /// decoded `UNKNOWN` storage is the legitimate read of a newer build's value (#3458 M-1) and committed factors are
    /// adopted as-is (#1564).
    @NullReturn
    private StreamEntry hydrateEntry(StreamConfig config) {
        return checkRetentionCapacity(config).fold(cause -> refuseHydration(config, cause), _ -> hydrateHoldable(config));
    }

    @NullReturn
    private static StreamEntry refuseHydration(StreamConfig config, Cause cause) {
        log.warn("Committed stream '{}' refused on this node, no entry created: {}", config.name(), cause.message());

        return null;
    }

    @NullReturn
    private StreamEntry hydrateHoldable(StreamConfig config) {
        adoptIncarnation(config).onFailure(cause -> log.warn("Stream '{}' hydrates; reclaiming other lives of its name did"
                                                            + " not complete: {}",
                                                             config.name(),
                                                             cause.message()));
        reportOverCeilingIfViolating(config);

        return materializedFloorBytes(config).fold(cause -> refuseHydration(config, cause),
                                                   floorBytes -> hydrateWithinFloor(config, floorBytes));
    }

    @NullReturn
    private StreamEntry hydrateWithinFloor(StreamConfig config, long floorBytes) {
        if (floorBytes > 0 && !tryReserve(floorBytes)) {
            if (!isSystemStream(config.name())) {
                return deferHydration(config, floorBytes);
            }

            forceReserveForSystem(config, floorBytes);
        }
        // fromConfig threads the per-partition floor-allocation Result (bug #6): a native-OOM on any
        // held partition closes the built siblings and fails. On that (rare) failure we release the
        // reserved floor budget and insert NO entry (computeIfAbsent null) — the node physically cannot
        // allocate the memory, so there is no committed partition to diverge from. The same path takes
        // a WAL open or recovery refusal, and a failed trim at open (#1638 F6), which also leave the whole
        // stream unmaterialized on this node; the trim failure is flagged durably first. markCommitted on
        // success keeps the follower's later createStream short-circuiting (no re-publish).
        return StreamEntry.fromConfig(config,
                                      evictionListener,
                                      bytes -> reserveForGrowth(config, bytes),
                                      this::release,
                                      budgetFreedGeneration::get,
                                      partition -> shouldMaterialize(config.name(),
                                                                     partition),
                                      promisingLogs(),
                                      lastSealedOffset,
                                      hydrateTrimFailure(config),
                                      walAlarms)
                          .onSuccess(entry -> restoreVisible(config, entry))
                          .onSuccess(StreamEntry::markCommitted)
                          .onFailure(cause -> hydrationFailed(config, floorBytes, cause))
                          .or((StreamEntry) null);
    }

    /// Budget-deferred hydration (#265 increment 3, spec §6). The held floor does NOT fit the off-heap
    /// budget, so — replacing the former unconditional over-subscription — NO ring is built: the stream
    /// is created METADATA-ONLY (present in the catalog so the follower does not diverge from committed
    /// config, ZERO off-heap bytes reserved past the cap) with every held partition DEFERRED, exactly like
    /// the pre-membership case. Each materializes later through the single deferred-retry entry point
    /// ({@link #buildAndInstall}) — the reconcile hook or the owner-append safety valve — once budget
    /// frees. A named budget event goes to the exhaustion sink (WARN + `CREATE_FLOOR` event) and the
    /// deferral is visible in the hydration snapshot (`partitionsDeferred`). The entry is marked committed
    /// so the follower's later createStream still short-circuits.
    private StreamEntry deferHydration(StreamConfig config, long floorBytes) {
        reportHydrationDeferred(config, floorBytes);
        var entry = StreamEntry.metadataOnly(config);

        entry.markCommitted();

        return entry;
    }

    /// Emit the budget-deferred hydration signal (#265 increment 3, spec §6/§11): WARN + a `CREATE_FLOOR`
    /// exhaustion event so the deferral is operator-visible via the existing sink. Unlike the removed
    /// `oversubscribeFloor`, the floor is NEVER added past `maxTotalBytes` — the held partitions stay
    /// metadata-only until budget frees.
    @Contract
    private void reportHydrationDeferred(StreamConfig config, long floorBytes) {
        log.warn("Off-heap budget exhausted hydrating committed stream '{}' ({} parts): need {} floor bytes, {} available of {} — held partitions deferred metadata-only",
                 config.name(),
                 config.partitions(),
                 floorBytes,
                 availableBytes(),
                 maxTotalBytes);
        exhaustionSink.accept(Exhaustion.createFloor(config, floorBytes, availableBytes(), maxTotalBytes));
    }

    /// System-stream budget bypass (#265 increment 5, owner decision 2026-07-05): reserve `floorBytes`
    /// UNCONDITIONALLY — past the cap if need be — for a cluster-critical `system:*` stream, then emit a named
    /// {@link Exhaustion.Phase#SYSTEM_OVERSUBSCRIBE} WARN so the oversubscription is operator-visible. This is
    /// the DELIBERATE, scoped restoration of the old over-subscribe behavior FOR SYSTEM STREAMS ONLY (app
    /// streams still defer): cluster-critical streams must not defer behind app-stream budget pressure, and
    /// their footprint is bounded (few streams, full-cluster placement deliberate). A later release/destroy of
    /// the stream returns exactly these bytes (`release` is symmetric even past the cap).
    @Contract
    private void forceReserveForSystem(StreamConfig config, long floorBytes) {
        totalAllocatedBytes.addAndGet(floorBytes);
        log.warn("System stream '{}' oversubscribed off-heap budget by {} floor bytes ({} of {} now allocated) — system streams bypass budget-reject (owner decision 2026-07-05)",
                 config.name(),
                 floorBytes,
                 totalAllocatedBytes.get(),
                 maxTotalBytes);
        exhaustionSink.accept(Exhaustion.systemOversubscribe(config, floorBytes, availableBytes(), maxTotalBytes));
    }

    private static boolean isSystemStream(String streamName) {
        return streamName.startsWith(SYSTEM_STREAM_PREFIX);
    }

    @Contract
    /// The cause is the ring build's own — an off-heap allocation, a WAL open, a refused WAL recovery
    /// (#1345: `WalReplayMismatch`) or a failed trim at open (#1638 F6, flagged at [#trimFailedAtOpen]) — so it is
    /// carried, not narrated as an allocation failure.
    private void hydrationFailed(StreamConfig config, long floorBytes, Cause cause) {
        release(floorBytes);
        log.warn("Follower could not materialize committed stream '{}' — entry not created: {}",
                 config.name(),
                 cause.message());
    }

    /// Follower defense-in-depth (#265 increment 4, spec §7/§11): a COMMITTED config whose declared partition
    /// count is over the per-stream ceiling (committed before the guard existed, or a hand-edited config) does
    /// NOT reject the commit — a follower never diverges from committed cluster state. It emits a named
    /// `CommittedConfigOverCeiling` signal through the EXISTING exhaustion/event sink (operator-visible, with
    /// its own `(stream, CONFIG_OVER_CEILING)` throttle bucket) and surfaces as the snapshot's
    /// `configOverCeilingStreams` count + the per-stream `overCeiling` flag. Materialization still proceeds
    /// under the budget machinery (increments 2-3), which is the memory backstop — the guard is admission
    /// control, the budget is enforcement. NO early return.
    @Contract
    private void reportOverCeilingIfViolating(StreamConfig config) {
        if (config.partitions() > MAX_PARTITIONS_PER_STREAM_CEILING) {
            log.warn("Committed stream '{}' declares {} partitions, over the per-stream ceiling of {} — materializing under the budget backstop",
                     config.name(),
                     config.partitions(),
                     MAX_PARTITIONS_PER_STREAM_CEILING);
            exhaustionSink.accept(Exhaustion.overCeiling(config));
        }
    }

    /// Owner-side forwarded-publish entry (write-forward race fix). A metadata-only node auto-creates +
    /// commits a stream's `StreamConfigKey` and forwards the FIRST publish to the HRW owner IMMEDIATELY, so
    /// this owner's KV apply of that config can lag the forward — a plain {@link #publishLocal} then fails
    /// `StreamNotFound` for a stream that genuinely exists cluster-wide. This recovers ONLY that race: on
    /// `StreamNotFound` it lazily materializes from the LOCALLY-VISIBLE committed `StreamConfigKey`
    /// (preserving the committed RF) and retries the append ONCE; if the committed config is not yet visible
    /// on this node it returns the RETRYABLE {@link StreamError.StreamConfigNotYetVisible} so the forwarder
    /// backs off and retries rather than surfacing a spurious permanent failure. Any OTHER `publishLocal`
    /// failure (event too large, partition out of range, a genuine non-owner `PARTITION_NOT_LOCAL`, a stale
    /// epoch) propagates UNCHANGED — no lazy create, no retry. `minAcks` is the #1236 replica floor, checked
    /// through {@link #publishLocalAtFloor} — AFTER the owner admission, so a forward that lands on a
    /// non-owner is answered with the retryable [StreamError.NotOwnerAppend], never with a
    /// `NOT_ENOUGH_REPLICAS` about replication this node does not own. The caller reads `minAcks` from the
    /// stream it knows; on the lazy-materialization path that stream was unknown (a confirmation factor of 0), so the
    /// retry takes its floor from the committed config it materializes from (#1290 review M1).
    ///
    /// The owner re-checks the stream's consistency ({@link #ensureWritableConsistency}, #1262) on BOTH
    /// attempts — the first append and the post-materialize retry — rather than trusting the forwarder to
    /// have refused: a STRONG or UNKNOWN stream is never appended here as EVENTUAL.
    ///
    /// #2952: the answer is a promise and nothing on this path waits on the calling thread for a commit or an fsync; that
    /// thread is the transport's event loop ([org.pragmatica.aether.stream.forward.StreamForwardHandler#onPublishForward]): the lazy materialization's
    /// bounded commit wait is composed ([#materializeForPublish]), and the owner append resolves on its group-commit
    /// fsync ([#durablePublish]) instead of awaiting it.
    public Promise<Long> publishForwarded(String streamName,
                                          int partition,
                                          byte[] payload,
                                          long timestamp,
                                          int minAcks) {
        return publishForwarded(streamName, partition, payload, timestamp, minAcks, false);
    }

    /// `systemWriter` is true only for a publish that the sending node's own system publisher forwarded (#1338): the
    /// owner refuses a forwarded write to a `system:` stream without it, so the origin-side check is not the only one.
    public Promise<Long> publishForwarded(String streamName,
                                          int partition,
                                          byte[] payload,
                                          long timestamp,
                                          int minAcks,
                                          boolean systemWriter) {
        return writableAppend(streamName, partition, payload, timestamp, minAcks, systemWriter).fold(result -> recoverForwardedPublish(result,
                                                                                                                                       streamName,
                                                                                                                                       partition,
                                                                                                                                       payload,
                                                                                                                                       timestamp,
                                                                                                                                       systemWriter));
    }

    private Promise<Long> recoverForwardedPublish(Result<Long> result,
                                                  String streamName,
                                                  int partition,
                                                  byte[] payload,
                                                  long timestamp,
                                                  boolean systemWriter) {
        return result.fold(cause -> cause instanceof StreamError.StreamNotFound
                                    ? materializeThenRetryPublish(streamName,
                                                                  partition,
                                                                  payload,
                                                                  timestamp,
                                                                  systemWriter)
                                    : cause.promise(),
                           Promise::success);
    }

    /// Lazily materialize from the locally-visible committed config, then retry the append once. When the
    /// committed config is not yet visible on this node the append cannot be recovered here, so the
    /// retryable {@link StreamError.StreamConfigNotYetVisible} is returned for the forwarder to back off on.
    private Promise<Long> materializeThenRetryPublish(String streamName,
                                                      int partition,
                                                      byte[] payload,
                                                      long timestamp,
                                                      boolean systemWriter) {
        return committedConfigSource.committedConfig(streamName)
                                    .fold(() -> new StreamError.StreamConfigNotYetVisible(streamName).promise(),
                                          config -> materializeThenPublish(config,
                                                                           streamName,
                                                                           partition,
                                                                           payload,
                                                                           timestamp,
                                                                           systemWriter));
    }

    /// The retry's replica floor is the committed config's own `CF - 1`: the caller's floor was read
    /// before the stream existed here and is therefore always 0 on this path.
    private Promise<Long> materializeThenPublish(StreamConfig config,
                                                 String streamName,
                                                 int partition,
                                                 byte[] payload,
                                                 long timestamp,
                                                 boolean systemWriter) {
        return materializeForPublish(config).flatMap(_ -> writableAppend(streamName,
                                                                         partition,
                                                                         payload,
                                                                         timestamp,
                                                                         config.confirmationFactor() - 1,
                                                                         systemWriter));
    }

    private Promise<Long> writableAppend(String streamName,
                                         int partition,
                                         byte[] payload,
                                         long timestamp,
                                         int minAcks,
                                         boolean systemWriter) {
        return ensureWritableConsistency(streamName).fold(Cause::promise,
                                                          _ -> durablePublish(streamName,
                                                                              partition,
                                                                              payload,
                                                                              timestamp,
                                                                              minAcks,
                                                                              systemWriter));
    }

    public Result<Long> publishLocal(String streamName, int partition, byte[] payload, long timestamp) {
        return publishLocal(streamName, partition, payload, timestamp, none(), NO_REPLICA_FLOOR, false);
    }

    /// Owner-local publish that also checks the replica floor (#1236) — `minAcks` in-sync peers must exist
    /// BEFORE the append, so a `NOT_ENOUGH_REPLICAS` refusal leaves nothing in the ring or the WAL. The
    /// floor runs AFTER the epoch fence and the owner admission (#1230/#1236 composition): the in-sync
    /// floor is the OWNER's replication state, so a non-owner is redirected ([StreamError.NotOwnerAppend])
    /// rather than answering `NOT_ENOUGH_REPLICAS` for a partition whose replication it does not own.
    public Result<Long> publishLocalAtFloor(String streamName,
                                            int partition,
                                            byte[] payload,
                                            long timestamp,
                                            int minAcks) {
        return publishLocalAtFloor(streamName, partition, payload, timestamp, minAcks, false);
    }

    /// The owner append of a system publisher passes `systemWriter = true` (#1338); every other caller is refused a
    /// `system:` stream here, at the one append, whatever checks ran before it.
    public Result<Long> publishLocalAtFloor(String streamName,
                                            int partition,
                                            byte[] payload,
                                            long timestamp,
                                            int minAcks,
                                            boolean systemWriter) {
        return publishLocal(streamName, partition, payload, timestamp, none(), minAcks, systemWriter);
    }

    /// Owner-local publish by a writer presenting the `presented` epoch it believes it owns under (#345 item 1d-ii). C-4110-1 (#4110):
    /// `presented` is a CLAIM, fenced against the partition high-water first, so a deposed writer presenting a stale epoch is
    /// told it is deposed ([StreamError.StaleEpochAppend]) before any other check. C-4110-1.am5: the owner gate runs next
    /// ([OwnerServeGate]), and `presented` must EQUAL the epoch it admitted under, or the append is refused with
    /// [StreamError.PresentedEpochNotAdmitted] and nothing is appended. The stamp is the gate's epoch, which then equals the
    /// claim; it is fenced again on that epoch and replicated carrying it, so every replica fences a deposed owner identically.
    ///
    /// Crash durability (streaming-persistence W3): when a per-partition WAL is configured the event's
    /// frame is written to that partition's [AppendLog] and the publish does NOT resolve as success
    /// until the frame is fsync-durable. A crash before the fsync loses the event AND fails the publish
    /// (the caller was never acked, so it retries) — only WAL-durable events ack. With no WAL configured
    /// this is a no-op gate and behavior is exactly as before.
    ///
    /// Ordering (#1231/#1232): offset assignment, the WAL frame write and the replication send run in the
    /// partition's ordered append section ([OffHeapRingBuffer#appendOrdered]), so concurrent publishers
    /// get distinct contiguous offsets, the WAL file is in offset order (recovery places records by it) and
    /// replicas receive events in offset order (their `fromOffset` check rejects anything else). Only the
    /// group-commit fsync is awaited after the section is released, so concurrent publishers still share
    /// fsyncs. A publish whose fsync then fails has already been replicated.
    ///
    /// Visibility (#1235): the appended event is NOT readable by consumers and wakes no push listener
    /// until it is durable here AND acknowledged by `confirmationFactor - 1` distinct peers ([#refreshVisible]).
    /// A failed frame write or fsync therefore never exposes the event, even when a peer acks it later.
    ///
    /// Owner admission (#1230): refused with [StreamError.NotOwnerAppend] when the committed owner of
    /// `(streamName, partition)` is another node — see [OwnerWriteAdmission]. It runs AFTER the fence on the presented epoch,
    /// so a deposed writer presenting a stale epoch is told it is deposed ([StreamError.StaleEpochAppend],
    /// permanent) rather than being redirected (`NotOwnerAppend`, transient); a current-epoch append from a
    /// live non-owner passes the fence and is refused here.
    public Result<Long> publishLocal(String streamName,
                                     int partition,
                                     byte[] payload,
                                     long timestamp,
                                     Epoch presented) {
        return ensureNotStale(streamName, partition, presented).flatMap(_ -> publishLocal(streamName,
                                                                                          partition,
                                                                                          payload,
                                                                                          timestamp,
                                                                                          some(presented),
                                                                                          NO_REPLICA_FLOOR,
                                                                                          false));
    }

    private Result<Long> publishLocal(String streamName,
                                      int partition,
                                      byte[] payload,
                                      long timestamp,
                                      Option<Epoch> claim,
                                      int minAcks,
                                      boolean systemWriter) {
        return ownerAppend(streamName, partition, payload, timestamp, claim, minAcks, systemWriter).flatMap(this::awaitDurable)
                          .onSuccess(offset -> ownerDurable(streamName, partition, offset))
                          .fold(cause -> handleDrop(cause, streamName, partition),
                                Result::success);
    }

    /// #2952: the forwarded publish's owner append — the same append, admission and drop handling as
    /// [#publishLocal], but the group-commit fsync is composed rather than awaited, so the transport's event loop
    /// that runs the forward never parks on it. The answer still resolves only once the frame is durable.
    private Promise<Long> durablePublish(String streamName,
                                         int partition,
                                         byte[] payload,
                                         long timestamp,
                                         int minAcks,
                                         boolean systemWriter) {
        return ownerAppend(streamName, partition, payload, timestamp, none(), minAcks, systemWriter).fold(cause -> handleDrop(cause,
                                                                                                                              streamName,
                                                                                                                              partition).async(),
                                                                                                          logged -> durableOffset(logged,
                                                                                                                                  streamName,
                                                                                                                                  partition));
    }

    /// The append's offset once its fsync resolves, marked durable here BEFORE the promise's dependents run
    /// ([Promise#withSuccess]), so visibility is recomputed before the publish is answered, as in [#publishLocal].
    private Promise<Long> durableOffset(LoggedAppend logged, String streamName, int partition) {
        return logged.durable()
                     .map(_ -> logged.offset())
                     .withSuccess(offset -> ownerDurable(streamName, partition, offset));
    }

    private Result<LoggedAppend> ownerAppend(String streamName,
                                             int partition,
                                             byte[] payload,
                                             long timestamp,
                                             Option<Epoch> claim,
                                             int minAcks,
                                             boolean systemWriter) {
        return StreamWriteRouter.systemWriteRefusal(streamName, systemWriter)
                                .<Result<LoggedAppend>> map(Cause::result)
                                .or(() -> admittedAppend(streamName, partition, payload, timestamp, claim, minAcks));
    }

    private Result<LoggedAppend> admittedAppend(String streamName,
                                                int partition,
                                                byte[] payload,
                                                long timestamp,
                                                Option<Epoch> claim,
                                                int minAcks) {
        return resolveWritableEntry(streamName).flatMap(entry -> stampedAppend(entry,
                                                                               streamName,
                                                                               partition,
                                                                               payload,
                                                                               timestamp,
                                                                               claim,
                                                                               minAcks));
    }

    /// C-4110-1 (#4110): the append stamps the epoch its owner gate returned ([#ownerStamp]) and no other read. C-4110-1.am5: a
    /// writer's `claim` must equal that epoch ([#claimHonoured]), so the stamp is the gate's epoch AND the caller's claim.
    private Result<LoggedAppend> stampedAppend(StreamEntry entry,
                                               String streamName,
                                               int partition,
                                               byte[] payload,
                                               long timestamp,
                                               Option<Epoch> claim,
                                               int minAcks) {
        return ownerStamp(streamName, partition).flatMap(admitted -> claimHonoured(streamName,
                                                                                   partition,
                                                                                   claim,
                                                                                   admitted))
                         .flatMap(ownerEpoch -> publishInSection(entry,
                                                                 streamName,
                                                                 partition,
                                                                 payload,
                                                                 timestamp,
                                                                 ownerEpoch,
                                                                 stampedAdmission(streamName,
                                                                                  partition,
                                                                                  minAcks,
                                                                                  ownerEpoch)));
    }

    /// The checks of an owner append admitted under `ownerEpoch`: the replica floor and the segment tier ([#ownerWriteRoom]),
    /// then the provenance of that epoch.
    /// C-4110-1.am5 (#4110): the epoch a writer presented, when it presented one, must EQUAL the epoch its owner gate admitted
    /// under; otherwise the append is refused with [StreamError.PresentedEpochNotAdmitted] and nothing is appended. The stale
    /// fence on the presented epoch ran first, so a deposed writer was already told [StreamError.StaleEpochAppend]. No claim
    /// (every append but the presented-epoch publish) passes the admitted epoch through.
    private static Result<Epoch> claimHonoured(String streamName, int partition, Option<Epoch> claim, Epoch admitted) {
        return claim.filter(presented -> !presented.equals(admitted))
                    .map(presented -> new StreamError.PresentedEpochNotAdmitted(streamName,
                                                                                partition,
                                                                                presented,
                                                                                admitted).<Epoch> result())
                    .or(() -> Result.success(admitted));
    }

    private Result<Unit> stampedAdmission(String streamName, int partition, int minAcks, Epoch ownerEpoch) {
        return ownerWriteRoom(streamName, partition, minAcks).flatMap(_ -> provenanceAdmits(streamName,
                                                                                            partition,
                                                                                            some(ownerEpoch)));
    }

    /// The owner's append at `offset` is durable — its group commit resolved, and group commit resolves in
    /// offset order, so the whole prefix is. Visibility is recomputed BEFORE the publish returns, so an
    /// owner-only (`confirmationFactor <= 1`) publisher can read its own write. A ring released in the
    /// meantime has no reader left to expose the event to, so its absence is ignored.
    @Contract
    private void ownerDurable(String streamName, int partition, long offset) {
        resolvePartitionBuffer(streamName, partition).onSuccess(ring -> ownerDurable(ring, streamName, partition, offset));
    }

    @Contract
    private void ownerDurable(OffHeapRingBuffer ring, String streamName, int partition, long offset) {
        ring.markDurable(offset);
        refreshVisible(ring, streamName, partition);
    }

    /// Owner-side ack observer (#1235). The replication manager runs it BEFORE it records the ack in the
    /// registry, so no waiter can be resolved — by an await or a registry read — before the event is
    /// visible. It runs a second time after the registry update; see [#refreshVisible] for why.
    @Contract
    private void onReplicaAck(ReplicationMessage.ReplicateAck ack) {
        resolvePartitionBuffer(ack.streamName(), ack.partition()).onSuccess(ring -> ackedVisible(ring, ack));
    }

    /// Reads the ack through the overlay, because this observer runs BEFORE the registry records it.
    @Contract
    private void ackedVisible(OffHeapRingBuffer ring, ReplicationMessage.ReplicateAck ack) {
        var confirmationFactor = confirmationFactorFor(ack.streamName());

        ownerAdvance(ack.streamName(),
                     ack.partition(),
                     confirmationFactor,
                     ring,
                     Math.min(ring.durableOffset(), replicationManager.replicatedThrough(ack, confirmationFactor - 1)));
    }

    /// A rebuilt ring's replayed WAL tail is durable and not visible ([StreamEntry#placeRecord], #1387); this
    /// restores `visible` to what the ack state supports, before the ring can be read. The production [ReplicaRegistry]
    /// persists no acks, so on an OWNER every peer is blind after a restart and the tail stays at
    /// the seed here; it rises when the owner's ownership activates (#3307, [#onOwnerActivated]; an unwired gate: at the first
    /// admission, [#admitAsOwner]) to the acked marker the owner recorded before the restart, when that marker is trusted
    /// (PR-2f), and otherwise when a live ack covers it. A stream with no peer
    /// barrier (`confirmationFactor <= 1`) sees the whole tail at once, as before. The seed is the sealed floor, or the acked marker below it (#1463, [StreamEntry#visibleSeed]).
    /// A REPLICA holds its recovered tail until it is verified against its owner ([#holdRecoveredTailUntilVerified]).
    ///
    /// PR-2f: OWNER and NONE are separate arms with the same rule. NONE -- the role unresolved -- must not expose more
    /// than the owner would, and it never reads the acked marker: the marker can raise visible only on the
    /// owner path ([#restoreAckedMarker]: activation, lease regained, admission), which re-checks the OWNER role when it runs (know `6665558916`, S1/S5), never here at the
    /// rebuild. The confirmation count is read from `config`, not [#confirmationFactorFor]: on a fresh create the entry is
    /// not in `streams` yet, and the lookup would report `0` -- no barrier -- and expose the tail.
    /// `state` is where the hold is recorded: the hydrating life's state while a hydrate builds the entry, the entry's own
    /// life's state when one partition materializes later (know `f7bc44d170`).
    @Contract
    private void restoreVisible(StreamConfig config,
                                int partition,
                                OffHeapRingBuffer ring,
                                Supplier<PartitionState> state) {
        switch (placementRoleSupplier.roleFor(config.name(), partition)) {
            case REPLICA -> holdRecoveredTailUntilVerified(state, partition, ring);
            case OWNER -> ownerAdvance(config.name(),
                                       partition,
                                       config.confirmationFactor(),
                                       ring,
                                       replicaAckedBound(config, partition, ring));
            case NONE -> ownerAdvance(config.name(),
                                      partition,
                                      config.confirmationFactor(),
                                      ring,
                                      replicaAckedBound(config, partition, ring));
        }

        ring.addAppendListener(visible -> announceVisible(config.name(), partition, visible));
        ring.addTruncationListener(keepThrough -> partitionLogEvents.truncated(config.name(), partition, keepThrough));
    }

    /// `min(durable, replicatedThrough(CF - 1))`: what the live replica acks support, the restore rule of the OWNER and NONE
    /// arms of [#restoreVisible].
    private long replicaAckedBound(StreamConfig config, int partition, OffHeapRingBuffer ring) {
        return Math.min(ring.durableOffset(),
                        replicationManager.replicatedThrough(config.name(), partition, config.confirmationFactor() - 1));
    }

    /// #2087: the owner's visible position moved: tell the replicas. Runs on the ring's serial notifier -- never under
    /// the append lock, never on a publisher's thread -- and the notifier coalesces advances, so a burst of acks is one
    /// message per drain, not one per ack. Whether anything is sent is [#announceMark]'s gate alone.
    @Contract
    private void announceVisible(String streamName, int partition, long visible) {
        announceMark(streamName, partition, visible);
    }

    /// #3307 (F-a3, F-c1): the ONE place an owner's mark leaves this node; every announcement -- a visible position, the
    /// empty log's `-1` -- passes through here, and nothing else in this class sends one. A node that is not this partition's
    /// owner announces nothing. Nor does an owner for which [#ownerRoleHolds] does not hold, the predicate that lets it
    /// advance visible as owner:
    ///
    /// - #2981 step 2 (design §2.2 check 3, F-1a-6): a lease that is not valid now (confirmation factor 1 and a manager with
    ///   both lease seams unwired excepted); its local `committed` event is visibility too and pauses with it. The tick
    ///   ([#repeatVisible]) announces again once a renewal lands.
    /// - an ownership that has not activated. A replica that heard a mark of ANY value from a not-yet-activated owner -- the
    ///   empty log's `-1` included, which replaces a lagging replica's mark under the new epoch ([#newerMark]) -- would read
    ///   itself caught up ([#replicaStaleness]) and serve its own stale copy for as long as activation stays blocked;
    ///   hearing nothing, it forwards. A never-written partition's `-1` is only delayed: its owner activates with no demand
    ///   through the committed-record hook (`OwnerActivation.onCommittedOwnership`, #2682).
    ///
    /// A `-1` commits nothing, so the partition log is told nothing for it.
    @Contract
    private void announceMark(String streamName, int partition, long mark) {
        if (placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER) {
            ownerRoleEpoch(streamName, partition, confirmationFactorFor(streamName)).onPresent(epoch -> sendMark(streamName,
                                                                                                                 partition,
                                                                                                                 mark,
                                                                                                                 epoch));
        }
    }

    /// C-4110-1 (#4110): the mark is announced under `ownerEpoch`, the epoch of the ONE owner record the gate read
    /// ([#ownerRoleEpoch]); nothing here reads the epoch again, so a record replaced after the gate cannot lend its newer epoch
    /// to a mark gated under the older one (#3325).
    @Contract
    private void sendMark(String streamName, int partition, long mark, Epoch ownerEpoch) {
        if (mark >= 0) {
            partitionLogEvents.committed(streamName, partition, mark);
        }

        replicationManager.announceCommitted(streamName, partition, mark, ownerEpoch);
    }

    /// #2087: repeat the visible position of every partition this node owns, on the owner's tick. A replica that missed
    /// an announcement stays BEHIND, never ahead, and this closes the gap: after the last ack a replica's visible
    /// position lags the owner's by at most one tick interval plus one message delivery. Cost: one small message per
    /// owned partition per replica per tick, independent of the publish rate.
    ///
    /// PR-2f: the same tick records the owner's visible position as the partition log's acked marker
    /// ([#recordAckedMarker]), at most one small unforced rename per owned partition per tick, and only when visible moved.
    @Contract
    public void repeatVisible() {
        materializedHeads().forEach(head -> resolvePartitionBuffer(head.streamName(), head.partition()).onSuccess(ring -> repeatVisible(head,
                                                                                                                                        ring)));
    }

    @Contract
    private void repeatVisible(PartitionHead head, OffHeapRingBuffer ring) {
        if (ring.visibleOffset() >= 0) {
            announceVisible(head.streamName(), head.partition(), ring.visibleOffset());
        } else if (ring.durableOffset() < 0) {
            announceEmptyLog(head.streamName(), head.partition());
        }

        recordAckedMarker(head.streamName(), head.partition(), ring);
    }

    /// PR-2f S2 (know `e10cf838c9`): an owner whose log holds nothing reports `-1` to its replicas, so they stop forwarding
    /// reads of a never-written partition after one tick ([#replicaStaleness]). Only an EMPTY log: an owner holding records
    /// below its visible position may be waiting for its activation to raise it from the marker, and a `-1` from it would
    /// tell its replicas that nothing is acknowledged. Nothing is committed, so the partition log is told nothing. #3307
    /// (F-c1): and only from an ACTIVATED owner, [#announceMark]'s gate; a never-written partition's owner activates with no
    /// demand (`OwnerActivation.onCommittedOwnership`), so its replicas stop forwarding one tick after that activation.
    @Contract
    private void announceEmptyLog(String streamName, int partition) {
        announceMark(streamName, partition, -1L);
    }

    /// PR-2f (I-05): on the OWNER, write its visible position to the partition log's acked marker -- a no-op unless visible
    /// moved past the last marker (or past the visible position the ring was seeded at). A node that is not the owner
    /// writes nothing: a replica's visible position is not the owner's acknowledgement state.
    ///
    /// FER (degrade forward): a failed write is a WARN and is otherwise ignored. The marker is an optimisation; without
    /// the advance it would have recorded, a restart waits for replica re-acks of those records, bounded as before the
    /// marker existed. Nothing is retried here -- the next tick writes again if visible is still ahead.
    @Contract
    private void recordAckedMarker(String streamName, int partition, OffHeapRingBuffer ring) {
        if (placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER) {
            walFor(streamName, partition).onPresent(wal -> wal.recordAckedMarker(ring.visibleOffset())
                                                              .onFailure(cause -> log.warn("Stream {} partition {}: the acked marker was not written (a restart waits for replica re-acks of the records it would have covered): {}",
                                                                                           streamName,
                                                                                           partition,
                                                                                           cause.message())));
        }
    }

    /// PR-2f: the tick's marker write for every materialized partition, run by [#close] before the logs close, so a graceful
    /// stop restarts with the acked marker it had (a kill loses at most the last tick's advance).
    @Contract
    private void flushAckedMarkers() {
        materializedHeads().forEach(head -> resolvePartitionBuffer(head.streamName(), head.partition()).onSuccess(ring -> recordAckedMarker(head.streamName(),
                                                                                                                                            head.partition(),
                                                                                                                                            ring)));
    }

    /// #2087: the owner told this replica how far its visible position reaches. Ignored on the owner itself (it is the
    /// authority, not a follower) and for an older epoch than the one already recorded.
    @Contract
    public void commitAdvanced(String streamName, int partition, long through, Epoch ownerEpoch) {
        if (placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER) {
            return;
        }

        standing(streamName).replicaCommitted()
                .merge(partition,
                       CommittedMark.announced(ownerEpoch, through),
                       StreamPartitionManager::newerMark);
        resolvePartitionBuffer(streamName, partition).onSuccess(ring -> exposeReplicaCommitted(streamName,
                                                                                               partition,
                                                                                               ring));
        partitionLogEvents.committed(streamName, partition, committedMarkThrough(streamName, partition));
        logAnnouncedMark(streamName, partition, through, ownerEpoch);
    }

    /// #3307: what [#replicaStaleness] decides from -- the announced mark, its epoch and this copy's visible position.
    /// DEBUG only: it runs once per announcement. Positions and epochs only, no payload.
    @Contract
    private void logAnnouncedMark(String streamName, int partition, long through, Epoch ownerEpoch) {
        log.debug("Stream {} partition {}: owner announced committed mark {} (epoch {}), local visible {}",
                  streamName,
                  partition,
                  through,
                  ownerEpoch,
                  localVisible(streamName, partition));
    }

    /// #2590 P1: how far this node knows `(streamName, partition)` to be committed. On the owner it is the ring's visible
    /// position (fsync-durable here and acknowledged by the confirmation peers); on any other node it is the position the
    /// committed owner announced (#2087), which may run ahead of what this node holds. `-1` when nothing is.
    public long committedThrough(String streamName, int partition) {
        return placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER
               ? resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::visibleOffset)
                                       .or(-1L)
               : committedMarkThrough(streamName, partition);
    }

    /// PR-2f S2 (owner ruling `ab33af11c6`, mechanism `e10cf838c9`): what a GOVERNOR read of `(streamName, partition)` may make
    /// of this node's ring, and, when it must go to the owner instead, why. `CURRENT` on the owner. Elsewhere `BEHIND` while no
    /// owner has announced anything in this node's life (after a restart the owner raises visible from its acked marker when its
    /// ownership activates, #3307); otherwise [#stalenessUnder] the mark last announced.
    public ReplicaStaleness replicaStaleness(String streamName, int partition) {
        if (placementRoleSupplier.roleFor(streamName, partition) == Role.OWNER) {
            return ReplicaStaleness.CURRENT;
        }

        return existingStanding(streamName).flatMap(standing -> option(standing.replicaCommitted().get(partition)))
                               .flatMap(mark -> mark.announcedUnder()
                                                    .map(announcedUnder -> stalenessUnder(streamName,
                                                                                          partition,
                                                                                          mark,
                                                                                          announcedUnder)))
                               .or(ReplicaStaleness.BEHIND);
    }

    /// `VOID_OWNER_MARK` while the mark belongs to an owner life that has ended ([#markVoidedByOwnerChange], #3325); `BEHIND`
    /// while this ring's visible position is below the announced one (a lagging copy, or a recovered tail still held until
    /// verified).
    private ReplicaStaleness stalenessUnder(String streamName,
                                            int partition,
                                            CommittedMark mark,
                                            Epoch announcedUnder) {
        if (markVoidedByOwnerChange(streamName, partition, mark, announcedUnder)) {
            return ReplicaStaleness.VOID_OWNER_MARK;
        }

        return localVisible(streamName, partition) < mark.through()
               ? ReplicaStaleness.BEHIND
               : ReplicaStaleness.CURRENT;
    }

    /// #3325 (ruling, issue comment): the mark an owner announced is that owner life's. Once a later life is known here -- the
    /// committed ownership epoch, or the epoch of a batch this copy took, is strictly after the epoch the mark was announced
    /// under -- the arc changed owner, and the new owner announces nothing until it holds the role, a valid lease and an
    /// activated ownership ([#announceMark]); the old mark then bounds nothing this copy may serve. A mark under an epoch this
    /// node has not yet applied (the owner's view runs ahead of this node's) is the newer life's and stands. The same read
    /// serves persistent and in-memory streams: the mark is not tied to a WAL.
    private boolean markVoidedByOwnerChange(String streamName,
                                            int partition,
                                            CommittedMark mark,
                                            Epoch announcedUnder) {
        return mark.epoch()
                   .isStrictlyAfter(announcedUnder) || ownerEpochSource.currentOwnerEpoch(streamName, partition)
                                                                       .isStrictlyAfter(announcedUnder);
    }

    private long localVisible(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::visibleOffset)
                                     .or(-1L);
    }

    /// A batch landed under `epoch`: the owner of that epoch is the one this replica now follows, so a position reported
    /// under an OLDER epoch -- a deposed owner's, still in flight -- must be refused from here on (#2087). The recorded
    /// position carries over, with the epoch that announced it: what was acknowledged under the earlier lineage stays
    /// acknowledged, and the mark stays the ended life's until the owner of `epoch` announces its own (#3325).
    @Contract
    private void noteBatchEpoch(String streamName, int partition, Epoch epoch) {
        standing(streamName).replicaCommitted()
                .merge(partition,
                       CommittedMark.openedByBatch(epoch),
                       (known, batch) -> batch.epoch()
                                              .isStrictlyAfter(known.epoch())
                                         ? known.carriedInto(batch.epoch())
                                         : known);
    }

    private static CommittedMark newerMark(CommittedMark known, CommittedMark reported) {
        if (reported.epoch().isStrictlyAfter(known.epoch())) {
            return reported;
        }

        return reported.epoch()
                       .equals(known.epoch())
               ? CommittedMark.announced(known.epoch(),
                                         Math.max(known.through(), reported.through()))
               : known;
    }

    private long committedMarkThrough(String streamName, int partition) {
        return existingStanding(streamName).flatMap(standing -> option(standing.replicaCommitted().get(partition)))
                               .map(CommittedMark::through)
                               .or(-1L);
    }

    /// A replica's visible position: what it holds durably, no further than the owner has reported visible, and not
    /// into a tail it has not compared with the committed owner ([PartitionState.Standing#unverifiedReplicas]). The epoch trust
    /// ([#unverifiedFrom]) stays where it was, at the read ([#servedIfVerified]): it is evaluated lazily at the first read
    /// after the committed epoch advances, and evaluating it here, on the append path, would fix its answer earlier.
    @Contract
    private void exposeReplicaCommitted(String streamName, int partition, OffHeapRingBuffer ring) {
        var limit = Math.min(ring.durableOffset(), committedMarkThrough(streamName, partition));

        ring.advanceVisible(unverifiedLimit(streamName, partition, limit));
    }

    /// `limit`, lowered to the verified prefix while the copy's recovered tail is unverified.
    private long unverifiedLimit(String streamName, int partition, long limit) {
        return existingStanding(streamName).filter(standing -> standing.unverifiedReplicas()
                                                                       .contains(partition))
                               .map(standing -> Math.min(limit,
                                                         standing.verifiedPrefix().getOrDefault(partition, -1L)))
                               .or(limit);
    }

    /// A REPLICA that recovered a tail keeps it invisible until [#markVerified] (#1730 phase 2): before, "its OWN
    /// durability" made the whole recovered tail visible at once, including the unacknowledged records of an ex-owner.
    /// A copy that recovered nothing has nothing to verify.
    @Contract
    private void holdRecoveredTailUntilVerified(Supplier<PartitionState> state, int partition, OffHeapRingBuffer ring) {
        if (ring.durableOffset() >= 0) {
            state.get().standing().unverifiedReplicas().add(partition);
        }
    }

    /// This copy has been compared with its committed owner through `offset` (#1730 phase 2): that prefix, as far as it
    /// is durable here, becomes visible. When `offset` reaches the head everything held is verified and later appends
    /// extend visibility as they always did; below the head the copy stays unverified and its own appends do not
    /// extend it.
    @Contract
    public void markVerified(String streamName, int partition, long offset) {
        resolvePartitionBuffer(streamName, partition).onSuccess(ring -> exposeVerified(streamName,
                                                                                       partition,
                                                                                       ring,
                                                                                       offset));
    }

    private void exposeVerified(String streamName, int partition, OffHeapRingBuffer ring, long offset) {
        var standing = standing(streamName);
        var replica = placementRoleSupplier.roleFor(streamName, partition) == Role.REPLICA;

        standing.verifiedPrefix().merge(partition, offset, Math::max);
        if (replica) {
            exposeReplicaCommitted(streamName, partition, ring);
        } else {
            ownerAdvance(streamName,
                         partition,
                         confirmationFactorFor(streamName),
                         ring,
                         Math.min(Math.min(offset, ring.durableOffset()),
                                  peerAcknowledgedThrough(streamName, partition)));
        }

        if (offset >= ring.headOffset()) {
            standing.unverifiedReplicas().remove(partition);
            standing.verifiedPrefix().remove(partition);
        }
    }

    @Contract
    private void restoreVisible(StreamConfig config, StreamEntry entry) {
        entry.materialized()
             .forEach((partition, materialized) -> {
                          restoreVisible(config,
                                         partition,
                                         materialized.ring(),
                                         hydratingState(config));
                          reportInterruptedRepair(config.name(),
                                                  partition,
                                                  materialized.wal());
                      });
    }

    /// visible = min(durable, the highest offset `confirmationFactor - 1` distinct peers have acknowledged).
    /// Both inputs cover a contiguous prefix — group commit resolves in offset order, and a replica acks
    /// only its verified contiguous run (#260) — so the minimum is a prefix too. No advance is lost to a
    /// race between the fsync path and the ack path. The fsync path writes `durable` and then reads the
    /// registry. The ack's second observer call runs after the registry write and then reads `durable`.
    /// Both are volatile accesses, so at least one of the two sees both inputs.
    @Contract
    private void refreshVisible(OffHeapRingBuffer ring, String streamName, int partition) {
        ownerAdvance(streamName,
                     partition,
                     confirmationFactorFor(streamName),
                     ring,
                     Math.min(ring.durableOffset(), peerAcknowledgedThrough(streamName, partition)));
    }

    /// #2981 step 2 (design §2.2 check 3, F-1a-3): the one owner-role visibility advance. Every non-replica site calls it, and
    /// nothing else in this class calls `advanceVisible` except it and the REPLICA arm [#exposeReplicaCommitted] (pinned by a
    /// structural test). It advances to `bound` while [#ownerRoleHolds]; otherwise only to the replica bound, `min(durable,
    /// committed mark)`, and never past `bound`: what a replica would show, which the owner that announced the mark put under
    /// its own lease. A lapse therefore pauses owner visibility; a renewal edge re-derives it ([#onLeaseRegained]). Returns
    /// whether the owner bound applied -- the one [#ownerRoleHolds] read that chose the advance -- so the marker restore
    /// takes the marker only on a raise that happened (#3307, [#settleMarker]); every other caller ignores it.
    private boolean ownerAdvance(String streamName,
                                 int partition,
                                 int confirmationFactor,
                                 OffHeapRingBuffer ring,
                                 long bound) {
        var holds = ownerRoleHolds(streamName, partition, confirmationFactor);

        ring.advanceVisible(holds
                            ? bound
                            : Math.min(bound,
                                       Math.min(ring.durableOffset(), committedMarkThrough(streamName, partition))));

        return holds;
    }

    /// Whether the owner's VISIBLE advance may run now: the lease is read FIRST (it reads the clock), then the applied record
    /// must name this node (present, no remote committed owner) and the node must be activated for it. Confirmation factor 1
    /// bypasses this role check (so does a manager with both the lease and the ownership-record seams unwired): at CF 1 the
    /// visible advance is not held back by the lease or by the role, which is harmless because `replicatedThrough` answers
    /// `Long.MAX_VALUE` for no required acks, so the bound is already durable on the owner. Appends and owner reads at CF 1 are
    /// NOT ungated: they pass the activation gate in [OwnerActivation#admit] (`ownerStamp`, `ownerRoleGate`), which at CF 1
    /// skips only the node lease. A half-wired manager fails closed (an unwired lease is never valid, an unwired record source
    /// holds none).
    private boolean ownerRoleHolds(String streamName, int partition, int confirmationFactor) {
        return ownerChecksBypassed(confirmationFactor) || ownerLease.valid() && activatedRecord(streamName, partition).isPresent();
    }

    /// C-4110-1 (#4110): [#ownerRoleHolds] as a snapshot, the epoch an action taken under the gate carries. When the checks
    /// apply it is the `ownerEpoch` of the record [#activatedRecord] read and judged, never a second read; when they are
    /// bypassed no record is read, and the epoch source is read once. Empty when the gate refuses.
    private Option<Epoch> ownerRoleEpoch(String streamName, int partition, int confirmationFactor) {
        if (ownerChecksBypassed(confirmationFactor)) {
            return some(ownerEpochSource.currentOwnerEpoch(streamName, partition));
        }

        return ownerLease.valid()
               ? activatedRecord(streamName, partition).map(StreamPartitionOwnershipValue::ownerEpoch)
               : Option.none();
    }

    private boolean ownerChecksBypassed(int confirmationFactor) {
        return confirmationFactor < 2 || ownerLease == OwnerLease.UNWIRED && ownershipRecords == OwnerActivation.OwnershipRecordSource.UNWIRED;
    }

    /// The committed owner record, read once, when it names this node activated: no remote committed owner and the activation
    /// holds. The record returned is the one judged.
    private Option<StreamPartitionOwnershipValue> activatedRecord(String streamName, int partition) {
        return ownershipRecords.committed(streamName, partition)
                               .filter(_ -> ownerWriteAdmission.remoteCommittedOwner(streamName, partition)
                                                               .isEmpty())
                               .filter(record -> ownerActivated.isActivated(streamName,
                                                                            partition,
                                                                            some(record)));
    }

    private long peerAcknowledgedThrough(String streamName, int partition) {
        return replicationManager.replicatedThrough(streamName, partition, confirmationFactorFor(streamName) - 1);
    }

    /// Frozen-ring drop handling (#1233). The ring reports [StreamError.General#EVENT_DROPPED] BEFORE the
    /// in-section [#logAndReplicate] callback runs, so a dropped event is never WAL-written or replicated. The drop
    /// FAILS the publish for any stream with durability semantics: `confirmationFactor >= 2`, a partition
    /// WAL, an entity keyspace log (`entity:`), or a durable-topic / DLQ stream (`topic:`) — the last two by
    /// name, so an RF=1 entity keyspace without a WAL can never ack a lost write. The refusal is counted in
    /// [#refusedPublishDropsSinceBoot] and logged. `StreamConfig` carries no explicit best-effort flag, so
    /// only the remaining app streams are best-effort: the drop is absorbed as FER (degrade forward — the
    /// event is lost, the stream keeps accepting), made observable by [#droppedEventsSinceBoot] and a WARN,
    /// and acked at the unchanged ring head, exactly the offset such a stream reported before this change.
    /// Every other failure propagates unchanged.
    private Result<Long> handleDrop(Cause cause, String streamName, int partition) {
        if (cause != StreamError.General.EVENT_DROPPED) {
            return cause.result();
        }

        return isBestEffort(streamName, partition)
               ? recordBestEffortDrop(streamName, partition)
               : refuseDurableDrop(cause, streamName, partition);
    }

    private boolean isBestEffort(String streamName, int partition) {
        return ! isDurableByName(streamName)
               && confirmationFactorFor(streamName) < 2
               && walFor(streamName, partition).isEmpty();
    }

    private static boolean isDurableByName(String streamName) {
        return streamName.startsWith(ENTITY_STREAM_PREFIX) || DurableTopicNames.isTopicStream(streamName);
    }

    private Result<Long> recordBestEffortDrop(String streamName, int partition) {
        var dropped = droppedEventsSinceBoot.incrementAndGet();

        log.warn("Dropped event on best-effort stream '{}' partition {}: larger than the frozen ring's allocation ({} dropped since boot)",
                 streamName,
                 partition,
                 dropped);

        return resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::headOffset);
    }

    private Result<Long> refuseDurableDrop(Cause cause, String streamName, int partition) {
        var refused = refusedPublishDropsSinceBoot.incrementAndGet();

        log.warn("Refused publish on durable stream '{}' partition {}: event larger than the frozen ring's allocation; the ring cannot grow until it is rebuilt with pool budget ({} refused since boot)",
                 streamName,
                 partition,
                 refused);

        return cause.result();
    }

    /// Truncations refused because they would cut below the visible offset of a confirmation-factor >= 2 partition (#2981), per refused
    /// attempt, since boot. The `refused` tag of `aether.stream.truncation.below_visible`.
    public long truncationRefusedBelowVisible() {
        return truncationRefusedBelowVisible.get();
    }

    /// Cuts below the visible offset that went through as a retraction (CF = 1 or non-durable), since boot. See [#truncationRefusedBelowVisible].
    public long truncationRetractedBelowVisible() {
        return truncationRetractedBelowVisible.get();
    }

    /// Events dropped since boot on best-effort streams because a frozen ring could not fit them (#1233).
    /// Drops on streams with durability semantics are not counted here — they fail the publish instead.
    public long droppedEventsSinceBoot() {
        return droppedEventsSinceBoot.get();
    }

    /// Owner publishes on durable streams refused since boot because a frozen ring could not fit the event
    /// (#1233) — the failing-class counterpart of [#droppedEventsSinceBoot].
    public long refusedPublishDropsSinceBoot() {
        return refusedPublishDropsSinceBoot.get();
    }

    /// Replicated appends refused since boot because this replica's frozen ring could not fit the event
    /// (#1233). Each one stalls the partition on this replica: the receive handler stops the batch there,
    /// backfill hits the same refusal and keeps the replica SYNCING, and an owner whose confirmation barrier
    /// needs this replica times out its publishes — until the ring is rebuilt with pool budget.
    public long refusedReplicaDropsSinceBoot() {
        return refusedReplicaDropsSinceBoot.get();
    }

    /// Replica partitions quarantined since boot (#1505 F2): each one held an entry that differs from the event its
    /// sender offered for that offset. A quarantined partition acks nothing at or past the divergent offset and is
    /// never promoted CAUGHT_UP on this node (see [#quarantinedAt]).
    public long quarantinedPartitionsSinceBoot() {
        return quarantinedPartitionsSinceBoot.get();
    }

    /// The lowest offset at which `(streamName, partition)` holds a divergent entry on this replica (#1505 F2), or
    /// [Option#none] when the partition is not quarantined.
    public Option<Long> quarantinedAt(String streamName, int partition) {
        return existingStanding(streamName).flatMap(standing -> option(standing.divergedAt().get(partition)));
    }

    /// The per-partition state of the live life of `streamName` ([StreamEntries#livePartitionState]), created on first use:
    /// what a writer reaches. A name with no life on this node gets a dead bucket, so its write is dropped (know `f7bc44d170`).
    private PartitionState partitionState(String streamName) {
        return entries.livePartitionState(streamName);
    }

    /// The state of `config`'s life, resolved when a write needs it ([StreamEntries#partitionState]).
    private Supplier<PartitionState> lifeState(StreamConfig config) {
        return () -> entries.partitionState(config.name(), config.incarnation());
    }

    /// The state a hydrate of `config`'s life records into ([StreamEntries#hydratingPartitionState]): the entry is not in
    /// `streams` yet, so the live incarnation is the hydrated config's.
    private Supplier<PartitionState> hydratingState(StreamConfig config) {
        return () -> entries.hydratingPartitionState(config.name(), config.incarnation());
    }

    private PartitionState.Standing standing(String streamName) {
        return partitionState(streamName).standing();
    }

    private PartitionState.RingScoped ringScoped(String streamName) {
        return partitionState(streamName).ringScoped();
    }

    private PartitionState.RepairEpisode repairEpisode(String streamName) {
        return partitionState(streamName).repairEpisode();
    }

    /// The standing state of `streamName` if any was recorded: what a reader reaches, so a lookup never creates state.
    private Option<PartitionState.Standing> existingStanding(String streamName) {
        return entries.existingPartitionState(streamName)
                      .map(PartitionState::standing);
    }

    private Option<PartitionState.RingScoped> existingRingScoped(String streamName) {
        return entries.existingPartitionState(streamName)
                      .map(PartitionState::ringScoped);
    }

    private Option<PartitionState.RepairEpisode> existingRepairEpisode(String streamName) {
        return entries.existingPartitionState(streamName)
                      .map(PartitionState::repairEpisode);
    }

    /// #2201 NT-23: the names of the per-partition rows (spec 5.1 rows 4-19) that hold an entry for `(streamName, partition)` on
    /// this node, for tests that pin what a removed, re-created or replaced stream carries over. Read-only.
    Set<String> heldPartitionRows(String streamName, int partition) {
        return entries.existingPartitionState(streamName)
                      .map(state -> state.heldRows(partition))
                      .or(Set.of());
    }

    /// #2201 A-14 (spec 5.1 target, bullet 4): the late-bound seams still at their default on this manager, in declaration
    /// order.
    public List<StreamSeam> unboundSeams() {
        return Arrays.stream(StreamSeam.values())
                     .filter(seam -> !boundSeams.contains(seam))
                     .toList();
    }

    /// #2201 A-14: how many safety-relevant seams ([StreamSeam#safetyRelevant]) are still at their default on a manager
    /// that keeps a WAL; `0` on one that keeps none, whose durability is not claimed in the first place. The value of the
    /// node gauge `aether.streams.seams.unbound.safety`.
    public int unboundSafetySeamCount() {
        return unboundSafetySeams().size();
    }

    /// #2201 D-01: how many partitions materialized on this node have a fail-stopped WAL; `0` from boot. The value of the node gauge
    /// `aether.streams.wal.failstopped`, read on scrape from the live map (no hot-path accounting). A partition that is released or
    /// re-materialized with a fresh WAL stops counting.
    public long failStoppedWalCount() {
        return streams.values()
                      .stream()
                      .flatMap(entry -> entry.materialized()
                                             .values()
                                             .stream())
                      .filter(partition -> partition.wal()
                                                    .map(AppendLog::failStopped)
                                                    .or(false))
                      .count();
    }

    /// #2201 A-14: the boot check. On a node configured with a WAL, every safety-relevant seam still at its default is named
    /// at ERROR: its default lets this node act as an owner, admit writes or release a ring with no committed state behind
    /// it. Logged once per call; the wiring calls it once, after it has bound every seam.
    @Contract
    public void reportUnboundSafetySeams() {
        var unbound = unboundSafetySeams();

        if (!unbound.isEmpty()) {
            log.error("Stream partition manager keeps a WAL but {} safety-relevant seam(s) are still at their permissive default: {}",
                      unbound.size(),
                      unbound);
        }
    }

    private List<StreamSeam> unboundSafetySeams() {
        return logs.isPresent()
               ? unboundSeams().stream()
                             .filter(StreamSeam::safetyRelevant)
                             .toList()
               : List.of();
    }

    /// The incarnation of the ring serving `(streamName, partition)` on this node, or [Option#none] when none is built
    /// (#1730 phase 2): an owner that re-activates with the SAME incarnation kept its offsets, one with another rebuilt
    /// them and may assign again what it assigned before.
    public Option<Long> ringIncarnation(String streamName, int partition) {
        return partitionBuffer(streamName, partition).map(OffHeapRingBuffer::incarnation);
    }

    /// This manager's quarantine record as the backfill orchestrator consumes it (#1505 F2/R3). Its promotion guard
    /// runs under [#quarantineLock], the same lock that records a divergence.
    public QuarantineView quarantineView() {
        return new ManagerQuarantineView();
    }

    /// What a repair of a quarantined replica removed: everything above `keptThrough`, which is `removed` events
    /// spanning `[firstRemoved, lastRemoved]`.
    public record TailCut(long keptThrough, long removed, long firstRemoved, long lastRemoved, Option<Epoch> epoch) {
        /// This cut and a LATER one of the same repair (a window step further back): one range `[firstRemoved, lastRemoved]`.
        TailCut then(TailCut next) {
            return new TailCut(Math.min(keptThrough, next.keptThrough),
                               removed + next.removed,
                               Math.min(firstRemoved, next.firstRemoved),
                               Math.max(lastRemoved, next.lastRemoved),
                               epoch.orElse(() -> next.epoch));
        }
    }

    /// Repairs a quarantined REPLICA copy by cutting its tail back to the last offset it shares with its sender
    /// (#1730 phase 2, KIP-101): the divergent entry sits at `quarantinedAt`, so every offset below it is kept and
    /// everything from it up is removed from the WAL, then the epoch history, then the ring, inside the ring's ordered
    /// section so no replicated append lands between. The quarantine is lifted in the same section (only if it is still
    /// the one this repair read, so a divergence recorded meanwhile at a lower offset is kept; a quarantine is always at
    /// an offset the ring holds, so a repair always removes at least that one). Nothing is quarantined: `none`. The CALLER decides that the sender is the committed owner of a later epoch and that this node is not
    /// the owner; this method never does.
    ///
    /// Refused, leaving the partition quarantined, when the cut lies below the ring's retained range
    /// ([StreamError.TruncateBelowRetained]): those offsets were evicted and possibly sealed, so the ring cannot
    /// vouch that they are gone.
    @Contract
    public Result<Option<TailCut>> repairDivergence(String streamName,
                                                    int partition,
                                                    QuarantineView.RepairAuthority authority) {
        var ref = new PartitionRef(streamName, partition);

        return quarantinedAt(streamName, partition).fold(() -> success(none()),
                                                         divergedAtOffset -> cutDivergentTail(streamName,
                                                                                              partition,
                                                                                              ref,
                                                                                              divergedAtOffset,
                                                                                              authority).map(Option::some));
    }

    private Result<TailCut> cutDivergentTail(String streamName,
                                             int partition,
                                             PartitionRef ref,
                                             long divergedAtOffset,
                                             QuarantineView.RepairAuthority authority) {
        var keep = divergedAtOffset - 1;

        return requireVouchingHistory(streamName, partition, divergedAtOffset).flatMap(_ -> requireAboveSealedFloor(streamName,
                                                                                                                    partition,
                                                                                                                    keep))
                                     .flatMap(_ -> resolvePartitionBuffer(streamName, partition))
                                     .flatMap(ring -> cutRing(streamName,
                                                              partition,
                                                              ref,
                                                              ring,
                                                              divergedAtOffset,
                                                              keep,
                                                              authority))
                                     .onSuccess(cut -> reportCut(streamName, partition, cut))
                                     .onSuccess(_ -> cutResumed(streamName, partition, ref))
                                     .onFailure(cause -> cutRefused(streamName, partition, ref, keep, cause));
    }

    /// The cut failed. A refusal for what the cut must do FIRST (the recovery segment, the truncation witness: typically a full or
    /// read-only volume) leaves the copy quarantined and is retried by the next repair; it would otherwise be visible only in the log, so
    /// it raises `stream-divergent-tail-cut-refused` once per distinct failure episode (partition and cause), and the cut that finally
    /// goes through raises `stream-divergent-tail-cut-resumed`. Any other failure is logged as before.
    @Contract
    private void cutRefused(String streamName, int partition, PartitionRef ref, long keep, Cause cause) {
        log.warn("Replica {}[{}] could not cut its divergent tail back to offset {}: {}",
                 streamName,
                 partition,
                 keep,
                 cause.message());
        if (cause instanceof StreamError.TruncateBelowVisible refused) {
            refusedBelowVisible(streamName, partition, refused);
        } else if (cause instanceof StreamError.RepairPreserveFailed || cause instanceof StreamError.RepairWitnessFailed) {
            synchronized (refusedCutOrder) {
                var previous = repairEpisode(streamName).refusedCuts().put(partition, cause.message());

                if (!cause.message().equals(previous)) {
                    refusalWindowHook.run();
                    OperatorWarnings.raise(log,
                                           operatorWarnings,
                                           OperatorWarningCode.STREAM_DIVERGENT_TAIL_CUT_REFUSED,
                                           streamName + "[" + partition + "]",
                                           "Replica {}[{}] cannot cut its divergent tail back to offset {}: {}. It stays quarantined with its records "
                                          + "untouched and the repair is retried; check the volume holding its WAL (full or read-only).",
                                           streamName,
                                           partition,
                                           keep,
                                           cause);
                }
            }
        }
    }

    /// The subject of a standing `stream-divergent-tail-cut-refused` is gone from this node (the replica was released, the stream
    /// destroyed or reaped): the warning is closed with the paired recovery so that no operator warning outlives its subject. The
    /// quarantine that went with the ring takes the obstacle with it; a node that hosts the partition again starts a new episode.
    @Contract
    private void closeRefusedCuts(String streamName, IntPredicate partitions, String reason) {
        existingRepairEpisode(streamName).onPresent(episode -> closeRefusedCuts(episode, streamName, partitions, reason));
    }

    @Contract
    private void closeRefusedCuts(PartitionState.RepairEpisode episode,
                                  String streamName,
                                  IntPredicate partitions,
                                  String reason) {
        refusedPartitions(episode, partitions).forEach(partition -> closeRefusedCut(episode,
                                                                                    new PartitionRef(streamName,
                                                                                                     partition),
                                                                                    reason));
    }

    private static List<Integer> refusedPartitions(PartitionState.RepairEpisode episode, IntPredicate partitions) {
        return episode.refusedCuts()
                      .keySet()
                      .stream()
                      .filter(partitions::test)
                      .toList();
    }

    @Contract
    private void closeRefusedCut(PartitionState.RepairEpisode episode, PartitionRef ref, String reason) {
        synchronized (refusedCutOrder) {
            var recorded = episode.refusedCuts().remove(ref.partition());

            if (recorded != null) {
                OperatorWarnings.raise(log,
                                       operatorWarnings,
                                       resumedCode(recorded),
                                       ref.streamName() + "[" + ref.partition() + "]",
                                       "Replica {}[{}]: the refused divergent-tail cut no longer stands -- {}.",
                                       ref.streamName(),
                                       ref.partition(),
                                       reason);
            }
        }
    }

    @Contract
    void cutResumed(String streamName, int partition, PartitionRef ref) {
        synchronized (refusedCutOrder) {
            var recorded = repairEpisode(streamName).refusedCuts().remove(partition);

            if (recorded != null) {
                OperatorWarnings.raise(log,
                                       operatorWarnings,
                                       resumedCode(recorded),
                                       streamName + "[" + partition + "]",
                                       "Replica {}[{}] cut its divergent tail back after the refusal that had stopped it; its records are preserved.",
                                       streamName,
                                       partition);
            }
        }
    }

    /// A divergence found by comparing owner-epoch provenance is established only when THIS copy's history can vouch for
    /// its records: a copy that holds records and no history (or a history that does not start at its base) compares
    /// unequal with every owner at offset 0, which is the absence of evidence, not a lineage split. Such a copy is not
    /// cut (it keeps the quarantine and the durable flag it always had); a copy without a WAL has no provenance and is
    /// judged by the records alone.
    private Result<Unit> requireVouchingHistory(String streamName, int partition, long divergedAtOffset) {
        return walFor(streamName, partition).map(_ -> provenanceOf(streamName, partition).flatMap(local -> vouches(local,
                                                                                                                   streamName,
                                                                                                                   partition,
                                                                                                                   divergedAtOffset)))
                     .or(Result.unitResult());
    }

    private static Result<Unit> vouches(LogProvenance local, String streamName, int partition, long divergedAtOffset) {
        return ProvenanceComparison.incompleteness(local).isPresent()
               ? new StreamError.DivergenceNotEstablished(streamName, partition, divergedAtOffset).<Unit> result()
               : Result.unitResult();
    }

    /// Offsets at or below the last sealed offset were durably sealed into segments: what this copy holds there is not a tail
    /// it may discard, so a divergence at or below the sealed floor is refused (the quarantine and the flag stand).
    /// The highest offset sealed history holds for the partition (`-1` for none). A cut is refused below it ([#requireAboveSealedFloor]), so no
    /// record at or below it can ever be cut.
    public long sealedFloor(String streamName, int partition) {
        return lastSealedOffset.lastSealedOffset(streamName, partition);
    }

    private Result<Unit> requireAboveSealedFloor(String streamName, int partition, long keep) {
        var floor = lastSealedOffset.lastSealedOffset(streamName, partition);

        return keep < floor
               ? new StreamError.TruncateBelowRetained(streamName, partition, keep, floor + 1L).<Unit> result()
               : Result.unitResult();
    }

    private Result<TailCut> cutRing(String streamName,
                                    int partition,
                                    PartitionRef ref,
                                    OffHeapRingBuffer ring,
                                    long divergedAtOffset,
                                    long keep,
                                    QuarantineView.RepairAuthority authority) {
        var wal = walFor(streamName, partition);
        var epoch = divergentEpoch(streamName, partition, divergedAtOffset);
        var wrote = new java.util.concurrent.atomic.AtomicBoolean(false);
        var preserved = new java.util.concurrent.atomic.AtomicReference<RecoverySegment.Preserved>();
        var retractedFrom = new AtomicLong(NOT_RETRACTED);

        cutWindowHook.run();
        var token = new Object();

        try {
            return ring.truncateSuffix(keep,
                                       () -> cutInsideSection(streamName,
                                                              partition,
                                                              divergedAtOffset,
                                                              keep,
                                                              authority,
                                                              wal,
                                                              ring,
                                                              epoch,
                                                              wrote,
                                                              preserved,
                                                              retractedFrom,
                                                              token),
                                       _ -> {
                                           forgetCutState(streamName, partition, ref, divergedAtOffset, keep);
                                           endCut(streamName, partition, token);
                                       })
                       .onFailure(_ -> {
                           if (wrote.get()) {
                               restoreWitness(streamName, partition, wal);
                           }
                       })
                       .onSuccess(_ -> option(preserved.get()).onPresent(segment -> reportPreserved(streamName,
                                                                                                    partition,
                                                                                                    segment)))
                       .onSuccess(_ -> reportRetraction(streamName,
                                                        partition,
                                                        keep,
                                                        retractedFrom.get()))
                       .map(removed -> new TailCut(keep, removed, keep + 1, keep + removed, epoch));
        } finally {
            // Every exit closes the cut's bracket (#2087): the cut refused, failed in the durable copy, failed to shrink the ring, or threw. A
            // generation left odd would refuse every entity read of the partition for good.
            endCut(streamName, partition, token);
        }
    }

    /// Test seam (#2086): runs just before the ring's ordered section is entered, i.e. at the point where the cut used to have read the
    /// head. The quarantine fence for replicated appends is enforced inside the ring's lock, so a replicated append cannot land here; only an append that
    /// does not pass that fence (an owner-local append) could. Even then the segment and the witness cover it, because the head is read INSIDE the section.
    private volatile Runnable cutWindowHook = () -> {};

    @Contract
    void cutWindowHook(Runnable hook) {
        this.cutWindowHook = hook;
    }

    /// What the cut does under the ring's append lock, in order: the authority check, the witness, the recovery segment, the WAL cut.
    /// The head is read HERE (#2086), under the lock, so an append that arrived between the repair's start and the lock (only an owner-local
    /// one can: the quarantine fence for replicated appends is enforced inside the lock) is in the witness and in the segment as it is in the cut.
    private Result<Unit> cutInsideSection(String streamName,
                                          int partition,
                                          long divergedAtOffset,
                                          long keep,
                                          QuarantineView.RepairAuthority authority,
                                          Option<AppendLog> wal,
                                          OffHeapRingBuffer ring,
                                          Option<Epoch> epoch,
                                          java.util.concurrent.atomic.AtomicBoolean wrote,
                                          java.util.concurrent.atomic.AtomicReference<RecoverySegment.Preserved> preserved,
                                          AtomicLong retractedFrom,
                                          Object token) {
        beginCut(streamName, partition, token);

        return cutSteps(streamName,
                        partition,
                        divergedAtOffset,
                        keep,
                        authority,
                        wal,
                        ring,
                        epoch,
                        wrote,
                        preserved,
                        retractedFrom);
    }

    private Result<Unit> cutSteps(String streamName,
                                  int partition,
                                  long divergedAtOffset,
                                  long keep,
                                  QuarantineView.RepairAuthority authority,
                                  Option<AppendLog> wal,
                                  OffHeapRingBuffer ring,
                                  Option<Epoch> epoch,
                                  java.util.concurrent.atomic.AtomicBoolean wrote,
                                  java.util.concurrent.atomic.AtomicReference<RecoverySegment.Preserved> preserved,
                                  AtomicLong retractedFrom) {
        var head = ring.headOffset();
        var prospective = new TailCut(keep, head - keep, keep + 1, head, epoch);

        return authorised(streamName, partition, divergedAtOffset, authority).flatMap(_ -> requireVisibleKept(streamName,
                                                                                                              partition,
                                                                                                              keep,
                                                                                                              ring,
                                                                                                              retractedFrom))
                         .flatMap(_ -> witnessBeforeCut(streamName, partition, wal, prospective))
                         .onSuccess(_ -> wrote.set(wal.isPresent()))
                         .flatMap(_ -> preserveBeforeCut(streamName, partition, wal, ring, prospective, preserved))
                         .flatMap(_ -> wal.map(appendLog -> appendLog.truncateSuffix(keep))
                                          .or(Result.unitResult()));
    }

    /// #2080, preserve before cut: a WAL copy writes the records this cut will remove to a recovery segment on its own volume BEFORE
    /// anything is removed, in the same ordered section as the cut (no replicated append lands between the read and the cut),
    /// right after the witness. A segment that cannot be made durable REFUSES the cut (typed, retriable; the copy stays quarantined
    /// and untouched, and the witness is restored), so a durable cut never exists without a durable copy of what it removed. A
    /// persistently failing volume therefore leaves no segment per retry; the one case that leaves a segment for a cut that did
    /// not happen is the WAL's own truncate failing after it, which keeps the records twice, never zero times. A copy with no WAL is
    /// ephemeral: nothing is on a volume to retain, and the cut proceeds as before.
    private Result<Unit> preserveBeforeCut(String streamName,
                                           int partition,
                                           Option<AppendLog> wal,
                                           OffHeapRingBuffer ring,
                                           TailCut prospective,
                                           java.util.concurrent.atomic.AtomicReference<RecoverySegment.Preserved> preserved) {
        return wal.map(appendLog -> RecoverySegment.write(appendLog,
                                                          streamName,
                                                          partition,
                                                          appendLog.epochHistory(),
                                                          ring::readAppended,
                                                          prospective.firstRemoved(),
                                                          prospective.lastRemoved(),
                                                          System.currentTimeMillis())
                                                   .onSuccess(preserved::set)
                                                   .onFailure(cause -> log.warn("Replica {}[{}] could not preserve the records its cut would remove: {}",
                                                                                streamName,
                                                                                partition,
                                                                                cause.message()))
                                                   .mapError(cause -> (Cause) new StreamError.RepairPreserveFailed(streamName,
                                                                                                                   partition,
                                                                                                                   cause.message()))
                                                   .map(_ -> Unit.unit()))
                  .or(Result.unitResult());
    }

    /// The cut is durable and its records are in the recovery segment: the operator is told which stream, partition and offsets
    /// left the live stream and where they are kept. Raised for every cut that removed records, whatever the confirmation factor.
    @Contract
    private void reportPreserved(String streamName, int partition, RecoverySegment.Preserved preserved) {
        OperatorWarnings.raise(log,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_DIVERGENT_TAIL_PRESERVED,
                               streamName + "[" + partition + "]@" + preserved.first() + "-" + preserved.last(),
                               "Replica {}[{}] cut offsets [{}, {}] ({} events) that diverged from its owner and kept them in recovery segment {}; "
                              + "the segment is never deleted automatically",
                               streamName,
                               partition,
                               preserved.first(),
                               preserved.last(),
                               preserved.records(),
                               preserved.file());
    }

    /// A WAL copy writes the witness of what this cut will discard BEFORE it discards it, in the same ordered section: if the
    /// witness cannot be made durable the cut is refused (typed, retriable; the copy stays quarantined), so a durable cut never
    /// exists without the only record of what it lost. The witness is the cut combined with those of the same repair so far.
    private Result<Unit> witnessBeforeCut(String streamName,
                                          int partition,
                                          Option<AppendLog> wal,
                                          TailCut prospective) {
        return wal.map(appendLog -> writeWitness(streamName,
                                                 partition,
                                                 appendLog,
                                                 option(repairEpisode(streamName).pendingCuts().get(partition)).map(earlier -> earlier.then(prospective))
                                                       .or(prospective)))
                  .or(Result.unitResult());
    }

    /// The cut did not happen after its witness was written: the witness returns to what it was (the pending cuts of this repair so
    /// far, or nothing), so a restart never reports a loss that did not occur.
    @Contract
    private void restoreWitness(String streamName, int partition, Option<AppendLog> wal) {
        wal.onPresent(appendLog -> option(repairEpisode(streamName).pendingCuts().get(partition)).onPresent(earlier -> writeWitness(streamName,
                                                                                                                                    partition,
                                                                                                                                    appendLog,
                                                                                                                                    earlier))
                                         .onEmpty(() -> dropPendingCut(appendLog)));
    }

    /// Sentinel of the retraction slot: this cut did not go below the visible offset.
    private static final long NOT_RETRACTED = -1L;

    /// #2981 step 2 (design 2.2 check 3): a cut below the ring's visible offset would retract records already served, and the next
    /// append would reuse their offsets. Evaluated inside the cut's ordered section, before the witness or anything else is written, so a
    /// refusal leaves the ring, the WAL, the witness and `visible` untouched. A confirmation-factor >= 2 partition REFUSES (the owner's
    /// lineage rule makes this cut unreachable: a defect, the quarantine stands); CF = 1 and non-durable partitions are outside that rule
    /// (a deposed owner's visible covers records the cluster never replicated), so the cut proceeds and is reported as a counted retraction.
    /// [guess G9] A manager whose placement role is still the unwired default ([#ALWAYS_OWNER]: every partition is OWNER, so `visible` equals
    /// `durable` whatever the owner announced) is not a replica that a repair can run on: the check is skipped there. Production wires the
    /// supplier in `StreamAssembly`; the divergent-tail fixtures that never wire it model a replica's repair on a manager that exposes its
    /// whole tail, which a wired replica (visible bounded by the owner's committed mark and the verified prefix) cannot be in.
    private Result<Unit> requireVisibleKept(String streamName,
                                            int partition,
                                            long keep,
                                            OffHeapRingBuffer ring,
                                            AtomicLong retractedFrom) {
        var visible = ring.visibleOffset();

        return keep >= visible || placementRoleSupplier == ALWAYS_OWNER
               ? Result.unitResult()
               : belowVisible(streamName, partition, keep, visible, retractedFrom);
    }

    private Result<Unit> belowVisible(String streamName,
                                      int partition,
                                      long keep,
                                      long visible,
                                      AtomicLong retractedFrom) {
        return confirmationFactorFor(streamName) >= 2
               ? new StreamError.TruncateBelowVisible(streamName, partition, keep, visible).<Unit> result()
               : Result.unitResult().onSuccess(_ -> retractedFrom.set(visible));
    }

    /// The cut went through below `visible` (CF = 1 or non-durable): counted as `retracted` and told to the operator at INFO.
    @Contract
    private void reportRetraction(String streamName, int partition, long keep, long visible) {
        if (visible != NOT_RETRACTED) {
            truncationRetractedBelowVisible.incrementAndGet();
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_TRUNCATION_RETRACTED,
                                   streamName + "[" + partition + "]",
                                   "Replica {}[{}] cut back to offset {} below its visible offset {}: records already served were retracted "
                                  + "(confirmation factor below 2, nothing acknowledged durably is lost).",
                                   streamName,
                                   partition,
                                   keep,
                                   visible);
        }
    }

    /// A truncation refused because it would cut below the visible offset (CF >= 2): counted per refused attempt, and raised as
    /// `stream-truncation-refused` once per distinct failure episode (same record-and-raise monitor as the other refused cuts), closed by
    /// `stream-truncation-quarantine-cleared` when the cut finally goes through or the partition's replica goes away.
    @Contract
    private void refusedBelowVisible(String streamName, int partition, StreamError.TruncateBelowVisible refused) {
        truncationRefusedBelowVisible.incrementAndGet();
        synchronized (refusedCutOrder) {
            var previous = repairEpisode(streamName).refusedCuts().put(partition, refused.message());

            if (!refused.message().equals(previous)) {
                refusalWindowHook.run();
                OperatorWarnings.raise(log,
                                       operatorWarnings,
                                       OperatorWarningCode.STREAM_TRUNCATION_REFUSED,
                                       streamName + "[" + partition + "]",
                                       "Replica {}[{}] refused a truncation back to offset {}: visible is {} and the stream has confirmation factor >= 2, "
                                      + "so this cut is unreachable by design (a defect). The partition stays quarantined with its records untouched.",
                                       streamName,
                                       partition,
                                       refused.keepThrough(),
                                       refused.visibleOffset());
            }
        }
    }

    /// The recovery code that closes a refused-cut episode whose recorded cause was `recorded`.
    private static OperatorWarningCode resumedCode(String recorded) {
        return StreamError.TruncateBelowVisible.describes(recorded)
               ? OperatorWarningCode.STREAM_TRUNCATION_QUARANTINE_CLEARED
               : OperatorWarningCode.STREAM_DIVERGENT_TAIL_CUT_RESUMED;
    }

    /// Evaluated inside the cut's ordered section, immediately before the first thing it removes: the committed owner that
    /// authorises the cut must still be the committed owner of a later epoch than the records about to go.
    private Result<Unit> authorised(String streamName,
                                    int partition,
                                    long divergedAtOffset,
                                    QuarantineView.RepairAuthority authority) {
        return authority.holds(divergentEpoch(streamName, partition, divergedAtOffset))
               ? Result.unitResult()
               : new StreamError.RepairNotAuthorized(streamName, partition, divergedAtOffset).<Unit> result();
    }

    /// The identity of the partition's log content, for anything derived from it (#2087 B4-cut): it changes when the ring is replaced (a
    /// re-created stream, a re-materialization) and across every cut, and it is ODD while a cut is in progress -- from before the ring
    /// shrinks until after -- so a view built, or checked, in that window never matches. A view is valid only if it was built under an EVEN
    /// value equal to the current one.
    public long cutGeneration(String streamName, int partition) {
        var cuts = existingStanding(streamName).map(standing -> standing.cutGenerations()
                                                                        .getOrDefault(partition, 0L))
                                   .or(0L);

        return resolvePartitionBuffer(streamName, partition).map(ring -> (ring.incarnation() << 24) + cuts)
                                     .or(-1L << 24);
    }

    /// A cut opens on the partition (#2087, [PartitionState.RingScoped#openCuts]) and its cut generation turns odd
    /// ([PartitionState.Standing#cutGenerations]): the single exit of the only suffix truncation
    /// ([OffHeapRingBuffer#truncateSuffix] through the divergent-tail repair) is [#endCut].
    @Contract
    void beginCut(String streamName, int partition, Object token) {
        var state = partitionState(streamName);

        state.ringScoped().openCuts().put(partition, token);
        state.standing()
             .cutGenerations()
             .compute(partition,
                      (_, count) -> count == null
                                    ? 1L
                                    : (count & 1L) == 1L
                                      ? count
                                      : count + 1L);
    }

    @Contract
    void endCut(String streamName, int partition, Object token) {
        var state = partitionState(streamName);

        if (state.ringScoped().openCuts().remove(partition, token)) {
            state.standing()
                 .cutGenerations()
                 .compute(partition,
                          (_, count) -> count == null
                                        ? 0L
                                        : (count & 1L) == 1L
                                          ? count + 1L
                                          : count);
        }
    }

    /// Runs inside the ring's ordered section, after the ring shrank: the quarantine this repair read is lifted, and
    /// the replicated write the durability barrier remembers is forgotten when it was above the cut -- a barrier that
    /// still pointed at it would expose, as durable and visible, offsets the cut removed.
    @Contract
    private void forgetCutState(String streamName, int partition, PartitionRef ref, long divergedAtOffset, long keep) {
        var standing = standing(streamName);

        synchronized (quarantineLock) {
            standing.divergedAt().remove(partition, divergedAtOffset);
            standing.provenanceMismatchAt().remove(partition);
        }
        // What remains is the prefix this copy shares with its sender: verified by construction.
        standing.unverifiedReplicas().remove(partition);
        standing.verifiedPrefix().remove(partition);
        // The owner's reported position above the cut described records that no longer exist here (#2087): what is appended
        // at those offsets next is the new lineage, visible only once the owner reports it.
        standing.replicaCommitted()
                .computeIfPresent(partition,
                                  (_, mark) -> mark.through() > keep
                                               ? mark.loweredTo(keep)
                                               : mark);
        standing.lastReplicatedWalWrite().computeIfPresent(partition,
                                                           (_, write) -> write.offset() > keep
                                                                         ? null
                                                                         : write);
    }

    /// A cut is routine for a stream that confirms with replicas (what it removed was never acknowledged: an
    /// acknowledgement needs every in-sync member, and the committed owner is one). With `confirmation_factor` 1 the
    /// acknowledgement was the old owner's alone, so the removed records may have been acknowledged and are lost: that
    /// is the stated acks=1 window, and the operator is told exactly which offsets.
    @Contract
    private void reportCut(String streamName, int partition, TailCut cut) {
        if (cut.removed() > 0) {
            var ref = new PartitionRef(streamName, partition);
            var pendingCuts = repairEpisode(streamName).pendingCuts();
            var first = !pendingCuts.containsKey(partition);

            pendingCuts.merge(partition, cut, TailCut::then);
            if (first) {
                scheduleUnsettledReport(streamName, partition, repairGeneration.incrementAndGet(), ref);
            }
        }
    }

    /// The witness of a cut: one small file beside the WAL, written atomically (temp file, fsync, rename, directory fsync) and
    /// removed when the report is made. A copy that restarts between the durable cut and the report finds it and reports at
    /// reopen; without it the loss would have no witness at all.
    /// The file is not written through the log, so it takes a permit of its own ([AppendLog#whilePermitted]).
    static Result<Unit> writeWitness(String streamName, int partition, AppendLog wal, TailCut cut) {
        return wal.whilePermitted("truncation witness beside " + wal.path(),
                                  () -> writeWitnessFile(streamName, partition, wal, cut));
    }

    private static Result<Unit> writeWitnessFile(String streamName, int partition, AppendLog wal, TailCut cut) {
        var epoch = cut.epoch().map(e -> e.incarnation() + " " + e.rabiaTerm() + " " + e.localCounter()).or("-");
        var file = pendingCutFile(wal);
        var temporary = file.resolveSibling(file.getFileName() + ".tmp");

        try {
            Files.writeString(temporary,
                              cut.keptThrough()
                             + " " + cut.removed()
                             + " " + cut.firstRemoved()
                             + " " + cut.lastRemoved()
                             + " " + epoch,
                              StandardOpenOption.CREATE,
                              StandardOpenOption.TRUNCATE_EXISTING,
                              StandardOpenOption.WRITE,
                              StandardOpenOption.SYNC);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);

            return syncDirectory(file.getParent()).fold(cause -> witnessFailed(streamName,
                                                                               partition,
                                                                               wal,
                                                                               cause.message()),
                                                        _ -> Result.unitResult());
        } catch (IOException | RuntimeException e) {
            return witnessFailed(streamName,
                                 partition,
                                 wal,
                                 String.valueOf(e.getMessage()));
        }
    }

    private static Result<Unit> witnessFailed(String streamName, int partition, AppendLog wal, String reason) {
        log.warn("Could not record the truncation witness beside {}: {}", wal.path(), reason);

        return new StreamError.RepairWitnessFailed(streamName, partition, reason).result();
    }

    static Result<Unit> syncDirectory(Path directory) {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);

            return Result.unitResult();
        } catch (IOException | RuntimeException e) {
            return DirectorySyncFailed.directorySyncFailed(String.valueOf(e.getMessage())).result();
        }
    }

    private static Path pendingCutFile(AppendLog wal) {
        return wal.path()
                  .resolveSibling(wal.path().getFileName() + ".pending-cut");
    }

    /// A partition reopened with a pending truncation record: the repair that made the cut never settled (the process died first).
    /// What it discarded is reported now, once, and the record removed.
    @Contract
    private void reportInterruptedRepair(String streamName, int partition, Option<AppendLog> wal) {
        wal.onPresent(appendLog -> readPendingCut(pendingCutFile(appendLog)).onPresent(cut -> {
            Runnable report = () -> {
                reportCut(streamName, partition, cut, confirmationFactorFor(streamName), false);
                dropPendingCut(appendLog);
            };

            raiseOrDefer(report);
        }));
    }

    private static Option<TailCut> readPendingCut(Path file) {
        if (!Files.exists(file)) {
            return Option.none();
        }

        try {
            var parts = Files.readString(file).trim().split(" ");
            var epoch = parts.length >= 7
                        ? Option.some(Epoch.epoch(Long.parseLong(parts[4]),
                                                  Long.parseLong(parts[5]),
                                                  Long.parseLong(parts[6])))
                        : Option.<Epoch> none();

            return Option.some(new TailCut(Long.parseLong(parts[0]),
                                           Long.parseLong(parts[1]),
                                           Long.parseLong(parts[2]),
                                           Long.parseLong(parts[3]),
                                           epoch));
        } catch (IOException | RuntimeException e) {
            return Option.some(new TailCut(-1L, 0L, -1L, -1L, Option.none()));
        }
    }

    /// FER (degrade forward): a record that cannot be removed is a WARN and stays, so the next reopen reports the same cut once
    /// more. A repeated report is the safe side of a lost one.
    @Contract
    private static void dropPendingCut(AppendLog wal) {
        deletePendingCut(wal).onFailure(cause -> log.warn("Could not remove the pending truncation record of {}: {}",
                                                          wal.path(),
                                                          cause.message()));
    }

    /// Under a permit of its own, as [#writeWitness].
    static Result<Unit> deletePendingCut(AppendLog wal) {
        return wal.whilePermitted("pending truncation record of " + wal.path(),
                                  () -> FileOps.deleteIfExists(pendingCutFile(wal)).mapToUnit());
    }

    /// The repair of `(streamName, partition)` is over: ONE report for everything it discarded, however many window steps it
    /// took (a divergence older than the compared window is cut back one window per run), carrying the final range
    /// `[cut + 1, localHead]`, the epoch of the discarded records when the copy's history names it, and that the writer's
    /// acknowledgement was the old owner's alone (`confirmation_factor` 1). With a factor of 2 or more nothing was acknowledged
    /// by the old owner alone and it is only logged.
    @Contract
    private void settleRepair(String streamName, int partition) {
        existingRepairEpisode(streamName).onPresent(episode -> settleRepairIn(episode, streamName, partition));
    }

    @Contract
    private void settleRepairIn(PartitionState.RepairEpisode episode, String streamName, int partition) {
        episode.repairGenerationOf().remove(partition);
        option(episode.pendingCuts().remove(partition)).onPresent(cut -> {
            var earlier = episode.reportedUnsettled()
                                 .remove(partition);

            if (earlier == null || cut.removed() > earlier.removed()) {
                reportCut(streamName, partition, cut, confirmationFactorFor(streamName), true);
            }

            walFor(streamName, partition).onPresent(StreamPartitionManager::dropPendingCut);
        });
    }

    /// The bound after which a durable cut whose repair has not settled is reported anyway, with the range known so far and
    /// `repairSettled=false`: the loss is real from the moment the cut is durable, and a repair that stalls (the owner unreachable,
    /// a window step refused) must not hide it. Late-bound; `AetherNode` derives it from the backfill redrive interval
    /// (`STREAM_BACKFILL_REDRIVE_INTERVAL`, 5 s) times 12, i.e. twelve redrive ticks, which is room for a stepped-back repair of
    /// several 1,024-record windows. None (the default for unit managers) reports only on settle or reopen.
    @Contract
    public void repairReportBound(TimeSpan bound) {
        this.repairReportBound = Option.some(bound);
        boundSeams.add(StreamSeam.REPAIR_REPORT_BOUND);
    }

    @Contract
    private void scheduleUnsettledReport(String streamName, int partition, long generation, PartitionRef ref) {
        repairEpisode(streamName).repairGenerationOf().put(partition, generation);
        repairReportBound.onPresent(bound -> lifetime.schedule(_ -> reportUnsettled(streamName, partition, generation),
                                                               bound));
    }

    /// Test seam (#3754): the scheduling seam of this manager's lifetime, so a test fires the scheduled bodies by hand.
    @Contract
    void schedulingSeam(OwnerLifetime.Seam seam) {
        lifetime = OwnerLifetime.ownerLifetime(seam);
    }

    /// Test seam (#3754): runs when an unsettled-report body has started, after the lifetime wrapper read the flag and before
    /// the body reaches the operator warning, the window in which [#close()] can end the lifetime under a body in flight.
    @Contract
    void beforeUnsettledReportProbe(Runnable probe) {
        beforeUnsettledReportProbe = probe;
    }

    @Contract
    private void reportUnsettled(String streamName, int partition, long generation) {
        beforeUnsettledReportProbe.run();
        existingRepairEpisode(streamName).onPresent(episode -> reportUnsettledIn(episode,
                                                                                 streamName,
                                                                                 partition,
                                                                                 generation));
    }

    @Contract
    private void reportUnsettledIn(PartitionState.RepairEpisode episode,
                                   String streamName,
                                   int partition,
                                   long generation) {
        option(episode.pendingCuts().get(partition)).filter(_ -> Long.valueOf(generation).equals(episode.repairGenerationOf()
                                                                                                        .get(partition)))
              .filter(_ -> !episode.reportedUnsettled()
                                   .containsKey(partition))
              .onPresent(cut -> {
                             episode.reportedUnsettled()
                                    .put(partition, cut);
                             reportCut(streamName,
                                       partition,
                                       cut,
                                       confirmationFactorFor(streamName),
                                       false);
                         });
    }

    private void reportCut(String streamName, int partition, TailCut cut, int confirmationFactor, boolean settled) {
        // #3754 (N): this node is the sole raiser of its own operator warning, and a stopped manager must not warn. The lifetime
        // wrapper only stops bodies that had not started when close() ran; a report already in flight re-reads the flag here,
        // immediately before the effect (after close() cleared `streams` the factor reads 0, which warns).
        if (lifetime.isEnded()) {
            return;
        }

        if (confirmationFactor <= 1) {
            var epoch = cut.epoch().map(Epoch::toString).or("unknown");
            var range = cut.firstRemoved() < 0
                        ? "an unknown range (the witness of the cut could not be read)"
                        : "[" + cut.firstRemoved() + ", " + cut.lastRemoved() + "] (" + cut.removed() + " events)";
            // The subject is the event identity: (partition, epoch, first cut offset, settled flag), so an unsettled report and the
            // settled one that follows it are two distinct events, at most two per truncation.
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_DIVERGENT_TAIL_TRUNCATED,
                                   streamName
                                  + "[" + partition
                                  + "]@" + epoch
                                  + "@" + cut.firstRemoved()
                                  + "#settled=" + settled,
                                   "Replica {}[{}] discarded offsets {} (epoch {}) that diverged from its owner; "
                                  + "ackedAtOwner=true: confirmation_factor is 1, so they may have been acknowledged by their writer "
                                  + "and are lost; repairSettled={}",
                                   streamName,
                                   partition,
                                   range,
                                   epoch,
                                   settled);

            return;
        }

        log.info("Replica {}[{}] cut its tail back to offset {}: {} unacknowledged events [{}, {}] diverged from its owner",
                 streamName,
                 partition,
                 cut.keptThrough(),
                 cut.removed(),
                 cut.firstRemoved(),
                 cut.lastRemoved());
    }

    /// The divergence found by provenance could not be repaired: it stays quarantined, so the durable flag says so. A divergence
    /// the repair resolves never gets here, so an ordinary failover raises no flag and blocks nothing.
    @Contract
    private void flagUnrepaired(String streamName, int partition) {
        existingStanding(streamName).flatMap(standing -> option(standing.provenanceMismatchAt().get(partition)))
                        .onPresent(offset -> raiseOnce(streamName,
                                                       partition,
                                                       PartitionRecoveryReasonKind.MARKED_DIVERGED,
                                                       "N13: this copy's owner-epoch provenance differs from its catch-up source's at offset " + offset
                                                      + " and the divergence could not be repaired"));
    }

    /// The epoch the records at and above `offset` on this copy were written under, from its owner-epoch history; none for a
    /// copy that keeps no log (and so no history) or whose history does not reach the offset.
    private Option<Epoch> divergentEpoch(String streamName, int partition, long offset) {
        return walFor(streamName, partition).flatMap(_ -> provenanceOf(streamName, partition).option())
                     .flatMap(local -> Option.from(local.history()
                                                        .stream()
                                                        .filter(entry -> entry.startOffset() <= offset)
                                                        .reduce((_, later) -> later)))
                     .map(entry -> entry.epoch()
                                        .rank());
    }

    private final class ManagerQuarantineView implements QuarantineView {
        @Override
        public Option<Long> quarantinedAt(String streamName, int partition) {
            return StreamPartitionManager.this.quarantinedAt(streamName, partition);
        }

        @Override
        public <T> Option<T> unlessQuarantined(String streamName, int partition, Supplier<T> promotion) {
            synchronized (quarantineLock) {
                return quarantinedAt(streamName, partition).fold(() -> some(promotion.get()), _ -> none());
            }
        }

        @Contract
        @Override
        public void verified(String streamName, int partition, long offset) {
            markVerified(streamName, partition, offset);
        }

        @Override
        public Result<Option<Long>> repair(String streamName, int partition, RepairAuthority authority) {
            return repairDivergence(streamName, partition, authority).map(cut -> cut.map(TailCut::keptThrough));
        }

        @Contract
        @Override
        public void verifiedForEpoch(String streamName, int partition, Epoch epoch) {
            markVerifiedForEpoch(streamName, partition, epoch);
        }

        @Override
        public Epoch committedEpoch(String streamName, int partition) {
            return ownerEpochSource.currentOwnerEpoch(streamName, partition);
        }

        @Override
        public boolean verifiedForCurrentEpoch(String streamName, int partition) {
            return replicaVerified(streamName, partition);
        }

        @Contract
        @Override
        public void repairSettled(String streamName, int partition) {
            settleRepair(streamName, partition);
        }

        @Contract
        @Override
        public void flagUnrepaired(String streamName, int partition) {
            StreamPartitionManager.this.flagUnrepaired(streamName, partition);
        }
    }

    /// C-4110-1 (#4110): the owner admission of an append and the ONLY source of the epoch it stamps -- a committed owner elsewhere
    /// answers [StreamError.NotOwnerAppend], the ring exists ([#ensureOwnerRing]), then the promotion gate's one committed read
    /// ([#admitAsOwner]) yields the epoch. C-4110-1.am3: a wired gate admitting with no record (`none`) is NOT an admission of an
    /// append: it is refused with the transient [StreamError.OwnerNotActivated] and nothing is stamped, never [Epoch#ZERO]. Only
    /// the unwired gate ([#admitUnwired]) admits with its single epoch-source read.
    private Result<Epoch> ownerStamp(String streamName, int partition) {
        return ownerWriteAdmission.remoteCommittedOwner(streamName, partition)
                                  .map(owner -> new StreamError.NotOwnerAppend(streamName, partition, owner).<Unit> result())
                                  .or(Result::unitResult)
                                  .flatMap(_ -> ensureOwnerRing(streamName, partition))
                                  .flatMap(_ -> admitAsOwner(streamName, partition))
                                  .flatMap(snapshot -> snapshot.toResult(new StreamError.OwnerNotActivated(streamName,
                                                                                                           partition)));
    }

    /// The room an admitted owner write needs, after [#ownerStamp]: the replica floor (#1236), then the segment tier (#1604).
    private Result<Unit> ownerWriteRoom(String streamName, int partition, int minAcks) {
        return ensureReplicaFloor(streamName, partition, minAcks).flatMap(_ -> ensureSegmentTierRoom());
    }

    /// The ring an owner write enters exists BEFORE the owner gate runs (#1873): the gate commits where the epoch begins, which is
    /// an offset of that ring, so it refuses a partition with no ring ([OwnerActivation.ActivationError#NO_RING]). The append
    /// path's own lazy materialization runs only after admission, so without this a write that raced ahead of the
    /// reconcile tick would be refused until the tick built the ring. Only the placement OWNER builds it here, exactly as the
    /// append's safety valve does.
    private Result<Unit> ensureOwnerRing(String streamName, int partition) {
        return option(streams.get(streamName)).toResult(new StreamError.StreamNotFound(streamName))
                     .flatMap(entry -> entry.ringFor(partition)
                                            .isPresent() || placementRoleSupplier.roleFor(streamName, partition) != Role.OWNER
                                       ? Result.unitResult()
                                       : resolveAppendTarget(streamName, partition, entry).mapToUnit());
    }

    /// #1604: refuse an owner write while the durable segment tier is at or above
    /// [SegmentTierPressure#REFUSE_AT] -- see [SegmentTierPressure] for why here and not on replicas.
    private Result<Unit> ensureSegmentTierRoom() {
        return segmentTierPressure.utilization() >= SegmentTierPressure.REFUSE_AT
               ? StreamError.General.SEGMENT_TIER_FULL.result()
               : Result.unitResult();
    }

    /// Bind the durable segment tier's pressure (#1604); the default reads none, so no write is refused.
    @Contract
    public void segmentTierPressure(SegmentTierPressure pressure) {
        this.segmentTierPressure = pressure;
        boundSeams.add(StreamSeam.SEGMENT_TIER_PRESSURE);
    }

    /// The owner-side pre-checks — epoch fence, then `admission` (owner admission and replica floor, #1230/#1236)
    /// — run BEFORE the partition's ordered section: they read committed state the section cannot make
    /// atomic with the append, and a refused write must neither take an offset nor hold the lock.
    ///
    /// #263: an admitted write then reserves its payload in the replication send budget, so a spent budget refuses it
    /// (`REPLICATION_BEHIND`) before it takes an offset; the reservation is released once the append returned, when the
    /// event, if appended, is already held by the replication batcher.
    private Result<LoggedAppend> publishInSection(StreamEntry entry,
                                                  String streamName,
                                                  int partition,
                                                  byte[] payload,
                                                  long timestamp,
                                                  Epoch ownerEpoch,
                                                  Result<Unit> admission) {
        var reservation = admission.flatMap(_ -> replicationManager.reserveSend(payload.length));

        return releasingSend(reservation,
                             payload.length,
                             appendToPartition(entry,
                                               streamName,
                                               partition,
                                               payload,
                                               timestamp,
                                               ownerEpoch,
                                               reservation,
                                               ownerSection(streamName, partition, ownerEpoch),
                                               offset -> logAndReplicate(streamName,
                                                                         partition,
                                                                         offset,
                                                                         payload,
                                                                         timestamp,
                                                                         ownerEpoch)));
    }

    /// Returns `outcome` once the send-budget reservation it was appended under, if granted, is released (#263).
    private <T> Result<T> releasingSend(Result<Unit> reservation, long bytes, Result<T> outcome) {
        return outcome.onResultRun(() -> releaseIfReserved(reservation, bytes));
    }

    @Contract
    private void releaseIfReserved(Result<Unit> reservation, long bytes) {
        if (reservation.isSuccess()) {
            replicationManager.releaseSend(bytes);
        }
    }

    /// The in-section admission of an owner append (#2201 A-01): the epoch fence, the provenance check and the log's health, re-read
    /// under the ring's append lock before an offset exists. The pre-section checks stay as the cheap early exit.
    private PartitionSection ownerSection(String streamName, int partition, Epoch ownerEpoch) {
        return PartitionSection.partitionSection(streamName,
                                                 partition,
                                                 () -> ensureNotStale(streamName, partition, ownerEpoch),
                                                 () -> provenanceAdmits(streamName, partition, some(ownerEpoch)),
                                                 () -> walFor(streamName, partition));
    }

    /// The in-section half of an owner publish — runs under the partition's append lock, right after the
    /// ring assigned `offset`: write the WAL frame (no fsync), start its group commit, then send the event
    /// to the replicas. A failed frame write fails the publish and sends nothing.
    private Result<LoggedAppend> logAndReplicate(String streamName,
                                                 int partition,
                                                 long offset,
                                                 byte[] payload,
                                                 long timestamp,
                                                 Epoch ownerEpoch) {
        return writeWalFrame(walFor(streamName, partition),
                             offset,
                             payload,
                             timestamp,
                             ownerEpoch).onSuccess(_ -> replicationManager.replicateEvent(streamName,
                                                                                          partition,
                                                                                          offset,
                                                                                          payload,
                                                                                          timestamp,
                                                                                          ownerEpoch))
                            .onSuccess(_ -> flagMissingHistory(streamName, partition, offset));
    }

    private static Result<LoggedAppend> writeWalFrame(Option<AppendLog> wal,
                                                      long offset,
                                                      byte[] payload,
                                                      long timestamp,
                                                      Epoch ownerEpoch) {
        return wal.map(w -> writeWalFrame(w, offset, payload, timestamp, ownerEpoch))
                  .or(() -> success(new LoggedAppend(offset,
                                                     Promise.unitPromise())));
    }

    private static Result<LoggedAppend> writeWalFrame(AppendLog wal,
                                                      long offset,
                                                      byte[] payload,
                                                      long timestamp,
                                                      Epoch ownerEpoch) {
        return attributedWrite(wal, offset, payload, timestamp, some(ownerEpoch)).map(writeSeq -> new LoggedAppend(offset,
                                                                                                                   wal.commit(writeSeq)));
    }

    /// #1596, spec #1569 §7.5.1: the WAL frame of the record at `offset`, attributed to owner epoch `provenance` --
    /// the epoch under which the record was FIRST appended: the owner's stamp on a publish, the batch epoch on a
    /// live replica receive (one epoch per batch, #1577). The log records the epoch start durably before the frame
    /// ([AppendLog#write(long, byte[], long, AppendLog.EpochKey, AppendLog.EpochOrder)]) the first time an epoch
    /// writes, so every record on disk is attributed. [Option#none] writes an unattributed frame: a catch-up apply,
    /// whose provenance is the source's installed slice ([#installProvenance]), never the fence epoch it presents.
    ///
    /// Empty-history rule: a history starts only at the base. A log that already holds records but has no history
    /// (written before provenance existed) records nothing; the divergence rule reads it as `HISTORY_MISSING` and
    /// flags it rather than attributing its old records to the epoch that happens to write next.
    private static Result<Long> attributedWrite(AppendLog wal,
                                                long offset,
                                                byte[] payload,
                                                long timestamp,
                                                Option<Epoch> provenance) {
        return provenance.filter(_ -> historyMayRecordAt(wal, offset))
                         .map(epoch -> keyedWrite(wal, offset, payload, timestamp, epoch))
                         .or(() -> wal.write(offset, payload, timestamp));
    }

    private static boolean historyMayRecordAt(AppendLog wal, long offset) {
        return offset == PROVENANCE_BASE || !wal.epochHistory()
                                                .isEmpty();
    }

    /// #1596 empty-history rule, the flag half: an attributed append the log could not attribute (records, no
    /// history) raises `HISTORY_MISSING` for this copy -- once per process, not once per append.
    @Contract
    private void flagMissingHistory(String streamName, int partition, long offset) {
        walFor(streamName, partition).filter(wal -> !historyMayRecordAt(wal, offset))
              .onPresent(_ -> raiseOnce(streamName,
                                        partition,
                                        PartitionRecoveryReasonKind.HISTORY_MISSING,
                                        "this copy holds records written before owner-epoch provenance existed"));
    }

    /// #1638 F6: the trim at open failed ([StreamEntry#trimAtOpen]), so the owner-epoch history keeps entries above the
    /// head that no record reaches and the partition is not opened on this node. The trim's own cause is logged at
    /// ERROR here, and `LOCAL_MISMATCH` is raised for this copy on the durable flag -- the log's history disagrees with
    /// its own records, the local-verification failure of spec #1569 §7.5.3 -- so the state is visible cluster-wide
    /// and survives the restart, like an N13 divergence. The evidence carries the head only, so a retry raises the same
    /// reason. Returns `cause`, which fails the open.
    private Cause trimFailedAtOpen(Supplier<PartitionState> state,
                                   String streamName,
                                   int partition,
                                   long head,
                                   Cause cause) {
        log.error("Partition {}[{}] not opened: its owner-epoch history holds entries above head {} that could not be trimmed: {}",
                  streamName,
                  partition,
                  head,
                  cause.message());
        raiseOnce(state.get().standing(),
                  streamName,
                  partition,
                  PartitionRecoveryReasonKind.LOCAL_MISMATCH,
                  "the owner-epoch history holds entries above head " + head + " that the trim at open could not drop");

        return cause;
    }

    /// Where the static recovery path reports a failed trim at open (#1638 F6); returns the cause the open fails with.
    @FunctionalInterface
    interface TrimFailure {
        Cause trimFailed(String streamName, int partition, long head, Cause cause);
    }

    /// Where a partition log opened by the static open path reports its fail-stop (#2201 D-01), and the recovery from a fail-stop an
    /// earlier open recorded (its first durable write after the restart). Each runs once per log, under the log's sync lock, so it must
    /// not block.
    interface WalFailStop {
        Unit walFailStopped(String streamName, int partition, Cause cause);
        Unit walWritable(String streamName, int partition);

        static WalFailStop walFailStop(Fn3<Unit, String, Integer, Cause> failStopped,
                                       Fn2<Unit, String, Integer> writable) {
            record walFailStop(Fn3<Unit, String, Integer, Cause> failStopped, Fn2<Unit, String, Integer> writable) implements WalFailStop {
                @Override
                public Unit walFailStopped(String streamName, int partition, Cause cause) {
                    return failStopped.apply(streamName, partition, cause);
                }

                @Override
                public Unit walWritable(String streamName, int partition) {
                    return writable.apply(streamName, partition);
                }
            }

            return new walFailStop(failStopped, writable);
        }
    }

    /// The operator warning of a partition log's fail-stop (#2201 D-01, `know:` `4ddd1ddfda`): `STORAGE_WAL_FAIL_STOPPED` with the
    /// subject `stream[partition]`, raised once per log (the log reports its transition once), or when the sink binds if the log stopped
    /// before it. Publishes to the partition are refused with [StreamError.PartitionFailStopped] from then on.
    private Unit walFailStopped(String streamName, int partition, Cause cause) {
        raiseOrDefer(() -> OperatorWarnings.raise(log,
                                                  operatorWarnings,
                                                  OperatorWarningCode.STORAGE_WAL_FAIL_STOPPED,
                                                  streamName + "[" + partition + "]",
                                                  "The WAL of stream {} partition {} fail-stopped: {}. Every publish to the partition on this node is refused "
                                                 + "from now on. Recovery: replace the node (POST /api/v1/nodes/replace/{id}); check the volume holding the WAL "
                                                 + "(full or read-only). A node id never returns, so the replacement does not reopen this log: "
                                                 + "storage-wal-retired closes this warning when the node is removed or decommissioned, and "
                                                 + "storage-wal-writable when a whole-cluster restart reopens the log under the same node id.",
                                                  streamName,
                                                  partition,
                                                  cause));

        return unit();
    }

    /// The recovery of [#walFailStopped] (CTO ruling on #2615): `STORAGE_WAL_WRITABLE`, same subject, raised when the partition's log,
    /// reopened after a restart over the mark its fail-stop left, accepted its first durable write ([AppendLog#onFailStopRecovered]).
    private Unit walWritable(String streamName, int partition) {
        raiseOrDefer(() -> OperatorWarnings.raise(log,
                                                  operatorWarnings,
                                                  OperatorWarningCode.STORAGE_WAL_WRITABLE,
                                                  streamName + "[" + partition + "]",
                                                  "The WAL of stream {} partition {} accepted a durable write after an earlier fail-stop: "
                                                 + "publishes to the partition on this node are admitted again.",
                                                  streamName,
                                                  partition));

        return unit();
    }

    /// A trim failure met while a hydrate builds the entry of `config`'s life: recorded in that life's state.
    private TrimFailure hydrateTrimFailure(StreamConfig config) {
        return (streamName, partition, head, cause) -> trimFailedAtOpen(hydratingState(config),
                                                                        streamName,
                                                                        partition,
                                                                        head,
                                                                        cause);
    }

    /// A trim failure met when one partition of a live entry materializes: recorded in the state of the entry's own life,
    /// dropped if that life has ended meanwhile.
    private TrimFailure lifeTrimFailure(StreamConfig config) {
        return (streamName, partition, head, cause) -> trimFailedAtOpen(lifeState(config),
                                                                        streamName,
                                                                        partition,
                                                                        head,
                                                                        cause);
    }

    /// Raise a reason about this node's copy on the durable flag, at most once per process per reason. Without a
    /// flag wired the reason is logged at ERROR and left to the local fence.
    @Contract
    private void raiseOnce(String streamName, int partition, PartitionRecoveryReasonKind kind, String evidence) {
        raiseOnce(standing(streamName), streamName, partition, kind, evidence);
    }

    /// [#raiseOnce], recorded in `standing`: a hydrate records in the state of the life it builds (know `f7bc44d170`).
    @Contract
    private void raiseOnce(PartitionState.Standing standing,
                           String streamName,
                           int partition,
                           PartitionRecoveryReasonKind kind,
                           String evidence) {
        if (standing.raisedLocally().add(partition + "#" + kind + "#" + evidence)) {
            partitionFlags.onEmpty(() -> log.error("Partition {}[{}] needs the durable flag {} ({}), but no partition flag is wired here",
                                                   streamName,
                                                   partition,
                                                   kind,
                                                   evidence))
                          .onPresent(flags -> raise(flags, streamName, partition, kind, evidence));
        }
    }

    /// Recovery: FER -- a raise that did not commit (no leader, contention) is forgotten, so the next occurrence of
    /// the condition raises again; the local fence (quarantine, refused appends) holds meanwhile.
    @Contract
    private void raise(PartitionFlags flags,
                       String streamName,
                       int partition,
                       PartitionRecoveryReasonKind kind,
                       String evidence) {
        flags.raise(streamName,
                    partition,
                    flags.local(kind, evidence))
             .onFailure(cause -> forgetRaise(streamName, partition, kind, evidence, cause));
    }

    @Contract
    private void forgetRaise(String streamName,
                             int partition,
                             PartitionRecoveryReasonKind kind,
                             String evidence,
                             Cause cause) {
        existingStanding(streamName).onPresent(standing -> standing.raisedLocally()
                                                                   .remove(partition + "#" + kind + "#" + evidence));
        log.warn("Partition {}[{}]: raising {} on the durable flag failed, retried at its next occurrence: {}",
                 streamName,
                 partition,
                 kind,
                 cause.message());
    }

    private static Result<Long> keyedWrite(AppendLog wal, long offset, byte[] payload, long timestamp, Epoch epoch) {
        return ownedProvenance(epoch, offset).key()
                              .flatMap(key -> wal.write(offset, payload, timestamp, key, ProvenanceEntry.ORDER));
    }

    /// The provenance entry of owner epoch `epoch` beginning at `startOffset`: the ONE encoder of an owned entry, used by the
    /// owner's own frames ([#keyedWrite]) and by a catch-up attributed to the committed epochs ([#committedProvenance]), so an
    /// attributed entry equals the sidecar entry an owner with a log would have written (spec #1569 §7.5.1a F7: any other
    /// encoding would make such copies compare DIVERGED with every surviving copy).
    private static ProvenanceEntry ownedProvenance(Epoch epoch, long startOffset) {
        return ProvenanceEntry.provenanceEntry(epoch, none(), startOffset);
    }

    /// Gate the publish ack on WAL fsync (streaming-persistence W3), OUTSIDE the ordered section. With no
    /// WAL configured the barrier is already resolved. With a WAL present the GROUP-COMMIT fsync is
    /// awaited here — the event is acked only once it survives `kill -9`. [TerminalOperation]: the
    /// blocking await IS the durability contract (publish does not resolve until fsync), and the WAL's
    /// group commit batches concurrent publishers into a single fsync so the barrier does not serialize
    /// throughput.
    @TerminalOperation
    private Result<Long> awaitDurable(LoggedAppend logged) {
        return logged.durable()
                     .await()
                     .map(_ -> logged.offset());
    }

    /// An owner append that has left the ordered section: its offset, and the group-commit fsync its WAL
    /// frame waits on (already resolved when the partition has no WAL).
    private record LoggedAppend(long offset, Promise<Unit> durable) {}

    /// #2590 P1: a control-log run the owner appended, `[firstOffset, lastOffset]`, and the ONE group-commit fsync that
    /// covers it. `durable` is not awaited here: the caller awaits it outside its own ordered section, and a failure of it
    /// leaves the run appended and replicated, an unknown outcome rather than a refusal.
    public record ControlRunAppend(long firstOffset, long lastOffset, Promise<Unit> durable) {}

    /// #2590 P1: the control log's owner append of `payloads` as ONE run: the epoch fence, the owner admission (a
    /// committed owner elsewhere answers [StreamError.NotOwnerAppend]), the replica floor, one run append, its WAL frames,
    /// ONE replication message and ONE group commit, exactly as [#publishLocalBatchAtFloor]. A failure here is a refusal:
    /// nothing reached the ring, the WAL or a replica. Unlike every publish path the fsync is NOT awaited: the returned
    /// [ControlRunAppend] carries it. A stream this node has not materialized yet is materialized from the committed
    /// config and the floor is that config's `CF - 1`, as [#publishForwarded] does.
    public Result<ControlRunAppend> appendControlRun(String streamName,
                                                     int partition,
                                                     List<byte[]> payloads,
                                                     long timestamp) {
        return controlRun(streamName, partition, payloads, timestamp, confirmationFactorFor(streamName) - 1).fold(cause -> recoverControlRun(cause,
                                                                                                                                             streamName,
                                                                                                                                             partition,
                                                                                                                                             payloads,
                                                                                                                                             timestamp),
                                                                                                                  Result::success);
    }

    private Result<ControlRunAppend> recoverControlRun(Cause cause,
                                                       String streamName,
                                                       int partition,
                                                       List<byte[]> payloads,
                                                       long timestamp) {
        return cause instanceof StreamError.StreamNotFound
               ? materializeThenControlRun(streamName, partition, payloads, timestamp)
               : cause.result();
    }

    private Result<ControlRunAppend> materializeThenControlRun(String streamName,
                                                               int partition,
                                                               List<byte[]> payloads,
                                                               long timestamp) {
        return committedConfigSource.committedConfig(streamName)
                                    .toResult(new StreamError.StreamConfigNotYetVisible(streamName))
                                    .flatMap(config -> ensureStreamMaterialized(config).flatMap(_ -> controlRun(streamName,
                                                                                                                partition,
                                                                                                                payloads,
                                                                                                                timestamp,
                                                                                                                config.confirmationFactor() - 1)));
    }

    private Result<ControlRunAppend> controlRun(String streamName,
                                                int partition,
                                                List<byte[]> payloads,
                                                long timestamp,
                                                int minAcks) {
        return ensureWritableConsistency(streamName).flatMap(_ -> resolveWritableEntry(streamName))
                                        .flatMap(entry -> publishBatchInSection(entry,
                                                                                streamName,
                                                                                partition,
                                                                                payloads,
                                                                                timestamp,
                                                                                minAcks))
                                        .map(logged -> controlRunAppend(streamName,
                                                                        partition,
                                                                        payloads.size(),
                                                                        logged));
    }

    /// The run's fsync, marking the run durable here once it resolves, as [#admittedBatch] does after its await.
    private ControlRunAppend controlRunAppend(String streamName, int partition, int count, LoggedAppend logged) {
        return new ControlRunAppend(logged.offset() - count + 1,
                                    logged.offset(),
                                    logged.durable()
                                          .onSuccess(_ -> ownerDurable(streamName,
                                                                       partition,
                                                                       logged.offset())));
    }

    /// Admitted storage run without single-event fallback: a caller retains per-event outcomes when
    /// an oversized run must be retried one event at a time. Refusals before append preserve the run.
    public Result<Long> publishLocalBatchAtFloor(String streamName,
                                                 int partition,
                                                 List<byte[]> payloads,
                                                 long timestamp,
                                                 int minAcks) {
        return publishLocalBatchAtFloor(streamName, partition, payloads, timestamp, minAcks, false);
    }

    /// See [#publishLocalAtFloor(String, int, byte[], long, int, boolean)]: the batch owner append is gated the same way.
    public Result<Long> publishLocalBatchAtFloor(String streamName,
                                                 int partition,
                                                 List<byte[]> payloads,
                                                 long timestamp,
                                                 int minAcks,
                                                 boolean systemWriter) {
        return StreamWriteRouter.systemWriteRefusal(streamName, systemWriter)
                                .<Result<Long>> map(Cause::result)
                                .or(() -> admittedBatch(streamName, partition, payloads, timestamp, minAcks));
    }

    private Result<Long> admittedBatch(String streamName,
                                       int partition,
                                       List<byte[]> payloads,
                                       long timestamp,
                                       int minAcks) {
        return resolveWritableEntry(streamName).flatMap(entry -> publishBatchInSection(entry,
                                                                                       streamName,
                                                                                       partition,
                                                                                       payloads,
                                                                                       timestamp,
                                                                                       minAcks))
                                   .flatMap(this::awaitDurable)
                                   .onSuccess(offset -> ownerDurable(streamName, partition, offset));
    }

    /// C-4110-1 (#4110): the batch stamps the epoch its owner gate returned ([#ownerStamp]) and no other read.
    private Result<LoggedAppend> publishBatchInSection(StreamEntry entry,
                                                       String streamName,
                                                       int partition,
                                                       List<byte[]> payloads,
                                                       long timestamp,
                                                       int minAcks) {
        return ownerStamp(streamName, partition).flatMap(ownerEpoch -> stampedBatch(entry,
                                                                                    streamName,
                                                                                    partition,
                                                                                    payloads,
                                                                                    timestamp,
                                                                                    ownerEpoch,
                                                                                    minAcks));
    }

    private Result<LoggedAppend> stampedBatch(StreamEntry entry,
                                              String streamName,
                                              int partition,
                                              List<byte[]> payloads,
                                              long timestamp,
                                              Epoch ownerEpoch,
                                              int minAcks) {
        var bytes = payloads.stream().mapToLong(payload -> payload.length).sum();
        var reservation = ensureNotStale(streamName, partition, ownerEpoch).flatMap(_ -> ownerWriteRoom(streamName,
                                                                                                        partition,
                                                                                                        minAcks))
                                        .flatMap(_ -> provenanceAdmits(streamName,
                                                                       partition,
                                                                       some(ownerEpoch)))
                                        .flatMap(_ -> checkEventSizes(entry, payloads))
                                        .flatMap(_ -> replicationManager.reserveSend(bytes));

        return releasingSend(reservation,
                             bytes,
                             reservation.flatMap(_ -> resolveAppendTarget(streamName, partition, entry))
                                        .flatMap(buffer -> appendRunInSection(buffer,
                                                                              streamName,
                                                                              partition,
                                                                              payloads,
                                                                              timestamp,
                                                                              ownerEpoch))
                                        .onSuccess(_ -> entry.updateActivity()));
    }

    private Result<LoggedAppend> appendRunInSection(OffHeapRingBuffer buffer,
                                                    String streamName,
                                                    int partition,
                                                    List<byte[]> payloads,
                                                    long timestamp,
                                                    Epoch ownerEpoch) {
        return buffer.appendBatchOrdered(payloads,
                                         LongStream.generate(() -> timestamp).limit(payloads.size()).toArray(),
                                         ownerSection(streamName, partition, ownerEpoch)::admit,
                                         lastOffset -> logRunAndReplicate(streamName,
                                                                          partition,
                                                                          lastOffset,
                                                                          payloads,
                                                                          timestamp,
                                                                          ownerEpoch));
    }

    private static Result<Unit> checkEventSizes(StreamEntry entry, List<byte[]> payloads) {
        for (var payload : payloads) {
            if (payload.length > entry.config().maxEventSizeBytes()) {
                return checkEventSize(entry, payload);
            }
        }

        return Result.unitResult();
    }

    /// The in-section half of a batch publish: the run's WAL frames in offset order (no fsync), its group
    /// commit started, then ONE replication message for the run. A failed frame write fails the publish
    /// and sends nothing.
    private Result<LoggedAppend> logRunAndReplicate(String streamName,
                                                    int partition,
                                                    long lastOffset,
                                                    List<byte[]> payloads,
                                                    long timestamp,
                                                    Epoch ownerEpoch) {
        var firstOffset = lastOffset - payloads.size() + 1;

        return writeWalFrames(walFor(streamName, partition),
                              firstOffset,
                              payloads,
                              timestamp,
                              ownerEpoch).onSuccess(_ -> replicationManager.replicateEvents(streamName,
                                                                                            partition,
                                                                                            firstOffset,
                                                                                            payloads,
                                                                                            Collections.nCopies(payloads.size(),
                                                                                                                timestamp),
                                                                                            ownerEpoch))
                             .onSuccess(_ -> flagMissingHistory(streamName, partition, firstOffset));
    }

    private static Result<LoggedAppend> writeWalFrames(Option<AppendLog> wal,
                                                       long firstOffset,
                                                       List<byte[]> payloads,
                                                       long timestamp,
                                                       Epoch ownerEpoch) {
        return wal.map(w -> writeWalFrames(w, firstOffset, payloads, timestamp, ownerEpoch))
                  .or(() -> success(new LoggedAppend(firstOffset + payloads.size() - 1,
                                                     Promise.unitPromise())));
    }

    private static Result<LoggedAppend> writeWalFrames(AppendLog wal,
                                                       long firstOffset,
                                                       List<byte[]> payloads,
                                                       long timestamp,
                                                       Epoch ownerEpoch) {
        var writes = IntStream.range(0,
                                     payloads.size())
                              .mapToObj(i -> attributedWrite(wal,
                                                             firstOffset + i,
                                                             payloads.get(i),
                                                             timestamp,
                                                             some(ownerEpoch)))
                              .toList();

        return Result.allOf(writes).map(writeSeqs -> new LoggedAppend(firstOffset + payloads.size() - 1,
                                                                      commitLast(wal, writeSeqs)));
    }

    /// One group commit covering the whole run (its last write covers every earlier one); an empty run
    /// wrote nothing, so there is nothing to wait for.
    private static Promise<Unit> commitLast(AppendLog wal, List<Long> writeSeqs) {
        return writeSeqs.isEmpty()
               ? Promise.unitPromise()
               : wal.commit(writeSeqs.getLast());
    }

    /// The configured [AppendLog] for `(streamName, partition)`, or [Option#none] when no WAL base
    /// dir is wired (the steady-state legacy/Forge path) or the partition is out of range.
    private Option<AppendLog> walFor(String streamName, int partition) {
        return option(streams.get(streamName)).flatMap(entry -> entry.walFor(partition));
    }

    /// The publish path's replication barrier. Visibility is refreshed inline when it resolves (rev1309 F1):
    /// an await can resolve from the registry SNAPSHOT — two concurrent acks each overlay only their own
    /// ack in the pre-update observer call, both registry rows then land, and the await resolves before
    /// either post-update observer call — so without this the continuation could miss its own acked write.
    /// A ring released in the meantime has no reader left to expose the event to.
    ///
    /// #2981 step 2 (design §2.2 check 2, F-1a-2, F-1a-4): the ownership `(owner, ownerEpoch, ownershipTerm)` is captured when the
    /// waiter registers (ISR fields excluded, so a routine ISR change does not turn a valid ack into unknown). When the replicas
    /// have confirmed, the lease is read first, then the ownership: unchanged and the lease valid -> acknowledged; changed ->
    /// [StreamError.OwnershipMovedBeforeAck]; unchanged and the lease lapsed -> PARKED until a renewal edge ([#onLeaseRegained])
    /// re-checks it, or [StreamError.OwnerLeaseLapsedBeforeAck] once [#ACK_PARK_BUDGET] has passed since registration. Every
    /// writer maps either failure to `PublishOutcomeUnknown`: the acks did arrive and the record may survive. Confirmation
    /// factor 1, and a manager with both lease seams unwired, acknowledge as before.
    public Promise<Unit> awaitReplication(String streamName, int partition, long offset, int minAcks) {
        var waiter = AckWaiter.ackWaiter(streamName, partition, ackOwnership(streamName, partition), System.nanoTime());

        return replicationManager.awaitReplication(streamName, partition, offset, minAcks)
                                 .flatMap(_ -> completeAck(waiter));
    }

    /// #2981 step 2 (design §2.2 check 2): the ownership an ack waiter is admitted under, without its ISR.
    private record AckOwnership(NodeId owner, Epoch ownerEpoch, long ownershipTerm) {
        static AckOwnership ackOwnership(StreamPartitionOwnershipValue record) {
            return new AckOwnership(record.owner(), record.ownerEpoch(), record.ownershipTerm());
        }
    }

    /// An ack waiter: its partition, the ownership captured at registration, and the registration instant (`System.nanoTime`).
    private record AckWaiter(String streamName, int partition, Option<AckOwnership> ownership, long registeredNanos) {
        static AckWaiter ackWaiter(String streamName,
                                   int partition,
                                   Option<AckOwnership> ownership,
                                   long registeredNanos) {
            return new AckWaiter(streamName, partition, ownership, registeredNanos);
        }
    }

    /// A waiter whose replicas confirmed while the lease was lapsed, and the answer its publisher holds.
    private record ParkedAck(AckWaiter waiter, Promise<Unit> answer) {
        static ParkedAck parkedAck(AckWaiter waiter) {
            return new ParkedAck(waiter, Promise.promise());
        }
    }

    private enum AckVerdict {
        ACKNOWLEDGED,
        MOVED,
        LAPSED
    }

    private Option<AckOwnership> ackOwnership(String streamName, int partition) {
        return ownershipRecords.committed(streamName, partition)
                               .map(AckOwnership::ackOwnership);
    }

    private Promise<Unit> completeAck(AckWaiter waiter) {
        var verdict = ackVerdict(waiter);

        return verdict == AckVerdict.LAPSED
               ? park(waiter)
               : Promise.resolved(settled(waiter, verdict));
    }

    /// The ack-time re-check of the lease AND the ownership, the lease read BEFORE the ownership (design §2.2: `now` first).
    /// Confirmation factor 1 has no re-check: the append was admitted at the activation gate and is acknowledged outright, on
    /// the owner's single copy.
    private AckVerdict ackVerdict(AckWaiter waiter) {
        return ownerChecksBypassed(confirmationFactorFor(waiter.streamName()))
               ? AckVerdict.ACKNOWLEDGED
               : ackVerdict(ownerLease.valid(),
                            ackOwnership(waiter.streamName(), waiter.partition()).equals(waiter.ownership()));
    }

    private static AckVerdict ackVerdict(boolean leaseValid, boolean ownershipUnchanged) {
        return ownershipUnchanged
               ? leaseVerdict(leaseValid)
               : AckVerdict.MOVED;
    }

    private static AckVerdict leaseVerdict(boolean leaseValid) {
        return leaseValid
               ? AckVerdict.ACKNOWLEDGED
               : AckVerdict.LAPSED;
    }

    /// The answer of a waiter whose verdict is final: acknowledged (visibility refreshed first, rev1309 F1) or moved.
    private Result<Unit> settled(AckWaiter waiter, AckVerdict verdict) {
        return verdict == AckVerdict.ACKNOWLEDGED
               ? acknowledged(waiter)
               : new StreamError.OwnershipMovedBeforeAck(waiter.streamName(), waiter.partition()).result();
    }

    private Result<Unit> acknowledged(AckWaiter waiter) {
        refreshVisible(waiter.streamName(), waiter.partition());

        return Result.unitResult();
    }

    @Contract
    private void refreshVisible(String streamName, int partition) {
        resolvePartitionBuffer(streamName, partition).onSuccess(ring -> refreshVisible(ring, streamName, partition));
    }

    /// Parks a lapsed waiter until a renewal edge re-checks it or its budget, counted from registration, runs out. It is
    /// re-checked once right after joining the list: a renewal edge that ran between the verdict and the join would
    /// otherwise leave it parked until its deadline.
    private Promise<Unit> park(AckWaiter waiter) {
        var parked = ParkedAck.parkedAck(waiter);

        beforeParkJoinProbe.run();
        parkedAcks.add(parked);
        answerAtOnceIfStopped(lifetime.schedule(_ -> expireParked(parked), remainingParkBudget(waiter)), parked);
        recheckParked(parked);

        return parked.answer();
    }

    // #3754: a waiter joining after close() ended the lifetime gets a cancelled expiry and was missed by the close-time drain,
    // so it is answered here; removal from the list still decides who answers.
    @Contract
    private void answerAtOnceIfStopped(OwnerLifetime.Handle expiry, ParkedAck parked) {
        if (expiry.isCancelled()) {
            expireParked(parked);
        }
    }

    /// Test seam (#2981 S12): runs between the lapsed verdict and the waiter joining the park list, the window in which a
    /// renewal edge finds no parked waiter to re-check.
    @Contract
    void beforeParkJoinProbe(Runnable probe) {
        beforeParkJoinProbe = probe;
    }

    private static TimeSpan remainingParkBudget(AckWaiter waiter) {
        return TimeSpan.timeSpan(Math.max(0L,
                                          waiter.registeredNanos() + ACK_PARK_BUDGET.nanos() - System.nanoTime())).nanos();
    }

    /// Settles a parked waiter whose verdict is no longer "lapsed". Removal from the list decides which of the re-check and
    /// the deadline answers, so each waiter is answered once.
    @Contract
    private void recheckParked(ParkedAck parked) {
        var verdict = ackVerdict(parked.waiter());

        if (verdict != AckVerdict.LAPSED && parkedAcks.remove(parked)) {
            parked.answer().resolve(settled(parked.waiter(), verdict));
        }
    }

    @Contract
    private void expireParked(ParkedAck parked) {
        if (parkedAcks.remove(parked)) {
            parked.answer()
                  .resolve(new StreamError.OwnerLeaseLapsedBeforeAck(parked.waiter().streamName(),
                                                                     parked.waiter().partition()).result());
        }
    }

    /// #2981 step 2 (design §2.2, §2.4): this node's lease went from invalid to valid. The owner re-derives `visible` of every
    /// partition placement names it owner of (one [#refreshVisible] each, through [#ownerAdvance]), then every parked ack waiter
    /// is re-checked. `AetherNode` binds it to the lease's validity-regained edge. #3307: an activation that completed while the
    /// lease was lapsed left the acked marker pending ([#restoreAckedMarker]); it is restored here first.
    @Contract
    public void onLeaseRegained() {
        materializedHeads().stream()
                         .filter(head -> placementRoleSupplier.roleFor(head.streamName(),
                                                                       head.partition()) == Role.OWNER)
                         .forEach(this::rederiveOwnerVisible);
        parkedAcks.forEach(this::recheckParked);
    }

    @Contract
    private void rederiveOwnerVisible(PartitionHead head) {
        restoreAckedMarker(head.streamName(), head.partition());
        refreshVisible(head.streamName(), head.partition());
    }

    /// #1262 fail-closed guard, applied ONCE by `StreamWriteRouter.publish` — the single write operation behind
    /// `DefaultStreamPublisher`, `PartitionedStreamAccess` and the management publish (#1263) — and by the
    /// owner-side {@link #publishForwarded}: a stream whose declared consistency no write path can honour is
    /// refused rather than appended as EVENTUAL. The entity-log substrate's direct {@link #publishLocal} is
    /// outside it (EVENTUAL by construction).
    ///   - `STRONG` promises consensus-ordered acknowledgement, and `ConsensusPublishPath` has no production
    ///     caller → [StreamError.General#CONSENSUS_PATH_UNAVAILABLE], the cause `DefaultStreamPublisher`
    ///     already used.
    ///   - `UNKNOWN` (#964) was written by a node running a newer `ConsistencyMode` and may be STRONG there →
    ///     [StreamError.General#UNREADABLE_CONSISTENCY_MODE].
    /// An unknown stream passes; the append path reports it. `StreamResourceValidator` rejects STRONG at
    /// deploy time first, so this is defence in depth for streams created by other routes.
    public Result<Unit> ensureWritableConsistency(String streamName) {
        return option(streams.get(streamName)).map(entry -> writableConsistency(entry.config().consistencyMode()))
                     .or(Result::unitResult);
    }

    private static Result<Unit> writableConsistency(ConsistencyMode mode) {
        return switch (mode) {
            case EVENTUAL -> Result.unitResult();
            case STRONG -> StreamError.General.CONSENSUS_PATH_UNAVAILABLE.result();
            case UNKNOWN -> StreamError.General.UNREADABLE_CONSISTENCY_MODE.result();
        };
    }

    /// Pre-append replica-floor check (#1236). Publish paths call this BEFORE {@link #publishLocal}, so a
    /// `NOT_ENOUGH_REPLICAS` refusal leaves nothing in the ring or the WAL; see
    /// [ReplicationManager#ensureReplicaFloor].
    public Result<Unit> ensureReplicaFloor(String streamName, int partition, int minAcks) {
        return replicationManager.ensureReplicaFloor(streamName, partition, minAcks);
    }

    /// The configured `confirmation_factor` write-ack requirement for `streamName` (in-sync count incl.
    /// owner), or `0` when the stream is unknown. `<= 1` means no peer-ack barrier; `>= 2` means a
    /// publish must await `confirmationFactor - 1` distinct non-self replica acks. Read straight from the
    /// stream's committed config so the REST publish path can gate on the stream's durability setting.
    public int confirmationFactorFor(String streamName) {
        return option(streams.get(streamName)).map(entry -> entry.config()
                                                                 .confirmationFactor())
                     .or(0);
    }

    /// Append a recovered event at the local ring TAIL WITHOUT re-triggering replication. The ring assigns
    /// the next offset, so offsets are preserved only when nothing else appends to the partition between
    /// the caller's choice of position and this append. NO production replica or recovery path calls it
    /// (#1505 F1): the live receive, the catch-up apply and both failover recoveries land at their owner
    /// offsets through the offset-addressed overloads below. It remains for tests that seed a ring. A new
    /// replica-side caller would reopen #1505.
    public Result<Long> appendRecovered(String streamName, int partition, byte[] payload, long timestamp) {
        return appendRecovered(streamName, partition, payload, timestamp, Epoch.ZERO);
    }

    /// Append a backfilled/replicated event stamped with the SENDING owner's `ownerEpoch` fencing
    /// token (#345 item 1d-ii). The replica fences this append against its own partition high-water
    /// before `buffer.append` (§6 enforce-at-replica): a batch from a deposed owner — whose epoch is
    /// strictly older than the high-water this replica has observed from the committed ownership change
    /// — is rejected with [StreamError.StaleEpochAppend] and nothing is landed. The no-epoch overload
    /// above stamps the floor ([Epoch#ZERO]) for callers that carry no epoch (non-fenced backfill).
    public Result<Long> appendRecovered(String streamName,
                                        int partition,
                                        byte[] payload,
                                        long timestamp,
                                        Epoch ownerEpoch) {
        return resolveWritableEntry(streamName).flatMap(entry -> appendReplicatedInSection(entry,
                                                                                           streamName,
                                                                                           partition,
                                                                                           payload,
                                                                                           timestamp,
                                                                                           ownerEpoch))
                                   .onSuccess(offset -> visibleAtOnceWithoutWal(streamName, partition, offset))
                                   .onFailure(cause -> countRefusedReplicaDrop(cause, streamName, partition));
    }

    /// Offset-addressed replica append (#1505) stamped with the no-epoch floor ([Epoch#ZERO]), for callers that
    /// carry no owner epoch. It records NO provenance (#1596): it is the catch-up apply's shape, whose records are
    /// attributed by the source's installed slice ([#installProvenance]). See the fenced overload below.
    public Result<Long> appendRecovered(String streamName, int partition, long offset, byte[] payload, long timestamp) {
        return appendCaughtUp(streamName, partition, offset, payload, timestamp, Epoch.ZERO);
    }

    /// A catch-up apply's append (#1505, #1596): fenced with `fenceEpoch` like the live receive, but attributed to
    /// no epoch, because `fenceEpoch` is the partition's CURRENT owner epoch and the record may have been written
    /// under an earlier one. Its provenance is the source's slice, installed first by [#installProvenance].
    public Result<Long> appendCaughtUp(String streamName,
                                       int partition,
                                       long offset,
                                       byte[] payload,
                                       long timestamp,
                                       Epoch fenceEpoch) {
        return resolveWritableEntry(streamName).flatMap(entry -> appendReplicatedAt(entry,
                                                                                    streamName,
                                                                                    partition,
                                                                                    offset,
                                                                                    payload,
                                                                                    timestamp,
                                                                                    fenceEpoch,
                                                                                    none()))
                                   .onSuccess(held -> visibleAtOnceWithoutWal(streamName, partition, held))
                                   .onFailure(cause -> countRefusedReplicaDrop(cause, streamName, partition));
    }

    /// Offset-addressed replica append (#1505): the single offset authority shared by the replica's catch-up
    /// apply and its live receive. The event lands at owner offset `offset` and nowhere else, decided against
    /// the ring head inside the partition's ordered append section ([OffHeapRingBuffer#appendOrderedAt]), so a
    /// live batch and a catch-up response racing for the same offsets cannot shift one another. Succeeds with
    /// `offset` exactly when this replica now holds the offered event there — appended now, or already held
    /// with identical payload and timestamp (nothing written, no WAL frame). Refusals append nothing:
    /// [StreamError.ReplicaOffsetGap] (offsets below `offset` are missing), [StreamError.ReplicaEntryConflict]
    /// (a DIFFERENT event is held at `offset`; the partition is then quarantined, see [#quarantinedAt]),
    /// [StreamError.ReplicaQuarantined] (`offset` is at or past a known divergence), [StreamError.CursorExpired]
    /// (held once, evicted, unverifiable).
    /// The epoch fence and size check run first, exactly as for [#appendRecovered(String, int, byte[], long, Epoch)].
    /// This is the LIVE receive's shape: the record is attributed to `ownerEpoch`, the batch epoch (#1596, #1577).
    public Result<Long> appendRecovered(String streamName,
                                        int partition,
                                        long offset,
                                        byte[] payload,
                                        long timestamp,
                                        Epoch ownerEpoch) {
        return resolveWritableEntry(streamName).flatMap(entry -> appendReplicatedAt(entry,
                                                                                    streamName,
                                                                                    partition,
                                                                                    offset,
                                                                                    payload,
                                                                                    timestamp,
                                                                                    ownerEpoch,
                                                                                    some(ownerEpoch)))
                                   .onSuccess(_ -> noteBatchEpoch(streamName, partition, ownerEpoch))
                                   .onSuccess(held -> visibleAtOnceWithoutWal(streamName, partition, held))
                                   .onFailure(cause -> countRefusedReplicaDrop(cause, streamName, partition));
    }

    /// #1235, replica side: a replicated record becomes visible to reads served BY THIS NODE once its own
    /// WAL write is durable — at once when the partition has no WAL, otherwise at the batch barrier
    /// ([#syncReplicated]), which advances visibility to the offset it committed. A replica does not learn
    /// the owner's visible position, so this bounds a replica-local read by the replica's durability, not
    /// by the owner's confirmation acks.
    ///
    /// #1235 × #1244: requesting the record's own group commit here — one commit request per record — made
    /// the barrier's "one fsync per batch" hold only when the async commits happened to coalesce, so the
    /// advance is the barrier's step, not the append's. A failed WAL write poisons the chain: nothing at or
    /// after it becomes visible, and the failure surfaces where the receive handler awaits the barrier
    /// before acking.
    @Contract
    private void visibleAtOnceWithoutWal(String streamName, int partition, long offset) {
        if (walFor(streamName, partition).isEmpty()) {
            replicaDurable(streamName, partition, offset);
        }
    }

    @Contract
    private void replicaDurable(String streamName, int partition, long offset) {
        resolvePartitionBuffer(streamName, partition).onSuccess(ring -> replicaDurable(streamName,
                                                                                       partition,
                                                                                       ring,
                                                                                       offset));
    }

    /// #2087: durable here is not visible here. A replica's visible position is bounded by what the owner has reported
    /// visible ([#exposeReplicaCommitted]), so a record this replica holds but the owner has not seen acknowledged is
    /// never served -- a failover may replace it at the same offset. A node that is no longer (or not yet) a replica --
    /// a promoted one still landing a catch-up -- follows the owner rule ([#refreshVisible]).
    @Contract
    private void replicaDurable(String streamName, int partition, OffHeapRingBuffer ring, long offset) {
        ring.markDurable(offset);
        if (placementRoleSupplier.roleFor(streamName, partition) == Role.REPLICA) {
            exposeReplicaCommitted(streamName, partition, ring);
        } else {
            refreshVisible(ring, streamName, partition);
        }
    }

    /// The replica append shares the owner's ordered section (#1231): it and any concurrent local append
    /// on this partition are serialized, and its WAL frame is written in offset order.
    private Result<Long> appendReplicatedInSection(StreamEntry entry,
                                                   String streamName,
                                                   int partition,
                                                   byte[] payload,
                                                   long timestamp,
                                                   Epoch ownerEpoch) {
        return appendToPartition(entry,
                                 streamName,
                                 partition,
                                 payload,
                                 timestamp,
                                 ownerEpoch,
                                 provenanceAdmits(streamName, partition, some(ownerEpoch)),
                                 offset -> logReplicated(streamName,
                                                         partition,
                                                         offset,
                                                         payload,
                                                         timestamp,
                                                         some(ownerEpoch)));
    }

    /// Offset-addressed sibling of [#appendReplicatedInSection] (#1505): the same fence, admission and size
    /// checks, then [OffHeapRingBuffer#appendOrderedAt], which writes the WAL frame only when it appends.
    private Result<Long> appendReplicatedAt(StreamEntry entry,
                                            String streamName,
                                            int partition,
                                            long offset,
                                            byte[] payload,
                                            long timestamp,
                                            Epoch ownerEpoch,
                                            Option<Epoch> provenance) {
        return appendTarget(entry,
                            streamName,
                            partition,
                            payload,
                            ownerEpoch,
                            provenanceAdmits(streamName, partition, provenance),
                            offset == 0L).flatMap(buffer -> buffer.appendOrderedAt(offset,
                                                                                   payload,
                                                                                   timestamp,
                                                                                   new PartitionQuarantine(streamName,
                                                                                                           partition),
                                                                                   assigned -> logReplicated(streamName,
                                                                                                             partition,
                                                                                                             assigned,
                                                                                                             payload,
                                                                                                             timestamp,
                                                                                                             provenance)))
                           .onSuccess(_ -> entry.updateActivity());
    }

    /// The [OffHeapRingBuffer.DivergenceFence] of one partition, backed by [PartitionState.Standing#divergedAt]. The ring calls it inside
    /// the ordered section, so recording a divergence and refusing the next offer cannot race.
    private final class PartitionQuarantine implements OffHeapRingBuffer.DivergenceFence {
        private final PartitionRef ref;

        private PartitionQuarantine(String streamName, int partition) {
            this.ref = new PartitionRef(streamName, partition);
        }

        @Override
        public long divergedAt() {
            return standing(ref.streamName()).divergedAt()
                           .getOrDefault(ref.partition(),
                                         - 1L);
        }

        /// Logged at ERROR once per partition: the first divergence quarantines it, a lower one only lowers the
        /// ceiling.
        @Contract
        @Override
        public void recordDivergence(long offset) {
            synchronized (quarantineLock) {
                recordLocked(offset);
            }
        }

        private void recordLocked(long offset) {
            var divergedAt = standing(ref.streamName()).divergedAt();

            if (divergedAt.putIfAbsent(ref.partition(), offset) == null) {
                quarantinedPartitionsSinceBoot.incrementAndGet();
                log.error("Replica partition {}[{}] QUARANTINED: offset {} holds an event that differs from the one its sender "
                         + "offered. Nothing at or past it is acked, and this node never promotes the partition CAUGHT_UP. "
                         + "A replica whose owner is known repairs itself by cutting its tail back to offset {} and refetching "
                         + "(#1730 phase 2); the owner's own copy stays quarantined",
                          ref.streamName(),
                          ref.partition(),
                          offset,
                          offset - 1);

                return;
            }

            divergedAt.merge(ref.partition(), offset, Math::min);
        }
    }

    /// #1233: a replicated event this replica's frozen ring cannot store fails the append (never applied,
    /// never WAL-written, never acked) — counted and logged here so the resulting stall is observable.
    @Contract
    private void countRefusedReplicaDrop(Cause cause, String streamName, int partition) {
        if (cause != StreamError.General.EVENT_DROPPED) {
            return;
        }

        var refused = refusedReplicaDropsSinceBoot.incrementAndGet();

        log.warn("Refused replicated append on '{}' partition {}: event larger than this replica's frozen ring; the partition stays behind on this replica until the ring is rebuilt with pool budget ({} refused since boot)",
                 streamName,
                 partition,
                 refused);
    }

    /// #634 item 1: a replicated/backfilled record enters the SAME per-partition WAL the owner's publish
    /// path uses, so the "replicated" half of `confirmationFactor` is crash-durable rather than RAM-until-seal
    /// — before this, correlated power loss inside the unsealed window lost acked entity writes at ANY RF.
    ///
    /// Runs inside the partition's ordered append section, so frames land in offset order, and writes the
    /// frame with NO fsync (#1244): durability is claimed at the ACK, not the append. [#syncReplicated] is
    /// the barrier — the receive handler awaits it once per batch and a backfill run awaits it before
    /// promoting — and it commits every frame written so far in one group commit. The record's offset is
    /// handed through unchanged. A failed write is recorded AND returned (#2201 A-01, NT-28): the failure fails the
    /// ordered continuation, so the ring withdraws the record ([OffHeapRingBuffer#appendOrderedAt]) and the
    /// sender's retry lands at the same offset; the recorded failure keeps [#syncReplicated] failing, so nothing is
    /// acked, until a later write on this log succeeds.
    private Result<Long> logReplicated(String streamName,
                                       int partition,
                                       long offset,
                                       byte[] payload,
                                       long timestamp,
                                       Option<Epoch> provenance) {
        var logged = walFor(streamName, partition).map(wal -> logReplicatedTo(wal,
                                                                              streamName,
                                                                              partition,
                                                                              offset,
                                                                              attributedWrite(wal,
                                                                                              offset,
                                                                                              payload,
                                                                                              timestamp,
                                                                                              provenance)))
                           .or(() -> success(offset));

        provenance.onPresent(_ -> flagMissingHistory(streamName, partition, offset));

        return logged;
    }

    private Result<Long> logReplicatedTo(AppendLog wal,
                                         String streamName,
                                         int partition,
                                         long offset,
                                         Result<Long> writeSeq) {
        recordReplicatedWrite(streamName, partition, new ReplicatedWrite(wal, offset, writeSeq));

        return writeSeq.map(_ -> offset);
    }

    /// #1277 review N2: forget the latest replicated write recorded for `(streamName, partition)` when its
    /// WAL is released — but only while the entry still points at THAT instance, so releasing a duplicate
    /// that lost the install race can never erase the live winner's entry (which would let its next
    /// barrier resolve without an fsync).
    ///
    /// Called AFTER the WAL is closed (#1277 review N3): a barrier racing the release then finds the closed
    /// channel through the still-recorded entry and fails, instead of finding no entry and resolving
    /// before the close-time fsync has run.
    @Contract
    private void forgetReplicatedWrites(String streamName, int partition, Option<AppendLog> wal) {
        wal.onPresent(released -> standing(streamName).lastReplicatedWalWrite()
                                          .computeIfPresent(partition,
                                                            (_, write) -> unlessWrittenTo(write, released)));
    }

    /// [java.util.Map#computeIfPresent] contract: `null` removes the entry.
    @NullReturn
    private static ReplicatedWrite unlessWrittenTo(ReplicatedWrite write, AppendLog released) {
        return write.wal() == released
               ? null
               : write;
    }

    private void recordReplicatedWrite(String streamName, int partition, ReplicatedWrite write) {
        standing(streamName).lastReplicatedWalWrite().put(partition, write);
    }

    /// The durability barrier for replicated records: ONE group commit covering every WAL frame
    /// [#appendRecovered] has written for `(streamName, partition)` so far (#1244) — a batch of N records
    /// costs one commit request and one fsync, not N. Once that commit succeeds, and before the returned
    /// promise resolves, the records up to the committed write's offset become visible to reads served by
    /// this node (#1235) — so a caller that acks after this barrier acks records this replica already
    /// serves. Fails while the latest replicated write on this WAL failed, and then advances nothing.
    /// WAL-less deployments (legacy, Forge, the explicit non-durable opt-in) resolve immediately — the ack
    /// then means exactly what it meant before the WAL existed.
    public Promise<Unit> syncReplicated(String streamName, int partition) {
        return existingStanding(streamName).flatMap(standing -> option(standing.lastReplicatedWalWrite().get(partition)))
                               .map(write -> commitAndExpose(streamName, partition, write))
                               .or(Promise::unitPromise);
    }

    /// [Promise#withSuccess] runs the advance as a step of the barrier promise, not as a detached completion
    /// handler: the caller's success implies the advance already happened.
    private Promise<Unit> commitAndExpose(String streamName, int partition, ReplicatedWrite write) {
        return write.commit()
                    .withSuccess(_ -> replicaDurable(streamName,
                                                     partition,
                                                     write.offset()));
    }

    /// A replicated WAL frame write: the WAL it went to, the record's offset — the position the barrier
    /// exposes once this write is durable (#1235) — and its write sequence (or the write failure).
    ///
    /// The latest write replaces the previous one; no separate poison flag is kept. A failed write also fails
    /// the ordered continuation, so the ring withdraws that record (#2201 A-01) and no hole is left behind it: a
    /// failed frame write or fsync FAIL-STOPS the WAL, so every later write on that instance fails too and acks
    /// stay withheld; a refusal that does not fail-stop ([AppendLog.WalError.OffsetRegression], a ring/WAL head
    /// mismatch) leaves the ring at its previous head, and a later successful write at that offset lets acks
    /// resume (`OrderedSectionRollbackTest.ReplicaReceiveRollback`). The entry is forgotten when its WAL is released
    /// ([#forgetReplicatedWrites]), so a rebuilt partition's first barrier never targets a closed WAL.
    record ReplicatedWrite(AppendLog wal, long offset, Result<Long> writeSeq) {
        Promise<Unit> commit() {
            return writeSeq.async()
                           .flatMap(wal::commit);
        }
    }

    private static String partitionKeyOf(String streamName, int partition) {
        return streamName + "#" + partition;
    }

    /// The offset the NEXT contiguous append would be assigned for `(streamName, partition)` — the
    /// local ring head + 1, or 0 when the partition is empty/absent (the ring's head is `-1` before the
    /// first append). Used by {@link org.pragmatica.aether.stream.replication.ReplicationReceiveHandler}
    /// to verify an incoming replicated batch's owner-frame `fromOffset` against the replica's own
    /// position (S1 / #260), so a dropped/reordered batch is detected instead of silently shifting every
    /// subsequent local offset.
    public long nextExpectedOffset(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).map(buffer -> buffer.headOffset() + 1)
                                     .or(0L);
    }

    /// The earliest offset still retained locally for `(streamName, partition)` — the ring tail, or
    /// `-1` when the partition is absent. Used owner-side by the replication manager to decide whether
    /// an acking replica's confirmed offset actually reaches back to the partition's retained history
    /// (promotes to CAUGHT_UP) or only covers a post-join suffix (stays SYNCING) — #261.
    public long earliestRetainedOffset(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::tailOffset)
                                     .or(-1L);
    }

    /// #1333: the consumer-visible span of a partition this node holds — ring tail through the VISIBLE
    /// position — or [Option#none] when the ring is not materialised here. What a projection rebuild
    /// captures, and what a forwarded read answers alongside its events.
    public Option<VisibleBounds> visibleBounds(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).map(buffer -> VisibleBounds.visibleBounds(buffer.tailOffset(),
                                                                                                       buffer.visibleOffset()))
                                     .option();
    }

    /// Append into the partition's ordered section: `inOrder` runs with the assigned offset before any
    /// other append on this partition is assigned one (see [OffHeapRingBuffer#appendOrdered]). The epoch
    /// fence and `admission` are checked first, in that order (#1230: a deposed writer learns it is deposed,
    /// not merely redirected), and before the section is entered.
    private <T> Result<T> appendToPartition(StreamEntry entry,
                                            String streamName,
                                            int partition,
                                            byte[] payload,
                                            long timestamp,
                                            Epoch ownerEpoch,
                                            Result<Unit> admission,
                                            Fn1<Result<T>, Long> inOrder) {
        return appendToPartition(entry,
                                 streamName,
                                 partition,
                                 payload,
                                 timestamp,
                                 ownerEpoch,
                                 admission,
                                 PartitionSection.ADMIT_ALL,
                                 inOrder);
    }

    /// As above, with `section` admitting the append inside the ordered section, before the ring assigns an offset (#2201 A-01).
    private <T> Result<T> appendToPartition(StreamEntry entry,
                                            String streamName,
                                            int partition,
                                            byte[] payload,
                                            long timestamp,
                                            Epoch ownerEpoch,
                                            Result<Unit> admission,
                                            PartitionSection section,
                                            Fn1<Result<T>, Long> inOrder) {
        return appendTarget(entry, streamName, partition, payload, ownerEpoch, admission).flatMap(buffer -> buffer.appendOrdered(payload,
                                                                                                                                 timestamp,
                                                                                                                                 section::admit,
                                                                                                                                 inOrder))
                           .onSuccess(_ -> entry.updateActivity());
    }

    /// The ring an append may enter, after the epoch fence, `admission` and the size check, in that order.
    private Result<OffHeapRingBuffer> appendTarget(StreamEntry entry,
                                                   String streamName,
                                                   int partition,
                                                   byte[] payload,
                                                   Epoch ownerEpoch,
                                                   Result<Unit> admission) {
        return appendTarget(entry, streamName, partition, payload, ownerEpoch, admission, false);
    }

    /// As above; `startsEmptyPartition` marks a replicate append at offset 0, which may materialize an EMPTY
    /// partition outside reshuffle pacing ([#materializeIfHeld]).
    private Result<OffHeapRingBuffer> appendTarget(StreamEntry entry,
                                                   String streamName,
                                                   int partition,
                                                   byte[] payload,
                                                   Epoch ownerEpoch,
                                                   Result<Unit> admission,
                                                   boolean startsEmptyPartition) {
        return ensureNotStale(streamName, partition, ownerEpoch).flatMap(_ -> admission)
                             .flatMap(_ -> checkEventSize(entry, payload))
                             .flatMap(_ -> resolveAppendTarget(streamName, partition, entry, startsEmptyPartition));
    }

    /// Resolve the ring to append into, materializing it lazily on the OWNER/REPLICA path (#265 increment
    /// 2 safety valve, spec §5.4). An already-materialized partition returns its ring directly. A
    /// metadata-only partition is materialized ONLY when this node is its OWNER/REPLICA (a publish/replica-
    /// receive that lands here because reconcile has not fired yet must not drop the write); a genuine
    /// non-replica (`NONE`) is rejected with `PARTITION_NOT_LOCAL` so the caller forwards to a holder (the
    /// read router forwards on an absent local buffer, the write routers route by owner (#1230) — spec §8). The
    /// READ path never materializes — it forwards.
    private Result<OffHeapRingBuffer> resolveAppendTarget(String streamName, int partition, StreamEntry entry) {
        return resolveAppendTarget(streamName, partition, entry, false);
    }

    private Result<OffHeapRingBuffer> resolveAppendTarget(String streamName,
                                                          int partition,
                                                          StreamEntry entry,
                                                          boolean startsEmptyPartition) {
        if (partition < 0 || partition >= entry.declaredPartitions()) {
            return new StreamError.PartitionOutOfRange(streamName, partition, entry.declaredPartitions()).result();
        }

        return entry.ringFor(partition)
                    .fold(() -> materializeIfHeld(streamName, partition, entry, startsEmptyPartition),
                          buffer -> success(buffer));
    }

    /// F1f: a REPLICA's first replicate append at offset 0 for a partition with NOTHING durable (no WAL record, no
    /// sealed segment) materializes outside `reshuffle_concurrency` pacing. Pacing bounds the cost of a history
    /// backfill, and an empty partition has none; pacing it only made a `confirmation_factor` 2 publish to a new
    /// stream time out while the slots were legitimately busy. A partition with data, or whose log cannot be
    /// inspected, stays paced. The budget check still applies.
    private Result<OffHeapRingBuffer> materializeIfHeld(String streamName,
                                                        int partition,
                                                        StreamEntry entry,
                                                        boolean startsEmptyPartition) {
        return switch (placementRoleSupplier.roleFor(streamName, partition)) {
            case OWNER -> buildAndInstall(entry, partition);
            case REPLICA -> startsEmptyPartition && hasNothingDurable(streamName, partition)
                            ? materializeNow(entry, partition, false)
                            : buildAndInstall(entry, partition);
            case NONE -> StreamError.General.PARTITION_NOT_LOCAL.result();
        };
    }

    private boolean hasNothingDurable(String streamName, int partition) {
        return durableWatermark(streamName, partition).filter(watermark -> watermark < 0)
                               .isPresent();
    }

    /// #1596: an append attributed to `provenance` is refused BEFORE the ordered section when this partition's log
    /// already records a strictly later epoch ([StreamError.ProvenanceRegression]) -- a deposed owner's batch that
    /// reaches a replica before the replica's fence high-water has observed the new ownership. Refusing here keeps
    /// the ring and the WAL in step: the in-section refusal ([AppendLog.WalError.EpochRegression]) remains for the
    /// race with a concurrent newer-epoch append, and runs after the ring has assigned the offset. An unattributed
    /// append, a partition without a log, or an unreadable last entry passes (the log's own order check decides).
    private Result<Unit> provenanceAdmits(String streamName, int partition, Option<Epoch> provenance) {
        return provenance.flatMap(epoch -> lastRecordedEpoch(streamName, partition).filter(recorded -> recorded.isStrictlyAfter(epoch))
                                                            .map(recorded -> new StreamError.ProvenanceRegression(streamName,
                                                                                                                  partition,
                                                                                                                  epoch,
                                                                                                                  recorded)))
                         .map(StreamError::<Unit> result)
                         .or(Result::unitResult);
    }

    /// O(1): the log's cached last key ([AppendLog#lastEpochKey]), never a walk of the history (#2201 A-01, the guard reads it on every
    /// owner append).
    private Option<Epoch> lastRecordedEpoch(String streamName, int partition) {
        return walFor(streamName, partition).flatMap(AppendLog::lastEpochKey)
                     .flatMap(key -> ProvenanceEntry.rankOf(key).option());
    }

    /// The owner-epoch history of this node's copy of `(streamName, partition)`, oldest first (#1596): empty when
    /// the partition keeps no log here or its log records none. A failure only for a history this codec did not
    /// write.
    public Result<List<ProvenanceEntry>> epochHistory(String streamName, int partition) {
        return walFor(streamName, partition).map(wal -> Result.allOf(wal.epochHistory()
                                                                        .stream()
                                                                        .map(ProvenanceEntry::provenanceEntry)
                                                                        .toList()))
                     .or(() -> success(List.of()));
    }

    /// The owner epoch this node's WAL history records for the record at `offset` (the last history entry starting at or below it), or none
    /// for a copy that keeps no log or records none (#2087 B4-cut: part of a checkpoint's lineage identity).
    public Option<Epoch> epochAt(String streamName, int partition, long offset) {
        return epochHistory(streamName, partition).option()
                           .flatMap(history -> Option.from(history.stream()
                                                                  .filter(entry -> entry.startOffset() <= offset)
                                                                  .reduce((earlier, later) -> later)))
                           .map(ProvenanceEntry::rank);
    }

    /// What this node's copy of `(streamName, partition)` says about its records' provenance (#1596): the input of
    /// [org.pragmatica.aether.stream.provenance.ProvenanceComparison] for the promotion gate and cold-restart
    /// detection. `low` is the lowest offset held locally, `head` the highest (`-1` for none).
    ///
    /// [Option#none] for a partition that keeps no log here (Forge, the explicit non-durable opt-in): provenance
    /// applies ONLY to WAL-backed, durable partitions (CTO ruling for rc4). A log-less copy records no history, so
    /// comparing it would read `HISTORY_MISSING` and flag every such partition; it makes no durability claim and
    /// keeps its behaviour from before provenance, so a caller (the promotion gate, AD7) excludes it from the
    /// comparison instead of flagging it.
    public Result<Option<LogProvenance>> localProvenance(String streamName, int partition) {
        return walFor(streamName, partition).map(_ -> provenanceOf(streamName, partition).map(Option::some))
                     .or(() -> success(none()));
    }

    private Result<LogProvenance> provenanceOf(String streamName, int partition) {
        return epochHistory(streamName, partition).map(history -> LogProvenance.logProvenance(LogProvenance.baseOf(history),
                                                                                              earliestRetainedOffset(streamName,
                                                                                                                     partition),
                                                                                              nextExpectedOffset(streamName,
                                                                                                                 partition) - 1,
                                                                                              history));
    }

    /// Install a catch-up source's owner-epoch slice, apply the page, and settle the install (#1596, spec #1569
    /// §7.5.1; #1638 F1). The one entry point of a catch-up apply ([AlignedRecovery#applyAttributed]), so no caller
    /// can apply without the install or forget to settle it.
    ///
    /// The slice is the source's entries covering `[base, toOffset]`, read by the source AFTER the records it served,
    /// so they cover every one of them; it is installed first ([#installProvenance]), and nothing of the page is
    /// applied when that fails. When `apply` then fails, the entries THIS install recorded that no record reaches are
    /// dropped ([#trimProvenance]), so the retry installs cleanly and the copy is never ranked by an epoch it did not
    /// receive; a trim that fails is logged, and the next open trims whatever it left.
    public Result<Long> applyAttributed(String streamName,
                                        int partition,
                                        long fromOffset,
                                        long toOffset,
                                        List<ProvenanceEntry> slice,
                                        AlignedRecovery.PageApply apply) {
        return installProvenance(streamName, partition, fromOffset, toOffset, slice).flatMap(installed -> settle(installed,
                                                                                                                 apply.apply()));
    }

    /// [#applyAttributed] for a page the committed owner answered ([AlignedRecovery#applyOwnerAttributed]): an empty slice is
    /// replaced by the committed epochs' provenance first ([#vouchedOrCommitted]).
    public Result<Long> applyOwnerAttributed(String streamName,
                                             int partition,
                                             long fromOffset,
                                             long toOffset,
                                             Epoch ownerEpoch,
                                             List<ProvenanceEntry> slice,
                                             AlignedRecovery.PageApply apply) {
        return applyAttributed(streamName,
                               partition,
                               fromOffset,
                               toOffset,
                               vouchedOrCommitted(streamName, partition, toOffset, ownerEpoch, slice),
                               apply);
    }

    /// [#applyAttributed] for records from a place that carries no provenance ([#installUnattributed]).
    public Result<Long> applyUnattributed(String streamName,
                                          int partition,
                                          long toOffset,
                                          AlignedRecovery.PageApply apply) {
        return installUnattributed(streamName, partition, toOffset).flatMap(installed -> settle(installed, apply.apply()));
    }

    /// I-27 (#1759, CTO D1): the lowest offset of the page `[fromOffset, toOffset]` a later epoch re-assigned, judged on every
    /// epoch the source's `slice` records by 6a's min-over-history rule ([EpochValidation#reassignedFrom]): a recorded range
    /// `(e_k, [s_k, end_k))` that reaches into the page holds the replaced lineage from `max(s_k, reassignedFrom(starts, e_k))`
    /// when that lies inside it. The activating owner installs nothing at or above it ([AlignedRecovery#reassignedFrom]): a
    /// replica that kept a deposed epoch's tail serves it from its WAL, vouched by its own history, and the tail is not taken.
    ///
    /// Unlike the doubt of a copy ([#recordedDoubtStart]), a range with NO committed start after its epoch is not judged
    /// re-assigned: the activating owner's own epoch is pending -- its start is committed only after this catch-up -- and is
    /// treated as not started, so the records of the epoch it succeeds are what it catches up on. An empty slice records no
    /// epoch, and judges nothing. [guess: an empty slice (a log-less source) is not clipped; the N13 install compare stays its
    /// guard. Clipping it from the lowest committed start would refuse every catch-up from a log-less peer.]
    public Option<Long> reassignedFrom(String streamName,
                                       int partition,
                                       long fromOffset,
                                       long toOffset,
                                       List<ProvenanceEntry> slice) {
        var starts = committedEpochStarts.startsOf(streamName, partition);
        var ranges = slice.stream().map(entry -> new RecordedRange(entry.rank(), entry.startOffset())).toList();

        return Option.from(IntStream.range(0,
                                           ranges.size())
                                    .filter(i -> rangeEnd(ranges, i, toOffset) > fromOffset)
                                    .mapToObj(i -> reassignedInside(ranges.get(i),
                                                                    rangeEnd(ranges, i, toOffset),
                                                                    starts))
                                    .flatMap(Option::stream)
                                    .min(Long::compare));
    }

    private static Option<Long> reassignedInside(RecordedRange range, long end, List<EpochStart> starts) {
        return EpochValidation.reassignedFrom(starts,
                                              range.epoch())
                              .map(reassigned -> Math.max(range.from(),
                                                          reassigned))
                              .filter(bound -> bound < end);
    }

    private Result<Long> settle(InstalledSlice installed, Result<Long> applied) {
        return applied.onSuccess(_ -> releaseProvenance(installed))
                      .onFailure(_ -> trimAfterFailedApply(installed));
    }

    /// Recovery: FER -- a trim that fails is logged, and the next open trims (trim at open) whatever it left.
    @Contract
    private void trimAfterFailedApply(InstalledSlice installed) {
        trimProvenance(installed).onFailure(cause -> log.warn("Stream {}[{}]: trimming provenance after a failed apply failed: {}",
                                                              installed.streamName(),
                                                              installed.partition(),
                                                              cause.message()));
    }

    /// Install a catch-up source's owner-epoch slice before its records are applied (#1596, spec #1569 §7.5.1).
    /// Production reaches it through [#applyAttributed] only.
    ///
    /// N13 first: this copy's provenance must equal the slice's over every offset it already holds up to
    /// `toOffset` -- the spec's `[base, fromOffset - 1]`, widened to the held overlap a re-verifying pull covers.
    /// On a mismatch nothing is installed or applied, [StreamError.ProvenanceMismatch] is returned, and the
    /// mismatch is recorded twice: at once, by quarantining the partition locally at the first differing offset
    /// (#1505 F2: nothing at or past it is acked or promoted here), and durably, by raising `MARKED_DIVERGED` for
    /// this copy on the partition flag ([PartitionFlags]), which survives a restart and blocks the partition
    /// cluster-wide until operator resolution (AD14).
    ///
    /// Then every slice entry starting in `[fromOffset, toOffset]` that this log does not already hold is recorded, in
    /// order; one it already holds (same key, same start) is skipped, so a re-install is idempotent. The returned
    /// [InstalledSlice] names what this install recorded and every entry of its range it relies on (#1638 F1); it
    /// stays pending until settled by [#releaseProvenance] or [#trimProvenance]. A partition that keeps no log records
    /// no provenance, and this is a no-op for it.
    ///
    /// #2299: the slice is installed onto the log the page is written into, so a partition not materialized yet is
    /// materialized first ([#logForInstall]); installing onto no log and letting the page's first append create it
    /// dropped the source's history and made the next live append raise `HISTORY_MISSING`.
    public Result<InstalledSlice> installProvenance(String streamName,
                                                    int partition,
                                                    long fromOffset,
                                                    long toOffset,
                                                    List<ProvenanceEntry> slice) {
        return logForInstall(streamName, partition, fromOffset).map(wal -> installProvenance(wal,
                                                                                             streamName,
                                                                                             partition,
                                                                                             fromOffset,
                                                                                             toOffset,
                                                                                             slice))
                            .or(() -> success(emptyInstall(streamName, partition)));
    }

    /// I-25 (#1938): a committed owner that keeps no log (a log-less owner under the non-durable opt-in, Forge) vouches an EMPTY
    /// history for the records it serves. Installed as it is, the copy would hold records with no history, the next re-verify
    /// would compare it unequal with every source at offset 0 (`HISTORY_MISSING`), quarantine it and refuse its repair for good.
    /// So an empty slice is replaced by the committed epochs' provenance up to `toOffset` ([#committedProvenance]), on BOTH
    /// sides of the N13 compare: the copy installs it, and every later page from the same source is compared against it. Only
    /// for an answer of the committed owner ([#applyOwnerAttributed], v2858a R1): another source's records may be of an older
    /// lineage, and the committed epochs would label them as the committed owner's. A non-empty slice is the source's own
    /// history and is used as it is. Nothing committed (no record, or a factory that is not wired to the cluster) leaves the
    /// slice empty, as before.
    private List<ProvenanceEntry> vouchedOrCommitted(String streamName,
                                                     int partition,
                                                     long toOffset,
                                                     Epoch ownerEpoch,
                                                     List<ProvenanceEntry> slice) {
        return slice.isEmpty()
               ? committedProvenance(startsUpTo(committedEpochStarts.startsOf(streamName, partition), ownerEpoch),
                                     toOffset)
               : slice;
    }

    /// The starts of `ownerEpoch` and below: the epochs the owner read by the identity check had committed (v2858c R1). A later
    /// start, committed after that read, belongs to the epoch that re-assigned the owner's tail, not to the owner's records.
    private static List<EpochStart> startsUpTo(List<EpochStart> starts, Epoch ownerEpoch) {
        return starts.stream()
                     .filter(start -> start.epoch()
                                           .compareTo(ownerEpoch) <= 0)
                     .toList();
    }

    /// The provenance the committed starts assert for offsets up to `toOffset` (spec #1569 §7.5.1a, the 6a contract): entry
    /// `i` is attributed to `epoch_i` from `start_i` iff `coversFrom_i == epoch_i`. A folded entry's start belongs to its
    /// `coversFrom`, not to its own epoch, so it gets no entry and its range reads UNDEFINED below the history's base (the
    /// record's cap folds only into the OLDEST kept entry, so no attributed entry before it extends over that range). An
    /// epoch whose range is empty (the next epoch began at the same offset: it wrote nothing) is skipped, as an owner with a
    /// log records an epoch only at its first write; an epoch beginning above `toOffset` attributes nothing here.
    static List<ProvenanceEntry> committedProvenance(List<EpochStart> starts, long toOffset) {
        return IntStream.range(0,
                               starts.size())
                        .filter(i -> starts.get(i)
                                           .coversFrom()
                                           .equals(starts.get(i).epoch()))
                        .filter(i -> starts.get(i)
                                           .startOffset() <= toOffset)
                        .filter(i -> i == starts.size() - 1 || starts.get(i + 1)
                                                                     .startOffset() > starts.get(i)
                                                                                            .startOffset())
                        .mapToObj(i -> ownedProvenance(starts.get(i).epoch(),
                                                       starts.get(i).startOffset()))
                        .toList();
    }

    /// The log a catch-up page starting at `fromOffset` is written into: the partition's own when it is materialized,
    /// else the one the page's first append would materialize through the same resolution ([#resolveAppendTarget],
    /// F1f included), built now so the install lands on it. A partition this node cannot materialize (not held here,
    /// budget-deferred, paced) has no log to install onto, and its refusal is absorbed here (design-out): the page's first
    /// append resolves the same target and returns the same refusal, so nothing of the page is applied and the failure
    /// still reaches the backfill, which retries.
    private Option<AppendLog> logForInstall(String streamName, int partition, long fromOffset) {
        return walFor(streamName, partition).orElse(() -> materializedLog(streamName, partition, fromOffset));
    }

    private Option<AppendLog> materializedLog(String streamName, int partition, long fromOffset) {
        return resolveStreamEntry(streamName).flatMap(held -> catchUpTarget(held, partition, fromOffset))
                                 .option()
                                 .flatMap(_ -> walFor(streamName, partition));
    }

    /// A page from offset 0 is the replicate append [#appendReplicatedAt] marks as starting an empty partition.
    private Result<OffHeapRingBuffer> catchUpTarget(StreamEntry entry, int partition, long fromOffset) {
        return resolveAppendTarget(entry.config().name(),
                                   partition,
                                   entry,
                                   fromOffset == 0L);
    }

    private Result<InstalledSlice> installProvenance(AppendLog wal,
                                                     String streamName,
                                                     int partition,
                                                     long fromOffset,
                                                     long toOffset,
                                                     List<ProvenanceEntry> slice) {
        var sourceBase = LogProvenance.baseOf(slice);
        var source = LogProvenance.logProvenance(sourceBase, sourceBase, toOffset, slice);

        return provenanceOf(streamName, partition).flatMap(local -> refuseMismatch(streamName,
                                                                                   partition,
                                                                                   ProvenanceComparison.firstDivergence(local,
                                                                                                                        source,
                                                                                                                        0,
                                                                                                                        Math.min(local.head(),
                                                                                                                                 toOffset))))
                           .flatMap(_ -> startsIn(slice, fromOffset, toOffset))
                           .flatMap(claimed -> recordClaimed(wal, streamName, partition, claimed));
    }

    private static Result<List<AppendLog.EpochStart>> startsIn(List<ProvenanceEntry> slice,
                                                               long fromOffset,
                                                               long toOffset) {
        return Result.allOf(slice.stream()
                                 .filter(entry -> entry.startOffset() >= fromOffset && entry.startOffset() <= toOffset)
                                 .map(entry -> entry.key()
                                                    .map(key -> new AppendLog.EpochStart(key,
                                                                                         entry.startOffset())))
                                 .toList());
    }

    private Result<Unit> refuseMismatch(String streamName, int partition, Option<Long> divergence) {
        return divergence.map(offset -> quarantineMismatch(streamName, partition, offset))
                         .or(Result::unitResult);
    }

    private Result<Unit> quarantineMismatch(String streamName, int partition, long offset) {
        new PartitionQuarantine(streamName, partition).recordDivergence(offset);
        standing(streamName).provenanceMismatchAt().merge(partition, offset, Math::min);

        return new StreamError.ProvenanceMismatch(streamName, partition, offset).result();
    }

    /// Records, in order, the `claimed` entries this log does not already hold (#1638 B1): an entry already present --
    /// same key, same start -- is skipped, so re-installing a page (a retry after a failed apply, an overlapping pull)
    /// is idempotent. The first refusal stops the install and drops what it had recorded, as a failed apply would.
    ///
    /// #1638 F1: recording and registering the install happen under the partition's [PartitionState.Standing#pendingInstalls] list, as does
    /// every trim, so a trim always sees every install that has recorded or skipped an entry it might drop.
    private Result<InstalledSlice> recordClaimed(AppendLog wal,
                                                 String streamName,
                                                 int partition,
                                                 List<AppendLog.EpochStart> claimed) {
        var pending = pending(new PartitionRef(streamName, partition));

        synchronized (pending) {
            var held = wal.epochHistory();
            var recorded = new ArrayList<AppendLog.EpochStart>();
            var outcome = Result.unitResult();

            for (var entry : claimed) {
                if (outcome.isSuccess() && !held.contains(entry)) {
                    outcome = wal.recordEpochStart(entry.key(),
                                                   entry.startOffset(),
                                                   ProvenanceEntry.ORDER)
                                 .onSuccess(_ -> recorded.add(entry));
                }
            }

            var installed = InstalledSlice.installedSlice(streamName, partition, recorded, claimed);

            pending.add(installed);

            return outcome.fold(cause -> trimProvenance(installed).flatMap(_ -> cause.result()),
                                _ -> Result.success(installed));
        }
    }

    /// Settles a page that applied (#1638 F1): its install is no longer pending, so its entries no longer shield
    /// themselves from another install's trim -- a record now reaches each one it relied on.
    public Unit releaseProvenance(InstalledSlice installed) {
        var pending = pending(installed.ref());

        synchronized (pending) {
            pending.remove(installed);

            return unit();
        }
    }

    /// Settles a page whose apply failed (#1638 B1, F1): drops the entries THIS install recorded that no held record
    /// reaches, except one another pending install also relies on -- recorded or found already held. Never an entry it
    /// did not record: another catch-up's entries above the head are that catch-up's to settle. A partition that keeps
    /// no log has nothing to trim.
    public Result<Unit> trimProvenance(InstalledSlice installed) {
        var pending = pending(installed.ref());

        synchronized (pending) {
            pending.remove(installed);
            var shielded = pending.stream().flatMap(other -> other.claimed()
                                                                  .stream()).collect(Collectors.toSet());
            var droppable = installed.recorded().stream().filter(entry -> !shielded.contains(entry)).toList();

            return walFor(installed.streamName(),
                          installed.partition()).map(wal -> wal.dropEpochStartsAboveHead(nextExpectedOffset(installed.streamName(),
                                                                                                            installed.partition()) - 1,
                                                                                         droppable))
                         .or(Result::unitResult);
        }
    }

    /// The partition's pending installs, and its lock; read and changed only while holding it.
    private List<InstalledSlice> pending(PartitionRef ref) {
        return standing(ref.streamName()).pendingInstalls()
                       .computeIfAbsent(ref.partition(),
                                        _ -> new ArrayList<>());
    }

    /// One catch-up's install of a source slice (#1638 F1): the entries it `recorded`, and every entry of its range it
    /// `claimed` -- recorded, or skipped because the log already held it. Only the recorded ones are its to trim; the
    /// claimed ones are shielded from any other install's trim while it is pending.
    public record InstalledSlice(String streamName,
                                 int partition,
                                 List<AppendLog.EpochStart> recorded,
                                 List<AppendLog.EpochStart> claimed) {
        public InstalledSlice {
            recorded = List.copyOf(recorded);
            claimed = List.copyOf(claimed);
        }

        static InstalledSlice installedSlice(String streamName,
                                             int partition,
                                             List<AppendLog.EpochStart> recorded,
                                             List<AppendLog.EpochStart> claimed) {
            return new InstalledSlice(streamName, partition, recorded, claimed);
        }

        private PartitionRef ref() {
            return new PartitionRef(streamName, partition);
        }
    }

    /// The seam every catch-up apply lands through (#1505, #1596): records are appended unattributed and fenced with
    /// the partition's current owner epoch, inside [#applyAttributed] / [#applyUnattributed], which install the
    /// source's slice first and settle it after.
    public AlignedRecovery alignedRecovery() {
        return AlignedRecovery.alignedRecovery((streamName, partition, offset, payload, timestamp) -> appendCaughtUp(streamName,
                                                                                                                     partition,
                                                                                                                     offset,
                                                                                                                     payload,
                                                                                                                     timestamp,
                                                                                                                     ownerEpochSource.currentOwnerEpoch(streamName,
                                                                                                                                                        partition)),
                                               this::applyAttributed,
                                               this::applyOwnerAttributed,
                                               this::applyUnattributed,
                                               this::reassignedFrom);
    }

    /// Records about to be applied up to `toOffset` carry no provenance (#1596: a sealed segment without a slice).
    /// When they reach past this copy's head, `UNKNOWN(d)` -- a fresh `d`, floored at the last epoch this log records
    /// -- is recorded at the head + 1 before they are appended, and `HISTORY_INCOMPLETE` is raised for this copy:
    /// the range equals no other copy's, so any comparison over it fails closed rather than attributing the records
    /// to whichever epoch came before them. A partition without a log records nothing; records that land at or
    /// below the head are verified against what is held and need nothing. Production reaches it through
    /// [#applyUnattributed] only; the install is pending until settled, like [#installProvenance]'s.
    ///
    /// The head is read outside the partition's ordered section: a live append landing between that read and the
    /// replay's first append makes the replay's appends at those offsets a verification instead, and the unknown
    /// entry then starts above records the live batch attributed -- conservative, never permissive.
    ///
    /// #2299: the head is read from the log the replay writes into, so a partition not materialized yet is
    /// materialized first ([#logForInstall], as an empty partition may be: its head is -1, so the replay starts at 0);
    /// reading it before the log existed recorded nothing and left the replayed records without a history, which the
    /// next live append flagged as `HISTORY_MISSING` instead of `HISTORY_INCOMPLETE`.
    public Result<InstalledSlice> installUnattributed(String streamName, int partition, long toOffset) {
        return logForInstall(streamName, partition, 0L).map(wal -> installUnattributed(wal,
                                                                                       streamName,
                                                                                       partition,
                                                                                       toOffset))
                            .or(() -> success(emptyInstall(streamName, partition)));
    }

    private Result<InstalledSlice> installUnattributed(AppendLog wal, String streamName, int partition, long toOffset) {
        var start = nextExpectedOffset(streamName, partition);

        return toOffset >= start
               ? recordUnattributed(wal, streamName, partition, start)
               : success(emptyInstall(streamName, partition));
    }

    private static InstalledSlice emptyInstall(String streamName, int partition) {
        return InstalledSlice.installedSlice(streamName, partition, List.of(), List.of());
    }

    private Result<InstalledSlice> recordUnattributed(AppendLog wal, String streamName, int partition, long start) {
        var unknown = ProvenanceEpoch.unknown(lastRecordedEpoch(streamName, partition).or(Epoch.ZERO));

        return ProvenanceEntry.provenanceEntry(unknown, start)
                              .key()
                              .flatMap(key -> recordClaimed(wal,
                                                            streamName,
                                                            partition,
                                                            List.of(new AppendLog.EpochStart(key, start))))
                              .onSuccess(_ -> raiseOnce(streamName,
                                                        partition,
                                                        PartitionRecoveryReasonKind.HISTORY_INCOMPLETE,
                                                        "records from offset " + start
                                                       + " were taken from a sealed segment that carries no owner-epoch provenance"));
    }

    /// The owner-epoch fence (#345 item 1d-ii, spec §5b/§6): reject the append when `ownerEpoch` is
    /// STRICTLY older than the `(stream, partition)` domain high-water — the writer is a deposed owner.
    /// Equal-or-newer passes (a genuinely-current owner is never spuriously fenced; its epoch equals
    /// the high-water). Fence-free managers ([Option#none]) always pass. The high-water advances ONLY
    /// by observing committed ownership values (1d-i), never from an append.
    private Result<Unit> ensureNotStale(String streamName, int partition, Epoch ownerEpoch) {
        return epochHighWater.fold(() -> success(unit()),
                                   highWater -> rejectIfStale(highWater, streamName, partition, ownerEpoch));
    }

    private static Result<Unit> rejectIfStale(OwnershipEpochHighWater highWater,
                                              String streamName,
                                              int partition,
                                              Epoch ownerEpoch) {
        var domain = OwnershipDomain.streamPartition(streamName, partition);

        return highWater.isStale(domain, ownerEpoch)
               ? staleRefusal(streamName,
                              partition,
                              ownerEpoch,
                              highWater.highWater(domain).or(ownerEpoch))
               : success(unit());
    }

    /// #2755: a presented [Epoch#ZERO] is no epoch of any owner (committed ownership epochs are above the floor): it is what
    /// the source answers while this node's store holds no ownership record for the arc. That writer is not deposed, it has
    /// not applied its record yet, so it is refused with the transient [StreamError.OwnershipNotApplied], never
    /// [StreamError.StaleEpochAppend]. A real older epoch is a deposed owner, as before.
    private static Result<Unit> staleRefusal(String streamName, int partition, Epoch presented, Epoch current) {
        return presented.equals(Epoch.ZERO)
               ? new StreamError.OwnershipNotApplied(streamName, partition, current).result()
               : new StreamError.StaleEpochAppend(streamName, partition, presented, current).result();
    }

    public Option<OffHeapRingBuffer> partitionBuffer(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).option();
    }

    /// Consumer read of the local ring, bounded by the partition's VISIBLE position (#1235).
    public Result<List<OffHeapRingBuffer.RawEvent>> readLocal(String streamName,
                                                              int partition,
                                                              long fromOffset,
                                                              int maxEvents) {
        return resolvePartitionBuffer(streamName, partition).flatMap(buffer -> buffer.read(fromOffset, maxEvents));
    }

    /// Whether the stream is present on this node (#2960): false once [#onStreamConfigRemove] has removed it, before it tells its
    /// [StreamRemovedListener]. The all-stalled warning is raised only while this holds.
    public boolean streamExists(String streamName) {
        return streams.containsKey(streamName);
    }

    /// Whether `nodeId` is a registered replica of `(streamName, partition)` in the SAME registry the
    /// replication manager sends to and counts acks from (#1235). Gates the appended-head catch-up read:
    /// a node outside the replica set gets a consumer read instead.
    public boolean isRegisteredReplica(String streamName, int partition, NodeId nodeId) {
        return replicationManager.registry()
                                 .replicasFor(streamName, partition)
                                 .stream()
                                 .map(ReplicaDescriptor::nodeId)
                                 .anyMatch(nodeId::equals);
    }

    /// The durable watermark of a partition this node HOLDS (placement makes it owner or replica) but has not
    /// materialized — paced or budget-deferred — so a replication-class read has no ring to answer from. The
    /// higher of the WAL head and the sealed bound, `-1` when it holds nothing durable, read without opening the
    /// log ([AppendLog.Opener#inspect]). None when the partition is materialized, is not held here, is out of
    /// range, or the log cannot be inspected: an unknown watermark is not reported as an empty one, and the
    /// caller answers `PARTITION_NOT_LOCAL` as before.
    ///
    /// The WAL head of the answer is PUBLISHED into [#publishedHeldBounds] as a max (the answer itself keeps the higher of head and
    /// sealed bound; the sealed bound is not a promise about the WAL file), so a later read of this partition's log classifies a bad
    /// frame at or below it as damage (C-A2-5).
    public Option<Long> heldNotMaterializedWatermark(String streamName, int partition) {
        var generation = watermarkGeneration.get();

        return option(streams.get(streamName)).filter(entry -> isHeldWithoutRing(entry, streamName, partition))
                     .flatMap(entry -> publishedHeads(entry, partition, generation))
                     .map(CachedWatermark::watermark);
    }

    private Option<CachedWatermark> publishedHeads(StreamEntry entry, int partition, long generation) {
        return durableHeads(entry.config().name(),
                            partition).onPresent(heads -> publishUnlessSuperseded(StreamEntry.logName(entry.config(),
                                                                                                      partition),
                                                                                  heads.walHead(),
                                                                                  generation));
    }

    /// Atomic per key against [#dropDurableWatermark] and [#setReleasedBound]: a publish that started before a ring install or a
    /// release does not put its head back after them.
    @Contract
    private void publishUnlessSuperseded(String logName, long walHead, long generation) {
        publishedHeldBounds.compute(logName,
                                    (_, current) -> watermarkGeneration.get() == generation
                                                    ? Long.valueOf(Math.max(walHead,
                                                                            option(current).or(AppendLog.NO_HELD_BOUND)))
                                                    : current);
    }

    /// R(F) for the log `logName`: what this process has promised for its file, else none ([AppendLog#NO_HELD_BOUND]).
    private long heldBound(String logName) {
        return option(publishedHeldBounds.get(logName)).or(AppendLog.NO_HELD_BOUND);
    }

    /// Whether a held-but-unmaterialized partition of `streamName` is deferred for lack of off-heap budget (the same
    /// test [#materializePaced] makes first) rather than merely paced; no reshuffle slot frees such a partition.
    public boolean heldBudgetExhausted(String streamName) {
        return option(streams.get(streamName)).filter(entry -> !isSystemStream(streamName))
                     .map(entry -> availableBytes() < perPartitionFloorBytes(entry.config()))
                     .or(false);
    }

    private boolean isHeldWithoutRing(StreamEntry entry, String streamName, int partition) {
        return partition >= 0
               && partition < entry.declaredPartitions()
               && entry.ringFor(partition)
                       .isEmpty()
               && placementRoleSupplier.roleFor(streamName, partition) != Role.NONE;
    }

    /// The WAL head is read by scanning the whole log (~0.1-0.25 s and a file-sized buffer at 260 MiB, measured
    /// 2026-09-30), so an unmaterialized partition's answer is kept for [#DURABLE_WATERMARK_TTL_NANOS]: probes arrive
    /// every few seconds, and nothing writes an unmaterialized partition's log. Dropped when the ring is installed.
    private Option<Long> durableWatermark(String streamName, int partition) {
        return durableHeads(streamName, partition).map(CachedWatermark::watermark);
    }

    /// [#durableWatermark] with the WAL head it was computed from: the answer is the higher of the head and the sealed bound, the
    /// promise about the WAL file is the head alone.
    private Option<CachedWatermark> durableHeads(String streamName, int partition) {
        var ref = new PartitionRef(streamName, partition);
        var now = durableClockNanos.getAsLong();
        var fresh = existingRingScoped(streamName).flatMap(rings -> option(rings.durableWatermarks().get(partition)))
                                      .filter(cached -> now - cached.atNanos() < DURABLE_WATERMARK_TTL_NANOS);

        if (fresh.isPresent()) {
            return fresh;
        }

        var generation = watermarkGeneration.get();

        return readDurableWatermark(streamName, partition).map(heads -> new CachedWatermark(heads.watermark(),
                                                                                            heads.walHead(),
                                                                                            now))
                                   .onPresent(cached -> cacheUnlessSuperseded(ref, cached, generation));
    }

    /// Atomic per key against [#dropDurableWatermark]: the drop bumps the generation BEFORE removing, so a put that
    /// runs after the removal sees the bump and does nothing, and one that ran before it is removed.
    @Contract
    private void cacheUnlessSuperseded(PartitionRef ref, CachedWatermark value, long generation) {
        ringScoped(ref.streamName()).durableWatermarks()
                  .compute(ref.partition(),
                           (_, current) -> watermarkGeneration.get() == generation
                                           ? value
                                           : current);
    }

    @Contract
    private void dropDurableWatermark(PartitionRef ref) {
        watermarkGeneration.incrementAndGet();
        ringScoped(ref.streamName()).durableWatermarks().remove(ref.partition());
        heldScanHints.remove(ref);
    }

    /// R1 (C-A2-5-R1) and X4: a log this process stops holding promises what it held when it closed, `promisedHead()`: a SET, not a
    /// max, because a cut made while materialized lowers it and the release must carry the lowered value. The generation is bumped
    /// first, so a publish that read the log before the release cannot raise it back. A partition with no log leaves R as it was.
    @Contract
    private void setReleasedBound(String logName, Option<AppendLog> wal) {
        watermarkGeneration.incrementAndGet();
        wal.onPresent(closed -> publishedHeldBounds.put(logName, closed.promisedHead()));
    }

    /// The log's files are about to be deleted (destroy, or a losing proposal's WALs): R of every partition's file goes first, so
    /// no later read promises for a file that is gone. The generation is bumped first, as [#setReleasedBound].
    @Contract
    private void forgetPublishedBounds(StreamEntry entry) {
        watermarkGeneration.incrementAndGet();
        IntStream.range(0,
                        entry.declaredPartitions())
                 .forEach(partition -> publishedHeldBounds.remove(StreamEntry.logName(entry.config(),
                                                                                      partition)));
    }

    /// Replaces the clock of the watermark cache's TTL (tests expire the cache without waiting).
    @Contract
    void durableClockNanos(LongSupplier clock) {
        durableClockNanos = clock;
    }

    record CachedWatermark(long watermark, long walHead, long atNanos) {}

    /// The next page of a held partition's WAL scan starts at byte `position`, with offset `nextOffset`.
    record ScanHint(long nextOffset, long position) {}

    /// I-27 (#1759): a replication-class read of a partition this node HOLDS but has not materialized (paced or
    /// budget-deferred, [#heldNotMaterializedWatermark]), served READ-ONLY from its WAL ([AppendLog.Opener#readRange]): no
    /// ring is created and no off-heap budget is taken, so an owner behind such a replica can catch up from it without the
    /// replica materializing. None when the partition is materialized, is not held here, or keeps no log; the caller then
    /// answers as before.
    ///
    /// The page is the records `fromOffset, fromOffset + 1, ...`, contiguous, up to `maxEvents`. A `fromOffset` below the
    /// WAL's lowest record -- a prefix sealed to the tier -- is answered `CursorExpired` naming that record (the sealed
    /// floor's successor when the WAL holds nothing at or above `fromOffset`), so the caller can read the prefix from the
    /// tier. Never a partial range: a torn or damaged frame before the page is full ([AppendLog.WalError.LogDamaged]), a
    /// hole inside the page ([StreamError.WalReplayMismatch]) and an unreadable log each fail the read.
    public Option<Result<List<OffHeapRingBuffer.RawEvent>>> readHeldDurable(String streamName,
                                                                            int partition,
                                                                            long fromOffset,
                                                                            int maxEvents) {
        return option(streams.get(streamName)).filter(entry -> isHeldWithoutRing(entry, streamName, partition))
                     .flatMap(entry -> logs.map(opener -> heldPage(opener,
                                                                   new PartitionRef(streamName, partition),
                                                                   StreamEntry.logName(entry.config(),
                                                                                       partition),
                                                                   fromOffset,
                                                                   maxEvents)));
    }

    /// The owner-epoch history of a held-unmaterialized partition's WAL, READ-ONLY ([AppendLog.Opener#readEpochHistory]):
    /// what a [#readHeldDurable] page is vouched by (#1759). None when the partition is materialized, is not held here, or
    /// keeps no log; a failure when the history cannot be read, which the caller must not answer as an empty one.
    public Option<Result<List<ProvenanceEntry>>> heldEpochHistory(String streamName, int partition) {
        return option(streams.get(streamName)).filter(entry -> isHeldWithoutRing(entry, streamName, partition))
                     .flatMap(entry -> logs.map(opener -> opener.readEpochHistory(StreamEntry.logName(entry.config(),
                                                                                                      partition))
                                                                .flatMap(StreamPartitionManager::provenanceOf)));
    }

    private static Result<List<ProvenanceEntry>> provenanceOf(List<AppendLog.EpochStart> history) {
        return Result.allOf(history.stream().map(ProvenanceEntry::provenanceEntry).toList());
    }

    private Result<List<OffHeapRingBuffer.RawEvent>> heldPage(AppendLog.Opener opener,
                                                              PartitionRef ref,
                                                              String logName,
                                                              long fromOffset,
                                                              int maxEvents) {
        var start = option(heldScanHints.get(ref)).filter(hint -> hint.nextOffset() == fromOffset)
                          .map(ScanHint::position)
                          .or(0L);

        return pageFrom(opener,
                        logName,
                        fromOffset,
                        maxEvents,
                        start,
                        heldBound(logName)).onSuccess(page -> rememberHint(ref, page))
                       .flatMap(page -> contiguousFrom(ref,
                                                       logName,
                                                       fromOffset,
                                                       page.records()));
    }

    /// A page read from a hint that fails, or does not begin at `fromOffset`, is read again from the start of the file: a hint
    /// can be stale (the log was rewritten while materialized), never trusted.
    private static Result<AppendLog.RangePage> pageFrom(AppendLog.Opener opener,
                                                        String logName,
                                                        long fromOffset,
                                                        int maxEvents,
                                                        long start,
                                                        long heldBound) {
        var page = opener.readRange(logName, fromOffset, maxEvents, start, heldBound);

        return start == 0L
               ? page
               : page.filter(StreamError.General.PARTITION_NOT_LOCAL,
                             read -> startsAt(read, fromOffset))
                     .orElse(() -> opener.readRange(logName, fromOffset, maxEvents, 0L, heldBound));
    }

    private static boolean startsAt(AppendLog.RangePage page, long fromOffset) {
        return ! page.records()
                     .isEmpty() && page.records()
                                       .getFirst()
                                       .offset() == fromOffset;
    }

    @Contract
    private void rememberHint(PartitionRef ref, AppendLog.RangePage page) {
        if (!page.records().isEmpty()) {
            heldScanHints.put(ref,
                              new ScanHint(page.records().getLast().offset() + 1,
                                           page.endPosition()));
        }
    }

    private Result<List<OffHeapRingBuffer.RawEvent>> contiguousFrom(PartitionRef ref,
                                                                    String logName,
                                                                    long fromOffset,
                                                                    List<WalRecord> records) {
        if (records.isEmpty()) {
            return belowSealedFloor(ref, fromOffset);
        }

        if (records.getFirst().offset() > fromOffset) {
            return new StreamError.CursorExpired(fromOffset,
                                                 records.getFirst().offset(),
                                                 RemovalCause.RETENTION).result();
        }

        return firstHole(records, fromOffset).<Result<List<OffHeapRingBuffer.RawEvent>>> map(i -> new StreamError.WalReplayMismatch(ref.streamName(),
                                                                                                                                    ref.partition(),
                                                                                                                                    Path.of(logName),
                                                                                                                                    fromOffset + i,
                                                                                                                                    records.get(i)
                                                                                                                                           .offset()).result())
                        .or(() -> success(records.stream()
                                                 .map(record -> OffHeapRingBuffer.RawEvent.rawEvent(record.offset(),
                                                                                                    record.payload(),
                                                                                                    record.timestampMillis()))
                                                 .toList()));
    }

    private static Option<Integer> firstHole(List<WalRecord> records, long fromOffset) {
        return Option.from(IntStream.range(0,
                                           records.size())
                                    .filter(i -> records.get(i)
                                                        .offset() != fromOffset + i)
                                    .boxed()
                                    .findFirst());
    }

    /// The WAL holds nothing at or above `fromOffset`: the read is past the end, unless the sealed floor covers it -- the WAL's
    /// prefix was sealed to the tier and compacted away -- in which case the tier holds it.
    private Result<List<OffHeapRingBuffer.RawEvent>> belowSealedFloor(PartitionRef ref, long fromOffset) {
        var floor = lastSealedOffset.lastSealedOffset(ref.streamName(), ref.partition());

        return fromOffset <= floor
               ? new StreamError.CursorExpired(fromOffset, floor + 1, RemovalCause.RETENTION).result()
               : success(List.of());
    }

    private Option<DurableHeads> readDurableWatermark(String streamName, int partition) {
        var sealed = lastSealedOffset.lastSealedOffset(streamName, partition);

        return logs.fold(() -> Option.some(new DurableHeads(AppendLog.NO_HELD_BOUND, sealed)),
                         opener -> walHead(opener, streamName, partition).map(head -> new DurableHeads(head,
                                                                                                       Math.max(head,
                                                                                                                sealed))));
    }

    /// The WAL head of a partition's log and the durable watermark answered for it (the higher of that head and the sealed bound).
    private record DurableHeads(long walHead, long watermark) {}

    /// The opener of the paths that open a log this process holds no live handle of (boot, materialize, adoption): every open carries
    /// R(F) of its log, so a published 4 over a damaged frame 4 refuses instead of cutting to 3 (C-A2-5 G1).
    private Option<AppendLog.Opener> promisingLogs() {
        return logs.map(opener -> opener.promising(this::heldBound));
    }

    /// The head of the WAL of the stream's CURRENT life (#1278 review): no stream entry, no WAL of its to read.
    private Option<Long> walHead(AppendLog.Opener opener, String streamName, int partition) {
        return option(streams.get(streamName)).flatMap(entry -> heldWalHead(opener,
                                                                            StreamEntry.logName(entry.config(),
                                                                                                partition)));
    }

    /// The head of log `logName` read under R(F): a file that holds less than this process promised fails the look, so the watermark
    /// is unknown rather than lower (C-A2-5, F1b).
    private Option<Long> heldWalHead(AppendLog.Opener opener, String logName) {
        return opener.inspect(logName,
                              heldBound(logName))
                     .map(AppendLog.LogExtent::headOffset)
                     .option();
    }

    /// Replication read of the local ring, bounded by the APPENDED head (#1235): serves replica catch-up
    /// and survivor pulls, which must see events that are not yet visible, and the entity log fold, whose
    /// head is the appended head. Never a consumer path.
    public Result<List<OffHeapRingBuffer.RawEvent>> readAppended(String streamName,
                                                                 int partition,
                                                                 long fromOffset,
                                                                 int maxEvents) {
        return resolvePartitionBuffer(streamName, partition).flatMap(buffer -> buffer.readAppended(fromOffset, maxEvents));
    }

    public Option<StreamInfo> streamInfo(String streamName) {
        return option(streams.get(streamName)).map(entry -> buildStreamInfo(streamName, entry));
    }

    public List<StreamInfo> listStreams() {
        return streams.entrySet()
                      .stream()
                      .map(e -> buildStreamInfo(e.getKey(),
                                                e.getValue()))
                      .toList();
    }

    /// Cheap point-in-time view of per-node hydration state (#265 increment 0 — the §6 regression
    /// sensor). Assembled ON REQUEST from the live `streams` map and the budget counters; adds NO
    /// hot-path accounting. Per stream it reports partitions declared, rings materialized, floor bytes
    /// allocated, and the placement-role counts under the current supplier; per node it reports total
    /// allocated / max budget and whether the pool is over budget.
    public HydrationSnapshot hydrationSnapshot() {
        var allocated = totalAllocatedBytes.get();
        var streamViews = streams.entrySet().stream().map(e -> streamHydration(e.getKey(), e.getValue())).toList();
        var deferred = streamViews.stream().mapToLong(StreamHydration::partitionsDeferred).sum();
        var overCeiling = (int) streamViews.stream().filter(StreamHydration::overCeiling).count();
        var clusterSize = clusterSizeSupplier.getAsInt();
        var guard = aggregateGuard(clusterSize);
        var currentSlots = currentAggregateSlots();
        var headroom = guard < 0
                       ? -1L
                       : guard - currentSlots;

        return new HydrationSnapshot(allocated,
                                     maxTotalBytes,
                                     allocated > maxTotalBytes,
                                     deferred,
                                     MAX_PARTITIONS_PER_STREAM_CEILING,
                                     guard,
                                     currentSlots,
                                     headroom,
                                     overCeiling,
                                     scheduler.releaseCandidacy().size(),
                                     releasedSinceBoot.get(),
                                     (long)(scheduler.systemMaterializeQueue()
                                                     .size() + scheduler.appMaterializeQueue()
                                                                        .size()),
                                     streamViews);
    }

    /// Assemble one stream's hydration view. `ringsMaterialized` is the count of partition rings actually
    /// built locally ({@link StreamEntry#ringsMaterialized}) — with placement-gating (#265 increment 2) it
    /// diverges from `partitionsDeclared` on a node that is not OWNER/REPLICA of every partition.
    /// `partitionsDeferred` (#265 increment 3) is the count of partitions this node SHOULD hold
    /// (OWNER/REPLICA) but has NOT yet materialized — clamped at zero so the create-time-materialized /
    /// supplier-flipped-to-NONE gate/release asymmetry never reports negative. It unifies the two defer
    /// causes: budget-deferred (spec §6) and pre-membership (spec §5.4). Floor bytes are the per-partition
    /// floor times the materialized ring count (the REAL off-heap cost of this stream on this node), through the one checked
    /// product [#floorBytes] (#3390 F2). Its refusal IS reachable here: a same-life `[hot]` change is adopted onto the live
    /// rings, and the adopted config's floor product can pass a long; the report then shows `Long.MAX_VALUE` (a bound, never
    /// a wrapped value) so a report cannot fail (pinned by `FloorOverflow#snapshot_floorPastALong_reportsTheLongBound_notZero`).
    private StreamHydration streamHydration(String name, StreamEntry entry) {
        var declared = entry.config().partitions();
        var materialized = entry.ringsMaterialized();
        var deferred = Math.max(0, heldCount(name, declared) - materialized);

        return new StreamHydration(name,
                                   declared,
                                   materialized,
                                   deferred,
                                   floorBytes(entry.config(), materialized).or(Long.MAX_VALUE),
                                   declared > MAX_PARTITIONS_PER_STREAM_CEILING,
                                   roleCounts(name, declared));
    }

    /// Placement-role tally across a stream's declared partitions under the current supplier (#265
    /// increment 1). Cheap — one supplier call per partition, absent roles simply do not appear.
    private Map<ReplicaSetController.Role, Long> roleCounts(String streamName, int partitions) {
        return IntStream.range(0, partitions)
                        .mapToObj(partition -> placementRoleSupplier.roleFor(streamName, partition))
                        .collect(Collectors.groupingBy(role -> role,
                                                       Collectors.counting()));
    }

    /// Cheap point-in-time per-partition WAL + retention-floor view (#634-3) — the [#hydrationSnapshot]
    /// pattern: assembled ON REQUEST from the live `streams` map, adds NO hot-path accounting. Per
    /// MATERIALIZED partition it reports the WAL's [AppendLog.WalStats] (absent on the no-WAL path),
    /// the ring tail (earliest offset still retained in memory) and the durable sealed bound — two of
    /// the three floors the #634-4 invariant spans; the third (the entity checkpoint floor) lives in
    /// consensus KV and is joined by the node-side assembler, which is also where the invariant itself
    /// is evaluated (a checker that cannot see all three floors is a lying sensor, per the ticket).
    public WalSnapshot walSnapshot() {
        return new WalSnapshot(streams.entrySet()
                                      .stream()
                                      .map(entry -> streamWalView(entry.getKey(),
                                                                  entry.getValue()))
                                      .filter(view -> !view.partitions()
                                                           .isEmpty())
                                      .toList());
    }

    private StreamWalView streamWalView(String name, StreamEntry entry) {
        var partitions = IntStream.range(0,
                                         entry.declaredPartitions())
                                  .mapToObj(partition -> partitionWalView(name, partition, entry))
                                  .flatMap(Option::stream)
                                  .toList();

        return new StreamWalView(name, partitions);
    }

    /// #1730: every partition materialized on this node with its appended head — what the owner's ISR maintenance
    /// ([org.pragmatica.aether.stream.replication.IsrMonitor]) measures replica lag against.
    public List<PartitionHead> materializedHeads() {
        return streams.entrySet()
                      .stream()
                      .flatMap(entry -> entry.getValue()
                                             .materialized()
                                             .entrySet()
                                             .stream()
                                             .map(partition -> new PartitionHead(entry.getKey(),
                                                                                 partition.getKey(),
                                                                                 partition.getValue()
                                                                                          .ring()
                                                                                          .headOffset())))
                      .toList();
    }

    public record PartitionHead(String streamName, int partition, long head) {}

    /// [Option#none] for a partition this node has not materialized — nothing local exists to report,
    /// and reporting zeros would be indistinguishable from a real empty WAL.
    private Option<PartitionWalView> partitionWalView(String streamName, int partition, StreamEntry entry) {
        return Option.option(entry.materialized().get(partition)).map(materialized -> toWalView(streamName,
                                                                                                partition,
                                                                                                materialized));
    }

    /// One materialized partition's view (extracted per the lambda-format rule). The ring tail is
    /// reported as `-1` for an EMPTY ring — review catch: `tailOffset()` is raw slot state, `0` on a
    /// ring that never held a record, which would satisfy any covered-from check and silently declare
    /// a restarted-empty partition healthy under a committed checkpoint, the exact blind spot the
    /// retention surface exists to expose. Emptiness is judged by the head: allocation seeds
    /// `headOffset = -1`, and a negative head means no record was ever appended.
    private PartitionWalView toWalView(String streamName,
                                       int partition,
                                       StreamEntry.MaterializedPartition materialized) {
        var ring = materialized.ring();
        var ringTail = ring.headOffset() < 0
                       ? -1L
                       : ring.tailOffset();

        return new PartitionWalView(partition,
                                    materialized.wal().map(AppendLog::stats),
                                    ringTail,
                                    lastSealedOffset.lastSealedOffset(streamName, partition));
    }

    /// Per-node WAL/floors view: one entry per stream with at least one materialized partition.
    public record WalSnapshot(List<StreamWalView> streams) {}

    public record StreamWalView(String stream, List<PartitionWalView> partitions) {}

    /// @param wal                  the partition WAL's counters, absent on the no-WAL (non-durable) path
    /// @param ringTailOffset       earliest offset still retained in the in-memory ring, `-1` when empty
    /// @param sealedThroughOffset  durable sealed bound (`-1` when nothing sealed) — the same value that
    ///                             drives WAL truncation, reported so the operator sees the floor the
    ///                             truncation watermark chases
    public record PartitionWalView(int partition,
                                   Option<AppendLog.WalStats> wal,
                                   long ringTailOffset,
                                   long sealedThroughOffset) {}

    /// Adapt this manager to the narrow {@link org.pragmatica.aether.stream.replication.StreamCatalog}
    /// consumed by `ReplicaSetController`. Exposes `(name, partitions, replicationFactor, confirmationFactor)` per
    /// stream — placement uses `replicationFactor`, while `confirmationFactor` (the write-
    /// ack requirement) is carried for the in-sync gate. Neither is carried by {@link StreamInfo}, so
    /// the controller cannot be fed by `listStreams()` alone; this accessor reads them straight from
    /// each stream's config.
    public org.pragmatica.aether.stream.replication.StreamCatalog replicaCatalog() {
        return new org.pragmatica.aether.stream.replication.StreamCatalog() {
            @Override
            public List<org.pragmatica.aether.stream.replication.StreamCatalog.StreamSpec> streams() {
                return StreamPartitionManager.this.streams.values()
                                             .stream()
                                             .map(entry -> entry.config())
                                             .map(config -> new StreamSpec(config.name(),
                                                                           config.partitions(),
                                                                           config.replicationFactor(),
                                                                           config.confirmationFactor()))
                                             .toList();
            }
        };
    }

    /// Ring age tick (PR-0c, owner ruling Q8 A): evicts, from every materialized ring of a stream that declares a
    /// finite max age, the events older than that age, handing them to the eviction listener exactly as space
    /// eviction does (every evictee is still sealed). `AetherNode` schedules it every `RING_AGE_TICK_INTERVAL`.
    /// Takes at most [#RING_AGE_BATCH_EVENTS] events and [#RING_AGE_BATCH_BYTES] bytes from a ring per tick; the rest
    /// of what has aged out waits for the next tick. Calls [OffHeapRingBuffer#evictByAge] and nothing else: `applyRetention` and the tier-aware path stay unwired.
    /// Excluded: an `entity:` ring (it keeps space eviction, its sealed segments are protected by the checkpoint
    /// floor), a stream that declares no age (a `count`-, `size`- or API-default stream; #2201 I-12) and a stream whose
    /// retention mode is `UNKNOWN` (a rule this node cannot read is not authority to evict, #964). Returns the
    /// number of rings swept.
    public int evictRingsByAge() {
        return streams.values()
                      .stream()
                      .filter(StreamPartitionManager::hasRingAgeBound)
                      .mapToInt(StreamPartitionManager::evictEntryByAge)
                      .sum();
    }

    private static boolean hasRingAgeBound(StreamEntry entry) {
        return ! isEntityStream(entry)
               && declaresMaxAge(entry)
               && readsRetentionRule(entry);
    }

    private static boolean readsRetentionRule(StreamEntry entry) {
        return entry.config()
                    .retention()
                    .mode() != RetentionMode.UNKNOWN;
    }

    private static boolean isEntityStream(StreamEntry entry) {
        return entry.config()
                    .name()
                    .startsWith(ENTITY_STREAM_PREFIX);
    }

    /// The stream DECLARES an age (#2201 I-12, spec 3.3 item 1 after PR-0b): a `size`-typed or API-default stream carries a
    /// filled-in 24 h age it never declared, and that is ring sizing, not a bound.
    private static boolean declaresMaxAge(StreamEntry entry) {
        var retention = entry.config().retention();

        return retention.declared()
                        .age() && retention.maxAgeMs() != Long.MAX_VALUE;
    }

    private static int evictEntryByAge(StreamEntry entry) {
        var maxAgeMs = entry.config().retention().maxAgeMs();
        var rings = entry.materializedRings();

        rings.forEach(ring -> ring.evictByAge(maxAgeMs, RING_AGE_BATCH_EVENTS, RING_AGE_BATCH_BYTES));

        return rings.size();
    }

    public int reapIdleStreams() {
        var now = System.currentTimeMillis();
        var reaped = new AtomicInteger(0);

        streams.forEach((name, entry) -> reapIfIdle(name, entry, now, reaped));

        return reaped.get();
    }

    private void reapIfIdle(String name, StreamEntry entry, long now, AtomicInteger reaped) {
        var maxAge = entry.config().retention().maxAgeMs();
        var isEmpty = entry.materializedRings().stream().allMatch(b -> b.eventCount() == 0);
        var isExpired = (now - entry.createdAt()) > maxAge;
        var isIdle = (now - entry.lastActivity()) > maxAge;

        if (isEmpty && isExpired && isIdle) {
            var capturedActivity = entry.lastActivity();

            streams.computeIfPresent(name, (_, current) -> removeIfStillIdle(current, capturedActivity, reaped));
        }
    }

    @SuppressWarnings("JBCT-RET-03")
    private StreamEntry removeIfStillIdle(StreamEntry current, long capturedActivity, AtomicInteger reaped) {
        if (current.lastActivity() == capturedActivity) {
            closeAndRelease(current);
            reaped.incrementAndGet();

            return null;
        }

        return current;
    }

    /// Whether `offset` of `(streamName, partition)` has been evicted and handed to the eviction listener but
    /// is not yet durably sealed (#1234) — a read of it is IN FLIGHT and succeeds once the seal lands. Every caller is
    /// a read, so the question also asks the sealer to seal the run holding `offset` now (demand flush, #2201 C-02):
    /// the read waits for the seals ahead of it, not for `seal_run_age`.
    public boolean sealInFlight(String streamName, int partition, long offset) {
        return evictionListener.holdsUnsealedForRead(streamName, partition, offset);
    }

    /// Periodically reclaim WAL disk by truncating each partition's write-ahead log up to its DURABLE
    /// last-sealed offset (streaming-persistence W5). For every live stream and each partition that has a
    /// [AppendLog], `base = durable.lastSealedOffset(stream, partition)` is computed and, when `base >= 0`,
    /// `wal.truncate(base)` discards records with `offset <= base`. Those records are already durable in cold
    /// segments (served post-restart by the tiered reader), so dropping them from the WAL loses nothing —
    /// recovery serves them from segments and the un-sealed tail (`offset > base`) stays in the WAL.
    ///
    /// `durable` is the [DurableSealedOffsetSource] view taken ONCE per tick — the watermark a restart would
    /// REBUILD, never the live index (#1345): segment refs reach disk only through the metadata snapshot, so
    /// between a seal and that snapshot the live index is ahead of what recovery will see, and a WAL compacted
    /// off the live index in that window left the survivors' refs nowhere; recovery then seeded the ring below
    /// the compaction point and appended the survivors at fresh offsets. The contiguous bound (#1234) still
    /// applies: it never passes a segment that failed to seal. Best-effort: a `truncate` failure on one
    /// partition is logged and never aborts the others; a `-1` bound (nothing durably sealed) is a no-op for
    /// that partition; the no-WAL path ([Option#none] `logs`) holds no [AppendLog] and is untouched.
    ///
    /// Block durability is not this tick's to judge (#1567): [AppendLog#truncate] never discards past the
    /// log's own seal bound, which only [org.pragmatica.storage.StorageInstance#seal] advances, after the
    /// segment's block is durable and its ref recorded. So `base` bounds truncation by the refs on disk
    /// (#1345), the log bounds it by the blocks on disk, and the effective bound is the lower of the two;
    /// after a restart the log's bound starts at `-1`, so nothing is truncated until the first seal.
    ///
    /// Reclamation is thereby coupled to the metadata snapshot: while the snapshot cannot be written or read
    /// (disk full, permissions, a torn newest file) the durable bound stops advancing and nothing is reclaimed —
    /// the WAL grows, bounded by the disk. That is the safe direction, and it is made visible here rather than
    /// only by the snapshot manager's own WARN: a partition is HELD BACK when its durable bound sits below the
    /// live watermark AND did not move since the previous tick. One such tick is a legitimate race with the
    /// snapshot interval; from the second consecutive tick on ([#HELD_BACK_GRACE_TICKS]) the tick WARNs, then
    /// again every [#HELD_BACK_WARN_EVERY] ticks, naming the partitions and their WAL bytes on disk, and
    /// [#walReclamationHeldBackTicks] counts the consecutive held-back ticks for the operator surface.
    @Contract
    public void truncateWalsToSealed() {
        var durable = durableSealedOffset.current();
        var heldBack = new ArrayList<HeldBackPartition>();

        streams.forEach((streamName, entry) -> truncateStreamWals(streamName, entry, durable, heldBack));
        reportHeldBack(heldBack);
    }

    /// Consecutive truncation ticks in which at least one partition's durable sealed bound sat below its live
    /// watermark without advancing since the previous tick (#1345): `0` while the metadata snapshot keeps up;
    /// climbing means WAL reclamation is halted because the snapshot cannot be written or read.
    public long walReclamationHeldBackTicks() {
        return walReclamationHeldBackTicks;
    }

    @Contract
    private void truncateStreamWals(String streamName,
                                    StreamEntry entry,
                                    LastSealedOffsetSource durable,
                                    List<HeldBackPartition> heldBack) {
        for (int partition = 0; partition < entry.declaredPartitions(); partition++) {
            truncatePartitionToSealed(streamName, partition, entry.walFor(partition), durable, heldBack);
        }
    }

    @Contract
    private void truncatePartitionToSealed(String streamName,
                                           int partition,
                                           Option<AppendLog> wal,
                                           LastSealedOffsetSource durable,
                                           List<HeldBackPartition> heldBack) {
        wal.onPresent(w -> truncateWalToSealed(streamName, partition, w, durable, heldBack));
    }

    @Contract
    private void truncateWalToSealed(String streamName,
                                     int partition,
                                     AppendLog wal,
                                     LastSealedOffsetSource durable,
                                     List<HeldBackPartition> heldBack) {
        var base = durable.lastSealedOffset(streamName, partition);

        noteHeldBack(streamName, partition, wal, base, heldBack);
        if (base >= 0) {
            wal.truncate(base)
               .onFailure(cause -> log.warn("WAL truncate to sealed offset {} failed for {}/{}: {}",
                                            base,
                                            streamName,
                                            partition,
                                            cause.message()));
        }
    }

    /// Held back: the live watermark is above the durable bound, and the durable bound is exactly what this
    /// partition saw at the previous tick — the snapshot has not advanced across a whole tick.
    @Contract
    private void noteHeldBack(String streamName,
                              int partition,
                              AppendLog wal,
                              long durableBase,
                              List<HeldBackPartition> heldBack) {
        var live = lastSealedOffset.lastSealedOffset(streamName, partition);
        var previous = scheduler.durableAtPreviousTick().put(partitionKeyOf(streamName, partition), durableBase);

        if (live > durableBase && previous != null && previous == durableBase) {
            heldBack.add(HeldBackPartition.heldBackPartition(streamName,
                                                             partition,
                                                             durableBase,
                                                             live,
                                                             wal.stats().sizeBytes()));
        }
    }

    @Contract
    private void reportHeldBack(List<HeldBackPartition> heldBack) {
        if (heldBack.isEmpty()) {
            walReclamationHeldBackTicks = 0;

            return;
        }

        var ticks = walReclamationHeldBackTicks + 1;

        walReclamationHeldBackTicks = ticks;
        if (ticks >= HELD_BACK_GRACE_TICKS && (ticks - HELD_BACK_GRACE_TICKS) % HELD_BACK_WARN_EVERY == 0) {
            log.warn("WAL reclamation held back for {} consecutive tick(s) on {} partition(s), {} WAL bytes on disk: "
                    + "the sealed watermark on disk (metadata snapshot) is not advancing while sealing continues — "
                    + "check that the streams snapshot directory is writable and its LATEST readable. {}",
                     ticks,
                     heldBack.size(),
                     heldBack.stream().mapToLong(HeldBackPartition::walBytes).sum(),
                     heldBack.stream().limit(HELD_BACK_WARN_SAMPLE).map(HeldBackPartition::describe).toList());
        }
    }

    /// @param durable  the on-disk sealed bound the tick used
    /// @param live     the in-memory sealed watermark, above `durable`
    /// @param walBytes live bytes of the partition WAL on disk (compaction would reclaim the sealed prefix)
    private record HeldBackPartition(String streamName, int partition, long durable, long live, long walBytes) {
        static HeldBackPartition heldBackPartition(String streamName,
                                                   int partition,
                                                   long durable,
                                                   long live,
                                                   long walBytes) {
            return new HeldBackPartition(streamName, partition, durable, live, walBytes);
        }

        String describe() {
            return streamName + "/" + partition + " durable=" + durable + " live=" + live + " walBytes=" + walBytes;
        }
    }

    @Contract
    @Override
    public void close() {
        lifetime.end();
        answerParkedAtClose();
        flushAckedMarkers();
        streams.values().forEach(StreamEntry::close);
        streams.clear();
        scheduler.clearOnClose();
        totalAllocatedBytes.set(0);
        // #642: this manager owns the replication manager, and the batcher underneath it arms a
        // one-shot flush per batch (#1246) on the process-wide SharedScheduler. Nothing else called its
        // close(), so a stopped node kept flushing replication batches at its peers.
        replicationManager.close();
    }

    // #3754: ending the lifetime cancels every park expiry, so a waiter parked at the stop would never be answered. Answer it
    // now with what its expiry would have answered (the lease did lapse). Removal from the list decides who answers, so a
    // waiter is answered once whether this, an in-flight expiry or a renewal edge reaches it first (design-out of the orphan).
    @Contract
    private void answerParkedAtClose() {
        parkedAcks.forEach(this::expireParked);
        afterCloseDrainProbe.run();
    }

    /// Test seam (#3754): runs once the close-time drain has finished, the window in which a waiter can still join the park
    /// list; it pins that the lifetime is ended before this point, so such a waiter is answered at once.
    @Contract
    void afterCloseDrainProbe(Runnable probe) {
        afterCloseDrainProbe = probe;
    }

    private Result<StreamEntry> resolveStreamEntry(String streamName) {
        return option(streams.get(streamName)).toResult(new StreamError.StreamNotFound(streamName));
    }

    /// #1278 ruling A — the ONE resolution every append uses: the owner paths ([#publishLocal] — which
    /// `publishLocalAtFloor` and `publishForwarded` reach — and [#publishLocalBatchAtFloor]) and the replica paths
    /// (every `appendRecovered` overload and `appendCaughtUp`). A replica holding a proposal that has not committed
    /// must not ack a replicated record into it, any more than an owner may accept one. The only ring writes that
    /// bypass it replay a life's own fsynced WAL while its ring is built, which accepts nothing new.
    private Result<StreamEntry> resolveWritableEntry(String streamName) {
        return resolveStreamEntry(streamName).flatMap(this::committedLife);
    }

    /// #1278 ruling A — THE accept gate: a write is accepted only into the life whose committed config this node has
    /// applied. A proposed life (materialized locally, config not yet committed and applied here) refuses with the
    /// retriable [StreamError.StreamConfigNotYetVisible] before anything reaches the ring, the WAL or a replica, so a
    /// proposal that loses holds nothing to lose. Without a cluster the create is the commit ([#latchCommitted]).
    private Result<StreamEntry> committedLife(StreamEntry entry) {
        return entry.isCommitted()
               ? success(entry)
               : new StreamError.StreamConfigNotYetVisible(entry.config().name()).result();
    }

    private static Result<Unit> checkEventSize(StreamEntry entry, byte[] payload) {
        if (payload.length > entry.config().maxEventSizeBytes()) {
            return new StreamError.EventTooLarge(payload.length,
                                                 entry.config().maxEventSizeBytes()).result();
        }

        return success(unit());
    }

    private Result<OffHeapRingBuffer> resolvePartitionBuffer(String streamName, int partition) {
        return option(streams.get(streamName)).toResult(new StreamError.StreamNotFound(streamName))
                     .flatMap(entry -> resolvePartitionInEntry(streamName, partition, entry));
    }

    /// Resolve the local ring for a READ (`readLocal` / `partitionBuffer` / offsets / info). An in-range
    /// but metadata-only partition (this node is not a materialized holder) yields `PARTITION_NOT_LOCAL`,
    /// which `partitionBuffer(...).option()` collapses to [Option#none] so the read routers forward to a
    /// holder (spec §8). The READ path never materializes — only the append path (safety valve) does.
    private static Result<OffHeapRingBuffer> resolvePartitionInEntry(String streamName,
                                                                     int partition,
                                                                     StreamEntry entry) {
        if (partition < 0 || partition >= entry.declaredPartitions()) {
            return new StreamError.PartitionOutOfRange(streamName, partition, entry.declaredPartitions()).result();
        }

        return entry.ringFor(partition)
                    .toResult(StreamError.General.PARTITION_NOT_LOCAL);
    }

    private static StreamInfo buildStreamInfo(String name, StreamEntry entry) {
        var totalEvents = 0L;
        var totalBytes = 0L;

        for (var buffer : entry.materializedRings()) {
            totalEvents += committedCount(buffer);
            totalBytes += buffer.allocatedBytes();
        }

        return StreamInfo.streamInfo(name, entry.declaredPartitions(), totalEvents, totalBytes);
    }

    /// Close a genuinely-removed stream (destroy / config-remove / idle-reap) and reclaim its budget,
    /// then DELETE its per-partition WAL files — the stream is gone, so its crash-recovery log must go
    /// too. Deletion lives HERE (not in {@link #releaseEntry}/{@link StreamEntry#close}) on purpose:
    /// `releaseEntry` is also called by the put-if-absent loser, whose WAL paths COLLIDE with the
    /// winner's (same `<base>/<stream>/<partition>.wal`); deleting there would erase the winner's log.
    /// Process-shutdown `close()` likewise must keep the files for a later replay. Only true removal
    /// deletes.
    private Result<Unit> closeAndRelease(StreamEntry entry) {
        releaseEntry(entry);
        forgetPublishedBounds(entry);
        entry.deleteWals();
        evictionListener.onStreamDeleted(entry.config().name());
        forgetHeldBack(entry);
        forgetFootprint(entry.config().name());
        purgePartitionState(entry.config().name(),
                            entry.config().incarnation(),
                            "the stream is gone from this node");

        return success(unit());
    }

    /// #2201 I-20 (know `d9cd07cda1`, S1): a life that ends takes its per-partition state (spec 5.1 rows 4-19) with it, so a
    /// stream created again under the same name inherits nothing from it. Runs on every stream-removal path through
    /// [#closeAndRelease], and when a committed life replaces this node's losing proposal ([#replaceLosingLife]). An open
    /// cut refusal is closed first, with `reason`, so its operator warning is resolved rather than dropped; then the stream's
    /// [PartitionState] is dropped whole. That includes the quarantine marker [PartitionState.Standing#divergedAt], on every
    /// path (#1505 F2 for destroy; know `e0035a56ef` for config removal and the idle reaper): the life's records are deleted
    /// with it, so a marker left behind would fence the fresh log of a stream created again under the same name, which could
    /// then never reach CAUGHT_UP.
    ///
    /// It drops the state of the life `incarnation` only (know `f7bc44d170`): a removal whose purge runs late (after the
    /// footprint await) does not drop the state of a stream created again under the name meanwhile. A write that arrives
    /// after the removal is not seen by a later life either: a writer that names no life (an owner's visible position
    /// [#commitAdvanced], an epoch verdict [#markVerifiedForEpoch], the trust stored by [#unverifiedFrom]) records only
    /// while the name has a life on this node (a local entry or an applied committed config), and into that life's state,
    /// so one that lands while the name has none is dropped; a reader sees only the live life's state. The residual (tracker
    /// #2561): an old life's owner position that arrives after the stream was created again here, at the same owner epoch,
    /// cannot be told from one of the new life (the message carries no incarnation, and the ownership record outlives the
    /// stream), and is recorded for the new life. Without a cluster every life of a name carries
    /// [StreamConfig#NO_INCARNATION]: there, a stream created again while a removal's purge is still pending shares the
    /// ended life's state until that purge drops it.
    @Contract
    private void purgePartitionState(String streamName, long incarnation, String reason) {
        entries.lifePartitionState(streamName, incarnation)
               .onPresent(state -> closeRefusedCuts(state.repairEpisode(),
                                                    streamName,
                                                    _ -> true,
                                                    reason));
        entries.purgePartitionState(streamName, incarnation);
    }

    /// A destroyed stream stops being served and its life's durable refs are reclaimed (#1278 review). Best-effort:
    /// the refs are keyed by the stream's incarnation, so whatever survives is garbage a recreated stream never reads.
    @Contract
    private void forgetFootprint(String streamName) {
        streamFootprint.forget(streamName)
                       .await(FOOTPRINT_TIMEOUT)
                       .onFailure(cause -> log.warn("Stream '{}' was destroyed; reclaiming its durable refs did not complete: {}",
                                                    streamName,
                                                    cause.message()));
    }

    /// Before a stream materializes: serve the life `config` names (#1278 review), so recovery anchors only at that
    /// life's sealed watermark and floor. Any other life of the name is announced, never reclaimed (#2452, [#reportOtherLives]).
    private Result<Unit> adoptIncarnation(StreamConfig config) {
        return reportOtherLives(ownLife(config),
                                streamFootprint.adopt(config.name(), config.incarnation()).await(FOOTPRINT_TIMEOUT));
    }

    /// #2952: `config`'s life is this process's own from here on, before any WAL directory of it exists: the startup snapshot, which
    /// can list a directory created while it is taken, never reports it as an orphan ([#raiseOrphanedLives]).
    private StreamConfig ownLife(StreamConfig config) {
        entries.ownLives().add(SegmentIndex.durableName(config.name(), config.incarnation()));

        return config;
    }

    /// Know 3b01e624f1, 6d0c58fd67: adoption deletes no other life of the name ([StreamFootprint#adopt]); each is announced instead.
    ///
    /// #2952: the announcing lists the WAL root (the startup snapshot on the first adoption, a fresh listing while an orphan is open), a
    /// filesystem walk, so it never runs on the adopting thread, which is the KV dispatcher for a committed config: it is queued and
    /// run by a drainer thread. Ordering, as when it ran inline: the reports run one at a time in adoption order, so a later
    /// adoption's release sees every orphan an earlier one raised; the footprint adoption itself stays inline, before the life
    /// materializes. What changes: the announcement follows the adoption instead of preceding its return, and the startup snapshot can
    /// list directories this process created after the first adoption. A report leaves out the lives this process proposed or adopted up
    /// to the adoption it reports, captured now; a later own life it still names (one created while the walk ran) is announced and then
    /// released by the report of that life's own adoption, or of the stream's next one, which is queued behind it.
    ///
    /// Reports still queued, or mid-walk, when [#close] runs or the JVM exits are dropped: nothing drains the queue on close, and the drainer is a
    /// virtual (daemon) thread. They are operator announcements only -- nothing durable depends on one and adoption deletes no life -- so the
    /// accepted cost is a warning lost at shutdown.
    private Result<Unit> reportOtherLives(StreamConfig config, Result<List<StreamFootprint.OtherLife>> adopted) {
        var others = adopted.or(List.of());
        var ownLives = Set.copyOf(entries.ownLives());

        entries.lifeReports().add(() -> announceOtherLives(config, others, ownLives));
        Thread.ofVirtual().name("stream-life-reports").start(this::drainLifeReports);

        return adopted.mapToUnit();
    }

    @Contract
    private void announceOtherLives(StreamConfig config, List<StreamFootprint.OtherLife> others, Set<String> ownLives) {
        raiseReleasedLives(config, others);
        raiseOrphanedLives(config, others, ownLives);
    }

    /// #2952: one drainer at a time runs the queued reports in order. A report queued while another thread drains is taken by
    /// that drainer, or by this loop once the flag is released: the queue is re-checked after every release.
    @Contract
    private void drainLifeReports() {
        while (!entries.lifeReports().isEmpty() && lifeReportsDraining.compareAndSet(false, true)) {
            runQueuedLifeReports();
            lifeReportsDraining.set(false);
        }
    }

    /// Only the flag holder removes, so the queue is not empty at `remove`. A report that throws is logged and the rest still run.
    @Contract
    private void runQueuedLifeReports() {
        while (!entries.lifeReports().isEmpty()) {
            Result.lift(entries.lifeReports().remove()::run).onFailure(cause -> log.warn("Stream life report failed: {}",
                                                                                         cause.message()));
        }
    }

    /// A life of the name other than the one `config` adopts — a WAL directory `<stream>@<incarnation>` or sealed segments, or both — holds
    /// acknowledged records no one will read: the cluster state this node restored does not know that life (a backup older than the stream's
    /// config mints a fresh one). It is never deleted, and never silent: raised once per life, naming the stream, both incarnations and the
    /// sealed-segment count.
    @Contract
    private void raiseOrphanedLives(StreamConfig config,
                                    List<StreamFootprint.OtherLife> sealedLives,
                                    Set<String> ownLives) {
        var sealed = sealedLives.stream()
                                .collect(Collectors.toMap(StreamFootprint.OtherLife::incarnation,
                                                          StreamFootprint.OtherLife::sealedSegments));
        var walLives = walDirectoriesAtStart.get()
                                            .stream()
                                            .filter(directory -> !ownLives.contains(directory))
                                            .filter(directory -> isOrphanedLifeOf(config, directory))
                                            .map(directory -> SegmentIndex.DurableName.parse(directory).incarnation())
                                            .toList();

        java.util.stream.Stream.concat(sealed.keySet().stream(),
                                       walLives.stream())
                               .distinct()
                               .filter(life -> !entries.releasedOrphans()
                                                       .contains(SegmentIndex.durableName(config.name(),
                                                                                          life)))
                               .filter(life -> entries.orphanedWalReported()
                                                      .add(SegmentIndex.durableName(config.name(),
                                                                                    life)))
                               .forEach(life -> raiseOrphanedLife(config,
                                                                  life,
                                                                  sealed.getOrDefault(life, 0L),
                                                                  walLives.contains(life)));
    }

    private static boolean isOrphanedLifeOf(StreamConfig config, String directory) {
        var life = SegmentIndex.DurableName.parse(directory);

        return life.streamName()
                   .equals(config.name()) && life.incarnation() != config.incarnation();
    }

    /// Raised now when the operator-warning sink is bound, else when it is (as [#reportInterruptedRepair] does): the first adoptions of a
    /// boot run before the node wires the sink, and the orphan is found exactly then.
    @Contract
    private void raiseOrphanedLife(StreamConfig config, long life, long sealedSegments, boolean walDirectory) {
        var durable = SegmentIndex.durableName(config.name(), life);
        Runnable report = () -> OperatorWarnings.raise(log,
                                                       operatorWarnings,
                                                       OperatorWarningCode.STORAGE_STREAM_WAL_ORPHANED,
                                                       durable,
                                                       "Stream {} has an earlier life {} of incarnation {}, which the cluster state restored at startup does not know "
                                                      + "({} sealed segment(s); WAL directory present: {}); the stream runs as incarnation {}, so none of it is read. "
                                                      + "Keeping it is the safe default and nothing deletes it. There is no CLI or API verb to release it, and no recovery procedure for its records exists yet (#1569). "
                                                      + "Removing the directory <walPath of the streams storage instance>/{} permanently destroys that life's unsealed acknowledged records: remove it only if they are knowingly "
                                                      + "abandoned, and NEVER touch the directory of the committed incarnation {}. Its sealed segments (storage refs) have no supported removal and stay; "
                                                      + "this warning repeats on every boot while the life has sealed segments, until #1569. A KV backup older than the stream's config is the usual cause, see the backup-recovery runbook.",
                                                       config.name(),
                                                       durable,
                                                       life,
                                                       sealedSegments,
                                                       walDirectory,
                                                       config.incarnation(),
                                                       durable,
                                                       config.incarnation());

        raiseOrDefer(report);
    }

    @Contract
    private void raiseOrDefer(Runnable report) {
        if (!deferredUnlessBound(report)) {
            report.run();
        }
    }

    /// True when `report` was deferred because the sink is not bound yet; under the lock [#bindAndTakeDeferredReports] binds under.
    private boolean deferredUnlessBound(Runnable report) {
        synchronized (entries.deferredReports()) {
            return ! operatorWarningsBound && entries.deferredReports()
                                                     .add(report);
        }
    }

    /// Know 3b01e624f1: an orphaned life this process announced and that a later adoption of the same stream finds gone from this node (an
    /// operator removed it) or adopted as the committed life (#1569) is announced as released, which closes the warning. The listing
    /// is fresh, not the startup snapshot, and only taken while a life of the stream is open. A released life is not announced as orphaned again
    /// from the startup snapshot.
    @Contract
    private void raiseReleasedLives(StreamConfig config, List<StreamFootprint.OtherLife> sealedLives) {
        var sealed = sealedLives.stream().map(StreamFootprint.OtherLife::incarnation).toList();
        var open = openOrphanedLives(config);

        if (open.isEmpty()) {
            return;
        }

        var walLives = freshWalLogNames().map(names -> walLivesOf(config, names));

        open.stream()
            .filter(life -> life == config.incarnation() || isReleased(life, sealed, walLives))
            .filter(life -> entries.orphanedWalReported()
                                   .remove(SegmentIndex.durableName(config.name(),
                                                                    life)))
            .forEach(life -> raiseReleasedLife(config, life));
    }

    /// Gone means gone from the sealed refs AND from a listing that could be read: a log root that cannot be listed proves nothing.
    private static boolean isReleased(long life, List<Long> sealed, Option<List<Long>> walLives) {
        return ! sealed.contains(life) && walLives.map(lives -> !lives.contains(life))
                                                  .or(false);
    }

    private static List<Long> walLivesOf(StreamConfig config, List<String> logNames) {
        return walDirectories(logNames).stream()
                             .map(SegmentIndex.DurableName::parse)
                             .filter(life -> life.streamName()
                                                 .equals(config.name()))
                             .map(SegmentIndex.DurableName::incarnation)
                             .toList();
    }

    private List<Long> openOrphanedLives(StreamConfig config) {
        return entries.orphanedWalReported()
                      .stream()
                      .map(SegmentIndex.DurableName::parse)
                      .filter(life -> life.streamName()
                                          .equals(config.name()))
                      .map(SegmentIndex.DurableName::incarnation)
                      .toList();
    }

    @Contract
    private void raiseReleasedLife(StreamConfig config, long life) {
        var durable = SegmentIndex.durableName(config.name(), life);

        entries.releasedOrphans().add(durable);
        raiseOrDefer(() -> OperatorWarnings.raise(log,
                                                  operatorWarnings,
                                                  OperatorWarningCode.STORAGE_STREAM_WAL_RELEASED,
                                                  durable,
                                                  "Stream {} life {} (incarnation {}) is no longer an orphan: it is gone from this node or is now the committed life "
                                                 + "(the stream runs as incarnation {}).",
                                                  config.name(),
                                                  durable,
                                                  life,
                                                  config.incarnation()));
    }

    /// The directories holding stream WALs, from the opener's listing (`<dir>/<partition>`). A log root that cannot be listed is logged and
    /// treated as unknown for this boot: no orphan can be named, and the log says so.
    private List<String> scanWalDirectories() {
        return walDirectories(freshWalLogNames().or(List.of()));
    }

    /// The log names now, or none when there is no WAL or it cannot be listed (logged): unknown, never "no logs".
    private Option<List<String>> freshWalLogNames() {
        return logs.flatMap(opener -> opener.listLogs()
                                            .onFailure(this::warnWalDirectoriesUnlistable)
                                            .option());
    }

    @Contract
    private void warnWalDirectoriesUnlistable(Cause cause) {
        log.warn("Stream WAL directories cannot be listed, so orphaned lives are not checked: {}", cause.message());
    }

    private static List<String> walDirectories(List<String> logNames) {
        return logNames.stream()
                       .map(name -> name.substring(0,
                                                   Math.max(name.indexOf('/'),
                                                            0)))
                       .filter(directory -> directory.indexOf('@') >= 0)
                       .toList();
    }

    /// The incarnation a fresh proposal carries (#1278, ruling C): a newly minted one when the config is committed through a
    /// cluster and holds none yet. A config that already holds one keeps it: a caller that read the committed config before a
    /// delete and creates from it afterwards proposes the deleted life again, not a new one. A name with an applied life never
    /// reaches here ([#createAbsentStream]). A manager without a cluster has no cluster-wide life to distinguish, so the config
    /// keeps the incarnation it was built with.
    private StreamConfig withIncarnation(StreamConfig config) {
        if (config.incarnation() != StreamConfig.NO_INCARNATION || clusterNode.isEmpty()) {
            return config;
        }

        return config.withIncarnation(mintIncarnation());
    }

    private static long mintIncarnation() {
        return java.util.concurrent.ThreadLocalRandom.current()
                                                     .nextLong(1L, Long.MAX_VALUE);
    }

    /// The held-back bookkeeping ([#noteHeldBack]) is keyed per partition; a removed stream's keys would
    /// otherwise outlive it, and a re-created stream of the same name would compare its first tick against
    /// the dead stream's bound.
    @Contract
    private void forgetHeldBack(StreamEntry entry) {
        for (int partition = 0; partition < entry.declaredPartitions(); partition++) {
            scheduler.durableAtPreviousTick().remove(partitionKeyOf(entry.config().name(),
                                                                    partition));
        }
    }

    /// Release a stream's live budget and close it WITHOUT double-counting the buffer seam.
    ///
    /// Composition (see spec §4.3): at create the manager floor-reserved `Σ (control + firstSegment)`
    /// per partition. Each `OffHeapRingBuffer` separately tracks its own seam-`accountedBytes` =
    /// `firstSegment + grown data segments`, which it releases on `close()`. The manager therefore must
    /// release ONLY the **control** bytes (header + index) it reserved beyond the buffer's seam —
    /// releasing the control bytes FIRST, then `entry.close()` releases the data bytes via the seam.
    /// Sum released = `control + firstSegment + grown` = the live allocation. No double-release, no leak.
    @Contract
    private void releaseEntry(StreamEntry entry) {
        release(entry.controlBytes());
        entry.close();
        IntStream.range(0, entry.declaredPartitions()).forEach(partition -> releasePartitionLog(entry, partition));
    }

    /// The release of one partition of a closed stream: its replicated writes are forgotten and its log's promise is SET (X4).
    @Contract
    private void releasePartitionLog(StreamEntry entry, int partition) {
        forgetReplicatedWrites(entry.config().name(),
                               partition,
                               entry.walFor(partition));
        setReleasedBound(StreamEntry.logName(entry.config(), partition),
                         entry.walFor(partition));
    }

    /// Held-floor = `perPartitionFloor × materializedCount` (#265 increment 2): the off-heap floor for
    /// ONLY the partitions THIS node materializes (OWNER/REPLICA under the current placement). A
    /// non-replica node reserves ZERO here and holds the stream metadata-only — the O(streams × partitions
    /// × nodes) blow-up becomes O(streams × partitions × RF). See spec §4/§6.
    private Result<Long> materializedFloorBytes(StreamConfig config) {
        return floorBytes(config, materializedCount(config));
    }

    /// The floor of `rings` partition rings of a stream (#3390 F2): THE one product of [#perPartitionFloorBytes] and a ring
    /// count, so the budget arithmetic never overflows. A floor a long cannot represent is refused as
    /// [StreamError.General#STREAM_MEMORY_EXCEEDED], the answer a too-large floor gets, before anything is reserved: the
    /// wrapped product read as a negative floor, so nothing was reserved, and the failed ring build then released it into
    /// the budget.
    private static Result<Long> floorBytes(StreamConfig config, long rings) {
        var perPartition = perPartitionFloorBytes(config);

        return rings == 0 || perPartition <= Long.MAX_VALUE / rings
               ? success(perPartition * rings)
               : StreamError.General.STREAM_MEMORY_EXCEEDED.result();
    }

    /// Count of partitions THIS node materializes under the current placement supplier — the declared
    /// partitions for which {@link #shouldMaterialize} holds (OWNER/REPLICA). `0` on a non-replica node
    /// or during the pre-membership window when `roleFor` cannot yet resolve a role (spec §5.4 defer).
    private int materializedCount(StreamConfig config) {
        return heldCount(config.name(), config.partitions());
    }

    /// Count of the `[0, partitions)` this node HOLDS (OWNER/REPLICA) under the current supplier — the
    /// placement-decided cardinality shared by the floor admission ({@link #materializedCount}) and the
    /// hydration snapshot's `partitionsDeferred = held − materialized` (#265 increment 3).
    private int heldCount(String streamName, int partitions) {
        return (int) IntStream.range(0, partitions)
                              .filter(partition -> shouldMaterialize(streamName, partition))
                              .count();
    }

    /// The placement gate (#265 increment 2): materialize `(stream, partition)`'s ring iff this node is
    /// its OWNER or a (non-owner) REPLICA under the current supplier. `NONE` — a genuine non-replica OR
    /// the pre-membership window where placement is not yet known — is metadata-only; when a `NONE`
    /// partition later resolves to OWNER/REPLICA the ring materializes on the reconcile hook
    /// ({@link #materializePartition}) or the owner-append safety valve (spec §5.4 defer-then-materialize).
    private boolean shouldMaterialize(String streamName, int partition) {
        return switch (placementRoleSupplier.roleFor(streamName, partition)) {
            case OWNER, REPLICA -> true;
            case NONE -> false;
        };
    }

    /// Cluster-wide total of materialized-ring slots = Σ `partitions × replicas` across every committed stream
    /// this node knows (#265 increment 4, spec §7/§10). Each node hydrates every committed `StreamConfigKey`
    /// (metadata-only on non-replicas), so the local `streams` map is a full cluster view. Shared by the
    /// create-time aggregate guard ({@link #enforceAggregateGuard}) and the hydration snapshot's headroom.
    private long currentAggregateSlots() {
        return streams.values()
                      .stream()
                      .mapToLong(entry -> partitionSlots(entry.config()))
                      .sum();
    }

    private static long partitionSlots(StreamConfig config) {
        return (long) config.partitions() * config.replicationFactor();
    }

    /// Largest declared `replication_factor` across known streams (min 1) — the `maxDeclaredReplicas` factor of the
    /// aggregate guard `100 × nodes × maxDeclaredReplicas` (spec §10).
    private int maxDeclaredReplicas() {
        return Math.max(1,
                        streams.values().stream().mapToInt(entry -> entry.config()
                                                                         .replicationFactor()).max().orElse(1));
    }

    /// The aggregate partition guard `100 × clusterSize × maxDeclaredReplicas`, or `-1` when the cluster size
    /// is unknown ({@link #clusterSizeSupplier} == 0 — a Forge/unit/legacy manager) meaning the guard is not
    /// enforced. Shared by the snapshot's guard/headroom fields (#265 increment 4).
    private long aggregateGuard(int clusterSize) {
        return clusterSize <= 0
               ? -1L
               : (long) CLUSTER_PARTITION_GUARD_FACTOR * clusterSize * maxDeclaredReplicas();
    }

    /// Lazily materialize a single held partition's ring (#265 increment 2). Two callers: the
    /// materialize-on-reconcile hook (`AetherNode` binds this behind the controller's `onBecameReplica`
    /// seam, which fires for owner-or-replica the moment self joins a partition's replica set) and the
    /// owner-append safety valve ({@link #resolveAppendTarget}). IDEMPOTENT: an already-materialized
    /// partition returns its existing ring with no new allocation, so the hook firing after a create-time
    /// materialize is a no-op — a ring, once materialized, STAYS until release (increment 5). A
    /// `StreamNotFound` (config not yet hydrated) is a benign no-op; the config-put path materializes it.
    public Result<OffHeapRingBuffer> materializePartition(String streamName, int partition) {
        return resolveStreamEntry(streamName).flatMap(entry -> materializePartitionInEntry(streamName, partition, entry));
    }

    private Result<OffHeapRingBuffer> materializePartitionInEntry(String streamName, int partition, StreamEntry entry) {
        if (partition < 0 || partition >= entry.declaredPartitions()) {
            return new StreamError.PartitionOutOfRange(streamName, partition, entry.declaredPartitions()).result();
        }

        return entry.ringFor(partition)
                    .fold(() -> buildAndInstall(entry, partition),
                          buffer -> success(buffer));
    }

    /// Materialize ONE held partition's ring behind the SINGLE deferred-retry entry point (#265 increment
    /// 3 — the pacing seam increment 5's `reshuffle_concurrency` will throttle). Both callers funnel here:
    /// the materialize-on-reconcile hook ({@link #materializePartition}) and the owner-append safety valve
    /// ({@link #resolveAppendTarget}). Reserve the per-partition floor against the budget; if it does NOT
    /// fit the ring is NOT built (the former over-subscription is GONE) and a named
    /// {@link StreamError.MaterializeBudgetExceeded} is returned — the partition stays DEFERRED and the
    /// next reconcile tick (or the next owner-append) retries once budget frees. On a build failure the
    /// reserved floor is released; on a lost install race (a concurrent reconcile-hook / safety-valve
    /// materialize won) the duplicate is closed WITHOUT seam-release and its floor released, and the
    /// winner's ring is returned. Reserve/release stays symmetric on destroy.
    private Result<OffHeapRingBuffer> buildAndInstall(StreamEntry entry, int partition) {
        var config = entry.config();
        var role = placementRoleSupplier.roleFor(config.name(), partition);
        // OWNER materialize has no history backfill (it IS the source), so it is NEVER paced by the reshuffle
        // concurrency window (#265 increment 5) — pacing it would only stall the owner write path with zero
        // throughput benefit. Only REPLICA (or a not-yet-resolved) materialize, which triggers a history
        // backfill, consumes a reshuffle slot; excess queues at this seam and re-drives on the reconcile tick.
        return role == Role.OWNER
               ? materializeNow(entry, partition, false)
               : materializePaced(entry, partition);
    }

    /// Slot-gated REPLICA materialize (#265 increment 5). Off-heap headroom is peeked FIRST — an APP partition
    /// with no headroom defers via the existing budget path WITHOUT consuming a slot (the budget-AND; a system
    /// stream skips this and oversubscribes). Then a reshuffle slot is acquired; if all
    /// [#RESHUFFLE_CONCURRENCY] are taken the materialization is enqueued (system queue first) and a named
    /// {@link StreamError.ReshufflePaced} returned. With a slot in hand the ring is built.
    private Result<OffHeapRingBuffer> materializePaced(StreamEntry entry, int partition) {
        var config = entry.config();
        var ref = new PartitionRef(config.name(), partition);
        var system = isSystemStream(config.name());

        if (!system && availableBytes() < perPartitionFloorBytes(config)) {
            return reportMaterializeDeferred(config, partition, perPartitionFloorBytes(config));
        }

        if (!tryAcquireReshuffleSlot(ref)) {
            return enqueueMaterialize(ref, system);
        }

        return materializeNow(entry, partition, true);
    }

    /// Reserve the per-partition floor (a `system:*` stream OVERSUBSCRIBES past the cap — owner decision
    /// 2026-07-05) and build+install the ring. An APP budget shortfall defers (no ring) and frees any held
    /// slot; a build failure releases the floor and frees any held slot; a lost install race closes the
    /// duplicate WITHOUT seam-release and releases its floor, the slot staying with the winner. `slotHeld`
    /// tells the failure paths whether a reshuffle slot must be freed (REPLICA path) or not (OWNER path).
    private Result<OffHeapRingBuffer> materializeNow(StreamEntry entry, int partition, boolean slotHeld) {
        var config = entry.config();
        var ref = new PartitionRef(config.name(), partition);
        var floorBytes = perPartitionFloorBytes(config);

        if (!reserveMaterialize(config, floorBytes)) {
            return deferForBudget(ref, config, partition, floorBytes, slotHeld);
        }

        return StreamEntry.materializeOne(config,
                                          partition,
                                          evictionListener,
                                          bytes -> reserveForGrowth(config, bytes),
                                          this::release,
                                          budgetFreedGeneration::get,
                                          promisingLogs(),
                                          lastSealedOffset,
                                          lifeTrimFailure(config),
                                          walAlarms)
                          .onFailure(_ -> releaseFailedMaterialize(ref, floorBytes, slotHeld))
                          .onSuccess(candidate -> restoreVisible(config,
                                                                 partition,
                                                                 candidate.ring(),
                                                                 lifeState(config)))
                          .onSuccess(candidate -> reportInterruptedRepair(config.name(),
                                                                          partition,
                                                                          candidate.wal()))
                          .map(candidate -> installOrRelease(entry, partition, candidate, floorBytes));
    }

    /// Reserve the per-partition floor. An APP stream returns false when the pool is exhausted (the caller
    /// defers); a `system:*` stream ALWAYS reserves — oversubscribing past the cap with a
    /// {@link Exhaustion.Phase#SYSTEM_OVERSUBSCRIBE} WARN (owner decision 2026-07-05) — and returns true.
    private boolean reserveMaterialize(StreamConfig config, long floorBytes) {
        if (tryReserve(floorBytes)) {
            return true;
        }

        if (!isSystemStream(config.name())) {
            return false;
        }

        forceReserveForSystem(config, floorBytes);

        return true;
    }

    private Result<OffHeapRingBuffer> deferForBudget(PartitionRef ref,
                                                     StreamConfig config,
                                                     int partition,
                                                     long floorBytes,
                                                     boolean slotHeld) {
        if (slotHeld) {
            freeReshuffleSlot(ref);
        }

        return reportMaterializeDeferred(config, partition, floorBytes);
    }

    @Contract
    private void releaseFailedMaterialize(PartitionRef ref, long floorBytes, boolean slotHeld) {
        release(floorBytes);
        if (slotHeld) {
            freeReshuffleSlot(ref);
        }
    }

    /// Acquire a reshuffle-concurrency slot for `ref`, or false when all [#RESHUFFLE_CONCURRENCY] are taken.
    /// Idempotent: a ref already in flight (its slot held) returns true without a second permit; a
    /// membership-add that cannot get a permit is rolled back so the ref is not falsely counted.
    private boolean tryAcquireReshuffleSlot(PartitionRef ref) {
        if (scheduler.preemptedSlots().contains(ref)) {
            return true;
        }

        if (!scheduler.inFlightMaterializations().add(ref)) {
            return true;
        }

        if (reshuffleSlots.tryAcquire()) {
            scheduler.slotAcquiredTick().put(ref, reconcileTick.get());

            return true;
        }

        scheduler.inFlightMaterializations().remove(ref);

        return false;
    }

    @Contract
    private void freeReshuffleSlot(PartitionRef ref) {
        scheduler.slotAcquiredTick().remove(ref);
        scheduler.preemptedSlots().remove(ref);
        if (scheduler.inFlightMaterializations().remove(ref)) {
            reshuffleSlots.release();
        }
    }

    /// Enqueue a slot-starved materialization (system queue drains FIRST — owner decision 2026-07-05).
    /// Deduped across both queues via [MaterializationScheduler#queuedMaterializations]; a repeat request for an already-queued
    /// partition is a no-op. Returns the named {@link StreamError.ReshufflePaced} so the caller retries
    /// (reconcile hook next tick / owner-append client retry), never forwards.
    private Result<OffHeapRingBuffer> enqueueMaterialize(PartitionRef ref, boolean system) {
        queueMaterialization(ref, system);

        return new StreamError.ReshufflePaced(ref.streamName(), ref.partition(), reshuffleConcurrency).result();
    }

    @Contract
    private void queueMaterialization(PartitionRef ref, boolean system) {
        if (scheduler.queuedMaterializations().add(ref)) {
            (system
             ? scheduler.systemMaterializeQueue()
             : scheduler.appMaterializeQueue()).add(ref);
        }
    }

    /// Periodic reshuffle-lifecycle reconcile (#265 increment 5) — the release state machine + slot pacing
    /// tick. `AetherNode` schedules it every `STREAM_RESHUFFLE_RECONCILE_INTERVAL` (5s); tests call it directly
    /// to advance the machine deterministically. One tick, in order: (1) free reshuffle slots for partitions
    /// that finished backfill (self CAUGHT_UP), became OWNER (no backfill), or lost the role; (1b) preempt a
    /// slot held past [#RESHUFFLE_SLOT_MAX_TICKS] while the queue is non-empty, so a stalled backfill cannot
    /// starve the queue forever; (2) evaluate
    /// release candidates — a materialized partition whose role is NONE debounces [#RELEASE_DEBOUNCE_TICKS]
    /// ticks, then releases IFF the catch-up gate (≥ effective, clamped RF other replicas CAUGHT_UP) AND the
    /// owner rule (committed owner elsewhere) both pass, freeing the ring + its budget (WAL kept); (3) drain
    /// the materialization queue (system first, then app with budget headroom) up to the slot limit — so the
    /// budget a release just freed can admit a queued partition in the same tick. A role regained before
    /// release cancels candidacy at zero cost (flap debounce).
    @Contract
    public void reconcileReshuffle() {
        reconcileTick.incrementAndGet();
        freeCompletedSlots();
        preemptStalledSlots();
        evaluateReleaseCandidates();
        redriveHeldUnmaterialized();
        drainMaterializeQueue();
    }

    /// Level-triggered re-drive (#1805): every tick, EVERY partition this node currently holds (role OWNER/REPLICA)
    /// whose ring is not materialized is (re-)queued — whatever refused it before, and whether or not any edge
    /// fires again — so a lost queue entry or a role that flapped through NONE for any length of time cannot
    /// strand it. Idempotent ([#queueMaterialization] dedups) and the drain still goes through
    /// [#materializePartition], so the `reshuffle_concurrency` bound and the budget-AND apply unchanged. Cost: one
    /// role lookup per unmaterialized partition per tick (the same scan [#heldCount] does). Escalates to a WARN
    /// every [#HELD_UNMATERIALIZED_WARN_TICKS] ticks while a partition stays held but unmaterialized.
    @Contract
    private void redriveHeldUnmaterialized() {
        var tick = reconcileTick.get();

        streams.forEach((name, entry) -> redriveStream(name, entry, tick));
        scheduler.heldUnmaterializedSince().keySet().removeIf(ref -> !awaitsMaterialize(ref));
    }

    @Contract
    private void redriveStream(String name, StreamEntry entry, long tick) {
        IntStream.range(0,
                        entry.declaredPartitions())
                 .filter(partition -> entry.ringFor(partition)
                                           .isEmpty())
                 .forEach(partition -> redrivePartition(new PartitionRef(name, partition),
                                                        tick));
    }

    @Contract
    private void redrivePartition(PartitionRef ref, long tick) {
        if (shouldMaterialize(ref.streamName(), ref.partition())) {
            var since = scheduler.heldUnmaterializedSince().computeIfAbsent(ref, _ -> tick);

            queueIfBudgetFits(ref);
            warnIfStalled(ref, tick - since);
        } else {
            scheduler.heldUnmaterializedSince().remove(ref);
        }
    }

    /// The stream exists and the partition has no ring yet.
    private boolean awaitsMaterialize(PartitionRef ref) {
        return option(streams.get(ref.streamName())).map(entry -> entry.ringFor(ref.partition())
                                                                       .isEmpty())
                     .or(false);
    }

    /// A non-system partition whose floor does not fit the off-heap budget NOW is not queued: it is re-checked next tick,
    /// so it is queued the tick budget frees (v1809 p5). Since #1811 the drain skips a queued ref that no longer fits
    /// ([#nextDrainable]), so this no longer guards the class against a blocked head; it keeps a ref that never fitted out
    /// of the queue.
    @Contract
    private void queueIfBudgetFits(PartitionRef ref) {
        var system = isSystemStream(ref.streamName());

        if (headCanProceed(ref, system)) {
            queueMaterialization(ref, system);
        }
    }

    @Contract
    private void warnIfStalled(PartitionRef ref, long ticksRefused) {
        if (ticksRefused > 0 && ticksRefused % HELD_UNMATERIALIZED_WARN_TICKS == 0) {
            heldUnmaterializedWarnings.incrementAndGet();
            log.warn("Stream partition {}[{}] has been held but not materialized for {} reconcile ticks — re-queued every tick (reshuffle_concurrency={}, {} queued; waiting on a slot or off-heap budget); writes to it are refused until it materializes",
                     ref.streamName(),
                     ref.partition(),
                     ticksRefused,
                     reshuffleConcurrency,
                     scheduler.queuedMaterializations().size());
        }
    }

    /// WARNs raised for held-but-unmaterialized paced partitions since boot (#1805); a test seam for the
    /// stall escalation.
    long heldUnmaterializedWarnings() {
        return heldUnmaterializedWarnings.get();
    }

    /// Anti-starvation preemption. A slot was held for as long as a partition stayed a not-caught-up REPLICA,
    /// with NO upper bound — and [org.pragmatica.aether.stream.replication.PartitionBackfill] retries forever
    /// once its bounded wait elapses with a committed owner present (the #445 distrust gate). The release
    /// condition was therefore exactly the condition that would never become true, and a stalled backfill
    /// occupied its slot indefinitely.
    ///
    /// Measured 2026-08-16 (02y-stream-crash, remote cluster B): `entity:orders[4]` and `[6]` held BOTH of a
    /// node's slots for 4m55s with zero releases in the whole log, while `multipart-events[0]`/`[2]` — the
    /// partitions it was the designated replica for — sat queued behind them, never became in-sync, and were
    /// lost outright when their owner was killed.
    ///
    /// A backfill idle-waiting on an unreachable source performs no work, so it must not hold a work-pacing
    /// slot while others wait. Preemption does NOT abort the backfill: it keeps running and keeps retrying,
    /// it simply stops counting against `RESHUFFLE_CONCURRENCY`.
    ///
    /// TRADE, deliberate: this bounds tenure rather than detecting the stall, so a legitimately SLOW but
    /// progressing backfill can also be preempted. That is harmless (it continues) and costs only that one
    /// extra partition may materialize concurrently. Preemption is gated on a non-empty queue so a preempted
    /// worker is SWAPPED for a waiting one rather than multiplying concurrency — with no waiter, the flood
    /// pacing that this bound exists to preserve is untouched.
    @Contract
    private void preemptStalledSlots() {
        if (scheduler.queuedMaterializations().isEmpty()) {
            return;
        }

        var tick = reconcileTick.get();

        Set.copyOf(scheduler.inFlightMaterializations())
           .stream()
           .filter(ref -> tick - scheduler.slotAcquiredTick()
                                          .getOrDefault(ref, tick) >= RESHUFFLE_SLOT_MAX_TICKS)
           .forEach(this::preemptReshuffleSlot);
    }

    @Contract
    private void preemptReshuffleSlot(PartitionRef ref) {
        if (!scheduler.inFlightMaterializations().remove(ref)) {
            return;
        }

        scheduler.slotAcquiredTick().remove(ref);
        scheduler.preemptedSlots().add(ref);
        reshuffleSlots.release();
        log.warn("Preempted reshuffle slot for {}[{}] after {} reconcile ticks — backfill continues but no longer counts against reshuffle concurrency ({} partitions were queued behind it)",
                 ref.streamName(),
                 ref.partition(),
                 RESHUFFLE_SLOT_MAX_TICKS,
                 scheduler.queuedMaterializations().size());
    }

    private void freeCompletedSlots() {
        Set.copyOf(scheduler.inFlightMaterializations()).forEach(this::freeSlotIfComplete);
        Set.copyOf(scheduler.preemptedSlots())
           .stream()
           .filter(this::slotComplete)
           .forEach(scheduler.preemptedSlots()::remove);
    }

    @Contract
    private void freeSlotIfComplete(PartitionRef ref) {
        if (slotComplete(ref)) {
            freeReshuffleSlot(ref);
        }
    }

    /// A reshuffle slot frees when the partition is no longer materialized (released/destroyed elsewhere), its
    /// role is OWNER or NONE (an owner ring has no backfill; a NONE partition is being released), or this node
    /// has finished backfilling it (self CAUGHT_UP). A REPLICA still catching up keeps its slot.
    private boolean slotComplete(PartitionRef ref) {
        if (!isMaterialized(ref)) {
            return true;
        }

        return placementRoleSupplier.roleFor(ref.streamName(), ref.partition()) != Role.REPLICA || catchupSource.catchupView(ref.streamName(),
                                                                                                                             ref.partition())
                                                                                                                .selfCaughtUp();
    }

    private boolean isMaterialized(PartitionRef ref) {
        return option(streams.get(ref.streamName())).flatMap(entry -> entry.ringFor(ref.partition()))
                     .isPresent();
    }

    private void evaluateReleaseCandidates() {
        streams.forEach(this::evaluateStreamReleases);
    }

    @Contract
    private void evaluateStreamReleases(String name, StreamEntry entry) {
        entry.materializedPartitionIndexes().forEach(partition -> evaluatePartitionRelease(name, entry, partition));
    }

    /// One partition's release state machine (#265 increment 5): HELD (role OWNER/REPLICA) cancels any
    /// candidacy; role NONE starts (or continues) the debounce; past the window the catch-up + owner gates
    /// decide release. Held candidacy is re-checked every tick until the gates pass or the role returns.
    @Contract
    private void evaluatePartitionRelease(String name, StreamEntry entry, int partition) {
        var ref = new PartitionRef(name, partition);

        if (placementRoleSupplier.roleFor(name, partition) != Role.NONE) {
            scheduler.releaseCandidacy().remove(ref);

            return;
        }

        var since = scheduler.releaseCandidacy().putIfAbsent(ref, reconcileTick.get());

        if (since == null || reconcileTick.get() - since < RELEASE_DEBOUNCE_TICKS) {
            return;
        }

        if (releaseAllowed(name, partition)) {
            releasePartitionRing(name, entry, ref);
        }
    }

    /// The two release gates (#265 increment 5, owner decision B): the owner rule (committed owner is
    /// elsewhere) AND the catch-up gate (≥ effective, clamped RF OTHER replicas CAUGHT_UP). Both must pass —
    /// the CLAMPED RF means a cluster-shrink reshuffle does not demand copies the shrunk cluster cannot host,
    /// and an owner that lost the HRW role but is still the committed owner holds until ownership moves.
    private boolean releaseAllowed(String name, int partition) {
        return ownerReleaseGuard.committedOwnerElsewhere(name, partition) && caughtUpEnough(name, partition);
    }

    private boolean caughtUpEnough(String name, int partition) {
        return option(streams.get(name)).map(entry -> catchupSource.catchupView(name, partition)
                                                                   .caughtUpReplicaCount() >= effectiveReplicationFactor(entry.config()))
                     .or(false);
    }

    /// Effective (clamped) replication factor for the release catch-up gate: APP ⇒ `clamp(replicas, 1,
    /// clusterSize)`, SYSTEM ⇒ the full cluster — the SAME formula [ReplicaPlacement] uses for placement, so
    /// the gate's RF matches the placement RF. `0` when the cluster size is unknown (Forge/unit), which makes
    /// the gate trivially pass — those managers never run the reconcile.
    private int effectiveReplicationFactor(StreamConfig config) {
        var streamClass = isSystemStream(config.name())
                          ? StreamClass.SYSTEM
                          : StreamClass.APP;

        return ReplicaPlacement.replicationFactor(streamClass,
                                                  config.replicationFactor(),
                                                  clusterSizeSupplier.getAsInt());
    }

    /// Release a single materialized partition's ring on confirmed role loss (#265 increment 5). Atomic remove
    /// from the entry's `materialized` map — the SAME discipline `reapIfIdle`/`close` use: an in-flight
    /// read/append that already resolved the ring finishes against it (its `append` then sees the named
    /// BUFFER_CLOSED), a new access gets [Option#none] → PARTITION_NOT_LOCAL and forwards. Control bytes return
    /// to the pool and the ring `close()` seam-releases its data bytes; the per-partition WAL FILE is KEPT on
    /// disk (cheap re-hydration on flap-back + crash-recovery value — reaper cleanup is future work).
    private void releasePartitionRing(String name, StreamEntry entry, PartitionRef ref) {
        entry.releasePartition(ref.partition()).onPresent(mp -> completeRelease(entry, ref, mp));
    }

    @Contract
    private void completeRelease(StreamEntry entry, PartitionRef ref, StreamEntry.MaterializedPartition mp) {
        var controlBytes = mp.ring().controlBytes();

        release(controlBytes);
        mp.close();
        forgetReplicatedWrites(ref.streamName(), ref.partition(), mp.wal());
        scheduler.releaseCandidacy().remove(ref);
        closeRefusedCuts(ref.streamName(),
                         partition -> partition == ref.partition(),
                         "this node no longer hosts the partition's replica");
        freeReshuffleSlot(ref);
        dropDurableWatermark(ref);
        setReleasedBound(StreamEntry.logName(entry.config(), ref.partition()),
                         mp.wal());
        releasedSinceBoot.incrementAndGet();
        log.info("Released stream partition {}[{}] on role loss — ring + {} control floor bytes freed, WAL retained on disk",
                 ref.streamName(),
                 ref.partition(),
                 controlBytes);
    }

    /// Drain queued materializations as slots free (#265 increment 5): the system queue FIRST (owner decision
    /// 2026-07-05 — cluster-critical streams never wait behind app-stream pressure), then the app queue in FIFO order.
    /// Each class purges stale refs (stream gone / no longer held / already materialized) and then, while a slot is free,
    /// dequeues and materializes the first queued ref that can proceed (app: budget headroom too — the budget-AND),
    /// skipping, not stopping at, any ahead of it that cannot (#1811).
    private void drainMaterializeQueue() {
        drainClass(scheduler.systemMaterializeQueue(), true);
        drainClass(scheduler.appMaterializeQueue(), false);
    }

    @Contract
    private void drainClass(Deque<PartitionRef> queue, boolean system) {
        queue.removeIf(this::purgeStaleQueued);
        var attempts = queue.size();
        // Bounded by the entry size: a ref that is paced again is re-queued at the tail and must not be re-tried
        // within the same tick.
        while (attempts--> 0 && drainOne(queue, system)) {
            continue;
        }
    }

    /// Materialize the next drainable queued ref. False when nothing proceeded.
    private boolean drainOne(Deque<PartitionRef> queue, boolean system) {
        return nextDrainable(queue, system).filter(queue::remove)
                            .onPresent(this::materializeQueued)
                            .isPresent();
    }

    /// First queued ref, in FIFO order, that needs no slot or has one free (with no free permit, the first partition that has
    /// since become OWNER: an owner materialize is never paced ([#buildAndInstall]), so it must not wait behind replica
    /// backfills for a permit it will not take, #1805) AND passes the budget-AND ([#headCanProceed]).
    ///
    /// #1811 (spec 14.3 item 1): skip-not-block. A ref whose floor no longer fits the budget is skipped, not waited on: the
    /// first ref in the class that fits is taken. A skipped ref is not moved: it keeps its position, so the next pass
    /// offers it first, and it is admitted as soon as it fits. There is deliberately no reservation for a ref skipped
    /// repeatedly (#1811 asks for skip-not-block only; a reservation would bring back a bounded head-of-line block).
    /// L-20: a large ref can therefore wait while smaller partitions behind it are admitted; its wait is bounded only by
    /// budget being released, never by a skip count.
    private Option<PartitionRef> nextDrainable(Deque<PartitionRef> queue, boolean system) {
        return queue.stream()
                    .filter(this::slotAvailableFor)
                    .filter(ref -> headCanProceed(ref, system))
                    .findFirst()
                    .map(Option::some)
                    .orElseGet(Option::none);
    }

    /// Note (#1805 R2): the OWNER clause lets an owner-role ring materialize with no permit, so a partition that
    /// materialized as OWNER and later turns REPLICA backfills uncounted against `reshuffle_concurrency` — a
    /// transient pacing excess (the same class exists at base whenever a permit is free). The off-heap budget is
    /// still enforced by `materializeNow`.
    private boolean slotAvailableFor(PartitionRef ref) {
        return reshuffleSlots.availablePermits() > 0 || placementRoleSupplier.roleFor(ref.streamName(), ref.partition()) == Role.OWNER;
    }

    /// Drop a queued ref no longer drainable — stream removed, this node no longer holds the partition (role
    /// NONE), or already materialized — clearing its dedup entry so a fresh request can re-queue.
    private boolean purgeStaleQueued(PartitionRef ref) {
        var stale = !drainEligible(ref);

        if (stale) {
            scheduler.queuedMaterializations().remove(ref);
        }

        return stale;
    }

    private boolean drainEligible(PartitionRef ref) {
        return option(streams.get(ref.streamName())).map(entry -> drainEligibleIn(ref, entry))
                     .or(false);
    }

    private boolean drainEligibleIn(PartitionRef ref, StreamEntry entry) {
        return entry.ringFor(ref.partition())
                    .isEmpty() && shouldMaterialize(ref.streamName(), ref.partition());
    }

    /// A queued ref may materialize when a slot is free (the caller's guard) and — for an APP stream — the
    /// pool has headroom for its floor (the budget-AND; a system stream bypasses this and oversubscribes if
    /// needed). An app ref that cannot get budget is skipped, not waited on (#1811, [#nextDrainable]).
    private boolean headCanProceed(PartitionRef head, boolean system) {
        return system || availableBytes() >= floorFor(head);
    }

    private long floorFor(PartitionRef ref) {
        return option(streams.get(ref.streamName())).map(entry -> perPartitionFloorBytes(entry.config()))
                     .or(0L);
    }

    @Contract
    private void materializeQueued(PartitionRef ref) {
        scheduler.queuedMaterializations().remove(ref);
        materializePartition(ref.streamName(), ref.partition()).onFailure(cause -> log.debug("Queued materialize of {}[{}] did not complete this tick: {}",
                                                                                             ref.streamName(),
                                                                                             ref.partition(),
                                                                                             cause.message()));
    }

    /// Budget-deferred single-partition materialization (#265 increment 3, spec §6/§11): the per-partition
    /// floor does not fit, so NO ring is built (no over-subscription). Emit the named budget event to the
    /// sink + WARN and return {@link StreamError.MaterializeBudgetExceeded} — DISTINCT from
    /// {@link StreamError.General#PARTITION_NOT_LOCAL} (a genuine non-replica the caller FORWARDS): this
    /// node IS the holder, so the caller RETRIES (reconcile hook next tick / owner-append client retry),
    /// never a forward loop. The partition stays DEFERRED (metadata-only) until budget frees.
    private Result<OffHeapRingBuffer> reportMaterializeDeferred(StreamConfig config, int partition, long floorBytes) {
        log.warn("Off-heap budget exhausted materializing {}[{}]: need {} floor bytes, {} available of {} — partition deferred metadata-only",
                 config.name(),
                 partition,
                 floorBytes,
                 availableBytes(),
                 maxTotalBytes);
        exhaustionSink.accept(Exhaustion.createFloor(config, floorBytes, availableBytes(), maxTotalBytes));

        return new StreamError.MaterializeBudgetExceeded(config.name(),
                                                         partition,
                                                         floorBytes,
                                                         availableBytes(),
                                                         maxTotalBytes).result();
    }

    private OffHeapRingBuffer installOrRelease(StreamEntry entry,
                                               int partition,
                                               StreamEntry.MaterializedPartition candidate,
                                               long floorBytes) {
        var winner = entry.installPartition(partition, candidate);

        dropDurableWatermark(new PartitionRef(entry.config().name(),
                                              partition));
        if (winner != candidate) {
            release(floorBytes);
            candidate.closeWithoutRelease();
        }

        return winner.ring();
    }

    /// Per-partition floor = `OffHeapRingBuffer.floorBytes(count, bytes, maxEventSize)` over the stream's ring window
    /// ([#ringWindow]) = `(header + index + first data region)`, the first region holding one maximal event: the bytes one
    /// partition ring allocates at construction. Shared by the per-stream held-floor admission and the #265 hydration
    /// snapshot's per-materialized-ring byte tally. At the default window (16 384 entries, 4 MiB) and a 1 MiB event size it
    /// is 1 441 856 B; an `entity:` ring's is 1 288 640 B.
    private static long perPartitionFloorBytes(StreamConfig config) {
        var window = ringWindow(config);

        return OffHeapRingBuffer.floorBytes(window.count(), window.bytes(), config.maxEventSizeBytes());
    }

    /// The entries and bytes one partition ring of a stream holds: the one function that decides the ring window. Computed
    /// from the config on every call and held in no per-partition state.
    /// - `system:` keeps its committed retention (its ring stays sized as it was);
    /// - `entity:` gets [EntityRingWindow], never the user defaults;
    /// - any other stream gets its declared `[hot]` values, each absent one taking the default:
    ///   [RingGeometry#HOT_WINDOW_ENTRIES] entries and [RingGeometry#hotWindowBytes] of the stream's event size.
    ///
    /// Retention no longer sizes a user ring: it bounds what is kept, not what is held in memory.
    static RingWindow ringWindow(StreamConfig config) {
        return isSystemStream(config.name())
               ? RingWindow.ringWindow(config.retention().maxCount(),
                                       config.retention().maxBytes())
               : userOrEntityWindow(config);
    }

    private static RingWindow userOrEntityWindow(StreamConfig config) {
        return config.name()
                     .startsWith(ENTITY_STREAM_PREFIX)
               ? RingWindow.ringWindow(EntityRingWindow.CAPACITY, EntityRingWindow.MAX_BYTES)
               : declaredOrDefaultWindow(config);
    }

    private static RingWindow declaredOrDefaultWindow(StreamConfig config) {
        var hot = config.declaration().flatMap(StreamDeclaration::hot);

        return RingWindow.ringWindow(hot.flatMap(HotWindowDeclaration::maxCount).or(RingGeometry.HOT_WINDOW_ENTRIES),
                                     hot.flatMap(HotWindowDeclaration::maxBytes)
                                        .or(() -> RingGeometry.hotWindowBytes(config.maxEventSizeBytes())));
    }

    /// A ring window: `count` entries (the index) and `bytes` of data region, per partition copy.
    record RingWindow(long count, long bytes) {
        static RingWindow ringWindow(long count, long bytes) {
            return new RingWindow(count, bytes);
        }
    }

    /// The partition's COMMITTED span as a consumer or operator may see it (#2087): the head is the visible position and the
    /// count is the records between the tail and it, never the appended head or the ring's raw count. A partition with nothing
    /// visible reports `(-1, -1, 0)`, the encoding of an absent ring. The replication code, which needs what this node HOLDS,
    /// asks [#appendedHead].
    public Result<PartitionInfo> partitionInfo(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).map(buffer -> committedInfo(partition, buffer));
    }

    /// The highest offset this node holds for the partition, committed or not; `-1` when nothing is held. Replication-class:
    /// the highest-watermark contest and the catch-up `fromOffset` are about what is held, not what a consumer may see.
    public long appendedHead(String streamName, int partition) {
        return resolvePartitionBuffer(streamName, partition).map(OffHeapRingBuffer::headOffset)
                                     .or(-1L);
    }

    private static PartitionInfo committedInfo(int partition, OffHeapRingBuffer buffer) {
        var visibleHead = Math.min(buffer.headOffset(), buffer.visibleOffset());
        var tail = buffer.tailOffset();

        return visibleHead < 0 || visibleHead < tail
               ? PartitionInfo.partitionInfo(partition, -1L, -1L, 0L)
               : PartitionInfo.partitionInfo(partition, visibleHead, tail, visibleHead - tail + 1);
    }

    private static long committedCount(OffHeapRingBuffer buffer) {
        return committedInfo(0, buffer).eventCount();
    }

    public Result<List<PartitionInfo>> allPartitionInfo(String streamName) {
        return option(streams.get(streamName)).toResult(new StreamError.StreamNotFound(streamName))
                     .map(StreamPartitionManager::buildAllPartitionInfo);
    }

    /// One [PartitionInfo] per DECLARED partition, in index order (#265 increment 2). A materialized
    /// partition reports its live ring head/tail/count; a metadata-only partition (not held on this node)
    /// reports an empty `(-1, -1, 0)` so the listing still has one entry per declared partition.
    private static List<PartitionInfo> buildAllPartitionInfo(StreamEntry entry) {
        var infos = new ArrayList<PartitionInfo>();

        for (int i = 0; i < entry.declaredPartitions(); i++) {
            infos.add(partitionInfoFor(entry, i));
        }

        return List.copyOf(infos);
    }

    private static PartitionInfo partitionInfoFor(StreamEntry entry, int partition) {
        return entry.ringFor(partition)
                    .map(buffer -> committedInfo(partition, buffer))
                    .or(PartitionInfo.partitionInfo(partition, -1L, -1L, 0L));
    }

    public record StreamInfo(String name, int partitions, long totalEvents, long totalBytes) {
        public static StreamInfo streamInfo(String name, int partitions, long totalEvents, long totalBytes) {
            return new StreamInfo(name, partitions, totalEvents, totalBytes);
        }
    }

    public record PartitionInfo(int partition, long headOffset, long tailOffset, long eventCount) {
        public static PartitionInfo partitionInfo(int partition, long headOffset, long tailOffset, long eventCount) {
            return new PartitionInfo(partition, headOffset, tailOffset, eventCount);
        }
    }

    /// Per-node hydration snapshot (#265 increment 0). `totalAllocatedBytes` / `maxTotalBytes` are the
    /// live budget counters; `overBudget` is `totalAllocatedBytes > maxTotalBytes` — a follower can no
    /// longer over-subscribe as of increment 3 (spec §6), so this stays false in steady state and is
    /// retained as a belt-and-braces sensor. `deferredPartitions` (#265 increment 3) is the node-wide
    /// count of held-but-not-yet-materialized partitions across all streams — the budget-defer sensor
    /// (spec §6). `perStreamCeiling` / `clusterAggregateGuard` / `currentAggregatePartitionSlots` /
    /// `aggregateHeadroom` / `configOverCeilingStreams` (#265 increment 4, spec §7) are the partition-cap
    /// observability: the absolute per-stream ceiling, the `100 × nodes × maxDeclaredReplicas` aggregate guard
    /// (`-1` when the cluster size is unknown on a non-cluster manager), the current cluster ring-slot total
    /// (Σ `partitions × replicas`), the remaining headroom (`guard − current`, or `-1` when unenforced), and
    /// the count of streams whose committed config is over the ceiling (the follower-defense flag). `streams`
    /// carries one [StreamHydration] per live stream. `releaseCandidates` (#265 increment 5) is the number of
    /// materialized partitions currently DEBOUNCING toward release (role went NONE, not yet released);
    /// `releasedPartitionsSinceBoot` the running count of partition rings released on role loss since this node
    /// booted; `materializeQueueDepth` the number of partitions queued behind the `reshuffle_concurrency` slot
    /// limit (system + app queues) awaiting a free slot.
    public record HydrationSnapshot(long totalAllocatedBytes,
                                    long maxTotalBytes,
                                    boolean overBudget,
                                    long deferredPartitions,
                                    int perStreamCeiling,
                                    long clusterAggregateGuard,
                                    long currentAggregatePartitionSlots,
                                    long aggregateHeadroom,
                                    int configOverCeilingStreams,
                                    long releaseCandidates,
                                    long releasedPartitionsSinceBoot,
                                    long materializeQueueDepth,
                                    List<StreamHydration> streams) {}

    /// Per-stream hydration view (#265 increment 0). `partitionsDeclared` is the configured partition
    /// count; `ringsMaterialized` the number of partition rings actually built locally (a non-replica
    /// builds fewer, increment 2); `partitionsDeferred` (#265 increment 3) the held partitions NOT yet
    /// materialized (`max(0, held − materialized)` — budget-deferred per spec §6 or pre-membership per
    /// §5.4); `floorBytesAllocated` the per-partition floor times the materialized ring count;
    /// `overCeiling` (#265 increment 4, spec §7) whether this committed config declares more partitions than
    /// the per-stream ceiling (the follower-defense flag — materialization still proceeds under the budget
    /// backstop); `roleCounts` the placement-role tally under the current supplier (default: all OWNER).
    public record StreamHydration(String name,
                                  int partitionsDeclared,
                                  int ringsMaterialized,
                                  int partitionsDeferred,
                                  long floorBytesAllocated,
                                  boolean overCeiling,
                                  Map<ReplicaSetController.Role, Long> roleCounts) {}

    /// Off-heap budget exhaustion signal handed to the injected sink. Node-id-agnostic by design —
    /// the Wave 3 aggregator stamps the node id when it converts this into a `ClusterEvent`. `phase`
    /// distinguishes create-floor exhaustion (loud, fails the create) from growth exhaustion (the
    /// buffer could not grow). See spec §4.5c / reconciliation #14.
    public record Exhaustion(String streamName,
                             int partitions,
                             Phase phase,
                             long requestedBytes,
                             long availableBytes,
                             long maxTotalBytes,
                             ConsistencyMode consistencyMode) {
        public enum Phase {
            CREATE_FLOOR,
            GROWTH,
            CONFIG_OVER_CEILING,
            SYSTEM_OVERSUBSCRIBE
        }

        static Exhaustion createFloor(StreamConfig config,
                                      long requestedBytes,
                                      long availableBytes,
                                      long maxTotalBytes) {
            return new Exhaustion(config.name(),
                                  config.partitions(),
                                  Phase.CREATE_FLOOR,
                                  requestedBytes,
                                  availableBytes,
                                  maxTotalBytes,
                                  config.consistencyMode());
        }

        static Exhaustion growth(StreamConfig config, long requestedBytes, long availableBytes, long maxTotalBytes) {
            return new Exhaustion(config.name(),
                                  config.partitions(),
                                  Phase.GROWTH,
                                  requestedBytes,
                                  availableBytes,
                                  maxTotalBytes,
                                  config.consistencyMode());
        }

        /// Follower over-ceiling signal (#265 increment 4, spec §7/§11): a committed config declares more
        /// partitions than the per-stream ceiling. Carries the declared partition count in `partitions`; the
        /// byte fields are 0 (a partition-count admission event, not an off-heap shortage). Routed through the
        /// SAME exhaustion sink so the aggregator stamps the node id and emits it, throttled on its own
        /// `(stream, CONFIG_OVER_CEILING)` bucket.
        static Exhaustion overCeiling(StreamConfig config) {
            return new Exhaustion(config.name(),
                                  config.partitions(),
                                  Phase.CONFIG_OVER_CEILING,
                                  0L,
                                  0L,
                                  0L,
                                  config.consistencyMode());
        }

        /// System-stream budget-oversubscribe signal (#265 increment 5, owner decision 2026-07-05): a
        /// cluster-critical `system:*` stream reserved its floor PAST the off-heap cap rather than defer.
        /// A DISTINCT phase from the app-stream `CREATE_FLOOR` deferral so operators can tell a deliberate,
        /// bounded system oversubscription apart from an app-stream budget shortage. Carries the same byte
        /// framing as the budget events.
        static Exhaustion systemOversubscribe(StreamConfig config,
                                              long requestedBytes,
                                              long availableBytes,
                                              long maxTotalBytes) {
            return new Exhaustion(config.name(),
                                  config.partitions(),
                                  Phase.SYSTEM_OVERSUBSCRIBE,
                                  requestedBytes,
                                  availableBytes,
                                  maxTotalBytes,
                                  config.consistencyMode());
        }

        public String summary() {
            return switch (phase) {
                case CONFIG_OVER_CEILING -> ceilingSummary();
                case CREATE_FLOOR, GROWTH, SYSTEM_OVERSUBSCRIBE -> budgetSummary();
            };
        }

        private String ceilingSummary() {
            return "Committed stream config over per-stream partition ceiling for stream '" + streamName
                 + "' (" + partitions
                 + " partitions, ceiling " + MAX_PARTITIONS_PER_STREAM_CEILING
                 + ")";
        }

        private String budgetSummary() {
            return "Off-heap budget exhausted (" + phaseLabel()
                 + ") for stream '" + streamName
                 + "' (" + partitions
                 + " parts): need " + requestedBytes
                 + " bytes, " + availableBytes
                 + " available of " + maxTotalBytes;
        }

        public Map<String, String> details() {
            return switch (phase) {
                case CONFIG_OVER_CEILING -> ceilingDetails();
                case CREATE_FLOOR, GROWTH, SYSTEM_OVERSUBSCRIBE -> budgetDetails();
            };
        }

        private Map<String, String> ceilingDetails() {
            return Map.of("streamName",
                          streamName,
                          "declaredPartitions",
                          Integer.toString(partitions),
                          "phase",
                          phaseLabel(),
                          "ceiling",
                          Integer.toString(MAX_PARTITIONS_PER_STREAM_CEILING),
                          "consistencyMode",
                          consistencyMode.name());
        }

        private Map<String, String> budgetDetails() {
            return Map.of("streamName",
                          streamName,
                          "partitions",
                          Integer.toString(partitions),
                          "phase",
                          phaseLabel(),
                          "requestedBytes",
                          Long.toString(requestedBytes),
                          "availableBytes",
                          Long.toString(availableBytes),
                          "maxTotalBytes",
                          Long.toString(maxTotalBytes),
                          "consistencyMode",
                          consistencyMode.name());
        }

        private String phaseLabel() {
            return phase.name()
                        .toLowerCase(Locale.ROOT)
                        .replace('_', '-');
        }
    }

    record StreamEntry(StreamConfig config,
                       int declaredPartitions,
                       ConcurrentHashMap<Integer, MaterializedPartition> materialized,
                       long createdAt,
                       AtomicLong lastActivityRef,
                       AtomicBoolean configCommitted) implements AutoCloseable {
        /// A locally-materialized partition (#265 increment 2): its [OffHeapRingBuffer] plus the optional
        /// per-partition [AppendLog]. Only OWNER/REPLICA partitions (under the current placement) are
        /// materialized; a metadata-only (non-replica) partition has NO entry in `materialized` — no ring,
        /// no reserved off-heap bytes. Rings are only ever ADDED this increment (at hydrate for held
        /// partitions, lazily via the reconcile hook / owner-append safety valve); release-on-role-loss is
        /// increment 5.
        record MaterializedPartition(OffHeapRingBuffer ring, Option<AppendLog> wal) {
            /// Genuine removal / shutdown close: the ring `close()` seam-releases its first-segment +
            /// grown data bytes; the WAL channel is flushed + closed (the file is kept for a later replay).
            @Contract
            void close() {
                ring.close();
                closeWal(wal);
            }

            /// Close a duplicate that LOST the install race (or whose WAL open/recovery failed): free the
            /// native Arena WITHOUT seam-releasing (the manager releases the reserved floor lump itself)
            /// and close the WAL channel WITHOUT deleting the file (the install winner shares the same
            /// `<base>/<stream>/<partition>.wal`). Mirrors `closeBuilt`'s `closeWithoutRelease` contract.
            @Contract
            void closeWithoutRelease() {
                ring.closeWithoutRelease();
                closeWal(wal);
            }

            @Contract
            void deleteWal() {
                deleteWalFile(wal);
            }
        }

        /// Materialize the partitions THIS node holds (#265 increment 2). `shouldMaterialize` gates each
        /// declared partition on placement — a ring is built iff `roleFor(stream, partition) ∈ {OWNER,
        /// REPLICA}`; a non-replica partition is metadata-only (absent from `materialized`, no ring, no
        /// bytes). The selected rings thread the per-partition floor-allocation `Result` (bug #6): a
        /// native-OOM ring alloc closes the siblings already built and returns the canonical
        /// `STREAM_MEMORY_EXCEEDED` (preserving `transientCapacity()` retry-classification). Each built
        /// ring is paired with its per-partition WAL (`logs`, W6) and its un-sealed tail replayed at
        /// ORIGINAL offsets (W4, bounded by `lastSealedOffset`); a WAL-open/replay failure closes the built
        /// rings and propagates with its own cause. When NO partition is held (non-replica node) the entry
        /// is built with an EMPTY `materialized` map — metadata present, zero off-heap bytes reserved.
        static Result<StreamEntry> fromConfig(StreamConfig config,
                                              EvictionListener listener,
                                              LongPredicate reserve,
                                              LongConsumer release,
                                              LongSupplier budgetFreed,
                                              IntPredicate shouldMaterialize,
                                              Option<AppendLog.Opener> logs,
                                              LastSealedOffsetSource lastSealedOffset,
                                              TrimFailure trimFailed,
                                              WalFailStop failStopped) {
            var selected = selectedPartitions(config, shouldMaterialize);
            var ringResults = buildRings(config, selected, listener, reserve, release, budgetFreed);

            return Result.allOf(ringResults)
                         .mapError(_ -> StreamError.General.STREAM_MEMORY_EXCEEDED)
                         .flatMap(rings -> openEntryWals(config,
                                                         selected,
                                                         rings,
                                                         logs,
                                                         lastSealedOffset,
                                                         trimFailed,
                                                         failStopped))
                         .onFailure(_ -> closeBuilt(ringResults));
        }

        /// Metadata-only entry (#265 increment 3): the committed config with an EMPTY `materialized` map —
        /// no ring, no reserved off-heap bytes, no WAL. Used when hydration is DEFERRED by budget (spec §6):
        /// the follower holds the stream metadata (does not diverge from committed config) while its held
        /// partitions materialize later through the deferred-retry entry point once budget frees. Cannot
        /// fail (nothing is allocated), so — unlike {@link #fromConfig} — it returns the entry directly.
        static StreamEntry metadataOnly(StreamConfig config) {
            var now = System.currentTimeMillis();

            return new StreamEntry(config,
                                   config.partitions(),
                                   new ConcurrentHashMap<>(),
                                   now,
                                   new AtomicLong(now),
                                   new AtomicBoolean(false));
        }

        /// The declared partitions THIS node materializes under the current placement — the ordered subset
        /// of `[0, partitions)` for which `shouldMaterialize` holds (OWNER/REPLICA). Empty on a non-replica
        /// node.
        private static List<Integer> selectedPartitions(StreamConfig config, IntPredicate shouldMaterialize) {
            return IntStream.range(0,
                                   config.partitions())
                            .filter(shouldMaterialize)
                            .boxed()
                            .toList();
        }

        private static List<Result<OffHeapRingBuffer>> buildRings(StreamConfig config,
                                                                  List<Integer> selected,
                                                                  EvictionListener listener,
                                                                  LongPredicate reserve,
                                                                  LongConsumer release,
                                                                  LongSupplier budgetFreed) {
            return selected.stream()
                           .map(partition -> buildRing(config, partition, listener, reserve, release, budgetFreed))
                           .toList();
        }

        private static Result<OffHeapRingBuffer> buildRing(StreamConfig config,
                                                           int partition,
                                                           EvictionListener listener,
                                                           LongPredicate reserve,
                                                           LongConsumer release,
                                                           LongSupplier budgetFreed) {
            var window = ringWindow(config);

            return OffHeapRingBuffer.offHeapRingBuffer(config.name(),
                                                       partition,
                                                       window.count(),
                                                       window.bytes(),
                                                       config.maxEventSizeBytes(),
                                                       listener,
                                                       deriveEvictionPolicy(config),
                                                       reserve,
                                                       release,
                                                       budgetFreed);
        }

        /// Lazily materialize ONE held partition (#265 increment 2 — the reconcile hook + owner-append
        /// safety valve). Builds the ring (collapsing a native-OOM to `STREAM_MEMORY_EXCEEDED`), opens its
        /// per-partition WAL and replays the un-sealed tail (W4/W6). On any failure the ring is freed
        /// WITHOUT seam-release (the manager releases the reserved floor lump) so there is no Arena leak.
        static Result<MaterializedPartition> materializeOne(StreamConfig config,
                                                            int partition,
                                                            EvictionListener listener,
                                                            LongPredicate reserve,
                                                            LongConsumer release,
                                                            LongSupplier budgetFreed,
                                                            Option<AppendLog.Opener> logs,
                                                            LastSealedOffsetSource lastSealedOffset,
                                                            TrimFailure trimFailed,
                                                            WalFailStop failStopped) {
            return buildRing(config, partition, listener, reserve, release, budgetFreed).mapError(_ -> StreamError.General.STREAM_MEMORY_EXCEEDED)
                            .flatMap(ring -> openAndRecoverOne(config,
                                                               partition,
                                                               ring,
                                                               logs,
                                                               lastSealedOffset,
                                                               trimFailed,
                                                               failStopped));
        }

        private static Result<MaterializedPartition> openAndRecoverOne(StreamConfig config,
                                                                       int partition,
                                                                       OffHeapRingBuffer ring,
                                                                       Option<AppendLog.Opener> logs,
                                                                       LastSealedOffsetSource lastSealedOffset,
                                                                       TrimFailure trimFailed,
                                                                       WalFailStop failStopped) {
            return openWal(config, partition, logs, lastSealedOffset, failStopped).onFailure(_ -> ring.closeWithoutRelease())
                          .flatMap(wal -> recoverOne(config, partition, ring, wal, lastSealedOffset, trimFailed));
        }

        private static Result<MaterializedPartition> recoverOne(StreamConfig config,
                                                                int partition,
                                                                OffHeapRingBuffer ring,
                                                                Option<AppendLog> wal,
                                                                LastSealedOffsetSource lastSealedOffset,
                                                                TrimFailure trimFailed) {
            return recoverPartition(config.name(),
                                    partition,
                                    ring,
                                    wal,
                                    lastSealedOffset,
                                    trimFailed).map(_ -> new MaterializedPartition(ring, wal))
                                   .onFailure(_ -> closeRingAndWal(ring, wal));
        }

        @Contract
        private static void closeRingAndWal(OffHeapRingBuffer ring, Option<AppendLog> wal) {
            ring.closeWithoutRelease();
            closeWal(wal);
        }

        private static StreamEntry entryOf(StreamConfig config,
                                           List<Integer> selected,
                                           List<OffHeapRingBuffer> rings,
                                           List<Option<AppendLog>> wals) {
            var map = new ConcurrentHashMap<Integer, MaterializedPartition>();

            for (int i = 0; i < selected.size(); i++) {
                map.put(selected.get(i),
                        new MaterializedPartition(rings.get(i), wals.get(i)));
            }

            var now = System.currentTimeMillis();

            return new StreamEntry(config, config.partitions(), map, now, new AtomicLong(now), new AtomicBoolean(false));
        }

        /// Pair the freshly-built held rings with their per-partition [AppendLog] (W6) and replay each
        /// WAL's un-sealed tail back into its ring (W4). A [Option#none] `logs` yields a
        /// selected-aligned list of [Option#none] (no WAL ⇒ unchanged behavior); a present opener opens
        /// `<stream>/<partition>` for each SELECTED partition index and recovers its tail. A
        /// WAL-open or replay failure closes the WALs already opened and propagates, leaving the caller to
        /// free the rings.
        private static Result<StreamEntry> openEntryWals(StreamConfig config,
                                                         List<Integer> selected,
                                                         List<OffHeapRingBuffer> rings,
                                                         Option<AppendLog.Opener> logs,
                                                         LastSealedOffsetSource lastSealedOffset,
                                                         TrimFailure trimFailed,
                                                         WalFailStop failStopped) {
            return openWals(config, selected, logs, lastSealedOffset, failStopped).flatMap(wals -> recoverWals(config,
                                                                                                               selected,
                                                                                                               rings,
                                                                                                               wals,
                                                                                                               lastSealedOffset,
                                                                                                               trimFailed))
                           .map(wals -> entryOf(config, selected, rings, wals));
        }

        /// Replay every partition's un-sealed WAL tail into its fresh ring (streaming-persistence W4),
        /// returning the same partition-aligned WAL list on success so the entry can be assembled. Runs
        /// ONCE at build time, before the partition is published/serving, so the ring is empty and the
        /// replayed events land at their original offsets. On any partition's replay failure the WALs are
        /// closed and the failure propagates (the rings are freed by the caller).
        private static Result<List<Option<AppendLog>>> recoverWals(StreamConfig config,
                                                                   List<Integer> selected,
                                                                   List<OffHeapRingBuffer> rings,
                                                                   List<Option<AppendLog>> wals,
                                                                   LastSealedOffsetSource lastSealedOffset,
                                                                   TrimFailure trimFailed) {
            var results = new ArrayList<Result<Unit>>(rings.size());

            for (int i = 0; i < rings.size(); i++) {
                results.add(recoverPartition(config.name(),
                                             selected.get(i),
                                             rings.get(i),
                                             wals.get(i),
                                             lastSealedOffset,
                                             trimFailed));
            }

            return Result.allOf(results)
                         .map(_ -> wals)
                         .onFailure(_ -> wals.forEach(StreamEntry::closeWal));
        }

        /// Recover one partition's ring. One rule on every path (#1441): the next offset is the highest DURABLE
        /// offset + 1, the maximum over every durable source. There are two, and the floor is read ONCE for both:
        ///   - the sealed floor `lastSealedOffset` rebuilt at boot from the refs in the streams metadata snapshot on
        ///     disk. The ring is seeded at it, so the next append is `floor + 1`;
        ///   - with a WAL, the WAL tail above that floor, placed at its stored offsets (contiguous from `floor + 1`
        ///     or refused), so the next append is `max(floor, tail end) + 1`.
        ///
        /// The snapshot runs behind the live refs (≤100 mutations / 30 s), so the floor alone is not the highest
        /// sealed offset after a crash. Each path covers that lag: with a WAL, truncation is bounded by the same
        /// on-disk floor (#1345), so the WAL still holds every record above it; without one, a seal resolves only
        /// once a snapshot holding its ref is on disk (`RefDurability`), so the floor covers
        /// every completed seal. What a no-WAL crash loses is the range above the last COMPLETED seal -- records
        /// never in the durable tier, which that mode does not promise to keep.
        ///
        /// The WAL is attached to the ring's eviction listener FIRST (#1234): replay can evict, and those
        /// hand-overs must already see the partition as WAL-backed.
        private static Result<Unit> recoverPartition(String streamName,
                                                     int partition,
                                                     OffHeapRingBuffer ring,
                                                     Option<AppendLog> wal,
                                                     LastSealedOffsetSource lastSealedOffset,
                                                     TrimFailure trimFailed) {
            var floor = lastSealedOffset.lastSealedOffset(streamName, partition);

            return wal.onPresent(ring::attachWal)
                      .map(w -> replayTail(streamName, partition, ring, w, floor).flatMap(_ -> trimAtOpen(streamName,
                                                                                                          partition,
                                                                                                          w,
                                                                                                          ring,
                                                                                                          trimFailed)))
                      .or(() -> seedRing(ring, floor));
        }

        /// #1638 S1, trim at open: once the ring holds the recovered head, drop every provenance entry above it -- one a
        /// crash left between its durable record and the first frame of its epoch, or a catch-up whose apply did not
        /// happen. Such a ghost would rank this copy by an epoch it holds no record of (`LogProvenance.SOURCE_ORDER`),
        /// and a promotion that picked it would lose the acked records above its head.
        ///
        /// #1638 F6: a trim that fails leaves the ghost in place, so the partition stays closed on this node -- detect and
        /// flag, never guess -- and the failure is reported with its own cause ([TrimFailure]).
        ///
        /// PR-2f (S3, know `6665558916`): the acked marker is clamped here too, to the same head -- the larger of the ring head
        /// and the log's last offset, because a log whose sealed prefix was compacted away reopens with no records while the
        /// data continues in the sealed tier -- and rewritten durably, so a crash that left it above the data never vouches
        /// for records this copy does not hold.
        private static Result<Unit> trimAtOpen(String streamName,
                                               int partition,
                                               AppendLog wal,
                                               OffHeapRingBuffer ring,
                                               TrimFailure trimFailed) {
            var head = ring.headOffset();

            return wal.truncateEpochsAboveHead(head)
                      .mapError(cause -> trimFailed.trimFailed(streamName, partition, head, cause))
                      .onSuccess(_ -> clampAckedMarker(streamName, partition, wal, head));
        }

        /// Design-out, not a refusal: a marker that could not be clamped is never restored in this incarnation (its restore
        /// is taken and dropped), so it can raise nothing, and the tail waits for replica re-acks as it would with no marker.
        /// The partition stays open: the marker is an optimisation, and the lowering it seeded already happened.
        @Contract
        private static void clampAckedMarker(String streamName, int partition, AppendLog wal, long head) {
            wal.clampAckedMarker(head).onFailure(cause -> forgoAckedRestore(streamName, partition, wal, cause));
        }

        @Contract
        private static void forgoAckedRestore(String streamName, int partition, AppendLog wal, Cause cause) {
            log.warn("Stream {} partition {}: the acked marker could not be clamped to the head; it is not restored on this start: {}",
                     streamName,
                     partition,
                     cause.message());
            wal.takeAckedRestore();
        }

        /// Place the WAL's un-sealed tail (records above the durable last-sealed offset `base`) at its
        /// STORED offsets (#1232), seeding the fresh ring first so reads below the tail cleanly miss and
        /// fall through to the tiered reader. A refusal is logged at ERROR here, where stream and
        /// partition are known: it leaves the stream unmaterialized on this node when the stream is being
        /// created, and this partition unbuilt on a lazy per-partition materialize.
        private static Result<Unit> replayTail(String streamName,
                                               int partition,
                                               OffHeapRingBuffer ring,
                                               AppendLog wal,
                                               long base) {
            var records = new ArrayList<WalRecord>();
            var visibleSeed = visibleSeed(wal, base);

            return wal.replay(-1L, records::add)
                      .flatMap(_ -> placeTail(streamName,
                                              partition,
                                              wal.path(),
                                              ring,
                                              base,
                                              visibleSeed,
                                              sortedByOffset(streamName, partition, records)))
                      .onSuccess(_ -> wal.ackedMarkerBaseline(visibleSeed))
                      .onFailure(cause -> log.error("Stream {} is not materialized on this node: partition {} refused its WAL: {}",
                                                    streamName,
                                                    partition,
                                                    cause.message()));
        }

        /// `fileRecords` is the whole file in offset order — the records at or below `base` too (lazy
        /// truncation keeps them until compaction) — because only the file's LOWEST stored offset can tell a
        /// lost head from a hole (see [#requireHead]). The tail placed is the records above `base`.
        ///
        /// Recovery therefore holds the whole file in memory at boot, one partition at a time: the
        /// un-sealed tail plus any lazily truncated records below the floor, which compaction bounds at
        /// about its 8 MB threshold. The un-sealed tail itself is bounded only by sealing. Replay already
        /// read the whole file's bytes before #1258; this keeps the parsed records too.
        ///
        /// The tail is checked for contiguity against the seed BEFORE anything is appended (#1345): a
        /// mid-log hole or duplicate refuses the partition with nothing in the ring, so no append can evict,
        /// seal, and hand the sink segments from a recovery that is about to be refused. [#placeRecord]
        /// re-checks per record as it appends; this pass is what makes the refusal total.
        private static Result<Unit> placeTail(String streamName,
                                              int partition,
                                              Path walFile,
                                              OffHeapRingBuffer ring,
                                              long base,
                                              long visibleSeed,
                                              List<WalRecord> fileRecords) {
            var tail = recordsAbove(fileRecords, base);

            return requireHead(streamName, partition, walFile, base, fileRecords).flatMap(_ -> requireContiguous(streamName,
                                                                                                                 partition,
                                                                                                                 walFile,
                                                                                                                 base,
                                                                                                                 tail))
                              .flatMap(_ -> seedRing(ring, base, visibleSeed))
                              .flatMap(_ -> appendTail(streamName, partition, walFile, ring, tail));
        }

        /// Every tail record must carry the offset the ring will assign it — `seed + 1, seed + 2, …`. The
        /// first mismatch is the refusal, with the same cause [#placeRecord] would raise at that record.
        private static Result<Unit> requireContiguous(String streamName,
                                                      int partition,
                                                      Path walFile,
                                                      long seed,
                                                      List<WalRecord> tail) {
            var expected = seed + 1;

            for (var record : tail) {
                if (record.offset() != expected) {
                    return new StreamError.WalReplayMismatch(streamName, partition, walFile, expected, record.offset()).result();
                }

                expected++;
            }

            return success(unit());
        }

        private static List<WalRecord> recordsAbove(List<WalRecord> fileRecords, long base) {
            return fileRecords.stream()
                              .filter(record -> record.offset() > base)
                              .toList();
        }

        /// Position the fresh ring so the next append is `seed + 1`; a no-op when `seed < 0` (nothing
        /// sealed, and the WAL starts at offset 0 or is empty).
        private static Result<Unit> seedRing(OffHeapRingBuffer ring, long seed) {
            return seedRing(ring, seed, seed);
        }

        /// [#seedRing], with visible seeded at `visibleSeed` (#1463, PR-2f): see [#visibleSeed].
        private static Result<Unit> seedRing(OffHeapRingBuffer ring, long seed, long visibleSeed) {
            return seed >= 0
                   ? ring.seedHead(seed, visibleSeed)
                   : success(unit());
        }

        /// #1463 (PR-2f, know `6665558916` S5/S6): a prefix sealed while unacknowledged is durable in the tier and must not
        /// read as visible after a restart, so the WAL path seeds visible at the acked marker when the marker lies below the
        /// sealed floor `base`. The lowering is role-agnostic -- it can only hide, never expose -- and runs before any
        /// listener exists, so every later change only raises visible. No marker (a log written by an older build, a torn or
        /// CRC-bad marker) means no lowering: visible is seeded at the floor, as before. A log created by this build is born
        /// with a `-1` marker, so a prefix sealed before anything was acknowledged is hidden.
        private static long visibleSeed(AppendLog wal, long base) {
            return wal.ackedMarker()
                      .map(marker -> Math.min(base,
                                              marker.offset()))
                      .or(base);
        }

        /// The file's LOWEST stored offset must be at most `base + 1` (#1278). `base` already counts every offset
        /// retention reclaimed: the sealed watermark is rebuilt from the persisted reclaimed-through floor
        /// ([org.pragmatica.aether.stream.segment.SegmentIndex#lastSealedOffset]), and retention makes that floor
        /// durable before it drops the refs it licenses. So a file starting above `base + 1` is not reclaimed
        /// history: the offsets between were neither sealed under a surviving ref nor reclaimed, and the WAL
        /// records that held them are gone -- a LOST head, refused with [StreamError.WalHeadLost] naming the range.
        /// It used to be accepted with a WARN (#1258), when nothing could tell it from retention.
        ///
        /// The lowest offset is the file's first record in offset order; for a file written by the fixed writer,
        /// which refuses a non-increasing offset, it is also the first physical record. The two differ only for an
        /// out-of-order file (pre-#1232, or a writer defect), and there the lowest offset is the right evidence:
        /// frames `[5, 2]` at floor 1 still hold offset 2 = floor + 1, so the missing 3 and 4 are a HOLE, refused
        /// by [#requireContiguous] as [StreamError.WalReplayMismatch].
        private static Result<Unit> requireHead(String streamName,
                                                int partition,
                                                Path walFile,
                                                long base,
                                                List<WalRecord> fileRecords) {
            return fileRecords.isEmpty() || fileRecords.getFirst()
                                                       .offset() <= base + 1
                   ? success(unit())
                   : headLost(new StreamError.WalHeadLost(streamName,
                                                          partition,
                                                          walFile,
                                                          base,
                                                          fileRecords.getFirst().offset()));
        }

        private static Result<Unit> headLost(StreamError.WalHeadLost lost) {
            if (COUNTED_HEADS_LOST.add(lost)) {
                WAL_RECOVERY_HEADS_LOST.incrementAndGet();
            }

            return lost.result();
        }

        /// Place the recovered records by their STORED offsets (#1232): sorted by offset (stable, so a
        /// duplicate stays adjacent to its twin), each must be exactly the offset the ring assigns next.
        /// A file whose frames are merely out of order — as the pre-#1232 owner path could write — is
        /// thereby recovered correctly; a gap between records or a duplicate stops the recovery with
        /// [StreamError.WalReplayMismatch] at the first mismatch. Records are NEVER renumbered: that would
        /// shift every later record against replicas, sealed segments and consumer cursors. The events
        /// are the un-sealed tail, which fits the fresh ring; the ordered append is used, so a recovered
        /// event may re-trigger the eviction→seal listener — idempotent for the tail being recovered.
        private static Result<Unit> appendTail(String streamName,
                                               int partition,
                                               Path walFile,
                                               OffHeapRingBuffer ring,
                                               List<WalRecord> records) {
            var placed = Result.unitResult();

            for (var record : records) {
                placed = placed.flatMap(_ -> placeRecord(streamName, partition, walFile, ring, record));
            }

            return placed;
        }

        /// The fixed writer refuses out-of-order offsets, so a file that needed reordering was written
        /// by pre-#1232 code or by a writer defect — WARNed, then placed by stored offset.
        private static List<WalRecord> sortedByOffset(String streamName, int partition, List<WalRecord> records) {
            var sorted = records.stream().sorted(Comparator.comparingLong(WalRecord::offset)).toList();

            if (!sorted.equals(records)) {
                log.warn("Stream {} partition {}: WAL frames were out of offset order (a pre-#1232 file or a writer"
                        + " defect); placing {} records by their stored offsets",
                         streamName,
                         partition,
                         records.size());
            }

            return sorted;
        }

        /// The record is placed DURABLE and NOT VISIBLE (#1387): it was read back from the fsynced WAL, so
        /// it is durable by construction, but nothing about its acks survived the restart. The plain
        /// `append` exposed every replayed offset at once — an owner then served records its confirmation
        /// peers never confirmed. Visibility is restored per role once the ring is installed
        /// ([StreamPartitionManager#restoreVisible]).
        private static Result<Unit> placeRecord(String streamName,
                                                int partition,
                                                Path walFile,
                                                OffHeapRingBuffer ring,
                                                WalRecord record) {
            var expected = ring.headOffset() + 1;

            return record.offset() == expected
                   ? ring.appendOrdered(record.payload(),
                                        record.timestampMillis(),
                                        Result::success)
                         .onSuccess(ring::markDurable)
                         .mapToUnit()
                   : new StreamError.WalReplayMismatch(streamName, partition, walFile, expected, record.offset()).result();
        }

        private static Result<List<Option<AppendLog>>> openWals(StreamConfig config,
                                                                List<Integer> selected,
                                                                Option<AppendLog.Opener> logs,
                                                                LastSealedOffsetSource lastSealedOffset,
                                                                WalFailStop failStopped) {
            return logs.map(opener -> openSelectedWals(config, selected, opener, lastSealedOffset, failStopped))
                       .or(() -> success(noWals(selected.size())));
        }

        private static Result<List<Option<AppendLog>>> openSelectedWals(StreamConfig config,
                                                                        List<Integer> selected,
                                                                        AppendLog.Opener opener,
                                                                        LastSealedOffsetSource lastSealedOffset,
                                                                        WalFailStop failStopped) {
            var results = selected.stream()
                                  .map(partition -> openPartitionWal(opener,
                                                                     config,
                                                                     partition,
                                                                     lastSealedOffset,
                                                                     failStopped).map(Option::some))
                                  .toList();

            return Result.allOf(results).onFailure(_ -> closeOpenedWals(results));
        }

        /// Open (or no-WAL) the [AppendLog] for a single lazily-materialized partition index. Mirrors
        /// {@link #openSelectedWals} for the one-partition materialize path ({@link #materializeOne}).
        private static Result<Option<AppendLog>> openWal(StreamConfig config,
                                                         int partition,
                                                         Option<AppendLog.Opener> logs,
                                                         LastSealedOffsetSource lastSealedOffset,
                                                         WalFailStop failStopped) {
            return logs.map(opener -> openPartitionWal(opener, config, partition, lastSealedOffset, failStopped).map(Option::some))
                       .or(() -> success(Option.none()));
        }

        /// The log `<stream>[@<incarnation>]/<partition>`: under the storage instance's log root in production, which
        /// keeps the pre-#1567 layout `<walBaseDir>/<stream>/<partition>.wal` for a config with no incarnation.
        ///
        /// The log gets the partition's LIVE sealed floor for its offset-order rule (I-04, #2201): the same source recovery seeds
        /// the ring from, so the first write above a ring seeded at the floor (a WAL whose last record is below it) is admitted, and
        /// any other gap is refused. Its fail-stop is reported by the manager under the subject `stream[partition]` (#2201 D-01), in place
        /// of the storage instance's report.
        private static Result<AppendLog> openPartitionWal(AppendLog.Opener opener,
                                                          StreamConfig config,
                                                          int partition,
                                                          LastSealedOffsetSource lastSealedOffset,
                                                          WalFailStop failStopped) {
            return opener.open(logName(config, partition))
                         .map(wal -> wal.withSealedFloor(() -> lastSealedOffset.lastSealedOffset(config.name(),
                                                                                                 partition)))
                         .map(wal -> wal.onFailStop(cause -> failStopped.walFailStopped(config.name(),
                                                                                        partition,
                                                                                        cause)))
                         .map(wal -> wal.onFailStopRecovered(() -> failStopped.walWritable(config.name(),
                                                                                           partition)));
        }

        /// The log of one partition of one LIFE of a stream (#1278 review), shared by the open and the read-only
        /// inspect of it: keyed by the config's incarnation, so a recreated stream never reopens the old life's WAL.
        static String logName(StreamConfig config, int partition) {
            return SegmentIndex.durableName(config.name(), config.incarnation()) + "/" + partition;
        }

        private static List<Option<AppendLog>> noWals(int count) {
            var wals = new ArrayList<Option<AppendLog>>(count);

            for (int i = 0; i < count; i++) {
                wals.add(Option.none());
            }

            return wals;
        }

        @Contract
        private static void closeOpenedWals(List<Result<Option<AppendLog>>> results) {
            results.forEach(r -> r.onSuccess(StreamEntry::closeWal));
        }

        @Contract
        private static void closeWal(Option<AppendLog> wal) {
            wal.onPresent(AppendLog::close);
        }

        /// The [AppendLog] for `partition`, or [Option#none] when the partition is metadata-only (not
        /// materialized on this node), out of range, or no WAL is configured.
        Option<AppendLog> walFor(int partition) {
            return option(materialized.get(partition)).flatMap(MaterializedPartition::wal);
        }

        /// The materialized [OffHeapRingBuffer] for `partition`, or [Option#none] when the partition is
        /// metadata-only on this node (non-replica, or not yet materialized in the deferred window) or out
        /// of range. Every consumer routes through this — a metadata-only partition never yields a ring.
        Option<OffHeapRingBuffer> ringFor(int partition) {
            return option(materialized.get(partition)).map(MaterializedPartition::ring);
        }

        /// All rings actually materialized on this node (the OWNER/REPLICA partitions), in no particular
        /// order. Used by telemetry / release accounting, which sum only over held rings.
        List<OffHeapRingBuffer> materializedRings() {
            return materialized.values()
                               .stream()
                               .map(MaterializedPartition::ring)
                               .toList();
        }

        /// Count of partition rings actually built locally (`≤ declaredPartitions`). Diverges from the
        /// declared count on a node that is not OWNER/REPLICA of every partition (#265 increment 2).
        int ringsMaterialized() {
            return materialized.size();
        }

        /// Atomically remove and return the materialized partition for `partition` (#265 increment 5 release),
        /// or [Option#none] if it was not materialized. `ConcurrentHashMap.remove` is the CAS at the map slot —
        /// the SAME discipline `reapIfIdle` uses at stream granularity; the caller frees the budget + closes the
        /// ring (keeping the WAL file). A concurrent in-flight read/append that already resolved the ring
        /// finishes against it; a new access misses ([Option#none]) and forwards.
        Option<MaterializedPartition> releasePartition(int partition) {
            return option(materialized.remove(partition));
        }

        /// The indexes of the partitions materialized on this node — the release reconcile sweeps these
        /// (#265 increment 5). A copy so the sweep can release without a concurrent-modification hazard.
        Set<Integer> materializedPartitionIndexes() {
            return Set.copyOf(materialized.keySet());
        }

        /// Install a lazily-built [MaterializedPartition] iff `partition` is not already materialized,
        /// returning the WINNER — `candidate` when it won the race, or the already-installed partition when
        /// a concurrent materialize (reconcile hook vs owner-append safety valve) beat it. The caller
        /// closes + releases the losing duplicate. `putIfAbsent` makes this a CAS at the map slot.
        MaterializedPartition installPartition(int partition, MaterializedPartition candidate) {
            return option(materialized.putIfAbsent(partition, candidate)).or(candidate);
        }

        /// On a partial-build failure, close every partition buffer that DID allocate (the others never
        /// opened an Arena) via `closeWithoutRelease` — freeing its native Arena but NOT returning its
        /// first-segment bytes to the seam, because the manager releases the ENTIRE reserved floor lump
        /// in one place (`createFreshStream`/`hydrateEntry`). Routing through `close()` here would
        /// double-release. No Arena leak, no budget skew.
        @Contract
        private static void closeBuilt(List<Result<OffHeapRingBuffer>> results) {
            results.forEach(r -> r.onSuccess(OffHeapRingBuffer::closeWithoutRelease));
        }

        /// Live bytes allocated across all MATERIALIZED partitions (control + allocated data segments).
        /// Used by telemetry and as the release-on-destroy basis. Metadata-only partitions contribute
        /// nothing. See spec §4.3.
        long allocatedBytes() {
            var total = 0L;

            for (var buffer : materializedRings()) {
                total += buffer.allocatedBytes();
            }

            return total;
        }

        /// Control-region bytes (header + index) summed across MATERIALIZED partitions. This is the portion
        /// of the floor the manager reserved but the buffer's growth/close seam does NOT account, so the
        /// manager releases exactly this on destroy (the buffer releases its data bytes itself). See
        /// spec §4.3.
        long controlBytes() {
            var total = 0L;

            for (var buffer : materializedRings()) {
                total += buffer.controlBytes();
            }

            return total;
        }

        /// Whether this stream's config has been committed to the cluster KV. Once true, a duplicate
        /// `createStream` returns `STREAM_ALREADY_EXISTS` without touching consensus.
        boolean isCommitted() {
            return configCommitted.get();
        }

        @Contract
        void markCommitted() {
            configCommitted.set(true);
        }

        long lastActivity() {
            return lastActivityRef.get();
        }

        @Contract
        void updateActivity() {
            lastActivityRef.set(System.currentTimeMillis());
        }

        /// Adopt a committed config onto THIS entry's live rings / WALs and durability state: a
        /// copy that swaps ONLY the [StreamConfig], reusing the SAME materialized-partition map, declared
        /// count, commit latch and activity clock so no buffered data is dropped and no off-heap bytes are
        /// re-reserved. Called only from the notification-thread config reconcile
        /// ({@link StreamPartitionManager#adoptConfig}) with a partition-count-compatible config.
        StreamEntry withConfig(StreamConfig newConfig) {
            return new StreamEntry(newConfig,
                                   declaredPartitions,
                                   materialized,
                                   createdAt,
                                   lastActivityRef,
                                   configCommitted);
        }

        private static EvictionPolicy deriveEvictionPolicy(StreamConfig config) {
            return config.consistencyMode() == ConsistencyMode.STRONG
                   ? EvictionPolicy.REJECT_WHEN_FULL
                   : EvictionPolicy.DROP_OLDEST;
        }

        /// Close every MATERIALIZED partition ring and its WAL channel (flush + fsync + close). Process-
        /// shutdown safe: this only closes channels and KEEPS the WAL files on disk for a later replay —
        /// file deletion happens exclusively on genuine stream removal via {@link #deleteWals}. Metadata-
        /// only partitions hold nothing and are untouched.
        @Contract
        @Override
        public void close() {
            materialized.values().forEach(MaterializedPartition::close);
        }

        /// Delete every MATERIALIZED partition's WAL file — called ONLY when the stream is genuinely removed
        /// (destroy / config-remove / idle-reap), never on process shutdown or a put-if-absent loser.
        /// The channels are already closed by {@link #close}; deletion is best-effort and a failure is
        /// logged, not propagated.
        @Contract
        void deleteWals() {
            materialized.values().forEach(MaterializedPartition::deleteWal);
        }

        @Contract
        private static void deleteWalFile(Option<AppendLog> wal) {
            wal.onPresent(w -> w.deleteFiles()
                                .onFailure(cause -> log.warn("Failed to delete WAL files of {}: {}",
                                                             w.path(),
                                                             cause.message())));
        }
    }
}
