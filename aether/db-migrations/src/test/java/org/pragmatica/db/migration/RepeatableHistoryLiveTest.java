// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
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
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.DockerRequirement;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


/// #2636: each repeatable script has its own history row and runs once per checksum, on the transactional path
/// (PostgreSQL) and on the autocommit path (MySQL and MariaDB, whose DDL commits on its own).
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

        /// A table whose primary key was removed by hand gets the new one.
        @Test
        void migrate_historyTableWithoutAPrimaryKey_getsTheNewKey() throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");

            oldTable(2, first, kept);
            execute("ALTER TABLE aether_schema_history DROP CONSTRAINT aether_schema_history_pkey");
            assertApplied(migrate(List.of(first, kept)), 0);
            assertEvolved();
        }

        /// Rows the key cannot tell apart stop the change, and the version is not raised.
        @Test
        void migrate_duplicateRowsWithoutAPrimaryKey_failsAndKeepsTheVersion() throws SQLException {
            var first = mark("V1__first.sql", "v1");

            oldTable(2, first, mark("R__a.sql", "a"));
            execute("ALTER TABLE aether_schema_history DROP CONSTRAINT aether_schema_history_pkey");
            execute("INSERT INTO aether_schema_history SELECT * FROM aether_schema_history WHERE type = 'VERSIONED'");
            assertThat(migrate(List.of(first)).isFailure()).isTrue();
            assertThat(scalar("SELECT schema_version FROM aether_schema_history_meta")).isEqualTo(2);
        }
    }

    @Nested
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    class Mysql extends MySqlFamily {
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
    }

    @Nested
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    class Mariadb extends MySqlFamily {
        private static MariaDBContainer<?> container;

        @BeforeAll
        static void start() {
            assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required");
            container = new MariaDBContainer<>("mariadb:11.4");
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
            return "jdbc:mariadb://" + container.getHost() + ":" + container.getMappedPort(3306) + "/" + database;
        }

        @Override
        String adminUser() {
            return "root";
        }
    }

    abstract static class MySqlFamily extends Contract {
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

    /// An engine that does not evolve the table refuses an existing one by name; the recovery it names works.
    @Nested
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    class Sqlite {
        @ParameterizedTest
        @ValueSource(ints = {1, 2})
        void migrate_existingHistoryTable_isRefusedByName_changesNothing_andTheNamedRecoveryWorks(int metaVersion,
                                                                                                  @TempDir Path directory) throws SQLException {
            var url = "jdbc:sqlite:" + directory.resolve("history.db");
            var status = metaVersion == 2
                         ? "status VARCHAR(16) NOT NULL, statements_completed INTEGER NOT NULL, "
                         : "";

            run(url,
                "CREATE TABLE aether_schema_history (version INTEGER NOT NULL, type VARCHAR(16) NOT NULL, "
               + "description VARCHAR(256) NOT NULL, script VARCHAR(512) NOT NULL, checksum BIGINT NOT NULL, "
               + "applied_by VARCHAR(128) NOT NULL, applied_at BIGINT NOT NULL, execution_ms INTEGER NOT NULL, " + status
               + "PRIMARY KEY (version, type))",
                "CREATE TABLE aether_schema_history_meta (schema_version INTEGER NOT NULL)",
                "INSERT INTO aether_schema_history_meta VALUES (" + metaVersion + ")");
            var connector = sqlite(url);
            var scripts = List.of(Contract.script("R__one.sql", "CREATE TABLE one (id INT);\n"));
            var columns = number(url, COLUMNS);
            String outcome = migrate(connector, scripts).fold(cause -> cause.message(), Object::toString);

            assertThat(outcome).contains("no script_key column")
                      .contains("aether_schema_history_meta")
                      .contains("baseline");
            assertThat(number(url, COLUMNS)).isEqualTo(columns);
            assertThat(number(url, VERSION)).isEqualTo(metaVersion);
            run(url, "DROP TABLE aether_schema_history", "DROP TABLE aether_schema_history_meta");
            Contract.assertApplied(migrate(connector, scripts), 1);
            assertThat(number(url, VERSION)).isEqualTo(3);
            connector.stop().await();
        }

        private static final String COLUMNS = "SELECT count(*) FROM pragma_table_info('aether_schema_history')";
        private static final String VERSION = "SELECT schema_version FROM aether_schema_history_meta";

        private static long number(String url, String query) throws SQLException {
            try (var connection = DriverManager.getConnection(url);
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery(query)) {
                rows.next();

                return rows.getLong(1);
            }
        }

        private static Result<SchemaResult> migrate(SqlConnector connector, List<MigrationScript> scripts) {
            return SchemaMigrations.schemaMigrations(timeSpan(60).seconds())
                                   .migrate("repeatables", scripts, connector, "node", "repeatable-test")
                                   .await();
        }

        private static SqlConnector sqlite(String url) {
            var config = databaseConnectorConfigBuilder().withName("repeatables")
                                                       .withJdbcUrl(url)
                                                       .withPoolConfig(PoolConfig.poolConfigBuilder()
                                                                                 .withMinConnections(0)
                                                                                 .withMaxConnections(1)
                                                                                 .build()
                                                                                 .unwrap())
                                                       .build()
                                                       .unwrap();

            return new JdbcSqlConnectorFactory().provision(config)
                                                .await()
                                                .unwrap();
        }

        private static void run(String url, String... statements) throws SQLException {
            try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
                for (var sql : statements) {
                    statement.execute(sql);
                }
            }
        }
    }

    abstract static class Contract {
        private static final String STOP = "stopped by the test";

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

        /// An existing table (meta 2) keeps its rows and gets the new key; nothing recorded runs again. The other
        /// repeatables of the old shared key had no row of their own, so they run once.
        @Test
        void migrate_existingHistoryTable_evolvesAndKeepsItsRows() throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");
            var other = mark("R__b.sql", "b");

            oldTable(2, first, kept);
            assertApplied(migrate(List.of(first, kept, other)), 1);
            assertEvolved();
            assertThat(marks("v1")).isZero();
            assertThat(marks("a")).isZero();
            assertThat(marks("b")).isEqualTo(1);
            assertThat(rows()).isEqualTo(2);
            assertApplied(migrate(List.of(first, kept, other)), 0);
        }

        /// A table of the first layout (meta 1) has no status columns.
        @Test
        void migrate_historyTableOfTheFirstLayout_evolves() throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");

            oldTable(1, first, kept);
            assertApplied(migrate(List.of(first, kept)), 0);
            assertEvolved();
            assertThat(scalar("SELECT count(*) FROM aether_schema_history WHERE status = 'SUCCESS'")).isEqualTo(2);
        }

        /// A run stopped after any single statement is finished by the next one.
        @ParameterizedTest
        @ValueSource(strings = {"ADD COLUMN status", "ADD COLUMN statements_completed", "ADD COLUMN script_key", "SET script_key", "ADD PRIMARY KEY"})
        void migrate_stoppedAfterOneStatement_isFinishedByTheNextRun(String statement) throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");

            oldTable(1, first, kept);
            var stopped = SchemaHistoryRepository.schemaHistoryRepository()
                                                 .bootstrap(stoppingAfter(statement,
                                                                          connector()))
                                                 .await();
            String outcome = stopped.fold(cause -> cause.message(), Object::toString);

            assertThat(outcome).isEqualTo(STOP);
            assertThat(scalar("SELECT schema_version FROM aether_schema_history_meta")).isEqualTo(1);
            assertApplied(migrate(List.of(first, kept)), 0);
            assertEvolved();
        }

        /// Undo forgets one row per undone version by its full key; a repeatable row is another key and stays.
        @Test
        void undo_onAChangedTable_removesTheVersionedRowOnly() throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");
            var undo = script("U1__first.sql", "DELETE FROM marks WHERE name = 'v1';\n");

            oldTable(1, first, kept);
            assertApplied(migrate(List.of(first, kept)), 0);
            assertApplied(SchemaMigrations.schemaMigrations(timeSpan(60).seconds())
                                          .undo("repeatables",
                                                0,
                                                List.of(first, undo, kept),
                                                connector(),
                                                "node",
                                                "repeatable-test")
                                          .await(),
                          1);
            assertThat(scalar("SELECT count(*) FROM aether_schema_history WHERE type = 'VERSIONED'")).isZero();
            assertThat(rows()).isEqualTo(1);
        }

        /// The version is raised last: a key change that never ran is still owed to the next start.
        @Test
        void migrate_keyChangeNotRun_leavesTheVersionForTheNextRun() throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");

            oldTable(1, first, kept);
            var stopped = SchemaHistoryRepository.schemaHistoryRepository()
                                                 .bootstrap(refusing("ADD PRIMARY KEY",
                                                                     connector()))
                                                 .await();
            String outcome = stopped.fold(cause -> cause.message(), Object::toString);

            assertThat(outcome).isEqualTo(STOP);
            assertThat(scalar("SELECT schema_version FROM aether_schema_history_meta")).isEqualTo(1);
            assertApplied(migrate(List.of(first, kept)), 0);
            assertEvolved();
        }

        /// The table's layout changes before ownership is checked, so a refused blueprint still changes an old table:
        /// every old column of every row stays, `script_key` is filled, and the owner's next migration runs.
        @Test
        void migrate_refusedBlueprint_leavesEveryEntryAsItWas() throws SQLException {
            var first = mark("V1__first.sql", "v1");
            var kept = mark("R__a.sql", "a");

            oldTable(2, first, kept);
            execute("CREATE TABLE aether_schema_owner (blueprint_base VARCHAR(256) NOT NULL)");
            execute("INSERT INTO aether_schema_owner VALUES ('owner-app')");
            var before = entries();
            String outcome = migrate(List.of(mark("R__b.sql", "b"))).fold(cause -> cause.message(), Object::toString);

            assertThat(outcome).contains("owner-app").contains("repeatable-test");
            assertThat(entries()).hasSize(2).isEqualTo(before);
            assertEvolved();
            assertThat(marks("b")).isZero();
            assertApplied(SchemaMigrations.schemaMigrations(timeSpan(60).seconds())
                                          .migrate("repeatables",
                                                   List.of(first,
                                                           kept,
                                                           mark("R__b.sql", "b")),
                                                   connector(),
                                                   "node",
                                                   "owner-app")
                                          .await(),
                          1);
            assertThat(marks("b")).isEqualTo(1);
            assertThat(entries()).hasSize(3).containsAll(before);
        }

        /// Every column the old layout had, one line per history row.
        private List<String> entries() throws SQLException {
            try (var connection = open(database);
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT version, type, description, script, checksum, applied_by, "
                                                  + "applied_at, execution_ms, status, statements_completed "
                                                  + "FROM aether_schema_history ORDER BY version, type, script")) {
                var entries = new ArrayList<String>();

                while (rows.next()) {
                    var line = new StringBuilder();

                    for (var column = 1; column <= 10; column++) {
                        line.append(rows.getString(column)).append('|');
                    }

                    entries.add(line.toString());
                }

                return entries;
            }
        }

        /// A recorded name the key cannot hold is refused before the table is touched.
        @Test
        void migrate_recordedNameOverTheKeyLimit_isRefusedBeforeAnyChange() throws SQLException {
            var name = "R__" + "n".repeat(260) + ".sql";

            oldTable(1, mark("V1__first.sql", "v1"), mark(name, "long"));
            var result = migrate(List.of(mark("R__b.sql", "b")));
            String outcome = result.fold(cause -> cause.message(), Object::toString);

            assertThat(outcome).contains("aether_schema_history").contains(name).contains("not changed");
            assertThat(columns("status") + columns("script_key")).isZero();
            assertThat(scalar("SELECT schema_version FROM aether_schema_history_meta")).isEqualTo(1);
        }

        void oldTable(int metaVersion, MigrationScript versioned, MigrationScript repeatable) throws SQLException {
            var status = metaVersion == 2
                         ? "status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS', statements_completed INTEGER NOT NULL DEFAULT 0, "
                         : "";

            freshDatabase("CREATE TABLE marks (name VARCHAR(20))",
                          "CREATE TABLE aether_schema_history (version INTEGER NOT NULL, type VARCHAR(16) NOT NULL, "
                         + "description VARCHAR(256) NOT NULL, script VARCHAR(512) NOT NULL, checksum BIGINT NOT NULL, "
                         + "applied_by VARCHAR(128) NOT NULL, applied_at BIGINT NOT NULL, execution_ms INTEGER NOT NULL, " + status
                         + "PRIMARY KEY (version, type))",
                          "CREATE TABLE aether_schema_history_meta (schema_version INTEGER NOT NULL)",
                          "INSERT INTO aether_schema_history_meta VALUES (" + metaVersion + ")",
                          oldRow(1, "VERSIONED", versioned),
                          oldRow(0, "REPEATABLE", repeatable));
        }

        private static String oldRow(int version, String type, MigrationScript script) {
            return "INSERT INTO aether_schema_history (version, type, description, script, checksum, applied_by, "
                 + "applied_at, execution_ms) VALUES (" + version
                 + ", '" + type
                 + "', 'old', '" + script.filename()
                 + "', " + script.checksum()
                 + ", 'node', 1, 1)";
        }

        void assertEvolved() throws SQLException {
            assertThat(scalar("SELECT schema_version FROM aether_schema_history_meta")).isEqualTo(3);
            assertThat(scalar("SELECT count(*) FROM information_schema.key_column_usage WHERE table_name = "
                             + "'aether_schema_history' AND column_name = 'script_key'" + currentSchema())).isEqualTo(1);
            assertThat(scalar("SELECT count(*) FROM aether_schema_history WHERE type = 'VERSIONED' AND script_key = '-'")).isEqualTo(1);
            assertThat(scalar("SELECT count(*) FROM aether_schema_history WHERE type = 'REPEATABLE' AND script_key = script")).isEqualTo(rows());
        }

        private long columns(String column) throws SQLException {
            return scalar("SELECT count(*) FROM information_schema.columns WHERE table_name = 'aether_schema_history' "
                         + "AND column_name = '" + column
                         + "'" + currentSchema());
        }

        /// Both engines list every database's tables in `information_schema`.
        private String currentSchema() {
            return container() instanceof PostgreSQLContainer<?>
                   ? " AND table_schema = current_schema()"
                   : " AND table_schema = DATABASE()";
        }

        /// The connector a run dies on: the first statement containing `marker` takes effect, then the run fails.
        private static SqlConnector stoppingAfter(String marker, SqlConnector delegate) {
            return (SqlConnector) Proxy.newProxyInstance(SqlConnector.class.getClassLoader(),
                                                         new Class<?>[]{SqlConnector.class},
                                                         (_, method, args) -> forward(delegate, marker, method, args));
        }

        private static SqlConnector refusing(String marker, SqlConnector delegate) {
            return (SqlConnector) Proxy.newProxyInstance(SqlConnector.class.getClassLoader(),
                                                         new Class<?>[]{SqlConnector.class},
                                                         (_, method, args) -> refuseOrForward(delegate,
                                                                                              marker,
                                                                                              method,
                                                                                              args));
        }

        private static Object refuseOrForward(SqlConnector delegate, String marker, Method method, Object[] args) throws Throwable {
            return method.getName()
                         .equals("update") && ((String) args[0]).contains(marker)
                   ? Causes.cause(STOP).promise()
                   : method.invoke(delegate, args);
        }

        private static Object forward(SqlConnector delegate, String marker, Method method, Object[] args) throws Throwable {
            var result = method.invoke(delegate, args);

            return method.getName()
                         .equals("update") && ((String) args[0]).contains(marker)
                   ? ((Promise<?>) result).flatMap(_ -> Causes.cause(STOP).promise())
                   : result;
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

        void execute(String sql) throws SQLException {
            try (var connection = open(database); var statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }

        long scalar(String sql) throws SQLException {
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
