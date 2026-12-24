// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.resource.db.async.PgSqlConnectorFactory;
import org.pragmatica.testing.DockerRequirement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// #4390: an `IS` form applies to the whole comparison before it, so nothing derived from the comparison may assume the
/// comparison holds, and a parameter belongs to the other side of its own comparison. Each query shape is compiled by
/// the processor, and the shapes that are accepted read a row with a NULL column from a live PostgreSQL 16. The live
/// test self-skips when no Docker daemon is reachable.
class IsPrecedencePostgresTest {
    private static final String DDL = "CREATE TABLE nullables (id BIGINT PRIMARY KEY, note TEXT, flag BOOLEAN, doc JSONB)";

    private static final String REPO = """
        package test;

        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.Promise;

        import java.util.List;

        record Doc(String k) { static Doc doc(String k) { return new Doc(k); } }

        record Row(long id, Option<String> note) { static Row row(long id, Option<String> note) { return new Row(id, note); } }

        @PgSql
        public interface IsRepo {
            @Query("SELECT id, note FROM nullables WHERE note = :p IS NULL")
            Promise<List<Row>> unknownComparison(String p);

            @Query("SELECT id, note FROM nullables WHERE doc = :p IS NULL")
            Promise<List<Row>> unknownDocument(Doc p);

            @Query("SELECT id, note FROM nullables WHERE doc = :p IS DISTINCT FROM flag")
            Promise<List<Row>> documentThenDistinct(Doc p);

            @Query("SELECT id, note FROM nullables WHERE flag IS DISTINCT FROM :p = doc")
            Promise<List<Row>> distinctThenDocument(Doc p);
        }
        """;

    private static final String SCENARIO = """
        package test;

        import org.pragmatica.aether.resource.db.PgSqlConnector;
        import org.pragmatica.lang.Option;

        import java.util.List;

        public final class Scenario {
            public static List<Object> run(PgSqlConnector db) {
                var repo = IsRepoFactory.isRepo(db);
                var nullRow = List.of(Row.row(1L, Option.none()));

                return List.of(nullRow, repo.unknownComparison("a").await().unwrap(),
                               nullRow, repo.unknownDocument(Doc.doc("v")).await().unwrap(),
                               nullRow, repo.documentThenDistinct(Doc.doc("v")).await().unwrap(),
                               nullRow, repo.distinctThenDocument(Doc.doc("v")).await().unwrap());
            }
        }
        """;

    @TempDir
    Path tempDir;

    /// Row 1 has a NULL in both compared columns; row 2 matches both comparisons and its `flag` is true.
    @Test
    void comparisonUnderIs_readsTheRowWithNullColumns() throws Exception {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required for the live-PostgreSQL read");
        var scenario = compileScenario();

        try (var postgres = new PostgreSQLContainer<>("postgres:16")) {
            postgres.start();
            var connector = new PgSqlConnectorFactory().provision(connectorConfig(postgres)).await().unwrap();

            connector.update(DDL).await().unwrap();
            connector.update("INSERT INTO nullables VALUES (1, NULL, true, NULL), (2, 'a', true, '{\"k\": \"v\"}')").await().unwrap();
            assertPairs((List<?>) scenario.getMethod("run", PgSqlConnector.class).invoke(null, connector));
            connector.stop().await();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"note = :p IS NULL",
                            ":p = note ISNULL",
                            "note = :p IS UNKNOWN",
                            "note = :p IS NOT TRUE",
                            "note = :p IS NOT FALSE",
                            "note = :p IS DISTINCT FROM flag"})
    void columnOfAComparisonUnderIs_isNotReadIntoAPlainField(String condition) throws Exception {
        var result = compile("String note", "note", condition);

        assertThat(result.success()).as(result.diagnostics()).isFalse();
        assertThat(result.diagnostics()).contains("column 'nullables.note' is nullable");
    }

    @Test
    void columnOfAComparisonUnderIsTrue_isReadIntoAPlainField() throws Exception {
        var result = compile("String note", "note", "note = :p IS TRUE");

        assertThat(result.success()).as(result.diagnostics()).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"doc = :p IS NULL",
                            ":p = doc IS NOT TRUE",
                            "doc = :p IS DISTINCT FROM flag",
                            "flag IS DISTINCT FROM :p = doc"})
    void stringComparedWithAJsonColumnUnderIs_isRefused(String condition) throws Exception {
        var result = compile("long id", "id", condition);

        assertThat(result.success()).as(result.diagnostics()).isFalse();
        assertThat(result.diagnostics()).contains("'p' is a String bound to column 'nullables.doc'");
    }

    /// The left side is the boolean `doc IS NULL`, so `:p` meets `note` or that boolean and never `doc`.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"doc IS NULL IS DISTINCT FROM :p = note",
                            "doc IS NULL IS DISTINCT FROM :p",
                            "doc IS NULL = :p"})
    void stringBesideAJsonColumnAcrossIs_isNotPairedWithIt(String condition) throws Exception {
        var result = compile("long id", "id", condition);

        assertThat(result.success()).as(result.diagnostics()).isTrue();
    }

    private TestCompilationHelper.CompilationResult compile(String fields, String column, String condition) throws Exception {
        var source = """
            package test;

            import org.pragmatica.aether.pg.codegen.annotation.Query;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.lang.Promise;

            import java.util.List;

            %s

            @PgSql
            public interface ProbeRepo {
                @Query("SELECT %s FROM nullables WHERE %s")
                Promise<List<Row>> find(String p);
            }
            """.formatted(TestCompilationHelper.rowRecord("Row", fields), column, condition);

        return TestCompilationHelper.compileWithProcessor(source, "test/ProbeRepo.java", tempDir);
    }

    private Class<?> compileScenario() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(List.of(new TestCompilationHelper.SourceEntry("test/IsRepo.java", REPO),
                                                                              new TestCompilationHelper.SourceEntry("test/Scenario.java", SCENARIO)),
                                                                      tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        return new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()},
                                  IsPrecedencePostgresTest.class.getClassLoader()).loadClass("test.Scenario");
    }

    private static void assertPairs(List<?> pairs) {
        for (var i = 0; i < pairs.size(); i += 2) {
            assertThat(pairs.get(i + 1)).as("query %d", i / 2 + 1).isEqualTo(pairs.get(i));
        }
    }

    private static DatabaseConnectorConfig connectorConfig(PostgreSQLContainer<?> postgres) {
        var host = postgres.getHost();
        var port = postgres.getMappedPort(5432);
        var database = postgres.getDatabaseName();

        return DatabaseConnectorConfig.databaseConnectorConfigBuilder()
                                      .withName("is-precedence")
                                      .withType(DatabaseType.POSTGRESQL)
                                      .withHost(host)
                                      .withPort(port)
                                      .withDatabase(database)
                                      .withUsername(postgres.getUsername())
                                      .withPassword(postgres.getPassword())
                                      .withAsyncUrl("postgresql://" + host + ":" + port + "/" + database)
                                      .build()
                                      .unwrap();
    }
}
