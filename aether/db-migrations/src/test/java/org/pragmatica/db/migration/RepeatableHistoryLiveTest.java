// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.resource.db.PoolConfig;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.resource.db.jdbc.JdbcSqlConnectorFactory;
import org.pragmatica.db.migration.SchemaMigrations.SchemaResult;
import org.pragmatica.lang.Result;
import org.pragmatica.testing.DockerRequirement;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


/// #2636: each repeatable script has its own history row and runs once per checksum, on the transactional path
/// (PostgreSQL) and on the autocommit path (MySQL, whose DDL commits on its own).
class RepeatableHistoryLiveTest {
    private static final AtomicInteger DATABASES = new AtomicInteger();

    @Nested
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    class Postgres extends Contract {
        private static PostgreSQLContainer<?> container;

        @BeforeAll
        static void start() {
            assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required");
            container = new PostgreSQLContainer<>("postgres:16");
            container.start();
        }

        @AfterAll
        static void stop() {
            if (container != null) {
                container.stop();
            }
        }

        @Override
        JdbcDatabaseContainer<?> container() {
            return container;
        }

        @Override
        String url(String database) {
            return "jdbc:postgresql://" + container.getHost() + ":" + container.getMappedPort(5432) + "/" + database;
        }

        @Override
        String adminUser() {
            return container.getUsername();
        }
    }

    @Nested
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    class Mysql extends Contract {
        private static MySQLContainer<?> container;

        @BeforeAll
        static void start() {
            assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required");
            container = new MySQLContainer<>("mysql:8.0").withCommand("--skip-log-bin");
            container.start();
        }

        @AfterAll
        static void stop() {
            if (container != null) {
                container.stop();
            }
        }

        @Override
        JdbcDatabaseContainer<?> container() {
            return container;
        }

        @Override
        String url(String database) {
            return "jdbc:mysql://" + container.getHost() + ":" + container.getMappedPort(3306) + "/" + database;
        }

        @Override
        String adminUser() {
            return "root";
        }

        /// Names that differ only in case are two scripts, though MySQL's default collation calls them equal.
        @Test
        void migrate_namesDifferingOnlyInCase_keepSeparateRows() throws SQLException {
            freshDatabase("CREATE TABLE marks (name VARCHAR(20))");
            var scripts = List.of(mark("R__Views.sql", "upper"), mark("R__views.sql", "lower"));

            assertApplied(migrate(scripts), 2);
            assertApplied(migrate(scripts), 0);
            assertThat(rows()).isEqualTo(2);
        }
    }

    abstract static class Contract {
        private final List<SqlConnector> opened = new ArrayList<>();
        private String database;
        abstract JdbcDatabaseContainer<?> container();
        abstract String url(String database);
        abstract String adminUser();

        @AfterEach
        void close() {
            opened.forEach(connector -> connector.stop()
                                                 .await());
            opened.clear();
        }

        @Test
        void migrate_twoRepeatables_runsEachOncePerChecksum() throws SQLException {
            freshDatabase("CREATE TABLE marks (name VARCHAR(20))");
            var one = mark("R__one.sql", "one");
            var two = mark("R__two.sql", "two");

            assertApplied(migrate(List.of(one, two)), 2);
            assertThat(rows()).isEqualTo(2);
            assertApplied(migrate(List.of(one, two)), 0);
            assertApplied(migrate(List.of(mark("R__one.sql", "one-changed"), two)), 1);
            assertApplied(migrate(List.of(mark("R__one.sql", "one-changed"), two)), 0);
            assertThat(rows()).isEqualTo(2);
            assertThat(marks("one")).isEqualTo(1);
            assertThat(marks("one-changed")).isEqualTo(1);
            assertThat(marks("two")).isEqualTo(1);
        }

        /// A `FAILED` row left by an earlier run (a script that ran statement by statement then) does not collide with
        /// the script once it runs in one transaction.
        @Test
        void migrate_repeatableRowLeftFailed_isReplaced() throws SQLException {
            freshDatabase("CREATE TABLE marks (name VARCHAR(20))");
            assertApplied(migrate(List.of(mark("R__a.sql", "a"))), 1);
            execute("UPDATE aether_schema_history SET status = 'FAILED'");
            assertApplied(migrate(List.of(mark("R__a.sql", "a-changed"))), 1);
            assertThat(rows()).isEqualTo(1);
            assertThat(marks("a-changed")).isEqualTo(1);
        }

        /// A repeatable that failed is not applied: the next run runs it, and leaves its neighbour alone.
        @Test
        void migrate_afterAFailedRepeatable_runsItAgain() throws SQLException {
            freshDatabase("CREATE TABLE marks (name VARCHAR(20))");
            var scripts = List.of(mark("R__a.sql", "a"),
                                  script("R__b.sql", "INSERT INTO marks VALUES ('b');\nINSERT INTO later VALUES (1);\n"));

            assertThat(migrate(scripts).isFailure()).isTrue();
            execute("CREATE TABLE later (id INT)");
            assertApplied(migrate(scripts), 1);
            assertThat(marks("a")).isEqualTo(1);
            assertThat(marks("b")).isEqualTo(1);
            assertThat(scalar("SELECT count(*) FROM later")).isEqualTo(1);
            assertThat(scalar("SELECT count(*) FROM aether_schema_history WHERE status = 'SUCCESS'")).isEqualTo(2);
        }

        @Test
        void migrate_historyTableOfAnEarlierCandidate_isRefusedByName() throws SQLException {
            freshDatabase("CREATE TABLE marks (name VARCHAR(20))",
                          "CREATE TABLE aether_schema_history (version INTEGER NOT NULL, type VARCHAR(16) NOT NULL, "
                         + "description VARCHAR(256) NOT NULL, script VARCHAR(512) NOT NULL, checksum BIGINT NOT NULL, "
                         + "applied_by VARCHAR(128) NOT NULL, applied_at BIGINT NOT NULL, execution_ms INTEGER NOT NULL, "
                         + "status VARCHAR(16) NOT NULL, statements_completed INTEGER NOT NULL, PRIMARY KEY (version, type))",
                          "CREATE TABLE aether_schema_history_meta (schema_version INTEGER NOT NULL)",
                          "INSERT INTO aether_schema_history_meta VALUES (2)");
            var result = migrate(List.of(mark("R__one.sql", "one")));
            String outcome = result.fold(cause -> cause.message(), Object::toString);

            assertThat(outcome).contains("aether_schema_history").contains("no script_key column").contains("baseline");
            assertThat(marks("one")).isZero();
        }

        static MigrationScript script(String name, String sql) {
            return MigrationScript.migrationScript(name, sql, sql.hashCode());
        }

        static MigrationScript mark(String name, String mark) {
            return script(name, "INSERT INTO marks VALUES ('" + mark + "');\n");
        }

        static void assertApplied(Result<SchemaResult> result, int count) {
            String outcome = result.fold(cause -> cause.message(),
                                         applied -> "applied " + applied.appliedCount());

            assertThat(outcome).isEqualTo("applied " + count);
        }

        Result<SchemaResult> migrate(List<MigrationScript> scripts) {
            return SchemaMigrations.schemaMigrations(timeSpan(60).seconds())
                                   .migrate("repeatables",
                                            scripts,
                                            connector(),
                                            "node",
                                            "repeatable-test")
                                   .await();
        }

        long rows() throws SQLException {
            return scalar("SELECT count(*) FROM aether_schema_history WHERE type = 'REPEATABLE'");
        }

        long marks(String mark) throws SQLException {
            return scalar("SELECT count(*) FROM marks WHERE name = '" + mark + "'");
        }

        void freshDatabase(String... setup) throws SQLException {
            var name = "repeatable_" + DATABASES.incrementAndGet();

            try (var admin = open(container().getDatabaseName()); var statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE " + name);
            }

            database = name;
            for (var sql : setup) {
                execute(sql);
            }
        }

        private Connection open(String name) throws SQLException {
            return DriverManager.getConnection(url(name), adminUser(), container().getPassword());
        }

        private void execute(String sql) throws SQLException {
            try (var connection = open(database); var statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }

        private long scalar(String sql) throws SQLException {
            try (var connection = open(database);
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery(sql)) {
                rows.next();

                return rows.getLong(1);
            }
        }

        private SqlConnector connector() {
            var pool = PoolConfig.poolConfigBuilder().withMinConnections(0).withMaxConnections(2).build().unwrap();
            var config = databaseConnectorConfigBuilder().withName("repeatables")
                                                       .withJdbcUrl(url(database))
                                                       .withUsername(adminUser())
                                                       .withPassword(container().getPassword())
                                                       .withPoolConfig(pool)
                                                       .build()
                                                       .unwrap();
            var connector = new JdbcSqlConnectorFactory().provision(config).await().unwrap();

            opened.add(connector);

            return connector;
        }
    }
}
