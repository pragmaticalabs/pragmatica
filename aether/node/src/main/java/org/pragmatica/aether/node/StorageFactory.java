// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.node.backup.GitBackupRepository;
import org.pragmatica.aether.node.backup.KvBackupService;
import org.pragmatica.aether.stream.segment.SegmentProvenance;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.config.SharedTierConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.StreamingConfig;
import org.pragmatica.aether.storage.DhtStorageTier;
import org.pragmatica.cluster.node.ForwardingError;
import org.pragmatica.dht.DHTClient;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify.Is;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.parse.TimeSpan;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Retry;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;
import org.pragmatica.storage.AnchorRetention;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.DemotionConfig;
import org.pragmatica.storage.DemotionManager;
import org.pragmatica.storage.EncryptingStorageTier;
import org.pragmatica.storage.EncryptionError;
import org.pragmatica.storage.EncryptionKeyring;
import org.pragmatica.storage.GarbageCollectorConfig;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MountClaim;
import org.pragmatica.storage.MetadataSnapshot;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.PrefetchConfig;
import org.pragmatica.storage.PrefetchManager;
import org.pragmatica.storage.ReadinessState;
import org.pragmatica.storage.PromotionConfig;
import org.pragmatica.storage.PromotionManager;
import org.pragmatica.storage.SnapshotConfig;
import org.pragmatica.storage.SnapshotError;
import org.pragmatica.storage.SnapshotManager;
import org.pragmatica.storage.StorageGarbageCollector;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageReadinessGate;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;
import org.pragmatica.storage.WritePolicy;
import org.pragmatica.storage.WriterGate;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.node.storage.ReleaseUnlessTaken.releaseUnlessTaken;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


public final class StorageFactory {
    private static final Logger log = LoggerFactory.getLogger(StorageFactory.class);
    public static final String STREAMS_NAME = "streams";
    /// #849: the `streams` DHT namespace. Its encryption marker lives at
    /// `stream-segments/.encryption-enabled`, same layout as `<name>-blocks/.encryption-enabled`.
    static final String STREAM_SEGMENTS_DHT_PREFIX = "stream-segments";
    /// Hot-ring mirror in the memory tier — small; the live ring already holds recent events,
    /// the memory tier is only the first read-waterfall hop for just-sealed segment blocks.
    private static final long STREAM_MEMORY_BYTES = 16L * 1024 * 1024;
    /// Durable segment-block cap on the local disk tier. Larger than the memory tier: this is the
    /// substrate that lets sealed segments survive a same-node restart. Not pre-allocated — it is a
    /// reservation ceiling enforced per-write by `LocalDiskTier`.
    /// #1604: the derived streams disk-tier cap is this fraction of the usable space on the segments
    /// filesystem at boot, clamped to [[#STREAM_DISK_FLOOR_BYTES], usable - [#STREAM_DISK_HEADROOM_BYTES]]: the
    /// WAL usually shares the disk and must keep room to grow while seals catch up.
    static final double STREAM_DISK_FRACTION = 0.4;
    static final long STREAM_DISK_FLOOR_BYTES = 1024L * 1024 * 1024;
    static final long STREAM_DISK_HEADROOM_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int STREAM_SNAPSHOT_MUTATION_THRESHOLD = 100;
    private static final long STREAM_SNAPSHOT_INTERVAL_MILLIS = 30_000L;
    private static final int STREAM_SNAPSHOT_RETENTION_COUNT = 5;
    /// #253 SHOULD-FIX #1 (2026-09-04 ruling): bounds the marker read precondition and the marker write that
    /// [#openInOwnMode] performs over Core KV (D6, O-1219-ENC-A). Same value as `StorageEncryption.RESOLUTION_TIMEOUT`: a hung round trip must
    /// end, not hang. #1052: it bounds ONE attempt ([#attemptKvMarker]); a timed-out attempt is retried
    /// on [#DHT_MARKER_RETRY_BACKOFF], never fatal. Named `org.pragmatica.lang.io.TimeSpan` in full
    /// because this file already imports the unrelated `org.pragmatica.lang.parse.TimeSpan` under the
    /// simple name.
    private static final org.pragmatica.lang.io.TimeSpan DHT_MARKER_TIMEOUT = timeSpan(30).seconds();

    /// #1052: delay between marker-check attempts that could not complete: 1 s, doubling, capped at
    /// 5 s, jittered. It starts fast because a joining node's ring usually converges within seconds.
    /// #4664: nothing wakes the retry when the marker becomes readable, so the cap is how long a node can
    /// stay not-ready after that. It is 5 s because an attempt is one small read, cheap enough to repeat
    /// that often. Jitter spreads replacements that joined together.
    ///
    /// No give-up bound, deliberately. Giving up could only mean exiting, and exiting is not safer than
    /// waiting: the tier stays gated (#858 C1/#874) and the node stays not-ready, so a node that never
    /// verifies serves nothing DHT-backed and says so on `/health/ready`. Exiting would only take a
    /// node out of a cluster that is already short (#1052's docker repro). The one outcome that
    /// warrants stopping is a definite refusal, and that is a [Cause.Terminal] cause, not a count.
    static final BackoffStrategy DHT_MARKER_RETRY_BACKOFF = BackoffStrategy.exponential()
                                                                                   .initialDelay(timeSpan(1).seconds())
                                                                                   .maxDelay(timeSpan(5).seconds())
                                                                                   .factor(2.0)
                                                                                   .withJitter();

    /// #4664: a waiting check logs its first failed attempt and then every this many at WARN.
    private static final int MARKER_ATTEMPTS_PER_WARN = 12;

    /// #1052: the stop signal for callers that own no node lifecycle (tests, [#verifyKvMarker]'s
    /// two-argument entry point). `AetherNode` passes its `PeriodicTasks` cancellation instead.
    private static final BooleanSupplier NEVER_STOPPED = () -> false;

    /// C-ENC-B-CENSUS Q3: how long a check whose namespace is not yet in a remote backup
    /// ([EncryptionMarkerKv.MarkerReadPending.EncryptionMarkerNotBackedUp]) logs at INFO before it warns and degrades. It
    /// spans one backup flush at its longest deferral (`KvBackupService.Timing.DEFAULT` maxDelay) plus one push at its bound
    /// (`GitBackupRepository.DEFAULT_TIMEOUT`). The bound is a matter of taste, not a derived guarantee: a slower remote only
    /// turns the INFO line into a WARN plus the `STORAGE_DHT_MARKER_UNVERIFIED` degrade; the gate is the same either way.
    private static final org.pragmatica.lang.io.TimeSpan MARKER_NOT_BACKED_UP_INFO_WINDOW = timeSpan(KvBackupService.Timing.DEFAULT.maxDelayMillis() + GitBackupRepository.DEFAULT_TIMEOUT.millis()).millis();

    /// D6: the Core KV marker records that a namespace is encrypted, not under which key id (the DHT marker did).
    static final String KEY_ID_NOT_RECORDED = EncryptionError.EncryptedTierRequiresKeyring.KEY_ID_NOT_RECORDED;
    /// #1473: the node state directory holds the volume sentinels. It must be on the BOOT filesystem and
    /// outlive the guarded volume; the image provisions the default (Dockerfile `mkdir` + `chown`, systemd
    /// `StateDirectory=aether`).
    private static final String STATE_DIR_PROPERTY = "aether.state.dir";
    private static final String STATE_DIR_ENV = "AETHER_STATE_DIR";
    static final String DEFAULT_STATE_DIR = "/var/lib/aether";
    private static final String SENTINEL_DIR = "volume-sentinels";

    private StorageFactory() {}

    public record StorageSetup(String name,
                               StorageInstance instance,
                               SnapshotManager snapshotManager,
                               StorageReadinessGate readinessGate,
                               MetadataStore metadataStore,
                               DemotionManager demotionManager,
                               StorageGarbageCollector garbageCollector,
                               Option<EncryptionMarkerCheck> dhtMarkerCheck,
                               Option<EncryptingStorageTier.ArmedLocalDisk> committedDiskMarker,
                               PromotionManager promotionManager,
                               PrefetchManager prefetchManager,
                               DegradeReporter degrade) {
        /// The setup as it was before the instance carried its own degrade reporter: it carries one that reports nowhere
        /// until the node binds it.
        public StorageSetup(String name,
                            StorageInstance instance,
                            SnapshotManager snapshotManager,
                            StorageReadinessGate readinessGate,
                            MetadataStore metadataStore,
                            DemotionManager demotionManager,
                            StorageGarbageCollector garbageCollector,
                            Option<EncryptionMarkerCheck> dhtMarkerCheck,
                            Option<EncryptingStorageTier.ArmedLocalDisk> committedDiskMarker,
                            PromotionManager promotionManager,
                            PrefetchManager prefetchManager) {
            this(name,
                 instance,
                 snapshotManager,
                 readinessGate,
                 metadataStore,
                 demotionManager,
                 garbageCollector,
                 dhtMarkerCheck,
                 committedDiskMarker,
                 promotionManager,
                 prefetchManager,
                 DegradeReporter.degradeReporter(name));
        }

        /// The setup as it was before cross-node prefetching: no prefetch manager (`PrefetchManager.NOOP`).
        public StorageSetup(String name,
                            StorageInstance instance,
                            SnapshotManager snapshotManager,
                            StorageReadinessGate readinessGate,
                            MetadataStore metadataStore,
                            DemotionManager demotionManager,
                            StorageGarbageCollector garbageCollector,
                            Option<EncryptionMarkerCheck> dhtMarkerCheck,
                            Option<EncryptingStorageTier.ArmedLocalDisk> committedDiskMarker,
                            PromotionManager promotionManager) {
            this(name,
                 instance,
                 snapshotManager,
                 readinessGate,
                 metadataStore,
                 demotionManager,
                 garbageCollector,
                 dhtMarkerCheck,
                 committedDiskMarker,
                 promotionManager,
                 PrefetchManager.NOOP);
        }

        /// Pre-promotion shape: an instance that does not promote carries [PromotionManager#NOOP]. `streams` is
        /// one by design (append-only, with its own segment prefetch); an instance with `promotion = false` is
        /// the other.
        public StorageSetup(String name,
                            StorageInstance instance,
                            SnapshotManager snapshotManager,
                            StorageReadinessGate readinessGate,
                            MetadataStore metadataStore,
                            DemotionManager demotionManager,
                            StorageGarbageCollector garbageCollector,
                            Option<EncryptionMarkerCheck> dhtMarkerCheck,
                            Option<EncryptingStorageTier.ArmedLocalDisk> committedDiskMarker) {
            this(name,
                 instance,
                 snapshotManager,
                 readinessGate,
                 metadataStore,
                 demotionManager,
                 garbageCollector,
                 dhtMarkerCheck,
                 committedDiskMarker,
                 PromotionManager.NOOP,
                 PrefetchManager.NOOP);
        }

        /// #1170: the disk marker [#createAll] committed for this instance, kept so a boot refused
        /// AFTER formation (the KV marker check, [#admitKvMarkers]) can take back what it stamped.
        /// Empty until [#createAll] commits, and for an instance with no encrypted disk tier.
        public StorageSetup(String name,
                            StorageInstance instance,
                            SnapshotManager snapshotManager,
                            StorageReadinessGate readinessGate,
                            MetadataStore metadataStore,
                            DemotionManager demotionManager,
                            StorageGarbageCollector garbageCollector,
                            Option<EncryptionMarkerCheck> dhtMarkerCheck) {
            this(name,
                 instance,
                 snapshotManager,
                 readinessGate,
                 metadataStore,
                 demotionManager,
                 garbageCollector,
                 dhtMarkerCheck,
                 Option.empty());
        }

        /// #858: pre-#858 call sites that build a `StorageSetup` with no DHT tier involved (e.g.
        /// `StorageRoutesTest`'s direct `new StorageSetup(...)`) keep compiling unchanged, delegating
        /// to the canonical constructor with an empty marker check.
        public StorageSetup(String name,
                            StorageInstance instance,
                            SnapshotManager snapshotManager,
                            StorageReadinessGate readinessGate,
                            MetadataStore metadataStore,
                            DemotionManager demotionManager,
                            StorageGarbageCollector garbageCollector) {
            this(name,
                 instance,
                 snapshotManager,
                 readinessGate,
                 metadataStore,
                 demotionManager,
                 garbageCollector,
                 Option.empty());
        }

        public static StorageSetup storageSetup(String name,
                                                StorageInstance instance,
                                                SnapshotManager snapshotManager,
                                                StorageReadinessGate readinessGate,
                                                MetadataStore metadataStore,
                                                DemotionManager demotionManager,
                                                StorageGarbageCollector garbageCollector) {
            return new StorageSetup(name,
                                    instance,
                                    snapshotManager,
                                    readinessGate,
                                    metadataStore,
                                    demotionManager,
                                    garbageCollector);
        }

        public static StorageSetup storageSetup(String name,
                                                StorageInstance instance,
                                                SnapshotManager snapshotManager,
                                                StorageReadinessGate readinessGate,
                                                MetadataStore metadataStore,
                                                DemotionManager demotionManager,
                                                StorageGarbageCollector garbageCollector,
                                                Option<EncryptionMarkerCheck> dhtMarkerCheck) {
            return new StorageSetup(name,
                                    instance,
                                    snapshotManager,
                                    readinessGate,
                                    metadataStore,
                                    demotionManager,
                                    garbageCollector,
                                    dhtMarkerCheck);
        }

        /// An instance that promotes: `assembleSetup` hands in the real manager, or [PromotionManager#NOOP] when
        /// `[storage.<name>] promotion = false`.
        public static StorageSetup storageSetup(String name,
                                                StorageInstance instance,
                                                SnapshotManager snapshotManager,
                                                StorageReadinessGate readinessGate,
                                                MetadataStore metadataStore,
                                                DemotionManager demotionManager,
                                                StorageGarbageCollector garbageCollector,
                                                Option<EncryptionMarkerCheck> dhtMarkerCheck,
                                                PromotionManager promotionManager) {
            return new StorageSetup(name,
                                    instance,
                                    snapshotManager,
                                    readinessGate,
                                    metadataStore,
                                    demotionManager,
                                    garbageCollector,
                                    dhtMarkerCheck,
                                    Option.empty(),
                                    promotionManager);
        }

        /// #1052: whether this instance's DHT tier is still waiting on its post-formation
        /// encryption-marker check, which retries while the DHT cannot answer. `false` for an instance
        /// with no DHT tier, and for a check that has finished either way. A refused check fails
        /// `start()`, so it never leaves a node reporting ready.
        public boolean dhtAdmissionPending() {
            return dhtMarkerCheck.map(check -> !check.readGate()
                                                     .isResolved())
                                 .or(false);
        }

        private Result<Unit> rollbackDiskMarker() {
            return committedDiskMarker.map(EncryptingStorageTier.ArmedLocalDisk::rollbackMarker)
                                      .or(Result.success(unit()));
        }

        private StorageSetup withCommittedDiskMarker(Option<EncryptingStorageTier.ArmedLocalDisk> armedDisk) {
            return new StorageSetup(name,
                                    instance,
                                    snapshotManager,
                                    readinessGate,
                                    metadataStore,
                                    demotionManager,
                                    garbageCollector,
                                    dhtMarkerCheck,
                                    armedDisk,
                                    promotionManager,
                                    prefetchManager,
                                    degrade);
        }
    }

    /// #858: carries what the post-formation step ([#verifyKvMarkers], called from
    /// `AetherNode.start()`) needs to check/write ONE instance's DHT-namespace encryption marker (D6: in Core KV)
    /// without re-deriving it -- the per-instance effective keyring decision `createOne` already made
    /// (`config.encrypted() ? keyring : empty`), the DHT namespace prefix, and the `readGate` that
    /// blocks `DhtStorageTier.get()` for this namespace until [#verifyKvMarker] resolves it. Present
    /// only for instances that actually carry a DHT tier -- see [#maybeEncryptDht].
    ///
    /// C-ENC-B-CENSUS Q3: `lastPendingCause` is the cause of the latest failed attempt, so the `dht-admission` detail
    /// ([#pendingDhtAdmissions]) says WHY the instance waits (for example, not yet in a remote backup) from attempt 1.
    record EncryptionMarkerCheck(String instanceName,
                                 String dhtKeyPrefix,
                                 Option<EncryptionKeyring> effectiveKeyring,
                                 Promise<Unit> readGate,
                                 DegradeReporter degrade,
                                 AtomicReference<Option<Cause>> lastPendingCause) {
        EncryptionMarkerCheck(String instanceName,
                              String dhtKeyPrefix,
                              Option<EncryptionKeyring> effectiveKeyring,
                              Promise<Unit> readGate,
                              DegradeReporter degrade) {
            this(instanceName, dhtKeyPrefix, effectiveKeyring, readGate, degrade, new AtomicReference<>(Option.none()));
        }
    }

    /// #858: the tier list plus the (possibly absent) DHT marker check that goes with it -- threaded
    /// from [#maybeEncryptDht] up through [#buildTierList]/[#handleDiskTierUnavailable]/[#buildTiers]
    /// to [#createOne], which hands `dhtMarkerCheck` to `StorageSetup` unchanged.
    ///
    /// #852: `armedDisk` is the encrypted local-disk tier whose `.encryption-enabled` marker is NOT
    /// yet written — [#createAll] commits every instance's marker only after every instance's guard
    /// has passed, so a boot refused by one instance stamps no sibling's directory. #249: `sharedMarker`
    /// is the same for an encrypted S3 shared tier's `{prefix}.encryption-enabled` object.
    private record TierBuild(List<StorageTier> tiers,
                             Option<EncryptionMarkerCheck> dhtMarkerCheck,
                             Option<EncryptingStorageTier.ArmedLocalDisk> armedDisk,
                             Option<S3SharedTier.PendingMarker> sharedMarker) {
        private TierBuild(List<StorageTier> tiers, Option<EncryptionMarkerCheck> dhtMarkerCheck) {
            this(tiers, dhtMarkerCheck, Option.empty(), Option.empty());
        }

        private TierBuild(List<StorageTier> tiers,
                          Option<EncryptionMarkerCheck> dhtMarkerCheck,
                          Option<EncryptingStorageTier.ArmedLocalDisk> armedDisk) {
            this(tiers, dhtMarkerCheck, armedDisk, Option.empty());
        }

        /// #858: the single (possibly absent) shared tier plus its DHT marker check, before either is folded
        /// into a [TierBuild]'s full tier list by [#withSharedTier]. Kept separate from the enclosing record
        /// because a shared tier is at most one tier, never a list. #249: the tier is the DHT
        /// ([#maybeEncryptDht], marker check present) or an S3 bucket ([S3SharedTier], admitted at
        /// construction, so no post-formation marker check).
        private record SharedBuild(Option<StorageTier> tier,
                                   Option<EncryptionMarkerCheck> markerCheck,
                                   Option<S3SharedTier.PendingMarker> pendingMarker) {
            private SharedBuild(Option<StorageTier> tier, Option<EncryptionMarkerCheck> markerCheck) {
                this(tier, markerCheck, Option.empty());
            }
        }
    }

    /// #250: fan out demotion across every storage setup so the periodic maintenance tick
    /// (`StorageMaintenanceDriver`) sees ONE `DemotionManager` regardless of how many storage instances the node
    /// runs. Each child is independently self-limiting on its own tier watermarks, so summing `demote()` results
    /// is safe and requires no coordination.
    ///
    /// Every setup's manager is TICKED here, but only `streams` is leader-pinned (`DelegatedStorageAdapter`
    /// activates the composite on leader election). `artifacts` and `content` demote PER NODE, activated by
    /// [#activateNodeMaintenance] when the node reports ready: their memory and disk tiers are private to the node,
    /// and promotion fills them on every node, so a follower whose memory tier is never demoted fills it and then
    /// refuses every further promotion write. Demotion out of a durable tier is already refused when it would lose
    /// the last durable copy (#1602), so running it on every node loses nothing. `streams` is left as it was.
    public static DemotionManager compositeDemotionManager(Map<String, StorageSetup> setups) {
        var managers = setups.values().stream().map(StorageSetup::demotionManager).toList();
        var leaderPinned = setups.entrySet()
                                 .stream()
                                 .filter(entry -> STREAMS_NAME.equals(entry.getKey()))
                                 .map(entry -> entry.getValue()
                                                    .demotionManager())
                                 .toList();

        return new DemotionManager() {
            @Override
            public int demote() {
                return managers.stream()
                               .mapToInt(DemotionManager::demote)
                               .sum();
            }

            @Override
            public DemotionStats stats() {
                return managers.stream()
                               .map(DemotionManager::stats)
                               .reduce(StorageFactory::mergeDemotionStats)
                               .orElseGet(() -> new DemotionStats(0, 0, 0));
            }

            @Override
            public Result<Unit> activate() {
                return Result.allOf(leaderPinned.stream().map(DemotionManager::activate).toList()).map(_ -> unit());
            }

            @Override
            public Result<Unit> deactivate() {
                return Result.allOf(leaderPinned.stream().map(DemotionManager::deactivate).toList()).map(_ -> unit());
            }

            @Override
            public boolean isActive() {
                return leaderPinned.stream()
                                   .allMatch(DemotionManager::isActive);
            }
        };
    }

    /// Fan out promotion across every storage setup so the periodic maintenance tick sees ONE `PromotionManager`.
    /// `streams` carries the inert manager, so it contributes nothing. Activation reaches every child, but the node
    /// activates promotion through [#activateNodeMaintenance] (per node, when ready), not through this composite.
    /// `isActive()` is true when at least one child promotes: an instance with `promotion = false` is inert for good.
    public static PromotionManager compositePromotionManager(Map<String, StorageSetup> setups) {
        var managers = setups.values().stream().map(StorageSetup::promotionManager).toList();

        return new PromotionManager() {
            @Override
            public int promote() {
                return managers.stream()
                               .mapToInt(PromotionManager::promote)
                               .sum();
            }

            @Override
            public PromotionStats stats() {
                return managers.stream()
                               .map(PromotionManager::stats)
                               .reduce(StorageFactory::mergePromotionStats)
                               .orElseGet(PromotionStats::promotionStats);
            }

            @Override
            public Result<Unit> activate() {
                return Result.allOf(managers.stream().map(PromotionManager::activate).toList()).map(_ -> unit());
            }

            @Override
            public Result<Unit> deactivate() {
                return Result.allOf(managers.stream().map(PromotionManager::deactivate).toList()).map(_ -> unit());
            }

            @Override
            public boolean isActive() {
                return managers.stream()
                               .anyMatch(PromotionManager::isActive);
            }
        };
    }

    private static PromotionManager.PromotionStats mergePromotionStats(PromotionManager.PromotionStats a,
                                                                       PromotionManager.PromotionStats b) {
        return new PromotionManager.PromotionStats(a.blocksPromoted() + b.blocksPromoted(),
                                                   a.bytesMoved() + b.bytesMoved(),
                                                   a.failed() + b.failed(),
                                                   a.cycles() + b.cycles(),
                                                   Math.max(a.lastRunMs(), b.lastRunMs()));
    }

    /// Per-node maintenance: demotion, promotion and garbage collection of every instance whose tiers are private to this node
    /// (`artifacts`, `content`), started when the node reports ready. Not leader-pinned (see
    /// [#compositeDemotionManager]). `streams` is excluded: its demotion stays leader-pinned and it never promotes.
    ///
    /// Ready, not construction: promotion reads the shared DHT tier, whose reads wait on the instance's marker
    /// check (#874), and the node reports ready only after every DHT-backed instance is admitted (#1052).
    /// Idempotent, so a node that reports ready again re-activates nothing new.
    public static Result<Unit> activateNodeMaintenance(Map<String, StorageSetup> setups) {
        return Result.allOf(nodeMaintenanceSetups(setups).stream().map(StorageFactory::activateMaintenanceOf).toList()).map(_ -> unit());
    }

    /// A0b: one instance's three managers are all attempted (a failed demotion does not leave GC off), and the outcome is
    /// reported for the instance: ONE operator warning when any failed, its recovery when a later signal activates them.
    private static Result<Unit> activateMaintenanceOf(StorageSetup setup) {
        var outcome = Result.allOf(List.of(setup.demotionManager().activate(),
                                           setup.promotionManager().activate(),
                                           setup.garbageCollector().activate())).map(_ -> unit());

        outcome.onFailure(cause -> setup.degrade()
                                        .degraded(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                                                  "Maintenance of storage instance '{}' could not be started: {}; its tiers are not kept within their watermarks and its garbage is not reclaimed until it is",
                                                  setup.name(),
                                                  cause))
               .onSuccess(_ -> setup.degrade()
                                    .recovered(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                                               "Maintenance of storage instance '{}' started",
                                               setup.name()));

        return outcome;
    }

    /// Mirror of [#activateNodeMaintenance], run when the node stops.
    public static Result<Unit> deactivateNodeMaintenance(Map<String, StorageSetup> setups) {
        return Result.allOf(nodeMaintenanceSetups(setups).stream()
                                                 .flatMap(setup -> Stream.of(setup.demotionManager().deactivate(),
                                                                             setup.promotionManager().deactivate(),
                                                                             setup.garbageCollector().deactivate()))
                                                 .toList()).map(_ -> unit());
    }

    private static List<StorageSetup> nodeMaintenanceSetups(Map<String, StorageSetup> setups) {
        return setups.entrySet()
                     .stream()
                     .filter(entry -> !STREAMS_NAME.equals(entry.getKey()))
                     .map(Map.Entry::getValue)
                     .toList();
    }

    private static DemotionManager.DemotionStats mergeDemotionStats(DemotionManager.DemotionStats a,
                                                                    DemotionManager.DemotionStats b) {
        return new DemotionManager.DemotionStats(a.blocksDemoted() + b.blocksDemoted(),
                                                 a.bytesMoved() + b.bytesMoved(),
                                                 Math.max(a.lastRunMs(), b.lastRunMs()));
    }

    /// #250: same fan-out as [#compositeDemotionManager], for garbage collection.
    /// Nothing is leader-pinned. Local refcount GC deletes only from node-private tiers
    /// ([StorageInstance#deleteFromPrivateTiers]) and a node's refcounts describe its own holdings, so every node
    /// reclaims its own disk and running it everywhere is correct (#1604 for `streams`, the same here for `artifacts`
    /// and `content`). A collector is activated per node: `streams` at build ([#assembleStreamSetup]), the others by
    /// [#activateNodeMaintenance] when the node reports ready. Leader activation through this composite is therefore
    /// a no-op, and `isActive()` is true once any child collects.
    public static StorageGarbageCollector compositeGarbageCollector(Map<String, StorageSetup> setups) {
        var collectors = setups.values().stream().map(StorageSetup::garbageCollector).toList();

        return new StorageGarbageCollector() {
            @Override
            public int collectGarbage() {
                return collectors.stream()
                                 .mapToInt(StorageGarbageCollector::collectGarbage)
                                 .sum();
            }

            @Override
            public GCStats stats() {
                return collectors.stream()
                                 .map(StorageGarbageCollector::stats)
                                 .reduce(StorageFactory::mergeGcStats)
                                 .orElseGet(() -> new GCStats(0, 0));
            }

            @Override
            public Result<Unit> activate() {
                return Result.success(unit());
            }

            @Override
            public Result<Unit> deactivate() {
                return Result.success(unit());
            }

            @Override
            public boolean isActive() {
                return collectors.stream()
                                 .anyMatch(StorageGarbageCollector::isActive);
            }
        };
    }

    private static StorageGarbageCollector.GCStats mergeGcStats(StorageGarbageCollector.GCStats a,
                                                                StorageGarbageCollector.GCStats b) {
        return new StorageGarbageCollector.GCStats(a.blocksCollected() + b.blocksCollected(),
                                                   Math.max(a.lastRunMs(), b.lastRunMs()));
    }

    /// #253 BLOCKING #1 (2026-09-04 ruling): a configured instance that fails to create is a boot
    /// failure -- the old log-and-drop here (paired with `AetherNode`'s "artifacts" substitution
    /// fallback) let a `wrapLocalDisk` refusal boot the node anyway on a hardcoded, unencrypted
    /// memory+DHT instance. Every entry -- explicit `[storage.X]` config AND the synthesized
    /// default `artifacts` instance below -- goes through the SAME `Result`-returning path and is
    /// combined with [Result#firstFailureOf], mirroring the single-failure-aborts pattern this
    /// class already uses for `streamStorageResult`-shaped callers: the first failure aborts
    /// `createAll` outright, naming the instance (via `createOne`'s wrapping) and the underlying
    /// cause, rather than silently dropping that one instance and continuing.
    static Result<Map<String, StorageSetup>> createAll(Map<String, StorageConfig> configs,
                                                       String nodeId,
                                                       Option<DHTClient> dhtClient,
                                                       Option<EncryptionKeyring> keyring) {
        return createAll(configs, nodeId, dhtClient, keyring, StorageConfig.storageConfig());
    }

    /// #1276: [#createAll(Map, String, Option, Option)] with the `defaults` that the synthesized `artifacts`
    /// and `content` instances derive from supplied by the caller, instead of [StorageConfig#storageConfig()]
    /// with its machine-global `/data/aether/...` paths. Tests pass defaults rooted in a per-test directory, so
    /// no test reads or writes another run's storage (an encryption marker left there by one run made every
    /// later keyring-less run refuse to boot). Production callers never use it.
    static Result<Map<String, StorageSetup>> createAll(Map<String, StorageConfig> configs,
                                                       String nodeId,
                                                       Option<DHTClient> dhtClient,
                                                       Option<EncryptionKeyring> keyring,
                                                       StorageConfig defaults) {
        var results = new ArrayList<Result<PendingSetup>>();

        return releaseUnlessTaken(() -> admit(pendingSetups(results,
                                                            configs,
                                                            nodeId,
                                                            dhtClient,
                                                            keyring,
                                                            defaults,
                                                            List.of(),
                                                            0,
                                                            Runtime.getRuntime().maxMemory(),
                                                            true)),
                                  () -> releaseBuilt(results));
    }

    /// #852 round 2: the boot decision `AetherNode` actually makes -- the config-map instances AND
    /// `streams`. `streams` used to be a SECOND call after this one ([#defaultStreamStorage]'s
    /// four-argument overload), outside the two-phase commit, so its guard refusing a boot orphaned
    /// every marker this method had just written: the node never started, and backing those
    /// instances out to `encrypted = false` then tripped their own reverse guard on a stamp no
    /// ciphertext justified -- #852's symptom, one call later. Arming `streams` alongside the rest
    /// puts every marker under ONE admission, so a refusal on any arm stamps no directory at all.
    ///
    /// `streams` carries no [StorageConfig] of its own (`[storage.encryption] streams_encrypted` is
    /// a dedicated top-level flag), which is why it arrives as a [StreamSetupRequest] rather than as
    /// another entry in `configs`; the returned map still keys it under `streams` like any other
    /// instance.
    ///
    /// O-1219-ENC-B.am1/am2: `backupWithRemote` is [#backupWithRemote] of the node's `[backup]`. An encrypted instance with
    /// a DHT tier, and `streams` when encrypted over a DHT client, is refused with
    /// [EncryptionError.EncryptedDhtRequiresBackup] when it is false: that namespace's marker lives only in Core KV, and
    /// only a remote backup keeps it outside the cluster's own failure domain.
    public static Result<Map<String, StorageSetup>> createAll(Map<String, StorageConfig> configs,
                                                              String nodeId,
                                                              Option<DHTClient> dhtClient,
                                                              Option<EncryptionKeyring> keyring,
                                                              StreamSetupRequest streams,
                                                              boolean backupWithRemote) {
        return createAll(configs,
                         nodeId,
                         dhtClient,
                         keyring,
                         streams,
                         StorageConfig.storageConfig(),
                         () -> Runtime.getRuntime().maxMemory(),
                         backupWithRemote);
    }

    /// C-ENC-B-CENSUS Q6: the boot decision above for tests that do not exercise the backup requirement --
    /// `backupWithRemote` defaults to true, so only the refusal tests state it. Production never calls it: the boot-level
    /// enforcer `AetherNodeEncryptedDhtBackupRefusalBootTest` fails if `StorageAssembly` drops the decision.
    static Result<Map<String, StorageSetup>> createAll(Map<String, StorageConfig> configs,
                                                       String nodeId,
                                                       Option<DHTClient> dhtClient,
                                                       Option<EncryptionKeyring> keyring,
                                                       StreamSetupRequest streams) {
        return createAll(configs, nodeId, dhtClient, keyring, streams, true);
    }

    /// O-1219-ENC-B.am1/am2: `[backup]` enabled with a path ([BackupAgreement#enabled]) AND a non-blank `remote`. A
    /// local-only backup shares the node's failure domain and only the leader holds it, so it is not a kept backup.
    public static boolean backupWithRemote(Option<BackupConfig> backup) {
        return BackupAgreement.enabled(backup)
                              .map(BackupConfig::remote)
                              .filter(Is::notBlank)
                              .isPresent();
    }

    /// A0b: the body of the boot decision above, with the `defaults` the synthesized instances derive from and the maximum heap
    /// the memory tiers are budgeted against supplied by the caller. The production overload passes the machine-global defaults and
    /// this JVM's `maxMemory()`; a test passes defaults rooted in its own directory and a stated heap, and so drives the same
    /// stream-ring reservation and clamp arithmetic that production runs, without forking a JVM.
    static Result<Map<String, StorageSetup>> createAll(Map<String, StorageConfig> configs,
                                                       String nodeId,
                                                       Option<DHTClient> dhtClient,
                                                       Option<EncryptionKeyring> keyring,
                                                       StreamSetupRequest streams,
                                                       StorageConfig defaults,
                                                       LongSupplier maxHeapBytes) {
        return createAll(configs, nodeId, dhtClient, keyring, streams, defaults, maxHeapBytes, true);
    }

    /// O-1219-ENC-B.am1/am2 (C-ENC-B-CENSUS Q5): the body of the boot decision, with `backupWithRemote` stated. The
    /// production overload passes [#backupWithRemote] of the node's `[backup]`; the refusal tests pass it explicitly.
    static Result<Map<String, StorageSetup>> createAll(Map<String, StorageConfig> configs,
                                                       String nodeId,
                                                       Option<DHTClient> dhtClient,
                                                       Option<EncryptionKeyring> keyring,
                                                       StreamSetupRequest streams,
                                                       StorageConfig defaults,
                                                       LongSupplier maxHeapBytes,
                                                       boolean backupWithRemote) {
        var results = new ArrayList<Result<PendingSetup>>();

        return releaseUnlessTaken(() -> admit(withStreams(pendingSetups(results,
                                                                        withoutStreamsSection(configs),
                                                                        nodeId,
                                                                        dhtClient,
                                                                        keyring,
                                                                        defaults,
                                                                        StoragePathsOverlap.streamsClaims(streams),
                                                                        STREAM_MEMORY_BYTES,
                                                                        maxHeapBytes.getAsLong(),
                                                                        backupWithRemote),
                                                          streams,
                                                          backupWithRemote)),
                                  () -> releaseBuilt(results));
    }

    /// `streams` is built by its own arm from the [StreamSetupRequest]. A `[storage.streams]` section only carries
    /// `wal_path` (read by `AetherNode`), so it is not a second instance: building it as one produced two setups
    /// named `streams`, and collecting them threw `IllegalStateException: Duplicate key streams`, so any node
    /// configured with the documented `wal_path` key failed to boot with a raw exception.
    private static Map<String, StorageConfig> withoutStreamsSection(Map<String, StorageConfig> configs) {
        return configs.entrySet()
                      .stream()
                      .filter(entry -> !STREAMS_NAME.equals(entry.getKey()))
                      .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /// The [UnderivedStoragePaths] refusal of [#createAll], over the same sections, for a caller that uses a storage path before
    /// [#createAll] runs.
    static Result<Unit> requireDerivedPaths(Map<String, StorageConfig> configs) {
        return UnderivedStoragePaths.find(withoutStreamsSection(configs)).fold(Result::unitResult, Cause::result);
    }

    private static List<Result<PendingSetup>> withStreams(List<Result<PendingSetup>> results,
                                                          StreamSetupRequest streams,
                                                          boolean backupWithRemote) {
        results.add(armStreamStorage(streams, backupWithRemote));

        return results;
    }

    /// Adds every instance to `results` as it is built and returns it: a throw part-way leaves the caller the ones to release.
    private static List<Result<PendingSetup>> pendingSetups(List<Result<PendingSetup>> results,
                                                            Map<String, StorageConfig> configs,
                                                            String nodeId,
                                                            Option<DHTClient> dhtClient,
                                                            Option<EncryptionKeyring> keyring,
                                                            StorageConfig defaults,
                                                            List<StoragePathsOverlap.Claim> reserved,
                                                            long reservedMemoryBytes,
                                                            long heapBytes,
                                                            boolean backupWithRemote) {
        var underived = UnderivedStoragePaths.find(configs);
        // #249: `configs` is the derived map ([#derivedStorage]); a shared-only instance still in it was never
        // derived, and building it would place it on its blank paths.
        if (underived.isPresent()) {
            results.add(underived.unwrap().result());

            return results;
        }

        var effective = effectiveConfigs(configs, defaults, keyring.isPresent());
        var overlap = StoragePathsOverlap.find(effective, reserved);
        // #856: refused BEFORE any instance is built, so a refused boot opens no tier and stamps nothing.
        if (overlap.isPresent()) {
            results.add(overlap.unwrap().result());

            return results;
        }

        var clamps = memoryClamps(effective, reservedMemoryBytes, heapBytes);

        configs.forEach((name, config) -> results.add(createOne(name,
                                                                config,
                                                                nodeId,
                                                                dhtClient,
                                                                keyring,
                                                                clamps,
                                                                backupWithRemote)));
        // Every node carries an `artifacts` storage instance — operators expect it without
        // having to opt-in via `[storage.artifacts]` in aether.toml. If explicit config wasn't
        // provided, synthesize one using `StorageConfig.storageConfig()` defaults; explicit
        // config still wins via the loop above. `createOne` reuses the same code path
        // (`handleDiskTierUnavailable` falls back to memory+DHT when the default disk path
        // isn't mountable, e.g. inside the aether-node container). #253 ruling (2026-09-04): an
        // operator who turns on `[storage.encryption]` must not have this auto-created instance
        // silently stay plaintext merely because it has no explicit `[storage.artifacts]`
        // section -- the synthesized config's `encrypted` flag now tracks keyring presence, same
        // outcome as an explicit `encrypted = true` section -- and if IT fails to create, that is
        // a boot failure exactly like an explicit instance's, not a silently-dropped default.
        if (!configs.containsKey(ARTIFACTS_NAME)) {
            results.add(createOne(ARTIFACTS_NAME,
                                  defaultArtifactsConfig(defaults, keyring.isPresent()),
                                  nodeId,
                                  dhtClient,
                                  keyring,
                                  clamps,
                                  backupWithRemote));
        }
        // #783 ruling (2026-09-04): `content` -- the shared per-node StorageInstance ContentStore
        // resources provision through (registered as an SPI extension in AetherNode) -- used to be
        // built by a separate, keyring-less `defaultContentStorage` entirely outside this map: no
        // MetadataStore, no DemotionManager/StorageGarbageCollector, so `StorageMaintenanceDriver`
        // (fanned out over `storageSetups`, see #250/#803) never ticked it, and it could never be
        // encrypted regardless of `[storage.encryption]`. Synthesizing it here, exactly like the
        // `artifacts` branch above, routes it through the SAME config-aware, keyring-aware
        // `createOne` path: real demotion/GC, and `encrypted = keyring.isPresent()` unless an
        // explicit `[storage.content]` section overrides it.
        if (!configs.containsKey(CONTENT_NAME)) {
            results.add(createOne(CONTENT_NAME,
                                  defaultContentConfig(configs, defaults, keyring.isPresent()),
                                  nodeId,
                                  dhtClient,
                                  keyring,
                                  clamps,
                                  backupWithRemote));
        }

        return results;
    }

    /// #249: the node's storage map with every shared-only instance's paths derived, over the production defaults
    /// ([StorageConfig#storageConfig()]). The ONE derivation site: `Main` applies it once and hands the node the
    /// result, which [#createAll] builds from and the node's stream directories read. `encrypted` is keyring presence.
    public static Map<String, StorageConfig> derivedStorage(Map<String, StorageConfig> configs, boolean encrypted) {
        return withDerivedPaths(configs, StorageConfig.storageConfig(), encrypted);
    }

    /// #249: an instance that gives no paths of its own ([StorageConfig#derivesPaths]) is placed by derivation. A
    /// shared-only `artifacts` or `content` is placed as if `[storage.<name>]` were absent, exactly as its synthesized
    /// default (paths and keyring-tracking `encrypted`); any other name gets its own directories ([#ownDirectories]),
    /// whether it is shared-only or a section without `disk_path`/`snapshot_path` (N3). Each keeps its shared tier. `defaults` is a parameter so tests root
    /// it in their own directory, as [#createAll]'s does (#1276).
    static Map<String, StorageConfig> withDerivedPaths(Map<String, StorageConfig> configs,
                                                       StorageConfig defaults,
                                                       boolean encrypted) {
        var placed = new LinkedHashMap<String, StorageConfig>();

        configs.forEach((name, config) -> placed.put(name, derivedPaths(name, config, configs, defaults, encrypted)));

        return placed;
    }

    private static StorageConfig derivedPaths(String name,
                                              StorageConfig config,
                                              Map<String, StorageConfig> configs,
                                              StorageConfig defaults,
                                              boolean encrypted) {
        if (!config.derivesPaths()) {
            return config;
        }

        return switch (name) {
            case ARTIFACTS_NAME -> defaultArtifactsConfig(defaults, encrypted).withShared(config.shared());
            case CONTENT_NAME -> defaultContentConfig(resolvedArtifacts(configs, defaults, encrypted),
                                                      defaults,
                                                      encrypted).withShared(config.shared());
            default -> ownDirectories(name, config, resolvedArtifacts(configs, defaults, encrypted), defaults);
        };
    }

    /// #249 N3: an instance of another name that gives no paths gets its own directories, placed exactly as the
    /// synthesized `content` is ([#siblingDataDir]): `<name>/blocks` and `<name>/snapshots` beside wherever `artifacts`
    /// resolves, so it follows a moved `artifacts`. Not under `artifacts`' directory, whose disk tier walks its whole
    /// base ([StoragePathsOverlap]). Every other setting of the configuration is kept.
    private static StorageConfig ownDirectories(String name,
                                                StorageConfig config,
                                                Map<String, StorageConfig> artifacts,
                                                StorageConfig defaults) {
        var dataDir = siblingDataDir(artifacts, defaults, name);

        return config.withPaths(dataDir.resolve("blocks").toString(),
                                dataDir.resolve("snapshots").toString());
    }

    /// The data directory of a derived instance `name`: a sibling of the `artifacts` disk path -- the configured one
    /// in `configs` when present, else the default -- shared by the synthesized `content` and by every path-less
    /// instance of another name (#783, #249 N3).
    private static Path siblingDataDir(Map<String, StorageConfig> configs, StorageConfig defaults, String name) {
        return Path.of(option(configs.get(ARTIFACTS_NAME)).or(defaults).diskPath()).resolveSibling(name);
    }

    private static Map<String, StorageConfig> resolvedArtifacts(Map<String, StorageConfig> configs,
                                                                StorageConfig defaults,
                                                                boolean encrypted) {
        return option(configs.get(ARTIFACTS_NAME)).map(artifacts -> Map.of(ARTIFACTS_NAME,
                                                                           derivedPaths(ARTIFACTS_NAME,
                                                                                        artifacts,
                                                                                        configs,
                                                                                        defaults,
                                                                                        encrypted)))
                     .or(Map.of());
    }

    /// Every instance `pendingSetups` will build, with the configuration it will build it from: the explicit
    /// sections plus the synthesized `artifacts` and `content` defaults when absent.
    private static Map<String, StorageConfig> effectiveConfigs(Map<String, StorageConfig> configs,
                                                               StorageConfig defaults,
                                                               boolean encrypted) {
        var effective = new java.util.LinkedHashMap<>(configs);

        effective.putIfAbsent(ARTIFACTS_NAME, defaultArtifactsConfig(defaults, encrypted));
        effective.putIfAbsent(CONTENT_NAME, defaultContentConfig(configs, defaults, encrypted));

        return effective;
    }

    /// #856 — two storage instances whose directories coincide, or where one lies inside the other, would
    /// each count the other's bytes against their own `disk_max_bytes` (`LocalDiskTier` walks its whole
    /// base path) and would share metadata snapshots. Every instance that omits `disk_path` or
    /// `snapshot_path` resolves the same `/data/aether/...` default, so an explicit `[storage.vault]`
    /// without paths beside the synthesized `artifacts` did exactly this. The boot is refused, naming both
    /// instances and the paths; the recovery is to give each instance its own `disk_path` and
    /// `snapshot_path`. Paths of ONE instance may nest (its snapshots under its own disk directory).
    public record StoragePathsOverlap(String first, String firstPath, String second, String secondPath) implements Cause {
        record Claim(String instance, String kind, Path path) {}

        static Option<StoragePathsOverlap> find(Map<String, StorageConfig> configs) {
            return find(configs, List.of());
        }

        /// `reserved`: directories already owned by an instance built outside `configs` — the `streams` arm's segment,
        /// snapshot and WAL directories (CodeRabbit on #1725: an instance whose `disk_path` is the streams segment
        /// directory used to pass, and both tiers then opened one directory).
        static Option<StoragePathsOverlap> find(Map<String, StorageConfig> configs, List<Claim> reserved) {
            var claims = java.util.stream.Stream.concat(configs.entrySet()
                                                               .stream()
                                                               .flatMap(entry -> java.util.stream.Stream.of(claim(entry.getKey(),
                                                                                                                  "disk_path",
                                                                                                                  entry.getValue()
                                                                                                                       .diskPath()),
                                                                                                            claim(entry.getKey(),
                                                                                                                  "snapshot_path",
                                                                                                                  entry.getValue()
                                                                                                                       .snapshotPath()))),
                                                        reserved.stream()
                                                                .map(claim -> new Claim(claim.instance(),
                                                                                        claim.kind(),
                                                                                        canonical(claim.path()))))
                                                .sorted(java.util.Comparator.comparing(Claim::instance)
                                                                            .thenComparing(Claim::kind))
                                                .toList();

            return Option.from(claims.stream()
                                     .flatMap(a -> claims.stream()
                                                         .filter(b -> a.instance()
                                                                       .compareTo(b.instance()) < 0)
                                                         .filter(b -> overlaps(a.path(),
                                                                               b.path()))
                                                         .map(b -> new StoragePathsOverlap(a.instance(),
                                                                                           a.kind() + " " + a.path(),
                                                                                           b.instance(),
                                                                                           b.kind() + " " + b.path())))
                                     .findFirst());
        }

        /// Streams held in memory only touch no path, so they claim none.
        static List<Claim> streamsClaims(StreamSetupRequest streams) {
            return switch (streams.disk()) {
                case StreamDisk.OnDisk disk -> diskClaims(disk);
                case StreamDisk.MemoryOnly _ -> List.of();
            };
        }

        private static List<Claim> diskClaims(StreamDisk.OnDisk disk) {
            var claims = new ArrayList<Claim>();

            claims.add(new Claim(STREAMS_NAME, "segments", disk.segmentsDir()));
            claims.add(new Claim(STREAMS_NAME, "snapshots", disk.snapshotsDir()));
            disk.logRoot().onPresent(root -> claims.add(new Claim(STREAMS_NAME, "wal", root)));

            return List.copyOf(claims);
        }

        private static Claim claim(String instance, String kind, String path) {
            return new Claim(instance, kind, canonical(Path.of(path)));
        }

        /// CodeRabbit on #1725: the tiers follow symlinked directories, so two symlink aliases of one directory are one
        /// directory. The longest EXISTING prefix is resolved to its real path and the missing tail re-appended; a path
        /// that does not exist at all is only normalised.
        static Path canonical(Path path) {
            var absolute = path.toAbsolutePath().normalize();
            var existing = absolute;

            while (existing != null && !Files.exists(existing)) {
                existing = existing.getParent();
            }

            if (existing == null) {
                return absolute;
            }

            var anchor = existing;
            var real = Result.lift(Causes::fromThrowable, () -> anchor.toRealPath()).or(anchor);

            return real.resolve(anchor.relativize(absolute));
        }

        private static boolean overlaps(Path a, Path b) {
            return a.startsWith(b) || b.startsWith(a);
        }

        @Override
        public String message() {
            return "storage instances '" + first
                 + "' (" + firstPath
                 + ") and '" + second
                 + "' (" + secondPath
                 + ") share a directory -- refusing to boot: each would count the other's bytes against its own "
                 + "disk_max_bytes and they would share metadata snapshots. Give every [storage.<name>] section its "
                 + "own disk_path and snapshot_path (a path a section leaves out resolves to the shared "
                 + "/data/aether/... default, unless the section sets neither and names an instance other than "
                 + "artifacts or content)";
        }
    }

    /// #249: a shared-only configuration ([StorageConfig#derivesPaths]) reached [#createAll] without passing through
    /// [#derivedStorage]. Building it would place the instance on its blank paths, under the process's working
    /// directory, so the boot is refused, naming the instance.
    public record UnderivedStoragePaths(String instance) implements Cause {
        static Option<UnderivedStoragePaths> find(Map<String, StorageConfig> configs) {
            return Option.from(configs.entrySet()
                                      .stream()
                                      .filter(entry -> entry.getValue()
                                                            .derivesPaths())
                                      .map(Map.Entry::getKey)
                                      .sorted()
                                      .map(UnderivedStoragePaths::new)
                                      .findFirst());
        }

        @Override
        public String message() {
            return "storage instance '" + instance
                 + "' is configured only through its shared section but its paths were never derived -- refusing to "
                 + "boot rather than place it on blank paths. Derive the storage map with StorageFactory.derivedStorage "
                 + "before building the node";
        }
    }

    /// #852: two phases. Every arm above was built with its disk marker still pending (a pure guard
    /// pass that can refuse); only once the whole set is admitted are the markers written, so a boot
    /// refused by any arm leaves no sibling's directory stamped — the stamp that sibling's own
    /// reverse guard would otherwise refuse on after a back-out.
    private static Result<Map<String, StorageSetup>> admit(List<Result<PendingSetup>> results) {
        return Result.firstFailureOf(results)
                     .flatMap(StorageFactory::commitMarkers)
                     .map(setups -> setups.stream()
                                          .collect(Collectors.toMap(StorageSetup::name,
                                                                    Function.identity())));
    }

    /// A0b: an instance that is refused after its tiers were built (an unrestorable snapshot, a guard) never reaches the built list
    /// [#releaseBuilt] walks, so its own tiers give back what they took, the mount claim included.
    private static void releaseTiers(List<StorageTier> tiers) {
        tiers.forEach(StorageTier::release);
    }

    /// A0b: a boot refused for one instance, or thrown out of, gives back the mount claims the instances built before it already took, so a
    /// refused boot leaves no claim held by a process that is still alive (an in-process restart, a test).
    private static void releaseBuilt(List<Result<PendingSetup>> results) {
        results.forEach(built -> built.onSuccess(pending -> pending.setup()
                                                                   .instance()
                                                                   .shutdown()));
    }

    /// The side-effect phase of [#createAll]. A marker write that itself fails still fails the boot;
    /// markers committed before it in the same pass stay. No guard refusal reaches that state -- every
    /// guard has already passed by the time this runs -- so it takes an I/O failure on a marker file or
    /// a crash part-way through the pass. Re-running the same config completes the set: the stamped
    /// instances' guards short-circuit on marker-present and the unstamped ones re-arm over their still
    /// empty directories.
    private static Result<List<StorageSetup>> commitMarkers(List<PendingSetup> pending) {
        return Result.allOf(pending.stream().map(PendingSetup::commitMarkers).toList()).map(_ -> pending.stream()
                                                                                                        .map(PendingSetup::committed)
                                                                                                        .toList());
    }

    /// #852: a fully assembled [StorageSetup] plus the marker writes [#createAll] has not yet performed for it:
    /// the local disk's, and (#249) the S3 shared tier's. #2268: [#committed] hands the setup the disk marker it
    /// committed, so a boot the post-formation DHT check refuses can roll that marker back.
    private record PendingSetup(StorageSetup setup,
                                Option<EncryptingStorageTier.ArmedLocalDisk> armedDisk,
                                Option<S3SharedTier.PendingMarker> sharedMarker) {
        private PendingSetup(StorageSetup setup, Option<EncryptingStorageTier.ArmedLocalDisk> armedDisk) {
            this(setup, armedDisk, Option.empty());
        }

        private StorageSetup committed() {
            return setup.withCommittedDiskMarker(armedDisk);
        }

        private Result<Unit> commitMarkers() {
            return armedDisk.map(EncryptingStorageTier.ArmedLocalDisk::commitMarker)
                            .or(Result.success(unit()))
                            .flatMap(_ -> sharedMarker.map(S3SharedTier.PendingMarker::commit)
                                                      .or(Result.success(unit())))
                            .mapError(cause -> Causes.cause("Failed to create storage '" + setup.name()
                                                           + "': " + cause.message(),
                                                            Option.some(cause)));
        }
    }

    /// #253: the synthesis `defaults` (in production `StorageConfig.storageConfig()`, #1276) with
    /// `encrypted` overridden to track node-wide keyring presence, for the synthesized default
    /// `artifacts` instance in [#createAll] -- see the ruling note there.
    private static StorageConfig defaultArtifactsConfig(StorageConfig defaults, boolean encrypted) {
        return StorageConfig.storageConfig(defaults.memoryMaxBytes(),
                                           defaults.diskMaxBytes(),
                                           defaults.diskPath(),
                                           defaults.snapshotPath(),
                                           defaults.snapshotMutationThreshold(),
                                           defaults.snapshotMaxInterval(),
                                           defaults.snapshotRetentionCount(),
                                           defaults.walPath(),
                                           encrypted,
                                           defaults.promotion(),
                                           defaults.prefetch(),
                                           defaults.prefetchMaxInFlight(),
                                           defaults.maxBlockBytes());
    }

    private static final String ARTIFACTS_NAME = "artifacts";
    private static final String CONTENT_NAME = "content";

    /// #783: the synthesis `defaults` (in production `StorageConfig.storageConfig()`, #1276) with
    /// `encrypted` tracking node-wide keyring presence (mirroring [#defaultArtifactsConfig]), but
    /// `diskPath`/`snapshotPath` are NOT the bare defaults -- `assembleSetup` reads
    /// `config.snapshotPath()` directly with no per-instance subdirectory of its own, so reusing the
    /// artifacts default verbatim would collide both instances' snapshot files (and disk blocks) in
    /// the same directory. Instead this derives a
    /// `content` data dir as a SIBLING of wherever `artifacts` actually resolves -- the explicit
    /// `[storage.artifacts]` config when the operator set one, else the hardcoded default -- then splits
    /// it into `content/blocks` (disk) and `content/snapshots` (metadata) so neither collides with
    /// artifacts' own paths or with each other.
    ///
    /// This borrows the "sibling of the artifacts disk path, then subdivided" SHAPE from
    /// `AetherNode.streamDataDir`, but it is deliberately NOT the same convention, and the difference
    /// matters: `streamDataDir` appends `.resolve(config.self().id())`, a node-id segment this does
    /// not have. That segment is what keeps two nodes sharing one host mount from writing the same
    /// directory. Without it, co-located nodes share `<artifacts>/../content/{blocks,snapshots}`:
    /// blocks are content-addressed so concurrent writes are benign, but one node's GC
    /// (`deleteFromPrivateTiers`) can delete a file the other's `MetadataStore` still records as
    /// present, and `LocalDiskTier.calculateUsedBytes()`'s directory walk double-counts across them.
    /// Not fixed here because `artifacts` has had exactly this shape since before #783 (its default
    /// `/data/aether/storage` carries no node id either), so adding the segment for `content` alone
    /// would leave the pair inconsistent and change on-disk layout for a case #783 did not create.
    ///
    /// The GENERAL version of the collision hazard -- any two EXPLICITLY configured instances that
    /// both omit `disk_path`/`snapshot_path` still share the bare `StorageConfig.storageConfig()`
    /// default and collide -- is likewise not addressed here; see the PR body.
    private static StorageConfig defaultContentConfig(Map<String, StorageConfig> configs,
                                                      StorageConfig defaults,
                                                      boolean encrypted) {
        var contentDataDir = siblingDataDir(configs, defaults, CONTENT_NAME);

        return StorageConfig.storageConfig(defaults.memoryMaxBytes(),
                                           defaults.diskMaxBytes(),
                                           contentDataDir.resolve("blocks").toString(),
                                           contentDataDir.resolve("snapshots").toString(),
                                           defaults.snapshotMutationThreshold(),
                                           defaults.snapshotMaxInterval(),
                                           defaults.snapshotRetentionCount(),
                                           defaults.walPath(),
                                           encrypted,
                                           defaults.promotion(),
                                           defaults.prefetch(),
                                           defaults.prefetchMaxInFlight(),
                                           defaults.maxBlockBytes());
    }

    /// Build the disk-backed, snapshot-capable `streams` StorageSetup that durably backs the stream
    /// segment store. Tiers are layered memory -> LocalDisk -> DHT (hot read hop, durable local
    /// segments, replication), the in-memory MetadataStore is wrapped by a SnapshotManager that
    /// restores refs at boot, and both the segment blocks (`<streamDataDir>/segments`) and the
    /// metadata snapshots (`<streamDataDir>/snapshots`) live under the caller-supplied per-node
    /// `streamDataDir` so blocks and refs survive a same-node restart. The disk tier degrades to
    /// memory+DHT when `streamDataDir` is not writable (mirrors `createOne`'s
    /// `handleDiskTierUnavailable`), so node boot never fails on an unmountable data dir.
    static Result<StorageSetup> defaultStreamStorage(Option<DHTClient> dhtClient, Path streamDataDir, String nodeId) {
        return plainStreamStorage(dhtClient,
                                  StreamDisk.OnDisk.onDisk(streamDataDir, Option.none()),
                                  nodeId,
                                  StreamingConfig.DERIVE_SEGMENT_DISK_MAX_BYTES,
                                  DegradeReporter.degradeReporter(STREAMS_NAME));
    }

    private static Result<StorageSetup> plainStreamStorage(Option<DHTClient> dhtClient,
                                                           StreamDisk.OnDisk disk,
                                                           String nodeId,
                                                           long diskMaxBytes,
                                                           DegradeReporter degrade) {
        var segmentsDir = disk.segmentsDir();
        var build = buildStreamTiers(dhtClient,
                                     segmentsDir,
                                     streamDiskMaxBytes(diskMaxBytes, segmentsDir, degrade),
                                     disk.writerGate(),
                                     degrade);

        return assembleStreamSetup(build, disk, nodeId, degrade);
    }

    /// #253 — encrypted counterpart to the three-arg overload above. Streams has no per-instance
    /// `StorageConfig#encrypted()` of its own to consult (`[storage.encryption] streams_encrypted`
    /// is a dedicated top-level flag) so the caller resolves that decision and hands this method
    /// `Option.empty()` when streams isn't encrypted -- in which case this delegates to the plain
    /// overload unchanged. When a keyring IS supplied, this can FAIL where the plain overload
    /// cannot: `EncryptingStorageTier#wrapLocalDisk` refuses rather than silently leaving data
    /// unencrypted when the segments dir already holds unmarked plaintext blocks from a prior
    /// unencrypted boot.
    ///
    /// #253 BLOCKING #3 extension (2026-09-04, beyond the two call sites the review cited): the
    /// no-keyring branch has the identical reverse-direction gap as `buildTierList` -- a prior
    /// encrypted boot's `.encryption-enabled` marker under `<streamDataDir>/segments` went
    /// unchecked, so disabling `streams_encrypted` (or dropping `[storage.encryption]`) would
    /// silently hand back framed ciphertext as plaintext through `buildStreamTiers`' bare disk
    /// tier. Same guard, same architecture as the per-instance path.
    ///
    /// #852 round 2: the standalone entry -- arm, then commit this one marker immediately, which is
    /// what a caller deciding nothing else wants. `AetherNode` does NOT use it; it hands the same
    /// parameters to [#createAll] as a [StreamSetupRequest] so the segments marker is committed under
    /// the same admission as every other instance's. Nothing in the type system prevents a future
    /// caller from reintroducing the second call -- what refuses that is
    /// `StorageFactoryEncryptionTest#bootDecision_leavesNoDiskMarkerOnAnInstance_whenTheStreamsArmRefusesOverExistingPlaintext`
    /// and its reverse-direction sibling, which drive the production entry point and would go red.
    static Result<StorageSetup> defaultStreamStorage(Option<DHTClient> dhtClient,
                                                     Path streamDataDir,
                                                     String nodeId,
                                                     Option<EncryptionKeyring> keyring) {
        return armStreamStorage(new StreamSetupRequest(dhtClient, streamDataDir, nodeId, keyring), true).flatMap(pending -> pending.commitMarkers()
                                                                                                                                   .map(_ -> pending.setup()));
    }

    /// #852: everything [#defaultStreamStorage] does except the marker write -- the `streams`
    /// counterpart of [#createOne], so [#createAll] can hold its side effect back until every arm
    /// has been admitted. Both guard directions live here unchanged: `refuseIfEncryptedWithoutKeyring`
    /// when `streams_encrypted` is off over a marked segments dir, `armLocalDisk` when it is on over
    /// a segments dir that already holds plaintext.
    ///
    /// O-1219-ENC-B.am1/am2 (C-ENC-B-CENSUS Q5): `streams_encrypted` over a DHT client keeps its `stream-segments` marker
    /// in Core KV only, so without a backup remote it is refused before any tier is armed, like [#createOne].
    private static Result<PendingSetup> armStreamStorage(StreamSetupRequest request, boolean backupWithRemote) {
        if (requiresBackupRemote(request.keyring(),
                                 request.dhtClient().isPresent(),
                                 backupWithRemote)) {
            return new EncryptionError.EncryptedDhtRequiresBackup(STREAMS_NAME).result();
        }

        var degrade = DegradeReporter.degradeReporter(STREAMS_NAME);

        return switch (request.disk()) {
            case StreamDisk.OnDisk disk -> armStreamsOnDisk(request, disk, degrade);
            case StreamDisk.MemoryOnly memoryOnly -> armStreamsInMemory(request, memoryOnly, degrade);
        };
    }

    private static Result<PendingSetup> armStreamsOnDisk(StreamSetupRequest request,
                                                         StreamDisk.OnDisk disk,
                                                         DegradeReporter degrade) {
        var segmentsDir = disk.segmentsDir();

        return request.keyring()
                      .fold(() -> EncryptingStorageTier.refuseIfEncryptedWithoutKeyring(segmentsDir, STREAMS_NAME)
                                                       .flatMap(_ -> plainStreamStorage(request.dhtClient(),
                                                                                        disk,
                                                                                        request.nodeId(),
                                                                                        request.diskMaxBytes(),
                                                                                        degrade))
                                                       .map(setup -> new PendingSetup(setup,
                                                                                      Option.none())),
                            ring -> armEncryptedStreamTiers(request.dhtClient(),
                                                            segmentsDir,
                                                            ring,
                                                            streamDiskMaxBytes(request.diskMaxBytes(),
                                                                               segmentsDir,
                                                                               degrade),
                                                            disk.writerGate(),
                                                            degrade).flatMap(build -> pendingStreamSetup(build,
                                                                                                         disk,
                                                                                                         request,
                                                                                                         degrade)));
    }

    /// #3923: a node without a storage id. Memory and the shared DHT tier only: no path is read or written, so there is no disk
    /// cap to derive and no disk marker to check or arm. The DHT tier keeps its encryption and its marker check.
    private static Result<PendingSetup> armStreamsInMemory(StreamSetupRequest request,
                                                           StreamDisk.MemoryOnly memoryOnly,
                                                           DegradeReporter degrade) {
        var dhtBuild = maybeEncryptDht(STREAMS_NAME,
                                       request.dhtClient(),
                                       STREAM_SEGMENTS_DHT_PREFIX,
                                       request.keyring(),
                                       degrade);

        return pendingStreamSetup(withSharedTier(dhtBuild,
                                                 List.of(MemoryTier.memoryTier(STREAM_MEMORY_BYTES))),
                                  memoryOnly,
                                  request,
                                  degrade);
    }

    private static Result<PendingSetup> pendingStreamSetup(TierBuild build,
                                                           StreamDisk disk,
                                                           StreamSetupRequest request,
                                                           DegradeReporter degrade) {
        return assembleStreamSetup(build, disk, request.nodeId(), degrade).map(setup -> new PendingSetup(setup,
                                                                                                         build.armedDisk()));
    }

    /// Where the `streams` instance keeps its data on this node (#3923). The one place where the disk directory is optional: a WAL
    /// root exists only together with a stream directory, so a WAL without one cannot be expressed.
    public sealed interface StreamDisk {
        /// The stream WAL base directory, none when streams run without a WAL.
        Option<Path> logRoot();
        /// The directory of the metadata snapshots, none when nothing is kept on disk.
        Option<Path> snapshots();
        /// The id of the volume, stamped into every metadata snapshot.
        Option<StorageId> storageId();
        /// The gate every change to the volume takes a permit from; without a disk there is nothing it guards.
        WriterGate writerGate();

        /// Segments and snapshots under `directory`, and the WAL under `logRoot` when it is present.
        record OnDisk(Path directory, Option<Path> logRoot, Option<StorageId> storageId, WriterGate writerGate) implements StreamDisk {
            public static OnDisk onDisk(Path directory,
                                        Option<Path> logRoot,
                                        Option<StorageId> storageId,
                                        WriterGate writerGate) {
                return new OnDisk(directory, logRoot, storageId, writerGate);
            }

            /// Without an id, for a storage built outside a node's boot: its snapshots carry no stamp, and nothing closes its gate.
            static OnDisk onDisk(Path directory, Option<Path> logRoot) {
                return onDisk(directory, logRoot, Option.none(), WriterGate.writerGate(Unit::unit));
            }

            Path segmentsDir() {
                return directory.resolve("segments");
            }

            Path snapshotsDir() {
                return directory.resolve("snapshots");
            }

            @Override
            public Option<Path> snapshots() {
                return Option.some(snapshotsDir());
            }
        }

        /// Nothing on disk: no segments, no WAL, no snapshots, no marker. `cause` says why, for the operator.
        record MemoryOnly(Cause cause) implements StreamDisk {
            public static MemoryOnly memoryOnly(Cause cause) {
                return new MemoryOnly(cause);
            }

            @Override
            public Option<Path> logRoot() {
                return Option.none();
            }

            @Override
            public Option<Path> snapshots() {
                return Option.none();
            }

            @Override
            public Option<StorageId> storageId() {
                return Option.none();
            }

            @Override
            public WriterGate writerGate() {
                return WriterGate.writerGate(Unit::unit);
            }
        }
    }

    /// #852: the `streams` parameters `AetherNode` resolves for itself -- `streams_encrypted` has no
    /// per-instance [StorageConfig] to carry it -- gathered so [#createAll] can take them as one
    /// argument. `keyring` is that already-resolved decision, empty when streams is not encrypted.
    /// `disk` says where the data lives. Its `logRoot` is the stream WAL base directory -- the `streams` instance's
    /// append-log root (#1567), so its partition logs open through [StorageInstance#openLog] under the instance.
    ///
    /// `diskMaxBytes` is `[streaming] segment_disk_max_bytes`; [StreamingConfig#DERIVE_SEGMENT_DISK_MAX_BYTES]
    /// derives the cap from the filesystem ([#streamDiskMaxBytes], #1604).
    public record StreamSetupRequest(Option<DHTClient> dhtClient,
                                     StreamDisk disk,
                                     String nodeId,
                                     Option<EncryptionKeyring> keyring,
                                     long diskMaxBytes) {
        StreamSetupRequest(Option<DHTClient> dhtClient,
                           Path streamDataDir,
                           String nodeId,
                           Option<EncryptionKeyring> keyring,
                           long diskMaxBytes,
                           Option<Path> logRoot) {
            this(dhtClient, StreamDisk.OnDisk.onDisk(streamDataDir, logRoot), nodeId, keyring, diskMaxBytes);
        }

        StreamSetupRequest(Option<DHTClient> dhtClient,
                           Path streamDataDir,
                           String nodeId,
                           Option<EncryptionKeyring> keyring) {
            this(dhtClient, streamDataDir, nodeId, keyring, StreamingConfig.DERIVE_SEGMENT_DISK_MAX_BYTES, Option.none());
        }
    }

    /// The streams disk-tier cap (#1604): the configured value when set, else derived from the space the tier can
    /// use -- the usable space of the filesystem that will hold `segmentsDir` (its nearest existing ancestor,
    /// before it is created) PLUS the bytes the tier already holds there. A configured cap above the usable space
    /// is kept, with a WARN: the operator may be about to grow the volume, and refusing boot would be worse than
    /// a loud note. An unreadable filesystem falls back to the floor, loudly.
    ///
    /// Derived, never persisted (#1616 R1): a remembered first-boot cap goes stale when the volume is resized or
    /// moved to another node. Counting the tier's own bytes is what makes it restart-stable -- usable space alone
    /// excludes them, so a cap measured on it shrank at every restart by 40% of what the tier held, and a healthy
    /// node could come back above its refusal threshold. The cap still moves when OTHER data on the same
    /// filesystem grows or shrinks; that is intended -- it is a fraction of what the node can actually use.
    static long streamDiskMaxBytes(long configured, Path segmentsDir) {
        return streamDiskMaxBytes(configured, segmentsDir, StorageFactory::usableSpace);
    }

    /// As above, reporting through the `streams` instance's `degrade` (A0b): a cap above the usable space, and a filesystem whose
    /// usable space cannot be read, each reach the operator as well as the log.
    static long streamDiskMaxBytes(long configured, Path segmentsDir, DegradeReporter degrade) {
        return streamDiskMaxBytes(configured, segmentsDir, StorageFactory::usableSpace, degrade);
    }

    /// As above with the filesystem's usable-space reading injected, for a test that needs a disk larger than
    /// the one it runs on.
    static long streamDiskMaxBytes(long configured, Path segmentsDir, Fn1<Option<Long>, Path> usableSpace) {
        return streamDiskMaxBytes(configured, segmentsDir, usableSpace, DegradeReporter.degradeReporter(STREAMS_NAME));
    }

    static long streamDiskMaxBytes(long configured,
                                   Path segmentsDir,
                                   Fn1<Option<Long>, Path> usableSpace,
                                   DegradeReporter degrade) {
        var usable = usableSpace.apply(segmentsDir);

        return configured > 0
               ? configuredStreamDiskCap(configured, segmentsDir, usable, degrade)
               : derivedStreamDiskCap(segmentsDir, usable.map(space -> space + tierBytes(segmentsDir)), degrade);
    }

    /// Pure derivation over the tier's usable base (free space plus what the tier already holds), package-visible
    /// for its test.
    static long derivedStreamDiskCap(long baseBytes) {
        var fraction = (long)(baseBytes * STREAM_DISK_FRACTION);
        var ceiling = Math.max(STREAM_DISK_FLOOR_BYTES, baseBytes - STREAM_DISK_HEADROOM_BYTES);

        return Math.min(Math.max(fraction, STREAM_DISK_FLOOR_BYTES), ceiling);
    }

    /// Bytes of the regular files under `segmentsDir`, read-only; `0` when it does not exist yet or cannot be walked.
    static long tierBytes(Path segmentsDir) {
        return Files.isDirectory(segmentsDir)
               ? FileOps.walk(segmentsDir, FileOps::isRegularFile)
                        .map(StorageFactory::totalSize)
                        .or(0L)
               : 0L;
    }

    private static long totalSize(List<Path> files) {
        return files.stream()
                    .mapToLong(file -> FileOps.size(file).or(0L))
                    .sum();
    }

    private static long configuredStreamDiskCap(long configured,
                                                Path segmentsDir,
                                                Option<Long> usable,
                                                DegradeReporter degrade) {
        usable.filter(space -> configured > space)
              .onPresent(space -> degrade.degraded(OperatorWarningCode.STORAGE_STREAM_DISK_CAP_OVER_SPACE,
                                                   "[streaming] segment_disk_max_bytes = {} exceeds the {} bytes usable at {}; "
                                                  + "stream seals will fail with TierFull before the cap is reached",
                                                   configured,
                                                   space,
                                                   segmentsDir));

        return configured;
    }

    private static long derivedStreamDiskCap(Path segmentsDir, Option<Long> usable, DegradeReporter degrade) {
        var cap = usable.map(StorageFactory::derivedStreamDiskCap).or(STREAM_DISK_FLOOR_BYTES);

        usable.onPresent(space -> log.info("Streams disk tier cap derived as {} bytes ({} of the {} bytes usable by the tier at {}); "
                                          + "set [streaming] segment_disk_max_bytes to override",
                                           cap,
                                           STREAM_DISK_FRACTION,
                                           space,
                                           segmentsDir))
              .onEmpty(() -> degrade.degraded(OperatorWarningCode.STORAGE_STREAM_DISK_SPACE_UNREADABLE,
                                              "Usable space at {} could not be read; streams disk tier cap falls back to {} bytes",
                                              segmentsDir,
                                              cap));

        return cap;
    }

    private static Option<Long> usableSpace(Path dir) {
        return nearestExisting(dir.toAbsolutePath()).flatMap(existing -> Result.lift(Causes::fromThrowable,
                                                                                     () -> Files.getFileStore(existing).getUsableSpace())
                                                                               .option());
    }

    private static Option<Path> nearestExisting(Path dir) {
        return Files.exists(dir)
               ? Option.some(dir)
               : Option.option(dir.getParent()).flatMap(StorageFactory::nearestExisting);
    }

    /// #849: the streams DHT tier goes through [#maybeEncryptDht] like every `<name>-blocks`
    /// namespace -- gated on a `readGate` and carrying the [EncryptionMarkerCheck] that
    /// `AetherNode.start()` verifies post-formation -- so `streams_encrypted` switched off over a
    /// namespace whose marker says encrypted refuses with `EncryptedTierRequiresKeyring` before any
    /// read, instead of admitting the boot and failing every segment read on the content-address
    /// check. Before #849 both builders used the ungated two-arg `DhtStorageTier` and no marker was
    /// ever written for `stream-segments`.
    private static Result<TierBuild> armEncryptedStreamTiers(Option<DHTClient> dhtClient,
                                                             Path segmentsDir,
                                                             EncryptionKeyring keyring,
                                                             long diskMaxBytes,
                                                             WriterGate writerGate,
                                                             DegradeReporter degrade) {
        var memoryTier = MemoryTier.memoryTier(STREAM_MEMORY_BYTES);
        var dhtBuild = maybeEncryptDht(STREAMS_NAME,
                                       dhtClient,
                                       STREAM_SEGMENTS_DHT_PREFIX,
                                       Option.some(keyring),
                                       degrade);

        return LocalDiskTier.localDiskTier(segmentsDir, diskMaxBytes, writerGate)
                            .flatMap(LocalDiskTier::open)
                            .fold(cause -> {
                                      warnNoDurableStreamTier(segmentsDir, cause);

                                      return Result.success(withSharedTier(dhtBuild,
                                                                           List.of(memoryTier)));
                                  },
                                  disk -> EncryptingStorageTier.armLocalDisk(disk, segmentsDir, keyring).map(armed -> withSharedTier(dhtBuild,
                                                                                                                                     List.of(memoryTier,
                                                                                                                                             armed.tier()),
                                                                                                                                     Option.some(armed))));
    }

    /// The disk tier is constructed read-only and then OPENED (#1569 A3): this node owns its stream data
    /// directory, and opening is the step that creates it and sweeps stale partial blocks.
    private static TierBuild buildStreamTiers(Option<DHTClient> dhtClient,
                                              Path segmentsDir,
                                              long diskMaxBytes,
                                              WriterGate writerGate,
                                              DegradeReporter degrade) {
        var memoryTier = MemoryTier.memoryTier(STREAM_MEMORY_BYTES);
        var dhtBuild = maybeEncryptDht(STREAMS_NAME, dhtClient, STREAM_SEGMENTS_DHT_PREFIX, Option.empty(), degrade);

        return LocalDiskTier.localDiskTier(segmentsDir, diskMaxBytes, writerGate)
                            .flatMap(LocalDiskTier::open)
                            .fold(cause -> {
                                      warnNoDurableStreamTier(segmentsDir, cause);

                                      return withSharedTier(dhtBuild,
                                                            List.of(memoryTier));
                                  },
                                  disk -> withSharedTier(dhtBuild,
                                                         List.of(memoryTier, disk)));
    }

    /// #1567 F12: the fallback is loud because it stops sealing -- every seal on a tier list without a durable
    /// tier refuses, so the WAL keeps every record and grows. A production boot refuses before it gets here
    /// ([AetherNode#verifyStreamSegmentsBootable]); a directly constructed node degrades.
    /// The operator warning for it is raised where the `streams` setup is assembled ([#assembleStreamSetup]).
    private static void warnNoDurableStreamTier(Path segmentsDir, Cause cause) {
        log.warn("Disk tier for 'streams' unavailable at {}: {}. Using memory + DHT only: stream segments can NOT be "
                + "sealed (no durable tier) and each partition's WAL keeps every record until the disk tier is back "
                + "and the node restarts",
                 segmentsDir,
                 cause.message());
    }

    /// The `streams` block tier could not be created and non-durable streams were not opted into (#1567
    /// F12). Recovery: make `segmentsDir` creatable (mount, permissions, space) and restart, or opt in to
    /// non-durable streams with `-Daether.allowNonDurableStreams=true`.
    public record StreamDiskTierUnavailable(Path segmentsDir, String detail) implements Cause {
        static StreamDiskTierUnavailable streamDiskTierUnavailable(Path segmentsDir, String detail) {
            return new StreamDiskTierUnavailable(segmentsDir, detail);
        }

        @Override
        public String message() {
            return "stream segment directory " + segmentsDir
                 + " cannot be created (" + detail
                 + ") -- refusing to boot: sealed stream segments would have no durable tier, so no segment could "
                 + "be sealed and every WAL would grow without bound. Fix the mount, or opt in to non-durable "
                 + "streams explicitly with -Daether.allowNonDurableStreams=true";
        }

        @Override
        public String clientMessage() {
            return "Stream segment directory cannot be created; refusing to boot";
        }
    }

    private static Result<StorageSetup> assembleStreamSetup(TierBuild build,
                                                            StreamDisk disk,
                                                            String nodeId,
                                                            DegradeReporter degrade) {
        var metadataStore = MetadataStore.inMemoryMetadataStore(STREAMS_NAME);

        return streamSnapshotManager(disk, build.tiers(), metadataStore, nodeId, degrade).flatMap(snapshotManager -> assembleStreamSetup(build,
                                                                                                                                         disk,
                                                                                                                                         metadataStore,
                                                                                                                                         snapshotManager,
                                                                                                                                         degrade));
    }

    private static Result<StorageSetup> assembleStreamSetup(TierBuild build,
                                                            StreamDisk disk,
                                                            MetadataStore metadataStore,
                                                            SnapshotManager snapshotManager,
                                                            DegradeReporter degrade) {
        var tiers = build.tiers();

        tiers.forEach(tier -> tier.reportTo(degrade));
        // Sealed segments are cut by the stream sealer, not by a configured chunk size, so this instance keeps no
        // block cap of its own (a guess: bounding sealed segments is a streams decision, not an AHSE hygiene one).
        var instance = StorageInstance.storageInstance(STREAMS_NAME,
                                                       tiers,
                                                       metadataStore,
                                                       WritePolicy.WRITE_THROUGH,
                                                       disk.logRoot(),
                                                       tornTailSinkOf(degrade),
                                                       _ -> {},
                                                       Integer.MAX_VALUE,
                                                       AnchorRetention.DEFAULT,
                                                       disk.writerGate());

        instance.reportTo(degrade);
        // #2258 (spec 3.2 items 5-6): an orphan released without knowing its mark leaves the shared tier only if its block
        // carries the sealed-segment identity header.
        instance.sharedDeleteIdentification(SegmentProvenance::isIdentified);
        var readinessGate = StorageReadinessGate.storageReadinessGate();
        var demotionManager = DemotionManager.demotionManager(tiers,
                                                              metadataStore,
                                                              DemotionConfig.demotionConfig(),
                                                              degrade);
        var garbageCollector = StorageGarbageCollector.storageGarbageCollector(instance,
                                                                               metadataStore,
                                                                               GarbageCollectorConfig.garbageCollectorConfig());

        if (!hasLocalDisk(tiers)) {
            warnNoStreamDisk(disk, degrade);
        }
        // #1604: NOT leader-pinned, deliberately -- do not move it back into leader activation. This instance's
        // metadata store and disk tier are node-private, so this node's records are the authority on them, and
        // GC deletes only from private tiers (deleteFromPrivateTiers skips the shared DHT tier). Pinned to the
        // leader, every other node would never reclaim its own disk once retention stopped deleting blocks.
        activateStreamsCollector(garbageCollector, degrade);

        return guardStreamVolume(tiers, disk, degrade).flatMap(_ -> restoreAndSignalReady(STREAMS_NAME,
                                                                                          snapshotManager,
                                                                                          metadataStore,
                                                                                          readinessGate))
                                .map(_ -> {
                                         log.info("Storage 'streams' created: {} tier(s), {}",
                                                  tiers.size(),
                                                  disk);
                                         // No promotion manager (the 8-argument shape carries the inert one): streaming is
                                         // append-only, its memory tier is a small hot-hop mirror, and TieredStreamReader
                                         // prefetches its own next segment.
                                         return new StorageSetup(STREAMS_NAME,
                                                                 instance,
                                                                 snapshotManager,
                                                                 readinessGate,
                                                                 metadataStore,
                                                                 demotionManager,
                                                                 garbageCollector,
                                                                 build.dhtMarkerCheck(),
                                                                 Option.empty(),
                                                                 PromotionManager.NOOP,
                                                                 PrefetchManager.NOOP,
                                                                 degrade);
                                     });
    }

    private static Result<SnapshotManager> streamSnapshotManager(StreamDisk disk,
                                                                 List<StorageTier> tiers,
                                                                 MetadataStore metadataStore,
                                                                 String nodeId,
                                                                 DegradeReporter degrade) {
        return disk.snapshots()
                   .fold(() -> Result.success(SnapshotManager.NOOP),
                         dir -> streamSnapshotConfig(dir,
                                                     disk.storageId(),
                                                     tiers,
                                                     nodeId).map(config -> SnapshotManager.snapshotManager(metadataStore,
                                                                                                           config,
                                                                                                           degrade,
                                                                                                           disk.writerGate())));
    }

    private static Result<SnapshotConfig> streamSnapshotConfig(Path snapshotDir,
                                                               Option<StorageId> storageId,
                                                               List<StorageTier> tiers,
                                                               String nodeId) {
        return SnapshotConfig.snapshotConfig(snapshotDir,
                                             STREAM_SNAPSHOT_MUTATION_THRESHOLD,
                                             STREAM_SNAPSHOT_INTERVAL_MILLIS,
                                             STREAM_SNAPSHOT_RETENTION_COUNT,
                                             nodeId)
                             .withVolumeSentinel(volumeSentinel(tiers, snapshotDir))
                             .withStorageId(storageId.map(StorageId::value));
    }

    /// The two texts differ on purpose: with a stream directory the WAL still keeps every record, without one there is no WAL.
    @Contract
    private static void warnNoStreamDisk(StreamDisk disk, DegradeReporter degrade) {
        switch (disk) {
            case StreamDisk.OnDisk _ -> degrade.degraded(OperatorWarningCode.STORAGE_DISK_TIER_UNAVAILABLE,
                                                         "Disk tier for 'streams' unavailable: memory + shared-tier only, so stream segments cannot be sealed and each partition's WAL keeps every record");
            case StreamDisk.MemoryOnly(var cause) -> degrade.degraded(OperatorWarningCode.STORAGE_DISK_TIER_UNAVAILABLE,
                                                                      "streams run in memory only: no WAL, no segments on disk; a restart loses records that no other node holds: {}",
                                                                      cause);
        }
    }

    /// Without a stream directory there is no volume to guard: the boot already refused, when it took the storage id, a volume that
    /// a sentinel says was written before.
    private static Result<Unit> guardStreamVolume(List<StorageTier> tiers, StreamDisk disk, DegradeReporter degrade) {
        return disk.snapshots()
                   .map(dir -> guardVolume(tiers, dir, degrade))
                   .or(Result.unitResult());
    }

    private static Result<PendingSetup> createOne(String name,
                                                  StorageConfig config,
                                                  String nodeId,
                                                  Option<DHTClient> dhtClient,
                                                  Option<EncryptionKeyring> keyring,
                                                  Map<String, MemoryClamp> clamps,
                                                  boolean backupWithRemote) {
        var clamp = option(clamps.get(name));
        var degrade = DegradeReporter.degradeReporter(name);

        clamp.onPresent(cut -> reportClamp(degrade, cut));

        return createOne(name,
                         clamp.map(cut -> config.withMemoryMaxBytes(cut.effectiveBytes())).or(config),
                         nodeId,
                         dhtClient,
                         keyring,
                         degrade,
                         backupWithRemote);
    }

    private static Result<PendingSetup> createOne(String name,
                                                  StorageConfig config,
                                                  String nodeId,
                                                  Option<DHTClient> dhtClient,
                                                  Option<EncryptionKeyring> keyring,
                                                  DegradeReporter degrade,
                                                  boolean backupWithRemote) {
        // #253 — the per-instance `[storage.<name>] encrypted` flag (not the presence of `keyring`
        // itself) decides whether THIS instance gets wrapped; other instances may share the same
        // node-wide keyring while staying plaintext.
        var effectiveKeyring = config.encrypted()
                               ? keyring
                               : Option.<EncryptionKeyring> empty();
        // O-1219-ENC-B.am1/am2 (C-ENC-B-CENSUS Q5): refused before any tier is built, so the refusal arms no disk and
        // claims no mount; the cause names the instance itself.
        if (requiresBackupRemote(effectiveKeyring, hasDhtTier(config, dhtClient), backupWithRemote)) {
            return new EncryptionError.EncryptedDhtRequiresBackup(name).result();
        }
        // #253 BLOCKING #1: name the failing instance in the cause itself (not just in a log line)
        // so `createAll`'s aggregate failure -- and whatever aborts boot on it -- can report which
        // instance failed and why without re-deriving it from call-site context.
        return buildTiers(name, config, nodeId, dhtClient, effectiveKeyring, degrade).mapError(cause -> Causes.cause("Failed to create storage '" + name
                                                                                                                    + "': " + cause.message(),
                                                                                                                     Option.some(cause)))
                         .flatMap(build -> releaseUnlessTaken(() -> assembleSetup(name,
                                                                                  build.tiers(),
                                                                                  config,
                                                                                  nodeId,
                                                                                  build.dhtMarkerCheck(),
                                                                                  degrade),
                                                              () -> releaseTiers(build.tiers())).map(setup -> new PendingSetup(setup,
                                                                                                                               build.armedDisk(),
                                                                                                                               build.sharedMarker())));
    }

    /// O-1219-ENC-B.am1/am2: the refusal condition shared by [#createOne] and [#armStreamStorage]. Only an encrypted
    /// namespace on a DHT tier is refused: a plaintext one has no keyring to lose (R6), and a LOCAL_DISK or S3 tier keeps its
    /// marker beside its own blocks (R4).
    private static boolean requiresBackupRemote(Option<EncryptionKeyring> effectiveKeyring,
                                                boolean dhtTier,
                                                boolean backupWithRemote) {
        return effectiveKeyring.isPresent()
               && dhtTier
               && !backupWithRemote;
    }

    /// The instance gets a DHT tier exactly when [#sharedTier] takes its `Dht` arm AND [#maybeEncryptDht] has a client --
    /// the same two conditions that give [TierBuild] its `dhtMarkerCheck`.
    private static boolean hasDhtTier(StorageConfig config, Option<DHTClient> dhtClient) {
        return config.shared() instanceof SharedTierConfig.Dht && dhtClient.isPresent();
    }

    /// #249: the shared tier is built first -- for S3 that includes its boot probe -- so a tier that refuses
    /// fails the instance before its disk tier is armed.
    private static Result<TierBuild> buildTiers(String name,
                                                StorageConfig config,
                                                String nodeId,
                                                Option<DHTClient> dhtClient,
                                                Option<EncryptionKeyring> keyring,
                                                DegradeReporter degrade) {
        return sharedTier(name, config.shared(), nodeId, dhtClient, keyring, degrade).flatMap(shared -> buildLocalTiers(name,
                                                                                                                        config,
                                                                                                                        shared,
                                                                                                                        keyring,
                                                                                                                        nodeId,
                                                                                                                        degrade));
    }

    /// #249 (`withDht` became `withSharedTier`): the last tier of the instance's stack, per
    /// `[storage.<name>.shared] kind`. `dht` (the default) is the in-memory DHT under `<name>-blocks`, wrapped
    /// under `keyring` with its marker checked post-formation; `s3` is the bucket built and admitted by
    /// [S3SharedTier], wrapped under `keyring` the same way. Nothing above the tier list sees which one it is.
    private static Result<TierBuild.SharedBuild> sharedTier(String name,
                                                            SharedTierConfig shared,
                                                            String nodeId,
                                                            Option<DHTClient> dhtClient,
                                                            Option<EncryptionKeyring> keyring,
                                                            DegradeReporter degrade) {
        return switch (shared) {
            case SharedTierConfig.Dht _ -> Result.success(maybeEncryptDht(name,
                                                                          dhtClient,
                                                                          name + "-blocks",
                                                                          keyring,
                                                                          degrade));
            case SharedTierConfig.S3 s3 -> S3SharedTier.s3SharedTier(name, s3, nodeId, keyring).map(admitted -> new TierBuild.SharedBuild(Option.some(admitted.tier()),
                                                                                                                                          Option.empty(),
                                                                                                                                          admitted.pendingMarker()));
        };
    }

    private static Result<TierBuild> buildLocalTiers(String name,
                                                     StorageConfig config,
                                                     TierBuild.SharedBuild shared,
                                                     Option<EncryptionKeyring> keyring,
                                                     String nodeId,
                                                     DegradeReporter degrade) {
        var memoryTier = MemoryTier.memoryTier(config.memoryMaxBytes());
        var diskPath = Path.of(config.diskPath());

        if (config.diskPathExplicit() && !Files.exists(diskPath)) {
            return new ConfiguredDiskPathUnopenable(name,
                                                    config.diskPath(),
                                                    Causes.cause("the path does not exist and the node never creates an operator-set path")).result();
        }
        // #1569 A3: the tier is constructed read-only; this node owns the volume, so it opens it -- after claiming the
        // mount for itself (A0b), so a node refused by another node's claim has touched nothing on it.
        return LocalDiskTier.localDiskTier(diskPath,
                                           config.diskMaxBytes())
                            .flatMap(tier -> tier.openClaiming(nodeId, AetherNode.STOP_BUDGET))
                            .fold(cause -> handleDiskTierUnavailable(name, config, cause, memoryTier, shared, degrade),
                                  disk -> releaseUnlessTaken(() -> buildTierList(name,
                                                                                 memoryTier,
                                                                                 disk,
                                                                                 diskPath,
                                                                                 shared,
                                                                                 keyring),
                                                             disk::release));
    }

    /// Builds the DHT tier (from `dhtClient`/`dhtKeyPrefix`) and wraps it under `keyring` when
    /// present -- shared between the disk-available and disk-unavailable paths so a keyring's
    /// coverage doesn't silently shrink to "disk only" when the disk tier degrades to the memory+DHT
    /// fallback. Purely in-memory now (#858): building the tier and its [#EncryptionMarkerCheck] does no
    /// I/O -- the marker read/write itself is deferred to [#verifyKvMarker], run post-formation from
    /// `AetherNode.start()`, because the marker is Core KV state (D6), readable only once the cluster has
    /// formed and the read precondition holds. The returned tier is gated on a fresh, unresolved
    /// `readGate`: [DhtStorageTier#get] blocks until [#verifyKvMarker] resolves it, so no read can
    /// observe a namespace whose marker hasn't been checked yet.
    private static TierBuild.SharedBuild maybeEncryptDht(String name,
                                                         Option<DHTClient> dhtClient,
                                                         String dhtKeyPrefix,
                                                         Option<EncryptionKeyring> keyring,
                                                         DegradeReporter degrade) {
        return dhtClient.fold(() -> new TierBuild.SharedBuild(Option.empty(), Option.empty()),
                              client -> {
                                  var readGate = Promise.<Unit> promise();
                                  var dht = DhtStorageTier.dhtStorageTier(client,
                                                                          dhtKeyPrefix,
                                                                          name,
                                                                          readGate,
                                                                          addressingFor(keyring));
                                  var tier = keyring.<StorageTier> fold(() -> dht,
                                                                        ring -> EncryptingStorageTier.wrap(dht, ring));
                                  var check = new EncryptionMarkerCheck(name, dhtKeyPrefix, keyring, readGate, degrade);

                                  return new TierBuild.SharedBuild(Option.some(tier), Option.some(check));
                              });
    }

    /// A6: plaintext DHT values ARE the block content, so their reads take the verified single-replica path;
    /// ciphertext under a keyring hashes to nothing the block id names, and its wrapper authenticates it instead.
    private static DhtStorageTier.Addressing addressingFor(Option<EncryptionKeyring> keyring) {
        return keyring.isEmpty()
               ? DhtStorageTier.Addressing.CONTENT
               : DhtStorageTier.Addressing.OPAQUE;
    }

    /// #858: runs post-formation (`AetherNode.start()`, via [#admitKvMarkers]), not inside the constructor path, so the
    /// check never blocks a boot on a cluster that has not formed yet. D6 (U5): the marker is Core KV state,
    /// [EncryptionMarkerKey] of the DHT key prefix -> [EncryptionMarkerValue], backed up with the rest of cluster state.
    /// O-1219-ENC-A: one mode per namespace, decided by its first opener through the write-once marker. A voter or worker
    /// writes its own mode (`true` with a keyring, `false` without) and opens iff the committed mode equals it; otherwise it
    /// refuses terminally (fail-closed; `start()` aborts and the node stops): no keyring over encrypted with
    /// [EncryptionError.EncryptedTierRequiresKeyring], a keyring over plaintext with [EncryptionMarkerKv.ModeMismatch]. An
    /// observer only reads and stays gated until a voter decided the mode.
    ///
    /// #875: BOTH branches resolve `check.readGate()` -- success admits [DhtStorageTier]'s gated operations immediately;
    /// failure resolves the SAME gate WITH the refusal cause, so a caller racing this check fails with that cause right
    /// away instead of waiting out the full `admissionTimeout` and surfacing the wrong error
    /// (`StorageError.TierNotAdmitted`). `readGate` is a shared, resolve-once promise; resolving it with the cause removes
    /// the race instead of relying on the abort's timing.
    ///
    /// #1052: a check that cannot complete is retried, not failed. Each [#attemptKvMarker] that ends in a non-terminal
    /// cause ([EncryptionMarkerKv.MarkerReadPending], `RestoreGate.RestorePending`,
    /// `EncryptionError.DhtMarkerCheckTimedOut`, ...) is retried on [#DHT_MARKER_RETRY_BACKOFF] with no attempt budget.
    /// Only a [Cause.Terminal] cause ends the check. So `readGate` is resolved by the FINAL outcome alone. It stays pending
    /// across failed attempts, so the tier stays gated. It must not be resolved per attempt: it is first-writer-wins, so a
    /// failed first attempt would refuse the tier forever, even after a later attempt verified it.
    static Promise<Unit> verifyKvMarker(EncryptionMarkerKv kv, EncryptionMarkerCheck check) {
        return verifyKvMarker(kv, check, DHT_MARKER_TIMEOUT, DHT_MARKER_RETRY_BACKOFF, NEVER_STOPPED);
    }

    /// #1052: the retrying check with every knob explicit. The two-argument [#verifyKvMarker] and [#verifyKvMarkers] fix
    /// the production bound and cadence. Package-private so a test can shrink them to milliseconds and drive `stopped`.
    /// `stopped` is read before every attempt. Once it reports `true`, the next attempt fails with the terminal
    /// [EncryptionError.DhtMarkerCheckAbandoned] instead of touching the KV, so the loop ends. core `Retry` keeps
    /// scheduling after its output resolves, so cancelling the returned promise alone would not stop it.
    static Promise<Unit> verifyKvMarker(EncryptionMarkerKv kv,
                                        EncryptionMarkerCheck check,
                                        org.pragmatica.lang.io.TimeSpan attemptTimeout,
                                        BackoffStrategy backoff,
                                        BooleanSupplier stopped) {
        return verifyKvMarker(kv, check, attemptTimeout, backoff, stopped, MARKER_NOT_BACKED_UP_INFO_WINDOW);
    }

    /// As the five-argument [#verifyKvMarker], with the INFO window of a not-yet-backed-up namespace explicit
    /// ([#MARKER_NOT_BACKED_UP_INFO_WINDOW] in production), so a test can drive the warning past it.
    static Promise<Unit> verifyKvMarker(EncryptionMarkerKv kv,
                                        EncryptionMarkerCheck check,
                                        org.pragmatica.lang.io.TimeSpan attemptTimeout,
                                        BackoffStrategy backoff,
                                        BooleanSupplier stopped,
                                        org.pragmatica.lang.io.TimeSpan notBackedUpInfoWindow) {
        return settleGateWith(retryKvMarker(kv,
                                            check,
                                            attemptTimeout,
                                            backoff,
                                            stopped,
                                            MarkerPass.OPEN,
                                            notBackedUpInfoWindow),
                              check.readGate());
    }

    /// C-ENC-A-PHASES: the two passes of [#verifyKvMarkers]. `READ_ONLY` (phase 1) reads and submits nothing; `OPEN`
    /// (phase 2) is the ruled O-1219-ENC-A sequence. An observer's attempt is read-only in both. `OPEN_AFTER_UNKNOWN` is
    /// `OPEN` once an earlier attempt of the same loop ended without learning whether its marker write committed: it reads the
    /// committed marker before it writes again (C-RHA2-L2 am3).
    enum MarkerPass {
        READ_ONLY,
        OPEN,
        OPEN_AFTER_UNKNOWN;
        boolean opens() {
            return this != READ_ONLY;
        }
    }

    /// #1052: the retry loop of one check in one `pass`, without touching `readGate` ([#verifyKvMarker] settles it).
    ///
    /// C-RHA2-L2 am3: an `OPEN` loop turns to [MarkerPass#OPEN_AFTER_UNKNOWN] at the first unknown write outcome and never
    /// turns back, so a later attempt that fails before its re-read (a replica not ready) cannot drop the re-read. The turn is
    /// made in chain order (`withFailure`), before `Retry` sees the failure and schedules the next attempt.
    private static Promise<Unit> retryKvMarker(EncryptionMarkerKv kv,
                                               EncryptionMarkerCheck check,
                                               org.pragmatica.lang.io.TimeSpan attemptTimeout,
                                               BackoffStrategy backoff,
                                               BooleanSupplier stopped,
                                               MarkerPass pass,
                                               org.pragmatica.lang.io.TimeSpan notBackedUpInfoWindow) {
        var attempts = new AtomicInteger();
        var currentPass = new AtomicReference<>(pass);
        var withinInfoWindow = withinWindowFromNow(notBackedUpInfoWindow);

        return Retry.retry()
                    .attempts(Integer.MAX_VALUE)
                    .strategy(backoff)
                    .execute(() -> attemptUnlessStopped(kv,
                                                        check,
                                                        attemptTimeout,
                                                        stopped,
                                                        currentPass.get(),
                                                        attempts.incrementAndGet(),
                                                        withinInfoWindow).withFailure(cause -> rereadAfterUnknown(currentPass,
                                                                                                                  cause)));
    }

    private static void rereadAfterUnknown(AtomicReference<MarkerPass> currentPass, Cause cause) {
        if (leavesWriteUnknown(cause)) {
            currentPass.compareAndSet(MarkerPass.OPEN, MarkerPass.OPEN_AFTER_UNKNOWN);
        }
    }

    /// Whether the attempt that ended with `cause` may have committed a marker without learning it: the forwarder's unknown
    /// outcome, or the attempt's own bound, which can also expire before the write was submitted (the re-read is then only
    /// redundant).
    private static boolean leavesWriteUnknown(Cause cause) {
        return cause instanceof EncryptionMarkerKv.MarkerReadPending.WriteOutcomeUnknown || cause instanceof EncryptionError.DhtMarkerCheckTimedOut;
    }

    /// Whether `window` has not yet elapsed since this call, read when the supplier is asked.
    private static BooleanSupplier withinWindowFromNow(org.pragmatica.lang.io.TimeSpan window) {
        var start = System.nanoTime();

        return () -> System.nanoTime() - start < window.nanos();
    }

    /// Settles `gate` with the outcome in chain order (`withResult`), before any dependent of `outcome` runs: a caller
    /// that continues past the check sees `dhtAdmissionPending()` already false. Returns `outcome` itself, not the
    /// derived promise `withResult` yields, because `allPass` cancels it (`allOfOrCancel`) and the cancellation must
    /// still settle the gate.
    private static Promise<Unit> settleGateWith(Promise<Unit> outcome, Promise<Unit> gate) {
        outcome.withResult(gate::resolve);

        return outcome;
    }

    private static Promise<Unit> attemptUnlessStopped(EncryptionMarkerKv kv,
                                                      EncryptionMarkerCheck check,
                                                      org.pragmatica.lang.io.TimeSpan attemptTimeout,
                                                      BooleanSupplier stopped,
                                                      MarkerPass pass,
                                                      int attempt,
                                                      BooleanSupplier withinInfoWindow) {
        return stopped.getAsBoolean()
               ? new EncryptionError.DhtMarkerCheckAbandoned(check.instanceName()).promise()
               : attemptAndReport(kv, check, attemptTimeout, pass, attempt, withinInfoWindow);
    }

    /// #1052: a failed attempt is logged with the instance and the attempt number (1-based, counted per
    /// [#verifyKvMarker] call -- core `Retry` does not hand its attempt index to the operation): WARN for the first and for
    /// every [#MARKER_ATTEMPTS_PER_WARN]th, DEBUG for the others (#4664), about one WARN a minute per instance at the
    /// backoff cap (an INFO line per attempt for a namespace not yet in a remote backup while
    /// [#MARKER_NOT_BACKED_UP_INFO_WINDOW] lasts). core `Retry` logs per-attempt progress only at DEBUG (#718), which would
    /// leave a node that is not ready silent at the default level. Emitted through this class's SLF4J logger (onto log4j2 in
    /// the node), not `System.Logger` (#1077), so it reaches the node's appenders and `StorageFactoryKvMarkerRetryTest` can
    /// capture it.
    private static Promise<Unit> attemptAndReport(EncryptionMarkerKv kv,
                                                  EncryptionMarkerCheck check,
                                                  org.pragmatica.lang.io.TimeSpan attemptTimeout,
                                                  MarkerPass pass,
                                                  int attempt,
                                                  BooleanSupplier withinInfoWindow) {
        return attemptKvMarker(kv, check, attemptTimeout, pass).onSuccess(_ -> reportPassed(check, pass))
                              .onFailure(cause -> reportMarkerAttemptFailed(check, attempt, withinInfoWindow, cause));
    }

    /// A passed phase-1 read admits nothing, so only the `OPEN` pass closes the warning (C-ENC-A-PHASES).
    private static void reportPassed(EncryptionMarkerCheck check, MarkerPass pass) {
        if (pass.opens()) {
            reportMarkerVerified(check);
        }
    }

    /// A0b: the first failed attempt of an instance raises ONE operator warning (a later attempt that fails the same way is the
    /// WARN above and nothing more), and the attempt that completes closes it. A terminal cause is not reported: it is a refusal
    /// or a stop, and ends the boot, which is its own signal.
    ///
    /// C-ENC-B-CENSUS Q3: a namespace not yet in a remote backup is the expected state of a first boot until the backup worker
    /// pushes its marker, so inside [#MARKER_NOT_BACKED_UP_INFO_WINDOW] it is an INFO line naming the cause, from attempt 1,
    /// and no degrade; past the window it is the WARN plus degrade below.
    private static void reportMarkerAttemptFailed(EncryptionMarkerCheck check,
                                                  int attempt,
                                                  BooleanSupplier withinInfoWindow,
                                                  Cause cause) {
        check.lastPendingCause().set(Option.some(cause));
        if (cause instanceof EncryptionMarkerKv.MarkerReadPending.EncryptionMarkerNotBackedUp && withinInfoWindow.getAsBoolean()) {
            reportNotYetBackedUp(check, attempt, cause);
        } else {
            warnMarkerAttemptFailed(check, attempt, cause);
        }
    }

    private static void reportNotYetBackedUp(EncryptionMarkerCheck check, int attempt, Cause cause) {
        log.info("DHT encryption-marker check attempt {} for instance '{}' is waiting for a remote backup: {} "
                + "(operations on its DHT tier stay gated and the node stays not-ready until a backup push holds the marker)",
                 attempt,
                 check.instanceName(),
                 cause.message());
    }

    private static void warnMarkerAttemptFailed(EncryptionMarkerCheck check, int attempt, Cause cause) {
        logMarkerAttemptFailed(check, attempt, cause);
        if (!cause.isTerminal()) {
            check.degrade()
                 .degraded(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED,
                           "DHT encryption-marker check for instance '{}' did not complete (attempt {}): {}; its DHT tier stays gated and the node stays not-ready until it does",
                           check.instanceName(),
                           attempt,
                           cause);
        }
    }

    private static void logMarkerAttemptFailed(EncryptionMarkerCheck check, int attempt, Cause cause) {
        var line = "DHT encryption-marker check attempt {} for instance '{}' did not complete: {} "
                 + "(operations on its DHT tier stay gated and the node stays not-ready until the check completes)";

        if (attempt == 1 || attempt % MARKER_ATTEMPTS_PER_WARN == 0) {
            log.warn(line, attempt, check.instanceName(), cause.message());
        } else {
            log.debug(line, attempt, check.instanceName(), cause.message());
        }
    }

    private static void reportMarkerVerified(EncryptionMarkerCheck check) {
        check.degrade()
             .recovered(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED,
                        "DHT encryption-marker check for instance '{}' completed; its DHT tier is admitted",
                        check.instanceName());
    }

    /// #858 C2 test seam: ONE marker attempt over Core KV, bounded by `timeout`, which neither retries nor touches
    /// `readGate`. Production reaches it only through [#verifyKvMarker], at [#DHT_MARKER_TIMEOUT]. The key is the DHT key
    /// prefix's [EncryptionMarkerKey]; both producers of `dhtKeyPrefix` ([#STREAM_SEGMENTS_DHT_PREFIX], `<name>-blocks`) are
    /// non-blank, so the key always parses.
    static Promise<Unit> attemptKvMarker(EncryptionMarkerKv kv,
                                         EncryptionMarkerCheck check,
                                         org.pragmatica.lang.io.TimeSpan timeout) {
        return attemptKvMarker(kv, check, timeout, MarkerPass.OPEN);
    }

    private static Promise<Unit> attemptKvMarker(EncryptionMarkerKv kv,
                                                 EncryptionMarkerCheck check,
                                                 org.pragmatica.lang.io.TimeSpan timeout,
                                                 MarkerPass pass) {
        return EncryptionMarkerKey.forNamespace(check.dhtKeyPrefix())
                                  .async()
                                  .flatMap(key -> attemptKvMarker(kv, check, key, timeout, pass));
    }

    private static Promise<Unit> attemptKvMarker(EncryptionMarkerKv kv,
                                                 EncryptionMarkerCheck check,
                                                 EncryptionMarkerKey key,
                                                 org.pragmatica.lang.io.TimeSpan timeout,
                                                 MarkerPass pass) {
        return kv.isObserving()
               ? observeKvMarker(kv, check, key, pass)
               : voterAttempt(kv, check, key, timeout, pass);
    }

    private static Promise<Unit> voterAttempt(EncryptionMarkerKv kv,
                                              EncryptionMarkerCheck check,
                                              EncryptionMarkerKey key,
                                              org.pragmatica.lang.io.TimeSpan timeout,
                                              MarkerPass pass) {
        return switch (pass) {
            case READ_ONLY -> readOwnMode(kv, check, key, timeout);
            case OPEN -> openInOwnMode(kv, check, key, timeout, kv::committedModeAfterWriting);
            case OPEN_AFTER_UNKNOWN -> openInOwnMode(kv, check, key, timeout, kv::committedModeOrWriting);
        };
    }

    /// C-ENC-A-PHASES phase 1, a voter or worker: the read precondition ([EncryptionMarkerKv#readable]), then the marker
    /// as this node holds it; it submits no write. A committed marker must equal the own mode ([#requireOwnMode], terminal
    /// otherwise); an absent one passes, because phase 2's write decides it.
    private static Promise<Unit> readOwnMode(EncryptionMarkerKv kv,
                                             EncryptionMarkerCheck check,
                                             EncryptionMarkerKey key,
                                             org.pragmatica.lang.io.TimeSpan timeout) {
        return kv.readable(key)
                 .timeout(timeout)
                 .mapError(cause -> remapMarkerTimeout(cause,
                                                       check.instanceName(),
                                                       timeout))
                 .flatMap(_ -> requireOwnModeIfMarked(kv, key, check).async());
    }

    private static Result<Unit> requireOwnModeIfMarked(EncryptionMarkerKv kv,
                                                       EncryptionMarkerKey key,
                                                       EncryptionMarkerCheck check) {
        return kv.marker(key)
                 .map(value -> requireOwnMode(value, check))
                 .or(Result.unitResult());
    }

    /// O-1219-ENC-A, a voter or worker (architect answers :83-94): the read precondition, a fenced write of its own mode, then
    /// the committed mode ([EncryptionMarkerKv#committedModeAfterWriting]); it opens iff that equals its own ([#requireOwnMode]).
    /// The write is write-once, so the first opener's mode is the one committed and a later opener of the other mode reads it
    /// back and refuses. An absent marker after its own write is retryable (C-D6MODE-1 Q6). On a backup-enabled cluster the
    /// write before the restore decision is refused `RestoreGate.RestorePending`, which is retried.
    ///
    /// `committedMode` is how the attempt obtains the committed mode: [EncryptionMarkerKv#committedModeAfterWriting], or
    /// [EncryptionMarkerKv#committedModeOrWriting] once an earlier write's outcome is unknown. The open rule is the same.
    private static Promise<Unit> openInOwnMode(EncryptionMarkerKv kv,
                                               EncryptionMarkerCheck check,
                                               EncryptionMarkerKey key,
                                               org.pragmatica.lang.io.TimeSpan timeout,
                                               Fn2<Promise<Option<EncryptionMarkerValue>>, EncryptionMarkerKey, EncryptionMarkerValue> committedMode) {
        return committedMode.apply(key,
                                   ownMode(check))
                            .timeout(timeout)
                            .mapError(cause -> remapMarkerTimeout(cause,
                                                                  check.instanceName(),
                                                                  timeout))
                            .flatMap(committed -> committed.toResult(new EncryptionMarkerKv.MarkerReadPending.OwnWritePending())
                                                           .flatMap(value -> requireOwnMode(value, check))
                                                           .flatMap(_ -> awaitCovered(kv, check, key))
                                                           .async());
    }

    private static EncryptionMarkerValue ownMode(EncryptionMarkerCheck check) {
        return EncryptionMarkerValue.encryptionMarkerValue(check.effectiveKeyring().isPresent());
    }

    /// C-D6-1.am3 as amended by O-1219-ENC-A (replacing #4216's am5 open on absent): an observer's attempt reads only
    /// ([EncryptionMarkerKv#observedMarker]: restore decided, then the frontier) and submits nothing. An absent marker means
    /// the mode is not yet decided by a voter: retryable [EncryptionMarkerKv.MarkerReadPending.AwaitingVoterMark] for both
    /// observer kinds (C-D6MODE-1 Q5), the tier gated and the node not ready. A committed marker admits it iff it equals the
    /// observer's own mode ([#requireOwnMode], terminal otherwise, am4). A promoted observer takes the voter branch on its
    /// next attempt.
    private static Promise<Unit> observeKvMarker(EncryptionMarkerKv kv,
                                                 EncryptionMarkerCheck check,
                                                 EncryptionMarkerKey key,
                                                 MarkerPass pass) {
        return kv.observedMarker(key)
                 .flatMap(marker -> marker.toResult(new EncryptionMarkerKv.MarkerReadPending.AwaitingVoterMark()))
                 .flatMap(value -> requireOwnMode(value, check))
                 .flatMap(_ -> awaitCoveredInPass(kv, check, key, pass))
                 .async();
    }

    /// An observer's attempt serves both passes; only the `OPEN` pass waits for coverage (C-ENC-A-PHASES phase 1 admits
    /// nothing, G6).
    private static Result<Unit> awaitCoveredInPass(EncryptionMarkerKv kv,
                                                   EncryptionMarkerCheck check,
                                                   EncryptionMarkerKey key,
                                                   MarkerPass pass) {
        return pass.opens()
               ? awaitCovered(kv, check, key)
               : Result.unitResult();
    }

    /// O-1219-ENC-B (am1/am2): once an encrypted own mode passed the open rule, the `OPEN` pass of every branch (voter,
    /// worker, observer) also requires the marker's coverage attestation ([EncryptionMarkerKv#covered]); its absence is the
    /// retryable [EncryptionMarkerKv.MarkerReadPending.EncryptionMarkerNotBackedUp], so the existing loop polls it while the
    /// tier stays gated. "Covered" means a remote push holding the marker capture completed; it does NOT mean that backup is
    /// restorable. A plaintext own mode never waits (G3). Runs after [#requireOwnMode], so an encrypted own mode here
    /// means a committed `true` marker.
    private static Result<Unit> awaitCovered(EncryptionMarkerKv kv,
                                             EncryptionMarkerCheck check,
                                             EncryptionMarkerKey key) {
        return ownMode(check).encrypted()
               ? kv.covered(key.namespace())
               : Result.unitResult();
    }

    /// O-1219-ENC-A, the one open rule of every branch: the committed mode equals this node's own. No keyring over encrypted
    /// keeps [EncryptionError.EncryptedTierRequiresKeyring]; a keyring over plaintext is [EncryptionMarkerKv.ModeMismatch]
    /// (C-D6MODE-1 Q4). Both are terminal: waiting cannot change a write-once mode.
    ///
    /// Loss record: the DHT marker held the active key id; the KV marker holds only "encrypted", so the keyless refusal names
    /// no key id ([#KEY_ID_NOT_RECORDED]).
    private static Result<Unit> requireOwnMode(EncryptionMarkerValue committed, EncryptionMarkerCheck check) {
        return committed.equals(ownMode(check))
               ? Result.unitResult()
               : modeRefusal(committed, check.instanceName());
    }

    private static Result<Unit> modeRefusal(EncryptionMarkerValue committed, String instanceName) {
        return committed.encrypted()
               ? new EncryptionError.EncryptedTierRequiresKeyring(instanceName, KEY_ID_NOT_RECORDED).result()
               : new EncryptionMarkerKv.ModeMismatch(instanceName).result();
    }

    /// #858: fans [#verifyKvMarker] across every check in `checks` -- launched once, post-formation, by
    /// `AetherNode.start()` (not awaited by it, C-D6-1.am2), generic over `storageSetups`' CONTENTS (no hardcoded instance
    /// names), so an instance that starts carrying a DHT tier later (#783: `content` routed through `createAll`) is
    /// covered automatically. Cancels the
    /// remaining in-flight checks on the first failure (`allOfOrCancel`) since one failure fail-stops the
    /// node regardless of the others' outcome.
    ///
    /// #1052: every check retries until it completes, so the only failure that reaches `allOfOrCancel` is a terminal one.
    /// `stopped` is the owning node's stop signal (`PeriodicTasks#isCancelled`). A cancelled sibling's output promise
    /// resolves at once, but its retry loop keeps attempting until `stopped` fires, because core `Retry` does not observe
    /// its output. On a refusal that happens immediately: `Main#exitWithError` in production, `abortStart`'s stop in Ember.
    ///
    /// C-ENC-A-PHASES (CTO 2026-12-21, superseding #1170 round 2's keyless-then-keyring text): two phases.
    /// - Phase 1 is read-only over ALL checks ([MarkerPass#READ_ONLY]): every refusal a committed marker can cause (a
    ///   keyless check over `true`, a keyring check over `false`, the observer rules) is found before any write. A phase-1
    ///   refusal commits nothing, so a retry after the operator's fix is not pinned to a sibling's mode (#1170's
    ///   no-marker-after-refusal).
    /// - Phase 2 is the ruled O-1219-ENC-A sequence, unchanged ([#verifyKvMarker]: fenced write of the own mode, re-read,
    ///   open iff equal), keyless checks before keyring ones.
    ///
    /// BOUND: a phase-2 refusal can leave markers only when a concurrent first opener of the other mode commits between this
    /// boot's phase-1 view (on a worker, its replica's, which can lag a marker committed before phase 1) and its phase-2
    /// write; the refusal is then reported, and the markers this boot's siblings committed in phase 2 are not taken back
    /// (#4228). A write that itself fails terminally (the node stopping mid-way)
    /// can likewise leave its earlier siblings' markers. On any failure every check's gate is resolved with the refusal,
    /// so a caller racing them fails with the real cause instead of waiting out the admission timeout.
    static Promise<Unit> verifyKvMarkers(EncryptionMarkerKv kv,
                                         List<EncryptionMarkerCheck> checks,
                                         BooleanSupplier stopped) {
        var writes = checks.stream().filter(StorageFactory::encrypts).toList();
        var guards = checks.stream().filter(check -> !encrypts(check)).toList();

        return allPass(checks,
                       check -> readKvMarker(kv, check, stopped)).flatMap(_ -> allPass(guards,
                                                                                       check -> openKvMarker(kv,
                                                                                                             check,
                                                                                                             stopped)))
                      .flatMap(_ -> allPass(writes,
                                            check -> openKvMarker(kv, check, stopped)))
                      .withFailure(cause -> checks.forEach(check -> check.readGate()
                                                                         .resolve(cause.result())));
    }

    /// Phase 1 of one check at the production bound and cadence; it never touches `readGate`.
    private static Promise<Unit> readKvMarker(EncryptionMarkerKv kv,
                                              EncryptionMarkerCheck check,
                                              BooleanSupplier stopped) {
        return retryKvMarker(kv,
                             check,
                             DHT_MARKER_TIMEOUT,
                             DHT_MARKER_RETRY_BACKOFF,
                             stopped,
                             MarkerPass.READ_ONLY,
                             MARKER_NOT_BACKED_UP_INFO_WINDOW);
    }

    private static Promise<Unit> openKvMarker(EncryptionMarkerKv kv,
                                              EncryptionMarkerCheck check,
                                              BooleanSupplier stopped) {
        return verifyKvMarker(kv, check, DHT_MARKER_TIMEOUT, DHT_MARKER_RETRY_BACKOFF, stopped);
    }

    private static boolean encrypts(EncryptionMarkerCheck check) {
        return check.effectiveKeyring()
                    .isPresent();
    }

    private static Promise<Unit> allPass(List<EncryptionMarkerCheck> checks,
                                         Fn1<Promise<Unit>, EncryptionMarkerCheck> pass) {
        if (checks.isEmpty()) {
            return Promise.UNIT;
        }

        var verifications = checks.stream().map(pass::apply).toList();

        return Promise.allOfOrCancel(verifications).flatMap(results -> Result.firstFailureOf(results).fold(cause -> Promise.<Unit> failure(cause),
                                                                                                           _ -> Promise.UNIT));
    }

    /// #1170: [#verifyKvMarkers] over every instance in `setups`, as `AetherNode.start()` runs it post-formation, plus the
    /// compensation for what [#createAll] committed before it. The marker check cannot run before formation (#858), so it
    /// can refuse a boot whose disk markers are already stamped; without the rollback the operator's back-out to
    /// `encrypted = false` trips the reverse guard on a marker no ciphertext justified (#852's symptom, one boundary out).
    /// BER, see [EncryptingStorageTier.ArmedLocalDisk#rollbackMarker] for what it removes and what it refuses to. The
    /// failure itself is returned unchanged -- a rollback that fails is logged, never substituted for the refusal the
    /// operator has to act on.
    static Promise<Unit> admitKvMarkers(EncryptionMarkerKv kv,
                                        Map<String, StorageSetup> setups,
                                        BooleanSupplier stopped) {
        return verifyKvMarkers(kv,
                               setups.values()
                                     .stream()
                                     .map(StorageSetup::dhtMarkerCheck)
                                     .flatMap(Option::stream)
                                     .toList(),
                               stopped).withFailure(_ -> rollbackDiskMarkers(setups.values()));
    }

    // #249/#2268: disk markers only; an S3 bucket's marker stays, because the bucket is shared by the cluster.
    private static Result<Unit> rollbackDiskMarkers(Collection<StorageSetup> setups) {
        return Result.allOf(setups.stream().map(StorageSetup::rollbackDiskMarker).toList())
                     .mapToUnit()
                     .onFailure(cause -> log.warn("Boot refused after formation; disk encryption marker rollback failed: {}",
                                                  cause.message()));
    }

    /// #1052: succeeds once EVERY DHT-backed instance in `setups` has been admitted by its
    /// post-formation marker check, with no DHT-backed instance counting as admitted at once. Fails if
    /// any check refused (or was abandoned by a stop). Built from the same `readGate`s the tiers wait
    /// on, so "reported ready" and "DHT tier admitted" cannot disagree. `AetherNode` defers the NDM
    /// self-ready signal (lifecycle ACTIVE, reported READY) on it.
    ///
    /// Guarantee (R1, O-1221-FOLD): a withheld readiness reports each distinct refusal exactly once, in gate
    /// order. C-ENC-A-PHASES settles every sibling gate with the same refusal, so equal refusals collapse into one
    /// member of the composite (that member names its own instance); different refusals all survive.
    /// Mechanism: [#distinctRefusals] keeps only the failed gate results, deduplicated by cause equality, before
    /// composing them.
    static Promise<Unit> dhtAdmission(Map<String, StorageSetup> setups) {
        var gates = setups.values()
                          .stream()
                          .map(StorageSetup::dhtMarkerCheck)
                          .flatMap(Option::stream)
                          .map(EncryptionMarkerCheck::readGate)
                          .toList();

        return Promise.allOf(gates).flatMap(StorageFactory::distinctRefusals);
    }

    // R1: `Result.Failure` is a record, so `distinct()` collapses gates settled with equal causes.
    static Promise<Unit> distinctRefusals(List<Result<Unit>> results) {
        return Result.allOf(results.stream().filter(Result::isFailure).distinct().toList())
                     .mapToUnit()
                     .async();
    }

    /// #1052: the instances in `setups` whose DHT marker check is still pending, sorted -- the `dht-admission` readiness
    /// component's detail (`StatusRoutes`). C-ENC-B-CENSUS Q3: each entry is the instance name, followed by the cause of
    /// its latest failed attempt once there is one, so an instance waiting for a remote backup says so from attempt 1.
    public static List<String> pendingDhtAdmissions(Map<String, StorageSetup> setups) {
        return setups.entrySet()
                     .stream()
                     .filter(entry -> entry.getValue()
                                           .dhtAdmissionPending())
                     .map(entry -> entry.getKey() + entry.getValue()
                                                         .dhtMarkerCheck()
                                                         .flatMap(StorageFactory::pendingReason)
                                                         .or(""))
                     .sorted()
                     .toList();
    }

    /// C-ENC-B-CENSUS Q3: the suffix [#pendingDhtAdmissions] appends to a pending instance's name -- the cause of its
    /// latest failed attempt, empty before the first attempt fails.
    static Option<String> pendingReason(EncryptionMarkerCheck check) {
        return check.lastPendingCause()
                    .get()
                    .map(cause -> " (waiting: " + cause.message() + ")");
    }

    /// #858 C2: `.timeout()` is safe on these chains because each attempt builds a fresh, single-use, non-shared promise;
    /// there is no second reader who could observe a timeout-vs-real-result race on the same promise.
    ///
    /// Two distinct causes, never conflated: a barrier round or marker write that times out means the attempt never learned
    /// whether a marker exists, so it fails on THIS cause (#1052: and is retried)
    /// ([EncryptionError.DhtMarkerCheckTimedOut]) -- never [EncryptionError.EncryptedTierRequiresKeyring], which means the
    /// opposite: the marker WAS read after the read precondition held, it says encrypted, and no keyring is configured for
    /// the instance ([#requireOwnMode] -- the only branch that raises it here).
    ///
    /// C-RHA2-L2 am3, #1052: a worker's forwarded marker write that got no answer arrives as the terminal
    /// [ForwardingError.OutcomeUnknown], because the forwarder never re-sends. This check may repeat it: the marker key is
    /// write-once at the applier (`WriteOnceKey`), so a repeat of the same mode changes nothing and a different committed mode
    /// refuses it, and the next attempt re-reads before it writes ([MarkerPass#OPEN_AFTER_UNKNOWN]). It therefore becomes the
    /// retryable [EncryptionMarkerKv.MarkerReadPending.WriteOutcomeUnknown], for this caller only.
    private static Cause remapMarkerTimeout(Cause cause, String instanceName, org.pragmatica.lang.io.TimeSpan timeout) {
        return switch (cause) {
            case CoreError.Timeout _ -> new EncryptionError.DhtMarkerCheckTimedOut(instanceName, timeout.millis());
            case ForwardingError.OutcomeUnknown unknown -> EncryptionMarkerKv.MarkerReadPending.WriteOutcomeUnknown.writeOutcomeUnknown(unknown);
            default -> cause;
        };
    }

    /// A0b: the tier the operator asked for by writing `disk_path` fails the boot when it cannot be opened, and so does a
    /// mount another live node holds -- sharing it would let each node collect the other's blocks. A tier the node placed
    /// itself (the synthesized `artifacts` and `content`, a derived path) keeps degrading to memory plus the shared tier,
    /// now with an operator warning and a gauge besides the log line.
    private static Result<TierBuild> handleDiskTierUnavailable(String name,
                                                               StorageConfig config,
                                                               Cause cause,
                                                               MemoryTier memoryTier,
                                                               TierBuild.SharedBuild shared,
                                                               DegradeReporter degrade) {
        if (cause instanceof MountClaim.Held) {
            return cause.result();
        }

        if (config.diskPathExplicit()) {
            return new ConfiguredDiskPathUnopenable(name, config.diskPath(), cause).result();
        }

        degrade.degraded(OperatorWarningCode.STORAGE_DISK_TIER_UNAVAILABLE,
                         "Disk tier for '{}' unavailable: {}; writes are acknowledged on memory + shared-tier only and do not survive a node loss",
                         name,
                         cause);

        return Result.success(withSharedTier(shared, List.of(memoryTier)));
    }

    /// A0b: `disk_path` was written by an operator in `[storage.<instance>]` and does not exist or cannot be opened, so the boot is
    /// refused rather than run without the tier the operator asked for. A missing path is refused, never created: on an unmounted
    /// volume creating it would put the tier on the ephemeral layer underneath. Recovery: make the path usable (mount, permissions, space), or
    /// remove `disk_path` to take the node's default placement, which degrades loudly instead.
    public record ConfiguredDiskPathUnopenable(String instance, String diskPath, Cause cause) implements Cause {
        @Override
        public String message() {
            return describe(cause.message());
        }

        @Override
        public String clientMessage() {
            return describe(cause.clientMessage());
        }

        private String describe(String reason) {
            return "[storage." + instance
                 + "] disk_path = '" + diskPath
                 + "' cannot be opened (" + reason
                 + "); refusing to boot without the disk tier the operator asked for. Fix the mount or permissions,"
                 + " or remove disk_path to take the node's default placement";
        }
    }

    /// A0b: the cut a memory tier took to fit the heap budget.
    record MemoryClamp(long configuredBytes, long effectiveBytes, long heapBytes) {}

    /// A0b: the share of the maximum heap that the memory tiers of ALL instances may take together. A guess, marked as
    /// one: memory tiers are caches, and the heap also holds the DHT's RAM copies, stream rings, KV state and the slices.
    static final double MEMORY_TIER_HEAP_FRACTION = 0.25;
    /// A0b: no memory tier is cut below this, so a tiny heap cannot leave an instance with a tier that refuses every block.
    static final long MIN_MEMORY_TIER_BYTES = 1024L * 1024;

    /// A0b: the instances whose memory tier must shrink for the sum of all of them (and `reservedBytes`, the streams' fixed hot
    /// ring) to fit in [#MEMORY_TIER_HEAP_FRACTION] of `heapBytes`. Empty when everything fits. The cut is proportional to what
    /// each instance asked for, so a small tier is not starved to feed a large one.
    static Map<String, MemoryClamp> memoryClamps(Map<String, StorageConfig> effective,
                                                 long reservedBytes,
                                                 long heapBytes) {
        var budget = Math.max(0L, (long)(heapBytes * MEMORY_TIER_HEAP_FRACTION) - reservedBytes);
        var requested = effective.values().stream().mapToLong(StorageConfig::memoryMaxBytes).sum();

        return requested <= budget
               ? Map.of()
               : proportionalClamps(effective, budget, requested, heapBytes);
    }

    private static Map<String, MemoryClamp> proportionalClamps(Map<String, StorageConfig> effective,
                                                               long budget,
                                                               long requested,
                                                               long heapBytes) {
        var clamps = new LinkedHashMap<String, MemoryClamp>();

        effective.forEach((name, config) -> clamps.put(name,
                                                       new MemoryClamp(config.memoryMaxBytes(),
                                                                       Math.max(MIN_MEMORY_TIER_BYTES,
                                                                                (long)((double) config.memoryMaxBytes() * budget / requested)),
                                                                       heapBytes)));

        return clamps.entrySet()
                     .stream()
                     .filter(entry -> entry.getValue()
                                           .effectiveBytes() < entry.getValue()
                                                                    .configuredBytes())
                     .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Unit reportClamp(DegradeReporter degrade, MemoryClamp clamp) {
        degrade.degraded(OperatorWarningCode.STORAGE_MEMORY_TIER_CLAMPED,
                         "Memory tier of {} bytes exceeds this node's budget; cut to {} bytes ({}% of the {}-byte maximum heap is shared by all instances)",
                         clamp.configuredBytes(),
                         clamp.effectiveBytes(),
                         (int)(MEMORY_TIER_HEAP_FRACTION * 100),
                         clamp.heapBytes());

        return unit();
    }

    /// A0b: hands every instance's degrade reporter the node's operator-warning sink. Storage is built before the node's event
    /// aggregator exists, so a condition raised during the build is offered to the sink here, once.
    public static Unit bindOperatorWarnings(Map<String, StorageSetup> setups, OperatorWarningSink sink) {
        setups.values().forEach(setup -> setup.degrade()
                                              .bind(sink));

        return unit();
    }

    /// A0b: the readiness gate of every instance learns that consensus is synced when the node reports ready.
    /// Called from the same ready signal that activates maintenance, which is reached only after every DHT-backed instance was
    /// admitted. The ready signal can fire again, so only a gate that has loaded its snapshot and not yet synced is signalled.
    public static Unit signalConsensusSynced(Map<String, StorageSetup> setups) {
        setups.values()
              .stream()
              .map(StorageSetup::readinessGate)
              .filter(gate -> gate.state() == ReadinessState.SNAPSHOT_LOADED)
              .forEach(StorageReadinessGate::consensusSynced);

        return unit();
    }

    /// #858 BLOCKING #3 (unchanged from #253): the no-keyring branch checks
    /// [EncryptingStorageTier#refuseIfEncryptedWithoutKeyring] before reaching the bare-disk-tier
    /// branch -- silently handing back framed `AEC1...` bytes as plaintext would otherwise be
    /// possible if `diskPath` was previously encrypted (marker present) and this boot supplies no
    /// keyring for it. The DHT-side counterpart of that same guard ([#requireOwnMode])
    /// no longer runs HERE (#858) -- [#maybeEncryptDht] only builds the (gated) tier and its
    /// [#EncryptionMarkerCheck]; the actual marker read/refuse runs post-formation, in `AetherNode.start()`.
    private static Result<TierBuild> buildTierList(String name,
                                                   MemoryTier memoryTier,
                                                   LocalDiskTier diskTier,
                                                   Path diskPath,
                                                   TierBuild.SharedBuild shared,
                                                   Option<EncryptionKeyring> keyring) {
        return keyring.fold(() -> EncryptingStorageTier.refuseIfEncryptedWithoutKeyring(diskPath, name).map(_ -> withSharedTier(shared,
                                                                                                                                List.of(memoryTier,
                                                                                                                                        diskTier))),
                            ring -> EncryptingStorageTier.armLocalDisk(diskTier, diskPath, ring).map(armed -> withSharedTier(shared,
                                                                                                                             List.of(memoryTier,
                                                                                                                                     armed.tier()),
                                                                                                                             Option.some(armed))));
    }

    private static TierBuild withSharedTier(TierBuild.SharedBuild sharedBuild, List<StorageTier> baseTiers) {
        return withSharedTier(sharedBuild, baseTiers, Option.empty());
    }

    private static TierBuild withSharedTier(TierBuild.SharedBuild sharedBuild,
                                            List<StorageTier> baseTiers,
                                            Option<EncryptingStorageTier.ArmedLocalDisk> armedDisk) {
        var tiers = sharedBuild.tier().map(shared -> appended(baseTiers, shared)).or(baseTiers);

        return new TierBuild(tiers, sharedBuild.markerCheck(), armedDisk, sharedBuild.pendingMarker());
    }

    private static List<StorageTier> appended(List<StorageTier> baseTiers, StorageTier last) {
        var all = new ArrayList<>(baseTiers);

        all.add(last);

        return List.copyOf(all);
    }

    private static Result<StorageSetup> assembleSetup(String name,
                                                      List<StorageTier> tiers,
                                                      StorageConfig config,
                                                      String nodeId,
                                                      Option<EncryptionMarkerCheck> dhtMarkerCheck,
                                                      DegradeReporter degrade) {
        return AnchorRetention.anchorRetention(config.anchorRetention()).flatMap(anchorRetention -> assembleSetup(name,
                                                                                                                  tiers,
                                                                                                                  config,
                                                                                                                  nodeId,
                                                                                                                  dhtMarkerCheck,
                                                                                                                  degrade,
                                                                                                                  anchorRetention));
    }

    private static Result<StorageSetup> assembleSetup(String name,
                                                      List<StorageTier> tiers,
                                                      StorageConfig config,
                                                      String nodeId,
                                                      Option<EncryptionMarkerCheck> dhtMarkerCheck,
                                                      DegradeReporter degrade,
                                                      AnchorRetention anchorRetention) {
        var metadataStore = MetadataStore.inMemoryMetadataStore(name);
        // The prefetch manager needs the instance, and the instance must tell the manager of every read hit: the
        // listener reaches the manager through a holder bound once both exist.
        var prefetchHolder = new AtomicReference<>(PrefetchManager.NOOP);

        tiers.forEach(tier -> tier.reportTo(degrade));
        var instance = StorageInstance.storageInstance(name,
                                                       tiers,
                                                       metadataStore,
                                                       WritePolicy.WRITE_THROUGH,
                                                       none(),
                                                       AppendLog.TornTailSink.logOnly(),
                                                       id -> prefetchHolder.get()
                                                                           .recordAccess(id),
                                                       config.maxBlockBytes(),
                                                       anchorRetention);

        instance.reportTo(degrade);
        var prefetchManager = prefetchManagerFor(config, instance);

        prefetchHolder.set(prefetchManager);
        var snapshotConfig = buildSnapshotConfig(config, nodeId).withVolumeSentinel(volumeSentinel(tiers,
                                                                                                   Path.of(config.snapshotPath())));
        var snapshotManager = SnapshotManager.snapshotManager(metadataStore, snapshotConfig, degrade);
        var readinessGate = StorageReadinessGate.storageReadinessGate();
        var demotionManager = DemotionManager.demotionManager(tiers,
                                                              metadataStore,
                                                              DemotionConfig.demotionConfig(),
                                                              degrade);
        var garbageCollector = StorageGarbageCollector.storageGarbageCollector(instance,
                                                                               metadataStore,
                                                                               GarbageCollectorConfig.garbageCollectorConfig());
        var promotionManager = promotionManagerFor(config, tiers, metadataStore);

        return guardVolume(tiers,
                           Path.of(config.snapshotPath()),
                           degrade).flatMap(_ -> restoreAndSignalReady(name,
                                                                       snapshotManager,
                                                                       metadataStore,
                                                                       readinessGate))
                          .map(_ -> {
                                   log.info("Storage '{}' created: {} tier(s), snapshot path={}",
                                            name,
                                            tiers.size(),
                                            config.snapshotPath());

                                   return new StorageSetup(name,
                                                           instance,
                                                           snapshotManager,
                                                           readinessGate,
                                                           metadataStore,
                                                           demotionManager,
                                                           garbageCollector,
                                                           dhtMarkerCheck,
                                                           Option.empty(),
                                                           promotionManager,
                                                           prefetchManager,
                                                           degrade);
                               });
    }

    /// The `streams` collector is activated when the instance is built, so a failure here is the only report the operator gets: ONE
    /// operator warning for the instance, and no recovery, because nothing activates it again.
    static Result<Unit> activateStreamsCollector(StorageGarbageCollector collector, DegradeReporter degrade) {
        return collector.activate()
                        .onFailure(cause -> degrade.degraded(OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                                                             "Streams garbage collector could not be activated: {}; its garbage is not reclaimed",
                                                             cause));
    }

    /// A torn tail an append log cuts at open, and a log fail-stopping, are raised as operator warnings for the instance (once each: the
    /// cut is a fact of the boot, and a restart is the only way out of a fail-stop). The log writes its own WARN with every cut, so the sink only emits.
    static AppendLog.TornTailSink tornTailSinkOf(DegradeReporter degrade) {
        return new AppendLog.TornTailSink() {
            @Override
            @Contract
            public void accept(AppendLog.TornTail tail) {
                degrade.degraded(OperatorWarningCode.STORAGE_WAL_TAIL_CUT, "{}", tail.message());
            }

            @Override
            @Contract
            public void failStopped(Path file, Cause cause) {
                degrade.degraded(OperatorWarningCode.STORAGE_WAL_FAIL_STOPPED,
                                 "Append log {} fail-stopped: {}; appends to it are refused until the node restarts",
                                 file,
                                 cause);
            }
        };
    }

    /// `[storage.<name>] promotion` (default on) picks the real manager or the inert one. Built dormant either way:
    /// [#activateNodeMaintenance] starts it once the node reports ready.
    private static PromotionManager promotionManagerFor(StorageConfig config,
                                                        List<StorageTier> tiers,
                                                        MetadataStore metadataStore) {
        return config.promotion()
               ? PromotionManager.promotionManager(tiers, metadataStore, PromotionConfig.promotionConfig())
               : PromotionManager.NOOP;
    }

    /// The real prefetch manager unless the instance switched prefetching off (`[storage.<name>] prefetch = false`).
    /// It starts dormant: the node activates it when it reports ready ([#activatePrefetch]).
    private static PrefetchManager prefetchManagerFor(StorageConfig config, StorageInstance instance) {
        return config.prefetch()
               ? PrefetchManager.prefetchManager(instance,
                                                 PrefetchConfig.prefetchConfig(config.prefetchMaxInFlight()))
               : PrefetchManager.NOOP;
    }

    /// The prefetch managers that are real, by storage instance name -- what the SWIM prefetch channel routes hints
    /// to. An instance with prefetching off (and `streams`, which has none) is absent.
    public static Map<String, PrefetchManager> prefetchManagers(Map<String, StorageSetup> setups) {
        return setups.entrySet()
                     .stream()
                     .filter(StorageFactory::hasRealPrefetch)
                     .collect(Collectors.toMap(Map.Entry::getKey, StorageFactory::prefetchManagerOf));
    }

    private static boolean hasRealPrefetch(Map.Entry<String, StorageSetup> setup) {
        return prefetchManagerOf(setup) != PrefetchManager.NOOP;
    }

    private static PrefetchManager prefetchManagerOf(Map.Entry<String, StorageSetup> setup) {
        return setup.getValue()
                    .prefetchManager();
    }

    /// Wakes every instance's prefetch manager: a node that reports ready starts to gossip hints and act on them.
    public static Unit activatePrefetch(Map<String, StorageSetup> setups) {
        setups.entrySet()
              .stream()
              .filter(StorageFactory::hasRealPrefetch)
              .forEach(entry -> activateOne(entry.getValue()));

        return unit();
    }

    /// Puts them back to sleep when the node stops serving, so a stopping node neither gossips nor starts fetches.
    public static Unit deactivatePrefetch(Map<String, StorageSetup> setups) {
        prefetchManagers(setups).values().forEach(PrefetchManager::deactivate);

        return unit();
    }

    private static void activateOne(StorageSetup setup) {
        setup.prefetchManager()
             .activate()
             .onFailure(cause -> setup.degrade()
                                      .degraded(OperatorWarningCode.STORAGE_PREFETCH_NOT_STARTED,
                                                "Prefetch manager for '{}' could not be activated: {}; reads are served without prefetch hints",
                                                setup.name(),
                                                cause))
             .onSuccess(_ -> setup.degrade()
                                  .recovered(OperatorWarningCode.STORAGE_PREFETCH_NOT_STARTED,
                                             "Prefetch manager for '{}' started",
                                             setup.name()));
    }

    /// #1473: the sentinel for a snapshot directory, present only when the instance's disk tier ARMED
    /// (a [TierLevel#LOCAL_DISK] tier is in `tiers`). It lives in the node state directory
    /// ([#stateDir]: `-Daether.state.dir`, else `AETHER_STATE_DIR`, else `/var/lib/aether`), which is on the
    /// boot filesystem and provisioned by the image -- not under the data root, because the data root can
    /// sit ON the guarded volume (the docker deployment mounts `/data`). It guards only while the state
    /// directory outlives the volume: a separate small volume or bind mount survives container recreation,
    /// the container layer covers restarts only. [#warnIfGuardInactive] says so when both share a filesystem.
    static Option<Path> volumeSentinel(List<StorageTier> tiers, Path snapshotPath) {
        return hasLocalDisk(tiers)
               ? sentinelFor(snapshotPath).option()
               : Option.none();
    }

    static Path stateDir() {
        return Path.of(Option.option(System.getProperty(STATE_DIR_PROPERTY))
                             .orElse(() -> Option.option(System.getenv(STATE_DIR_ENV)))
                             .or(DEFAULT_STATE_DIR));
    }

    private static boolean hasLocalDisk(List<StorageTier> tiers) {
        return tiers.stream()
                    .anyMatch(StorageFactory::isLocalDisk);
    }

    private static boolean isLocalDisk(StorageTier tier) {
        return tier.level() == TierLevel.LOCAL_DISK;
    }

    /// One file per snapshot directory, named by the SHA-256 of its canonical path (so distinct
    /// directories never share a sentinel, whatever characters their names hold) plus its last segment
    /// for the operator's eye.
    static Result<Path> sentinelFor(Path snapshotPath) {
        var canonical = snapshotPath.toAbsolutePath().normalize();

        return BlockId.blockId(canonical.toString().getBytes(StandardCharsets.UTF_8)).map(id -> stateDir().resolve(SENTINEL_DIR)
                                                                                                        .resolve(id.hexString()
                                                                                                                + "-" + readableSuffix(canonical)
                                                                                                                + ".id"));
    }

    private static String readableSuffix(Path canonical) {
        return Option.option(canonical.getFileName())
                     .map(Path::toString)
                     .or("root")
                     .replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /// #1473: a degraded disk tier is the ordinary state wherever `/data` is not writable, and a first boot
    /// on it is fine -- but a sentinel for the same snapshot directory says a volume was written here
    /// before, so the tier missing now is the unmounted volume and the node must not boot empty.
    private static Result<Unit> guardVolume(List<StorageTier> tiers, Path snapshotPath, DegradeReporter degrade) {
        return hasLocalDisk(tiers)
               ? Result.unitResult().onSuccessRun(() -> warnIfGuardInactive(snapshotPath, degrade))
               : sentinelFor(snapshotPath).flatMap(sentinel -> refuseIfPresent(sentinel, snapshotPath));
    }

    /// #1473: a sentinel on the guarded volume's own filesystem is lost with the volume, so the guard cannot
    /// fire. Said once per guarded volume, at boot, naming both paths.
    private static void warnIfGuardInactive(Path snapshotPath, DegradeReporter degrade) {
        var stateDir = stateDir();

        if (onSameFilesystem(stateDir, snapshotPath)) {
            degrade.degraded(OperatorWarningCode.STORAGE_VOLUME_GUARD_INACTIVE,
                             "Unmounted-volume guard is INACTIVE for {}: the state dir {} is on the same filesystem, so the "
                            + "sentinel is lost with the volume. Put the state dir (-Daether.state.dir / AETHER_STATE_DIR) on "
                            + "the boot filesystem or a separate small volume",
                             snapshotPath,
                             stateDir);
        }
    }

    /// Device ids of the nearest existing ancestors; the file stores when the platform has no `unix:dev`.
    static boolean onSameFilesystem(Path first, Path second) {
        return Result.all(deviceOf(first),
                          deviceOf(second))
                     .map(Object::equals)
                     .or(false);
    }

    private static Result<Object> deviceOf(Path path) {
        return nearestExisting(path.toAbsolutePath()).toResult(Causes.cause("No existing ancestor of " + path))
                              .flatMap(existing -> Result.lift(Causes::fromThrowable,
                                                               () -> Files.getAttribute(existing, "unix:dev"))
                                                         .orElse(() -> Result.lift(Causes::fromThrowable,
                                                                                   () -> (Object) Files.getFileStore(existing))));
    }

    private static Result<Unit> refuseIfPresent(Path sentinel, Path snapshotPath) {
        return Files.exists(sentinel)
               ? new SnapshotError.VolumeUnavailable(snapshotPath, sentinel).result()
               : Result.unitResult();
    }

    private static SnapshotConfig buildSnapshotConfig(StorageConfig config, String nodeId) {
        var intervalMillis = parseIntervalMillis(config.snapshotMaxInterval());

        return SnapshotConfig.snapshotConfig(Path.of(config.snapshotPath()),
                                             config.snapshotMutationThreshold(),
                                             intervalMillis,
                                             config.snapshotRetentionCount(),
                                             nodeId);
    }

    /// #1013: readiness is signalled on exactly two of the manager's three outcomes -- a restored
    /// snapshot, or NOTHING on disk (the manager establishes that by looking, not by a failed read).
    /// The third, something on disk that does not restore, used to fall through to the same
    /// `snapshotLoaded()` with only a WARN and an ABSENT "Restored snapshot" line to tell it apart
    /// from a first boot; the node then came up read-ready on empty metadata and replayed its WAL
    /// as if the metadata had never existed. Now it is a boot failure naming the instance, through
    /// the same `Result` path #253 gave a tier that fails to build.
    ///
    /// What the gate does on that path is NOT an observable state: `snapshotLoaded()` is simply
    /// never called, [#assembleSetup] never constructs the `StorageSetup`, `createAll` fails and
    /// `AetherNode` aborts the boot -- so the gate object is discarded with the rest of the
    /// half-built setup. No operator can read it in `LOADING_SNAPSHOT`, because there is no node to
    /// read it from; the refusal itself is the whole operator-visible surface.
    private static Result<Unit> restoreAndSignalReady(String name,
                                                      SnapshotManager snapshotManager,
                                                      MetadataStore metadataStore,
                                                      StorageReadinessGate readinessGate) {
        return snapshotManager.restoreFromLatest()
                              .mapError(cause -> Causes.cause("Storage '" + name
                                                             + "' has a metadata snapshot that does not restore, "
                                                             + "readiness not signalled: " + cause.message(),
                                                              Option.some(cause)))
                              .onSuccess(restored -> restored.onPresent(snapshot -> applySnapshot(name,
                                                                                                  snapshot,
                                                                                                  metadataStore))
                                                             .onEmpty(() -> log.info("No snapshot on disk for '{}': metadata starts empty",
                                                                                     name)))
                              .onSuccessRun(readinessGate::snapshotLoaded)
                              .mapToUnit();
    }

    private static void applySnapshot(String name, MetadataSnapshot snapshot, MetadataStore metadataStore) {
        metadataStore.restoreLifecycles(snapshot.lifecycles());
        metadataStore.restoreRefs(snapshot.refs());
        // #1012: the restored epoch has to reach the store, not just the log line below. The two
        // calls above only INCREMENT a store that starts at zero, so without this the epoch
        // restarted near zero on every boot and `DefaultSnapshotManager` wrote the next snapshot
        // under a file name lower than every retained predecessor. Applied last, because both
        // restore calls bump the epoch themselves.
        metadataStore.restoreEpoch(snapshot.epoch());
        log.info("Restored snapshot for '{}': epoch={}, lifecycles={}, refs={}",
                 name,
                 snapshot.epoch(),
                 snapshot.lifecycles().size(),
                 snapshot.refs().size());
    }

    private static long parseIntervalMillis(String interval) {
        return TimeSpan.timeSpan(interval)
                       .map(TimeSpan::toMillis)
                       .or(60_000L);
    }
}
