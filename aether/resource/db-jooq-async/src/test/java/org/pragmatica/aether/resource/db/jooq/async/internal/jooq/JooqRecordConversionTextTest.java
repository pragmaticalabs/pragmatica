// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async.internal.jooq;

import io.r2dbc.h2.H2ConnectionFactory;
import io.r2dbc.spi.Connection;
import org.jooq.SQLDialect;
import org.jooq.TableField;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.jooq.impl.TableImpl;
import org.jooq.impl.TableRecordImpl;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// A row which cannot be converted to its record type fails the fetch, and the failure does not repeat what the
/// conversion said: that may quote the stored value.
class JooqRecordConversionTextTest {
    private static final String STORED = "s3cr3t-value";
    private static final Items ITEMS = new Items();

    static final class Items extends TableImpl<ItemRecord> {
        final TableField<ItemRecord, String> NAME = createField(DSL.name("NAME"), SQLDataType.VARCHAR);

        Items() {
            super(DSL.name("ITEMS"));
        }

        @Override
        public Class<ItemRecord> getRecordType() {
            return ItemRecord.class;
        }
    }

    /// Cannot be built, and says why in words that quote the row.
    public static final class ItemRecord extends TableRecordImpl<ItemRecord> {
        public ItemRecord() {
            super(ITEMS);

            throw new IllegalStateException("cannot hold " + STORED);
        }
    }

    @Test
    void fetchAll_unconvertibleRow_doesNotQuoteTheValue() {
        var connection = Mono.from(H2ConnectionFactory.inMemory("record-conversion").create()).block();

        try {
            runSql(connection, "CREATE TABLE ITEMS(NAME VARCHAR)");
            runSql(connection, "INSERT INTO ITEMS(NAME) VALUES ('" + STORED + "')");
            JooqR2dbcQueries.fetchAll(connection,
                                      SQLDialect.H2,
                                      DSL.using(SQLDialect.H2).selectFrom(ITEMS))
                            .await(timeSpan(10).seconds())
                            .onSuccess(rows -> fail("Expected a failure, got " + rows))
                            .onFailure(cause -> assertThat(cause.message()).contains("Row conversion failed")
                                                          .doesNotContain(STORED));
        } finally {
            Mono.from(connection.close()).block();
        }
    }

    private static void runSql(Connection connection, String sql) {
        Mono.from(connection.createStatement(sql).execute())
            .flatMap(result -> Mono.from(result.getRowsUpdated()))
            .block();
    }
}
