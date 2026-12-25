package org.pragmatica.aether.resource.db.async;

import org.pragmatica.postgres.Oid;
import org.pragmatica.postgres.TestPgRows;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// A stored value must not appear in what a failed column read says about itself.
class PgRowValueTextTest {
    private static final String STORED = "s3cr3t-value";

    /// An integer column which does not parse: the driver's own error quotes the text it was given.
    @Test
    void getInt_onUnparsableInteger_doesNotQuoteTheValue() {
        new PgRowAccessor(TestPgRows.single("amount", Oid.INT4, STORED)).getInt("amount")
                                                                        .onSuccess(value -> fail("Expected a failure, got " + value))
                                                                        .onFailure(cause -> assertThat(cause.message()).contains("getInt(amount)")
                                                                                                      .doesNotContain(STORED));
    }
}
