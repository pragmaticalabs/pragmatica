// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.pragmatica.aether.pg.parser.PostgresParser;
import org.pragmatica.aether.pg.parser.PostgresParser.CstNode;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;


/// SQL that PostgreSQL accepts in a `@Query` is accepted by the processor, with `::` binding tighter than
/// the jsonb operators, as PostgreSQL binds it.
class JsonbCastOperatorGrammarTest {
    @TempDir
    Path tempDir;

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '~', quoteCharacter = '^', textBlock = """
        x::jsonb @> y            ~ name::jsonb @> email            ~ name::jsonb
        x::jsonb <@ y            ~ name::jsonb <@ email            ~ name::jsonb
        '{"a":1}'::jsonb @> col  ~ '{"a":1}'::jsonb @> name        ~ '{"a":1}'::jsonb
        col::jsonb @> :p         ~ name::jsonb @> :p               ~ name::jsonb
        :p::jsonb <@ col         ~ :p::jsonb <@ name               ~ $1::jsonb
        x::jsonb -> 'a'          ~ name::jsonb -> 'a' IS NOT NULL  ~ name::jsonb
        x::jsonb ->> 'a'         ~ name::jsonb ->> 'a' = 'b'       ~ name::jsonb
        x::jsonb || y            ~ name::jsonb || email IS NOT NULL ~ name::jsonb
        (x::jsonb) @> y          ~ (name::jsonb) @> email          ~ name::jsonb
        control: x @> y::jsonb   ~ name @> email::jsonb            ~ email::jsonb
        """)
    void queryWithJsonbOperator_castBindsTighter(String form, String condition, String expectedCast) throws Exception {
        var sql = "SELECT id FROM users WHERE " + condition;
        var rewritten = QueryRewriter.rewriteNamedParams(sql, List.of("p")).sql();
        var parsed = PostgresParser.create().parseCst(rewritten);
        var casts = new ArrayList<String>();
        var raw = parsed.fold(cause -> "REFUSED: " + cause.message(),
                              cst -> {
                                  collectCasts(cst, rewritten, casts);

                                  return "ACCEPTED casts=" + casts;
                              });
        var params = condition.contains(":p")
                     ? "String p"
                     : "";
        var literal = sql.replace("\\", "\\\\").replace("\"", "\\\"");
        var source = """
            package test;

            import org.pragmatica.aether.pg.codegen.annotation.Query;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.lang.Option;
            import org.pragmatica.lang.Promise;

            @PgSql
            public interface ProbeRepo {
                record Row(long id) { static Row row(long id) { return new Row(id); } }

                @Query("%s")
                Promise<Option<Row>> find(%s);
            }
            """.formatted(literal, params);
        var compiled = TestCompilationHelper.compileWithProcessor(source, "test/ProbeRepo.java", tempDir);
        var evidence = "STJSONB | %s | sql=[%s] | parser=%s | processorSuccess=%s | diagnostics=%s".formatted(form,
                                                                                                              sql,
                                                                                                              raw,
                                                                                                              compiled.success(),
                                                                                                              compiled.diagnostics()
                                                                                                                      .replace('\n',
                                                                                                                               ' '));

        System.out.println(evidence);
        assertThat(parsed.isSuccess()).as(evidence).isTrue();
        assertThat(casts).as(evidence).containsExactly(expectedCast);
    }

    /// Source text of every node that has `::` as a direct child, that is, each cast with its operand.
    private static void collectCasts(CstNode node, String sql, List<String> casts) {
        if (node instanceof CstNode.NonTerminal branch) {
            var isCast = branch.children()
                               .stream()
                               .anyMatch(child -> child instanceof CstNode.Terminal terminal && terminal.text()
                                                                                                        .equals("::"));

            if (isCast) {
                casts.add(sql.substring(branch.span().start().offset(),
                                        branch.span().end().offset()).strip());
            }

            branch.children().forEach(child -> collectCasts(child, sql, casts));
        }
    }
}
