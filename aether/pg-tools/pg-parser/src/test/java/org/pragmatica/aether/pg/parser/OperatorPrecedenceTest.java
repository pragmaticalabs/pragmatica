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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.params.provider.Arguments.arguments;


/// SQL that PostgreSQL accepts is parsed with PostgreSQL's grouping, or refused with a message naming the operator.
///
/// The expected groupings are what a PostgreSQL 15 server printed for each expression as a view definition
/// (`pg_get_viewdef`, which parenthesises every operator), over columns `a`, `b` jsonb, `s`, `u` text, `n`, `m`
/// integer and `arr` integer[]. Left out of them: table qualifiers, the casts the server adds to literals and
/// operands, and its rewriting of `BETWEEN`, `LIKE` and `IN` into the operators they stand for.
class OperatorPrecedenceTest {
    private static final Set<String> LEFT_ASSOCIATIVE = Set.of("OrExpr",
                                                               "AndExpr",
                                                               "OtherExpr",
                                                               "AddExpr",
                                                               "MulExpr",
                                                               "ExponentExpr");

    private static final Set<String> GROUPING = Set.of("NotExpr", "CompareExpr", "IsExpr", "UnaryExpr");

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

    @ParameterizedTest(name = "{0}")
    @MethodSource("groupings")
    void expression_isGroupedAsPostgresGroupsIt(String expression, String grouping) {
        var sql = "SELECT " + expression + " FROM t";

        PostgresParser.create()
                      .parseCst(sql)
                      .onFailure(cause -> fail(cause.message()))
                      .onSuccess(tree -> assertThat(grouped(firstExpression(tree))).isEqualTo(grouping));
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

    private static String foldCasts(List<String> parts) {
        var result = parts.getFirst();

        for (int i = 2; i < parts.size(); i += 2) {
            result = "(" + result + ")::" + parts.get(i);
        }

        return result;
    }
}
