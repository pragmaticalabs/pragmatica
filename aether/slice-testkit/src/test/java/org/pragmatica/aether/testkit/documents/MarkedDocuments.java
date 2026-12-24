// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.documents;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
import org.pragmatica.aether.pg.codegen.annotation.Table;
import org.pragmatica.aether.resource.db.PgSql;
import org.pragmatica.aether.testkit.documents.Documents.Tag;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// Every document is marked `@Jsonb`.
@PgSql
public interface MarkedDocuments {
    record DocumentRow(long id,
                       @Jsonb List<String> tags,
                       @Jsonb List<Integer> ints,
                       @Jsonb List<Long> longs,
                       @Jsonb List<Boolean> flags,
                       @Jsonb List<Tag> items,
                       @Jsonb Map<String, String> labels) {
        static DocumentRow documentRow(long id,
                                       List<String> tags,
                                       List<Integer> ints,
                                       List<Long> longs,
                                       List<Boolean> flags,
                                       List<Tag> items,
                                       Map<String, String> labels) {
            return new DocumentRow(id, tags, ints, longs, flags, items, labels);
        }
    }

    @Table(DocumentRow.class)
    Promise<Unit> insert(DocumentRow row);

    @Table(DocumentRow.class)
    Promise<Option<DocumentRow>> findById(long id);
}
