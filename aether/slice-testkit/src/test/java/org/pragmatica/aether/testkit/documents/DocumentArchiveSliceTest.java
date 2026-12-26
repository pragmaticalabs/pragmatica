// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.documents;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.testkit.SliceTestKit;
import org.pragmatica.aether.testkit.container.Containers;
import org.pragmatica.aether.testkit.documents.Documents.Tag;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.DockerRequirement;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


/// #3969: list and map roots written and read back through `jsonb` columns, by repositories the slice receives from its
/// real generated factory, over the real `PgSqlConnectorFactory` and a live PostgreSQL. It does not exercise node class
/// loading or a cluster.
class DocumentArchiveSliceTest {
    private static final TimeSpan TIMEOUT = TimeSpan.timeSpan(30).seconds();

    private static final String STORED = "SELECT jsonb_typeof(tags) AS tags, jsonb_typeof(labels) AS labels, longs::text AS longs "
                                       + "FROM documents ORDER BY id";

    @Test
    void jsonbListAndMapRoots_roundTrip_markedAndInferred() {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker/Colima not available");
        try (var sut = SliceTestKit.forSlice(DocumentArchiveFactory::documentArchive)
                                   .withContainer(PgSqlConnector.class,
                                                  "database",
                                                  Containers.postgres().withSchemaFrom("schema"))
                                   .build()) {
            var marked = documentSet(1L);
            var inferred = documentSet(2L);

            assertThat(sut.client().storeMarked(marked).await(TIMEOUT).unwrap()).isEqualTo(marked);
            assertThat(sut.client().storeInferred(inferred).await(TIMEOUT).unwrap()).isEqualTo(inferred);
            assertThat(sut.db("database")
                          .query(STORED)
                          .map(row -> row.string("tags") + " " + row.string("labels") + " " + row.string("longs"))).containsExactly("array object [3000000000]",
                                                                                                                                    "array object [3000000000]");
        }
    }

    private static Documents documentSet(long id) {
        return Documents.documents(id,
                                   List.of("a", "b"),
                                   List.of(1, 2),
                                   List.of(3_000_000_000L),
                                   List.of(true, false),
                                   List.of(Tag.tag("x")),
                                   Map.of("k", "v"));
    }
}
