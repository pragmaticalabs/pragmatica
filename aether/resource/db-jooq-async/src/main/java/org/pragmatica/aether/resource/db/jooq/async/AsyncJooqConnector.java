// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async;

import java.util.List;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.aether.resource.db.jooq.async.internal.jooq.JooqR2dbcOperations;
import org.pragmatica.aether.resource.db.jooq.async.internal.jooq.JooqR2dbcQueries;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.aether.resource.db.jooq.async.internal.postgres.PgAsyncConnectionFactory;
import org.pragmatica.aether.resource.db.jooq.async.internal.r2dbc.R2dbcError;
import org.pragmatica.aether.resource.db.jooq.async.internal.r2dbc.ReactiveOperations;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.Record;
import org.jooq.ResultQuery;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


final class AsyncJooqConnector implements JooqConnector {
    private final DatabaseConnectorConfig config;
    private final ConnectionFactory connectionFactory;
    private final SQLDialect dialect;
    private final JooqR2dbcOperations operations;

    private AsyncJooqConnector(DatabaseConnectorConfig config,
                               ConnectionFactory connectionFactory,
                               SQLDialect dialect) {
        this.config = config;
        this.connectionFactory = connectionFactory;
        this.dialect = dialect;
        this.operations = JooqR2dbcOperations.jooqR2dbcOperations(connectionFactory, dialect);
    }

    static AsyncJooqConnector asyncJooqConnector(DatabaseConnectorConfig config,
                                                 PgAsyncConnectionFactory connectionFactory) {
        var dialect = JooqConnector.mapDialect(config.effectiveType(DatabaseConnectorConfig.Transport.ASYNC));

        return asyncJooqConnector(config, connectionFactory, dialect);
    }

    /// The connector over any R2DBC connection factory.
    static AsyncJooqConnector asyncJooqConnector(DatabaseConnectorConfig config,
                                                 ConnectionFactory connectionFactory,
                                                 SQLDialect dialect) {
        return new AsyncJooqConnector(config, connectionFactory, dialect);
    }

    @Override
    public DSLContext dsl() {
        return operations.dsl();
    }

    @Override
    public <R extends Record> Promise<R> fetchOne(ResultQuery<R> query) {
        return operations.fetchOne(query)
                         .mapError(AsyncJooqConnector::toConnectorError);
    }

    @Override
    public <R extends Record> Promise<Option<R>> fetchOptional(ResultQuery<R> query) {
        return operations.fetchOptional(query)
                         .mapError(AsyncJooqConnector::toConnectorError);
    }

    @Override
    public <R extends Record> Promise<List<R>> fetch(ResultQuery<R> query) {
        return operations.fetch(query)
                         .mapError(AsyncJooqConnector::toConnectorError);
    }

    @Override
    public Promise<Integer> execute(Query query) {
        return operations.execute(query)
                         .mapError(AsyncJooqConnector::toConnectorError);
    }

    @Override
    public <T> Promise<T> transactional(JooqConnector.TransactionCallback<T> callback) {
        return withConnection(conn -> beginAndExecute(conn, callback).fold(result -> resolveTransaction(conn, result)));
    }

    @Override
    public DatabaseConnectorConfig config() {
        return config;
    }

    @Override
    public DatabaseType databaseType() {
        return config.effectiveType(DatabaseConnectorConfig.Transport.ASYNC);
    }

    @Override
    public Promise<Boolean> isHealthy() {
        return operations.fetchOne(dsl().selectOne())
                         .map(_ -> true)
                         .recover(_ -> false);
    }

    @Override
    public Promise<Unit> stop() {
        if (connectionFactory instanceof PgAsyncConnectionFactory pgFactory) {
            return pgFactory.connectible()
                            .close();
        }

        if (connectionFactory instanceof AutoCloseable closeable) {
            return Promise.lift(DatabaseConnectorError::databaseFailure, closeable::close).mapToUnit();
        }

        return Promise.success(Unit.unit());
    }

    private <T> Promise<T> withConnection(java.util.function.Function<Connection, Promise<T>> operation) {
        return ReactiveOperations.<Connection> fromPublisher(connectionFactory.create()).flatMap(conn -> executeAndClose(conn,
                                                                                                                         operation));
    }

    private <T> Promise<T> executeAndClose(Connection conn,
                                           java.util.function.Function<Connection, Promise<T>> operation) {
        return operation.apply(conn)
                        .fold(result -> closeAndResolve(conn, result));
    }

    private static <T> Promise<T> closeAndResolve(Connection conn, Result<T> result) {
        return ReactiveOperations.fromVoidPublisher(conn.close()).fold(_ -> Promise.resolved(result));
    }

    private <T> Promise<T> beginAndExecute(Connection conn, JooqConnector.TransactionCallback<T> callback) {
        return ReactiveOperations.fromVoidPublisher(conn.beginTransaction())
                                 .flatMap(_ -> runCallback(callback,
                                                           new TransactionalAsyncJooqConnector(config, conn, dialect)))
                                 .flatMap(result -> commitAndResolve(conn, result));
    }

    /// What the callback throws may quote a value it read, so it is mapped as a failed row read is.
    private static <T> Promise<T> runCallback(JooqConnector.TransactionCallback<T> callback, JooqConnector connector) {
        return Result.lift(AsyncJooqConnector::callbackFailure,
                           () -> callback.execute(connector))
                     .fold(Cause::promise, promise -> promise);
    }

    private static Cause callbackFailure(Throwable throwable) {
        return toConnectorError(R2dbcError.fromException(throwable));
    }

    private static <T> Promise<T> commitAndResolve(Connection conn, T result) {
        return ReactiveOperations.fromVoidPublisher(conn.commitTransaction()).map(_ -> result);
    }

    private static <T> Promise<T> resolveTransaction(Connection conn, Result<T> result) {
        return result.fold(cause -> rollbackAndFail(conn, cause), Promise::success);
    }

    private static <T> Promise<T> rollbackAndFail(Connection conn, Cause cause) {
        return ReactiveOperations.fromVoidPublisher(conn.rollbackTransaction()).fold(_ -> cause.promise());
    }

    static Cause toConnectorError(Cause cause) {
        if (cause instanceof R2dbcError r2dbcError) {
            return switch (r2dbcError) {
                case R2dbcError.NoResult _ -> DatabaseConnectorError.ResultNotFound.INSTANCE;
                case R2dbcError.MultipleResults m -> DatabaseConnectorError.multipleResults(m.count());
                case R2dbcError.ConnectionFailed c -> classified(c.sqlState(),
                                                                 c.message(),
                                                                 DatabaseConnectorError.connectionFailed(c.message(),
                                                                                                         none(),
                                                                                                         c.sqlState()));
                case R2dbcError.ConstraintViolation v -> classified(v.sqlState(),
                                                                    v.constraint(),
                                                                    DatabaseConnectorError.constraintViolation("unknown",
                                                                                                               v.constraint(),
                                                                                                               v.sqlState()));
                case R2dbcError.Timeout t -> DatabaseConnectorError.timeout(t.operation());
                case R2dbcError.QueryFailed q -> classified(q.sqlState(),
                                                            q.message(),
                                                            DatabaseConnectorError.queryFailed("",
                                                                                               q.message(),
                                                                                               none(),
                                                                                               q.sqlState()));
                case R2dbcError.DatabaseFailure d -> DatabaseConnectorError.databaseFailure(d.cause());
            };
        }

        return cause;
    }

    /// One SQLSTATE classification for every connector (`DatabaseConnectorError.fromSqlState`): a server error reads the
    /// same through JDBC and R2DBC, and `08007`, `08P01` and `57014` are never transient. Without a SQLSTATE the driver
    /// layer's own classification stands.
    private static DatabaseConnectorError classified(Option<String> sqlState,
                                                     String message,
                                                     DatabaseConnectorError unclassified) {
        return sqlState.map(state -> DatabaseConnectorError.fromSqlState(some(state),
                                                                         "",
                                                                         message,
                                                                         none()))
                       .or(unclassified);
    }

    private record TransactionalAsyncJooqConnector(DatabaseConnectorConfig config,
                                                   Connection connection,
                                                   SQLDialect dialect) implements JooqConnector {
        @Override
        public DSLContext dsl() {
            return DSL.using(dialect);
        }

        @Override
        public <R extends Record> Promise<R> fetchOne(ResultQuery<R> query) {
            return JooqR2dbcQueries.fetchAll(connection, dialect, query)
                                   .flatMap(records -> JooqConnector.extractSingleResult(records).async())
                                   .mapError(AsyncJooqConnector::toConnectorError);
        }

        @Override
        public <R extends Record> Promise<Option<R>> fetchOptional(ResultQuery<R> query) {
            return JooqR2dbcQueries.fetchAll(connection, dialect, query)
                                   .map(JooqConnector::extractOptionalResult)
                                   .mapError(AsyncJooqConnector::toConnectorError);
        }

        @Override
        public <R extends Record> Promise<List<R>> fetch(ResultQuery<R> query) {
            return JooqR2dbcQueries.fetchAll(connection, dialect, query).mapError(AsyncJooqConnector::toConnectorError);
        }

        @Override
        public Promise<Integer> execute(Query query) {
            return JooqR2dbcQueries.execute(connection, dialect, query).mapError(AsyncJooqConnector::toConnectorError);
        }

        @Override
        public <T> Promise<T> transactional(JooqConnector.TransactionCallback<T> callback) {
            return callback.execute(this);
        }

        @Override
        public Promise<Boolean> isHealthy() {
            return Promise.success(true);
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }
    }
}
