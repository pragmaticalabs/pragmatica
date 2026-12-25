// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async.internal.postgres;

import java.time.LocalDate;
import java.util.List;

import org.pragmatica.postgres.Oid;
import org.pragmatica.postgres.TestTextRows;

import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.Row;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// A column the driver cannot read is reported by column, type and failure class. The driver's own text may quote the
/// stored value, so it is not part of the message.
class PgAsyncRowValueTextTest {
    private static final String STORED = "s3cr3t-value";
    private static final String STORED_DATE = "12345-06-07";

    @Test
    void get_byIndex_unparsableInteger_doesNotQuoteTheValue() {
        var row = row("amount", Oid.INT4, STORED);

        assertThatThrownBy(() -> row.get(0, Integer.class)).isInstanceOf(R2dbcException.class)
                          .hasMessageContaining("'amount'")
                          .hasMessageContaining("NumberFormatException")
                          .hasMessageNotContaining(STORED);
    }

    @Test
    void get_byName_unparsableDate_doesNotQuoteTheValue() {
        var row = row("due", Oid.DATE, STORED_DATE);

        assertThatThrownBy(() -> row.get("due", LocalDate.class)).isInstanceOf(R2dbcException.class)
                          .hasMessageContaining("'due'")
                          .hasMessageContaining("SqlException")
                          .hasMessageNotContaining(STORED_DATE);
    }

    private static Row row(String name, Oid type, String text) {
        var column = TestTextRows.column(name, type);

        return new PgAsyncRow(TestTextRows.single(column, text),
                              PgAsyncRowMetadata.pgAsyncRowMetadata(List.of(column)));
    }
}
