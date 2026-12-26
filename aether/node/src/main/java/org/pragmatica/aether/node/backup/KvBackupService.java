// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.regex.Pattern;

import org.pragmatica.aether.node.ClusterIncarnation;
import org.pragmatica.aether.node.backup.BackupWarning.Code;
import org.pragmatica.aether.node.backup.GitBackupRepository.BackupRepositoryError;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.LandingMarkKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.LandingMarkValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupHeader;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Result.success;


/// Change-triggered, leader-only KV backup (#1532).
///
/// **Trigger.** Every KV notification reaches [#onValuePut]/[#onValueRemove] on the applier thread, which
/// does O(1) work: a change to a backed-up key ([BackupEntryCodec#isBackedUp]) — a Remove, or a Put whose
/// value differs from the previous one — marks the backup dirty. Runtime keys never do.
///
/// **Coalescing.** One worker (the single-threaded [Scheduler]) flushes once the store has been quiet for
/// [Timing#quietMillis], and at the latest [Timing#maxDelayMillis] after the first unflushed change, so a
/// burst of changes is one commit and a continuous stream still lands. A flush whose entry section equals
/// the last one written commits nothing: a revision that moved only through runtime keys is not a backup.
///
/// **Leadership.** Only the leader flushes on the debounce. Gaining leadership always runs one flush, so a new
/// leader closes any gap its predecessor left; losing it stops the worker. A graceful stop is the exception: every
/// node that holds the full state flushes, leader or not.
///
/// **Ordering and the lineage gate.** Each document carries `(lineage, incarnation, revision)` from the
/// committed cluster incarnation and the KV committed revision; [BackupDecision] decides against the head
/// already there. Pushes are fast-forward only — a rejected push re-reads the remote and decides again.
///
/// **Git unreachable.** The commit still lands in the local repository, which is the queue: latest state
/// wins, and it only grows when the backed-up state actually changes. Pushes retry on backoff, and one
/// successful push carries every pending commit.
///
/// **Graceful stop.** [#stopFlushed] runs one final flush on the worker before the worker is released, so
/// changes still inside the debounce window reach the backup before the stop completes. EVERY node that holds
/// the full state runs it, leader or not (#2506): a whole-cluster stop demotes the leader as its peers go, and the
/// node that acked a write need not be the leader. Each node decides its own state against the head and pushes
/// fast-forward only, so the head never moves backwards within an incarnation id; a head strictly ahead in the
/// same incarnation already contains this node's state and COVERS it, and a rejected push is decided again until
/// the deadline or the stop, whichever comes first (a second rejection against a head that did not move is permanent: a real
/// race always moves it). A flush that fails, times out or finds the head at a higher incarnation is reported
/// ([Code#BACKUP_STOP_FLUSH_FAILED]) and the stop proceeds. A crash gets no such flush: the backup then trails by
/// up to `maxDelay + quiet` (#1569).
///
/// Guarantee: a write acked at revision `r` is in the head after every member has stopped, gracefully or not, if at
/// least one node that applied `r` completed its stop flush as written, unchanged or covered (a node that crashed
/// contributes nothing and does not stand in the way) [unverified: no crash primitive in Ember]. It rests on a
/// revision being a function of the applied log, so two full-state nodes at one revision hold the same backed-up entries.
///
/// **Warnings** are transition-only ([BackupWarning]).
public final class KvBackupService {
    private static final Logger LOG = LoggerFactory.getLogger(KvBackupService.class);
    private static final String SUBJECT_PREFIX = "kv backup";
    // The identity of a remote with no backup branch yet: two pushers creating it at once is a race like any other.
    private static final String NO_REMOTE_HEAD = "no remote head";
    private static final Cause NO_STOP_FLUSH_MARKER = Causes.cause("no stop-time flush failure is open");

    private static final Cause NOT_LANDED = Causes.cause("No landed backup of this leadership holds an epoch start of the present term for the partition");

    private static final Cause LANDING_NOT_MARKED = Causes.cause("The landed revision of the partition is not marked");

    /// The subject every backup commit carries ([#commitMessage]): `kv backup lineage=… incarnation=… revision=…`.
    private static final Pattern SUBJECT = Pattern.compile("kv backup lineage=(\\S*) incarnation=(\\d+) revision=(\\d+)");

    /// The operator action that resolves a gated backup.
    public static final String DECLARE_GENESIS_COMMAND = "aether backup declare-genesis";

    private final KVStore<AetherKey, AetherValue> kvStore;
    private final BackupEntryCodec codec;
    private final GitBackupRepository repository;
    private final Scheduler scheduler;
    private final LongSupplier clock;
    private final BackupWarning.Sink warnings;
    private final Timing timing;
    private final Runnable onStop;
    private final MarkerCoverageAttestor markerCoverage;
    /// Namespaces whose attestation write failed since the latest landed push (C-ENCB-REATTEST); written from the
    /// attestation's completion thread, drained on the worker's tick.
    private final Set<String> unattested = ConcurrentHashMap.newKeySet();
    private final AtomicLong attestationRetries = new AtomicLong();
    private final LandingMarkCommitter landingMarks;

    /// The marks the last landed document allows ([LandingMarkWriter#landedMarks]): written by the worker, read by [#markLanded] on any thread.
    private final AtomicReference<Map<LandingMarkKey, LandingMarkValue>> landedMarks = new AtomicReference<>(Map.of());

    /// The commit of the marks of the last landed document failed and is due again on the worker's tick.
    private final AtomicBoolean marksDue = new AtomicBoolean(false);
    private final AtomicBoolean leader = new AtomicBoolean(false);
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicBoolean tickScheduled = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    /// Set once the stop-flush marker could not be deleted, so its warning is closed and logged once ([#announceStopFlushRecovery]).
    private final AtomicBoolean stopFlushMarkerKept = new AtomicBoolean(false);
    private final AtomicLong firstDirtyAt = new AtomicLong();
    private final AtomicLong lastDirtyAt = new AtomicLong();
    private final AtomicReference<Status> status = new AtomicReference<>(Status.CURRENT);
    private final AtomicLong pushFailingSince = new AtomicLong(-1);
    private final AtomicLong headAheadSince = new AtomicLong(-1);
    private final AtomicLong retryDelay;
    // Owned by the worker thread only.
    private Option<String> lastWrittenBody = Option.none();
    private boolean pendingPush;
    // The newer head the current head-ahead episode is waiting behind; worker thread only.
    private Option<BackupHeader> aheadHead = Option.none();

    /// One-shot scheduling seam. Production passes a single-threaded executor — every flush runs on it,
    /// which is what makes the worker-owned fields safe; tests pass a manual scheduler.
    @FunctionalInterface
    public interface Scheduler {
        @Contract
        void schedule(Runnable task, long delayMillis);
    }

    /// The encryption-marker coverage seam (O-1219-ENC-B): after a push to a REMOTE landed a capture holding
    /// `EncryptionMarkerKey(ns) = true` and no `EncryptionMarkerCoveredKey(ns)`, the worker hands it `ns` at least once, idempotently, and production
    /// submits `Put(EncryptionMarkerCoveredKey(ns), EncryptionMarkerCoveredValue())`. "Covered" means a remote push holding the
    /// marker capture completed; it does NOT mean that backup is restorable. Unrelated to [#isCovered], which asks whether a
    /// flush outcome left a head containing this node's state.
    @FunctionalInterface
    public interface MarkerCoverageAttestor {
        MarkerCoverageAttestor NONE = _ -> Promise.unitPromise();
        Promise<Unit> attestMarkerCoverage(String namespace);
    }

    /// Commits landing marks in one batch ([LandingMarkWriter#commit]); a failure means that some may be missing.
    @FunctionalInterface
    public interface LandingMarkCommitter {
        LandingMarkCommitter NONE = _ -> Promise.unitPromise();
        Promise<Unit> commit(Map<LandingMarkKey, LandingMarkValue> marks);
    }

    /// `headAheadWarnMillis` bounds how long the head may stay ahead of this leader before it warns: a new
    /// leader whose apply lags its predecessor's last flush catches up in seconds.
    public record Timing(long quietMillis,
                         long maxDelayMillis,
                         long initialRetryMillis,
                         long maxRetryMillis,
                         long pushLagWarnMillis,
                         long headAheadWarnMillis) {
        public static final long DEFAULT_HEAD_AHEAD_WARN_MILLIS = 30_000;

        public static final Timing DEFAULT = new Timing(500,
                                                        5_000,
                                                        1_000,
                                                        60_000,
                                                        60_000,
                                                        DEFAULT_HEAD_AHEAD_WARN_MILLIS);

        public static Timing timing(long quietMillis,
                                    long maxDelayMillis,
                                    long initialRetryMillis,
                                    long maxRetryMillis,
                                    long pushLagWarnMillis) {
            return new Timing(quietMillis,
                              maxDelayMillis,
                              initialRetryMillis,
                              maxRetryMillis,
                              pushLagWarnMillis,
                              DEFAULT_HEAD_AHEAD_WARN_MILLIS);
        }

        public static Timing timing(long quietMillis,
                                    long maxDelayMillis,
                                    long initialRetryMillis,
                                    long maxRetryMillis,
                                    long pushLagWarnMillis,
                                    long headAheadWarnMillis) {
            return new Timing(quietMillis,
                              maxDelayMillis,
                              initialRetryMillis,
                              maxRetryMillis,
                              pushLagWarnMillis,
                              headAheadWarnMillis);
        }
    }

    /// What the backup is doing now, for operators and tests.
    public enum Status {
        CURRENT,
        GATED,
        FORKED,
        HEAD_AHEAD,
        HEAD_UNREADABLE,
        PUSH_FAILING,
        COMMIT_FAILED
    }

    private KvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                            BackupEntryCodec codec,
                            GitBackupRepository repository,
                            Scheduler scheduler,
                            LongSupplier clock,
                            BackupWarning.Sink warnings,
                            Timing timing,
                            Runnable onStop,
                            MarkerCoverageAttestor markerCoverage,
                            LandingMarkCommitter landingMarks) {
        this.kvStore = kvStore;
        this.codec = codec;
        this.repository = repository;
        this.scheduler = scheduler;
        this.clock = clock;
        this.warnings = warnings;
        this.timing = timing;
        this.onStop = onStop;
        this.markerCoverage = markerCoverage;
        this.landingMarks = landingMarks;
        this.retryDelay = new AtomicLong(timing.initialRetryMillis());
    }

    public static KvBackupService kvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                                                  BackupEntryCodec codec,
                                                  GitBackupRepository repository,
                                                  Scheduler scheduler,
                                                  LongSupplier clock,
                                                  BackupWarning.Sink warnings,
                                                  Timing timing) {
        return new KvBackupService(kvStore,
                                   codec,
                                   repository,
                                   scheduler,
                                   clock,
                                   warnings,
                                   timing,
                                   KvBackupService::nothingToRelease,
                                   MarkerCoverageAttestor.NONE,
                                   LandingMarkCommitter.NONE);
    }

    /// The production service: its own single-threaded worker (so a slow or hung git never delays another
    /// component), a monotonic clock (every bound here is a duration, which a wall-clock step would make
    /// fire early or never), the node's warning sink, default timing. [#stop] shuts the worker down.
    public static KvBackupService kvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                                                  BackupEntryCodec codec,
                                                  GitBackupRepository repository,
                                                  BackupWarning.Sink warnings) {
        return kvBackupService(kvStore,
                               codec,
                               repository,
                               warnings,
                               MarkerCoverageAttestor.NONE,
                               LandingMarkCommitter.NONE);
    }

    /// The production service that also attests encryption-marker coverage through `markerCoverage` after each
    /// remote push of a capture holding a `true` marker (see [MarkerCoverageAttestor]), and commits landing marks through
    /// `landingMarks` after each landing in the remote (see [#landed]).
    public static KvBackupService kvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                                                  BackupEntryCodec codec,
                                                  GitBackupRepository repository,
                                                  BackupWarning.Sink warnings,
                                                  MarkerCoverageAttestor markerCoverage,
                                                  LandingMarkCommitter landingMarks) {
        var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                                                                      .name("kv-backup")
                                                                      .daemon(true)
                                                                      .factory());

        return new KvBackupService(kvStore,
                                   codec,
                                   repository,
                                   (task, delay) -> worker.schedule(task, delay, TimeUnit.MILLISECONDS),
                                   KvBackupService::monotonicMillis,
                                   warnings,
                                   Timing.DEFAULT,
                                   worker::shutdownNow,
                                   markerCoverage,
                                   landingMarks);
    }

    /// A service with a caller-supplied release action, so a test can hold [#stop] at a latch.
    static KvBackupService kvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                                           BackupEntryCodec codec,
                                           GitBackupRepository repository,
                                           Scheduler scheduler,
                                           LongSupplier clock,
                                           BackupWarning.Sink warnings,
                                           Timing timing,
                                           Runnable onStop) {
        return kvBackupService(kvStore,
                               codec,
                               repository,
                               scheduler,
                               clock,
                               warnings,
                               timing,
                               onStop,
                               MarkerCoverageAttestor.NONE);
    }

    /// A service with a caller-supplied release action and marker-coverage seam, so a test can observe each attestation.
    static KvBackupService kvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                                           BackupEntryCodec codec,
                                           GitBackupRepository repository,
                                           Scheduler scheduler,
                                           LongSupplier clock,
                                           BackupWarning.Sink warnings,
                                           Timing timing,
                                           Runnable onStop,
                                           MarkerCoverageAttestor markerCoverage) {
        return kvBackupService(kvStore,
                               codec,
                               repository,
                               scheduler,
                               clock,
                               warnings,
                               timing,
                               onStop,
                               markerCoverage,
                               LandingMarkCommitter.NONE);
    }

    /// A service with every seam supplied by the caller, so a test can observe each batch of landing marks.
    static KvBackupService kvBackupService(KVStore<AetherKey, AetherValue> kvStore,
                                           BackupEntryCodec codec,
                                           GitBackupRepository repository,
                                           Scheduler scheduler,
                                           LongSupplier clock,
                                           BackupWarning.Sink warnings,
                                           Timing timing,
                                           Runnable onStop,
                                           MarkerCoverageAttestor markerCoverage,
                                           LandingMarkCommitter landingMarks) {
        return new KvBackupService(kvStore,
                                   codec,
                                   repository,
                                   scheduler,
                                   clock,
                                   warnings,
                                   timing,
                                   onStop,
                                   markerCoverage,
                                   landingMarks);
    }

    @Contract
    private static void nothingToRelease() {}

    private static long monotonicMillis() {
        return System.nanoTime() / 1_000_000;
    }

    /// Stop flushing and release the worker. A node that stopped must not keep writing backups: when this returns, no git of the backup is running
    /// and none can start (#2924). The service is marked stopped FIRST (a git refused by the closed repository is then never read as a failing
    /// repository), then the repository is closed to git (a spawn is refused from then on, and one already started is handed back), then the worker is
    /// released, then the git trees in flight are frozen and killed, within the repository's own command bound. A tree that is not dead by then is
    /// reported: logged at WARN and raised as [Code#BACKUP_STOP_FLUSH_FAILED] (a push may still land after the stop), never passed off as a clean stop.
    /// Guarantee earned: no backup git starts after the close; a push that was already in flight is dead at the return unless the report says
    /// otherwise. Recovery: the next flush of this backup closes the warning.
    @Contract
    public void stop() {
        stopWithin(repository.timeout().millis());
    }

    @Contract
    void stopWithin(long boundMillis) {
        stopped.set(true);
        leader.set(false);
        var inFlight = repository.halt();

        onStop.run();
        if (!repository.reap(inFlight, boundMillis)) {
            reportLiveGit(boundMillis);
        }
    }

    /// FER (the stop goes ahead): a git that outlives its kill bound cannot hold the node's shutdown. Guarantee earned: the stop completes within the
    /// bound and says that a push may still land late.
    @Contract
    private void reportLiveGit(long boundMillis) {
        LOG.warn("KV backup stop: a git process of the backup push was still alive {} ms after the stop; a push may still land",
                 boundMillis);
        absorbStopFlushFailure(Causes.cause("a git process of the backup push was still running " + boundMillis
                                           + " ms after the stop, so a push may land after it"));
    }

    /// Whether a node holds the full backed-up state. A worker holds the metadata projection or, under the live replica feed, a replica
    /// without the cluster configuration (`ReplicaFilter`), so its snapshot at a given revision is a strict subset of a core's: it must never write.
    public enum Replica {
        FULL,
        PARTIAL
    }

    /// A graceful stop of a full-state node ([#stopFlushed(TimeSpan, Replica)]).
    public Promise<Unit> stopFlushed(TimeSpan deadline) {
        return stopFlushed(deadline, Replica.FULL);
    }

    /// A graceful stop: flush what the debounce is still holding, then [#stop]. Every node with the full state runs one
    /// bounded flush of its own state, whether or not it leads (see the class comment); a [Replica#PARTIAL] node has no
    /// authority over the backup and only stops. A flush that fails or overruns is reported as
    /// [Code#BACKUP_STOP_FLUSH_FAILED] and logged, and the stop proceeds all the same: a backup that cannot be reached must
    /// not hold a node's shutdown.
    ///
    /// FER: the stop is not undone by a lost flush — the node is going down either way. Guarantee earned: stop
    /// always completes within `deadline` plus the stop itself; the backup then trails by the unflushed window,
    /// which the warning says. Mechanism: a single bounded attempt on the worker, no retry beyond the re-decide after a
    /// rejected push (the node is stopping).
    public Promise<Unit> stopFlushed(TimeSpan deadline, Replica replica) {
        return stopped.get()
               ? Promise.unitPromise()
               : flushBounded(deadline, replica).flatMap(this::stopAfterFlush);
    }

    /// The stop runs INSIDE the transformation, so the promise [#stopFlushed] returns is resolved only once the service is stopped: a
    /// reader of that promise (`await`, `isResolved`) never sees it resolved with the stop still pending (an `onResultRun` action runs after
    /// the result is visible). The flush cannot fail here ([#boundedFlush] absorbs its failure), so the stop runs on every path.
    ///
    /// #4276: the stop runs on a thread of its own, never on the caller's. It reaps the git trees in flight synchronously, up to the repository's own
    /// command bound (60 s), and a transformation chained on a promise that is already resolved runs at once on the chaining thread: a flush that beat
    /// the caller, or a partial replica's (resolved at once), ran the whole reap inside [#stopFlushed], before the caller could bound its wait.
    private Promise<Unit> stopAfterFlush(Unit flushed) {
        return Promise.async(this::stop);
    }

    private Promise<Unit> flushBounded(TimeSpan deadline, Replica replica) {
        return replica == Replica.FULL
               ? boundedFlush(deadline,
                              clock.getAsLong() + deadline.millis())
               : skipPartialReplica();
    }

    /// `deadlineAt` is fixed when the stop is requested, not when the worker gets to it: the worker's re-deciding and the caller's timeout end together.
    private Promise<Unit> boundedFlush(TimeSpan deadline, long deadlineAt) {
        return onWorker(() -> flushForStop(deadlineAt)).timeout(deadline)
                       .recover(this::absorbStopFlushFailure);
    }

    /// A role exclusion, not a skipped flush: a partial replica never had authority over the backup, so this is a log line, not a warning.
    private Promise<Unit> skipPartialReplica() {
        return Promise.unitPromise().onSuccessRun(() -> LOG.info("KV backup stop flush not run: this node holds a partial replica (a worker), which has no authority over the backup"));
    }

    /// One pass of this node's own state, whether or not it leads and whether or not the debounce had fired; a clean backup
    /// (nothing changed since the last write, nothing queued for push) ends in `UNCHANGED`. Worker thread only.
    private Result<Unit> flushForStop(long deadlineAt) {
        return stopPasses(deadlineAt).onFailure(this::onCommitFailure)
                         .flatMap(this::settleUnlessCovered);
    }

    /// Deciding again after a rejected push is a loop, not a recursion: each pass is one attempt, and the loop ends on a landed or failed push, on the
    /// deadline and on the stop (the worker is also interrupted by it). A rejection against the same remote head as the one before is permanent, since
    /// a real race always moves the head; its outcome is the push failure with git's own words.
    private Result<Outcome> stopPasses(long deadlineAt) {
        return Stream.iterate(Pass.pass(attemptFlush(1),
                                        Option.none()),
                              previous -> Pass.pass(attemptFlush(1),
                                                    previous.rejectedAgainst()))
                     .dropWhile(pass -> redecides(pass, deadlineAt))
                     .findFirst()
                     .map(Pass::attempt)
                     .orElseGet(() -> success(Outcome.PUSH_FAILED));
    }

    private boolean redecides(Pass pass, long deadlineAt) {
        return pass.rejectedAgainst()
                   .isPresent()
               && !stopped.get()
               && clock.getAsLong() < deadlineAt;
    }

    /// One attempt of the stop path, and the remote head it was rejected against, when it was.
    private record Pass(Result<Outcome> attempt, Option<String> rejectedAgainst) {
        static Pass pass(Result<Outcome> attempt, Option<String> previous) {
            var rejectedAt = attempt.option().flatMap(Outcome::rejectedAt);

            return rejectedAt.isPresent() && rejectedAt.equals(previous)
                   ? new Pass(attempt.map(Outcome::permanent), Option.none())
                   : new Pass(attempt, rejectedAt);
        }
    }

    private Result<Unit> settleUnlessCovered(Outcome outcome) {
        return isCovered(outcome)
               ? Result.unitResult()
               : Result.success(outcome)
                       .onSuccess(this::settle)
                       .flatMap(KvBackupService::landed);
    }

    /// A head strictly ahead within this node's own incarnation (same lineage, and not a fork, so the same incarnation id)
    /// contains this node's state; a head at a higher incarnation is another life of the lineage and does not.
    private static boolean isCovered(Outcome outcome) {
        return outcome.kind() == OutcomeKind.STALE && Option.all(outcome.head(),
                                                                 outcome.ours())
                                                            .map(KvBackupService::sameIncarnation)
                                                            .or(false);
    }

    private static boolean sameIncarnation(BackupHeader head, BackupHeader ours) {
        return head.incarnation() == ours.incarnation();
    }

    private static Result<Unit> landed(Outcome outcome) {
        return switch (outcome.kind()) {
            case WRITTEN, UNCHANGED, AWAITING_GENESIS -> Result.unitResult();
            default -> StopFlushIncomplete.FACTORY.apply(outcome.kind(),
                                                         outcome.detail().map(text -> ": " + text).or("")).result();
        };
    }

    /// FER (the stop goes ahead): the report is made INSIDE the recovery, so the stop cannot complete before the operator has been told.
    /// The failure is also written to a marker beside the repository, which is how a LATER process knows the warning is open and closes it
    /// ([#announceStopFlushRecovery]). A marker that cannot be written leaves the warning without its recovery event (logged); that is
    /// the absorbed failure, and the guarantee earned is that the stop and the warning are never held up by it.
    private Unit absorbStopFlushFailure(Cause cause) {
        FileOps.writeString(stopFlushMarker(),
                            cause.message())
               .onFailure(failure -> LOG.warn("Stop-time flush failure marker not written, its recovery event will not fire: {}",
                                              failure.message()));
        warnings.emit(BackupWarning.backupWarning(Code.BACKUP_STOP_FLUSH_FAILED,
                                                  "the KV backup could not be flushed before this node stopped: ",
                                                  cause,
                                                  "; cluster-state changes from the last " + (timing.maxDelayMillis() + timing.quietMillis())
                                                 + " ms may be missing from the backup, so a whole-cluster restart restores from"
                                                 + " before them. Check the backup repository and remote"));

        return Unit.unit();
    }

    /// Beside the repository directory, not inside it: the repository is git's, and a stray file there is a dirty tree.
    private Path stopFlushMarker() {
        return repository.dir()
                         .resolveSibling(repository.dir().getFileName() + ".stop-flush-failed");
    }

    /// A flush landed. If the previous stop-time flush of this node had failed (its marker exists), that warning closes now. A marker that
    /// cannot be deleted closes it too, once per process: the backup is current whatever becomes of the marker.
    @Contract
    private void announceStopFlushRecovery() {
        FileOps.deleteIfExists(stopFlushMarker())
               .filter(NO_STOP_FLUSH_MARKER, Boolean::booleanValue)
               .onSuccessRun(this::closeStopFlushWarning)
               .onFailure(this::reportStopFlushMarkerKept);
    }

    private void closeStopFlushWarning() {
        if (!stopFlushMarkerKept.getAndSet(false)) {
            emitStopFlushRecovered();
        }
    }

    private void reportStopFlushMarkerKept(Cause cause) {
        if (cause != NO_STOP_FLUSH_MARKER && stopFlushMarkerKept.compareAndSet(false, true)) {
            LOG.warn("The KV backup is current again, but the marker of the failed stop-time flush was not deleted: {}. The next start of this"
                    + " node announces the recovery again; delete the marker by hand",
                     cause.message());
            emitStopFlushRecovered();
        }
    }

    private void emitStopFlushRecovered() {
        warnings.emit(BackupWarning.backupWarning(Code.BACKUP_STOP_FLUSH_RECOVERED,
                                                  "the KV backup was flushed again after a failed stop-time flush"));
    }

    /// The flush ran but its state did not reach the backup (head ahead, gated, forked, unreadable, push failed).
    record StopFlushIncomplete(OutcomeKind outcome, String detail, String message) implements Cause {
        static final Fn2<StopFlushIncomplete, OutcomeKind, String> FACTORY = Causes.forTwoValues("the final flush ended as %s%s",
                                                                                                 StopFlushIncomplete::new);

        /// `detail` can quote a git run that threw (#4109): an event names the outcome only, the node log carries the whole message.
        @Override
        public String clientMessage() {
            return "the final flush ended as " + outcome;
        }
    }

    public Status status() {
        return status.get();
    }

    public GitBackupRepository repository() {
        return repository;
    }

    /// How many times the tick has re-submitted a marker-coverage attestation whose write failed (C-ENCB-REATTEST).
    public long attestationRetries() {
        return attestationRetries.get();
    }

    /// Run `task` on the backup worker — every git operation on this repository runs there, so a
    /// declaration never races a flush on the same working tree.
    <T> Promise<T> onWorker(Supplier<Result<T>> task) {
        var promise = Promise.<T> promise();

        scheduler.schedule(() -> promise.resolve(task.get()),
                           0);

        return promise;
    }

    /// Commit the operator's genesis declaration beside the backup (on top of the remote head, as a
    /// fast-forward) and push it; then flush at once so the gate lifts. Worker thread only.
    Result<Unit> publishDeclaration(BackupDecision.Declaration declaration) {
        return repository.prepare()
                         .flatMap(_ -> readHead())
                         .flatMap(this::alignWithRemote)
                         .flatMap(_ -> commitDeclarationUnlessPresent(declaration))
                         .flatMap(_ -> pushDeclaration())
                         .onSuccess(_ -> afterDeclaration());
    }

    /// A re-run after a failed push finds its declaration already committed locally: commit nothing then
    /// (git refuses an empty commit) and let the push carry the earlier one.
    private Result<Unit> commitDeclarationUnlessPresent(BackupDecision.Declaration declaration) {
        return localText(GitBackupRepository.DECLARATION).flatMap(present -> present.equals(Option.some(declaration.render()))
                                                                             ? Result.unitResult()
                                                                             : repository.commitFile(GitBackupRepository.DECLARATION,
                                                                                                     declaration.render(),
                                                                                                     "declare genesis " + declaration.render()
                                                                                                                                     .strip()));
    }

    /// The declaration committed in the local repository, if any. Worker thread only.
    Result<Option<BackupDecision.Declaration>> localDeclaration() {
        return repository.prepare()
                         .flatMap(_ -> localText(GitBackupRepository.DECLARATION))
                         .map(KvBackupService::parseDeclaration);
    }

    /// `path` as committed at the local branch's head, three-valued (#3464): absent when the local branch does not exist yet or its head holds no
    /// such file; a failure when git could not say (the flush then retries, changing nothing). Never "absent" for a read git did not answer.
    private Result<Option<String>> localText(String path) {
        return GitBackupRepository.found(repository.readLocalBranch()).flatMap(branch -> branch.fold(() -> success(Option.<String> none()),
                                                                                                     _ -> remoteText("HEAD",
                                                                                                                     path)));
    }

    /// `path` as committed at `ref`, a ref known to exist (the fetched remote head, or `HEAD` once [#localText] found the local branch): absent
    /// when that commit's tree does not list it, a failure when git could not say or could not show it (#3464).
    private Result<Option<String>> remoteText(String ref, String path) {
        return GitBackupRepository.found(repository.readPath(ref, path)).flatMap(listed -> listed.fold(() -> success(Option.<String> none()),
                                                                                                       _ -> GitBackupRepository.required(repository.readFile(ref,
                                                                                                                                                             path)).map(Option::some)));
    }

    private Result<Unit> pushDeclaration() {
        return repository.hasRemote()
               ? repository.push()
               : Result.unitResult();
    }

    @Contract
    private void afterDeclaration() {
        lastWrittenBody = Option.none();
        markUrgent();
    }

    /// The head as this service would judge against it. Worker thread only.
    Result<Option<BackupHeader>> currentHead() {
        return repository.prepare()
                         .flatMap(_ -> readHead())
                         .flatMap(this::decodeHead);
    }

    private Result<Option<BackupHeader>> decodeHead(Head head) {
        return head.document()
                   .map(text -> codec.decode(text)
                                     .map(document -> Option.some(document.header())))
                   .or(() -> success(Option.none()));
    }

    boolean isLeader() {
        return leader.get();
    }

    KVStore<AetherKey, AetherValue> kvStore() {
        return kvStore;
    }

    BackupEntryCodec codec() {
        return codec;
    }

    /// The incarnation floor for `lineageId`: the highest incarnation the backup's history records for it,
    /// never below `floor`. Both paths that move the incarnation off the successor step clear it — a
    /// restore (#1533) and `declare-genesis` (#1532) — so neither reuses an incarnation this backup has
    /// already recorded for the lineage. Worker thread only.
    Result<Long> highestRecordedForLineage(String lineageId, long floor) {
        return repository.restoreRef()
                         .flatMap(ref -> ref.map(present -> highestRecorded(present, lineageId, floor))
                                            .or(() -> success(floor)));
    }

    /// As [#highestRecordedForLineage], over the history reachable from `ref`. Read from the commit subjects
    /// this service writes ([#commitMessage]); a backup commit whose subject is not in that form is decoded
    /// from its document instead, so it is never silently left out.
    Result<Long> highestRecorded(String ref, String lineageId, long floor) {
        return GitBackupRepository.required(repository.readHistory(ref))
                                  .flatMap(lines -> Result.allOf(lines.stream().map(this::recordedHeader).toList()))
                                  .map(headers -> headers.stream()
                                                         .flatMap(Option::stream)
                                                         .filter(recorded -> recorded.lineageId()
                                                                                     .equals(lineageId))
                                                         .mapToLong(BackupHeader::incarnation)
                                                         .reduce(floor, Math::max));
    }

    /// `<sha> <subject>` → the header that commit recorded, absent for a commit that is not a backup.
    private Result<Option<BackupHeader>> recordedHeader(String line) {
        var separator = line.indexOf(' ');
        var commit = separator < 0
                     ? line
                     : line.substring(0, separator);
        var subject = separator < 0
                      ? ""
                      : line.substring(separator + 1);
        var matcher = SUBJECT.matcher(subject);

        if (matcher.matches()) {
            // The subject names no incarnation id; the floor reads only lineage and incarnation.
            return success(Option.some(BackupHeader.backupHeader(matcher.group(1),
                                                                 Long.parseLong(matcher.group(2)),
                                                                 "",
                                                                 Long.parseLong(matcher.group(3)))));
        }

        return subject.startsWith(SUBJECT_PREFIX)
               ? GitBackupRepository.required(repository.readFile(commit, GitBackupRepository.FILE))
                                    .flatMap(codec::decode)
                                    .map(document -> Option.some(document.header()))
               : success(Option.none());
    }

    // --- triggers (applier / router threads) ---
    @Contract
    public void onValuePut(ValuePut<?, ?> put) {
        if (isBackedUp(put.cause().key()) && !put.oldValue().equals(Option.some(put.cause().value()))) {
            markChanged(put.cause().key());
        }
    }

    /// An incarnation change skips the debounce: it is flushed at once, so the first commit of a new
    /// incarnation is the one that records it. That narrows — it does not close — the window in which
    /// an incarnation runs without any backup recording it, which is the residual a restore's floor
    /// cannot see (`ClusterIncarnation.restoring`) `[unverified]`.
    @Contract
    private void markChanged(Object key) {
        if (key instanceof ClusterIncarnationKey) {
            markUrgent();
        } else {
            markDirty();
        }
    }

    @Contract
    private void markUrgent() {
        var now = clock.getAsLong();

        dirty.set(true);
        lastDirtyAt.set(now - timing.quietMillis());
        firstDirtyAt.set(now - timing.maxDelayMillis());
        if (leader.get()) {
            // Scheduled even when a debounced tick is pending: the extra tick flushes now, and the
            // pending one then finds nothing dirty.
            scheduler.schedule(this::tick, 0);
        }
    }

    @Contract
    public void onValueRemove(ValueRemove<?, ?> remove) {
        if (isBackedUp(remove.cause().key()) && remove.value().isPresent()) {
            markDirty();
        }
    }

    @Contract
    public void onLeaderChange(LeaderNotification.LeaderChange change) {
        if (change.localNodeIsLeader()) {
            if (leader.compareAndSet(false, true)) {
                // A new leader always flushes once: it closes any gap its predecessor left.
                scheduler.schedule(this::resetForNewLeadership, 0);
                markDirty();
            }
        } else {
            leader.set(false);
        }
    }

    private static boolean isBackedUp(Object key) {
        return key instanceof AetherKey aetherKey && BackupEntryCodec.isBackedUp(aetherKey);
    }

    @Contract
    private void markDirty() {
        var now = clock.getAsLong();

        lastDirtyAt.set(now);
        if (dirty.compareAndSet(false, true)) {
            firstDirtyAt.set(now);
        }

        if (leader.get() && tickScheduled.compareAndSet(false, true)) {
            scheduler.schedule(this::tick, timing.quietMillis());
        }
    }

    // --- worker ---
    @Contract
    private void resetForNewLeadership() {
        lastWrittenBody = Option.none();
        pendingPush = true;
        landedMarks.set(Map.of());
        marksDue.set(false);
    }

    @Contract
    private void tick() {
        tickScheduled.set(false);
        if (!leader.get()) {
            return;
        }

        retryUnattested();
        retryMarks();
        if (!dirty.get()) {
            return;
        }

        var now = clock.getAsLong();
        var quietAt = lastDirtyAt.get() + timing.quietMillis();
        var capAt = firstDirtyAt.get() + timing.maxDelayMillis();
        var dueAt = Math.min(quietAt, capAt);

        if (now >= dueAt) {
            flush();
        } else if (tickScheduled.compareAndSet(false, true)) {
            scheduler.schedule(this::tick, dueAt - now);
        }
    }

    @Contract
    private void flush() {
        dirty.set(false);
        attemptFlush(2).onSuccess(this::settle).onFailure(this::onCommitFailure);
    }

    /// One pass: read the state, decide against the head, commit locally, push. `pushAttempts` bounds
    /// the re-decide loop after a rejected (raced) push.
    ///
    /// The header's lineage and incarnation come from the captured state's own incarnation entry
    /// ([BackupEntryCodec#headerFor]), so the document can never disagree with itself. A state that has
    /// none yet (genesis pending) is not backed up.
    private Result<Outcome> attemptFlush(int pushAttempts) {
        var captured = capture();
        var header = BackupEntryCodec.headerFor(captured.revision(), captured.entries());

        return header.incarnation() == ClusterIncarnation.NONE
               ? success(Outcome.AWAITING_GENESIS)
               : codec.encode(captured.revision(),
                              captured.entries())
                      .flatMap(document -> writeIfChanged(header, document, captured, pushAttempts));
    }

    /// The committed revision and the entries it produced, read under the store's monitor so neither
    /// can move between the two reads (`KVStore#committedRevision` documents this pairing).
    @SuppressWarnings("SynchronizationOnLocalVariableOrMethodParameter")
    private Captured capture() {
        synchronized (kvStore) {
            return new Captured(kvStore.committedRevision(), kvStore.snapshot());
        }
    }

    private Result<Outcome> writeIfChanged(BackupHeader header, String document, Captured captured, int pushAttempts) {
        var body = header.lineageId() + "\n" + header.incarnation() + "\n" + BackupEntryCodec.entrySection(document);

        if (lastWrittenBody.equals(Option.some(body)) && !pendingPush) {
            return success(unchanged(captured));
        }

        return repository.prepare()
                         .flatMap(_ -> readHead())
                         .flatMap(head -> decideAndWrite(header, document, body, head, captured, pushAttempts));
    }

    /// The head this cluster's state is judged against: the remote's when it is reachable, else the
    /// local repository's (the queue). A remote that cannot be reached is not an absent remote.
    private Result<Head> readHead() {
        return repository.hasRemote()
               ? readRemoteHead()
               : readLocalHead(HeadKind.LOCAL);
    }

    private Result<Head> readRemoteHead() {
        return repository.restoreRef()
                         .fold(_ -> readLocalHead(HeadKind.UNREACHABLE),
                               this::withRemoteDeclaration);
    }

    /// The head at the fetched remote branch `ref`; none (no document, no declaration) when the remote has no such branch yet (a brand-new remote).
    private Result<Head> withRemoteDeclaration(Option<String> ref) {
        return ref.fold(() -> success(Head.head(HeadKind.REMOTE, Option.none(), Option.none())),
                        this::remoteHeadAt);
    }

    private Result<Head> remoteHeadAt(String ref) {
        return Result.all(remoteText(ref, GitBackupRepository.FILE), remoteText(ref, GitBackupRepository.DECLARATION)).map((document, declaration) -> Head.head(HeadKind.REMOTE,
                                                                                                                                                                document,
                                                                                                                                                                parseDeclaration(declaration)));
    }

    private Result<Head> readLocalHead(HeadKind kind) {
        return Result.all(localText(GitBackupRepository.FILE), localText(GitBackupRepository.DECLARATION)).map((document, declaration) -> Head.head(kind,
                                                                                                                                                    document,
                                                                                                                                                    parseDeclaration(declaration)));
    }

    private static Option<BackupDecision.Declaration> parseDeclaration(Option<String> text) {
        return text.flatMap(BackupDecision.Declaration::parse);
    }

    private Result<Outcome> decideAndWrite(BackupHeader header,
                                           String document,
                                           String body,
                                           Head head,
                                           Captured captured,
                                           int pushAttempts) {
        var headHeader = head.document().map(codec::decode);

        if (headHeader.filter(Result::isFailure).isPresent()) {
            return success(Outcome.HEAD_UNREADABLE);
        }

        var existing = headHeader.map(decoded -> decoded.unwrap()
                                                        .header());

        return switch (BackupDecision.decide(header, existing, head.declaration())) {
            case STALE -> success(Outcome.stale(existing.unwrap(), header));
            case GATED -> success(Outcome.gated(existing.unwrap(), header));
            case FORKED -> success(Outcome.forked(existing.unwrap(), header));
            case WRITE -> write(document, body, head, captured, pushAttempts);
        };
    }

    private Result<Outcome> write(String document, String body, Head head, Captured captured, int pushAttempts) {
        return alignWithRemote(head).flatMap(_ -> commitUnlessUnchanged(document))
                              .map(_ -> rememberWritten(body))
                              .flatMap(_ -> pushIfRemote(head, captured, pushAttempts));
    }

    /// Before committing on top of a remote head this repository does not contain, move onto it: the
    /// commit then carries the whole state as one fast-forward. Local commits the remote does not have
    /// are dropped — the new commit supersedes them.
    private Result<Boolean> alignWithRemote(Head head) {
        if (head.kind() != HeadKind.REMOTE || head.document().isEmpty()) {
            return success(true);
        }

        return repository.localContainsRemoteHead()
                         .flatMap(this::resetUnlessContained);
    }

    private Result<Boolean> resetUnlessContained(boolean contained) {
        return contained
               ? success(true)
               : repository.resetToRemoteHead()
                           .map(_ -> true);
    }

    private Result<Boolean> commitUnlessUnchanged(String document) {
        return localText(GitBackupRepository.FILE).flatMap(local -> commitUnlessSame(local, document));
    }

    private Result<Boolean> commitUnlessSame(Option<String> local, String document) {
        return sameState(local, document)
               ? success(false)
               : repository.commit(document,
                                   commitMessage(document))
                           .map(_ -> true);
    }

    private static boolean sameState(Option<String> local, String document) {
        return local.filter(existing -> Objects.equals(firstLines(existing),
                                                       firstLines(document)) && BackupEntryCodec.entrySection(existing).equals(BackupEntryCodec.entrySection(document)))
                    .isPresent();
    }

    /// Lineage and incarnation lines: a different incarnation with the same entries is still a new backup.
    private static String firstLines(String document) {
        return document.lines()
                       .skip(1)
                       .limit(2)
                       .reduce("", String::concat);
    }

    private static String commitMessage(String document) {
        return SUBJECT_PREFIX
             + " " + document.lines()
                             .skip(1)
                             .limit(3)
                             .reduce((left, right) -> left + " " + right)
                             .orElse("");
    }

    private Boolean rememberWritten(String body) {
        lastWrittenBody = Option.some(body);
        pendingPush = repository.hasRemote();

        return true;
    }

    /// Only the push-success arm attests marker coverage: the no-remote arm returns the same `WRITTEN` before any push,
    /// so a hook on the outcome (`settle`) would attest a local commit (O-1219-ENC-B W1).
    private Result<Outcome> pushIfRemote(Head head, Captured captured, int pushAttempts) {
        if (!repository.hasRemote()) {
            return success(Outcome.WRITTEN);
        }

        if (head.kind() == HeadKind.UNREACHABLE) {
            return success(Outcome.PUSH_FAILED);
        }

        if (stopped.get()) {
            // a stopped node writes nothing more: the commit stays queued locally, whatever the worker's interrupt did or did not reach
            return success(Outcome.PUSH_FAILED);
        }

        return repository.push()
                         .fold(cause -> afterPushFailure(cause, pushAttempts),
                               _ -> success(pushed(captured)));
    }

    /// `captured` is exactly what landed: the pushed head carries its entry section (`write` commits it or finds it
    /// already committed), and a rejected push re-captures before it pushes again.
    private Outcome pushed(Captured captured) {
        pendingPush = false;
        // a newer landed push supersedes every pending retry: it attests from its own capture
        unattested.clear();
        attestMarkerCoverage(captured.entries());
        landed(captured);

        return Outcome.WRITTEN;
    }

    /// The state equals the one written last and no push is pending. With a remote that state was pushed, so this is a landing of `captured` too;
    /// without one it is only the local commit.
    private Outcome unchanged(Captured captured) {
        if (repository.hasRemote()) {
            landed(captured);
        }

        return Outcome.UNCHANGED;
    }

    /// A landing: the remote holds the entries of `captured` (#2981). Called only from the push-success arm and from [#unchanged] with a remote,
    /// never on an outcome: the no-remote arm of [#pushIfRemote] returns `WRITTEN` as well. The marks come from `captured`, which the store may have
    /// left behind already.
    ///
    /// An incarnation number without a term allows no mark, and no retry changes that, so nothing is marked. No epoch start can carry such a term
    /// either, so there is nothing a mark could name.
    @Contract
    private void landed(Captured captured) {
        LandingMarkWriter.landedMarks(captured.entries())
                         .onSuccess(this::markLanding)
                         .onFailure(cause -> LOG.warn("No landing marks for this backup: {}",
                                                      cause.message()));
    }

    @Contract
    private void markLanding(Map<LandingMarkKey, LandingMarkValue> landed) {
        landedMarks.set(landed);
        commitMissingMarks();
    }

    /// One batch: the partitions of the last landed document that have no mark, or one of an older term. A higher revision in the same term is
    /// marked only on request ([#markLanded]). A failed batch is retried: the existing tick commits it again from the last
    /// landed document, until it is committed or a newer landing replaces it. Until then a mark is missing, never wrong.
    @Contract
    private void commitMissingMarks() {
        marksDue.set(false);
        landingMarks.commit(LandingMarkWriter.withoutMarkOfTheirTerm(kvStore,
                                                                     landedMarks.get()))
                    .onFailure(this::retryMarksLater);
    }

    @Contract
    private void retryMarksLater(Cause cause) {
        LOG.debug("Landing marks not committed, retrying on the next tick: {}", cause.message());
        marksDue.set(true);
        armRetryTick();
    }

    @Contract
    private void retryMarks() {
        if (marksDue.get()) {
            commitMissingMarks();
        }
    }

    /// Commits the mark of the revision the last landed document of this leadership holds for the partition of `key`, although a mark of the
    /// same term exists already, and answers the committed mark. Nothing is remembered: a revision that has not landed yet needs another
    /// request after its landing, and so does a failed one. Fails when no landed document holds an epoch start of its term for the partition.
    public Promise<LandingMarkValue> markLanded(LandingMarkKey key) {
        return Option.option(landedMarks.get().get(key))
                     .async(NOT_LANDED)
                     .flatMap(landed -> commitRequested(key, landed));
    }

    private Promise<LandingMarkValue> commitRequested(LandingMarkKey key, LandingMarkValue landed) {
        return landingMarks.commit(Map.of(key, landed))
                           .flatMap(_ -> markCovering(key, landed).async(LANDING_NOT_MARKED));
    }

    private Option<LandingMarkValue> markCovering(LandingMarkKey key, LandingMarkValue landed) {
        return LandingMarkWriter.committedMark(kvStore, key).filter(committed -> LandingMarkWriter.covers(committed,
                                                                                                          landed));
    }

    /// Submits one attestation per namespace [#markerNamespacesToAttest] names. A failed submit is retried — FER (degrade
    /// forward, C-ENCB-REATTEST, superseding C-ENC-B-CENSUS Q4's "no retry loop"): the namespace is remembered and the
    /// existing tick re-submits it, idempotently (a plain Put of the same unit value), until it commits or a newer landed
    /// push supersedes it. Until then the gate that reads the attestation stays closed and never opens wrongly.
    @Contract
    private void attestMarkerCoverage(Map<AetherKey, AetherValue> pushedEntries) {
        markerNamespacesToAttest(pushedEntries).forEach(this::attestNamespace);
    }

    @Contract
    private void attestNamespace(String namespace) {
        markerCoverage.attestMarkerCoverage(namespace).onFailure(cause -> retryAttestationLater(namespace, cause));
    }

    /// Remembers `namespace` and arms the existing tick, as [#scheduleRetry] does; no new scheduler. A stopped or
    /// non-leading node arms nothing: the next leader's flush on leadership gain attests from its own push.
    @Contract
    private void retryAttestationLater(String namespace, Cause cause) {
        LOG.debug("Encryption marker coverage of {} not attested, retrying on the next tick: {}",
                  namespace,
                  cause.message());
        unattested.add(namespace);
        armRetryTick();
    }

    @Contract
    private void armRetryTick() {
        if (leader.get() && !stopped.get() && tickScheduled.compareAndSet(false, true)) {
            scheduler.schedule(this::tick, timing.initialRetryMillis());
        }
    }

    @Contract
    private void retryUnattested() {
        List.copyOf(unattested).forEach(this::retryAttestation);
    }

    @Contract
    private void retryAttestation(String namespace) {
        unattested.remove(namespace);
        attestationRetries.incrementAndGet();
        attestNamespace(namespace);
    }

    /// The namespaces a landed push covers: each `EncryptionMarkerKey(ns) = true` in `pushedEntries` whose
    /// `EncryptionMarkerCoveredKey(ns)` is not in the same entries, in namespace order. A `false` marker needs no kept
    /// backup and is never named.
    static List<String> markerNamespacesToAttest(Map<AetherKey, AetherValue> pushedEntries) {
        return pushedEntries.entrySet()
                            .stream()
                            .flatMap(KvBackupService::trueMarkerNamespace)
                            .filter(namespace -> !attested(pushedEntries, namespace))
                            .sorted()
                            .toList();
    }

    private static Stream<String> trueMarkerNamespace(Map.Entry<AetherKey, AetherValue> entry) {
        return entry.getKey() instanceof EncryptionMarkerKey(String namespace) && entry.getValue() instanceof EncryptionMarkerValue(boolean encrypted) && encrypted
               ? Stream.of(namespace)
               : Stream.empty();
    }

    private static boolean attested(Map<AetherKey, AetherValue> pushedEntries, String namespace) {
        return EncryptionMarkerCoveredKey.forNamespace(namespace)
                                         .map(pushedEntries::containsKey)
                                         .or(false);
    }

    /// A rejected push means another writer moved the remote: read it again and decide again. Any other
    /// failure leaves the commit queued locally.
    private Result<Outcome> afterPushFailure(Cause cause, int pushAttempts) {
        if (cause instanceof BackupRepositoryError.PushRejected && pushAttempts > 1) {
            lastWrittenBody = Option.none();

            return attemptFlush(pushAttempts - 1);
        }

        LOG.debug("KV backup push failed: {}", cause.message());

        return pushNotLanded(cause);
    }

    /// A rejection remembers the remote head it was rejected against (the fetched tracking ref is still the one this attempt decided on), so a caller
    /// that decides again can tell a race, which moves the head, from a refusal that repeats against the same one. A remote that had no backup branch
    /// when it was read has no tracking ref: its identity is [#NO_REMOTE_HEAD]. A tracking ref git cannot read fails the flush (#3464); it never
    /// becomes that stand-in, which a second unreadable read would match and so take for a repeated refusal.
    private Result<String> rejectedHeadId() {
        return GitBackupRepository.found(repository.readTrackingBranch()).flatMap(tracked -> tracked.fold(() -> success(NO_REMOTE_HEAD),
                                                                                                          _ -> trackedHeadId()));
    }

    private Result<String> trackedHeadId() {
        return GitBackupRepository.required(repository.readCommitId(repository.remoteTrackingRef()));
    }

    private Result<Outcome> pushNotLanded(Cause cause) {
        return cause instanceof BackupRepositoryError.PushRejected
               ? rejectedHeadId().map(rejectedAt -> Outcome.pushRejected(rejectedAt, cause.message()))
               : success(Outcome.pushFailed(cause.message()));
    }

    // --- outcome handling ---
    @Contract
    private void settle(Outcome outcome) {
        switch (outcome.kind()) {
            case WRITTEN, UNCHANGED -> recover();
            case STALE -> onHeadAhead(outcome);
            case AWAITING_GENESIS -> scheduleRetry();
            case GATED -> enter(Status.GATED, gatedDetail(outcome));
            case FORKED -> enter(Status.FORKED, forkedDetail(outcome));
            case HEAD_UNREADABLE -> enter(Status.HEAD_UNREADABLE,
                                          "the backup head cannot be read as a backup document (written by a newer" + " version, or corrupted); inspect the backup repository and repair or move" + " the head — this cluster will not overwrite what it cannot read");
            case PUSH_FAILED -> onPushFailed();
        }
    }

    private static String gatedDetail(Outcome outcome) {
        return outcome.head()
                      .map(head -> "the backup head belongs to lineage " + head.lineageId()
                                  + " at incarnation " + head.incarnation()
                                  + ", this cluster is lineage " + outcome.ours()
                                                                          .map(BackupHeader::lineageId)
                                                                          .or("?")
                                  + "; restore that backup, or run `" + DECLARE_GENESIS_COMMAND
                                  + "` to make this cluster's state the backup head")
                      .or("the backup head belongs to another lineage; run `" + DECLARE_GENESIS_COMMAND + "`");
    }

    /// #1533: another cluster (a different incarnation id) holds the head at this cluster's own lineage and incarnation. Neither
    /// is written over the other; an operator decides which history continues.
    private static String forkedDetail(Outcome outcome) {
        return "the backup head was written by ANOTHER cluster (a different incarnation id) at this cluster's own lineage and incarnation"
             + " (head: incarnation id " + outcome.head()
                                                  .map(BackupHeader::incarnationId)
                                                  .or("?")
             + ", this cluster: incarnation id " + outcome.ours()
                                                          .map(BackupHeader::incarnationId)
                                                          .or("?")
             + ", lineage " + outcome.ours()
                                     .map(BackupHeader::lineageId)
                                     .or("?")
             + ", incarnation " + outcome.ours()
                                         .map(BackupHeader::incarnation)
                                         .or(0L)
             + "): two clusters were restored from the same backup. Nothing is backed up until one is"
             + " retired; run `" + DECLARE_GENESIS_COMMAND
             + "` on the cluster whose state should become the head";
    }

    /// Never written while behind (the head stays; see [BackupDecision]). A head briefly ahead is routine —
    /// the previous leader's last flush racing this leader's apply lag — and resolves by itself, so the pass
    /// re-runs on backoff and stays quiet. A head still ahead after [Timing#headAheadWarnMillis] is warned
    /// once per episode; the episode ends when this cluster's state passes the head, and a later one warns
    /// again. `[unverified: a false-positive BACKUP_HEAD_AHEAD WARN needs >30 s apply lag in a newly elected
    /// leader; election catch-up criterion not checked]`
    @Contract
    private void onHeadAhead(Outcome outcome) {
        var now = clock.getAsLong();
        // Re-read the head on the next pass: an unchanged body must not short-circuit past it.
        lastWrittenBody = Option.none();
        aheadHead = outcome.head();
        headAheadSince.compareAndSet(-1, now);
        if (now - headAheadSince.get() >= timing.headAheadWarnMillis()) {
            enter(Status.HEAD_AHEAD, headAheadDetail(outcome, (now - headAheadSince.get()) / 1000));
        }

        scheduleRetry();
    }

    /// True in both ways a head of this lineage can stay ahead (v1533 finding 2). At a HIGHER incarnation, another
    /// cluster moved this lineage on (a `declare-genesis` or a later restore took over the head); this cluster can
    /// never pass it by revision, so it will not write again. At the SAME incarnation — necessarily this cluster's
    /// own incarnation id, another one is FORKED — a later revision of it holds the head, and once this cluster's
    /// revision passes it, its state replaces that head.
    private static String headAheadDetail(Outcome outcome, long seconds) {
        var headIncarnation = outcome.head().map(BackupHeader::incarnation).or(0L);
        var ourIncarnation = outcome.ours().map(BackupHeader::incarnation).or(0L);
        var positions = "the backup head (incarnation " + headIncarnation
                      + ", incarnation id " + outcome.head().map(BackupHeader::incarnationId).or("?")
                      + ", revision " + outcome.head().map(BackupHeader::revision).or(0L)
                      + ") has been ahead of this cluster's state (incarnation " + ourIncarnation
                      + ", incarnation id " + outcome.ours().map(BackupHeader::incarnationId).or("?")
                      + ", revision " + outcome.ours().map(BackupHeader::revision).or(0L)
                      + ") for " + seconds
                      + "s, and this cluster does not write while the head is ahead, so nothing is"
                      + " being backed up";

        return headIncarnation > ourIncarnation
               ? positions
                + "; the head is at a HIGHER incarnation of this lineage: another cluster took over this"
                + " lineage's backup (a declare-genesis or a later restore) and this cluster will never pass it — stop"
                + " this cluster, or point its [backup] at a different path or remote"
               : positions
                + "; a later revision of this same incarnation (the same incarnation id) holds the head (a previous leader's"
                + " write, or this cluster's state went back). Once this cluster's revision passes the head's, its"
                + " state REPLACES that head (git history keeps it)";
    }

    @Contract
    private void onPushFailed() {
        var now = clock.getAsLong();

        pushFailingSince.compareAndSet(-1, now);
        if (now - pushFailingSince.get() >= timing.pushLagWarnMillis()) {
            enter(Status.PUSH_FAILING,
                  "backup commits are queued locally and have not reached the remote for " + (now - pushFailingSince.get()) / 1000
                 + "s; check the remote URL, credentials and network");
        }

        scheduleRetry();
    }

    @Contract
    private void onCommitFailure(Cause cause) {
        if (stopped.get() || Thread.currentThread().isInterrupted()) {
            // the stop's own doing (a torn-down node, an interrupted git): nothing is wrong with the repository
            return;
        }

        enter(Status.COMMIT_FAILED,
              BackupWarning.backupWarning(Code.BACKUP_COMMIT_FAILED,
                                          "the local backup repository could not take a commit: ",
                                          cause,
                                          "; check the [backup] path's disk and permissions and that git is installed"));
        scheduleRetry();
    }

    @Contract
    private void recover() {
        pushFailingSince.set(-1);
        headAheadSince.set(-1);
        retryDelay.set(timing.initialRetryMillis());
        var previous = status.getAndSet(Status.CURRENT);

        if (previous == Status.HEAD_AHEAD) {
            warnings.emit(BackupWarning.backupWarning(Code.BACKUP_HEAD_REPLACED, headReplacedDetail()));
        } else if (previous != Status.CURRENT) {
            warnings.emit(BackupWarning.backupWarning(Code.BACKUP_RECOVERED, "the KV backup is current again"));
        }

        announceStopFlushRecovery();
    }

    /// A warned head-ahead episode ends only by this cluster's state overtaking the head and being written
    /// OVER it — hazard (d): the newer head is replaced, not merely delayed. That is never an all-clear.
    private String headReplacedDetail() {
        return "this cluster's state has REPLACED the newer backup head (incarnation " + aheadHead.map(BackupHeader::incarnation)
                                                                                                  .or(0L)
             + ", revision " + aheadHead.map(BackupHeader::revision)
                                        .or(0L)
             + ") it had been waiting behind; git history retains the replaced commit. If another cluster wrote"
             + " that head, the replaced commit holds its newer state";
    }

    @Contract
    private void enter(Status next, String detail) {
        enter(next, BackupWarning.backupWarning(codeFor(next), detail));
    }

    @Contract
    private void enter(Status next, BackupWarning warning) {
        var previous = status.getAndSet(next);

        if (previous != next) {
            warnings.emit(warning);
        }
    }

    private static Code codeFor(Status status) {
        return switch (status) {
            case GATED -> Code.BACKUP_GATED;
            case FORKED -> Code.BACKUP_FORKED;
            case HEAD_AHEAD -> Code.BACKUP_HEAD_AHEAD;
            case HEAD_UNREADABLE -> Code.BACKUP_REMOTE_UNREADABLE;
            case PUSH_FAILING -> Code.BACKUP_PUSH_FAILING;
            case COMMIT_FAILED -> Code.BACKUP_COMMIT_FAILED;
            case CURRENT -> Code.BACKUP_RECOVERED;
        };
    }

    @Contract
    private void scheduleRetry() {
        var delay = retryDelay.getAndUpdate(current -> Math.min(current * 2, timing.maxRetryMillis()));

        dirty.set(true);
        firstDirtyAt.set(clock.getAsLong() - timing.maxDelayMillis());
        if (leader.get() && tickScheduled.compareAndSet(false, true)) {
            scheduler.schedule(this::tick, delay);
        }
    }

    private record Captured(long revision, Map<AetherKey, AetherValue> entries) {}

    private enum HeadKind {
        REMOTE,
        UNREACHABLE,
        LOCAL
    }

    private record Head(HeadKind kind, Option<String> document, Option<BackupDecision.Declaration> declaration) {
        static Head head(HeadKind kind, Option<String> document, Option<BackupDecision.Declaration> declaration) {
            return new Head(kind, document, declaration);
        }
    }

    enum OutcomeKind {
        WRITTEN,
        UNCHANGED,
        STALE,
        AWAITING_GENESIS,
        GATED,
        FORKED,
        HEAD_UNREADABLE,
        PUSH_FAILED
    }

    record Outcome(OutcomeKind kind,
                   Option<BackupHeader> head,
                   Option<BackupHeader> ours,
                   Option<String> detail,
                   Option<String> rejectedAt) {
        static final Outcome WRITTEN = simple(OutcomeKind.WRITTEN);
        static final Outcome UNCHANGED = simple(OutcomeKind.UNCHANGED);
        static final Outcome AWAITING_GENESIS = simple(OutcomeKind.AWAITING_GENESIS);
        static final Outcome HEAD_UNREADABLE = simple(OutcomeKind.HEAD_UNREADABLE);
        static final Outcome PUSH_FAILED = simple(OutcomeKind.PUSH_FAILED);

        private static Outcome simple(OutcomeKind kind) {
            return new Outcome(kind, Option.none(), Option.none(), Option.none(), Option.none());
        }

        static Outcome pushFailed(String detail) {
            return new Outcome(OutcomeKind.PUSH_FAILED, Option.none(), Option.none(), Option.some(detail), Option.none());
        }

        /// A push that lost to a moved remote: still a failed push to every consumer, plus the remote head it lost against.
        static Outcome pushRejected(String rejectedAt, String detail) {
            return new Outcome(OutcomeKind.PUSH_FAILED,
                               Option.none(),
                               Option.none(),
                               Option.some(detail),
                               Option.some(rejectedAt));
        }

        Outcome permanent() {
            return new Outcome(kind, head, ours, detail, Option.none());
        }

        static Outcome stale(BackupHeader head, BackupHeader ours) {
            return new Outcome(OutcomeKind.STALE, Option.some(head), Option.some(ours), Option.none(), Option.none());
        }

        static Outcome gated(BackupHeader head, BackupHeader ours) {
            return new Outcome(OutcomeKind.GATED, Option.some(head), Option.some(ours), Option.none(), Option.none());
        }

        static Outcome forked(BackupHeader head, BackupHeader ours) {
            return new Outcome(OutcomeKind.FORKED, Option.some(head), Option.some(ours), Option.none(), Option.none());
        }
    }
}
