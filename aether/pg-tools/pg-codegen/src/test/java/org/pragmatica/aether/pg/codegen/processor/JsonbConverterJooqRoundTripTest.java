// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.aether.resource.db.jooq.async.AsyncJooqConnectorFactory;
import org.pragmatica.testing.DockerRequirement;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// #2392: the generated `<Type>JsonbConverter` of a `@Jsonb` record, wired as a jOOQ `forcedType` converter, round
/// trips typed documents through the jOOQ-async connector (`AsyncJooqConnectorFactory`, the real provisioning path)
/// into a `jsonb` column (`<Type>JsonbConverter`) and a `json` column (`<Type>JsonbConverter.Json`). The stored value is
/// read back as the raw column with plain SQL, because a typed read-back can hide a converter that was skipped. Non-ASCII
/// text (Cyrillic, an emoji as a UTF-16 surrogate pair) catches any charset other than UTF-8. Self-skips when no Docker
/// daemon is reachable.
class JsonbConverterJooqRoundTripTest {
    private static final String DDL = "CREATE TABLE conv_docs (id INT PRIMARY KEY, pb JSONB, pj JSON, lv JSONB)";

    private static final String SCENARIO = """
        package test;

        import java.util.List;

        import org.jooq.Field;
        import org.jooq.Table;
        import org.jooq.impl.DSL;
        import org.jooq.impl.SQLDataType;
        import org.pragmatica.aether.resource.db.jooq.JooqConnector;
        import org.pragmatica.lang.Option;

        public final class Scenario {
            static final Table<?> TABLE = DSL.table("conv_docs");
            static final Field<Integer> ID = DSL.field("id", Integer.class);
            static final Field<Profile> JSONB_DOC = DSL.field("pb", SQLDataType.JSONB.asConvertedDataType(new ProfileJsonbConverter()));
            static final Field<Profile> JSON_DOC = DSL.field("pj", SQLDataType.JSON.asConvertedDataType(new ProfileJsonbConverter.Json()));
            static final Field<Level> LEVEL = DSL.field("lv", SQLDataType.JSONB.asConvertedDataType(new LevelJsonbConverter()));

            static final Address KYIV = new Address("Київ", "01001");
            static final Profile ANN = new Profile("Іван 😀", Option.some("ваня"), List.of(KYIV, new Address("Львів", "79000")), KYIV);
            static final Profile BOB = new Profile("Bob", Option.none(), List.of(), new Address("Odesa", "65000"));

            public static List<Object> roundTrip(JooqConnector db) {
                db.execute(db.dsl().insertInto(TABLE, ID, JSONB_DOC, JSON_DOC, LEVEL).values(1, ANN, BOB, Level.HIGH)).await().unwrap();
                db.execute(db.dsl().insertInto(TABLE, ID, JSONB_DOC, JSON_DOC).values(2, BOB, ANN)).await().unwrap();

                var first = db.fetchOne(db.dsl().select(JSONB_DOC, JSON_DOC, LEVEL).from(TABLE).where(ID.eq(1))).await().unwrap();
                var second = db.fetchOne(db.dsl().select(JSONB_DOC, JSON_DOC, LEVEL).from(TABLE).where(ID.eq(2))).await().unwrap();

                return List.of(ANN, first.get(JSONB_DOC), BOB, first.get(JSON_DOC), Level.HIGH, first.get(LEVEL),
                               BOB, second.get(JSONB_DOC), ANN, second.get(JSON_DOC));
            }

            public static List<Object> update(JooqConnector db) {
                db.execute(db.dsl().insertInto(TABLE, ID, JSONB_DOC, JSON_DOC).values(3, BOB, BOB)).await().unwrap();
                db.execute(db.dsl().update(TABLE).set(JSONB_DOC, ANN).set(JSON_DOC, ANN).where(ID.eq(3))).await().unwrap();

                var row = db.fetchOne(db.dsl().select(JSONB_DOC, JSON_DOC).from(TABLE).where(ID.eq(3))).await().unwrap();

                return List.of(ANN, row.get(JSONB_DOC), ANN, row.get(JSON_DOC));
            }

            public static Object readNull(JooqConnector db) {
                db.execute(db.dsl().insertInto(TABLE, ID).values(4)).await().unwrap();

                return db.fetchOne(db.dsl().select(JSONB_DOC, JSON_DOC, LEVEL).from(TABLE).where(ID.eq(4))).await().unwrap().get(JSONB_DOC);
            }
        }
        """;

    private static PostgreSQLContainer<?> postgres;
    private static JooqConnector connector;
    private static ClassLoader scenarioLoader;
    private static Class<?> scenario;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startPostgres() throws Exception {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required for the live-PostgreSQL round trip");
        scenario = compileScenario();
        postgres = new PostgreSQLContainer<>("postgres:16");
        postgres.start();
        connector = new AsyncJooqConnectorFactory().provision(connectorConfig()).await().unwrap();
    }

    @AfterAll
    static void stopPostgres() {
        if (connector != null) {
            connector.stop().await();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void freshTable() {
        connector.execute(connector.dsl().query("DROP TABLE IF EXISTS conv_docs")).await().unwrap();
        connector.execute(connector.dsl().query(DDL)).await().unwrap();
    }

    @Test
    void jsonbAndJsonColumns_roundTripTypedDocuments_throughTheGeneratedConverter() throws Exception {
        assertPairs(invoke("roundTrip"));
    }

    @Test
    void storedValue_isTheCodecsDocument_notTheJavaToString() throws Exception {
        invoke("roundTrip");

        assertThat(raw("SELECT pb ->> 'name' FROM conv_docs WHERE id = 1")).isEqualTo("Іван 😀");
        assertThat(raw("SELECT pj ->> 'name' FROM conv_docs WHERE id = 1")).isEqualTo("Bob");
        assertThat(raw("SELECT pj::text FROM conv_docs WHERE id = 1")).as("the codec's fixed defaults: an absent Option is null, NullInclusion.INCLUDE")
                                                                    .isEqualTo("{\"name\":\"Bob\",\"nick\":null,\"addresses\":[],\"home\":{\"city\":\"Odesa\",\"zip\":\"65000\"}}");
        assertThat(raw("SELECT lv::text FROM conv_docs WHERE id = 1")).as("an enum is a JSON string").isEqualTo("\"HIGH\"");
    }

    @Test
    void update_storesTheConvertedDocument() throws Exception {
        assertPairs(invoke("update"));
        assertThat(raw("SELECT pb ->> 'name' FROM conv_docs WHERE id = 3")).isEqualTo("Іван 😀");
    }

    @Test
    void sqlNull_readsAsNull() throws Exception {
        assertThat(invoke("readNull")).isNull();
    }

    private static void assertPairs(Object pairs) {
        var list = (List<?>) pairs;

        for (var i = 0; i < list.size(); i += 2) {
            assertThat(list.get(i + 1)).as("pair %d", i / 2).isEqualTo(list.get(i));
        }
    }

    private static String raw(String sql) {
        return connector.fetchOne(connector.dsl().resultQuery(sql)).await().unwrap().get(0, String.class);
    }

    private static Object invoke(String name) throws Exception {
        return scenario.getMethod(name, JooqConnector.class).invoke(null, connector);
    }

    private static Class<?> compileScenario() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(List.of(new TestCompilationHelper.SourceEntry("test/Types.java",
                                                                                                                    JsonbConverterGenerationTest.PROFILE_TYPES),
                                                                              new TestCompilationHelper.SourceEntry("test/Scenario.java",
                                                                                                                    SCENARIO)),
                                                                      tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        scenarioLoader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()},
                                            JsonbConverterJooqRoundTripTest.class.getClassLoader());

        return scenarioLoader.loadClass("test.Scenario");
    }

    private static DatabaseConnectorConfig connectorConfig() {
        var host = postgres.getHost();
        var port = postgres.getMappedPort(5432);
        var database = postgres.getDatabaseName();

        return DatabaseConnectorConfig.databaseConnectorConfigBuilder()
                                      .withName("jsonb-converter-round-trip")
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
