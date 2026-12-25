package org.pragmatica.aether.resource.db.jooq.async.internal.r2dbc;

import org.jooq.exception.DataTypeException;
import org.jooq.exception.MappingException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A stored value must not appear in what a failed row conversion says about itself.
class R2dbcRowConversionTextTest {
    private static final String STORED = "s3cr3t-value";

    @Test
    void fromException_dataTypeFailure_doesNotQuoteTheValue() {
        assertClassOnly(new DataTypeException("Cannot convert " + STORED), "DataTypeException");
    }

    @Test
    void fromException_mappingFailure_doesNotQuoteTheValue() {
        assertClassOnly(new MappingException("Cannot map " + STORED), "MappingException");
    }

    private static void assertClassOnly(Throwable error, String errorClass) {
        var cause = R2dbcError.fromException(error);

        assertThat(cause.message()).contains(errorClass)
                                   .doesNotContain(STORED);
        assertThat(cause.toString()).doesNotContain(STORED);
    }
}
