package org.pragmatica.aether.resource.db.jooq.jdbc;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import org.pragmatica.aether.resource.db.DatabaseConnectorError;

import org.jooq.exception.DataTypeException;
import org.jooq.exception.MappingException;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// A stored value must not appear in what a failed row conversion says about itself.
class JdbcJooqRowConversionTextTest {
    private static final String STORED = "s3cr3t-value";
    private static final String SQL = "SELECT name FROM row_values";

    @Test
    void mapException_dataTypeFailure_doesNotQuoteTheValue() {
        assertClassOnly(new DataTypeException("Cannot convert " + STORED), "DataTypeException");
    }

    @Test
    void mapException_mappingFailure_doesNotQuoteTheValue() {
        assertClassOnly(new MappingException("Cannot map " + STORED), "MappingException");
    }

    @Test
    void mapException_conversionFailureCausedByASqlException_keepsItsSqlStateWithoutTheText() {
        var driver = new SQLException("Bad value " + STORED, "22018");

        assertClassOnly(new DataTypeException("Cannot convert " + STORED, driver), "SQLException");
        assertClassOnly(new MappingException("Cannot map " + STORED, driver), "SQLException");
        assertThat(JdbcJooqConnector.mapException(new DataTypeException(STORED, driver), SQL)).isInstanceOfSatisfying(DatabaseConnectorError.QueryFailed.class,
                                                                                                                      failed -> assertThat(failed.sqlState()).isEqualTo(some("22018")));
    }

    @Test
    void mapException_foreignExceptionCausedByASqlException_keepsItsSqlStateWithoutTheText() {
        var cause = JdbcJooqConnector.mapException(new IllegalStateException(STORED, new SQLException(STORED, "23505")),
                                                   SQL);

        assertThat(cause).isInstanceOfSatisfying(DatabaseConnectorError.ConstraintViolation.class,
                                                 violation -> assertThat(violation.sqlState()).isEqualTo(some("23505")));
        assertThat(cause.toString()).doesNotContain(STORED);
    }

    @Test
    void mapException_conversionFailureCausedByATimeout_isATimeoutWithoutTheText() {
        var cause = JdbcJooqConnector.mapException(new DataTypeException(STORED, new SQLTimeoutException(STORED)), SQL);

        assertThat(cause).isEqualTo(DatabaseConnectorError.timeout(SQL));
        assertThat(cause.toString()).doesNotContain(STORED);
    }

    @Test
    void mapException_driverFailureWithoutASqlState_keepsTheDriverText() {
        assertThat(JdbcJooqConnector.mapException(new SQLException("pool is closed"), SQL).message()).contains("pool is closed");
    }

    @Test
    void mapException_driverFailureCausedByADriverFailure_keepsTheDriverText() {
        assertThat(JdbcJooqConnector.mapException(new SQLException("pool is closed", new SQLException("socket")), SQL).message()).contains("pool is closed");
    }

    private static void assertClassOnly(Throwable error, String errorClass) {
        var cause = JdbcJooqConnector.mapException(error, SQL);

        assertThat(cause.message()).contains(errorClass).doesNotContain(STORED);
        assertThat(cause.toString()).doesNotContain(STORED);
    }
}
