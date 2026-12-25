// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.resource.db.async.PgSqlConnectorFactory;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.DockerRequirement;
import org.testcontainers.containers.PostgreSQLContainer;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// #3014 acceptance: a generated `@PgSql` adapter built over the connector a `PgSqlConnector.transactional` callback
/// receives runs its statements on the transaction connector, and the transaction commits or rolls back with the callback.
class GeneratedAdapterTransactionalTest {
    private static final String SOURCE = """
        package test;

        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Promise;
        import org.pragmatica.lang.Unit;

        @PgSql
        public interface TxRepo {
            @Query("UPDATE orders SET status = :status WHERE id = :id")
            Promise<Unit> rename(long id, String status);

            @Query("INSERT INTO orders (id, status) VALUES (:id, :status)")
            Promise<Unit> add(long id, String status);
        }
        """;

    @TempDir
    Path tempDir;

    private final List<String> events = new ArrayList<>();

    @Test
    void generatedAdapter_runsOnTheTransactionConnector_andCommits() throws Exception {
        var factory = adapterFactory();
        var result = pool().transactional(tx -> rename(factory, tx)).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(events).containsExactly("tx-update", "commit");
    }

    @Test
    void generatedAdapter_failureAfterwards_rollsBack() throws Exception {
        var factory = adapterFactory();
        var result = pool().transactional(tx -> rename(factory, tx).flatMap(_ -> Causes.cause("boom").<Object>promise()))
                           .await();

        assertThat(result.isFailure()).isTrue();
        assertThat(events).containsExactly("tx-update", "rollback");
    }

    /// Against a real server: the two queries made over `tx` roll back together, while the same generated adapter built
    /// over the pool connector commits on its own, before the transaction and from inside its callback alike.
    @Test
    void generatedAdapter_twoQueriesInOneTransaction_rollBackTogether() throws Exception {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker not available -- skipping the real-PostgreSQL rollback test");

        var factory = adapterFactory();

        try (var postgres = new PostgreSQLContainer<>("postgres:16")) {
            postgres.start();

            var connector = connect(postgres);

            connector.update("CREATE TABLE orders (id BIGINT PRIMARY KEY, status TEXT NOT NULL)").await().unwrap();
            call(factory, connector, "add", 1L, "NEW").await().unwrap();

            var outcome = connector.transactional(tx -> changeThenFail(factory, connector, tx))
                                   .await()
                                   .fold(Cause::message, Object::toString);
            var orders = connector.queryOne("SELECT string_agg(id || ':' || status, ',' ORDER BY id) AS state FROM orders",
                                            row -> row.getString("state"))
                                  .await()
                                  .unwrap();

            assertThat(outcome).isEqualTo("boom");
            assertThat(orders).isEqualTo("1:NEW,3:NEW");

            connector.stop().await().unwrap();
        }
    }

    /// Reaching the final failure proves that all three queries before it succeeded.
    private static Promise<Object> changeThenFail(Class<?> factory, PgSqlConnector pool, PgSqlConnector tx) {
        return call(factory, tx, "add", 2L, "NEW").flatMap(_ -> rename(factory, tx))
                                                  .flatMap(_ -> call(factory, pool, "add", 3L, "NEW"))
                                                  .flatMap(_ -> Causes.cause("boom").<Object>promise());
    }

    private static PgSqlConnector connect(PostgreSQLContainer<?> postgres) {
        var host = postgres.getHost();
        var port = postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT);
        var config = DatabaseConnectorConfig.databaseConnectorConfigBuilder()
                                            .withName("tx-rollback")
                                            .withType(DatabaseType.POSTGRESQL)
                                            .withHost(host)
                                            .withPort(port)
                                            .withDatabase(postgres.getDatabaseName())
                                            .withUsername(postgres.getUsername())
                                            .withPassword(postgres.getPassword())
                                            .withAsyncUrl("postgresql://" + host + ":" + port + "/" + postgres.getDatabaseName())
                                            .build()
                                            .unwrap();

        return new PgSqlConnectorFactory().provision(config).await().unwrap();
    }

    private static Promise<Object> rename(Class<?> factory, PgSqlConnector tx) {
        return call(factory, tx, "rename", 1L, "SHIPPED");
    }

    /// The generated factory method only accepts a `PgSqlConnector`, which is what `tx` is statically.
    private static Promise<Object> call(Class<?> factory, PgSqlConnector connector, String query, long id, String status) {
        try {
            var repo = factory.getMethod("txRepo", PgSqlConnector.class).invoke(null, connector);
            var method = repo.getClass().getMethod(query, long.class, String.class);
            method.setAccessible(true);

            return ((Promise<?>) method.invoke(repo, id, status)).map(unit -> (Object) unit);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private Class<?> adapterFactory() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(SOURCE, "test/TxRepo.java", tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        var loader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()}, getClass().getClassLoader());

        return loader.loadClass("test.TxRepoFactory");
    }

    private PgSqlConnector pool() {
        InvocationHandler handler = (proxy, method, args) -> poolCall(proxy, method, args);

        return (PgSqlConnector) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PgSqlConnector.class}, handler);
    }

    private Object poolCall(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
        }
        if ("transactional".equals(method.getName())) {
            return ((SqlConnector.TransactionCallback<?>) args[0]).execute(transactionConnector())
                                                                  .onSuccess(_ -> events.add("commit"))
                                                                  .onFailure(_ -> events.add("rollback"));
        }
        return null;
    }

    private SqlConnector transactionConnector() {
        return (SqlConnector) Proxy.newProxyInstance(getClass().getClassLoader(),
                                                     new Class<?>[]{SqlConnector.class},
                                                     (_, method, _) -> recordUpdate(method.getName()));
    }

    private Object recordUpdate(String name) {
        if (!"update".equals(name)) {
            return null;
        }
        events.add("tx-update");
        return Promise.success(1);
    }
}
