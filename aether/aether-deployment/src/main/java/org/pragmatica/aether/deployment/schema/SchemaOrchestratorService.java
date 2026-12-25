// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.schema;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.AuditLog;
import org.pragmatica.aether.deployment.schema.SchemaEvent.ManualRetryRequested;
import org.pragmatica.aether.deployment.schema.SchemaEvent.MigrationCompleted;
import org.pragmatica.aether.deployment.schema.SchemaEvent.MigrationFailed;
import org.pragmatica.aether.deployment.schema.SchemaEvent.MigrationRetrying;
import org.pragmatica.aether.deployment.schema.SchemaEvent.MigrationStarted;
import org.pragmatica.aether.resource.artifact.ArtifactStore;
import org.pragmatica.aether.resource.db.DatasourceConnectionProvider;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.slice.blueprint.BlueprintArtifact;
import org.pragmatica.aether.slice.blueprint.BlueprintArtifactParser;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.MigrationEntry;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaMigrationLockKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaMigrationLockValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaReach;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.SliceLoadingFailure;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.DecidedWrite.Decision;
import org.pragmatica.cluster.state.kvstore.EnsureWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.WitnessedRemoval;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.db.migration.MigrationError;
import org.pragmatica.db.migration.MigrationFence;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.utils.OwnerLifetime.Handle;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
public interface SchemaOrchestratorService {
    Promise<Unit> migrateIfNeeded(String datasourceName);
    Promise<Unit> undoTo(String datasourceName, int targetVersion);
    Promise<Unit> baseline(String datasourceName, int version);

    /// #217: `force` lets the baseline proceed over an in-flight migration (audited). Implementations that
    /// do not re-check under a fence ignore it.
    default Promise<Unit> baseline(String datasourceName, int version, boolean force) {
        return baseline(datasourceName, version);
    }

    /// #806: the LEASE length, not a bound on the migration. The holder renews it every third of this
    /// while its attempt is in flight, so the lock lasts exactly as long as the operation does — no
    /// relation to `SchemaPolicy#migrationTimeout` is needed — and a holder that dies stops renewing and
    /// loses the lock within this long.
    long LOCK_TTL_MS = 5 * 60 * 1000L;
    int MAX_RETRIES = 3;
    long BACKOFF_BASE_MS = 5000;
    /// FDB-2a ruling: a migration fenced in the database (another session holds the fence) does not consume an attempt;
    /// it is re-dispatched with the retry backoff capped at this, and stays PENDING until FDB-3 adds FENCED.
    long HELD_BACKOFF_CAP_MS = 45_000;
    /// The consecutive fenced-in-the-database outcomes after which the operator is warned on each further one.
    int HELD_WARNING_THRESHOLD = 3;

    /// Binds the node's operator-warning sink (the sink exists only after the orchestrator is assembled). Until bound,
    /// a warning is a log line only. Implementations that raise no warnings ignore it.
    default Unit setOperatorWarningSink(OperatorWarningSink sink) {
        return unit();
    }

    /// #3754: ends the orchestrator's lifetime at node stop: no scheduled lease renewal or retry re-dispatch runs
    /// after it, and a dispatch or renewal already past its scheduler read refuses its side effect (the lock claim, the
    /// renewal Put). Stop ends RENEWAL and releases NOTHING: it writes no tombstone and does not recall a running
    /// migration, so a lock held under a running script is no longer renewed and lapses by its TTL (at most
    /// [#LOCK_TTL_MS], 5 minutes), as after a crash. Releasing at stop would free the lock while the script may still
    /// run on the database and let another node start the same migration. A script that completes after the stop still
    /// releases its own lock by tombstone. A lease also does not end at leader deactivation, where it keeps renewing for
    /// the running script; its renewal ends at its own release or here. Implementations that schedule nothing ignore it.
    default Unit stop() {
        return unit();
    }

    static SchemaOrchestratorService schemaOrchestratorService(ClusterNode<KVCommand<AetherKey>> cluster,
                                                               KVStore<AetherKey, AetherValue> kvStore,
                                                               ArtifactStore artifactStore,
                                                               Repository repository,
                                                               AetherSchemaManager schemaManager,
                                                               DatasourceConnectionProvider connectionProvider,
                                                               NodeId self,
                                                               MessageRouter router) {
        return new SchemaOrchestratorServiceInstance(cluster,
                                                     kvStore,
                                                     artifactStore,
                                                     repository,
                                                     schemaManager,
                                                     connectionProvider,
                                                     self,
                                                     router);
    }

    static SchemaOrchestratorService schemaOrchestratorService(ClusterNode<KVCommand<AetherKey>> cluster,
                                                               KVStore<AetherKey, AetherValue> kvStore,
                                                               ArtifactStore artifactStore,
                                                               Repository repository,
                                                               AetherSchemaManager schemaManager,
                                                               DatasourceConnectionProvider connectionProvider,
                                                               NodeId self) {
        return new SchemaOrchestratorServiceInstance(cluster,
                                                     kvStore,
                                                     artifactStore,
                                                     repository,
                                                     schemaManager,
                                                     connectionProvider,
                                                     self,
                                                     Option.none());
    }
}

@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
class SchemaOrchestratorServiceInstance implements SchemaOrchestratorService {
    private static final Logger log = LoggerFactory.getLogger(SchemaOrchestratorServiceInstance.class);
    /// The audit logger `AetherNode`'s `AuditLog` writes to; a fence-level forced baseline is recorded there too.
    private static final Logger AUDIT = LoggerFactory.getLogger("org.pragmatica.aether.audit");

    private final ClusterNode<KVCommand<AetherKey>> cluster;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final ArtifactStore artifactStore;
    private final Repository repository;
    private final AetherSchemaManager schemaManager;
    private final DatasourceConnectionProvider connectionProvider;
    private final NodeId self;
    private final Option<MessageRouter> router;
    private final LeaseTiming timing;
    /// #3754: ONE lifetime for the node's run (this instance is built once per node and never re-activated); every
    /// scheduled task of the orchestrator (lease renewal, retry re-dispatch) goes through it and [#stop()] ends it.
    private final OwnerLifetime lifetime;

    private final AtomicReference<OperatorWarningSink> warningSink = new AtomicReference<>(OperatorWarningSink.logOnly());

    /// Consecutive fenced-in-the-database outcomes per datasource ON THIS NODE; any other outcome clears it. A new
    /// leader starts from zero, so the warning threshold counts what this node observed.
    private final ConcurrentHashMap<String, Integer> consecutiveHelds = new ConcurrentHashMap<>();
    /// Datasources with a raised [OperatorWarningCode#SCHEMA_MIGRATION_FENCE_HELD] not yet closed by its recovery: a recovery
    /// is raised only for a datasource in here, so an ordinary success announces nothing.
    private final Set<String> fenceHeldRaised = ConcurrentHashMap.newKeySet();
    /// The same for [OperatorWarningCode#SCHEMA_MIGRATION_UNFENCED].
    private final Set<String> unfencedRaised = ConcurrentHashMap.newKeySet();

    SchemaOrchestratorServiceInstance(ClusterNode<KVCommand<AetherKey>> cluster,
                                      KVStore<AetherKey, AetherValue> kvStore,
                                      ArtifactStore artifactStore,
                                      Repository repository,
                                      AetherSchemaManager schemaManager,
                                      DatasourceConnectionProvider connectionProvider,
                                      NodeId self,
                                      MessageRouter router) {
        this(cluster, kvStore, artifactStore, repository, schemaManager, connectionProvider, self, Option.option(router));
    }

    SchemaOrchestratorServiceInstance(ClusterNode<KVCommand<AetherKey>> cluster,
                                      KVStore<AetherKey, AetherValue> kvStore,
                                      ArtifactStore artifactStore,
                                      Repository repository,
                                      AetherSchemaManager schemaManager,
                                      DatasourceConnectionProvider connectionProvider,
                                      NodeId self,
                                      Option<MessageRouter> router) {
        this(cluster,
             kvStore,
             artifactStore,
             repository,
             schemaManager,
             connectionProvider,
             self,
             router,
             LeaseTiming.standard());
    }

    SchemaOrchestratorServiceInstance(ClusterNode<KVCommand<AetherKey>> cluster,
                                      KVStore<AetherKey, AetherValue> kvStore,
                                      ArtifactStore artifactStore,
                                      Repository repository,
                                      AetherSchemaManager schemaManager,
                                      DatasourceConnectionProvider connectionProvider,
                                      NodeId self,
                                      Option<MessageRouter> router,
                                      LeaseTiming timing) {
        this.timing = timing;
        this.lifetime = timing.lifetimes().get();
        this.cluster = cluster;
        this.kvStore = kvStore;
        this.artifactStore = artifactStore;
        this.repository = repository;
        this.schemaManager = schemaManager;
        this.connectionProvider = connectionProvider;
        this.self = self;
        this.router = router;
    }

    @Override
    public Unit setOperatorWarningSink(OperatorWarningSink sink) {
        warningSink.set(sink);

        return unit();
    }

    @Override
    public Unit stop() {
        return lifetime.end();
    }

    @Override
    public Promise<Unit> migrateIfNeeded(String datasourceName) {
        var versionKey = SchemaVersionKey.schemaVersionKey(datasourceName);

        return kvStore.get(versionKey)
                      .filter(SchemaOrchestratorServiceInstance::isSchemaVersionValue)
                      .map(SchemaVersionValue.class::cast)
                      .filter(v -> v.status() == SchemaStatus.PENDING)
                      .map(value -> executeMigrationFlow(datasourceName, value))
                      .or(Promise.success(unit()));
    }

    /// #543 ("schema undo is unreachable"): this used to just write a bare KV status — PENDING —
    /// and report success, never calling [AetherSchemaManager#undo]. That was actively wrong, not
    /// merely inert: [#migrateIfNeeded]'s own reconciler tick picks up ANY PENDING record and
    /// dispatches [#executeMigrationFlow], which calls `schemaManager.migrate(...)` FORWARD from
    /// the full script list — so an "undone" datasource was migrated straight back past the target
    /// version on the very next tick, silently undoing the undo it claimed to have performed.
    @Override
    public Promise<Unit> undoTo(String datasourceName, int targetVersion) {
        return executeUndoOrBaseline(datasourceName,
                                     targetVersion,
                                     "undo",
                                     _ -> Promise.success(unit()),
                                     (connector, scripts, owner) -> schemaManager.undo(datasourceName,
                                                                                       targetVersion,
                                                                                       scripts,
                                                                                       connector,
                                                                                       self.id(),
                                                                                       owner));
    }

    /// #543: the prior version wrote a fabricated COMPLETED status directly, with a synthetic
    /// `lastMigration` marker built from the caller's raw request parameter — no call to
    /// [AetherSchemaManager#baseline], no real database interaction of any kind. The 409/422
    /// conflicts baseline can genuinely raise ([SchemaError.BaselineConflict],
    /// [SchemaError.ChecksumMismatch]) were unreachable because nothing ever asked the manager.
    @Override
    public Promise<Unit> baseline(String datasourceName, int version) {
        return baseline(datasourceName, version, false);
    }

    @Override
    public Promise<Unit> baseline(String datasourceName, int version, boolean force) {
        return executeUndoOrBaseline(datasourceName,
                                     version,
                                     "baseline",
                                     stage -> baselineFenceCheck(datasourceName, version, force, stage),
                                     (connector, scripts, owner) -> schemaManager.baseline(datasourceName,
                                                                                           version,
                                                                                           scripts,
                                                                                           connector,
                                                                                           self.id(),
                                                                                           owner));
    }

    /// Shared undo/baseline execution. Calls the real manager operation SYNCHRONOUSLY, before any
    /// KV write — the antithesis of "write a status, let a later reconciler tick do the work" that
    /// [#undoTo]'s header describes. The final write is always `SchemaStatus.COMPLETED`, never
    /// `PENDING`: [#migrateIfNeeded]'s own `status == PENDING` filter is what then keeps the
    /// reconciler from ever revisiting this record on its own [mechanism: the reconciler's
    /// PENDING-only guard structurally excludes a COMPLETED record — #543 condition 1, no
    /// additional guard needed beyond writing the correct terminal status].
    ///
    /// Shares [#executeMigrationFlow]'s single-flight fence (`inFlightMigrations`, keyed by
    /// `datasourceName`) so a `/migrate` dispatch and an `/undo` or `/baseline` call against the
    /// SAME datasource can never run concurrently on this node [mechanism: `ConcurrentHashMap
    /// .putIfAbsent` — #543 condition 2's in-process half]. That fence is per-JVM, not
    /// KV-transactional — it does nothing for a second cluster node reading and writing the same
    /// schema row at the same time. The route layer closes that cross-node gap by binding both
    /// operations to the leader ([SchemaRouteError.SchemaNotLeader]) rather than by widening this
    /// fence into a distributed lock.
    private Promise<Unit> executeUndoOrBaseline(String datasourceName,
                                                int requestedVersion,
                                                String operation,
                                                Fn1<Promise<Unit>, String> fenceCheck,
                                                Fn3<Promise<AetherSchemaManager.SchemaResult>, SqlConnector, List<MigrationEntry>, BlueprintId> terminalOp) {
        var versionKey = SchemaVersionKey.schemaVersionKey(datasourceName);

        return kvStore.get(versionKey)
                      .filter(SchemaOrchestratorServiceInstance::isSchemaVersionValue)
                      .map(SchemaVersionValue.class::cast)
                      .map(value -> runUndoOrBaseline(datasourceName,
                                                      requestedVersion,
                                                      operation,
                                                      value,
                                                      fenceCheck,
                                                      terminalOp))
                      .or(() -> schemaRecordVanished(datasourceName, operation));
    }

    /// The route layer (`SchemaRoutes.undoToVersion`/`baselineAtVersion`) already confirms the
    /// record exists — the same [SchemaRouteError.SchemaRecordNotFound] 404 check `/status` and
    /// `/history` use — before ever dispatching here, so this covers a narrow, disclosed race (the
    /// record deleted between that check and this call) rather than a path any route drives today;
    /// no route deletes a schema version record. A bare [Cause] (500) is deliberate here, unlike
    /// every genuine failure below: this one has no semantic status of its own to carry.
    private static Promise<Unit> schemaRecordVanished(String datasourceName, String operation) {
        return Causes.cause("Schema version record for '" + datasourceName
                           + "' disappeared between the route's existence check and " + operation
                           + " dispatch").promise();
    }

    private Promise<Unit> runUndoOrBaseline(String datasourceName,
                                            int requestedVersion,
                                            String operation,
                                            SchemaVersionValue value,
                                            Fn1<Promise<Unit>, String> fenceCheck,
                                            Fn3<Promise<AetherSchemaManager.SchemaResult>, SqlConnector, List<MigrationEntry>, BlueprintId> terminalOp) {
        var attemptToken = new Object();

        return acquireLock(datasourceName, attemptToken).flatMap(_ -> fenceCheck.apply("under the fence, before the database is touched"))
                          .flatMap(_ -> resolveMigrationScripts(datasourceName, value).flatMap(scripts -> provisionAndRun(datasourceName,
                                                                                                                          scripts,
                                                                                                                          value.owningBlueprint(),
                                                                                                                          terminalOp).mapError(cause -> handleUndoOrBaselineTimeout(datasourceName,
                                                                                                                                                                                    requestedVersion,
                                                                                                                                                                                    operation,
                                                                                                                                                                                    value,
                                                                                                                                                                                    cause)))
                                                               .flatMap(result -> fenceCheck.apply("under the fence, before COMPLETED is written; the database baseline already ran")
                                                                                            .map(_ -> result))
                                                               .flatMap(result -> recordOutcome(datasourceName,
                                                                                                operation,
                                                                                                value,
                                                                                                result))
                                                               .flatMap(_ -> releaseLock(attemptToken))
                                                               .replaceResult(result -> finalizeAttempt(datasourceName,
                                                                                                        attemptToken,
                                                                                                        result)));
    }

    /// #217 (v1617): the route checks the record's status BEFORE this fence, so a deploy that arms a migration
    /// (writes PENDING) after that check was overwritten by `recordOutcome`'s COMPLETED, and the migration never
    /// ran. The status is therefore re-read under the fence twice: before the database is touched, and
    /// immediately before the COMPLETED write. The Put itself is not a compare-and-set, so a write landing
    /// between the second read and the Put is still possible; the window is the Put's own latency.
    ///
    /// `force` proceeds anyway and writes the audit line the route writes for its own override.
    private Promise<Unit> baselineFenceCheck(String datasourceName, int version, boolean force, String stage) {
        var status = kvStore.get(SchemaVersionKey.schemaVersionKey(datasourceName))
                            .filter(SchemaOrchestratorServiceInstance::isSchemaVersionValue)
                            .map(SchemaVersionValue.class::cast)
                            .map(SchemaVersionValue::status);

        return status.filter(s -> s == SchemaStatus.PENDING || s == SchemaStatus.MIGRATING || s == SchemaStatus.UNKNOWN)
                     .fold(() -> Promise.success(unit()),
                           inFlight -> force
                                       ? forcedBaseline(datasourceName, version, inFlight, stage)
                                       : SchemaError.BaselineOverInFlightMigration.baselineOverInFlightMigration(datasourceName,
                                                                                                                 inFlight,
                                                                                                                 stage).promise());
    }

    private static Promise<Unit> forcedBaseline(String datasourceName,
                                                int version,
                                                SchemaStatus overridden,
                                                String stage) {
        AUDIT.warn("SCHEMA_BASELINE_FORCED datasource={} version={} overriddenStatus={} stage={}",
                   datasourceName,
                   version,
                   overridden,
                   stage);

        return Promise.success(unit());
    }

    /// #543/#832 review round 1 BLOCKING 3: `provisionAndRun`'s manager call had no bound, unlike
    /// migrate's own [#runMigration] (`resolveAndParseMigrations(...).timeout(...)`, same placement
    /// rationale — as close to the low-level `schemaManager.undo`/`.baseline` call as this call site
    /// allows, before any further `.flatMap`/`.mapError` is chained onto it, per `Promise.timeout()`'s
    /// own placement warning). A wedged connection or a runaway down/baseline script previously held
    /// [#inFlightMigrations]'s fence AND the KV migration lock forever: the KV lock's own TTL expires,
    /// but nothing releases the in-process fence, because [#finalizeAttempt] — the only release site —
    /// never runs while the promise it is chained onto never settles.
    private Promise<AetherSchemaManager.SchemaResult> provisionAndRun(String datasourceName,
                                                                      List<MigrationEntry> scripts,
                                                                      BlueprintId owner,
                                                                      Fn3<Promise<AetherSchemaManager.SchemaResult>, SqlConnector, List<MigrationEntry>, BlueprintId> terminalOp) {
        return provisionConnector(datasourceName).flatMap(connector -> terminalOp.apply(connector, scripts, owner)
                                                                                 .timeout(schemaManager.policy()
                                                                                                       .migrationTimeout())
                                                                                 .onResultRun(() -> releaseConnectorSilently(datasourceName)));
    }

    /// Converts a manager-call timeout into a named, `HttpStatusAware` terminal failure. Every OTHER
    /// failure reaching this point (a genuine [SchemaError] the manager itself raised, or a
    /// [#provisionConnector] failure) passes through unchanged — those already carry their own status
    /// and their own KV disposition is the caller's concern, not a timeout-specific one.
    ///
    /// On timeout, [#finalizeAttempt] already releases both the fence and the KV lock
    /// unconditionally once THIS failed promise settles — no additional release code is needed here,
    /// only making the promise settle at all (via [#provisionAndRun]'s new timeout bound) was missing.
    /// What IS missing without this method: nothing else records that the attempt failed, so the
    /// existing KV record would sit at whatever status it held before the call (typically `COMPLETED`
    /// from a PRIOR operation) with no sign this one ever ran or failed. Writing `FAILED` here —
    /// fire-and-forget via `updateStatus`, the same DEPENDENT-vs-INDEPENDENT split
    /// [#handleMigrationFailure] uses for its own status write, since the chain's own failure must not
    /// wait on this write to become observable to the caller — gives the operator a named cause
    /// (`UndoTimedOut`/`BaselineTimedOut`, 504 through the route) instead of a bare 500, and a `FAILED`
    /// record that a retried undo/baseline or a redeploy can move past.
    private Cause handleUndoOrBaselineTimeout(String datasourceName,
                                              int requestedVersion,
                                              String operation,
                                              SchemaVersionValue value,
                                              Cause cause) {
        if (! (cause instanceof CoreError.Timeout)) {
            return cause;
        }

        log.error("Schema {} for '{}' targeting version {} timed out — releasing lock and marking FAILED",
                  operation,
                  datasourceName,
                  requestedVersion);
        updateStatus(datasourceName, value, SchemaStatus.FAILED).onFailure(c -> log.error("Failed to record FAILED status for '{}' after {} timeout: {}",
                                                                                          datasourceName,
                                                                                          operation,
                                                                                          c.message()));

        return "undo".equals(operation)
               ? SchemaError.UndoTimedOut.undoTimedOut(datasourceName, requestedVersion)
               : SchemaError.BaselineTimedOut.baselineTimedOut(datasourceName, requestedVersion);
    }

    /// #543 condition 3: writes `result.currentVersion()` — the value [AetherSchemaManager]
    /// actually reports for what it just did to the database — never `value.currentVersion()`
    /// (the pre-existing record, unchanged by this operation) and never a version re-derived
    /// independently from the request. A future change to how the manager computes the
    /// post-operation version therefore cannot silently desync this KV record from the schema
    /// history table it is supposed to describe. `attemptCount` resets to 0: a completed undo or
    /// baseline is a fresh terminal state, not a retry of anything.
    private Promise<Unit> recordOutcome(String datasourceName,
                                        String operation,
                                        SchemaVersionValue value,
                                        AetherSchemaManager.SchemaResult result) {
        log.info("Schema {} for '{}' complete: {} script(s) applied, now at version {}",
                 operation,
                 datasourceName,
                 result.appliedCount(),
                 result.currentVersion());
        var updated = SchemaVersionValue.schemaVersionValue(datasourceName,
                                                            result.currentVersion(),
                                                            lastMigrationFor(operation, result),
                                                            SchemaStatus.COMPLETED,
                                                            value.artifactCoords(),
                                                            value.owningBlueprint(),
                                                            0,
                                                            reachedBy(operation));

        return writeRecord(value, updated);
    }

    /// #834: the outcome of an undo or baseline is the version an operator left behind, and a republish declaring a higher one is
    /// guarded by it.
    private static SchemaReach reachedBy(String operation) {
        return "baseline".equals(operation)
               ? SchemaReach.BASELINED
               : SchemaReach.UNDONE;
    }

    /// A synthetic marker, not a claim about which real script file ran: `appliedCount` can be
    /// greater than one (undo or baseline can step through several scripts to reach the target),
    /// so there is no single "the applied filename" to report honestly without duplicating
    /// [AetherSchemaManager]'s own script-selection logic here. `"V<version>__baseline"` keeps the
    /// convention [SchemaRoutes] used inline before this fix (pinned by
    /// `SchemaRoutesBaselineTest`), now built from the REAL applied version instead of the
    /// caller's raw request parameter; `"U<version>__undo"` is the analogous marker for undo, new
    /// with this fix since undo previously never reached a real completion at all.
    private static String lastMigrationFor(String operation, AetherSchemaManager.SchemaResult result) {
        var version = String.format(Locale.ROOT, "%03d", result.currentVersion());

        return "baseline".equals(operation)
               ? "V" + version + "__baseline"
               : "U" + version + "__undo";
    }

    /// The route layer's existence check guarantees a schema version RECORD, but not one that
    /// still declares a resolvable migration set. Unlike [#resolveAndParseMigrations] (forward
    /// migrate's resolution chain, where [#noDeclaredMigrations] treats an empty set as legitimate
    /// — a background reconciliation pass finding nothing pending is fine), an absent-coordinates
    /// or empty-scripts outcome is a genuine, reportable failure here: undo and baseline are
    /// operator requests to perform one specific action against one specific artifact, so "there
    /// is nothing to act on" is always an error, never a quiet no-op.
    private Promise<List<MigrationEntry>> resolveMigrationScripts(String datasourceName, SchemaVersionValue value) {
        return Option.option(value.artifactCoords())
                     .filter(Verify.Is::present)
                     .map(coords -> resolveDeclaredScripts(datasourceName, value, coords))
                     .or(() -> SchemaError.MigrationArtifactUnresolved.migrationArtifactUnresolved(datasourceName,
                                                                                                   value.currentVersion(),
                                                                                                   declaredMigration(value))
                                                                      .promise());
    }

    private Promise<List<MigrationEntry>> resolveDeclaredScripts(String datasourceName,
                                                                 SchemaVersionValue value,
                                                                 String artifactCoords) {
        return Artifact.artifact(artifactCoords)
                       .async()
                       .flatMap(this::resolveArtifactBytes)
                       .flatMap(jarBytes -> BlueprintArtifactParser.parse(jarBytes).async())
                       .flatMap(artifact -> scriptsFor(datasourceName, value, artifact));
    }

    private static Promise<List<MigrationEntry>> scriptsFor(String datasourceName,
                                                            SchemaVersionValue value,
                                                            BlueprintArtifact artifact) {
        return Option.option(artifact.schemaMigrations().get(datasourceName))
                     .filter(list -> !list.isEmpty())
                     .map(Promise::success)
                     .or(() -> SchemaError.MigrationSetUnavailable.migrationSetUnavailable(datasourceName,
                                                                                           value.artifactCoords(),
                                                                                           value.currentVersion())
                                                                  .promise());
    }

    private static boolean isSchemaVersionValue(AetherValue value) {
        return value instanceof SchemaVersionValue;
    }

    // #760/#724 review BLOCKING 2: cleanup runs via `replaceResult` (DEPENDENT), not
    // `onFailure`/`onResultRun` (INDEPENDENT — dispatched onto AsyncExecutor, not ordered before
    // this promise's result reaches a caller). The in-flight fence must be cleared, and a failed
    // attempt's lock released, before a caller reacting to this promise's outcome (a manual
    // retry route, in particular) can observe it.
    //
    // #760/#724 review round 2 item c: `finalizeAttempt` is nested INSIDE `acquireLock`'s success
    // branch, not chained after the whole flow. A second dispatch that arrives while a first
    // attempt is genuinely in flight has its own `acquireLock` fail fast (the fence add returns
    // `false`) — with `replaceResult` wrapping the ENTIRE chain, that failure used to still run
    // `finalizeAttempt`, unconditionally removing the FIRST attempt's fence entry and, because the
    // result was a failure, releasing the FIRST attempt's still-held KV lock out from under it.
    // Nesting means `finalizeAttempt` runs only for the attempt whose OWN `acquireLock` succeeded —
    // no owner token needed, the call-site scoping is the ownership proof.
    private Promise<Unit> executeMigrationFlow(String datasourceName, SchemaVersionValue value) {
        var attemptToken = new Object();

        return acquireLock(datasourceName, attemptToken).flatMap(_ -> runMigration(datasourceName, value).flatMap(_ -> releaseLock(attemptToken))
                                                                                  .replaceResult(result -> finalizeAttempt(datasourceName,
                                                                                                                           attemptToken,
                                                                                                                           result)));
    }

    private Result<Unit> finalizeAttempt(String datasourceName, Object attemptToken, Result<Unit> result) {
        inFlightMigrations.remove(datasourceName, attemptToken);
        if (result.isFailure()) {
            releaseLockSilently(datasourceName, attemptToken);
        }

        return result;
    }

    // #760/#724 review BLOCKING 2: uses `mapError` (DEPENDENT), not `onFailure` (INDEPENDENT —
    // dispatched onto AsyncExecutor, explicitly NOT ordered before the promise's resolution
    // reaches `.await()` or any downstream caller). `handleMigrationFailure` registers the retry
    // (`scheduledRetries.put`); that registration must complete before this failure becomes
    // observable, or a caller that reacts immediately (a manual retry) can run
    // `cancelScheduledRetry` before the put lands, orphaning an uncancelled timer that later
    // fires a redundant, uncoordinated migration attempt.
    // #760/#724 review round 2 item c: `.timeout()` is placed directly on `resolveAndParseMigrations`'s
    // returned promise, before any further `.flatMap` is chained onto it — per `Promise.timeout()`'s
    // own placement warning, a forced failure only protects transformations chained AFTER the call,
    // so it must sit as close to the low-level operation (`schemaManager.migrate`, reached inside
    // `resolveAndParseMigrations`) as this call site allows. Without a bound, a wedged connection or a
    // runaway script holds the migration lock and the in-flight fence indefinitely, and no external
    // caller (manual retry, rebuild recovery) can ever get back in.
    private Promise<Unit> runMigration(String datasourceName, SchemaVersionValue value) {
        var startTime = System.currentTimeMillis();

        emitMigrationStarted(datasourceName, value);

        return updateStatus(datasourceName, value, SchemaStatus.MIGRATING).flatMap(_ -> resolveAndParseMigrations(datasourceName,
                                                                                                                  value).timeout(schemaManager.policy()
                                                                                                                                              .migrationTimeout()))
                           .flatMap(_ -> markCompleted(datasourceName, value, startTime))
                           .map(_ -> releaseHeld(datasourceName))
                           .mapError(cause -> handleMigrationFailure(datasourceName, value, cause));
    }

    private void emitMigrationStarted(String datasourceName, SchemaVersionValue value) {
        var artifactCoords = Option.option(value.artifactCoords()).or("");

        AuditLog.schemaMigrationStarted(datasourceName, artifactCoords, self.id());
        router.onPresent(r -> r.route(MigrationStarted.migrationStarted(datasourceName, artifactCoords, self)));
    }

    private void emitMigrationCompleted(String datasourceName,
                                        SchemaVersionValue value,
                                        int appliedCount,
                                        int currentVersion,
                                        long durationMs) {
        var artifactCoords = Option.option(value.artifactCoords()).or("");

        AuditLog.schemaMigrationCompleted(datasourceName, artifactCoords, appliedCount, currentVersion, durationMs);
        router.onPresent(r -> r.route(MigrationCompleted.migrationCompleted(datasourceName,
                                                                            artifactCoords,
                                                                            appliedCount,
                                                                            currentVersion,
                                                                            durationMs,
                                                                            self)));
    }

    private Cause handleMigrationFailure(String datasourceName, SchemaVersionValue value, Cause cause) {
        return switch (cause) {
            case MigrationError.MigrationFencedInDatabase _ -> rescheduleWhileHeld(datasourceName, value, cause);
            case SchemaError.RecordSuperseded _ -> leaveNewerRecord(datasourceName, value, cause);
            case EnsureWrite.NotSettled _ -> rescheduleUnrecorded(datasourceName, value, cause);
            default -> handleCountedFailure(datasourceName, value, cause);
        };
    }

    /// #4334: a status write lost to a newer record. That says nothing about the migration, so it is never FAILED and consumes no attempt.
    /// The newer record is not written over; if it is PENDING, the dispatch runs it.
    private Cause leaveNewerRecord(String datasourceName, SchemaVersionValue value, Cause cause) {
        log.warn("Schema migration attempt for '{}' ended without a record of its own: {}",
                 datasourceName,
                 cause.message());
        scheduleDispatch(datasourceName, calculateBackoff(value.attemptCount() + 1));

        return cause;
    }

    /// #4334: a status write was refused as older on every submission while the record stayed this attempt's own. The record goes back to
    /// PENDING with its attempt count unchanged, never to FAILED, and the migration is dispatched again; scripts already applied are in the
    /// database history and are not run twice.
    private Cause rescheduleUnrecorded(String datasourceName, SchemaVersionValue value, Cause cause) {
        updateStatus(datasourceName, value, SchemaStatus.PENDING).onFailure(c -> log.error("Failed to return '{}' to PENDING after an unrecorded status: {}",
                                                                                           datasourceName,
                                                                                           c.message()));

        return leaveNewerRecord(datasourceName, value, cause);
    }

    /// FDB-2a ruling (A6): another database session holds the fence, so this attempt ran and read nothing. It does NOT
    /// consume an attempt (the record's attempt count is written back unchanged, status PENDING), and it is
    /// re-dispatched after the retry backoff for the consecutive-Held count, capped at [#HELD_BACKOFF_CAP_MS]: a
    /// holder's lifetime (minutes to hours, design §2.5) must never exhaust [#MAX_RETRIES] into FAILED. From the
    /// [#HELD_WARNING_THRESHOLD]th consecutive Held on, each one raises [OperatorWarningCode#SCHEMA_MIGRATION_FENCE_HELD]
    /// naming the holder, until FDB-3 adds the FENCED state.
    private Cause rescheduleWhileHeld(String datasourceName, SchemaVersionValue value, Cause cause) {
        var held = consecutiveHelds.merge(datasourceName, 1, Integer::sum);
        var nextRetryMs = heldBackoff(held);

        log.info("Schema migration for '{}' is fenced in the database ({}), attempt not consumed — retrying in {}s (consecutive {})",
                 datasourceName,
                 cause.message(),
                 nextRetryMs / 1000,
                 held);
        warnIfLongHeld(datasourceName, cause, held);
        updateStatusWithAttempt(datasourceName, value, SchemaStatus.PENDING, value.attemptCount()).onFailure(c -> log.error("Failed to update fenced-retry status for '{}': {}",
                                                                                                                            datasourceName,
                                                                                                                            c.message()));
        scheduleDispatch(datasourceName, nextRetryMs);

        return cause;
    }

    /// The retry backoff for the `held`th consecutive Held, never above [#HELD_BACKOFF_CAP_MS] (the exponent is
    /// clamped first, so hours of Helds cannot overflow it).
    static long heldBackoff(int held) {
        return Math.min(calculateBackoff(Math.min(held, MAX_RETRIES)), HELD_BACKOFF_CAP_MS);
    }

    private Unit warnIfLongHeld(String datasourceName, Cause cause, int held) {
        return held >= HELD_WARNING_THRESHOLD
               ? raiseFenceHeld(datasourceName, cause, held)
               : unit();
    }

    private Unit raiseFenceHeld(String datasourceName, Cause cause, int held) {
        fenceHeldRaised.add(datasourceName);

        return OperatorWarnings.raise(log,
                                      warningSink.get(),
                                      OperatorWarningCode.SCHEMA_MIGRATION_FENCE_HELD,
                                      datasourceName,
                                      "Schema migration for '{}' has been fenced in the database {} consecutive times; it stays PENDING and retries every {}s: {}",
                                      datasourceName,
                                      held,
                                      HELD_BACKOFF_CAP_MS / 1000,
                                      cause);
    }

    /// An attempt acquired the fence and completed: the consecutive-Held count restarts, and a raised
    /// [OperatorWarningCode#SCHEMA_MIGRATION_FENCE_HELD] for the datasource is closed by its recovery.
    private Unit releaseHeld(String datasourceName) {
        clearHelds(datasourceName);

        return fenceHeldRaised.remove(datasourceName)
               ? OperatorWarnings.raise(log,
                                        warningSink.get(),
                                        OperatorWarningCode.SCHEMA_MIGRATION_FENCE_RELEASED,
                                        datasourceName,
                                        "Schema migration for '{}' acquired the database fence and completed",
                                        datasourceName)
               : unit();
    }

    private Unit clearHelds(String datasourceName) {
        consecutiveHelds.remove(datasourceName);

        return unit();
    }

    private Cause handleCountedFailure(String datasourceName, SchemaVersionValue value, Cause cause) {
        clearHelds(datasourceName);
        var classification = classifyFailure(cause);
        var attemptNumber = value.attemptCount() + 1;
        var artifactCoords = Option.option(value.artifactCoords()).or("");

        if (classification == FailureClassification.TRANSIENT && attemptNumber < MAX_RETRIES) {
            scheduleRetry(datasourceName, value, cause, classification, attemptNumber, artifactCoords);
        } else {
            emitPermanentFailure(datasourceName, value, cause, classification, attemptNumber, artifactCoords);
        }

        return cause;
    }

    private void scheduleRetry(String datasourceName,
                               SchemaVersionValue value,
                               Cause cause,
                               FailureClassification classification,
                               int attemptNumber,
                               String artifactCoords) {
        var nextRetryMs = calculateBackoff(attemptNumber);
        var explanation = SchemaExplanationBuilder.buildFailedExplanation(datasourceName,
                                                                          artifactCoords,
                                                                          classification,
                                                                          cause.message(),
                                                                          List.of(),
                                                                          attemptNumber,
                                                                          MAX_RETRIES,
                                                                          nextRetryMs);

        log.warn("Schema migration failed (transient) for '{}': {} — retrying in {}s (attempt {}/{})",
                 datasourceName,
                 cause.message(),
                 nextRetryMs / 1000,
                 attemptNumber,
                 MAX_RETRIES);
        var retryExplanation = SchemaExplanationBuilder.buildRetryingExplanation(datasourceName,
                                                                                 artifactCoords,
                                                                                 attemptNumber,
                                                                                 nextRetryMs);

        AuditLog.schemaMigrationRetrying(datasourceName, artifactCoords, attemptNumber, nextRetryMs);
        router.onPresent(r -> r.route(MigrationRetrying.migrationRetrying(datasourceName,
                                                                          artifactCoords,
                                                                          attemptNumber,
                                                                          nextRetryMs,
                                                                          retryExplanation)));
        updateStatusWithAttempt(datasourceName, value, SchemaStatus.PENDING, attemptNumber).onFailure(c -> log.error("Failed to update retry status for '{}': {}",
                                                                                                                     datasourceName,
                                                                                                                     c.message()));
        scheduleDispatch(datasourceName, nextRetryMs);
    }

    /// Re-dispatches the datasource after `delayMs`, on the node's lifetime; a manual re-dispatch cancels it and
    /// [#stop()] ends it.
    private Unit scheduleDispatch(String datasourceName, long delayMs) {
        scheduledRetries.put(datasourceName,
                             lifetime.schedule(_ -> migrateIfNeeded(datasourceName).onFailure(cause -> notMigrated(datasourceName,
                                                                                                                   cause)),
                                               timeSpan(delayMs).millis()));

        return unit();
    }

    /// FER: a failed re-dispatch is logged and dropped here. The guarantee is the log line only.
    @Contract
    private static void notMigrated(String datasourceName, Cause cause) {
        if (cause instanceof SchemaError.OrchestratorStopped) {
            log.info("Schema migration for {} not started: {}", datasourceName, cause.message());
        } else {
            log.error("Schema migration failed for {}: {}", datasourceName, cause.message());
        }
    }

    private void emitPermanentFailure(String datasourceName,
                                      SchemaVersionValue value,
                                      Cause cause,
                                      FailureClassification classification,
                                      int attemptNumber,
                                      String artifactCoords) {
        var explanation = SchemaExplanationBuilder.buildFailedExplanation(datasourceName,
                                                                          artifactCoords,
                                                                          classification,
                                                                          cause.message(),
                                                                          List.of(),
                                                                          attemptNumber,
                                                                          MAX_RETRIES,
                                                                          0);

        log.error("Schema migration failed (permanent) for '{}': {}", datasourceName, explanation);
        AuditLog.schemaMigrationFailed(datasourceName, artifactCoords, classification.name(), cause.message());
        router.onPresent(r -> r.route(MigrationFailed.migrationFailed(datasourceName,
                                                                      artifactCoords,
                                                                      classification,
                                                                      cause.message(),
                                                                      List.of(),
                                                                      attemptNumber,
                                                                      MAX_RETRIES,
                                                                      explanation)));
        updateStatus(datasourceName, value, SchemaStatus.FAILED).onFailure(c -> log.error("Failed to update status to FAILED for '{}': {}",
                                                                                          datasourceName,
                                                                                          c.message()));
    }

    static FailureClassification classifyFailure(Cause cause) {
        if (cause instanceof SchemaError.DatasourceUnreachable) {
            return FailureClassification.TRANSIENT;
        }

        if (cause instanceof SchemaError.LockAcquisitionFailed) {
            return FailureClassification.TRANSIENT;
        }
        // #1927: resolution no longer falls through to the next source when a configured repository merely could not answer; it
        // ends as ArtifactUnavailable, which is an outage, not an absence, so the existing backoff retries it (a genuine
        // ArtifactNotFound stays unclassified, i.e. permanent).
        if (cause instanceof SliceLoadingFailure.Intermittent.ArtifactUnavailable) {
            return FailureClassification.TRANSIENT;
        }
        // FDB-2a (#2591, F5): another database session holds the migration fence, so this attempt ran and read nothing.
        // A migration failure never reaches here with it: handleMigrationFailure re-dispatches it first without consuming
        // an attempt (fix-round-1 ruling, rescheduleWhileHeld). Classified TRANSIENT for every other reader, until FDB-3
        // classifies it FENCED.
        if (cause instanceof MigrationError.MigrationFencedInDatabase) {
            return FailureClassification.TRANSIENT;
        }
        // FDB-2a: a fence that cannot be held here (no grant, refused topology, a pooler that swapped the session) and an
        // INVALID index left by a concurrent build (F8) both need the operator; a retry changes neither.
        if (cause instanceof MigrationError.FenceUnavailable) {
            return FailureClassification.PERMANENT;
        }

        if (cause instanceof MigrationError.InvalidIndexLeftBehind) {
            return FailureClassification.PERMANENT;
        }

        if (cause instanceof SchemaError.MigrationFailed) {
            return FailureClassification.PERMANENT;
        }

        if (cause instanceof SchemaError.ChecksumMismatch) {
            return FailureClassification.PERMANENT;
        }

        if (cause instanceof SchemaError.MigrationArtifactUnresolved) {
            return FailureClassification.PERMANENT;
        }

        if (cause instanceof SchemaError.MigrationSetUnavailable) {
            return FailureClassification.PERMANENT;
        }
        // #760/#724 review round 2 item c: a timed-out attempt (Promise.timeout() on
        // resolveAndParseMigrations, bounded by SchemaPolicy#migrationTimeout) is classified explicitly
        // rather than left to the UNKNOWN fallthrough below — both already skip retry and reach
        // emitPermanentFailure/SchemaStatus.FAILED, but naming it PERMANENT here makes the timeout path
        // directly unit-testable and self-documenting instead of relying on fallthrough behavior.
        if (cause instanceof CoreError.Timeout) {
            return FailureClassification.PERMANENT;
        }

        return FailureClassification.UNKNOWN;
    }

    static long calculateBackoff(int attemptNumber) {
        var multiplier = 1L;

        for (var i = 0; i < attemptNumber; i++) {
            multiplier *= 3;
        }

        return BACKOFF_BASE_MS * multiplier;
    }

    private void releaseLockSilently(String datasourceName, Object attemptToken) {
        releaseLock(attemptToken).onFailure(c -> log.error("Failed to release lock for '{}': {}",
                                                           datasourceName,
                                                           c.message()));
    }

    private final ConcurrentHashMap<String, Object> inFlightMigrations = new ConcurrentHashMap<>();

    // --- package-private test seam (inert read: no state change, no side effect) ---
    boolean fenceHeldForTest(String datasourceName) {
        return inFlightMigrations.containsKey(datasourceName);
    }

    /// The cancel handle of each datasource's scheduled re-dispatch (on [#lifetime]).
    private final ConcurrentHashMap<String, Handle> scheduledRetries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, Lease> leases = new ConcurrentHashMap<>();

    /// Single-flight fence across BOTH dispatch paths (the backoff timer in [#scheduleRetry] and any
    /// external re-dispatch — manual retry route, rebuild recovery). `inFlightMigrations` alone only
    /// covers the window an attempt is actually running; once a failed attempt releases it, a stale,
    /// already-scheduled backoff timer and a fresh external dispatch can both later acquire it in
    /// sequence, redundantly re-running the same migration scripts (#760/#724 review, BLOCKING 2).
    /// Cancelling only AFTER the fence is claimed — not on every call — matters: `scheduleRetry`'s own
    /// KV status write can re-enter here while attempt N is still fenced, and that re-entrant call must
    /// fail fast on the fence without ever touching the retry it is itself part of.
    ///
    /// #766: the KV claim is a compare-and-put, not a read-then-write. The fence above is per
    /// orchestrator INSTANCE and serialises nothing across nodes, and two nodes that both read the lock
    /// free (absent or expired) before either write commits used to both proceed and duplicate-key
    /// `aether_schema_history`. `SchemaMigrationLockValue` is [VersionFenced]: the claim carries the
    /// committed value's successor version (`FIRST_VERSION` against an absent key), the applier
    /// rejects any other, and — because a rejected write is silent — the acquirer confirms by
    /// re-reading the committed value after its apply resolves and comparing it to what it wrote.
    /// Exactly one of two racing claims survives that comparison.
    ///
    /// #760/#724 review round 3 BLOCKING 1: `inFlightMigrations` maps to a per-attempt token, not a
    /// bare presence marker, so every release (`finalizeAttempt`, the held-lock short-circuit below,
    /// and [#releaseFenceOnLockFailure]) is a `remove(key, token)` compare-and-remove — an attempt can
    /// only ever clear the ONE fence entry it itself claimed, never a later attempt's. That matters here
    /// specifically because the lock Put below is now bounded by a timeout: a lock write that fails or
    /// never settles must still release the fence, and doing so unconditionally (bare `remove(key)`)
    /// would risk tearing down a fresh attempt's fence if that cleanup ever ran late.
    ///
    /// #3754 (F): a dispatch already past its scheduler read when [#stop()] ran reaches here with the lifetime ended,
    /// and refuses BEFORE claiming the fence or the lock: past this point migration scripts run on the database and
    /// cannot be recalled. A second check directly before the claim Put (after the fence and the lock read) refuses a
    /// stop that landed in between, releasing the fence it took. This narrows the window, it does not close it: a stop
    /// that lands after that check, between it and the Put's submission or after the claim, still lets the script run
    /// under a lock that is no longer renewed and lapses by TTL. The lock claim is VersionFenced against another node,
    /// but nothing at the receiver refuses "this node is stopping", which is reported as a fence site rather than
    /// designed here. The refusal is [SchemaError.OrchestratorStopped], not `LockAcquisitionFailed`: it fails before
    /// `runMigration`, so it records no failure, schedules no retry, writes no KV, and does not read as a lock conflict.
    private Promise<Unit> acquireLock(String datasourceName, Object attemptToken) {
        if (lifetime.isEnded()) {
            return SchemaError.OrchestratorStopped.orchestratorStopped(datasourceName).promise();
        }

        if (inFlightMigrations.putIfAbsent(datasourceName, attemptToken) != null) {
            return SchemaError.LockAcquisitionFailed.lockAcquisitionFailed(datasourceName).promise();
        }

        cancelScheduledRetry(datasourceName);
        var lockKey = SchemaMigrationLockKey.schemaMigrationLockKey(datasourceName);
        var committed = committedLock(lockKey);

        if (committed.filter(lock -> lock.expiresAt() > timing.clock()
                                                              .getAsLong()).isPresent()) {
            inFlightMigrations.remove(datasourceName, attemptToken);

            return SchemaError.LockAcquisitionFailed.lockAcquisitionFailed(datasourceName).promise();
        }

        var now = timing.clock().getAsLong();
        var lockValue = new SchemaMigrationLockValue(datasourceName,
                                                     self,
                                                     now,
                                                     now + timing.ttlMs(),
                                                     committed.map(SchemaMigrationLockValue::nextVersion)
                                                              .or(SchemaMigrationLockValue.FIRST_VERSION));
        KVCommand<AetherKey> command = new Put<>(lockKey, lockValue);

        if (lifetime.isEnded()) {
            return releaseFenceOnLockFailure(datasourceName,
                                             attemptToken,
                                             SchemaError.OrchestratorStopped.orchestratorStopped(datasourceName)).promise();
        }
        // #760/#724 review round 3 BLOCKING 1: bounded the same way as the migration itself
        // (schemaManager.policy().migrationTimeout(), read once per attempt) — before this, a lock Put
        // that failed or never settled left `inFlightMigrations` claimed forever, since `finalizeAttempt`
        // (the only release site) is nested inside THIS call's success branch and never runs on its
        // failure. `mapError` is used, not `onFailure`/`onResultRun`, for the same DEPENDENT-ordering
        // reason as `handleMigrationFailure` above: an immediate external retry reacting to this
        // failure must see the fence already released, not race an async cleanup callback.
        return cluster.apply(List.of(command))
                      .timeout(schemaManager.policy().migrationTimeout())
                      .flatMap(_ -> confirmLockClaim(datasourceName, lockKey, lockValue))
                      .map(_ -> startLease(attemptToken, lockKey, lockValue))
                      .mapError(cause -> releaseFenceOnLockFailure(datasourceName, attemptToken, cause));
    }

    /// The claim landed iff the committed value IS the one this attempt wrote (the applier drops a
    /// fenced-out write without a result the submitter can attribute — see [VersionFenced]). An
    /// absent key also fails here: the winner may already have released by the time the loser reads.
    private Promise<Unit> confirmLockClaim(String datasourceName,
                                           SchemaMigrationLockKey lockKey,
                                           SchemaMigrationLockValue lockValue) {
        return committedLock(lockKey).filter(lockValue::equals)
                            .map(_ -> Promise.unitPromise())
                            .or(() -> SchemaError.LockAcquisitionFailed.lockAcquisitionFailed(datasourceName).promise());
    }

    private Cause releaseFenceOnLockFailure(String datasourceName, Object attemptToken, Cause cause) {
        inFlightMigrations.remove(datasourceName, attemptToken);

        return cause;
    }

    private void cancelScheduledRetry(String datasourceName) {
        Option.option(scheduledRetries.remove(datasourceName)).onPresent(Handle::cancel);
    }

    private Option<SchemaMigrationLockValue> committedLock(SchemaMigrationLockKey lockKey) {
        return kvStore.get(lockKey)
                      .filter(SchemaMigrationLockValue.class::isInstance)
                      .map(SchemaMigrationLockValue.class::cast);
    }

    /// #806: the lease of ONE attempt, keyed by its token (never by datasource: a late `finalizeAttempt`
    /// of a failed attempt must not stop the renewal of a later attempt that has since claimed the same
    /// datasource). The lock's version chain NEVER restarts — release is a tombstone write, not a Remove,
    /// and a bare Remove is refused ([WitnessedRemoval]) — so every value this attempt ever writes carries
    /// its claim's `heldBy` and `acquiredAt` and a version at or above the claim's, and no other claim can
    /// match all three. That makes ownership a property of the committed value alone: a renewal Put that
    /// timed out and lands late is still recognised, and one landing after a successor's claim is fenced
    /// out by version. The monitor serialises renewal start against release so a release never reads
    /// `renewing` between a renewal's check of `released` and its publication of the Put.
    private static final class Lease {
        final SchemaMigrationLockKey key;
        final SchemaMigrationLockValue claimed;
        boolean released;
        boolean lost;
        Handle next;
        Promise<Unit> renewing = Promise.unitPromise();

        Lease(SchemaMigrationLockKey key, SchemaMigrationLockValue claimed) {
            this.key = key;
            this.claimed = claimed;
        }

        boolean owns(SchemaMigrationLockValue committed) {
            return committed.heldBy()
                            .equals(claimed.heldBy())
                   && committed.acquiredAt() == claimed.acquiredAt()
                   && committed.lockVersion() >= claimed.lockVersion();
        }
    }

    private Unit startLease(Object attemptToken, SchemaMigrationLockKey lockKey, SchemaMigrationLockValue claimed) {
        var lease = new Lease(lockKey, claimed);

        leases.put(attemptToken, lease);
        scheduleRenewal(lease);

        return unit();
    }

    private void scheduleRenewal(Lease lease) {
        synchronized (lease) {
            if (!lease.released && !lease.lost) {
                lease.next = lifetime.schedule(_ -> renew(lease),
                                               timeSpan(timing.ttlMs() / 3).millis());
            }
        }
    }

    private void renew(Lease lease) {
        synchronized (lease) {
            if (lease.released) {
                return;
            }

            lease.renewing = renewalPut(lease).fold(_ -> rescheduleRenewal(lease));
        }
    }

    /// DEPENDENT, not `onResultRun`: the next tick is registered before the renewal's promise settles, so
    /// a release waiting on that promise never races a tick that is about to be scheduled.
    private Promise<Unit> rescheduleRenewal(Lease lease) {
        scheduleRenewal(lease);

        return Promise.unitPromise();
    }

    /// One owner-fenced renewal: a Put of the next version in the chain, built on the committed value and
    /// sent only while that value is this attempt's own. Never fails — a Put that errors or times out is
    /// retried from whatever is committed at the next tick. A committed value this attempt did not write
    /// means a successor took the lock after the lease lapsed: the attempt keeps running — a script cannot
    /// be recalled from the database — but stops renewing, says so, and writes no release.
    private Promise<Unit> renewalPut(Lease lease) {
        var committed = committedLock(lease.key).filter(lease::owns);

        if (committed.isEmpty()) {
            markLost(lease, committedLock(lease.key));

            return Promise.unitPromise();
        }

        var renewed = committed.map(current -> successor(current,
                                                         timing.clock().getAsLong() + timing.ttlMs()))
                               .unwrap();
        KVCommand<AetherKey> command = new Put<>(lease.key, renewed);
        // #3754 (F, receiver fence already present): other nodes write this key after a lapse, and `SchemaMigrationLockValue`
        // is VersionFenced, so the applier refuses a non-successor write; that fence stays the enforcer. This check only
        // narrows the window left by a tick whose wrapper read preceded [#stop()]: a renewal Put after the node stopped
        // would keep a lock alive that nobody renews or releases once the node is gone.
        return lifetime.isEnded()
               ? Promise.unitPromise()
               : cluster.apply(List.of(command))
                        .timeout(timeSpan(timing.renewalTimeoutMs()).millis())
                        .fold(_ -> Promise.unitPromise());
    }

    private SchemaMigrationLockValue successor(SchemaMigrationLockValue current, long expiresAt) {
        return new SchemaMigrationLockValue(current.datasourceName(),
                                            self,
                                            current.acquiredAt(),
                                            expiresAt,
                                            current.nextVersion());
    }

    private void markLost(Lease lease, Option<SchemaMigrationLockValue> committed) {
        synchronized (lease) {
            lease.lost = true;
        }

        log.error("Schema migration lease for '{}' was lost: committed lock is {} — this attempt keeps running but no longer holds the lock",
                  lease.key.datasourceName(),
                  committed.map(Object::toString).or("absent"));
    }

    /// Release is a fenced TOMBSTONE: the next version in the chain with `expiresAt = 0`, written only
    /// while the committed value is this attempt's own. Never a Remove: a removed key restarts its chain
    /// at `FIRST_VERSION`, and a renewal of this attempt still in flight would then land as the successor
    /// of the NEXT holder's first claim and overwrite it. It waits for an in-flight renewal first, so that
    /// renewal cannot land after the tombstone and leave a live lock nobody renews. The attempt's lease is
    /// looked up by token; an absent lease (already released, or the claim never confirmed) is a no-op,
    /// which also makes a second release harmless.
    private Promise<Unit> releaseLock(Object attemptToken) {
        return Option.option(leases.remove(attemptToken))
                     .map(this::releaseLease)
                     .or(Promise::unitPromise);
    }

    private Promise<Unit> releaseLease(Lease lease) {
        Promise<Unit> inFlight;

        synchronized (lease) {
            lease.released = true;
            Option.option(lease.next).onPresent(Handle::cancel);
            inFlight = lease.renewing;
        }

        return inFlight.fold(_ -> writeTombstone(lease));
    }

    private Promise<Unit> writeTombstone(Lease lease) {
        return committedLock(lease.key).filter(lease::owns)
                            .map(current -> putLock(lease.key,
                                                    successor(current, 0L)))
                            .or(Promise::unitPromise);
    }

    private Promise<Unit> putLock(SchemaMigrationLockKey lockKey, SchemaMigrationLockValue value) {
        KVCommand<AetherKey> command = new Put<>(lockKey, value);

        return cluster.apply(List.of(command))
                      .mapToUnit();
    }

    private Promise<Unit> updateStatus(String datasourceName, SchemaVersionValue current, SchemaStatus newStatus) {
        return updateStatusWithAttempt(datasourceName, current, newStatus, current.attemptCount());
    }

    private Promise<Unit> updateStatusWithAttempt(String datasourceName,
                                                  SchemaVersionValue current,
                                                  SchemaStatus newStatus,
                                                  int attemptCount) {
        return writeRecord(current,
                           SchemaVersionValue.schemaVersionValue(datasourceName,
                                                                 current.currentVersion(),
                                                                 current.lastMigration(),
                                                                 newStatus,
                                                                 current.artifactCoords(),
                                                                 current.owningBlueprint(),
                                                                 attemptCount,
                                                                 current.reachedBy()));
    }

    /// Every status and outcome of an attempt that started from `base` (#4334). A write refused as older than a newer one is decided again
    /// from the committed record: `updated` is there already, or the record is still this attempt's own and `updated` is written again, or
    /// somebody else changed it (a republish, an operator) and it is kept.
    private Promise<Unit> writeRecord(SchemaVersionValue base, SchemaVersionValue updated) {
        var key = SchemaVersionKey.schemaVersionKey(base.datasourceName());
        var write = new Decision.Write<AetherKey, Unit>(List.of(new Put<>(key, updated)), _ -> unit());

        return DecidedWrite.<AetherKey, SchemaVersionValue, Unit> decidedWrite(cluster::apply,
                                                                               List.of(key),
                                                                               SchemaVersionValue.class,
                                                                               held -> recordOver(base,
                                                                                                  updated,
                                                                                                  write,
                                                                                                  held.getFirst()))
                           .submit(write);
    }

    private static Decision<AetherKey, Unit> recordOver(SchemaVersionValue base,
                                                        SchemaVersionValue updated,
                                                        Decision.Write<AetherKey, Unit> write,
                                                        Option<SchemaVersionValue> held) {
        if (held.filter(updated::sameButTime).isPresent()) {
            return new Decision.Done<>(unit());
        }

        return held.filter(record -> isOwnRecord(base, record))
                   .isPresent()
               ? write
               : new Decision.GiveUp<>(SchemaError.RecordSuperseded.recordSuperseded(base.datasourceName(),
                                                                                     updated.status(),
                                                                                     held.map(SchemaVersionValue::status)
                                                                                         .or(SchemaStatus.UNKNOWN)));
    }

    /// The record the attempt read, or the MIGRATING it wrote over a PENDING one.
    private static boolean isOwnRecord(SchemaVersionValue base, SchemaVersionValue held) {
        return held.sameButTime(base) || base.status() == SchemaStatus.PENDING && held.sameButTime(base.withStatus(SchemaStatus.MIGRATING));
    }

    private Promise<Unit> resolveAndParseMigrations(String datasourceName, SchemaVersionValue value) {
        return Option.option(value.artifactCoords())
                     .filter(Verify.Is::present)
                     .map(coords -> resolveDeclaredMigrations(datasourceName, value, coords))
                     .or(() -> unresolvedArtifactCoords(datasourceName, value));
    }

    private Promise<Unit> resolveDeclaredMigrations(String datasourceName,
                                                    SchemaVersionValue value,
                                                    String artifactCoords) {
        return Artifact.artifact(artifactCoords)
                       .async()
                       .flatMap(this::resolveArtifactBytes)
                       .flatMap(jarBytes -> BlueprintArtifactParser.parse(jarBytes).async())
                       .flatMap(artifact -> executeMigrationsFromArtifact(datasourceName, value, artifact));
    }

    private Promise<byte[]> resolveArtifactBytes(Artifact artifact) {
        return Repository.orElseWhenAbsent(Repository.orElseWhenAbsent(repository.locate(artifact, "blueprint")
                                                                                 .flatMap(SchemaOrchestratorServiceInstance::readLocationBytes),
                                                                       () -> repository.locate(artifact)
                                                                                       .flatMap(SchemaOrchestratorServiceInstance::readLocationBytes)),
                                           () -> artifactStore.resolve(artifact));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Promise<byte[]> readLocationBytes(Location location) {
        return Promise.lift(Causes::fromThrowable, () -> readStreamBytes(location));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static byte[] readStreamBytes(Location location) throws Exception {
        try (var stream = location.url().openStream()) {
            return stream.readAllBytes();
        }
    }

    /// A schema version record exists only because the deploying blueprint artifact declared
    /// migrations for this datasource (`BlueprintService.buildSchemaMigrationCommands`), and every
    /// writer of the record carries the coordinates forward. Absent coordinates on a record that
    /// declares a migration set therefore mean the declared scripts can no longer be located — not
    /// "this datasource has no migrations", which is expressed by the *absence* of the record and
    /// short-circuits in `migrateIfNeeded`.
    private static Promise<Unit> unresolvedArtifactCoords(String datasourceName, SchemaVersionValue value) {
        return declaresMigrations(value)
               ? SchemaError.MigrationArtifactUnresolved.migrationArtifactUnresolved(datasourceName,
                                                                                     value.currentVersion(),
                                                                                     declaredMigration(value))
                                                        .promise()
               : noDeclaredMigrations(datasourceName);
    }

    /// The recorded coordinates resolved and parsed, but the artifact holds no scripts for a
    /// datasource that declared them — the resolved artifact is not the one the deploy declared
    /// against (republished coordinates, or a fallback that located a different jar).
    private static Promise<Unit> unavailableMigrationSet(String datasourceName, SchemaVersionValue value) {
        return declaresMigrations(value)
               ? SchemaError.MigrationSetUnavailable.migrationSetUnavailable(datasourceName,
                                                                             value.artifactCoords(),
                                                                             value.currentVersion())
                                                    .promise()
               : noDeclaredMigrations(datasourceName);
    }

    private static Promise<Unit> noDeclaredMigrations(String datasourceName) {
        log.debug("Datasource '{}' declares no schema migrations — nothing to apply", datasourceName);

        return Promise.success(unit());
    }

    /// The migration set recorded at deploy time: `currentVersion` is the highest `V<n>__` script
    /// found in the artifact and `lastMigration` its filename, so either being populated means the
    /// deploy expected scripts to run.
    private static boolean declaresMigrations(SchemaVersionValue value) {
        return value.currentVersion() > 0 || Verify.Is.present(value.lastMigration());
    }

    private static String declaredMigration(SchemaVersionValue value) {
        return Option.option(value.lastMigration()).or("");
    }

    private Promise<Unit> executeMigrationsFromArtifact(String datasourceName,
                                                        SchemaVersionValue value,
                                                        BlueprintArtifact artifact) {
        return Option.option(artifact.schemaMigrations().get(datasourceName))
                     .filter(list -> !list.isEmpty())
                     .map(scripts -> provisionAndMigrate(datasourceName,
                                                         scripts,
                                                         value.owningBlueprint()))
                     .or(() -> unavailableMigrationSet(datasourceName, value));
    }

    /// The schema version record's `owningBlueprint` is the blueprint whose artifact declared these
    /// scripts, so it is the identity claimed against the physical database's `aether_schema_owner`
    /// row — a second blueprint whose node config section resolves to the SAME database is refused
    /// there, where the publish-time name comparison could not see it.
    private Promise<Unit> provisionAndMigrate(String datasourceName, List<MigrationEntry> scripts, BlueprintId owner) {
        log.info("Executing {} migration scripts for datasource '{}'", scripts.size(), datasourceName);

        return provisionConnector(datasourceName).flatMap(connector -> schemaManager.migrate(datasourceName,
                                                                                             scripts,
                                                                                             connector,
                                                                                             self.id(),
                                                                                             owner)
                                                                                    .onSuccess(result -> logMigrationSuccess(datasourceName,
                                                                                                                             result))
                                                                                    .mapToUnit()
                                                                                    .onResultRun(() -> releaseConnectorSilently(datasourceName)));
    }

    private Promise<SqlConnector> provisionConnector(String datasourceName) {
        return connectionProvider.connector(datasourceName)
                                 .onFailure(cause -> log.info("No database config for '{}': {} — skipping migration",
                                                              datasourceName,
                                                              cause.message()))
                                 .flatMap(connector -> warnIfUnfenced(datasourceName, connector));
    }

    /// FDB-2a ruling: a PostgreSQL-configured CockroachDB has no tier-1 fence ([MigrationFence#runsUnfenced]) and runs
    /// its schema operations unfenced until FDB-2b; it never does so silently: every operation raises
    /// [OperatorWarningCode#SCHEMA_MIGRATION_UNFENCED] (and the runner logs its own warning).
    ///
    /// FER (degrade forward) on the probe's own failure: the operation proceeds and its fence acquire probes the engine
    /// again, failing typed if the database is unreachable; only this warning is lost for that operation, and the probe
    /// failure is logged.
    private Promise<SqlConnector> warnIfUnfenced(String datasourceName, SqlConnector connector) {
        return MigrationFence.runsUnfenced(connector)
                             .map(unfenced -> raiseIfUnfenced(datasourceName, unfenced))
                             .onFailure(cause -> log.info("Fence-tier probe for '{}' failed, proceeding: {}",
                                                          datasourceName,
                                                          cause.message()))
                             .recover(_ -> unit())
                             .map(_ -> connector);
    }

    private Unit raiseIfUnfenced(String datasourceName, boolean unfenced) {
        return unfenced
               ? raiseUnfenced(datasourceName)
               : raiseFencedIfRecovering(datasourceName);
    }

    private Unit raiseUnfenced(String datasourceName) {
        unfencedRaised.add(datasourceName);

        return OperatorWarnings.raise(log,
                                      warningSink.get(),
                                      OperatorWarningCode.SCHEMA_MIGRATION_UNFENCED,
                                      datasourceName,
                                      "Schema operation on '{}' runs WITHOUT a database fence: a PostgreSQL-configured CockroachDB has no tier-1 lock (FDB-2b adds one); only the cluster's KV lease keeps two runners apart",
                                      datasourceName);
    }

    /// A schema operation that runs fenced closes a raised [OperatorWarningCode#SCHEMA_MIGRATION_UNFENCED] for its datasource.
    private Unit raiseFencedIfRecovering(String datasourceName) {
        return unfencedRaised.remove(datasourceName)
               ? OperatorWarnings.raise(log,
                                        warningSink.get(),
                                        OperatorWarningCode.SCHEMA_MIGRATION_FENCED,
                                        datasourceName,
                                        "Schema operation on '{}' runs fenced again",
                                        datasourceName)
               : unit();
    }

    private static void logMigrationSuccess(String datasourceName, AetherSchemaManager.SchemaResult result) {
        log.info("Schema migration for '{}': {} scripts applied, now at version {}",
                 datasourceName,
                 result.appliedCount(),
                 result.currentVersion());
    }

    private void releaseConnectorSilently(String datasourceName) {
        connectionProvider.release(datasourceName)
                          .onFailure(c -> log.warn("Failed to release connector for '{}': {}",
                                                   datasourceName,
                                                   c.message()));
    }

    private Promise<Unit> markCompleted(String datasourceName, SchemaVersionValue value, long startTime) {
        var durationMs = System.currentTimeMillis() - startTime;

        emitMigrationCompleted(datasourceName, value, 0, value.currentVersion(), durationMs);

        return updateStatus(datasourceName, value, SchemaStatus.COMPLETED);
    }
}

/// #806: the lease's sources of time, injectable so a test steps them by hand instead of sleeping.
/// `renewalTimeoutMs` bounds one renewal Put; a renewal that exceeds it is abandoned by its submitter but
/// may still be decided later, which the ownership rule on [SchemaOrchestratorServiceInstance] tolerates.
/// #3754: `lifetimes` makes the instance's one [OwnerLifetime]; production schedules on the shared scheduler, a test
/// supplies `OwnerLifetime.ownerLifetime(seam)` over a hand-stepped seam.
record LeaseTiming(long ttlMs, long renewalTimeoutMs, LongSupplier clock, Supplier<OwnerLifetime> lifetimes) {
    static LeaseTiming standard() {
        return withTtl(SchemaOrchestratorService.LOCK_TTL_MS);
    }

    static LeaseTiming withTtl(long ttlMs) {
        return new LeaseTiming(ttlMs, ttlMs, System::currentTimeMillis, OwnerLifetime::ownerLifetime);
    }
}
