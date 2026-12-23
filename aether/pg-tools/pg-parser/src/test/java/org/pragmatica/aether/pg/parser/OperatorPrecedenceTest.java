// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.parser;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.pg.parser.PostgresParser.CstNode;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.params.provider.Arguments.arguments;


/// SQL that PostgreSQL accepts is parsed with PostgreSQL's grouping, or refused with a message naming the operator.
///
/// The expected groupings are what a PostgreSQL 15 server printed for each expression as a view definition
/// (`pg_get_viewdef`, which parenthesises every operator), over columns `a`, `b` jsonb, `s`, `u` text, `n`, `m`
/// integer, `bl` boolean and `arr` integer[]. Left out of them: table qualifiers, the casts the server adds to literals and
/// operands, and its rewriting of `BETWEEN`, `LIKE` and `IN` into the operators they stand for.
class OperatorPrecedenceTest {
    private static final Set<String> LEFT_ASSOCIATIVE = Set.of("OrExpr",
                                                               "AndExpr",
                                                               "OtherExpr",
                                                               "AddExpr",
                                                               "MulExpr",
                                                               "ExponentExpr");

    private static final Set<String> GROUPING = Set.of("NotExpr", "CompareExpr", "UnaryExpr");

    static Stream<Arguments> groupings() {
        return Stream.of(arguments("a @> s::jsonb", "(a @> (s)::jsonb)"),
                         arguments("s::jsonb @> a", "((s)::jsonb @> a)"),
                         arguments("s::jsonb <@ a", "((s)::jsonb <@ a)"),
                         arguments("'{\"k\":1}'::jsonb @> a", "(('{\"k\":1}')::jsonb @> a)"),
                         arguments("s::jsonb -> 'k'", "((s)::jsonb -> 'k')"),
                         arguments("s::jsonb ->> 'k' = 'v'", "(((s)::jsonb ->> 'k') = 'v')"),
                         arguments("s::jsonb || a", "((s)::jsonb || a)"),
                         arguments("a -> 'k' ->> 'j'", "((a -> 'k') ->> 'j')"),
                         arguments("a -> 'k' || b", "((a -> 'k') || b)"),
                         arguments("a || b -> 'k'", "((a || b) -> 'k')"),
                         arguments("a || b @> a", "((a || b) @> a)"),
                         arguments("a -> 'k' @> b", "((a -> 'k') @> b)"),
                         arguments("a - 'k' @> b", "((a - 'k') @> b)"),
                         arguments("a @> b - 'k'", "(a @> (b - 'k'))"),
                         arguments("s || n + m", "(s || (n + m))"),
                         arguments("n + m || s", "((n + m) || s)"),
                         arguments("s || u = s", "((s || u) = s)"),
                         arguments("a #> '{k}' @> b", "((a #> '{k}') @> b)"),
                         arguments("a #>> '{k}' || s", "((a #>> '{k}') || s)"),
                         arguments("arr || arr && arr", "((arr || arr) && arr)"),
                         arguments("arr && arr || true::text", "((arr && arr) || (true)::text)"),
                         arguments("arr[1] + n", "((arr[1]) + n)"),
                         arguments("arr[1]::text", "((arr[1]))::text"),
                         arguments("arr[n]::text || s", "(((arr[n]))::text || s)"),
                         arguments("a['k']::text", "((a['k']))::text"),
                         arguments("- arr[1] + n", "((- (arr[1])) + n)"),
                         arguments("- s::int + n", "((- (s)::int) + n)"),
                         arguments("- n ^ m", "((- n) ^ m)"),
                         arguments("n ^ - m", "(n ^ (- m))"),
                         arguments("n ^ m ^ n", "((n ^ m) ^ n)"),
                         arguments("n * m ^ n + n", "((n * (m ^ n)) + n)"),
                         arguments("n - m - n * m % n", "((n - m) - ((n * m) % n))"),
                         arguments("n + m > n * m", "((n + m) > (n * m))"),
                         arguments("a ->> 'k' BETWEEN s AND u || s", "((a ->> 'k') BETWEEN s AND (u || s))"),
                         arguments("a @> b AND s IS NULL", "((a @> b) AND (s IS NULL))"),
                         arguments("NOT a @> b", "(NOT (a @> b))"),
                         arguments("a @> b = true", "((a @> b) = true)"),
                         arguments("s || u LIKE u || '%'", "((s || u) LIKE (u || '%'))"),
                         arguments("a ->> 'k' IN (s, u || s)", "((a ->> 'k') IN ( s , (u || s) ))"),
                         arguments("a -> 'k' IS NOT NULL", "((a -> 'k') IS NOT NULL)"),
                         arguments("a ->> 'k' IS DISTINCT FROM s || u", "((a ->> 'k') IS DISTINCT FROM (s || u))"),
                         arguments("a ? 'k'", "(a ? 'k')"),
                         arguments("s::jsonb ? 'k' AND s::jsonb ?| ARRAY['k']",
                                   "(((s)::jsonb ? 'k') AND ((s)::jsonb ?| ARRAY [ 'k' ]))"),
                         arguments("a || b ? 'k'", "((a || b) ? 'k')"),
                         arguments("a ?& $1", "(a ?& $1)"),
                         arguments("a ? $1 AND b ?| $2", "((a ? $1) AND (b ?| $2))"),
                         arguments("a @@ '$.k == 1'", "(a @@ '$.k == 1')"),
                         arguments("a @? '$.k'::jsonpath",
                                   "(a @? ('$.k')::jsonpath)"),
                         arguments("s::jsonb @? '$.k' AND a @@ s::jsonpath",
                                   "(((s)::jsonb @? '$.k') AND (a @@ (s)::jsonpath))"));
    }

    /// `IS` in every form binds looser than the comparisons, `IN`, `BETWEEN` and `LIKE`, and tighter than `NOT`.
    static Stream<Arguments> isGroupings() {
        return Stream.of(arguments("n = m IS NULL", "((n = m) IS NULL)"),
                         arguments("n < m IS NOT NULL", "((n < m) IS NOT NULL)"),
                         arguments("n = m ISNULL", "((n = m) ISNULL)"),
                         arguments("n = m NOTNULL", "((n = m) NOTNULL)"),
                         arguments("n <> m IS TRUE", "((n <> m) IS TRUE)"),
                         arguments("n >= m IS NOT TRUE", "((n >= m) IS NOT TRUE)"),
                         arguments("n = m IS FALSE", "((n = m) IS FALSE)"),
                         arguments("n = m IS NOT FALSE", "((n = m) IS NOT FALSE)"),
                         arguments("n = m IS UNKNOWN", "((n = m) IS UNKNOWN)"),
                         arguments("n = m IS NOT UNKNOWN", "((n = m) IS NOT UNKNOWN)"),
                         arguments("n = m IS DISTINCT FROM bl", "((n = m) IS DISTINCT FROM bl)"),
                         arguments("bl IS DISTINCT FROM n = m", "(bl IS DISTINCT FROM (n = m))"),
                         arguments("n = m IS NOT DISTINCT FROM m < n", "((n = m) IS NOT DISTINCT FROM (m < n))"),
                         arguments("bl IS NOT DISTINCT FROM n IN (1, 2)", "(bl IS NOT DISTINCT FROM (n IN ( 1 , 2 )))"),
                         arguments("n + m = n IS NULL", "(((n + m) = n) IS NULL)"),
                         arguments("n = ANY(arr) IS NULL", "((n = ANY ( arr )) IS NULL)"),
                         arguments("n IN (1, 2) IS NULL", "((n IN ( 1 , 2 )) IS NULL)"),
                         arguments("n NOT IN (1, 2) IS NOT TRUE", "((n NOT IN ( 1 , 2 )) IS NOT TRUE)"),
                         arguments("n BETWEEN 1 AND m IS NULL", "((n BETWEEN 1 AND m) IS NULL)"),
                         arguments("n NOT BETWEEN 1 AND m IS DISTINCT FROM bl", "((n NOT BETWEEN 1 AND m) IS DISTINCT FROM bl)"),
                         arguments("s LIKE u IS NULL", "((s LIKE u) IS NULL)"),
                         arguments("s NOT ILIKE u ESCAPE 'x' IS TRUE", "((s NOT ILIKE u ESCAPE 'x') IS TRUE)"),
                         arguments("s SIMILAR TO u IS UNKNOWN", "((s SIMILAR TO u) IS UNKNOWN)"),
                         arguments("NOT n = m IS NULL", "(NOT ((n = m) IS NULL))"),
                         arguments("NOT bl IS NULL", "(NOT (bl IS NULL))"),
                         arguments("NOT n IN (1, 2) IS NULL", "(NOT ((n IN ( 1 , 2 )) IS NULL))"),
                         arguments("NOT s LIKE u", "(NOT (s LIKE u))"),
                         arguments("NOT n BETWEEN 1 AND m AND bl", "((NOT (n BETWEEN 1 AND m)) AND bl)"),
                         arguments("n = m IS NULL AND bl IS TRUE OR NOT bl", "((((n = m) IS NULL) AND (bl IS TRUE)) OR (NOT bl))"),
                         arguments("bl IS NULL = bl", "((bl IS NULL) = bl)"),
                         arguments("bl = bl IS NULL = bl", "(((bl = bl) IS NULL) = bl)"),
                         arguments("n IS NULL = bl IS NULL", "(((n IS NULL) = bl) IS NULL)"),
                         arguments("n = m IS NULL IS TRUE", "(((n = m) IS NULL) IS TRUE)"),
                         arguments("n IS NULL IS DISTINCT FROM bl", "((n IS NULL) IS DISTINCT FROM bl)"),
                         arguments("n IS NULL IN (bl, true)", "((n IS NULL) IN ( bl , true ))"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource({"groupings", "isGroupings"})
    void expression_isGroupedAsPostgresGroupsIt(String expression, String grouping) {
        var sql = "SELECT " + expression + " FROM t";

        PostgresParser.create()
                      .parseCst(sql)
                      .onFailure(cause -> fail(cause.message()))
                      .onSuccess(tree -> assertThat(grouped(firstExpression(tree))).isEqualTo(grouping));
    }

    /// The server refuses these too: nothing but `AND` and `OR` follows the right side of `IS DISTINCT FROM`.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"bl IS DISTINCT FROM bl IS DISTINCT FROM bl", "n IS DISTINCT FROM m IS NULL", "n = m = bl"})
    void chainThePostgresGrammarRefuses_isRefused(String expression) {
        PostgresParser.create()
                      .parseCst("SELECT " + expression + " FROM t")
                      .onSuccess(_ -> fail("accepted: " + expression));
    }

    /// Every one of these is accepted by the same server.
    @ParameterizedTest(name = "{0}")
    @MethodSource("unsupported")
    void unsupportedOperator_isRefusedByName(String expression, String operator) {
        PostgresParser.create()
                      .parseCst("SELECT " + expression + " FROM t")
                      .onSuccess(_ -> fail("accepted: " + expression))
                      .onFailure(cause -> assertThat(cause.message()).contains("operator '" + operator
                                                                              + "' is not supported"));
    }

    static Stream<Arguments> unsupported() {
        return Stream.of(arguments("s ~ 'x'", "~"),
                         arguments("s !~* u || 'x'", "!~*"),
                         arguments("n << m", "<<"),
                         arguments("n & m", "&"),
                         arguments("n # m", "#"),
                         arguments("@ n", "@"),
                         arguments("s ^@ u", "^@"),
                         arguments("n /* c */~ m", "~"),
                         arguments("s COLLATE \"C\"", "COLLATE"),
                         arguments("ts AT TIME ZONE 'UTC'", "AT TIME ZONE"),
                         arguments("s OPERATOR(pg_catalog.||) u", "OPERATOR()"));
    }

    private static CstNode firstExpression(CstNode node) {
        if ("Expr".equals(node.ruleName())) {
            return node;
        }

        return children(node).stream()
                       .filter(child -> child instanceof CstNode.NonTerminal)
                       .map(OperatorPrecedenceTest::firstExpression)
                       .filter(found -> found != null)
                       .findFirst()
                       .orElse(null);
    }

    private static List<CstNode> children(CstNode node) {
        return node instanceof CstNode.NonTerminal branch
               ? branch.children()
               : List.of();
    }

    /// The tree written out with one pair of parentheses around each operator application.
    private static String grouped(CstNode node) {
        return switch (node) {
            case CstNode.Token token -> token.text();
            case CstNode.Terminal terminal -> terminal.text();
            case CstNode.Error error -> error.skippedText();
            case CstNode.NonTerminal branch -> groupedBranch(branch);
        };
    }

    private static String groupedBranch(CstNode.NonTerminal branch) {
        var parts = branch.children().stream().map(OperatorPrecedenceTest::grouped).toList();
        var rule = branch.ruleName();

        if (parts.size() == 1) {
            return parts.getFirst();
        }

        if ("PrimaryExpr".equals(rule) && "(".equals(parts.getFirst())) {
            return parts.get(1);
        }

        if (LEFT_ASSOCIATIVE.contains(rule)) {
            return foldLeft(parts);
        }

        return switch (rule) {
            case "TypeCastExpr" -> foldCasts(parts);
            case "IsExpr" -> foldTests(parts);
            case "ArrayExpr" -> "(" + String.join("", parts) + ")";
            default -> GROUPING.contains(rule)
                       ? "(" + String.join(" ", parts) + ")"
                       : String.join(" ", parts);
        };
    }

    private static String foldLeft(List<String> parts) {
        var result = parts.getFirst();

        for (int i = 1; i + 1 < parts.size(); i += 2) {
            result = "(" + result + " " + parts.get(i) + " " + parts.get(i + 1) + ")";
        }

        return result;
    }

    /// Each part after the first applies to everything before it.
    private static String foldTests(List<String> parts) {
        var result = parts.getFirst();

        for (var test : parts.subList(1, parts.size())) {
            result = "(" + result + " " + test + ")";
        }

        return result;
    }

    private static String foldCasts(List<String> parts) {
        var result = parts.getFirst();

        for (int i = 2; i < parts.size(); i += 2) {
            result = "(" + result + ")::" + parts.get(i);
        }

        return result;
    }
}
