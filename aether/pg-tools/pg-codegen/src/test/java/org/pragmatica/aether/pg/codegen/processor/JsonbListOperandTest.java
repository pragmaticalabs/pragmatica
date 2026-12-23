// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;


/// #3969: a `List` or `Map` is one jsonb document. It binds only where a whole document is taken: a `VALUES` item or
/// `SET` value, a comparison, `BETWEEN`, `@>`, `<@`, `IS [NOT] DISTINCT FROM`, `IS [NOT] NULL` and the CRUD equality
/// forms. In every other position, inferred or marked, such a parameter is a compile error.
class JsonbListOperandTest {
    private static final String MARKED_REFUSAL = "is one JSON document";
    private static final String CRUD_REFUSAL = "Type mismatch: parameter 'doc'";
    private static final String QUERY_REFUSAL = "Parameter 'doc' has type";

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        Promise<List<LooseDocRow>> findByDocIn(List<String> doc)
        Promise<List<LooseDocRow>> findByDocIn(Option<List<String>> doc)
        Promise<List<LooseDocRow>> findByDocIn(Map<String, Long> doc)
        @Table(LooseDocRow.class) Promise<Long> countByDocIn(List<String> doc)
        @Table(LooseDocRow.class) Promise<Boolean> existsByDocIn(List<String> doc)
        @Table(LooseDocRow.class) Promise<Unit> deleteByDocIn(List<String> doc)
        Promise<List<LooseDocRow>> findByDocLike(List<String> doc)
        """)
    void crudInferredContainer_onInOrLike_isRefused(String method) throws Exception {
        assertRefused(method, CRUD_REFUSAL);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        Promise<List<LooseDocRow>> findByDocIn(@Jsonb List<String> doc)
        Promise<List<LooseDocRow>> findByDocIn(@Jsonb Option<List<String>> doc)
        Promise<List<LooseDocRow>> findByDocIn(@Jsonb Map<String, Long> doc)
        @Table(LooseDocRow.class) Promise<Long> countByDocIn(@Jsonb List<String> doc)
        @Table(LooseDocRow.class) Promise<Boolean> existsByDocIn(@Jsonb List<String> doc)
        @Table(LooseDocRow.class) Promise<Unit> deleteByDocIn(@Jsonb List<String> doc)
        Promise<List<LooseDocRow>> findByDocLike(@Jsonb List<String> doc)
        """)
    void crudMarkedContainer_onInOrLike_isRefused(String method) throws Exception {
        assertRefused(method, MARKED_REFUSAL);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '~', textBlock = """
        SELECT id FROM loose_docs WHERE doc IN (:doc)
        SELECT id FROM loose_docs WHERE doc NOT IN (:doc)
        SELECT id FROM loose_docs WHERE NOT (doc IN (:doc))
        SELECT id FROM loose_docs WHERE doc IN (:doc, :doc)
        SELECT id FROM loose_docs WHERE doc IN (coalesce(:doc, doc))
        SELECT id FROM loose_docs WHERE doc LIKE :doc
        SELECT id FROM loose_docs WHERE doc = :doc AND doc = ANY(:doc)
        SELECT id FROM loose_docs WHERE doc = :doc AND doc || :doc @> doc
        """)
    void queryInferredContainer_onInOrLike_isRefused(String sql) throws Exception {
        assertRefused(queryMethod(sql, ""), QUERY_REFUSAL);
    }

    /// The last row hides the column behind a derived table, so the refusal does not depend on the schema pairing.
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '~', textBlock = """
        SELECT id FROM loose_docs WHERE doc IN (:doc)
        SELECT id FROM loose_docs WHERE doc NOT IN (:doc)
        SELECT id FROM loose_docs WHERE doc IN (:doc::jsonb)
        SELECT id FROM loose_docs WHERE doc IN (CAST(:doc AS jsonb))
        SELECT id FROM loose_docs WHERE doc LIKE :doc
        SELECT id FROM loose_docs WHERE doc ILIKE :doc
        SELECT id FROM loose_docs WHERE doc SIMILAR TO :doc
        SELECT s.id FROM (SELECT id, doc FROM loose_docs) AS s WHERE s.doc IN (:doc)
        SELECT id FROM loose_docs WHERE doc = ANY(:doc)
        SELECT id FROM loose_docs WHERE doc = ALL(:doc)
        SELECT id FROM loose_docs WHERE doc <> ALL(:doc)
        SELECT id FROM loose_docs WHERE doc = SOME(:doc)
        SELECT id FROM loose_docs WHERE doc = ANY(ARRAY[:doc])
        SELECT id FROM loose_docs WHERE doc = ARRAY[:doc]
        SELECT id FROM loose_docs WHERE doc = coalesce(:doc, doc)
        SELECT id FROM loose_docs WHERE doc = jsonb_strip_nulls(:doc)
        SELECT id FROM loose_docs WHERE doc = CASE WHEN id > 0 THEN :doc ELSE doc END
        SELECT id FROM loose_docs WHERE doc = doc || :doc
        SELECT id FROM loose_docs WHERE doc = :doc || doc
        SELECT id FROM loose_docs WHERE doc = :doc AND doc = ANY(:doc)
        SELECT id FROM loose_docs WHERE doc = :doc::text
        SELECT id FROM loose_docs WHERE doc @> :doc::text
        SELECT id FROM loose_docs WHERE doc && :doc
        SELECT id FROM loose_docs WHERE doc -> :doc IS NULL
        SELECT id FROM loose_docs WHERE :doc -> 'a' = doc
        SELECT id FROM loose_docs WHERE :doc IN (doc)
        SELECT id FROM loose_docs WHERE :doc IS TRUE
        SELECT id FROM loose_docs ORDER BY :doc
        SELECT id FROM loose_docs WHERE doc || :doc @> doc
        SELECT id FROM loose_docs WHERE doc @> :doc - 'a'
        SELECT id FROM loose_docs WHERE doc - :doc @> doc
        SELECT id FROM loose_docs WHERE doc @> :doc['a']
        SELECT id FROM loose_docs WHERE doc @> :doc || doc
        SELECT id FROM loose_docs WHERE doc::jsonb @> :doc - 'a'
        """)
    void queryMarkedContainer_onInOrLike_isRefused(String sql) throws Exception {
        assertRefused(queryMethod(sql, "@Jsonb "), MARKED_REFUSAL);
    }

    /// Every position that takes one whole document, bare, parenthesised and cast to jsonb.
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '~', textBlock = """
        INSERT INTO loose_docs (id, doc) VALUES (:id, :doc)
        INSERT INTO loose_docs (id, doc) VALUES (:id, (:doc)), (:id, :doc::jsonb)
        INSERT INTO loose_docs (id, doc) VALUES (:id, :doc) ON CONFLICT (id) DO UPDATE SET doc = :doc
        UPDATE loose_docs SET doc = :doc WHERE id = :id
        UPDATE loose_docs SET doc = CAST(:doc AS jsonb) WHERE id = :id
        UPDATE loose_docs SET (id, doc) = (:id, :doc) WHERE id = :id
        DELETE FROM loose_docs WHERE id = :id AND doc = (:doc)::jsonb
        DELETE FROM loose_docs WHERE id = :id AND :doc = doc
        DELETE FROM loose_docs WHERE id = :id AND doc <> :doc
        DELETE FROM loose_docs WHERE id = :id AND doc != :doc
        DELETE FROM loose_docs WHERE id = :id AND doc < :doc
        DELETE FROM loose_docs WHERE id = :id AND doc > :doc
        DELETE FROM loose_docs WHERE id = :id AND doc <= :doc
        DELETE FROM loose_docs WHERE id = :id AND doc >= :doc
        DELETE FROM loose_docs WHERE id = :id AND doc BETWEEN :doc AND :doc
        DELETE FROM loose_docs WHERE id = :id AND doc NOT BETWEEN :doc AND :doc
        DELETE FROM loose_docs WHERE id = :id AND :doc BETWEEN doc AND doc
        DELETE FROM loose_docs WHERE id = :id AND doc @> :doc
        DELETE FROM loose_docs WHERE id = :id AND doc <@ :doc
        DELETE FROM loose_docs WHERE id = :id AND :doc @> doc
        DELETE FROM loose_docs WHERE id = :id AND :doc <@ doc
        DELETE FROM loose_docs WHERE id = :id AND doc @> (:doc)
        DELETE FROM loose_docs WHERE id = :id AND doc @> :doc::jsonb
        DELETE FROM loose_docs WHERE id = :id AND doc @> CAST(:doc AS jsonb)
        DELETE FROM loose_docs WHERE id = :id AND doc <> (:doc)
        DELETE FROM loose_docs WHERE id = :id AND doc != CAST(:doc AS jsonb)
        DELETE FROM loose_docs WHERE id = :id AND doc < CAST(:doc AS jsonb)
        DELETE FROM loose_docs WHERE id = :id AND doc > (:doc)
        DELETE FROM loose_docs WHERE id = :id AND doc <= :doc::jsonb
        DELETE FROM loose_docs WHERE id = :id AND doc >= (:doc::jsonb)
        DELETE FROM loose_docs WHERE id = :id AND doc BETWEEN (:doc) AND CAST(:doc AS jsonb)
        DELETE FROM loose_docs WHERE id = :id AND doc NOT BETWEEN :doc::jsonb AND (:doc)
        DELETE FROM loose_docs WHERE id = :id AND doc <@ (:doc)
        DELETE FROM loose_docs WHERE id = :id AND doc <@ CAST(:doc AS jsonb)
        DELETE FROM loose_docs WHERE id = :id AND doc IS DISTINCT FROM (:doc)
        DELETE FROM loose_docs WHERE id = :id AND doc IS DISTINCT FROM CAST(:doc AS jsonb)
        DELETE FROM loose_docs WHERE id = :id AND ((:doc) IS NULL OR doc = :doc)
        DELETE FROM loose_docs WHERE id = :id AND (CAST(:doc AS jsonb) IS NOT NULL AND doc = :doc::json)
        DELETE FROM loose_docs WHERE id = :id AND doc IS DISTINCT FROM :doc
        DELETE FROM loose_docs WHERE id = :id AND :doc IS NOT DISTINCT FROM doc
        DELETE FROM loose_docs WHERE id = :id AND (:doc IS NULL OR doc = :doc)
        DELETE FROM loose_docs WHERE id = :id AND :doc IS NOT NULL
        DELETE FROM loose_docs WHERE id = :id AND :doc::jsonb IS NULL = (doc IS NULL)
        DELETE FROM loose_docs WHERE id = :id AND :doc::jsonb IS NULL IS NOT DISTINCT FROM (doc IS NULL)
        DELETE FROM loose_docs WHERE id = :id AND (:doc ISNULL OR doc = :doc)
        DELETE FROM loose_docs WHERE id = :id AND (:doc NOTNULL AND doc = :doc)
        DELETE FROM loose_docs WHERE id = :id AND CASE WHEN doc = :doc THEN true ELSE false END
        DELETE FROM loose_docs WHERE id = :id AND NOT (doc @> :doc)
        DELETE FROM loose_docs WHERE id = :id AND doc -> 'a' @> :doc
        DELETE FROM loose_docs WHERE id = :id AND doc::jsonb @> :doc
        DELETE FROM loose_docs WHERE id = :id AND doc::jsonb <@ :doc::jsonb
        DELETE FROM loose_docs WHERE id = :id AND doc || doc @> :doc
        """)
    void queryMarkedContainer_asWholeDocument_compiles(String sql) throws Exception {
        assertCompiles("@Query(\"%s\") Promise<Unit> write(long id, @Jsonb List<String> doc)".formatted(sql));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        Promise<List<LooseDocRow>> findByDocNotIn(List<String> doc)
        Promise<List<LooseDocRow>> findByDocNotIn(@Jsonb List<String> doc)
        """)
    void crudNotIn_isNotAnOperator_soIsRefused(String method) throws Exception {
        assertRefused(method, "doc_not");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        Promise<List<LooseDocRow>> findByDoc(List<String> doc)
        Promise<List<LooseDocRow>> findByDocNot(List<String> doc)
        Promise<List<LooseDocRow>> findByDocGreaterThan(List<String> doc)
        Promise<List<LooseDocRow>> findByDocGreaterThanOrEqual(List<String> doc)
        Promise<List<LooseDocRow>> findByDocLessThan(List<String> doc)
        Promise<List<LooseDocRow>> findByDocLessThanOrEqual(List<String> doc)
        Promise<List<LooseDocRow>> findByDocAfter(List<String> doc)
        Promise<List<LooseDocRow>> findByDocBefore(List<String> doc)
        @Table(LooseDocRow.class) Promise<Long> countByDoc(List<String> doc)
        @Table(LooseDocRow.class) Promise<Boolean> existsByDoc(List<String> doc)
        @Table(LooseDocRow.class) Promise<Unit> deleteByDoc(List<String> doc)
        @Query("SELECT id FROM loose_docs WHERE doc = :doc") Promise<List<LooseDocRow>> same(List<String> doc)
        @Query("SELECT id FROM loose_docs WHERE doc BETWEEN :doc AND :doc") Promise<List<LooseDocRow>> between(List<String> doc)
        @Query("SELECT id FROM loose_docs WHERE doc @> :doc") Promise<List<LooseDocRow>> contains(@Jsonb List<String> doc)
        Promise<List<LooseDocRow>> findByDocIn(@Jsonb Tag doc)
        @Query("SELECT id FROM loose_docs WHERE id IN (SELECT id FROM loose_docs WHERE doc = :doc)") Promise<List<LooseDocRow>> nested(List<String> doc)
        """)
    void containerAsOneValue_andRecordInIn_stillCompile(String method) throws Exception {
        assertCompiles(method);
    }

    /// The second `BETWEEN` parameter of a CRUD method is not inferred, for any document type.
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        Promise<List<LooseDocRow>> findByDocBetween(List<String> doc, List<String> upper)
        """)
    void crudBetween_withTwoContainers_isRefused(String method) throws Exception {
        assertRefused(method, "Parameter 'upper' has type");
    }

    @TempDir
    Path tempDir;

    private static String queryMethod(String sql, String marker) {
        return "@Query(\"%s\") Promise<List<LooseDocRow>> find(%sList<String> doc)".formatted(sql, marker);
    }

    private void assertCompiles(String method) throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(source(method), "listops/Repo.java", tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();
    }

    private void assertRefused(String method, String fragment) throws Exception {
        var result = TestCompilationHelper.compileWithProcessor(source(method), "listops/Repo.java", tempDir);

        assertThat(result.success()).as(method).isFalse();
        assertThat(result.diagnostics()).contains(fragment);
    }

    private static String source(String method) {
        return """
            package listops;

            import java.util.List;
            import java.util.Map;
            import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
            import org.pragmatica.aether.pg.codegen.annotation.Query;
            import org.pragmatica.aether.pg.codegen.annotation.Table;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.lang.Option;
            import org.pragmatica.lang.Promise;
            import org.pragmatica.lang.Unit;

            %s
            record Tag(String name) {}

            @PgSql
            public interface Repo {
                %s;
            }
            """.formatted(TestCompilationHelper.rowRecord("LooseDocRow", "long id"), method);
    }
}
