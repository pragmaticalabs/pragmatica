// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransactionRollbackException;
import java.util.List;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.aether.resource.db.jooq.jdbc.RowReadListener.RowReadFailure;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.jooq.DSLContext;
import org.jooq.ExecuteListenerProvider;
import org.jooq.Query;
import org.jooq.Record;
import org.jooq.ResultQuery;
import org.jooq.SQLDialect;
import org.jooq.exception.DataTypeException;
import org.jooq.exception.MappingException;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListenerProvider;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


@SuppressWarnings("JBCT-EX-01")
public final class JdbcJooqConnector implements JooqConnector {
    private static final String TRANSACTION = "TRANSACTION";
    private static final System.Logger LOG = System.getLogger(JdbcJooqConnector.class.getName());

    private static final ExecuteListenerProvider ROW_READS = new DefaultExecuteListenerProvider(new RowReadListener());

    private final DatabaseConnectorConfig config;
    private final DataSource dataSource;
    private final SQLDialect dialect;
    private final DSLContext dsl;

    private JdbcJooqConnector(DatabaseConnectorConfig config, DataSource dataSource, SQLDialect dialect) {
        this.config = config;
        this.dataSource = dataSource;
        this.dialect = dialect;
        this.dsl = DSL.using(dialect);
    }

    public static JdbcJooqConnector jdbcJooqConnector(DatabaseConnectorConfig config, DataSource dataSource) {
        var dialect = JooqConnector.mapDialect(config.effectiveType(DatabaseConnectorConfig.Transport.JDBC));

        return new JdbcJooqConnector(config, dataSource, dialect);
    }

    public static JdbcJooqConnector jdbcJooqConnector(DatabaseConnectorConfig config,
                                                      DataSource dataSource,
                                                      SQLDialect dialect) {
        return new JdbcJooqConnector(config, dataSource, dialect);
    }

    @Override
    public DSLContext dsl() {
        return dsl;
    }

    @Override
    public <R extends Record> Promise<R> fetchOne(ResultQuery<R> query) {
        return Promise.lift(e -> mapException(e,
                                              query.getSQL()),
                            () -> doFetchOne(query))
                      .flatMap(Result::async);
    }

    @Override
    public <R extends Record> Promise<Option<R>> fetchOptional(ResultQuery<R> query) {
        return Promise.lift(e -> mapException(e, query.getSQL()), () -> doFetchOptional(query));
    }

    @Override
    public <R extends Record> Promise<List<R>> fetch(ResultQuery<R> query) {
        return Promise.lift(e -> mapException(e, query.getSQL()), () -> doFetch(query));
    }

    @Override
    public Promise<Integer> execute(Query query) {
        return Promise.lift(e -> mapException(e, query.getSQL()), () -> doExecute(query));
    }

    @Override
    public <T> Promise<T> transactional(TransactionCallback<T> callback) {
        return Promise.lift(e -> mapException(e, TRANSACTION), () -> runTransaction(callback)).flatMap(Result::async);
    }

    @Override
    public DatabaseConnectorConfig config() {
        return config;
    }

    @Override
    public DatabaseType databaseType() {
        return config.effectiveType(DatabaseConnectorConfig.Transport.JDBC);
    }

    @Override
    public Promise<Boolean> isHealthy() {
        return Promise.lift(DatabaseConnectorError::databaseFailure, () -> checkHealth(dataSource)).recover(_ -> false);
    }

    @Override
    public Promise<Unit> stop() {
        return Promise.lift(DatabaseConnectorError::databaseFailure, () -> closeDataSource(dataSource));
    }

    private <R extends Record> Result<R> doFetchOne(ResultQuery<R> query) throws Exception {
        try (var conn = dataSource.getConnection()) {
            return JooqConnector.extractSingleResult(context(conn, dialect).fetch(query));
        }
    }

    private <R extends Record> Option<R> doFetchOptional(ResultQuery<R> query) throws Exception {
        try (var conn = dataSource.getConnection()) {
            return JooqConnector.extractOptionalResult(context(conn, dialect).fetch(query));
        }
    }

    private <R extends Record> List<R> doFetch(ResultQuery<R> query) throws Exception {
        try (var conn = dataSource.getConnection()) {
            return context(conn, dialect).fetch(query);
        }
    }

    private int doExecute(Query query) throws Exception {
        try (var conn = dataSource.getConnection()) {
            return context(conn, dialect).execute(query);
        }
    }

    /// The context of every statement run on a connection: it marks row read failures, see [RowReadListener].
    private static DSLContext context(Connection conn, SQLDialect dialect) {
        return DSL.using(conn, dialect)
                  .configuration()
                  .derive(ROW_READS)
                  .dsl();
    }

    private <T> Result<T> runTransaction(TransactionCallback<T> callback) throws Exception {
        try (var conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                var transactionalConnector = new TransactionalJooqConnector(config, conn, dialect);
                var result = callback.execute(transactionalConnector).await();

                return result.fold(cause -> rollbackAndFail(conn, cause), value -> commitAndReturn(conn, value));
            } catch (Exception e) {
                rollbackSilently(conn);

                throw e;
            }
        }
    }

    private <T> Result<T> rollbackAndFail(Connection conn, Cause cause) {
        rollbackSilently(conn);

        return cause.result();
    }

    private <T> Result<T> commitAndReturn(Connection conn, T value) {
        return Result.lift(e -> mapException(e, "COMMIT"), conn::commit).map(_ -> value);
    }

    private Unit rollbackSilently(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.DEBUG, "Rollback failed", e);
        }

        return unit();
    }

    private static boolean checkHealth(DataSource dataSource) throws Exception {
        try (var conn = dataSource.getConnection()) {
            return conn.isValid(5);
        }
    }

    private static Unit closeDataSource(DataSource dataSource) throws Exception {
        if (dataSource instanceof AutoCloseable closeable) {
            closeable.close();
        }

        return unit();
    }

    static DatabaseConnectorError mapException(Throwable throwable, String sql) {
        return throwable instanceof RowReadFailure failure
               ? rowReadFailed(failure.origin(), sql)
               : statementFailed(throwable, sql);
    }

    private static DatabaseConnectorError statementFailed(Throwable throwable, String sql) {
        return sqlException(throwable).map(e -> mapSqlException(e, sql))
                           .or(() -> driverless(throwable, sql));
    }

    /// A failure raised while reading rows is answered by class and SQLSTATE only: its text may quote a stored value.
    /// The class is that of the innermost cause, the converter's or the driver's own exception.
    private static DatabaseConnectorError rowReadFailed(Throwable origin, String sql) {
        return statedException(origin).map(e -> mapReadException(e, sql))
                              .or(() -> DatabaseConnectorError.readFailed(sql,
                                                                          rootCause(origin)));
    }

    private static Option<SQLException> statedException(Throwable throwable) {
        return throwable instanceof SQLException e && (e instanceof SQLTimeoutException || option(e.getSQLState()).isPresent())
               ? some(e)
               : option(throwable.getCause()).flatMap(JdbcJooqConnector::statedException);
    }

    private static DatabaseConnectorError mapReadException(SQLException e, String sql) {
        return e instanceof SQLTimeoutException
               ? DatabaseConnectorError.timeout(sql)
               : DatabaseConnectorError.fromSqlState(option(e.getSQLState()),
                                                     sql,
                                                     e.getClass().getSimpleName(),
                                                     none());
    }

    private static Throwable rootCause(Throwable throwable) {
        return option(throwable.getCause()).map(JdbcJooqConnector::rootCause)
                     .or(throwable);
    }

    /// A row conversion failure may quote the stored value, so it is answered by the error's class only.
    private static DatabaseConnectorError driverless(Throwable throwable, String sql) {
        return throwable instanceof DataTypeException || throwable instanceof MappingException
               ? DatabaseConnectorError.readFailed(sql, throwable)
               : DatabaseConnectorError.databaseFailure(throwable);
    }

    /// jOOQ reports a JDBC failure as a `DataAccessException` whose cause is the `SQLException` carrying the SQLSTATE.
    private static Option<SQLException> sqlException(Throwable throwable) {
        return throwable instanceof SQLException e
               ? some(e)
               : option(throwable.getCause()).flatMap(JdbcJooqConnector::sqlException);
    }

    private static DatabaseConnectorError mapSqlException(SQLException e, String sql) {
        return switch (e) {
            case SQLTimeoutException _ -> DatabaseConnectorError.timeout(sql);
            case SQLIntegrityConstraintViolationException c -> DatabaseConnectorError.constraintViolation("unknown",
                                                                                                          c.getMessage(),
                                                                                                          option(c.getSQLState()));
            case SQLTransactionRollbackException r -> DatabaseConnectorError.transactionRollback(r.getMessage(),
                                                                                                 option(r.getSQLState()));
            default -> DatabaseConnectorError.fromSqlState(option(e.getSQLState()), sql, e.getMessage(), some(e));
        };
    }

    private record TransactionalJooqConnector(DatabaseConnectorConfig config, Connection conn, SQLDialect dialect) implements JooqConnector {
        @Override
        public DSLContext dsl() {
            return context(conn, dialect);
        }

        @Override
        public <R extends Record> Promise<R> fetchOne(ResultQuery<R> query) {
            return Promise.lift(e -> mapException(e,
                                                  query.getSQL()),
                                () -> txFetchOne(query))
                          .flatMap(Result::async);
        }

        @Override
        public <R extends Record> Promise<Option<R>> fetchOptional(ResultQuery<R> query) {
            return Promise.lift(e -> mapException(e, query.getSQL()), () -> txFetchOptional(query));
        }

        @Override
        public <R extends Record> Promise<List<R>> fetch(ResultQuery<R> query) {
            return Promise.lift(e -> mapException(e, query.getSQL()), () -> context(conn, dialect).fetch(query));
        }

        @Override
        public Promise<Integer> execute(Query query) {
            return Promise.lift(e -> mapException(e, query.getSQL()), () -> context(conn, dialect).execute(query));
        }

        @Override
        public <T> Promise<T> transactional(TransactionCallback<T> callback) {
            return callback.execute(this);
        }

        @Override
        public Promise<Boolean> isHealthy() {
            return Promise.lift(DatabaseConnectorError::databaseFailure,
                                () -> conn.isValid(5))
                          .recover(_ -> false);
        }

        private <R extends Record> Result<R> txFetchOne(ResultQuery<R> query) {
            return JooqConnector.extractSingleResult(context(conn, dialect).fetch(query));
        }

        private <R extends Record> Option<R> txFetchOptional(ResultQuery<R> query) {
            return JooqConnector.extractOptionalResult(context(conn, dialect).fetch(query));
        }
    }
}
