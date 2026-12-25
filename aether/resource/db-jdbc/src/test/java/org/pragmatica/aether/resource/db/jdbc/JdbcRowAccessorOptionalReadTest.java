package org.pragmatica.aether.resource.db.jdbc;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import org.pragmatica.aether.resource.db.RowMapper.RowAccessor;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// `getOptional` reads a nullable column: SQL NULL is empty, a value is read as `getObject` reads it, and a type the
/// driver cannot convert to fails (#3012).
class JdbcRowAccessorOptionalReadTest {
    private static final String ROW_SQL = "SELECT 'text' AS text_value, CAST(7 AS INTEGER) AS int_value,"
                                        + " CAST(8 AS BIGINT) AS long_value, CAST(9 AS SMALLINT) AS short_value,"
                                        + " CAST(1.5 AS DOUBLE PRECISION) AS double_value,"
                                        + " CAST(2.5 AS REAL) AS float_value, TRUE AS bool_value,"
                                        + " CAST(12.34 AS DECIMAL(10, 2)) AS decimal_value,"
                                        + " X'0102' AS bytes_value,"
                                        + " CAST('00000000-0000-0000-0000-000000000001' AS UUID) AS uuid_value,"
                                        + " DATE '2026-01-02' AS date_value,"
                                        + " TIMESTAMP '2026-01-02 03:04:05' AS time_value,"
                                        + " TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05+00' AS instant_value";

    private static final String NULL_SQL = "SELECT CAST(NULL AS VARCHAR) AS text_value,"
                                         + " CAST(NULL AS INTEGER) AS int_value, CAST(NULL AS BIGINT) AS long_value,"
                                         + " CAST(NULL AS SMALLINT) AS short_value,"
                                         + " CAST(NULL AS DOUBLE PRECISION) AS double_value,"
                                         + " CAST(NULL AS REAL) AS float_value, CAST(NULL AS BOOLEAN) AS bool_value,"
                                         + " CAST(NULL AS DECIMAL(10, 2)) AS decimal_value,"
                                         + " CAST(NULL AS VARBINARY) AS bytes_value, CAST(NULL AS UUID) AS uuid_value,"
                                         + " CAST(NULL AS DATE) AS date_value,"
                                         + " CAST(NULL AS TIMESTAMP) AS time_value,"
                                         + " CAST(NULL AS TIMESTAMP WITH TIME ZONE) AS instant_value";

    private Connection connection;

    @BeforeEach
    void openConnection() throws SQLException {
        connection = DriverManager.getConnection("jdbc:h2:mem:optional_reads");
    }

    @AfterEach
    void close() throws SQLException {
        connection.close();
    }

    @Test
    void getOptional_string_readsValueAndNull() throws SQLException {
        assertReads("text_value", String.class, "text");
    }

    @Test
    void getOptional_integer_readsValueAndNull() throws SQLException {
        assertReads("int_value", Integer.class, 7);
    }

    @Test
    void getOptional_long_readsValueAndNull() throws SQLException {
        assertReads("long_value", Long.class, 8L);
    }

    @Test
    void getOptional_short_readsValueAndNull() throws SQLException {
        assertReads("short_value", Short.class, (short) 9);
    }

    @Test
    void getOptional_double_readsValueAndNull() throws SQLException {
        assertReads("double_value", Double.class, 1.5);
    }

    @Test
    void getOptional_float_readsValueAndNull() throws SQLException {
        assertReads("float_value", Float.class, 2.5f);
    }

    @Test
    void getOptional_boolean_readsValueAndNull() throws SQLException {
        assertReads("bool_value", Boolean.class, true);
    }

    @Test
    void getOptional_bigDecimal_readsValueAndNull() throws SQLException {
        assertReads("decimal_value", BigDecimal.class, new BigDecimal("12.34"));
    }

    @Test
    void getOptional_byteArray_readsValueAndNull() throws SQLException {
        assertReads("bytes_value", byte[].class, new byte[]{1, 2});
    }

    @Test
    void getOptional_uuid_readsValueAndNull() throws SQLException {
        assertReads("uuid_value", UUID.class, UUID.fromString("00000000-0000-0000-0000-000000000001"));
    }

    @Test
    void getOptional_localDate_readsValueAndNull() throws SQLException {
        assertReads("date_value", LocalDate.class, LocalDate.of(2026, 1, 2));
    }

    @Test
    void getOptional_localDateTime_readsValueAndNull() throws SQLException {
        assertReads("time_value", LocalDateTime.class, LocalDateTime.of(2026, 1, 2, 3, 4, 5));
    }

    @Test
    void getOptional_instant_readsValueAndNull() throws SQLException {
        assertReads("instant_value", Instant.class, Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void getOptional_unconvertibleValue_fails() throws SQLException {
        assertConversionFailure(row(ROW_SQL).getOptional("text_value", Integer.class),
                                "getOptional(text_value, Integer)");
    }

    @Test
    void getOptional_unsupportedType_fails() throws SQLException {
        assertConversionFailure(row(ROW_SQL).getOptional("int_value", Thread.class), "getOptional(int_value, Thread)");
    }

    private <V> void assertReads(String column, Class<V> type, V expected) throws SQLException {
        row(ROW_SQL).getOptional(column, type)
           .onFailure(cause -> fail(cause.message()))
           .onSuccess(value -> assertPresent(value, expected));
        row(NULL_SQL).getOptional(column, type)
           .onFailure(cause -> fail(cause.message()))
           .onSuccess(value -> assertThat(value.isEmpty()).isTrue());
    }

    private static <V> void assertPresent(Option<V> value, V expected) {
        value.onEmpty(() -> fail("Expected " + expected)).onPresent(actual -> assertThat(actual).isEqualTo(expected));
    }

    private static <T> void assertConversionFailure(Result<T> result, String context) {
        result.onSuccess(value -> fail("Expected a failure, got " + value))
              .onFailure(cause -> assertThat(cause.message()).contains(context));
    }

    private RowAccessor row(String sql) throws SQLException {
        var resultSet = connection.createStatement().executeQuery(sql);

        assertThat(resultSet.next()).isTrue();

        return new JdbcRowAccessor(resultSet);
    }
}
