package org.pragmatica.aether.resource.db.jooq.jdbc;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import org.h2.jdbcx.JdbcDataSource;
import org.jooq.Converter;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Result;
import org.jooq.ResultQuery;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.DataTypeException;
import org.jooq.exception.SQLStateClass;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// A stored value must not appear anywhere in the cause chain of a fetch whose row could not be read. The message of a
/// link made from a throwable is its printed stack trace, so the chain covers the causes of that throwable too.
@SuppressWarnings("JBCT-EX-01")  // a jOOQ converter can only fail by throwing
class JdbcJooqReadFailureTest {
    private static final String STORED = "s3cr3t-value";
    private static final Table<?> ITEMS = DSL.table("items");

    private static final Field<String> REJECTED = DSL.field("name", SQLDataType.VARCHAR.asConvertedDataType(rejecting()));

    private static final Field<String> MISTYPED = DSL.field("name", SQLDataType.VARCHAR.asConvertedDataType(mistyped()));

    private static final Field<String> ERRING = DSL.field("name", SQLDataType.VARCHAR.asConvertedDataType(erring()));

    private static final Field<Integer> AS_NUMBER = DSL.field("name", Integer.class);

    private static final String DIVISION_BY_ZERO = "22012";

    private JdbcDataSource dataSource;
    private DatabaseConnectorConfig config;
    private JooqConnector connector;

    private static Converter<String, String> rejecting() {
        return Converter.of(String.class, String.class, JdbcJooqReadFailureTest::reject, user -> user);
    }

    private static Converter<String, String> mistyped() {
        return Converter.of(String.class, String.class, JdbcJooqReadFailureTest::mistype, user -> user);
    }

    private static String reject(String stored) {
        throw new IllegalStateException("cannot hold " + stored);
    }

    private static Converter<String, String> erring() {
        return Converter.of(String.class, String.class, JdbcJooqReadFailureTest::err, user -> user);
    }

    private static String err(String stored) {
        throw new AssertionError("cannot hold " + stored);
    }

    private static String mistype(String stored) {
        throw new DataTypeException("cannot convert " + stored);
    }

    @BeforeEach
    void freshTable() {
        dataSource = new JdbcDataSource();

        dataSource.setURL("jdbc:h2:mem:read_failures;DB_CLOSE_DELAY=-1");
        config = databaseConnectorConfigBuilder().withName("read-failures")
                                                   .withHost("localhost")
                                                   .withDatabase("read_failures")
                                                   .withType(DatabaseType.H2)
                                                   .build()
                                                   .unwrap();

        connector = JdbcJooqConnector.jdbcJooqConnector(config, dataSource, SQLDialect.H2);
        success(connector.execute(connector.dsl().query("DROP TABLE IF EXISTS items")));
        success(connector.execute(connector.dsl().query("CREATE TABLE items(id INT PRIMARY KEY, name VARCHAR(64))")));
        success(connector.execute(connector.dsl().query("INSERT INTO items VALUES (1, '" + STORED + "')")));
    }

    @Test
    void fetch_converterFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.fetch(select(REJECTED)), "IllegalStateException");
        assertReadFailure(connector.fetch(select(MISTYPED)), "DataTypeException");
    }

    @Test
    void fetchOne_converterFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.fetchOne(select(REJECTED)), "IllegalStateException");
    }

    @Test
    void fetchOptional_converterFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.fetchOptional(select(REJECTED)), "IllegalStateException");
    }

    @Test
    void fetch_returningConverterFailure_keepsTheValueOutOfTheChain() {
        var insert = connector.dsl()
                              .insertInto(ITEMS,
                                          DSL.field("id", Integer.class),
                                          DSL.field("name", String.class))
                              .values(2, STORED)
                              .returningResult(REJECTED);

        assertReadFailure(connector.fetch(insert), "IllegalStateException");
    }

    @Test
    void fetch_driverColumnReadFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.fetch(select(AS_NUMBER)), "SQLDataException");
    }

    @Test
    void transactionalFetch_converterFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.transactional(tx -> tx.fetch(select(REJECTED))),
                          "IllegalStateException");
        assertReadFailure(connector.transactional(tx -> tx.fetchOne(select(REJECTED))),
                          "IllegalStateException");
        assertReadFailure(connector.transactional(tx -> tx.fetchOptional(select(REJECTED))),
                          "IllegalStateException");
    }

    @Test
    void transactionalDsl_converterFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.transactional(tx -> Promise.success(tx.dsl().fetch(select(REJECTED)).size())),
                          "IllegalStateException");
    }

    @Test
    void fetch_converterError_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.fetch(select(ERRING)), "AssertionError");
        assertReadFailure(connector.fetchOne(select(ERRING)), "AssertionError");
        assertReadFailure(connector.fetchOptional(select(ERRING)), "AssertionError");
    }

    @Test
    void transactionalFetch_converterError_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.transactional(tx -> tx.fetch(select(ERRING))),
                          "AssertionError");
        assertReadFailure(connector.transactional(tx -> tx.fetchOne(select(ERRING))),
                          "AssertionError");
    }

    @Test
    void execute_bindConverterFailure_keepsTheBoundValueOutOfTheChain() {
        assertReadFailure(connector.execute(insertBound(DSL.val(STORED,
                                                                SQLDataType.VARCHAR.asConvertedDataType(unbindable())))),
                          "IllegalStateException");
    }

    @Test
    void transactionalDsl_converterError_keepsTheValueOutOfTheReturnedFailure() {
        assertReadFailure(connector.transactional(tx -> Promise.success(tx.dsl().fetch(select(ERRING)).size())),
                          "AssertionError");
    }

    @Test
    void transactionalDsl_converterError_logsNothingAtInfoOrAbove() {
        var logged = new CopyOnWriteArrayList<String>();
        var handler = collectingInto(logged);
        var root = Logger.getLogger("");

        root.addHandler(handler);

        try {
            System.getLogger("control").log(System.Logger.Level.INFO, "control");
            failure(connector.transactional(tx -> Promise.success(tx.dsl().fetch(select(ERRING)).size())));
        } finally {
            root.removeHandler(handler);
        }

        assertThat(logged).containsExactly("control");
    }

    @Test
    void transactionalDsl_converterFailure_reachesTheCallbackAsADataAccessExceptionWithoutTheValue() {
        var seen = seenByCallback(tx -> tx.dsl().fetch(select(REJECTED)));

        assertThat(seen).hasNoCause();
        assertThat(seen.sqlState()).isEqualTo("00000");
        assertThat(seen.sqlStateClass()).isEqualTo(SQLStateClass.NONE);
        assertThat(Causes.fromThrowable(seen).message()).contains("Row read failed").doesNotContain(STORED);
    }

    @Test
    void transactionalDsl_failureOfALaterRow_keepsItsSqlStateForTheCallback() {
        var seen = seenByCallback(JdbcJooqReadFailureTest::divideByZeroOnTheSecondRow);

        assertThat(seen).hasNoCause();
        assertThat(seen.sqlState()).isEqualTo(DIVISION_BY_ZERO);
        assertThat(seen.sqlStateClass()).isEqualTo(SQLStateClass.C22_DATA_EXCEPTION);
    }

    @Test
    void transactionalDsl_failureOfALaterRow_isClassifiedByItsSqlStateWithoutTheText() {
        var cause = failure(connector.transactional(tx -> Promise.success(divideByZeroOnTheSecondRow(tx).size())));

        assertThat(cause).isInstanceOfSatisfying(DatabaseConnectorError.QueryFailed.class,
                                                 failed -> assertThat(failed.sqlState()).isEqualTo(some(DIVISION_BY_ZERO)));
        assertThat(chainOf(cause)).doesNotContain("Division by zero");
    }

    @Test
    void transactional_callbackThrowsAnError_rollsBackBeforeTheConnectionIsClosed() {
        var calls = new CopyOnWriteArrayList<String>();
        var recorded = JdbcJooqConnector.jdbcJooqConnector(config, recording(calls), SQLDialect.H2);

        assertReadFailure(recorded.transactional(_ -> Promise.success(err(STORED))), "AssertionError");
        assertThat(calls).containsSubsequence("rollback", "close");
    }

    @Test
    void fetch_syntaxError_reportsTheDriverText() {
        var cause = failure(connector.fetch(connector.dsl().resultQuery("SELEKT name FROM items")));

        assertThat(cause).isInstanceOf(DatabaseConnectorError.QueryFailed.class);
        assertThat(cause.message()).contains("Syntax error");
        assertThat(cause.source().isPresent()).isTrue();
    }

    @Test
    void fetch_missingColumn_reportsTheColumn() {
        var cause = failure(connector.fetch(connector.dsl().resultQuery("SELECT no_such_column FROM items")));

        assertThat(cause).isInstanceOf(DatabaseConnectorError.QueryFailed.class);
        assertThat(cause.message().toUpperCase()).contains("NO_SUCH_COLUMN");
    }

    @Test
    void execute_constraintViolation_isStillAConstraintViolation() {
        var cause = failure(connector.execute(connector.dsl().query("INSERT INTO items VALUES (1, 'other')")));

        assertThat(cause).isInstanceOf(DatabaseConnectorError.ConstraintViolation.class);
    }

    /// Rows are computed one at a time, so the statement runs and the second row fails while it is read.
    private static Result<? extends Record> divideByZeroOnTheSecondRow(JooqConnector tx) {
        tx.dsl().execute("SET LAZY_QUERY_EXECUTION 1");

        tx.dsl().execute("INSERT INTO items VALUES (2, 'other')");

        return tx.dsl().fetch("SELECT 10 / (id - 2) FROM items");
    }

    private DataAccessException seenByCallback(Consumer<JooqConnector> read) {
        var seen = new AtomicReference<DataAccessException>();

        success(connector.transactional(tx -> Promise.success(record(tx, read, seen))));

        return seen.get();
    }

    private static boolean record(JooqConnector tx,
                                  Consumer<JooqConnector> read,
                                  AtomicReference<DataAccessException> seen) {
        try {
            read.accept(tx);
        } catch (DataAccessException e) {
            seen.set(e);
        }

        return true;
    }

    private static Handler collectingInto(List<String> logged) {
        var handler = new Handler() {
            @Override
            public void publish(LogRecord entry) {
                logged.add(entry.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        handler.setLevel(Level.INFO);

        return handler;
    }

    private DataSource recording(List<String> calls) {
        return proxy(DataSource.class,
                     (_, method, args) -> proxy(Connection.class,
                                                recordingCalls((Connection) method.invoke(dataSource, args), calls)));
    }

    private static InvocationHandler recordingCalls(Connection connection, List<String> calls) {
        return (_, method, args) -> {
            calls.add(method.getName());

            return method.invoke(connection, args);
        };
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static Converter<String, String> unbindable() {
        return Converter.of(String.class, String.class, stored -> stored, JdbcJooqReadFailureTest::reject);
    }

    private static Query insertBound(Field<String> value) {
        return DSL.using(SQLDialect.H2)
                  .insertInto(ITEMS,
                              DSL.field("id", Integer.class),
                              DSL.field("name", String.class))
                  .values(DSL.val(3), value);
    }

    private static <T> ResultQuery<Record1<T>> select(Field<T> field) {
        return DSL.using(SQLDialect.H2)
                  .select(field)
                  .from(ITEMS);
    }

    private static void assertReadFailure(Promise<?> promise, String errorClass) {
        var chain = chainOf(failure(promise));

        assertThat(chain).contains(errorClass).doesNotContain(STORED);
    }

    private static String chainOf(Cause cause) {
        var chain = new StringBuilder(cause.toString());

        cause.iterate(link -> chain.append(" <- ")
                                   .append(link)
                                   .append(link.message()));

        return chain.toString();
    }

    private static <T> Cause failure(Promise<T> promise) {
        return promise.await(timeSpan(10).seconds())
                      .fold(cause -> cause,
                            value -> fail("expected a failure but got " + value));
    }

    private static <T> T success(Promise<T> promise) {
        return promise.await(timeSpan(10).seconds())
                      .fold(cause -> fail("expected success but got " + cause.message()),
                            value -> value);
    }
}
