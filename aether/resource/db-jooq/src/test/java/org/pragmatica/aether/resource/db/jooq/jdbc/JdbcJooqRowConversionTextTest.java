package org.pragmatica.aether.resource.db.jooq.jdbc;

import org.jooq.exception.DataTypeException;
import org.jooq.exception.MappingException;
import org.junit.jupiter.api.Test;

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

    private static void assertClassOnly(Throwable error, String errorClass) {
        var cause = JdbcJooqConnector.mapException(error, SQL);

        assertThat(cause.message()).contains(errorClass)
                                   .doesNotContain(STORED);
        assertThat(cause.toString()).doesNotContain(STORED);
    }
}
