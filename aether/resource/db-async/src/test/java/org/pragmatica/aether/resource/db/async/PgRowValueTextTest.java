package org.pragmatica.aether.resource.db.async;

import org.junit.jupiter.api.Test;
import org.pragmatica.postgres.TestPgRows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// A stored value must not appear in what a failed column read says about itself.
class PgRowValueTextTest {
    private static final String STORED = "s3cr3t-value";

    @Test
    void getInt_onText_doesNotQuoteTheValue() {
        new PgRowAccessor(TestPgRows.textAndBytes(STORED, null)).getInt("text")
                                                                .onSuccess(value -> fail("Expected a failure, got " + value))
                                                                .onFailure(cause -> assertThat(cause.message()).contains("getInt(text)")
                                                                                                               .doesNotContain(STORED));
    }
}
