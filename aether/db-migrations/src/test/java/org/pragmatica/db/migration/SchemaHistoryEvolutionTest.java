// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.resource.db.DatabaseType;

import static org.assertj.core.api.Assertions.assertThat;

/// Pure unit test for the internally-versioned, self-evolving history-table schema (#338-B1):
/// asserts the ordered step selection by current internal version and the dialect-aware v2 `ALTER`
/// SQL chosen per [DatabaseType]. No I/O, no container — these are the by-construction guarantees
/// that hold for every one of the 9 dialects, including those without real-engine container coverage.
class SchemaHistoryEvolutionTest {

    @Nested
    class StepSelection {

        /// A fresh cluster (no meta row ⇒ version 0) runs BOTH steps: create-table (v1) then the
        /// add-columns ALTER (v2).
        @Test
        void stepsFrom_runsV1AndV2_forFreshClusterAtVersion0() {
            var steps = SchemaHistoryEvolution.stepsFrom(0);

            assertThat(steps).hasSize(2);
            assertThat(steps.get(0).targetVersion()).isEqualTo(1);
            assertThat(steps.get(1).targetVersion()).isEqualTo(2);
        }

        /// An existing cluster already at v1 (8-col table present) runs only the v2 add-columns step.
        @Test
        void stepsFrom_runsOnlyV2_forExistingClusterAtVersion1() {
            var steps = SchemaHistoryEvolution.stepsFrom(1);

            assertThat(steps).hasSize(1);
            assertThat(steps.getFirst().targetVersion()).isEqualTo(2);
        }

        /// A cluster already at the latest version runs NO steps — the evolution is idempotent.
        @Test
        void stepsFrom_runsNothing_forClusterAtLatestVersion() {
            assertThat(SchemaHistoryEvolution.stepsFrom(SchemaHistoryEvolution.LATEST_VERSION)).isEmpty();
        }

        @Test
        void latestVersion_isThree() {
            assertThat(SchemaHistoryEvolution.LATEST_VERSION).isEqualTo(3);
        }

        @ParameterizedTest
        @EnumSource(DatabaseType.class)
        void evolves_onlyWhereTheKeyChangeWasProven(DatabaseType type) {
            assertThat(SchemaHistoryEvolution.evolves(type))
                    .isEqualTo(type == DatabaseType.POSTGRESQL || type == DatabaseType.MYSQL || type == DatabaseType.MARIADB);
        }
    }

    @Nested
    class StepOneDdl {

        /// v1 is `CREATE TABLE IF NOT EXISTS` for every dialect but SQL Server (#3050) and Oracle, which lack it before 23ai.
        @ParameterizedTest
        @EnumSource(value = DatabaseType.class, mode = EnumSource.Mode.EXCLUDE, names = {"SQLSERVER", "ORACLE"})
        void stepV1_isCreateTableIfNotExists_forEveryDialectButSqlServer(DatabaseType type) {
            var statements = SchemaHistoryEvolution.STEP_V1.ddl().render(type);

            assertThat(statements).hasSize(1);
            assertThat(statements.getFirst())
                    .contains("CREATE TABLE IF NOT EXISTS aether_schema_history")
                    .contains(primaryKey(type))
                    .doesNotContain("status")
                    .doesNotContain("statements_completed");
        }

        private static String primaryKey(DatabaseType type) {
            return SchemaHistoryEvolution.evolves(type)
                   ? "PRIMARY KEY (version, type)\n"
                   : "PRIMARY KEY (version, type, script_key)";
        }

        @Test
        void stepV1_sqlServer_guardsTheCreateWithObjectId() {
            var statements = SchemaHistoryEvolution.STEP_V1.ddl().render(DatabaseType.SQLSERVER);

            assertThat(statements).hasSize(1);
            assertThat(statements.getFirst())
                    .startsWith("IF OBJECT_ID(N'aether_schema_history', N'U') IS NULL CREATE TABLE aether_schema_history (")
                    .doesNotContain("IF NOT EXISTS")
                    .contains("PRIMARY KEY (version, type, script_key)");
        }

        /// Oracle 19c+ has no `IF NOT EXISTS`: the create runs in a PL/SQL block that tolerates only ORA-00955 (name already used).
        @Test
        void stepV1_oracle_guardsTheCreateWithOra00955Handler() {
            var statements = SchemaHistoryEvolution.STEP_V1.ddl().render(DatabaseType.ORACLE);

            assertThat(statements).hasSize(1);
            assertThat(statements.getFirst())
                    .startsWith("BEGIN EXECUTE IMMEDIATE q'[CREATE TABLE aether_schema_history (")
                    .endsWith("PRIMARY KEY (version, type, script_key)\n)]'; EXCEPTION WHEN OTHERS THEN IF SQLCODE != -955 THEN RAISE; END IF; END;")
                    .doesNotContain("IF NOT EXISTS");
        }

        /// Oracle (ORA-03076) requires DEFAULT before NOT NULL; every other engine accepts that order too (#3069).
        @ParameterizedTest
        @EnumSource(DatabaseType.class)
        void stepV1_putsDefaultBeforeNotNull_forEveryDialect(DatabaseType type) {
            assertThat(SchemaHistoryEvolution.STEP_V1.ddl().render(type).getFirst())
                    .contains("VARCHAR(16)  DEFAULT 'VERSIONED' NOT NULL")
                    .doesNotContain("NOT NULL DEFAULT");
        }

        /// Oracle has no BIGINT (ORA-00902): its 64-bit columns are NUMBER(19); the others keep BIGINT.
        @ParameterizedTest
        @EnumSource(DatabaseType.class)
        void stepV1_64BitColumns_useTheDialectsType(DatabaseType type) {
            var expected = type == DatabaseType.ORACLE ? "NUMBER(19)" : "BIGINT";

            assertThat(SchemaHistoryEvolution.STEP_V1.ddl().render(type).getFirst())
                    .contains("checksum       " + expected + "       NOT NULL")
                    .contains("applied_at     " + expected + "       NOT NULL");
        }

        @ParameterizedTest
        @EnumSource(DatabaseType.class)
        void metaAndOwnerTables_areCreatedIfAbsent_inTheDialectsSpelling(DatabaseType type) {
            assertThat(SchemaHistoryEvolution.createMetaTableSql(type))
                    .isEqualTo(createIfAbsent(type, "aether_schema_history_meta", "schema_version INTEGER NOT NULL"));
            assertThat(SchemaHistoryEvolution.createOwnerTableSql(type))
                    .isEqualTo(createIfAbsent(type, "aether_schema_owner", "blueprint_base VARCHAR(256) NOT NULL"));
        }

        private static String createIfAbsent(DatabaseType type, String table, String columns) {
            return switch (type) {
                case SQLSERVER -> "IF OBJECT_ID(N'" + table + "', N'U') IS NULL CREATE TABLE " + table + " (" + columns + ")";
                case ORACLE -> "BEGIN EXECUTE IMMEDIATE q'[CREATE TABLE " + table + " (" + columns + ")]'; EXCEPTION WHEN OTHERS THEN IF SQLCODE != -955 THEN RAISE; END IF; END;";
                default -> "CREATE TABLE IF NOT EXISTS " + table + " (" + columns + ")";
            };
        }
    }

    @Nested
    class StepTwoDialectAwareAlter {

        /// PostgreSQL-family and MySQL-family use two portable `ALTER TABLE ... ADD COLUMN ...`
        /// statements — the broadly accepted spelling. The v2 ALTER never carries `IF NOT EXISTS`
        /// because the meta-version gates it to run exactly once.
        @ParameterizedTest
        @EnumSource(value = DatabaseType.class, names = {"POSTGRESQL", "COCKROACHDB", "MYSQL", "MARIADB", "H2", "SQLITE"})
        void stepV2_usesTwoAddColumnStatements_forAddColumnDialects(DatabaseType type) {
            var statements = SchemaHistoryEvolution.STEP_V2.ddl().render(type);

            assertThat(statements).hasSize(2);
            assertThat(statements.get(0))
                    .isEqualTo("ALTER TABLE aether_schema_history ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS'");
            assertThat(statements.get(1))
                    .isEqualTo("ALTER TABLE aether_schema_history ADD COLUMN statements_completed INTEGER NOT NULL DEFAULT 0");
            assertThat(statements).noneMatch(s -> s.contains("IF NOT EXISTS"));
        }

        /// Oracle and DB2 use a single parenthesized `ALTER TABLE ... ADD (col1 ..., col2 ...)`
        /// — neither supports `ADD COLUMN` nor `IF NOT EXISTS`.
        @ParameterizedTest
        @EnumSource(value = DatabaseType.class, names = {"ORACLE", "DB2"})
        void stepV2_usesParenthesizedAddGroup_forOracleAndDb2(DatabaseType type) {
            var statements = SchemaHistoryEvolution.STEP_V2.ddl().render(type);

            assertThat(statements).hasSize(1);
            assertThat(statements.getFirst())
                    .isEqualTo("ALTER TABLE aether_schema_history ADD ("
                               + "status VARCHAR(16) DEFAULT 'SUCCESS' NOT NULL, "
                               + "statements_completed INTEGER DEFAULT 0 NOT NULL)");
            assertThat(statements.getFirst()).doesNotContain("ADD COLUMN").doesNotContain("IF NOT EXISTS");
        }

        /// SQL Server uses a single `ALTER TABLE ... ADD col1 ..., col2 ...` — no `COLUMN` keyword,
        /// no parentheses, no `IF NOT EXISTS`.
        @Test
        void stepV2_usesAddWithoutColumnKeyword_forSqlServer() {
            var statements = SchemaHistoryEvolution.STEP_V2.ddl().render(DatabaseType.SQLSERVER);

            assertThat(statements).hasSize(1);
            assertThat(statements.getFirst())
                    .isEqualTo("ALTER TABLE aether_schema_history ADD "
                               + "status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS', "
                               + "statements_completed INTEGER NOT NULL DEFAULT 0");
            assertThat(statements.getFirst()).doesNotContain("ADD COLUMN").doesNotContain("ADD (").doesNotContain("IF NOT EXISTS");
        }

        /// Every dialect's v2 ALTER adds BOTH new columns with their B2 defaults.
        @ParameterizedTest
        @EnumSource(DatabaseType.class)
        void stepV2_addsBothColumnsWithDefaults_forEveryDialect(DatabaseType type) {
            var joined = String.join(" | ", SchemaHistoryEvolution.STEP_V2.ddl().render(type));

            assertThat(joined).contains("status").contains("SUCCESS")
                              .contains("statements_completed").contains("0");
            assertThat(joined).startsWith("ALTER TABLE aether_schema_history ADD");
        }
    }
}
