package org.pragmatica.aether.resource.db.jooq.async;

import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;

import io.r2dbc.h2.H2ConnectionFactory;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import org.jooq.Converter;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.Record1;
import org.jooq.ResultQuery;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.exception.DataTypeException;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// A stored value must not appear anywhere in the cause chain of a fetch whose row could not be read. The message of a
/// link made from a throwable is its printed stack trace, so the chain covers the causes of that throwable too.
@SuppressWarnings("JBCT-EX-01")  // a jOOQ converter can only fail by throwing
class AsyncJooqConnectorReadFailureTest {
    private static final String STORED = "s3cr3t-value";
    private static final Table<?> ITEMS = DSL.table("items");

    private static final Field<String> REJECTED = DSL.field("name", SQLDataType.VARCHAR.asConvertedDataType(rejecting()));

    private static final Field<String> MISTYPED = DSL.field("name", SQLDataType.VARCHAR.asConvertedDataType(mistyped()));

    private static final Field<String> ERRING = DSL.field("name", SQLDataType.VARCHAR.asConvertedDataType(erring()));

    private static final Field<String> UNREADABLE = DSL.field("name",
                                                              SQLDataType.VARCHAR.asConvertedDataType(unreadable()));

    private Connection keeper;
    private JooqConnector connector;

    private static Converter<String, String> rejecting() {
        return Converter.of(String.class, String.class, AsyncJooqConnectorReadFailureTest::reject, user -> user);
    }

    private static Converter<String, String> mistyped() {
        return Converter.of(String.class, String.class, AsyncJooqConnectorReadFailureTest::mistype, user -> user);
    }

    private static Promise<String> quote(String stored) {
        throw new IllegalStateException("Cannot use " + stored);
    }

    private static String reject(String stored) {
        throw new IllegalStateException("cannot hold " + stored);
    }

    private static Converter<String, String> erring() {
        return Converter.of(String.class, String.class, AsyncJooqConnectorReadFailureTest::err, user -> user);
    }

    private static String err(String stored) {
        throw new AssertionError("cannot hold " + stored);
    }

    private static String mistype(String stored) {
        throw new DataTypeException("cannot convert " + stored);
    }

    @BeforeEach
    void freshTable() {
        var factory = H2ConnectionFactory.inMemory("async_read_failures");

        keeper = Mono.from(factory.create()).block();
        var config = databaseConnectorConfigBuilder().withName("read-failures")
                                                   .withHost("localhost")
                                                   .withDatabase("async_read_failures")
                                                   .withType(DatabaseType.H2)
                                                   .build()
                                                   .unwrap();

        connector = AsyncJooqConnector.asyncJooqConnector(config, factory, SQLDialect.H2);
        success(connector.execute(connector.dsl().query("DROP TABLE IF EXISTS items")));
        success(connector.execute(connector.dsl().query("CREATE TABLE items(id INT PRIMARY KEY, name VARCHAR(64))")));
        success(connector.execute(connector.dsl().query("INSERT INTO items VALUES (1, '" + STORED + "')")));
    }

    @AfterEach
    void release() {
        Mono.from(keeper.close()).block();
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
    void transactionalFetch_converterFailure_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.transactional(tx -> tx.fetch(select(REJECTED))),
                          "IllegalStateException");
        assertReadFailure(connector.transactional(tx -> tx.fetchOne(select(REJECTED))),
                          "IllegalStateException");
        assertReadFailure(connector.transactional(tx -> tx.fetchOptional(select(REJECTED))),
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
    void transactional_callbackThrows_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.transactional(_ -> quote(STORED)), "IllegalStateException");
    }

    @Test
    void transactional_callbackThrowsAnError_keepsTheValueOutOfTheChain() {
        assertReadFailure(connector.transactional(_ -> Promise.success(err(STORED))),
                          "AssertionError");
    }

    @Test
    void execute_bindConverterFailure_keepsTheBoundValueOutOfTheChain() {
        assertReadFailure(connector.execute(insertBound(DSL.val(STORED,
                                                                SQLDataType.VARCHAR.asConvertedDataType(unbindable())))),
                          "IllegalStateException");
    }

    /// H2 reads a mismatched type as null, so a converter raises the driver's exception for the unreadable column.
    @Test
    void fetch_driverColumnReadFailure_keepsItsSqlStateWithoutTheText() {
        var cause = failure(connector.fetch(select(UNREADABLE)));

        assertThat(cause).isInstanceOfSatisfying(DatabaseConnectorError.QueryFailed.class,
                                                 failed -> assertThat(failed.sqlState()).isEqualTo(some("22018")));
        assertThat(chainOf(cause)).contains("R2dbcNonTransientResourceException").doesNotContain(STORED);
    }

    @Test
    void fetch_syntaxError_reportsTheDriverText() {
        var cause = failure(connector.fetch(connector.dsl().resultQuery("SELEKT name FROM items")));

        assertThat(cause).isInstanceOf(DatabaseConnectorError.QueryFailed.class);
        assertThat(cause.message()).contains("Syntax error");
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

    private static Converter<String, String> unreadable() {
        return Converter.of(String.class, String.class, AsyncJooqConnectorReadFailureTest::failAsDriver, user -> user);
    }

    private static String failAsDriver(String stored) {
        throw new R2dbcNonTransientResourceException("cannot convert " + stored, "22018");
    }

    private static Converter<String, String> unbindable() {
        return Converter.of(String.class, String.class, stored -> stored, AsyncJooqConnectorReadFailureTest::reject);
    }

    private static Query insertBound(Field<String> value) {
        return DSL.using(SQLDialect.H2)
                  .insertInto(ITEMS,
                              DSL.field("id", Integer.class),
                              DSL.field("name", String.class))
                  .values(DSL.val(3),
                          value);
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
