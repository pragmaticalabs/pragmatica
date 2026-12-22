package org.pragmatica.aether.pg.codegen.processor;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.resource.db.async.PgSqlConnectorFactory;
import org.pragmatica.testing.DockerRequirement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// #3969: lists and maps round-trip through real `jsonb` and `json` columns, marked and inferred, from all three
/// positions. Skipped without Docker.
class JsonbCollectionPostgresRoundTripTest {
    private static final String COLLECTIONS = """
        CREATE TABLE collections (
            id BIGINT PRIMARY KEY,
            tags JSONB NOT NULL,
            ints JSONB NOT NULL,
            longs JSONB NOT NULL,
            flags JSON NOT NULL,
            items JSONB NOT NULL,
            labels JSONB NOT NULL,
            extra JSONB
        )""";

    // The schema files declare `doc` NOT NULL; here it is not, so a NULL can reach the plain List that reads it.
    private static final String UNMAPPED = "CREATE TABLE loose_docs (id BIGINT PRIMARY KEY, doc JSONB)";

    private static final String SCENARIO = """
        package %1$s;

        import java.util.List;
        import java.util.Map;

        import org.pragmatica.aether.resource.db.PgSqlConnector;
        import org.pragmatica.lang.Option;

        public final class Scenario {
            static final CollectionRow FULL = new CollectionRow(1L, List.of("a", "Київ"), List.of(1, 2), List.of(5_000_000_000L), List.of(true, false),
                                            List.of(new Tag("x")), Map.of("k", "v"), Option.some(List.of("e")));
            static final CollectionRow EMPTY = new CollectionRow(2L, List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), Option.none());

            public static List<Object> roundTrip(PgSqlConnector db) {
                var repo = BagRepoFactory.bagRepo(db);
                repo.insert(FULL).await().unwrap();
                repo.insert(EMPTY).await().unwrap();
                %2$s
            }
            %3$s
        }
        """;

    private static final String MARKED_CHECKS = """
        return List.of(Option.some(FULL), repo.findById(1L).await().unwrap(),
                               Option.some(EMPTY), repo.findById(2L).await().unwrap(),
                               1L, repo.countByTags(FULL.tags()).await().unwrap(),
                           FULL.extra(), repo.extraOf(1L).await().unwrap(),
                           Option.none(), repo.extraOf(2L).await().unwrap(),
                               Option.some(FULL.labels()), repo.labelsOf(1L).await().unwrap(),
                               List.of(FULL.items(), EMPTY.items()), repo.allItems().await().unwrap());""";

    private static final String UNMAPPED_CALLS = """

        public static List<Object> unmapped(PgSqlConnector db) {
            var repo = BagRepoFactory.bagRepo(db);
            return List.of(1L, repo.countNested(List.of(List.of("a"), List.of())).await().unwrap(),
                           Option.some(Map.of("g", List.of(new Tag("y")))), repo.grouped(2L).await().unwrap());
        }

        public static boolean looseFails(PgSqlConnector db, long id) {
            return BagRepoFactory.bagRepo(db).loose(id).await().isFailure();
        }

        public static boolean requiredFails(PgSqlConnector db, long id) {
            return BagRepoFactory.bagRepo(db).required(id).await().isFailure();
        }""";

    private static final String INFERRED_CHECKS = """
        return List.of(Option.some(FULL), repo.findById(1L).await().unwrap(),
                               Option.some(EMPTY), repo.findById(2L).await().unwrap(),
                               List.of(FULL), repo.findByTags(FULL.tags()).await().unwrap(),
                               1L, repo.countByLabels(FULL.labels()).await().unwrap());""";

    private static PostgreSQLContainer<?> postgres;
    private static PgSqlConnector connector;
    private static Class<?> marked;
    private static Class<?> inferred;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startPostgres() throws Exception {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required for the live-PostgreSQL round trip");
        compileScenarios();
        postgres = new PostgreSQLContainer<>("postgres:16");
        postgres.start();
        connector = new PgSqlConnectorFactory().provision(connectorConfig()).await().unwrap();
    }

    private static DatabaseConnectorConfig connectorConfig() {
        var host = postgres.getHost();
        var port = postgres.getMappedPort(5432);
        var database = postgres.getDatabaseName();

        return DatabaseConnectorConfig.databaseConnectorConfigBuilder()
                                      .withName("jsonb-collections")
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
    void freshTables() {
        connector.update("DROP TABLE IF EXISTS collections, loose_docs").await().unwrap();
        connector.update(COLLECTIONS).await().unwrap();
        connector.update(UNMAPPED).await().unwrap();
    }

    @Test
    void markedCollections_roundTripFromEveryPosition() throws Exception {
        assertPairs(invoke(marked, "roundTrip"));
        // `none()` is SQL NULL, not the JSON text `null`; an empty container is `[]` or `{}`.
        assertThat(connector.update("UPDATE collections SET id = id WHERE id = 2 AND extra IS NULL"
                                    + " AND tags::text = '[]' AND labels::text = '{}'")
                            .await()
                            .unwrap()).isEqualTo(1);
    }

    @Test
    void inferredCollections_roundTripWithoutMarkers() throws Exception {
        assertPairs(invoke(inferred, "roundTrip"));
    }

    @Test
    void nestedDocuments_bindAndDecode() throws Exception {
        connector.update("INSERT INTO loose_docs VALUES (1, '[[\"a\"],[]]'), (2, '{\"g\":[{\"name\":\"y\"}]}')").await().unwrap();

        assertPairs(invoke(marked, "unmapped"));
    }

    @Test
    void sqlNullOrNullElement_intoPlainList_fails() throws Exception {
        connector.update("INSERT INTO loose_docs VALUES (1, NULL), (2, '[\"a\",null]'), (3, '[\"a\"]')").await().unwrap();

        var fails = marked.getMethod("looseFails", PgSqlConnector.class, long.class);
        var requiredFails = marked.getMethod("requiredFails", PgSqlConnector.class, long.class);

        assertThat(fails.invoke(null, connector, 1L)).isEqualTo(true);
        assertThat(fails.invoke(null, connector, 2L)).isEqualTo(true);
        assertThat(fails.invoke(null, connector, 3L)).isEqualTo(false);
        // A method that returns the document itself.
        assertThat(requiredFails.invoke(null, connector, 1L)).isEqualTo(true);
    }

    private static void compileScenarios() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(
            List.of(new TestCompilationHelper.SourceEntry("test/BagRepo.java", CollectionFixtures.MARKED),
                    new TestCompilationHelper.SourceEntry("test/Scenario.java",
                                                          SCENARIO.formatted("test", MARKED_CHECKS, UNMAPPED_CALLS)),
                    new TestCompilationHelper.SourceEntry("inferred/BagRepo.java", CollectionFixtures.INFERRED),
                    new TestCompilationHelper.SourceEntry("inferred/Scenario.java",
                                                          SCENARIO.formatted("inferred", INFERRED_CHECKS, ""))),
            tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        var loader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()},
                                        JsonbCollectionPostgresRoundTripTest.class.getClassLoader());

        marked = loader.loadClass("test.Scenario");
        inferred = loader.loadClass("inferred.Scenario");
    }

    private static Object invoke(Class<?> scenario, String name) throws Exception {
        return scenario.getMethod(name, PgSqlConnector.class).invoke(null, connector);
    }

    // Alternating expected / actual.
    private static void assertPairs(Object result) {
        var pairs = (List<?>) result;

        for (var i = 0; i < pairs.size(); i += 2) {
            assertThat(pairs.get(i + 1)).as("pair %d", i / 2).isEqualTo(pairs.get(i));
        }
    }
}
