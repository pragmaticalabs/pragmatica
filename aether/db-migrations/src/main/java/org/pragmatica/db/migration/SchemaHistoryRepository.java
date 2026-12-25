// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.pragmatica.db.migration.ParsedMigration.MigrationType;
import org.pragmatica.db.migration.SchemaHistoryEvolution.Step;
import org.pragmatica.db.migration.SchemaHistoryRepository.MigrationProgress;
import org.pragmatica.db.migration.SchemaHistoryRepository.MigrationStatus;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PgSchemaName;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.SqlStates;

import static org.pragmatica.db.migration.MigrationError.HistoryRowCollision.historyRowCollision;
import static org.pragmatica.db.migration.MigrationError.HistoryTableOutdated.historyTableOutdated;
import static org.pragmatica.db.migration.MigrationError.RecordedScriptNameTooLong.recordedScriptNameTooLong;
import static org.pragmatica.db.migration.MigrationError.PhysicalDatasourceOwnershipConflict.physicalDatasourceOwnershipConflict;
import static org.pragmatica.lang.Result.all;


public interface SchemaHistoryRepository {
    Promise<Unit> bootstrap(SqlConnector connector);
    /// Single-migrator claim on the PHYSICAL database (#566). Creates
    /// [SchemaHistoryEvolution#OWNER_TABLE] `IF NOT EXISTS`, reads its single row and either records
    /// `owner`'s `ArtifactBase` (no row yet) or accepts/refuses the caller against the recorded one:
    /// - absent ⇒ INSERT the versionless `owner` coordinate and succeed — this blueprint now owns the database;
    /// - present and equal to the versionless `owner` coordinate ⇒ succeed — the same owner advancing its own schema
    ///   (`my-app:1.0.1` over rows written by `my-app:1.0.0` compares equal, version stripped, just
    ///   as `BlueprintService.ensureDatasourceUnclaimed` does at publish time);
    /// - present and different ⇒ fail with [MigrationError.PhysicalDatasourceOwnershipConflict].
    ///
    /// Called immediately after [#bootstrap] and BEFORE [#queryApplied], so a refused claim writes no
    /// history rows and applies no migrations. `datasourceName` is carried only to name the offending
    /// node config section in the cause — the claim itself is keyed by the database's own identity.
    Promise<Unit> claimOwnership(SqlConnector connector, String datasourceName, String owner);
    Promise<List<AppliedMigration>> queryApplied(SqlConnector connector);
    Promise<Unit> recordMigration(SqlConnector connector, AppliedMigration migration);
    /// Records an applied repeatable script in place of its own earlier row: the one with checksum `replaced`.
    Promise<Unit> recordRepeatable(SqlConnector connector, AppliedMigration migration, Option<Long> replaced);
    Promise<Unit> removeMigration(SqlConnector connector, HistoryKey key);
    Promise<Option<Long>> queryRepeatableChecksum(SqlConnector connector, String script);
    /// Autocommit-checkpoint write (#338-B2): UPSERT an `IN_PROGRESS` history row for the
    /// migration's `(version, type)` with `statements_completed = 0` before the autocommit loop
    /// begins. The descriptive fields (`description`/`script`/`checksum`/`applied_by`) and the
    /// initial `applied_at` are filled now; `execution_ms` is recorded as `0` and the row is
    /// finalized later by [#finalizeSuccess]. The PK is `(version, type)`, so the write is a
    /// delete-then-insert to be safe across a re-entered run.
    Promise<Unit> recordInProgress(SqlConnector connector, AppliedMigration migration, int totalStatements);
    /// Autocommit-checkpoint advance (#338-B2): `UPDATE statements_completed = ?` for the
    /// `IN_PROGRESS` row identified by `(version, type)`. Each call is its own auto-commit, so the
    /// checkpoint advances durably as each statement self-commits.
    Promise<Unit> updateProgress(SqlConnector connector, HistoryKey key, int statementsCompleted);
    /// Autocommit-checkpoint state change (#338-B2): `UPDATE status = ?` for the row identified by
    /// `(version, type)`. Used to mark a partially-applied migration `FAILED` on error.
    Promise<Unit> markStatus(SqlConnector connector, HistoryKey key, String status);
    /// Autocommit-success finalize (#338-B2): transitions the existing `IN_PROGRESS` row for
    /// `(version, type)` to `SUCCESS`, filling the complete record (`checksum`, `applied_at`,
    /// `execution_ms`) and setting `statements_completed = totalStatements`. This is an `UPDATE` of
    /// the row [#recordInProgress] already inserted — NOT a second `INSERT` (which would conflict on
    /// the `(version, type)` PK). The transactional path uses [#recordMigration] instead.
    Promise<Unit> finalizeSuccess(SqlConnector connector, AppliedMigration migration, int totalStatements);
    /// Autocommit-resume gate read (#338-B2): returns the checkpoint state for `(version, type)` —
    /// its `status`, `statements_completed`, and stored `checksum` — or [Option#none()] when no row
    /// exists (a fresh run). A `SUCCESS` row means the migration is already fully applied; an
    /// `IN_PROGRESS` or `FAILED` row means it can be resumed from `statements_completed`, provided
    /// the stored `checksum` still matches the current script (a changed script is a
    /// modified-after-applied error, not a resume).
    Promise<Option<MigrationProgress>> queryProgress(SqlConnector connector, HistoryKey key);

    static SchemaHistoryRepository schemaHistoryRepository() {
        return schemaHistoryRepository(Option.none());
    }

    /// A repository whose history, meta and owner tables live in `schema` (#2100 E-B): each schema carries its own
    /// version sequence and ownership claim. With `none` it is the unscoped repository of [#schemaHistoryRepository()].
    /// Creating the schema itself is the migration runner's step, not the repository's.
    static SchemaHistoryRepository schemaHistoryRepository(Option<PgSchemaName> schema) {
        return new DefaultSchemaHistoryRepository(schema);
    }

    /// The `status` values of a history row, tracked by the B1 `status` column. A normally-recorded
    /// (transactional) row defaults to [#SUCCESS]; the autocommit checkpoint path moves a row
    /// [#IN_PROGRESS] ⇒ [#SUCCESS] on completion or ⇒ [#FAILED] on a partial failure.
    interface MigrationStatus {
        String SUCCESS = "SUCCESS";
        String IN_PROGRESS = "IN_PROGRESS";
        String FAILED = "FAILED";
    }

    /// The resumable checkpoint state of an autocommit migration, read by [#queryProgress].
    ///
    /// @param status               one of [MigrationStatus#SUCCESS], [MigrationStatus#IN_PROGRESS],
    ///                             [MigrationStatus#FAILED]
    /// @param statementsCompleted  how many statements have durably self-committed so far
    /// @param checksum             the script checksum stored when the row was written, compared
    ///                             against the current script before a resume to reject a changed
    ///                             script (a modified-after-applied error, not a resume)
    record MigrationProgress(String status, int statementsCompleted, long checksum) {
        public static MigrationProgress migrationProgress(String status, int statementsCompleted, long checksum) {
            return new MigrationProgress(status, statementsCompleted, checksum);
        }
    }

    /// The full primary key of one history row. A repeatable is identified by its script name (all repeatables are
    /// version 0); every other row by `(version, type)`, whatever its script is called.
    record HistoryKey(int version, MigrationType type, String scriptKey) {
        public static HistoryKey historyKey(int version, MigrationType type, String script) {
            return new HistoryKey(version,
                                  type,
                                  type == MigrationType.REPEATABLE
                                  ? script
                                  : SchemaHistoryEvolution.NO_SCRIPT_KEY);
        }
    }

    record AppliedMigration(int version,
                            MigrationType type,
                            String description,
                            String script,
                            long checksum,
                            String appliedBy,
                            long appliedAt,
                            int executionMs) {
        public static AppliedMigration appliedMigration(int version,
                                                        MigrationType type,
                                                        String description,
                                                        String script,
                                                        long checksum,
                                                        String appliedBy,
                                                        long appliedAt,
                                                        int executionMs) {
            return new AppliedMigration(version, type, description, script, checksum, appliedBy, appliedAt, executionMs);
        }

        public HistoryKey key() {
            return HistoryKey.historyKey(version, type, script);
        }
    }
}

final class DefaultSchemaHistoryRepository implements SchemaHistoryRepository {
    private static final RowMapper<Integer> SCHEMA_VERSION_MAPPER = row -> row.getInt("schema_version");
    private static final RowMapper<String> SCRIPT_KEY_MAPPER = row -> row.getString("script_key");
    private static final RowMapper<String> SCRIPT_MAPPER = row -> row.getString("script");
    private static final RowMapper<Long> PRESENT_MAPPER = row -> row.getLong("present");

    private static final RowMapper<PrimaryKey> PRIMARY_KEY_MAPPER = row -> all(row.getString("constraint_name"),
                                                                               row.getLong("keyed")).map(PrimaryKey::primaryKey);

    /// The history table's primary key; `keyed` is above zero once it holds `script_key`.
    private record PrimaryKey(String name, long keyed) {
        static PrimaryKey primaryKey(String name, long keyed) {
            return new PrimaryKey(name, keyed);
        }
    }

    private static final RowMapper<String> OWNER_BASE_MAPPER = row -> row.getString("blueprint_base");

    private final Option<PgSchemaName> schema;
    private final String metaTable;
    private final String ownerTable;
    private final String queryMetaSql;
    private final String insertMetaSql;
    private final String updateMetaSql;
    private final String queryOwnerSql;
    private final String insertOwnerSql;
    private final String queryAppliedSql;
    private final String insertSql;
    private final String insertProgressSql;
    private final String updateProgressSql;
    private final String updateStatusSql;
    private final String finalizeSuccessSql;
    private final String queryProgressSql;
    private final String deleteSql;
    private final String deleteUnfinishedSql;
    private final String deleteReplacedSql;
    private final String queryRepeatableSql;
    private final String probeShapeSql;

    /// Every statement is rendered once against `schema`: with `none` each is byte-identical to the unscoped form
    /// (pinned by `SchemaHistoryStatementsFixtureTest`), with a schema every history, meta and owner table is
    /// qualified by it, so a schema carries its own version sequence and its own ownership claim.
    DefaultSchemaHistoryRepository(Option<PgSchemaName> schema) {
        var history = SchemaHistoryEvolution.qualified(schema, SchemaHistoryEvolution.HISTORY_TABLE);

        this.schema = schema;
        this.metaTable = SchemaHistoryEvolution.qualified(schema, SchemaHistoryEvolution.META_TABLE);
        this.ownerTable = SchemaHistoryEvolution.qualified(schema, SchemaHistoryEvolution.OWNER_TABLE);
        this.queryMetaSql = "SELECT schema_version FROM " + metaTable;
        this.insertMetaSql = "INSERT INTO " + metaTable + " (schema_version) VALUES (?)";
        this.updateMetaSql = "UPDATE " + metaTable + " SET schema_version = ?";
        this.queryOwnerSql = "SELECT blueprint_base FROM " + ownerTable;
        this.insertOwnerSql = "INSERT INTO " + ownerTable + " (blueprint_base) VALUES (?)";
        this.queryAppliedSql = "SELECT version, type, description, script, checksum, applied_by, applied_at, execution_ms "
                             + "FROM " + history
                             + " WHERE status = 'SUCCESS' ORDER BY version";
        this.insertSql = "INSERT INTO " + history
                       + " (version, type, description, script, checksum, applied_by, applied_at, execution_ms, script_key) "
                       + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        this.insertProgressSql = "INSERT INTO " + history
                               + " "
                               + "(version, type, description, script, checksum, applied_by, applied_at, execution_ms, status, statements_completed, script_key) "
                               + "VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 0, ?)";
        this.updateProgressSql = "UPDATE " + history
                               + " SET statements_completed = ? "
                               + "WHERE version = ? AND type = ? AND script_key = ?";
        this.updateStatusSql = "UPDATE " + history + " SET status = ? WHERE version = ? AND type = ? AND script_key = ?";
        this.finalizeSuccessSql = "UPDATE " + history
                                + " "
                                + "SET status = ?, checksum = ?, applied_at = ?, execution_ms = ?, statements_completed = ? "
                                + "WHERE version = ? AND type = ? AND script_key = ?";
        this.queryProgressSql = "SELECT status, statements_completed, checksum FROM " + history
                              + " "
                              + "WHERE version = ? AND type = ? AND script_key = ?";
        this.deleteSql = "DELETE FROM " + history + " WHERE version = ? AND type = ? AND script_key = ?";
        this.deleteUnfinishedSql = deleteSql + " AND status <> 'SUCCESS'";
        this.deleteReplacedSql = deleteSql + " AND (status <> 'SUCCESS' OR checksum = ?)";
        this.queryRepeatableSql = "SELECT checksum FROM " + history
                                + " WHERE version = 0 AND type = 'REPEATABLE' AND script_key = ? AND status = 'SUCCESS'";
        this.probeShapeSql = "SELECT script_key FROM " + history + " WHERE 1 = 0";
    }

    private static final RowMapper<SchemaHistoryRepository.AppliedMigration> APPLIED_MIGRATION_MAPPER = row -> all(row.getInt("version"),
                                                                                                                   row.getString("type")
                                                                                                                      .map(MigrationType::valueOf),
                                                                                                                   row.getString("description"),
                                                                                                                   row.getString("script"),
                                                                                                                   row.getLong("checksum"),
                                                                                                                   row.getString("applied_by"),
                                                                                                                   row.getLong("applied_at"),
                                                                                                                   row.getInt("execution_ms")).map(SchemaHistoryRepository.AppliedMigration::new);

    private static final RowMapper<Long> CHECKSUM_MAPPER = row -> row.getLong("checksum");

    private static final RowMapper<MigrationProgress> PROGRESS_MAPPER = row -> all(row.getString("status"),
                                                                                   row.getInt("statements_completed"),
                                                                                   row.getLong("checksum")).map(MigrationProgress::new);

    /// Bootstraps the `aether_schema_history` table via internally-versioned, self-evolving DDL
    /// (#338-B1): create the fixed meta table `IF NOT EXISTS`, read its current internal version
    /// (absent ⇒ 0), run every [SchemaHistoryEvolution] step from `version + 1` to
    /// [SchemaHistoryEvolution#LATEST_VERSION], then persist the latest version. A cluster already
    /// at the latest version runs no evolution DDL — the flow is idempotent.
    @Override
    public Promise<Unit> bootstrap(SqlConnector connector) {
        return connector.update(SchemaHistoryEvolution.createMetaTableSql(connector.databaseType(),
                                                                          schema))
                        .flatMap(_ -> readSchemaVersion(connector))
                        .flatMap(version -> evolveFrom(connector, version))
                        .flatMap(_ -> requireCurrentShape(connector));
    }

    /// A history table without `script_key` here is one an earlier version created on an engine that does not
    /// [SchemaHistoryEvolution#evolves]. It is refused by name. Any other failure of the probe (a lost session) passes
    /// through unchanged.
    private Promise<Unit> requireCurrentShape(SqlConnector connector) {
        return connector.queryOptional(probeShapeSql, SCRIPT_KEY_MAPPER)
                        .mapError(this::outdatedOr)
                        .mapToUnit();
    }

    private Cause outdatedOr(Cause cause) {
        return isMissingColumn(cause)
               ? historyTableOutdated(SchemaHistoryEvolution.qualified(schema, SchemaHistoryEvolution.HISTORY_TABLE),
                                      cause.message())
               : cause;
    }

    /// SQLSTATE class 42 (PostgreSQL 42703, MySQL and SQL Server 42S22, Oracle 42000); SQLite reports no SQLSTATE, and the SQL Server
    /// driver reports the missing column outside class 42. Other failures must not match: the recovery drops the table.
    private static boolean isMissingColumn(Cause cause) {
        return cause instanceof DatabaseConnectorError error && (error.sqlState()
                                                                      .filter(state -> state.startsWith("42"))
                                                                      .isPresent() || error.message()
                                                                                           .contains("no such column") || error.message()
                                                                                                                               .contains("Invalid column name 'script_key'"));
    }

    private Promise<Integer> readSchemaVersion(SqlConnector connector) {
        return connector.queryOptional(queryMetaSql, SCHEMA_VERSION_MAPPER)
                        .map(stored -> stored.or(0));
    }

    /// The meta version is raised only after every change of this run, so a stopped run is taken up again.
    private Promise<Unit> evolveFrom(SqlConnector connector, int currentVersion) {
        return currentVersion >= SchemaHistoryEvolution.LATEST_VERSION
               ? Promise.unitPromise()
               : changeTable(connector, currentVersion).flatMap(_ -> persistSchemaVersion(connector, currentVersion));
    }

    private Promise<Unit> changeTable(SqlConnector connector, int currentVersion) {
        return SchemaHistoryEvolution.evolves(connector.databaseType())
               ? evolveInPlace(connector, currentVersion)
               : completeCurrentShape(connector, currentVersion);
    }

    /// For an engine that does not [SchemaHistoryEvolution#evolves]: creates the table if absent, and changes an
    /// existing one only once it has the current shape, so a refusal leaves it and the meta version as they were.
    private Promise<Unit> completeCurrentShape(SqlConnector connector, int currentVersion) {
        return createIfNeverCreated(connector, currentVersion).flatMap(_ -> requireCurrentShape(connector))
                                   .flatMap(_ -> applySteps(connector,
                                                            SchemaHistoryEvolution.stepsFrom(Math.max(currentVersion, 1))));
    }

    /// Creates the table if absent, then brings it to the final shape, skipping what is already there. A recorded name
    /// that the key cannot hold is refused before the table is changed.
    private Promise<Unit> evolveInPlace(SqlConnector connector, int currentVersion) {
        return createIfNeverCreated(connector, currentVersion).flatMap(_ -> requireRecordedNamesFit(connector))
                                   .flatMap(_ -> addStatusColumns(connector, currentVersion))
                                   .flatMap(_ -> addColumnIfAbsent(connector,
                                                                   "script_key",
                                                                   SchemaHistoryEvolution.addScriptKeySql(connector.databaseType(),
                                                                                                          schema)))
                                   .flatMap(_ -> execute(connector,
                                                         SchemaHistoryEvolution.nameRepeatableRowsSql(schema)))
                                   .flatMap(_ -> moveKey(connector));
    }

    private Promise<Unit> createIfNeverCreated(SqlConnector connector, int currentVersion) {
        return currentVersion == 0
               ? applySteps(connector, List.of(SchemaHistoryEvolution.STEP_V1))
               : Promise.unitPromise();
    }

    private Promise<Unit> requireRecordedNamesFit(SqlConnector connector) {
        return connector.queryList(SchemaHistoryEvolution.repeatableScriptsSql(schema),
                                   SCRIPT_MAPPER)
                        .flatMap(this::refuseLongName);
    }

    private Promise<Unit> refuseLongName(List<String> scripts) {
        return Option.from(scripts.stream().filter(DefaultSchemaHistoryRepository::isOverKeyLimit).findFirst()).fold(Promise::unitPromise,
                                                                                                                     script -> recordedScriptNameTooLong(SchemaHistoryEvolution.qualified(schema,
                                                                                                                                                                                          SchemaHistoryEvolution.HISTORY_TABLE),
                                                                                                                                                         script,
                                                                                                                                                         ParsedMigration.MAX_SCRIPT_NAME_BYTES).promise());
    }

    private static boolean isOverKeyLimit(String script) {
        return script.getBytes(StandardCharsets.UTF_8).length > ParsedMigration.MAX_SCRIPT_NAME_BYTES;
    }

    private Promise<Unit> addStatusColumns(SqlConnector connector, int currentVersion) {
        return currentVersion < 2
               ? addStatusColumns(connector,
                                  SchemaHistoryEvolution.STEP_V2.ddl().render(connector.databaseType(), schema))
               : Promise.unitPromise();
    }

    private Promise<Unit> addStatusColumns(SqlConnector connector, List<String> statements) {
        return addStatusColumns(connector, statements.getFirst(), statements.getLast());
    }

    private Promise<Unit> addStatusColumns(SqlConnector connector, String addStatus, String addCompleted) {
        return addColumnIfAbsent(connector, "status", addStatus).flatMap(_ -> addColumnIfAbsent(connector,
                                                                                                "statements_completed",
                                                                                                addCompleted));
    }

    private Promise<Unit> addColumnIfAbsent(SqlConnector connector, String column, String addSql) {
        return connector.queryOptional(SchemaHistoryEvolution.columnPresentSql(connector.databaseType(),
                                                                               schema,
                                                                               column),
                                       PRESENT_MAPPER)
                        .flatMap(present -> addWhenAbsent(connector, addSql, present));
    }

    private static Promise<Unit> addWhenAbsent(SqlConnector connector, String addSql, Option<Long> present) {
        return present.filter(count -> count > 0)
                      .fold(() -> execute(connector, addSql),
                            _ -> Promise.unitPromise());
    }

    private Promise<Unit> moveKey(SqlConnector connector) {
        return connector.queryOptional(SchemaHistoryEvolution.primaryKeySql(connector.databaseType(),
                                                                            schema),
                                       PRIMARY_KEY_MAPPER)
                        .flatMap(key -> replaceUnkeyed(connector, key));
    }

    private Promise<Unit> replaceUnkeyed(SqlConnector connector, Option<PrimaryKey> current) {
        return current.fold(() -> execute(connector, SchemaHistoryEvolution.addKeySql(schema)),
                            key -> replaceWhenUnkeyed(connector, key));
    }

    private Promise<Unit> replaceWhenUnkeyed(SqlConnector connector, PrimaryKey key) {
        return key.keyed() == 0
               ? execute(connector,
                         SchemaHistoryEvolution.replaceKeySql(connector.databaseType(), schema, key.name()))
               : Promise.unitPromise();
    }

    private static Promise<Unit> execute(SqlConnector connector, String sql) {
        return connector.update(sql)
                        .mapToUnit();
    }

    private Promise<Unit> applySteps(SqlConnector connector, List<Step> steps) {
        var type = connector.databaseType();
        var result = Promise.unitPromise();

        for (var statement : renderStatements(steps, type)) {
            result = result.flatMap(_ -> connector.update(statement)
                                                  .mapToUnit());
        }

        return result;
    }

    private List<String> renderStatements(List<Step> steps, DatabaseType type) {
        return steps.stream()
                    .flatMap(step -> step.ddl()
                                         .render(type, schema)
                                         .stream())
                    .toList();
    }

    private Promise<Unit> persistSchemaVersion(SqlConnector connector, int previousVersion) {
        return previousVersion == 0
               ? connector.update(insertIfAbsent(insertMetaSql,
                                                 metaTable,
                                                 "INTEGER",
                                                 connector.databaseType()),
                                  SchemaHistoryEvolution.LATEST_VERSION)
                          .mapToUnit()
               : connector.update(updateMetaSql, SchemaHistoryEvolution.LATEST_VERSION)
                          .mapToUnit();
    }

    /// Claims migration ownership of the physical database: create the fixed claim table
    /// `IF NOT EXISTS`, read its single row, then insert-or-match. Ordered by the caller BEFORE any
    /// history read or write, so a refusal leaves the database exactly as it was found.
    @Override
    public Promise<Unit> claimOwnership(SqlConnector connector, String datasourceName, String owner) {
        return connector.update(SchemaHistoryEvolution.createOwnerTableSql(connector.databaseType(),
                                                                           schema))
                        .flatMap(_ -> readOwnerBase(connector))
                        .flatMap(stored -> resolveClaim(connector, datasourceName, owner, stored));
    }

    private Promise<Option<String>> readOwnerBase(SqlConnector connector) {
        return connector.queryOptional(queryOwnerSql, OWNER_BASE_MAPPER);
    }

    private Promise<Unit> resolveClaim(SqlConnector connector,
                                       String datasourceName,
                                       String owner,
                                       Option<String> stored) {
        return stored.fold(() -> insertOwner(connector, owner, datasourceName),
                           current -> matchOwner(datasourceName, owner, current));
    }

    private Promise<Unit> insertOwner(SqlConnector connector, String owner, String datasourceName) {
        return connector.update(insertIfAbsent(insertOwnerSql,
                                               ownerTable,
                                               "VARCHAR(256)",
                                               connector.databaseType()),
                                owner)
                        .flatMap(_ -> reconcileAfterInsert(connector, owner, datasourceName));
    }

    /// Tier 3 (design §2.2, H1): the bootstrap inserts are `INSERT ... SELECT ... WHERE NOT EXISTS`, so two runners that
    /// both found the row absent cannot both insert it. The loser's insert writes nothing, so after it the row is read
    /// again and matched: the winner's owner is compared like any stored owner. On a session-fenced engine the plain
    /// insert is the only writer and there is nothing to reconcile.
    private Promise<Unit> reconcileAfterInsert(SqlConnector connector, String owner, String datasourceName) {
        return MigrationFence.isSessionFenced(connector.databaseType())
               ? Promise.unitPromise()
               : readOwnerBase(connector).flatMap(stored -> stored.fold(Promise::unitPromise,
                                                                        current -> matchOwner(datasourceName,
                                                                                              owner,
                                                                                              current)));
    }

    /// `INSERT INTO t (c) VALUES (?)` becomes `INSERT INTO t (c) SELECT CAST(? AS type) [FROM dummy] WHERE NOT EXISTS
    /// (SELECT 1 FROM t)` on a tier-3 engine; unchanged elsewhere.
    private static String insertIfAbsent(String plainInsert, String table, String sqlType, DatabaseType type) {
        return MigrationFence.isSessionFenced(type)
               ? plainInsert
               : plainInsert.substring(0, plainInsert.indexOf(" VALUES"))
                + " SELECT CAST(? AS " + sqlType
                + ")" + (type == DatabaseType.DB2
                         ? " FROM SYSIBM.SYSDUMMY1"
                         : "")
                + " WHERE NOT EXISTS (SELECT 1 FROM " + table
                + ")";
    }

    /// Compared on `ArtifactBase` (version stripped), so a republished version of the SAME blueprint
    /// advances its own schema rather than colliding with itself.
    private static Promise<Unit> matchOwner(String datasourceName, String owner, String currentBase) {
        return currentBase.equals(owner)
               ? Promise.unitPromise()
               : physicalDatasourceOwnershipConflict(datasourceName, currentBase, owner).promise();
    }

    @Override
    public Promise<List<SchemaHistoryRepository.AppliedMigration>> queryApplied(SqlConnector connector) {
        return connector.queryList(queryAppliedSql, APPLIED_MIGRATION_MAPPER);
    }

    /// A repeatable replaces its own row: the delete and the insert run on the caller's transaction, with the script.
    @Override
    public Promise<Unit> recordMigration(SqlConnector connector, SchemaHistoryRepository.AppliedMigration migration) {
        return insertRecord(connector, migration);
    }

    @Override
    public Promise<Unit> recordRepeatable(SqlConnector connector,
                                          SchemaHistoryRepository.AppliedMigration migration,
                                          Option<Long> replaced) {
        return supersede(connector, migration.key(), replaced).flatMap(_ -> insertRecord(connector, migration));
    }

    /// Removes this script's own row when it is the one being replaced, or was left unfinished. Any other `SUCCESS`
    /// row stays, so the insert that follows ends [MigrationError.HistoryRowCollision].
    private Promise<Unit> supersede(SqlConnector connector, HistoryKey key, Option<Long> replaced) {
        return replaced.fold(() -> connector.update(deleteUnfinishedSql,
                                                    key.version(),
                                                    key.type().name(),
                                                    key.scriptKey()),
                             checksum -> connector.update(deleteReplacedSql,
                                                          key.version(),
                                                          key.type().name(),
                                                          key.scriptKey(),
                                                          checksum))
                       .mapToUnit();
    }

    private Promise<Unit> insertRecord(SqlConnector connector, SchemaHistoryRepository.AppliedMigration migration) {
        return connector.update(insertSql,
                                migration.version(),
                                migration.type().name(),
                                migration.description(),
                                migration.script(),
                                migration.checksum(),
                                migration.appliedBy(),
                                migration.appliedAt(),
                                migration.executionMs(),
                                migration.key().scriptKey())
                        .mapError(cause -> collisionOr(cause, migration))
                        .mapToUnit();
    }

    /// FDB-2b (design §2.3): an insert that meets an existing `(version, type)` row is [MigrationError.HistoryRowCollision],
    /// a FAILED outcome, never converted to success. The database's integrity-constraint SQLSTATE, as [SqlStates] classifies it, names it;
    /// SQLite's driver reports no SQLSTATE, so its message is read.
    private static Cause collisionOr(Cause cause, SchemaHistoryRepository.AppliedMigration migration) {
        return isUniqueViolation(cause)
               ? historyRowCollision(migration.version(),
                                     migration.type().name(),
                                     cause.message())
               : cause;
    }

    private static boolean isUniqueViolation(Cause cause) {
        return cause instanceof DatabaseConnectorError error && (error instanceof DatabaseConnectorError.ConstraintViolation || isConstraintState(error) || error.message()
                                                                                                                                                                 .contains("UNIQUE constraint failed"));
    }

    private static boolean isConstraintState(DatabaseConnectorError error) {
        return error.sqlState()
                    .map(SqlStates::classify)
                    .filter(SqlStates.Kind.CONSTRAINT_VIOLATION::equals)
                    .isPresent();
    }

    /// UPSERT the `IN_PROGRESS` checkpoint row of the migration's [SchemaHistoryRepository.HistoryKey] via delete-then-insert so a
    /// re-entered autocommit run (e.g. #118's retry) starts from a clean row. The insert sets
    /// `execution_ms = 0` and `statements_completed = 0`; [#finalizeSuccess] fills the final values.
    @Override
    public Promise<Unit> recordInProgress(SqlConnector connector, AppliedMigration migration, int totalStatements) {
        return removeMigration(connector,
                               migration.key()).flatMap(_ -> connector.update(insertProgressSql,
                                                                              migration.version(),
                                                                              migration.type().name(),
                                                                              migration.description(),
                                                                              migration.script(),
                                                                              migration.checksum(),
                                                                              migration.appliedBy(),
                                                                              migration.appliedAt(),
                                                                              MigrationStatus.IN_PROGRESS,
                                                                              migration.key().scriptKey()))
                              .mapToUnit();
    }

    @Override
    public Promise<Unit> updateProgress(SqlConnector connector,
                                        SchemaHistoryRepository.HistoryKey key,
                                        int statementsCompleted) {
        return connector.update(updateProgressSql,
                                statementsCompleted,
                                key.version(),
                                key.type().name(),
                                key.scriptKey())
                        .mapToUnit();
    }

    @Override
    public Promise<Unit> markStatus(SqlConnector connector, SchemaHistoryRepository.HistoryKey key, String status) {
        return connector.update(updateStatusSql,
                                status,
                                key.version(),
                                key.type().name(),
                                key.scriptKey())
                        .mapToUnit();
    }

    /// Finalize the autocommit run by transitioning the existing `IN_PROGRESS` row to `SUCCESS` and
    /// filling the complete record — an `UPDATE` of the row [#recordInProgress] inserted, NOT a
    /// second `INSERT` (which would conflict on the primary key).
    @Override
    public Promise<Unit> finalizeSuccess(SqlConnector connector, AppliedMigration migration, int totalStatements) {
        return connector.update(finalizeSuccessSql,
                                MigrationStatus.SUCCESS,
                                migration.checksum(),
                                migration.appliedAt(),
                                migration.executionMs(),
                                totalStatements,
                                migration.version(),
                                migration.type().name(),
                                migration.key().scriptKey())
                        .mapToUnit();
    }

    @Override
    public Promise<Option<MigrationProgress>> queryProgress(SqlConnector connector,
                                                            SchemaHistoryRepository.HistoryKey key) {
        return connector.queryOptional(queryProgressSql,
                                       PROGRESS_MAPPER,
                                       key.version(),
                                       key.type().name(),
                                       key.scriptKey());
    }

    @Override
    public Promise<Unit> removeMigration(SqlConnector connector, SchemaHistoryRepository.HistoryKey key) {
        return connector.update(deleteSql,
                                key.version(),
                                key.type().name(),
                                key.scriptKey())
                        .mapToUnit();
    }

    @Override
    public Promise<Option<Long>> queryRepeatableChecksum(SqlConnector connector, String script) {
        return connector.queryOptional(queryRepeatableSql, CHECKSUM_MAPPER, script);
    }
}
